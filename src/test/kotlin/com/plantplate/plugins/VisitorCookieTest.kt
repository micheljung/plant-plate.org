package com.plantplate.plugins

import com.plantplate.support.approve
import com.plantplate.discovery.DiscoveryException
import com.plantplate.discovery.Country
import com.plantplate.discovery.OsmPlace
import com.plantplate.discovery.OsmRef
import com.plantplate.discovery.Suggestion
import com.plantplate.support.submitUpload
import com.plantplate.support.TestModule
import com.plantplate.support.install
import com.plantplate.support.confirmRequest
import com.plantplate.support.request
import com.plantplate.support.lookup
import com.plantplate.support.lookupIdIn
import com.plantplate.support.pickForLanguage
import com.plantplate.support.requestBasket
import com.plantplate.support.suggest
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Visitors never receive a cookie, with or without admin configured; only `/admin` sets one. */
class VisitorCookieTest {
  private val adminEnv = arrayOf(
    "OIDC_ISSUER" to "https://id.plant-plate.test",
    "OIDC_CLIENT_ID" to "plant-plate",
    "OIDC_CLIENT_SECRET" to "secret",
    "OIDC_ADMIN_GROUP" to "vegan-admins",
  )

  private fun assertNoCookies(vararg env: Pair<String, String>) {
    TestModule("RATE_LIMIT_PER_HOUR" to "100", "LOOKUP_RATE_LIMIT_PER_HOUR" to "100", "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100", "READ_RECEIPT_ENABLED" to "true", "TILES_BASE_URL" to "https://tiles.example.org", *env).use { t ->
      t.placeSource.byId[OsmRef.parse("N1")!!] = OsmPlace("node/1", "Hiltl", null, "zq7tag@hiltl.ch", place = "Zürich")
      testApplication {
        install(t)
        val client = createClient { followRedirects = false }
        val responses = mutableListOf<HttpResponse>()
        for (path in listOf("/", "/tips", "/tips/de", "/tips/en", "/impressum", "/privacy", "/health", "/metrics-micrometer", "/map/counts.json", "/nope")) {
          responses += client.get(path)
        }
        // Choosing a language, by query or header, sets no cookie either.
        for (path in listOf("/?lang=de", "/?lang=en", "/privacy?lang=de", "/impressum?lang=fr")) responses += client.get(path)
        responses += client.get("/") { header(HttpHeaders.AcceptLanguage, "de-CH, de;q=0.9") }
        // Every lookup outcome.
        responses += lookup(osm = "N1", headers = mapOf(HttpHeaders.AcceptLanguage to "de"))
        responses += lookup(osm = "N9") // not found
        responses += lookup(osm = null) // no pick
        responses += lookup(osm = "x") // invalid ref
        responses += lookup(osm = "N1", website = "bot")
        responses += lookup(osm = "N1", headers = mapOf("Origin" to "https://evil.example"))
        t.placeSource.lockHeld = true
        responses += lookup(osm = "N1") // lock busy: 503
        t.placeSource.lockHeld = false
        t.placeSource.byIdBehaviour = { throw DiscoveryException("down") }
        responses += lookup(osm = "N1") // unavailable: 503
        t.placeSource.byIdBehaviour = null
        // Suggestions: rows, invalid, cross-origin, error; and a picked suggestion's resolve.
        t.suggestions.items = listOf(Suggestion(OsmRef.parse("N1")!!, "Hiltl", "Sihlstrasse 28", "Zürich", Country.CH))
        responses += suggest()
        responses += suggest(q = "H")
        responses += suggest(headers = mapOf("Origin" to "https://evil.example"))
        t.suggestions.then { throw DiscoveryException("down") }
        responses += suggest()
        responses += lookup(osm = "N1", headers = mapOf("X-VG-Fragment" to "1")) // found, as a fragment
        t.placeSource.lockHeld = true
        responses += lookup(osm = "N1", headers = mapOf("X-VG-Fragment" to "1")) // 503 fragment
        t.placeSource.lockHeld = false
        // Every request outcome.
        val matches = lookup(osm = "N1")
        responses += matches
        val id = assertNotNull(lookupIdIn(matches.bodyAsText()))
        responses += request(id, email = "not-an-address") // invalid address, not spent
        responses += request(id, language = "fr") // invalid language, not spent
        responses += request(id, email = "zq7visitor@mailbox.ch", reply = true, notify = true) // created
        responses += request(id) // spent
        val again = assertNotNull(lookupIdIn(lookup(osm = "N1").also { responses += it }.bodyAsText()))
        responses += request(again, email = "zq7visitor@mailbox.ch") // the same visitor again
        responses += request("nope")
        responses += request("nope", website = "bot")
        responses += request("nope", headers = mapOf("Origin" to "https://evil.example"))
        // Every confirm link outcome: page, invalid, forbidden, confirmed, repeat.
        val confirmToken = assertNotNull(t.lastConfirmToken())
        responses += client.get("/request/confirm/$confirmToken")
        responses += client.get("/request/confirm/${"A".repeat(22)}")
        responses += client.get("/request/confirm/bogus")
        responses += confirmRequest(confirmToken, headers = mapOf("Origin" to "https://evil.example"))
        responses += confirmRequest(confirmToken)
        responses += confirmRequest(confirmToken)
        responses += confirmRequest("A".repeat(22))
        // A basket: dead id, accepted, confirm-all page and confirm.
        t.seedPick("N2", address = "zq7tag2@hiltl.ch", name = "Zwei")
        t.seedPick("N3", address = "zq7tag3@hiltl.ch", name = "Drei")
        val basket = listOf(pickForLanguage("N2"), pickForLanguage("N3"))
        responses += requestBasket(basket + "nope")
        responses += requestBasket(basket)
        val basketToken = assertNotNull(t.lastConfirmToken())
        responses += client.get("/request/confirm/$basketToken")
        responses += confirmRequest(basketToken)
        val pixel = t.repo.findByAddress("zq7tag@hiltl.ch")!!.pixel_token!!
        responses += client.get("/o/$pixel.gif")
        responses += client.get("/o/${"0".repeat(32)}.gif")
        // Every upload outcome: form, neutral, invalid, forbidden, honeypot, submitted, resubmit, too large.
        val upload = t.repo.findByAddress("zq7tag@hiltl.ch")!!
        t.seed.send("zq7tag@hiltl.ch")
        val token = upload.upload_token
        responses += client.get("/upload/$token")
        responses += client.get("/upload/${"A".repeat(22)}")
        responses += client.get("/upload/bogus")
        responses += uploadPost(token, confirmed = false)
        responses += uploadPost(token, headers = mapOf("Origin" to "null"))
        responses += uploadPost(token, website = "bot")
        responses += uploadPost(token)
        responses += uploadPost(token)
        responses += uploadPost("bogus")
        // Every opt-out outcome: page, neutral, forbidden, done.
        responses += client.get("/optout/$token")
        responses += client.get("/optout/bogus")
        responses += client.submitForm("/optout/$token", parameters { }) { header(HttpHeaders.Origin, "null") }
        responses += client.submitForm("/optout/$token", parameters { })
        responses += client.post("/upload/$token") {
          contentType(ContentType.MultiPart.FormData.withParameter("boundary", "zq7"))
          setBody(ByteArray(6_000_000))
        }
        // The public lists, empty and with rows.
        responses += client.get("/catalogue")
        responses += client.get("/no-reaction?page=2")
        assertTrue(t.submissions.approve(t.submissions.listPending(1).single()))
        t.sentBusiness("owner@silent.ch", "Silent")
        t.clock.advance(java.time.Duration.ofDays(30))
        responses += client.get("/catalogue")
        responses += client.get("/no-reaction")
        responses += client.get("/catalogue?lang=de&page=abc")
        for (response in responses) {
          assertNull(response.headers[HttpHeaders.SetCookie], "${response.request.method.value} ${response.request.url.encodedPath}")
        }
      }
    }
  }

  private suspend fun ApplicationTestBuilder.uploadPost(
    token: String,
    confirmed: Boolean = true,
    website: String? = null,
    headers: Map<String, String> = emptyMap(),
  ): HttpResponse = client.submitUpload(
    "/upload/$token",
    listOfNotNull("offer_confirmed" to "yes", "menu_url" to "https://hiltl.example/menu", website?.let { "website" to it })
      .filter { confirmed || it.first != "offer_confirmed" },
  ) {
    headers.forEach { (name, value) -> header(name, value) }
  }

  @Test
  fun noVisitorRouteSetsACookieWithoutAdmin() = assertNoCookies()

  @Test
  fun noVisitorRouteSetsACookieWithAdminConfigured() = assertNoCookies(*adminEnv)

  @Test
  fun privacyPageMentionsTheAdminCookieOnlyWhenAdminIsConfigured() {
    val adminLine = "Only the login to the admin area sets a strictly necessary session cookie"
    val noCookies = "The website sets no cookies."
    for ((env, admin) in listOf(emptyArray<Pair<String, String>>() to false, adminEnv to true)) {
      TestModule(*env).use { t ->
        testApplication {
          install(t)
          val body = client.get("/privacy").bodyAsText()
          assertTrue((adminLine in body) == admin, "admin=$admin")
          assertTrue((noCookies in body) == !admin, "admin=$admin")
        }
      }
    }
  }
}
