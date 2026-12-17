package com.plantplate.plugins

import com.plantplate.discovery.Country
import com.plantplate.discovery.DiscoveryException
import com.plantplate.discovery.OsmRef
import com.plantplate.discovery.Suggestion
import com.plantplate.i18n.Lang
import com.plantplate.support.FakeSuggestionSource
import com.plantplate.support.TestModule
import com.plantplate.support.install
import com.plantplate.support.lookup
import com.plantplate.support.suggest
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.awaitCancellation
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `POST /suggest` with a [FakeSuggestionSource]: success, empty, failures, limits and the fallback JSON. */
class SuggestTest {
  private val modules = mutableListOf<TestModule>()

  private fun module(vararg overrides: Pair<String, String>): TestModule = TestModule(*overrides).also { t ->
    modules += t
    t.suggestions.items = listOf(
      Suggestion(OsmRef.parse("N4941865455")!!, "Hiltl am Strand", "Mythenquai 95", "Zürich", Country.CH, 47.37689, 8.54169),
      Suggestion(OsmRef.parse("W77")!!, "Hiltl Berlin", null, null, Country.DE),
    )
  }

  @AfterTest
  fun tearDown() = modules.forEach { it.close() }

  private suspend fun ApplicationTestBuilder.metrics(): String = client.get("/metrics-micrometer").bodyAsText()

  private fun items(body: String) = Json.parseToJsonElement(body).jsonObject["items"]!!.jsonArray.map { it.jsonObject }

  private suspend fun ApplicationTestBuilder.assertFallback(response: HttpResponse, status: HttpStatusCode) {
    assertEquals(status, response.status)
    assertEquals(ContentType.Application.Json, response.contentType()?.withoutParameters())
    assertEquals(JsonObject(mapOf("fallback" to JsonPrimitive(true))), Json.parseToJsonElement(response.bodyAsText()))
    assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
  }

  @Test
  fun suggestionsAreReturnedAsJsonWithoutCookieOrCaching() = testApplication {
    val t = module()
    install(t)
    val response = suggest("Hil")
    assertEquals(HttpStatusCode.OK, response.status)
    assertEquals(ContentType.Application.Json, response.contentType()?.withoutParameters())
    assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
    assertNull(response.headers[HttpHeaders.SetCookie])
    val rows = items(response.bodyAsText())
    assertEquals(2, rows.size)
    assertEquals(
      mapOf("ref" to "N4941865455", "name" to "Hiltl am Strand", "street" to "Mythenquai 95", "city" to "Zürich", "country" to "CH", "lat" to "47.37689", "lon" to "8.54169"),
      rows[0].mapValues { it.value.jsonPrimitive.content },
    )
    assertEquals(mapOf("ref" to "W77", "name" to "Hiltl Berlin", "country" to "DE"), rows[1].mapValues { it.value.jsonPrimitive.content })
    assertEquals(listOf(FakeSuggestionSource.Query("Hil", Lang.EN, t.config.suggestMaxRows)), t.suggestions.queries)
    assertTrue("suggest_total{outcome=\"ok\"}" in metrics())
  }

  @Test
  fun theUiLanguageSelectsPhotonsLanguageAndRowsAreCappedAtMaxRows() = testApplication {
    val t = module("SUGGEST_MAX_ROWS" to "1")
    install(t)
    t.suggestions.items = t.suggestions.items + t.suggestions.items
    assertEquals(1, items(suggest("Hil", path = "/suggest?lang=de").bodyAsText()).size)
    assertEquals(FakeSuggestionSource.Query("Hil", Lang.DE, 1), t.suggestions.queries.single())
  }

  @Test
  fun curlyPunctuationIsAcceptedAndSentStraight() = testApplication {
    val t = module()
    install(t)
    assertEquals(HttpStatusCode.OK, suggest("  L’Osteria – Centro ").status)
    assertEquals("L'Osteria - Centro", t.suggestions.queries.single().query)
  }

  @Test
  fun anEmptyResultIsAnEmptyList() = testApplication {
    val t = module()
    install(t)
    t.suggestions.items = emptyList()
    val response = suggest("Zzzz")
    assertEquals(HttpStatusCode.OK, response.status)
    assertEquals(emptyList(), items(response.bodyAsText()))
    assertTrue("suggest_total{outcome=\"empty\"}" in metrics())
  }

  @Test
  fun aSourceFailureIsTheFallbackNeverA500() = testApplication {
    val t = module()
    install(t)
    // The messages PhotonSuggestionSource produces for connection refused and a blocked target.
    t.suggestions
      .then { throw DiscoveryException("photon unreachable (ConnectException)") }
      .then { throw DiscoveryException("photon unreachable (BlockedRequestException)") }
      .then { throw DiscoveryException("photon HTTP 503") }
    repeat(3) { assertFallback(suggest("Hil"), HttpStatusCode.ServiceUnavailable) }
    assertTrue("suggest_total{outcome=\"error\"} 3.0" in metrics(), metrics())
  }

  @Test
  fun anUnexpectedSourceExceptionIsTheFallbackNeverA500() = testApplication {
    val t = module()
    install(t)
    t.suggestions
      .then { throw IllegalStateException("unexpected") }
      .then { throw java.io.IOException("raw") }
    repeat(2) { assertFallback(suggest("Hil"), HttpStatusCode.ServiceUnavailable) }
    assertTrue("suggest_total{outcome=\"error\"} 2.0" in metrics(), metrics())
    // The next request is served normally.
    assertEquals(HttpStatusCode.OK, suggest("Hil").status)
  }

  @Test
  fun aSourceThatNeverAnswersTimesOutIntoTheFallback() = testApplication {
    val t = module("SUGGEST_TIMEOUT_SECONDS" to "1")
    install(t)
    t.suggestions.then { awaitCancellation() }
    val started = System.nanoTime()
    assertFallback(suggest("Hil"), HttpStatusCode.ServiceUnavailable)
    assertTrue(System.nanoTime() - started < 5_000_000_000, "bounded by SUGGEST_TIMEOUT_SECONDS")
    assertTrue("suggest_total{outcome=\"timeout\"}" in metrics())
  }

  @Test
  fun eitherBudgetAtZeroPausesSuggestionsWithoutCallingTheSource() {
    for (env in listOf("SUGGEST_GLOBAL_PER_HOUR" to "0", "LOOKUP_GLOBAL_PER_HOUR" to "0")) {
      val t = module(env)
      testApplication {
        install(t)
        assertFallback(suggest("Hil"), HttpStatusCode.ServiceUnavailable)
        assertEquals(0, t.suggestions.calls.get(), env.first)
        assertTrue("suggest_total{outcome=\"paused\"} 1.0" in metrics(), env.first)
      }
    }
  }

  @Test
  fun theGlobalBudgetCapsCallsToTheSource() = testApplication {
    val t = module("SUGGEST_GLOBAL_PER_HOUR" to "2")
    install(t)
    repeat(2) { assertEquals(HttpStatusCode.OK, suggest("Hil").status) }
    assertFallback(suggest("Hil"), HttpStatusCode.ServiceUnavailable)
    assertEquals(2, t.suggestions.calls.get())
    assertTrue("suggest_total{outcome=\"global_limited\"}" in metrics())
    // A new hour, a new budget.
    t.clock.advance(Duration.ofHours(1))
    assertEquals(HttpStatusCode.OK, suggest("Hil").status)
  }

  @Test
  fun shortOrInvalidQueriesAre400WithoutCallingTheSource() = testApplication {
    val t = module()
    install(t)
    for (q in listOf(null, "", "Hi", "  Hi  ", "Hil<b>", "x".repeat(101))) assertFallback(suggest(q), HttpStatusCode.BadRequest)
    assertEquals(0, t.suggestions.calls.get())
    assertTrue("suggest_total{outcome=\"invalid\"}" in metrics())
    // Three code points are enough, also outside ASCII.
    assertEquals(HttpStatusCode.OK, suggest("Café").status)
    assertEquals(HttpStatusCode.OK, suggest("Äöü").status)
  }

  @Test
  fun crossOriginRequestsAreForbidden() = testApplication {
    val t = module()
    install(t)
    for (headers in listOf(
      mapOf(HttpHeaders.Origin to "https://evil.example"),
      mapOf(HttpHeaders.Referrer to "https://evil.example/page"),
      mapOf("Sec-Fetch-Site" to "cross-site"),
      mapOf("Sec-Fetch-Site" to "same-site"),
    )) {
      assertFallback(suggest("Hil", headers = headers), HttpStatusCode.Forbidden)
    }
    assertEquals(0, t.suggestions.calls.get())
    assertTrue("suggest_total{outcome=\"forbidden\"}" in metrics())
    val own = mapOf(HttpHeaders.Origin to "https://plant-plate.test", "Sec-Fetch-Site" to "same-origin")
    assertEquals(HttpStatusCode.OK, suggest("Hil", headers = own).status)
  }

  @Test
  fun thePerClientLimitGives429AndOtherClientsAreUnaffected() = testApplication {
    val t = module("TRUST_FORWARDED_HEADERS" to "true", "SUGGEST_RATE_LIMIT_PER_HOUR" to "2", "SUGGEST_NET_RATE_LIMIT_PER_HOUR" to "100")
    install(t)
    val a = mapOf("X-Forwarded-For" to "198.51.100.1")
    repeat(2) { assertEquals(HttpStatusCode.OK, suggest("Hil", headers = a).status) }
    val limited = suggest("Hil", headers = a)
    assertEquals(HttpStatusCode.TooManyRequests, limited.status)
    assertFalse("<script" in limited.bodyAsText())
    assertEquals(HttpStatusCode.OK, suggest("Hil", headers = mapOf("X-Forwarded-For" to "198.51.100.2")).status)
    assertEquals(3, t.suggestions.calls.get())
    // The lookup limit is separate.
    assertEquals(HttpStatusCode.OK, lookup(osm = "N1", website = "bot", headers = a).status)
  }

  @Test
  fun thePerNetworkLimitGives429AcrossClientsOfOneNetwork() = testApplication {
    val t = module("TRUST_FORWARDED_HEADERS" to "true", "SUGGEST_RATE_LIMIT_PER_HOUR" to "100", "SUGGEST_NET_RATE_LIMIT_PER_HOUR" to "3")
    install(t)
    for (host in 1..3) assertEquals(HttpStatusCode.OK, suggest("Hil", headers = mapOf("X-Forwarded-For" to "198.51.100.$host")).status)
    assertEquals(HttpStatusCode.TooManyRequests, suggest("Hil", headers = mapOf("X-Forwarded-For" to "198.51.100.4")).status)
    assertEquals(HttpStatusCode.OK, suggest("Hil", headers = mapOf("X-Forwarded-For" to "203.0.113.1")).status)
  }

  @Test
  fun theDefaultLimitsAreTheAgreedOnes() {
    val t = module()
    assertEquals(120, t.config.suggestRateLimitPerHour)
    assertEquals(360, t.config.suggestNetRateLimitPerHour)
    assertEquals(1800, t.config.suggestGlobalPerHour)
    assertEquals(6, t.config.suggestMaxRows)
    assertEquals(3, MIN_SUGGEST_QUERY)
  }
}
