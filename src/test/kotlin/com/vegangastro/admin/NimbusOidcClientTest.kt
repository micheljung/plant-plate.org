package com.vegangastro.admin

import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.vegangastro.discovery.BlockedRequestException
import com.vegangastro.discovery.SafeHttp
import com.vegangastro.support.FakeOidcProvider
import com.vegangastro.support.MutableClock
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Date
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * [NimbusOidcClient] against [FakeOidcProvider] on loopback: discovery, PKCE S256, the token
 * request and Nimbus' ID-token validation with an RSA key generated in the test. Offline.
 */
class NimbusOidcClientTest {
  private val provider = FakeOidcProvider()
  private val clock = MutableClock(Instant.parse("2026-12-08T10:00:00Z"))
  private val redirectUri = "https://vegan-gastro.test/admin/callback"
  private val client = NimbusOidcClient(provider.adminConfig(), redirectUri, provider.http(), clock)

  @AfterTest
  fun tearDown() = provider.close()

  /** The whole flow: begin, the provider's authorize step, complete with the login's own secrets. */
  private suspend fun login(nonce: String? = null): IdClaims {
    val start = client.begin()
    val code = provider.authorize(start.url).toHttpUrl().queryParameter("code")!!
    return client.complete(code, start.verifier, nonce ?: start.nonce)
  }

  private fun assertRefused(block: suspend () -> Unit) {
    val e = assertFailsWith<OidcException> { runBlocking { block() } }
    assertTrue(provider.idTokens.none { it in (e.message ?: "") })
  }

  @Test
  fun authorizationUrlCarriesStateNonceAndS256Challenge() = runBlocking {
    val start = client.begin()
    val url = start.url.toHttpUrl()
    assertEquals("${provider.issuer}/authorize", url.newBuilder().query(null).build().toString())
    assertEquals("code", url.queryParameter("response_type"))
    assertEquals(provider.clientId, url.queryParameter("client_id"))
    assertEquals(redirectUri, url.queryParameter("redirect_uri"))
    assertEquals(setOf("openid", "profile", "groups"), url.queryParameter("scope")!!.split(' ').toSet())
    assertEquals(start.state, url.queryParameter("state"))
    assertEquals(start.nonce, url.queryParameter("nonce"))
    assertEquals("S256", url.queryParameter("code_challenge_method"))
    val challenge = Base64.getUrlEncoder().withoutPadding()
      .encodeToString(MessageDigest.getInstance("SHA-256").digest(start.verifier.toByteArray()))
    assertEquals(challenge, url.queryParameter("code_challenge"))
    // Fresh secrets per login.
    val second = client.begin()
    assertTrue(second.state != start.state && second.nonce != start.nonce && second.verifier != start.verifier)
  }

  @Test
  fun validLoginReturnsSubjectAndPocketIdGroups() = runBlocking {
    val claims = login()
    assertEquals("admin-subject-1", claims.subject)
    assertEquals(listOf("vegan-admins"), claims.groups)
    val request = provider.tokenRequests.single()
    val body = request.body!!.utf8()
    assertTrue("grant_type=authorization_code" in body && "code_verifier=" in body, body)
    assertTrue(request.headers["Authorization"]!!.startsWith("Basic "))
  }

  @Test
  fun groupsAsASingleStringOrAbsent() = runBlocking {
    provider.claims = { claim("groups", "vegan-admins") }
    assertEquals(listOf("vegan-admins"), login().groups)
    provider.claims = { claim("groups", null) }
    assertEquals(emptyList(), login().groups)
    assertEquals(listOf("a", "b"), NimbusOidcClient.groupsOf(listOf("a", 3, "b")))
  }

  @Test
  fun wrongAudienceIsRefused() = assertRefused {
    provider.claims = { audience("someone-else") }
    login()
  }

  @Test
  fun wrongIssuerInTheTokenIsRefused() = assertRefused {
    provider.claims = { issuer("https://evil.example") }
    login()
  }

  @Test
  fun expiredTokenIsRefused() = assertRefused {
    val past = System.currentTimeMillis() - 3_600_000
    provider.claims = { issueTime(Date(past - 600_000)).expirationTime(Date(past)) }
    login()
  }

  @Test
  fun nonceInTheTokenOtherThanTheLoginsIsRefused() = assertRefused {
    provider.claims = { claim("nonce", "replayed-nonce") }
    login()
  }

  @Test
  fun nonceOfAnotherLoginIsRefused() = assertRefused {
    login(nonce = "nonce-of-another-login")
  }

  @Test
  fun badSignatureIsRefused() = assertRefused {
    provider.signingKey = RSAKeyGenerator(2048).keyID("key-1").generate()
    login()
  }

  @Test
  fun wrongVerifierIsRefusedByTheProvider() = assertRefused {
    val start = client.begin()
    val code = provider.authorize(start.url).toHttpUrl().queryParameter("code")!!
    client.complete(code, "a".repeat(43), start.nonce)
  }

  @Test
  fun discoveryIssuerMismatchIsRefused() = assertRefused {
    provider.discoveryIssuer = "https://other-issuer.example"
    client.begin()
  }

  @Test
  fun tokenEndpointOffTheIssuersOriginIsRefused() = assertRefused {
    provider.tokenEndpoint = "https://attacker.example/token"
    client.begin()
  }

  @Test
  fun rotatedKeyIsFetchedOnceTheCacheMayRefresh() = runBlocking {
    login()
    assertEquals(1, provider.jwksRequests.size)
    val rotated = RSAKeyGenerator(2048).keyID("key-2").generate()
    provider.jwks = JWKSet(listOf(provider.key.toPublicJWK(), rotated.toPublicJWK()))
    provider.signingKey = rotated
    // Within the refresh interval the cache is kept, so the unknown key fails.
    assertFailsWith<OidcException> { login() }
    clock.advance(Duration.ofMinutes(2))
    assertEquals("admin-subject-1", login().subject)
    assertEquals(2, provider.jwksRequests.size)
  }

  @Test
  fun issuerClientKeepsThePublicAddressPolicyUnlessAllowed() {
    val issuer = "https://10.0.0.5".toHttpUrl()
    val publicOnly = SafeHttp.forIssuer("test-agent", issuer, privateNetwork = false)
    assertFailsWith<BlockedRequestException> { publicOnly.checkTarget(issuer.resolve("/.well-known/openid-configuration")!!) }
    val private = SafeHttp.forIssuer("test-agent", issuer, privateNetwork = true)
    private.checkTarget(issuer.resolve("/.well-known/openid-configuration")!!)
    // Only the issuer's port.
    assertFailsWith<BlockedRequestException> { private.checkTarget("https://10.0.0.5:8443/".toHttpUrl()) }
  }
}
