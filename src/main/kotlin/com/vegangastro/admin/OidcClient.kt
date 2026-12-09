package com.vegangastro.admin

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.source.ImmutableJWKSet
import com.nimbusds.jose.proc.JWSVerificationKeySelector
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.JWT
import com.nimbusds.jwt.SignedJWT
import com.nimbusds.oauth2.sdk.AuthorizationCode
import com.nimbusds.oauth2.sdk.AuthorizationCodeGrant
import com.nimbusds.oauth2.sdk.ResponseType
import com.nimbusds.oauth2.sdk.Scope
import com.nimbusds.oauth2.sdk.TokenRequest
import com.nimbusds.oauth2.sdk.auth.ClientAuthenticationMethod
import com.nimbusds.oauth2.sdk.auth.ClientSecretBasic
import com.nimbusds.oauth2.sdk.auth.ClientSecretPost
import com.nimbusds.oauth2.sdk.auth.Secret
import com.nimbusds.oauth2.sdk.http.HTTPResponse
import com.nimbusds.oauth2.sdk.id.ClientID
import com.nimbusds.oauth2.sdk.id.Issuer
import com.nimbusds.oauth2.sdk.id.State
import com.nimbusds.oauth2.sdk.pkce.CodeChallengeMethod
import com.nimbusds.oauth2.sdk.pkce.CodeVerifier
import com.nimbusds.openid.connect.sdk.AuthenticationRequest
import com.nimbusds.openid.connect.sdk.Nonce
import com.nimbusds.openid.connect.sdk.OIDCTokenResponse
import com.nimbusds.openid.connect.sdk.OIDCTokenResponseParser
import com.nimbusds.openid.connect.sdk.op.OIDCProviderMetadata
import com.nimbusds.openid.connect.sdk.validators.IDTokenValidator
import com.vegangastro.config.AdminConfig
import com.vegangastro.discovery.SafeHttp
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** The start of a login: the provider URL to redirect to, and the secrets the callback must match. */
class LoginStart(val url: String, val state: String, val nonce: String, val verifier: String)

/** The validated identity of a login: subject and the `groups` claim. */
class IdClaims(val subject: String, val groups: List<String>)

/**
 * A failed login step. [message] is a fixed reason that never contains a code, token or claim
 * value, so it may be logged.
 */
class OidcException(message: String) : Exception(message)

/** The OIDC authorization-code flow (PKCE S256), behind an interface so tests never reach a provider. */
interface OidcClient {
  /** A fresh state, nonce and PKCE verifier, and the authorization URL carrying state, nonce and challenge. */
  suspend fun begin(): LoginStart

  /** Redeems [code] with [verifier] and returns the claims of the validated ID token (nonce must be [nonce]). */
  suspend fun complete(code: String, verifier: String, nonce: String): IdClaims
}

/**
 * [OidcClient] for Pocket ID through Nimbus. The discovery document, the JWKS and the token request
 * go through [http] (a [SafeHttp] limited to the issuer's port, see [SafeHttp.forIssuer]); the
 * token and JWKS endpoints must be on the issuer's origin, so a discovery document cannot point the
 * server elsewhere. The ID token is checked by Nimbus' [IDTokenValidator]: RS256 or ES256 signature
 * against the provider's JWKS, `iss`, `aud`, `exp`/`iat` (60 s skew) and the nonce. The groups come
 * from the validated ID token (Pocket ID puts `groups` there with the `groups` scope); no UserInfo
 * request is made. Nothing is logged here.
 */
class NimbusOidcClient(
  private val admin: AdminConfig,
  redirectUri: String,
  private val http: SafeHttp,
  private val clock: Clock = Clock.systemUTC(),
) : OidcClient {
  private val issuerUrl = admin.issuer.toHttpUrl()
  private val redirect = URI(redirectUri)
  private val clientId = ClientID(admin.clientId)

  @Volatile private var metadata: OIDCProviderMetadata? = null

  @Volatile private var jwks: JWKSet? = null

  @Volatile private var jwksFetchedAt: Instant = Instant.EPOCH

  override suspend fun begin(): LoginStart {
    val meta = metadata()
    val state = State()
    val nonce = Nonce()
    val verifier = CodeVerifier()
    val request = AuthenticationRequest.Builder(ResponseType.CODE, Scope("openid", "profile", "groups"), clientId, redirect)
      .endpointURI(meta.authorizationEndpointURI)
      .state(state)
      .nonce(nonce)
      .codeChallenge(verifier, CodeChallengeMethod.S256)
      .build()
    return LoginStart(request.toURI().toString(), state.value, nonce.value, verifier.value)
  }

  override suspend fun complete(code: String, verifier: String, nonce: String): IdClaims {
    val meta = metadata()
    val tokenEndpoint = sameOrigin(meta.tokenEndpointURI, "token endpoint")
    val methods = meta.tokenEndpointAuthMethods
    val auth = if (methods == null || ClientAuthenticationMethod.CLIENT_SECRET_BASIC in methods) {
      ClientSecretBasic(clientId, Secret(admin.clientSecret))
    } else {
      ClientSecretPost(clientId, Secret(admin.clientSecret))
    }
    val grant = AuthorizationCodeGrant(AuthorizationCode(code), redirect, CodeVerifier(verifier))
    http.checkTarget(tokenEndpoint)
    val httpRequest = TokenRequest.Builder(tokenEndpoint.toUri(), auth, grant).build().toHTTPRequest()
    val request = Request.Builder()
      .url(tokenEndpoint)
      .apply { httpRequest.headerMap.forEach { (name, values) -> values.forEach { addHeader(name, it) } } }
      .header("Accept", "application/json")
      .post(httpRequest.body.toRequestBody(null))
      .build()
    val response = http.execute(http.client, request) { response ->
      HTTPResponse(response.code).apply {
        response.header("Content-Type")?.let { setHeader("Content-Type", it) }
        body = readLimited(response)
      }
    }
    val tokenResponse = runCatching { OIDCTokenResponseParser.parse(response) }.getOrNull()
      ?: throw OidcException("unreadable token response")
    if (!tokenResponse.indicatesSuccess()) throw OidcException("token request refused")
    val idToken = (tokenResponse.toSuccessResponse() as? OIDCTokenResponse)?.oidcTokens?.idToken
      ?: throw OidcException("no ID token")
    return validate(idToken, nonce, meta)
  }

  private suspend fun validate(idToken: JWT, nonce: String, meta: OIDCProviderMetadata): IdClaims {
    val selector = JWSVerificationKeySelector<SecurityContext>(SIGNING_ALGORITHMS, ImmutableJWKSet(keysFor(idToken, meta)))
    val validator = IDTokenValidator(Issuer(admin.issuer), clientId, selector, null)
    // Nimbus' messages can quote claim values, so only a fixed reason leaves this function.
    val claims = runCatching { validator.validate(idToken, Nonce(nonce)) }.getOrNull()
      ?: throw OidcException("invalid ID token")
    return IdClaims(claims.subject.value, groupsOf(claims.getClaim("groups")))
  }

  /**
   * The cached JWKS, fetched on first use and again when the token names a key id the cache lacks
   * (key rotation), at most once per [JWKS_REFRESH_INTERVAL].
   */
  private suspend fun keysFor(idToken: JWT, meta: OIDCProviderMetadata): JWKSet {
    val keyId = (idToken as? SignedJWT)?.header?.keyID
    val cached = jwks
    val now = clock.instant()
    if (cached != null && (keyId == null || cached.getKeyByKeyId(keyId) != null)) return cached
    if (cached != null && now < jwksFetchedAt + JWKS_REFRESH_INTERVAL) return cached
    val fetched = runCatching { JWKSet.parse(getJson(sameOrigin(meta.jwkSetURI, "JWKS endpoint"))) }.getOrElse {
      if (it is OidcException) throw it
      throw OidcException("unreadable JWKS")
    }
    jwks = fetched
    jwksFetchedAt = now
    return fetched
  }

  private suspend fun metadata(): OIDCProviderMetadata {
    metadata?.let { return it }
    val url = issuerUrl.newBuilder().addPathSegments(".well-known/openid-configuration").build()
    val parsed = runCatching { OIDCProviderMetadata.parse(getJson(url)) }.getOrNull()
      ?: throw OidcException("unreadable discovery document")
    // OIDC Discovery 1.0 §4.3: the document's issuer must equal the configured one.
    if (parsed.issuer.value != admin.issuer) throw OidcException("discovery issuer mismatch")
    sameOrigin(parsed.jwkSetURI, "JWKS endpoint")
    sameOrigin(parsed.tokenEndpointURI, "token endpoint")
    return parsed.also { metadata = it }
  }

  private fun sameOrigin(uri: URI?, what: String): HttpUrl {
    val url = uri?.toString()?.toHttpUrlOrNull() ?: throw OidcException("missing $what")
    if (url.scheme != issuerUrl.scheme || url.host != issuerUrl.host || url.port != issuerUrl.port) {
      throw OidcException("$what not on the issuer's origin")
    }
    return url
  }

  private suspend fun getJson(url: HttpUrl): String {
    http.checkTarget(url)
    val request = Request.Builder().url(url).header("Accept", "application/json").build()
    return http.execute(http.client, request) { response ->
      if (!response.isSuccessful) throw OidcException("HTTP ${response.code}")
      readLimited(response)
    }
  }

  private fun readLimited(response: okhttp3.Response): String {
    val source = response.body.source()
    if (source.request(MAX_RESPONSE_BYTES + 1)) throw OidcException("response too large")
    return source.buffer.readUtf8()
  }

  companion object {
    const val MAX_RESPONSE_BYTES = 1L shl 20
    private val JWKS_REFRESH_INTERVAL: Duration = Duration.ofMinutes(1)
    private val SIGNING_ALGORITHMS = setOf(JWSAlgorithm.RS256, JWSAlgorithm.ES256)

    /** The `groups` claim: a JSON array of strings, or a single string as a one-element list; absent is empty. */
    fun groupsOf(claim: Any?): List<String> = when (claim) {
      is String -> listOf(claim)
      is Collection<*> -> claim.filterIsInstance<String>()
      else -> emptyList()
    }
  }
}
