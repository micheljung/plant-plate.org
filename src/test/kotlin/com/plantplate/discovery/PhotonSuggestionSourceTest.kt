package com.plantplate.discovery

import com.plantplate.i18n.Lang
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import java.net.InetAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [PhotonSuggestionSource] against a loopback [MockWebServer] through [SafeHttp]'s test seam. */
class PhotonSuggestionSourceTest {
  private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
  private val server = MockWebServer().also { it.start(loopback, 0) }
  private val http = SafeHttp("test-agent", { it == loopback }, setOf(server.port), { error("no DNS in tests") })

  @AfterTest
  fun tearDown() {
    server.close()
  }

  /** The server's URL with the 127.0.0.1 literal (MockWebServer names it `localhost`). */
  private fun url(path: String) = server.url(path).newBuilder().host("127.0.0.1").build()

  private fun source(maxBytes: Long = PhotonSuggestionSource.MAX_RESPONSE_BYTES, through: SafeHttp = http) =
    PhotonSuggestionSource(through, url("/api").toString(), maxBytes)

  private fun json(body: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body(body).build()

  private fun feature(type: String, id: Long, name: String?, street: String? = null, number: String? = null, city: String? = null, country: String = "CH", geometry: String = """{"type":"Point","coordinates":[8.5,47.3]}"""): String {
    val props = listOfNotNull(
      "\"osm_type\":\"$type\"",
      "\"osm_id\":$id",
      "\"osm_key\":\"amenity\"",
      "\"osm_value\":\"restaurant\"",
      name?.let { "\"name\":\"$it\"" },
      street?.let { "\"street\":\"$it\"" },
      number?.let { "\"housenumber\":\"$it\"" },
      city?.let { "\"city\":\"$it\"" },
      "\"countrycode\":\"$country\"",
    ).joinToString(",")
    return """{"type":"Feature","geometry":$geometry,"properties":{$props}}"""
  }

  private fun collection(vararg features: String) = """{"type":"FeatureCollection","features":[${features.joinToString(",")}]}"""

  private fun suggest(query: String = QUERY, lang: Lang = Lang.DE, limit: Int = 6, source: PhotonSuggestionSource = source()) =
    runBlocking { source.suggest(query, lang, limit) }

  /** Every failure: a [DiscoveryException] that never carries the query. */
  private fun assertFailsWithoutQuery(block: () -> Unit): DiscoveryException {
    val e = assertFailsWith<DiscoveryException> { block() }
    // The whole chain: coroutine stack-trace recovery may add a copy of the exception as its cause.
    for (link in generateSequence<Throwable>(e) { it.cause }) {
      assertTrue(link is DiscoveryException, link.toString())
      assertFalse(QUERY in link.message.orEmpty(), link.message)
      assertFalse(QUERY in link.toString(), link.toString())
    }
    return e
  }

  @Test
  fun theRequestIsOneGetWithTheAgreedParameters() {
    server.enqueue(json(collection()))
    suggest(query = "Hiltl Zürich", lang = Lang.EN)
    val request = server.takeRequest()
    assertEquals("GET", request.method)
    assertEquals("test-agent", request.headers["User-Agent"])
    assertEquals("application/json", request.headers["Accept"])
    val url = request.url
    assertEquals("/api", url.encodedPath)
    assertEquals(listOf("Hiltl Zürich"), url.queryParameterValues("q"))
    assertEquals(listOf("15"), url.queryParameterValues("limit"))
    assertEquals(listOf("en"), url.queryParameterValues("lang"))
    assertEquals(listOf("amenity:restaurant", "amenity:cafe", "amenity:fast_food"), url.queryParameterValues("osm_tag"))
    assertEquals(listOf("CH", "DE"), url.queryParameterValues("countrycode"))
    assertNull(url.queryParameter("bbox"))
    assertEquals(setOf("q", "limit", "lang", "osm_tag", "countrycode"), url.queryParameterNames)
    server.enqueue(json(collection()))
    suggest(lang = Lang.DE)
    assertEquals(listOf("de"), server.takeRequest().url.queryParameterValues("lang"))
  }

  @Test
  fun featuresBecomeSuggestionsAndOtherCountriesAreDropped() {
    server.enqueue(
      json(
        collection(
          feature("N", 4941865455, "Hiltl am Strand", "Mythenquai", "95", "Zürich"),
          feature("W", 12, "Hiltl Berlin", city = "Berlin", country = "DE"),
          feature("R", 13, "Hiltl Wien", city = "Wien", country = "AT"),
          feature("N", 14, null, city = "Zürich"),
          feature("X", 15, "Bad type"),
          feature("N", 0, "Zero id"),
          feature("N", 16, "Lower case", country = "ch"),
          feature("N", 17, "No street number", "Seestrasse"),
        ),
      ),
    )
    assertEquals(
      listOf(
        Suggestion(OsmRef(OsmRef.Type.N, 4941865455), "Hiltl am Strand", "Mythenquai 95", "Zürich", Country.CH, 47.3, 8.5),
        Suggestion(OsmRef(OsmRef.Type.W, 12), "Hiltl Berlin", null, "Berlin", Country.DE, 47.3, 8.5),
        Suggestion(OsmRef(OsmRef.Type.N, 16), "Lower case", null, null, Country.CH, 47.3, 8.5),
        Suggestion(OsmRef(OsmRef.Type.N, 17), "No street number", "Seestrasse", null, Country.CH, 47.3, 8.5),
      ),
      suggest(limit = 10),
    )
  }

  @Test
  fun coordinatesAreRoundedAndAnInvalidGeometryKeepsTheRow() {
    val geometries = listOf(
      """{"type":"Point","coordinates":[8.541694444,47.376888888]}""",
      """null""",
      """{"type":"Polygon","coordinates":[[[8.5,47.3]]]}""",
      """{"type":"Point","coordinates":["8.5","47.3"]}""",
      """{"type":"Point","coordinates":[8.5]}""",
      """{"type":"Point","coordinates":[181,47.3]}""",
      """{"type":"Point","coordinates":[8.5,91]}""",
    )
    server.enqueue(json(collection(*geometries.mapIndexed { i, g -> feature("N", i + 1L, "Place $i", geometry = g) }.toTypedArray())))
    val rows = suggest(limit = 10)
    assertEquals(7, rows.size)
    assertEquals(47.37689, rows[0].lat)
    assertEquals(8.54169, rows[0].lon)
    for (row in rows.drop(1)) {
      assertNull(row.lat)
      assertNull(row.lon)
    }
  }

  @Test
  fun duplicatesCollapseButChainBranchesOnOtherStreetsStay() {
    val branches = (1..8).map { feature("N", it.toLong(), "Starbucks", "Strasse $it", city = "Zürich") }
    val sameRefAgain = feature("N", 1, "Starbucks", "Strasse 1", city = "Zürich")
    val sameRowOtherRef = feature("N", 99, "Starbucks", "Strasse 2", city = "Zürich")
    server.enqueue(json(collection(*(branches + sameRefAgain + sameRowOtherRef).toTypedArray())))
    val rows = suggest(limit = 15)
    assertEquals((1..8).map { OsmRef(OsmRef.Type.N, it.toLong()) }, rows.map { it.ref })
    assertEquals(8, rows.map { it.street }.distinct().size)
  }

  @Test
  fun rowsAreTruncatedToTheLimit() {
    server.enqueue(json(collection(*(1..10).map { feature("N", it.toLong(), "Place $it") }.toTypedArray())))
    assertEquals(6, suggest(limit = 6).size)
  }

  @Test
  fun anEmptyCollectionIsAnEmptyList() {
    server.enqueue(json(collection()))
    assertEquals(emptyList(), suggest())
    server.enqueue(json("{}"))
    assertEquals(emptyList(), suggest())
  }

  @Test
  fun httpErrorsAreDiscoveryExceptions() {
    for (code in listOf(400, 429, 500, 503)) {
      server.enqueue(MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body("{}").build())
      assertEquals("photon HTTP $code", assertFailsWithoutQuery { suggest() }.message)
    }
  }

  @Test
  fun aRedirectIsNotFollowed() {
    server.enqueue(MockResponse.Builder().code(302).addHeader("Location", url("/elsewhere?q=$QUERY").toString()).build())
    assertEquals("photon HTTP 302", assertFailsWithoutQuery { suggest() }.message)
    assertEquals(1, server.requestCount)
  }

  @Test
  fun onlyJsonIsAccepted() {
    server.enqueue(MockResponse.Builder().addHeader("Content-Type", "text/html").body("<html>$QUERY</html>").build())
    assertEquals("photon not JSON", assertFailsWithoutQuery { suggest() }.message)
    server.enqueue(MockResponse.Builder().addHeader("Content-Type", "application/json; charset=utf-8").body(collection()).build())
    assertEquals(emptyList(), suggest())
  }

  @Test
  fun malformedJsonIsADiscoveryException() {
    for (body in listOf("not json $QUERY", "[]", """{"features":{}}""", """{"features":[1]}""")) {
      server.enqueue(json(body))
      assertEquals("photon response unreadable", assertFailsWithoutQuery { suggest() }.message, body)
    }
  }

  @Test
  fun aBodyAboveTheCapFails() {
    server.enqueue(json(collection(*(1..50).map { feature("N", it.toLong(), "Place $it") }.toTypedArray())))
    assertEquals("photon response too large", assertFailsWithoutQuery { suggest(source = source(maxBytes = 1024)) }.message)
  }

  @Test
  fun aRefusedConnectionIsADiscoveryException() {
    val dead = MockWebServer().also { it.start(loopback, 0) }
    val deadUrl = dead.url("/api").newBuilder().host("127.0.0.1").build().toString()
    val deadHttp = SafeHttp("test-agent", { it == loopback }, setOf(dead.port), { error("no DNS in tests") })
    dead.close()
    val e = assertFailsWithoutQuery { suggest(source = PhotonSuggestionSource(deadHttp, deadUrl, 1024)) }
    assertTrue(e.message!!.startsWith("photon unreachable ("), e.message)
  }

  @Test
  fun aBlockedTargetIsADiscoveryExceptionAndNothingIsSent() {
    val refusing = SafeHttp("test-agent", { false }, setOf(server.port), { error("no DNS in tests") })
    val e = assertFailsWithoutQuery { suggest(source = source(through = refusing)) }
    assertEquals("photon unreachable (BlockedRequestException)", e.message)
    assertEquals(0, server.requestCount)
  }

  @Test
  fun suggestionsAndRefsPrintOnlyTheirTypeName() {
    val ref = OsmRef(OsmRef.Type.N, 4941865455)
    assertEquals("OsmRef", ref.toString())
    assertEquals("Suggestion", Suggestion(ref, QUERY, "Mythenquai 95", "Zürich", Country.CH).toString())
    assertEquals("N4941865455", ref.code)
  }

  @Test
  fun osmRefsParseStrictly() {
    assertEquals(OsmRef(OsmRef.Type.N, 123), OsmRef.parse("N123"))
    assertEquals(OsmRef(OsmRef.Type.W, 1), OsmRef.parse("W1"))
    assertEquals(OsmRef(OsmRef.Type.R, 999_999_999_999), OsmRef.parse("R999999999999"))
    for (bad in listOf(null, "", "N", "N0", "N0123", "n123", "X123", "N-1", "N 123", " N123", "N123 ", "N1234567890123", "node/123", "N12a")) {
      assertNull(OsmRef.parse(bad), bad.toString())
    }
  }

  private companion object {
    const val QUERY = "Hiltl"
  }
}
