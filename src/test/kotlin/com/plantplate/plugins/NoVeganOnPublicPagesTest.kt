package com.plantplate.plugins

import com.plantplate.support.approve
import com.plantplate.support.reject
import com.plantplate.support.submitUpload
import com.plantplate.support.TestModule
import com.plantplate.support.confirmRequest
import com.plantplate.support.request
import com.plantplate.support.install
import com.plantplate.support.lookup
import com.plantplate.support.lookupIdIn
import com.plantplate.support.pickForLanguage
import com.plantplate.support.requestBasket
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Our public copy says "pflanzlich" / "plant-based", never "vegan" (any case): every public page and
 * state, in German and English where the route has both. Fixture business names avoid the word too,
 * since business data is not our copy. Deliberately not covered: the admin pages and the outreach mail
 * templates.
 */
class NoVeganOnPublicPagesTest {
  private val t = TestModule("RATE_LIMIT_PER_HOUR" to "100", "LOOKUP_RATE_LIMIT_PER_HOUR" to "100", "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100")

  @AfterTest
  fun tearDown() = t.close()

  private val vegan = Regex("vegan", RegexOption.IGNORE_CASE)

  @Test
  fun noPublicPageSaysVegan() = testApplication {
    install(t)
    val bodies = linkedMapOf<String, HttpResponse>()
    for (lang in listOf("de", "en")) {
      val q = "?lang=$lang"
      for (path in listOf("/", "/privacy", "/impressum")) bodies["$path$q"] = client.get("$path$q")
      // The visitor flow's pages: no pick, the request form, check inbox, invalid address, the confirm
      // link's page, confirmed, invalid link, resolve failed; and with the intake off below.
      bodies["no-pick $lang"] = lookup(osm = null, path = "/lookup$q")
      t.seedPick("N1", address = "info-$lang@linde.ch", name = "Linde")
      val language = lookup(osm = "N1", path = "/lookup$q")
      bodies["request-form $lang"] = language
      val lookupId = assertNotNull(lookupIdIn(language.bodyAsText()))
      bodies["invalid-address $lang"] = request(lookupId, email = "nope", path = "/request$q")
      bodies["check-inbox $lang"] = request(lookupId, path = "/request$q")
      val token = assertNotNull(t.lastConfirmToken())
      bodies["confirm-page $lang"] = client.get("/request/confirm/$token$q")
      bodies["confirmed $lang"] = confirmRequest(token, query = q)
      bodies["confirm-invalid $lang"] = client.get("/request/confirm/bogus$q")
      // The basket: dead id, too many, check inbox, confirm-all page, confirmed.
      val basket = listOf("N2", "N3").map { ref ->
        t.seedPick(ref, address = "info-$ref-$lang@linde.ch", name = "Linde $ref")
        pickForLanguage(ref)
      }
      bodies["basket-expired $lang"] = requestBasket(basket + "nope", path = "/request$q")
      bodies["basket-too-many $lang"] = requestBasket((1..11).map { "x$it" }, path = "/request$q")
      bodies["basket-check-inbox $lang"] = requestBasket(basket, path = "/request$q")
      val basketToken = assertNotNull(t.lastConfirmToken())
      bodies["basket-confirm-page $lang"] = client.get("/request/confirm/$basketToken$q")
      bodies["basket-confirmed $lang"] = confirmRequest(basketToken, query = q)
      t.placeSource.lockHeld = true
      bodies["resolve-failed $lang"] = lookup(osm = "N1", path = "/lookup$q")
      t.placeSource.lockHeld = false
      // The upload pages: form, invalid re-render, unreadable photo, thanks, the pending and the rejected
      // form, then the neutral page for the approved token.
      val row = t.sentBusiness("owner-$lang@linde.ch", "Linde $lang", website = "https://linde.example/")
      val upload = "/upload/${row.upload_token}$q"
      bodies["upload-form $lang"] = client.get(upload)
      bodies["upload-invalid $lang"] = client.submitUpload(upload, listOf("menu_url" to "javascript:x"))
      bodies["upload-photo-invalid $lang"] = client.submitUpload(upload, listOf("offer_confirmed" to "yes"), photo = byteArrayOf(1, 2, 3))
      bodies["upload-thanks $lang"] = client.submitUpload(upload, listOf("offer_confirmed" to "yes", "menu_url" to "https://linde.example/menu"))
      bodies["upload-pending $lang"] = client.get(upload)
      assertTrue(t.submissions.reject(t.submissions.listPending(10).single { it.name == "Linde $lang" }))
      bodies["upload-rejected $lang"] = client.get(upload)
      assertTrue(client.submitUpload(upload, listOf("offer_confirmed" to "yes", "menu_url" to "https://linde.example/menu")).status == HttpStatusCode.OK)
      assertTrue(t.submissions.approve(t.submissions.listPending(10).single { it.name == "Linde $lang" }))
      bodies["upload-neutral $lang"] = client.get(upload)
      // The opt-out pages: the button and the done page.
      bodies["optout $lang"] = client.get("/optout/${row.upload_token}$q")
      bodies["optout-done $lang"] = client.submitForm("/optout/${row.upload_token}$q", parameters { })
    }
    bodies["/tips/de"] = client.get("/tips/de")
    bodies["/tips/en"] = client.get("/tips/en")
    bodies["upload-unknown"] = client.get("/upload/bogus")
    // The public lists, each with a listed business.
    for (submission in t.submissions.listPending(10)) assertTrue(t.submissions.approve(submission))
    t.sentBusiness("owner@silent.ch", "Silent Garden", website = "https://silent.example/")
    t.clock.advance(Duration.ofDays(30))
    t.osmListings.upsert("node/901", "CH", "Imported Yes", "Bern", "https://imported-yes.example/", "yes", 1)
    t.osmListings.upsert("node/902", "DE", "Imported Only", "Berlin", null, "only", 1)
    for (lang in listOf("de", "en")) {
      bodies["/catalogue $lang"] = client.get("/catalogue?lang=$lang")
      bodies["/no-reaction $lang"] = client.get("/no-reaction?lang=$lang")
    }

    assertEquals(HttpStatusCode.BadRequest, bodies.getValue("no-pick de").status)
    assertTrue("Danke, deine Anfrage ist bestätigt!" in bodies.getValue("confirmed de").bodyAsText())
    assertEquals(HttpStatusCode.ServiceUnavailable, bodies.getValue("resolve-failed en").status)
    assertTrue("name=\"offer_confirmed\"" in bodies.getValue("upload-form en").bodyAsText())
    assertTrue("Linde de" in bodies.getValue("/catalogue de").bodyAsText())
    assertTrue("Imported Only" in bodies.getValue("/catalogue en").bodyAsText() && "Imported Yes" in bodies.getValue("/catalogue de").bodyAsText())
    assertTrue("Silent Garden" in bodies.getValue("/no-reaction en").bodyAsText())
    for ((name, response) in bodies) {
      val body = response.bodyAsText()
      assertTrue(body.startsWith("<!DOCTYPE html>"), "$name: ${response.status}")
      assertFalse(vegan.containsMatchIn(body), "$name says vegan")
    }
  }

  /** The landing page with the hero map: its strings (legend, panel, ask button) in both languages. */
  @Test
  fun heroMapDoesNotSayVegan() {
    TestModule("TILES_BASE_URL" to "https://tiles.example.org/plant-plate").use { tiles ->
      testApplication {
        install(tiles)
        for (lang in listOf("de", "en")) {
          val body = client.get("/?lang=$lang").bodyAsText()
          assertTrue("id=\"vg-map\"" in body, lang)
          assertFalse(vegan.containsMatchIn(body), "map $lang says vegan")
        }
      }
    }
  }

  /** The intake switched off: the paused pick and the 503 pages of the request and the confirm link. */
  @Test
  fun noPausedPageSaysVegan() {
    TestModule("VISITOR_MAIL_ENABLED" to "false").use { paused ->
      testApplication {
        install(paused)
        paused.seedPick("N1", address = "info@linde.ch", name = "Linde")
        for (lang in listOf("de", "en")) {
          val q = "?lang=$lang"
          val pick = lookup(osm = "N1", path = "/lookup$q")
          val request = request("A".repeat(22), path = "/request$q")
          val link = client.get("/request/confirm/${"A".repeat(22)}$q")
          assertEquals(HttpStatusCode.ServiceUnavailable, request.status)
          assertEquals(HttpStatusCode.ServiceUnavailable, link.status)
          if (lang == "de") assertTrue("Anfragen sind gerade pausiert" in pick.bodyAsText())
          for ((name, response) in listOf("pick" to pick, "request" to request, "link" to link)) {
            val body = response.bodyAsText()
            assertTrue(body.startsWith("<!DOCTYPE html>"), "$name $lang")
            assertFalse(vegan.containsMatchIn(body), "paused $name $lang says vegan")
          }
        }
      }
    }
  }
}
