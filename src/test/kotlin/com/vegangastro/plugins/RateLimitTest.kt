package com.vegangastro.plugins

import com.vegangastro.support.TestModule
import com.vegangastro.support.install
import com.vegangastro.support.submit
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** AC 4: per-client rate limit on POST /submit, keyed by [clientKey]. */
class RateLimitTest {
  private var t: TestModule? = null

  @AfterTest
  fun tearDown() {
    t?.close()
  }

  private fun module(vararg overrides: Pair<String, String>) =
    TestModule("RATE_LIMIT_PER_HOUR" to "2", *overrides).also { t = it }

  /** A honeypot submit: always 200 when not limited, and it never creates a row. */
  private suspend fun ApplicationTestBuilder.hit(xff: String? = null): HttpStatusCode =
    submit("info@restaurant.ch", website = "bot", headers = xff?.let { mapOf("X-Forwarded-For" to it) } ?: emptyMap()).status

  @Test
  fun clientKeyVectors() {
    assertEquals("203.0.113.7", clientKey("203.0.113.7"))
    assertEquals("203.0.113.7", clientKey("203.0.113.7:51234"))
    assertEquals("203.0.113.7", clientKey("::ffff:203.0.113.7"))
    assertEquals("203.0.113.7", clientKey("[::ffff:203.0.113.7]:443"))
    assertEquals("203.0.113.7", clientKey("::FFFF:cb00:7107"))
    assertEquals("2001:db8:0:0::/64", clientKey("[2001:db8::1]:443"))
    assertEquals(clientKey("[2001:db8::1]:443"), clientKey("2001:db8::2"))
    assertEquals(clientKey("2001:db8::1"), clientKey("2001:0DB8:0000:0000:ffff:1:2:3"))
    assertEquals("2001:db8:0:1::/64", clientKey("2001:db8:0:1::5%eth0"))
    assertTrue(clientKey("2001:db8:0:1::5") != clientKey("2001:db8::5"))
    assertEquals("0:0:0:0::/64", clientKey("::1"))
    assertEquals("localhost", clientKey("localhost"))
    for (raw in listOf("example.com", "256.1.1.1", "1.2.3", "1.2.3.4.5", "2001:db8::1::2", "1:2:3:4:5:6:7:8:9", "[::1", "-1::", "")) {
      assertEquals(raw, clientKey(raw), raw)
    }
  }

  @Test
  fun requestOverTheLimitGets429AndAnotherKeyIsUnaffected() = testApplication {
    install(module("TRUST_FORWARDED_HEADERS" to "true"))
    assertEquals(HttpStatusCode.OK, hit("198.51.100.1"))
    assertEquals(HttpStatusCode.OK, hit("198.51.100.1"))
    val limited = submit("info@restaurant.ch", website = "bot", headers = mapOf("X-Forwarded-For" to "198.51.100.1"))
    assertEquals(HttpStatusCode.TooManyRequests, limited.status)
    val body = limited.bodyAsText()
    assertTrue("Too many requests" in body)
    assertTrue("href=\"/impressum\"" in body && "href=\"/privacy\"" in body)
    assertEquals(HttpStatusCode.OK, hit("198.51.100.2"))
    // Same /64 shares a bucket.
    assertEquals(HttpStatusCode.OK, hit("2001:db8::1"))
    assertEquals(HttpStatusCode.OK, hit("2001:db8::2"))
    assertEquals(HttpStatusCode.TooManyRequests, hit("2001:db8::3"))
  }

  @Test
  fun forwardedHeaderIsIgnoredByDefault() = testApplication {
    install(module())
    assertEquals(HttpStatusCode.OK, hit("198.51.100.1"))
    assertEquals(HttpStatusCode.OK, hit("198.51.100.2"))
    assertEquals(HttpStatusCode.TooManyRequests, hit("198.51.100.3"))
    assertEquals(HttpStatusCode.TooManyRequests, hit())
  }

  @Test
  fun spoofedLeadingForwardedEntryIsIgnoredWhenTrusted() = testApplication {
    install(module("TRUST_FORWARDED_HEADERS" to "true", "TRUSTED_PROXY_COUNT" to "1"))
    assertEquals(HttpStatusCode.OK, hit("10.0.0.1, 198.51.100.9"))
    assertEquals(HttpStatusCode.OK, hit("10.0.0.2, 198.51.100.9"))
    assertEquals(HttpStatusCode.TooManyRequests, hit("10.0.0.3, 198.51.100.9"))
    assertEquals(HttpStatusCode.OK, hit("198.51.100.10"))
  }

  @Test
  fun onlySubmitIsLimited() = testApplication {
    install(module())
    repeat(2) { hit() }
    assertEquals(HttpStatusCode.TooManyRequests, hit())
    repeat(5) { assertEquals(HttpStatusCode.OK, client.get("/").status) }
  }
}
