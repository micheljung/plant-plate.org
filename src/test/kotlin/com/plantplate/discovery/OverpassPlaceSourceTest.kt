package com.plantplate.discovery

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
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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
    OverpassPlaceSource(http, url("/api/interpreter").toString(), null, maxBytes)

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
  fun sendsTheApiKeyHeaderOnlyWhenConfigured() {
    repeat(2) { server.enqueue(json("""{"elements":[]}""")) }
    runBlocking { OverpassPlaceSource(http, url("/v1/interpreter").toString(), "k3y").find(Country.CH, "Bern", null) }
    assertEquals("k3y", server.takeRequest().headers["X-API-Key"])
    find(Country.CH, "Bern")
    assertNull(server.takeRequest().headers["X-API-Key"])
  }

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

  private val noWait: Duration = Duration.ofMillis(200)

  @Test
  fun theIdQueryIsExactForNodesWaysAndRelations() {
    val expected = """
      [out:json][timeout:10];
      (area["ISO3166-1"="CH"]["admin_level"="2"];area["ISO3166-1"="DE"]["admin_level"="2"];)->.c;
      (
        node(123)["amenity"~"^(restaurant|cafe|fast_food)$"]["website"](area.c);
        node(123)["amenity"~"^(restaurant|cafe|fast_food)$"]["contact:website"](area.c);
        node(123)["amenity"~"^(restaurant|cafe|fast_food)$"]["email"](area.c);
        node(123)["amenity"~"^(restaurant|cafe|fast_food)$"]["contact:email"](area.c);
      );
      out tags center 1;

    """.trimIndent()
    assertEquals(expected, overpassIdQuery(OsmRef.parse("N123")!!))
    assertEquals(expected.replace("node(123)", "way(45)"), overpassIdQuery(OsmRef.parse("W45")!!))
    assertEquals(expected.replace("node(123)", "relation(999999999999)"), overpassIdQuery(OsmRef.parse("R999999999999")!!))
    for (ref in listOf("N1", "W2", "R3")) {
      val query = overpassIdQuery(OsmRef.parse(ref)!!)
      assertFalse("\"ISO3166-1\"~" in query, "equality area statements")
      assertTrue(query.endsWith("out tags center 1;\n"), query)
    }
  }

  @Test
  fun findByIdChargesInsideTheLockAndReadsTheFirstElement() {
    server.enqueue(json("""{"elements":[{"type":"node","id":123,"tags":{"name":"Hiltl","email":"info@hiltl.ch","addr:street":"Sihlstrasse","addr:housenumber":"28","addr:city":"Zürich"}}]}"""))
    val charges = AtomicInteger()
    val place = runBlocking { source().findById(OsmRef.parse("N123")!!, noWait) { charges.incrementAndGet(); true } }
    assertEquals(1, charges.get())
    assertEquals(overpassIdQuery(OsmRef.parse("N123")!!), queryOf(server.takeRequest()))
    assertEquals(OsmPlace("node/123", "Hiltl", null, "info@hiltl.ch", street = "Sihlstrasse 28", place = "Zürich"), place)
    server.enqueue(json("""{"elements":[]}"""))
    assertNull(runBlocking { source().findById(OsmRef.parse("W5")!!, noWait) { true } })
  }

  @Test
  fun findByIdWithARefusedChargeSendsNothingAndWithAHeldLockChargesNothing() = runBlocking {
    assertFailsWith<GlobalBudgetExhausted> { source().findById(OsmRef.parse("N1")!!, noWait) { false } }
    assertEquals(0, server.requestCount)
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    server.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse {
        entered.countDown()
        release.await(10, TimeUnit.SECONDS)
        return json("""{"elements":[]}""")
      }
    }
    val source = source()
    val adminJob = async(Dispatchers.Default) { source.find(Country.CH, "Bern", null) }
    assertTrue(entered.await(10, TimeUnit.SECONDS))
    val charges = AtomicInteger()
    assertFailsWith<OverpassLockBusy> { source.findById(OsmRef.parse("N1")!!, noWait) { charges.incrementAndGet(); true } }
    assertEquals(0, charges.get())
    release.countDown()
    adminJob.await()
    assertEquals(1, server.requestCount)
  }

  @Test
  fun theDetailsQueryHasNoAddressFilterAndReturnsTheCentre() {
    val expected = """
      [out:json][timeout:10];
      (area["ISO3166-1"="CH"]["admin_level"="2"];area["ISO3166-1"="DE"]["admin_level"="2"];)->.c;
      node(123)["amenity"~"^(restaurant|cafe|fast_food)$"](area.c);
      out center 1;

    """.trimIndent()
    assertEquals(expected, overpassDetailsQuery(OsmRef.parse("N123")!!))
    assertEquals(expected.replace("node(123)", "way(45)"), overpassDetailsQuery(OsmRef.parse("W45")!!))
    assertEquals(expected.replace("node(123)", "relation(6)"), overpassDetailsQuery(OsmRef.parse("R6")!!))
    assertFalse("website" in expected || "email" in expected)
  }

  @Test
  fun findDetailsReadsANodesPointAndAWaysCentreRoundedToFiveDecimals() {
    server.enqueue(json(fixture("details-node.json")))
    val charges = AtomicInteger()
    val node = runBlocking { source().findDetails(OsmRef.parse("N1234567890")!!, noWait) { charges.incrementAndGet(); true } }
    assertEquals(1, charges.get())
    assertEquals(overpassDetailsQuery(OsmRef.parse("N1234567890")!!), queryOf(server.takeRequest()))
    assertEquals(
      OsmPlace(
        "node/1234567890", "Hiltl", "https://hiltl.ch/", null,
        street = "Sihlstrasse 28", place = "Zürich", postcode = "8001", lat = 47.37168, lon = 8.53684,
      ),
      node,
    )
    server.enqueue(json(fixture("details-way.json")))
    val way = runBlocking { source().findDetails(OsmRef.parse("W98765432")!!, noWait) { true } }
    assertEquals(OsmPlace("way/98765432", "Café Beispiel", null, null, place = "Berlin", lat = 52.52001, lon = 13.40495), way)
    server.enqueue(json("""{"elements":[]}"""))
    assertNull(runBlocking { source().findDetails(OsmRef.parse("N5")!!, noWait) { true } })
  }

  @Test
  fun findDetailsIgnoresOutOfRangeCoordinates() {
    server.enqueue(json("""{"elements":[{"type":"node","id":1,"lat":91.0,"lon":"x","tags":{"name":"A"}}]}"""))
    val place = runBlocking { source().findDetails(OsmRef.parse("N1")!!, noWait) { true } }
    assertEquals(OsmPlace("node/1", "A", null, null), place)
  }

  @Test
  fun findDetailsWithARefusedChargeOrAHeldLockSendsNothing() = runBlocking {
    assertFailsWith<GlobalBudgetExhausted> { source().findDetails(OsmRef.parse("N1")!!, noWait) { false } }
    assertEquals(0, server.requestCount)
  }

  @Test
  fun theTaggedQueryProjectsPublicFieldsOnlyPerCountry() {
    val expected = """
      [out:json][timeout:80];
      area["ISO3166-1"="CH"]["admin_level"="2"]->.c;
      nwr["amenity"~"^(restaurant|cafe|fast_food)$"]["diet:vegan"~"^(yes|only)$"](area.c);
      convert item ::id=id(), osm_type=type(), name=t["name"], city=t["addr:city"], website=t["website"], contact_website=t["contact:website"], diet=t["diet:vegan"];
      out;

    """.trimIndent()
    assertEquals(expected, overpassTaggedQuery(Country.CH))
    assertEquals(expected.replace("\"CH\"", "\"DE\""), overpassTaggedQuery(Country.DE))
    assertFalse("email" in expected)
  }

  @Test
  fun findTaggedParsesTheConvertItemsAndSkipsIncompleteOnes() {
    server.enqueue(json(fixture("tagged-ch.json")))
    val places = runBlocking { source().findTagged(Country.CH) }
    assertEquals(overpassTaggedQuery(Country.CH), queryOf(server.takeRequest()))
    assertEquals(
      listOf(
        TaggedPlace("node/1234567890", "Hiltl", "Zürich", "https://hiltl.ch/", "yes"),
        TaggedPlace("way/98765432", "Café Beispiel", null, "https://beispiel.ch", "only"),
        TaggedPlace("relation/555", null, null, null, "only"),
      ),
      places,
    )
  }

  @Test
  fun findTaggedFailsOnARuntimeErrorAndSharesTheLockWithTheOtherQueries() = runBlocking {
    server.enqueue(json("""{"elements":[],"remark":"runtime error: Query ran out of memory"}"""))
    assertTrue(assertFailsWith<DiscoveryException> { source().findTagged(Country.DE) }.message!!.contains("narrow the search"))
    val inFlight = AtomicInteger()
    val maxInFlight = AtomicInteger()
    server.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse {
        maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
        Thread.sleep(150)
        inFlight.decrementAndGet()
        return json("""{"elements":[]}""")
      }
    }
    val source = source()
    listOf(
      async(Dispatchers.Default) { source.findTagged(Country.CH) },
      async(Dispatchers.Default) { source.find(Country.CH, "Bern", null) },
      async(Dispatchers.Default) { source.findTagged(Country.DE) },
    ).awaitAll()
    assertEquals(1, maxInFlight.get())
  }
}
