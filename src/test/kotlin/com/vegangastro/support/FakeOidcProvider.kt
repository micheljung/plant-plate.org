package com.vegangastro.support

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.vegangastro.config.AdminConfig
import com.vegangastro.discovery.SafeHttp
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.InetAddress
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A Pocket ID stand-in on a loopback [MockWebServer]: discovery document, JWKS and token endpoint.
 * ID tokens are signed with an RSA key generated in the test. [authorize] plays the browser's visit
 * to the authorization endpoint and returns the callback URL with a code; the token endpoint checks
 * client authentication, redirect URI and PKCE (S256) for that code and returns an ID token carrying
 * the login's nonce. The knobs below make it misbehave for negative tests. No real DNS, no internet.
 */
class FakeOidcProvider : AutoCloseable {
  private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
  private val server = MockWebServer()
  val issuer: String
  val clientId = "vegan-gastro"
  val clientSecret = "oidc-s3cr3t"
  val group = "vegan-admins"
  val key: RSAKey = RSAKeyGenerator(2048).keyID("key-1").generate()

  /** The keys the JWKS endpoint serves. */
  @Volatile var jwks = JWKSet(key.toPublicJWK())

  /** The key ID tokens are signed with (another key with the same kid makes a bad signature). */
  @Volatile var signingKey: RSAKey = key

  /** The `issuer` the discovery document claims, and its token endpoint. */
  @Volatile var discoveryIssuer: String

  @Volatile var tokenEndpoint: String

  /** Applied to each ID token's claims after the defaults (sub, iss, aud, iat, exp, nonce, groups). */
  @Volatile var claims: JWTClaimsSet.Builder.() -> Unit = {}

  /** Codes handed out by [authorize], with their nonce, PKCE challenge and redirect URI. */
  private val logins = ConcurrentHashMap<String, Triple<String, String, String>>()

  val tokenRequests = CopyOnWriteArrayList<RecordedRequest>()
  val jwksRequests = CopyOnWriteArrayList<RecordedRequest>()
  val idTokens = CopyOnWriteArrayList<String>()

  init {
    server.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
        "/.well-known/openid-configuration" -> json(discovery())
        "/jwks" -> {
          jwksRequests += request
          json(jwks.toString())
        }
        "/token" -> {
          tokenRequests += request
          token(request)
        }
        else -> MockResponse.Builder().code(404).build()
      }
    }
    server.start(loopback, 0)
    issuer = "http://127.0.0.1:${server.port}"
    discoveryIssuer = issuer
    tokenEndpoint = "$issuer/token"
  }

  /** Env overrides that configure the app for this provider. */
  fun env(): Array<Pair<String, String>> = arrayOf(
    "OIDC_ISSUER" to issuer,
    "OIDC_CLIENT_ID" to clientId,
    "OIDC_CLIENT_SECRET" to clientSecret,
    "OIDC_ADMIN_GROUP" to group,
    "OIDC_ALLOW_PRIVATE_ISSUER" to "true",
  )

  fun adminConfig() = AdminConfig(issuer, clientId, clientSecret, group, allowPrivateIssuer = true)

  /** A [SafeHttp] through the test seam that reaches only this server. */
  fun http() = SafeHttp("test-agent", { it == loopback }, setOf(server.port), { listOf(loopback) })

  /** The provider's side of the authorization request: records it and returns the callback URL with a code. */
  fun authorize(authorizationUrl: String): String {
    val url = authorizationUrl.toHttpUrl()
    val code = "code-" + UUID.randomUUID()
    logins[code] = Triple(url.queryParameter("nonce")!!, url.queryParameter("code_challenge")!!, url.queryParameter("redirect_uri")!!)
    return url.queryParameter("redirect_uri")!!.toHttpUrl().newBuilder()
      .addQueryParameter("code", code)
      .addQueryParameter("state", url.queryParameter("state"))
      .build()
      .toString()
  }

  private fun discovery() = """
    {"issuer":"$discoveryIssuer","authorization_endpoint":"$issuer/authorize","token_endpoint":"$tokenEndpoint",
     "jwks_uri":"$issuer/jwks","response_types_supported":["code"],"subject_types_supported":["public"],
     "id_token_signing_alg_values_supported":["RS256"],"token_endpoint_auth_methods_supported":["client_secret_basic","client_secret_post"],
     "code_challenge_methods_supported":["S256"],"scopes_supported":["openid","profile","email","groups"]}
  """.trimIndent()

  private fun token(request: RecordedRequest): MockResponse {
    val form = request.body!!.utf8().split('&').associate {
      val (name, value) = it.split('=', limit = 2)
      URLDecoder.decode(name, Charsets.UTF_8) to URLDecoder.decode(value, Charsets.UTF_8)
    }
    val basic = "Basic " + Base64.getEncoder().encodeToString("$clientId:$clientSecret".toByteArray())
    val login = logins.remove(form["code"])
    val challenge = form["code_verifier"]?.let {
      Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(it.toByteArray()))
    }
    if (request.headers["Authorization"] != basic) return error(401, "invalid_client")
    if (form["grant_type"] != "authorization_code" || login == null || challenge != login.second || form["redirect_uri"] != login.third) {
      return error(400, "invalid_grant")
    }
    val now = System.currentTimeMillis()
    val claimSet = JWTClaimsSet.Builder()
      .subject("admin-subject-1")
      .issuer(issuer)
      .audience(clientId)
      .issueTime(Date(now))
      .expirationTime(Date(now + 3_600_000))
      .claim("nonce", login.first)
      .claim("groups", listOf(group))
      .apply(claims)
      .build()
    val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.keyID).build(), claimSet)
    jwt.sign(RSASSASigner(signingKey))
    val idToken = jwt.serialize().also { idTokens += it }
    return json("""{"access_token":"access-${UUID.randomUUID()}","token_type":"Bearer","expires_in":3600,"id_token":"$idToken"}""")
  }

  private fun json(body: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body(body).build()

  private fun error(code: Int, error: String) =
    MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body("""{"error":"$error"}""").build()

  override fun close() {
    server.close()
  }
}
