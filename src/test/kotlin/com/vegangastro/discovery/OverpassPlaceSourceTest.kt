package com.vegangastro.discovery

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import java.net.InetAddress
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OverpassPlaceSourceTest {
  private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
  private val server = MockWebServer().also { it.start(loopback, 0) }
  private val http = SafeHttp("test-agent", { it == loopback }, setOf(server.port), { error("no DNS in tests") })

  @AfterTest
  fun tearDown() {
    server.close()
  }

  /** The server's URL with the 127.0.0.1 literal (MockWebServer names it `localhost`). */
  private fun url(path: String) = server.url(path).newBuilder().host("127.0.0.1").build()

  private fun source(maxBytes: Long = OverpassPlaceSource.MAX_RESPONSE_BYTES) =
    OverpassPlaceSource(http, url("/api/interpreter").toString(), maxBytes)

  private fun json(body: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body(body).build()

  private fun fixture(name: String): String =
    requireNotNull(javaClass.getResource("/overpass/$name")) { name }.readText()

  private fun queryOf(request: RecordedRequest): String {
    val form = request.body!!.utf8()
    assertTrue(form.startsWith("data="), form)
    return URLDecoder.decode(form.removePrefix("data="), Charsets.UTF_8)
  }

  private fun find(country: Country, city: String, region: String? = null) = runBlocking { source().find(country, city, region) }

  @Test
  fun queriesMatchTheCheckedInFixturesByteForByte() {
    repeat(3) { server.enqueue(json("""{"elements":[]}""")) }
    find(Country.CH, "Bern")
    assertEquals(fixture("ch-bern.overpassql"), queryOf(server.takeRequest()))
    find(Country.DE, "München")
    assertEquals(fixture("de-muenchen.overpassql"), queryOf(server.takeRequest()))
    find(Country.CH, "Biel/Bienne", region = "Bern")
    assertEquals(fixture("ch-biel-bienne-in-bern.overpassql"), queryOf(server.takeRequest()))
  }

  @Test
  fun requestIsAPostWithUserAgentAndJsonAccept() {
    server.enqueue(json("""{"elements":[]}"""))
    find(Country.CH, "Bern")
    val request = server.takeRequest()
    assertEquals("POST", request.method)
    assertEquals("test-agent", request.headers["User-Agent"])
    assertEquals("application/json", request.headers["Accept"])
  }

  @Test
  fun namesWithAllowedPunctuationAppearVerbatimInsideTheQuotedName() {
    for (name in listOf("St. Gallen", "L'Abbaye", "Biel/Bienne", "Frankfurt (Oder)", "Garmisch-Partenkirchen")) {
      assertTrue(overpassQuery(Country.CH, name, null).contains("[\"name\"=\"$name\"]->.a;"), name)
    }
    assertTrue(overpassQuery(Country.CH, "Bern", "Bern").contains("[\"name:de\"=\"Bern\"];)->.r;"))
  }

  @Test
  fun namesAreNfcNormalisedAndTrimmed() {
    assertEquals("München", PlaceName.normalize("  München "))
    assertTrue(overpassQuery(Country.DE, "München", null).contains("[\"name\"=\"München\"]"))
  }

  @Test
  fun injectedNamesNeverReachTheServer() {
    for (name in listOf("\"]; out;", "Bern\\", "Bern\"", "Bern;", "Bern[x]", "", " ", "a".repeat(81), "Bern\nout;")) {
      assertNull(PlaceName.normalize(name), name)
      val e = assertFailsWith<DiscoveryException>(name) { find(Country.CH, name) }
      assertEquals("City or region contains characters that are not allowed", e.message)
      assertFailsWith<DiscoveryException>(name) { find(Country.CH, "Bern", region = name) }
    }
    assertEquals(0, server.requestCount)
  }

  @Test
  fun elementsBecomePlaces() {
    server.enqueue(
      json(
        """
        {"elements":[
          {"type":"node","id":1,"tags":{"name":"Rössli","website":"https://roessli.ch","email":"info@roessli.ch"}},
          {"type":"way","id":2,"tags":{"name":"Bären","contact:website":"https://baeren.ch","contact:email":"kontakt@baeren.ch"}},
          {"type":"relation","id":3,"tags":{"amenity":"cafe"}},
          {"type":"node","id":4}
        ]}
        """.trimIndent(),
      ),
    )
    assertEquals(
      listOf(
        OsmPlace("node/1", "Rössli", "https://roessli.ch", "info@roessli.ch"),
        OsmPlace("way/2", "Bären", "https://baeren.ch", "kontakt@baeren.ch"),
        OsmPlace("relation/3", null, null, null),
        OsmPlace("node/4", null, null, null),
      ),
      find(Country.CH, "Bern"),
    )
  }

  @Test
  fun httpErrorsBecomeReadableFailures() {
    server.enqueue(MockResponse.Builder().code(429).build())
    assertTrue(assertFailsWith<DiscoveryException> { find(Country.CH, "Bern") }.message!!.contains("429"))
    server.enqueue(MockResponse.Builder().code(504).build())
    assertTrue(assertFailsWith<DiscoveryException> { find(Country.CH, "Bern") }.message!!.contains("narrow the search"))
    server.enqueue(MockResponse.Builder().code(500).build())
    assertEquals("Overpass returned HTTP 500", assertFailsWith<DiscoveryException> { find(Country.CH, "Bern") }.message)
    assertEquals(3, server.requestCount, "no automatic retry")
  }

  @Test
  fun onlyJsonIsAccepted() {
    server.enqueue(MockResponse.Builder().addHeader("Content-Type", "text/html").body("<html>error</html>").build())
    assertEquals("Overpass returned an unexpected content type", assertFailsWith<DiscoveryException> { find(Country.CH, "Bern") }.message)
  }

  @Test
  fun malformedJsonAndRuntimeErrorsFailReadably() {
    server.enqueue(json("{not json"))
    assertEquals("Could not read the Overpass response", assertFailsWith<DiscoveryException> { find(Country.CH, "Bern") }.message)
    server.enqueue(json("""{"elements":[],"remark":"runtime error: Query timed out in \"query\" at line 4 after 61 seconds."}"""))
    assertTrue(assertFailsWith<DiscoveryException> { find(Country.CH, "Bern") }.message!!.contains("narrow the search"))
  }

  @Test
  fun aResponseAboveTheCapFailsInsteadOfBeingTruncated() {
    assertEquals(16L shl 20, OverpassPlaceSource.MAX_RESPONSE_BYTES)
    server.enqueue(json("""{"elements":[${"{\"type\":\"node\",\"id\":1},".repeat(100)}{"type":"node","id":2}]}"""))
    val e = assertFailsWith<DiscoveryException> { runBlocking { source(maxBytes = 1024).find(Country.CH, "Bern", null) } }
    assertEquals("Result too large; narrow the search", e.message)
  }

  @Test
  fun concurrentQueriesAreSerialised() = runBlocking {
    val inFlight = AtomicInteger()
    val maxInFlight = AtomicInteger()
    server.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse {
        maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
        Thread.sleep(200)
        inFlight.decrementAndGet()
        return json("""{"elements":[]}""")
      }
    }
    val source = source()
    (1..3).map { async(Dispatchers.Default) { source.find(Country.CH, "Bern", null) } }.awaitAll()
    assertEquals(3, server.requestCount)
    assertEquals(1, maxInFlight.get())
  }
}
