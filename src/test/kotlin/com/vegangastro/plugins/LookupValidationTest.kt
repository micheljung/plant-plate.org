package com.vegangastro.plugins

import com.vegangastro.discovery.OsmPlace
import com.vegangastro.support.TestModule
import com.vegangastro.support.install
import com.vegangastro.support.lookup
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Plan AC 3: invalid lookups get a 400 page; nothing is searched, charged, echoed or stored. */
class LookupValidationTest {
  private val t = TestModule(
    "LOOKUP_RATE_LIMIT_PER_HOUR" to "1000",
    "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "1000",
    "LOOKUP_GLOBAL_PER_HOUR" to "1",
  )

  @AfterTest
  fun tearDown() = t.close()

  private data class Case(val name: String?, val city: String?, val country: String? = "CH", val language: String? = "de")

  @Test
  fun invalidInputGets400WithoutSearchOrCharge() = testApplication {
    install(t)
    val cases = listOf(
      Case(null, "Zürich"),
      Case("", "Zürich"),
      Case("   ", "Zürich"),
      Case("a".repeat(101), "Zürich"),
      Case("Restaurant \"Bar\"", "Zürich"),
      Case("Restaurant\\Bar", "Zürich"),
      Case("Restaurant; out;", "Zürich"),
      Case("<script>Restaurant", "Zürich"),
      Case("Restaurant*", "Zürich"),
      Case("Hiltl", null),
      Case("Hiltl", ""),
      Case("Hiltl", "Zürich 1"),
      Case("Hiltl", "Zürich\"]; out;"),
      Case("Hiltl", "Z".repeat(81)),
      Case("Hiltl", "Zürich", country = null),
      Case("Hiltl", "Zürich", country = "FR"),
      Case("Hiltl", "Zürich", country = "ch"),
      Case("Hiltl", "Zürich", language = null),
      Case("Hiltl", "Zürich", language = "fr"),
    )
    for (case in cases) {
      val response = lookup(case.name, case.city, case.country, case.language)
      assertEquals(HttpStatusCode.BadRequest, response.status, case.toString())
      val body = response.bodyAsText()
      assertTrue("Invalid input" in body, case.toString())
      assertTrue("null" !in body, case.toString())
      assertTrue("estaurant" !in body, case.toString())
      case.city?.takeIf { it.isNotBlank() && it != "Zürich" }?.let { assertFalse(it in body, case.toString()) }
      assertTrue("href=\"/impressum\"" in body && "href=\"/privacy\"" in body)
    }
    assertEquals(0, t.placeSource.findByNameCalls.get())
    assertTrue("lookup_total{outcome=\"invalid\"} ${cases.size}.0" in client.get("/metrics-micrometer").bodyAsText())
    // The one global unit is still there.
    assertEquals(HttpStatusCode.OK, lookup().status)
    assertEquals(1, t.placeSource.searches.size)
    assertEquals(0, t.rowCount())
  }

  @Test
  fun curlyPunctuationIsAcceptedAndSearchedStraight() = testApplication {
    install(t)
    assertEquals(HttpStatusCode.OK, lookup(name = "  L’Osteria – Centro ").status)
    assertEquals("L'Osteria - Centro", t.placeSource.searches.single().name)
  }

  @Test
  fun theHoneypotGetsAnEmptyNotFoundPageByteForByte() = testApplication {
    install(t)
    val real = lookup().bodyAsBytes()
    t.placeSource.places = listOf(OsmPlace("node/1", "Hiltl", "https://foo.ch", null))
    for (case in listOf(Case("Hiltl", "Zürich"), Case(null, null, null, null), Case("x\"", "1"))) {
      val response = lookup(case.name, case.city, case.country, case.language, website = "https://spam.example")
      assertEquals(HttpStatusCode.OK, response.status)
      assertContentEquals(real, response.bodyAsBytes(), case.toString())
    }
    // Checked before the origin, too.
    val foreign = lookup(website = "x", headers = mapOf("Origin" to "https://evil.ch"))
    assertContentEquals(real, foreign.bodyAsBytes())
    assertEquals(1, t.placeSource.findByNameCalls.get(), "only the real lookup searched")
  }

  @Test
  fun aForeignOriginIs403() = testApplication {
    install(t)
    for (headers in listOf(mapOf("Origin" to "https://evil.ch"), mapOf("Origin" to "null"), mapOf("Referer" to "https://evil.ch/form"))) {
      assertEquals(HttpStatusCode.Forbidden, lookup(headers = headers).status, headers.toString())
    }
    assertEquals(HttpStatusCode.OK, lookup(headers = mapOf("Origin" to "https://vegan-gastro.test")).status)
    assertEquals(1, t.placeSource.findByNameCalls.get())
  }
}
