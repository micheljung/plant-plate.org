package com.plantplate.plugins

import com.plantplate.discovery.OsmPlace
import com.plantplate.discovery.OsmRef
import com.plantplate.support.TestModule
import com.plantplate.support.install
import com.plantplate.support.lookup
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

/** A lookup without a usable pick gets a 400 page; nothing is searched, charged, echoed or stored. */
class LookupValidationTest {
  private val t = TestModule(
    "LOOKUP_RATE_LIMIT_PER_HOUR" to "1000",
    "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "1000",
    "LOOKUP_GLOBAL_PER_HOUR" to "1",
  )

  @AfterTest
  fun tearDown() = t.close()

  private data class Case(val osm: String?, val name: String?)

  @Test
  fun noOrAnInvalidPickGets400WithoutSearchOrCharge() = testApplication {
    install(t)
    val cases = listOf(
      Case(null, "Hiltl"),
      Case("", "Hiltl"),
      Case(null, null),
      Case("", "Restaurant \"Bar\""),
      Case(null, "<script>Restaurant"),
      Case("", "Zq7typed; out;"),
      Case("x", "Hiltl"),
      Case("N", "Hiltl"),
      Case("n1", "Hiltl"),
      Case("N01", "Hiltl"),
      Case("N1234567890123", "Hiltl"),
      Case("node/1", "Hiltl"),
      Case("N1\"]; out;", "Hiltl"),
    )
    for (case in cases) {
      val response = lookup(osm = case.osm, name = case.name)
      assertEquals(HttpStatusCode.BadRequest, response.status, case.toString())
      val body = response.bodyAsText()
      assertTrue("Please pick a suggestion" in body, case.toString())
      assertTrue("null" !in body, case.toString())
      assertTrue("estaurant" !in body && "Zq7typed" !in body, case.toString())
      assertFalse("node/1" in body, case.toString())
      assertTrue("href=\"/impressum\"" in body && "href=\"/privacy\"" in body)
    }
    assertEquals(0, t.placeSource.findByIdCalls.get())
    val metrics = client.get("/metrics-micrometer").bodyAsText()
    assertTrue("lookup_total{outcome=\"no_pick\"} 6.0" in metrics, metrics)
    assertTrue("lookup_resolve_total{outcome=\"invalid\"} 7.0" in metrics, metrics)
    // The one global unit is still there.
    t.seedPick()
    assertEquals(HttpStatusCode.OK, lookup(osm = "N1").status)
    assertEquals(1, t.placeSource.findByIdCalls.get())
    assertEquals(0, t.rowCount())
  }

  @Test
  fun theHoneypotGetsAnEmptyNotFoundPageByteForByte() = testApplication {
    install(t)
    // A resolve of an unknown object: the empty not-found page.
    val real = lookup(osm = "N9").bodyAsBytes()
    t.placeSource.byId[OsmRef.parse("N1")!!] = OsmPlace("node/1", "Hiltl", "https://foo.ch", null)
    for (case in listOf(Case("N1", "Hiltl"), Case(null, null), Case("x\"", "x\""))) {
      val response = lookup(osm = case.osm, name = case.name, website = "https://spam.example")
      assertEquals(HttpStatusCode.OK, response.status)
      assertContentEquals(real, response.bodyAsBytes(), case.toString())
    }
    // Checked before the origin, too.
    val foreign = lookup(osm = "N1", website = "x", headers = mapOf("Origin" to "https://evil.ch"))
    assertContentEquals(real, foreign.bodyAsBytes())
    assertEquals(1, t.placeSource.findByIdCalls.get(), "only the real lookup searched")
  }

  @Test
  fun aForeignOriginIs403() = testApplication {
    install(t)
    t.seedPick()
    for (headers in listOf(mapOf("Origin" to "https://evil.ch"), mapOf("Origin" to "null"), mapOf("Referer" to "https://evil.ch/form"))) {
      assertEquals(HttpStatusCode.Forbidden, lookup(osm = "N1", headers = headers).status, headers.toString())
      assertEquals(HttpStatusCode.Forbidden, lookup(osm = null, headers = headers).status, headers.toString())
    }
    assertEquals(HttpStatusCode.OK, lookup(osm = "N1", headers = mapOf("Origin" to "https://plant-plate.test")).status)
    assertEquals(1, t.placeSource.findByIdCalls.get())
  }
}
