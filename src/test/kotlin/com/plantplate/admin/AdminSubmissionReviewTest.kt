package com.plantplate.admin

import com.plantplate.support.PROOF_PHOTO
import com.plantplate.discovery.Country
import com.plantplate.discovery.TaggedPlace
import com.plantplate.outreach.Business
import com.plantplate.support.CookieJar
import com.plantplate.support.TestModule
import com.plantplate.support.csrfOf
import com.plantplate.support.getWith
import com.plantplate.support.install
import com.plantplate.support.postWith
import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** AC5 and AC12: the submissions card on `/admin` (approve/reject) and the Listings section (delist). */
class AdminSubmissionReviewTest {
  private val adminEnv = arrayOf(
    "OIDC_ISSUER" to "https://id.plant-plate.test",
    "OIDC_CLIENT_ID" to "plant-plate",
    "OIDC_CLIENT_SECRET" to "secret",
    "OIDC_ADMIN_GROUP" to "vegan-admins",
  )

  private class Admin(val t: TestModule, val client: HttpClient, val jar: CookieJar, val csrf: String) {
    suspend fun get(path: String): HttpResponse = client.getWith(jar, path)

    suspend fun post(path: String, csrf: String? = this.csrf, revision: String? = "0"): HttpResponse =
      client.postWith(jar, path, csrf, fields = listOfNotNull(revision?.let { "revision" to it }))
  }

  /** [setup] runs before the login, so it may move the clock without expiring the session. */
  private fun withAdmin(setup: suspend TestModule.() -> Unit = {}, block: suspend Admin.() -> Unit) {
    TestModule(*adminEnv).use { t ->
      testApplication {
        install(t)
        t.setup()
        val client = createClient { followRedirects = false }
        val jar = CookieJar()
        client.getWith(jar, "/admin/login")
        client.getWith(jar, "/admin/callback?code=the-code&state=${t.oidc.begun.last().state}")
        val csrf = csrfOf(client.getWith(jar, "/admin").bodyAsText())
        Admin(t, client, jar, csrf).block()
      }
    }
  }

  /** A sent business with a pending submission; returns the submission id. */
  private suspend fun Admin.pendingSubmission(address: String, name: String, menuUrl: String? = null, note: String? = null): Long {
    val row = t.sentBusiness(address, name, city = "Bern", website = "https://$name.example/".lowercase().replace(" ", "-"))
    // Without a menu link a photo is the proof (an approval needs one).
    assertTrue(t.submissions.submit(row.upload_token, menuUrl, note, photo = if (menuUrl == null) PROOF_PHOTO else null))
    return t.submissions.listPending(100).single { it.name == name }.id
  }

  private fun names(body: String): List<String> =
    Regex("<div class=\"fw-semibold\">([^<]*)</div>").findAll(body).map { it.groupValues[1] }.toList()

  private fun count(body: String, id: String): Long =
    assertNotNull(Regex("id=\"$id\">(\\d+)<").find(body), id).groupValues[1].toLong()

  /** The action of the form in [body] whose action matches [pattern]. */
  private fun formAction(body: String, pattern: String): String =
    assertNotNull(Regex("<form action=\"($pattern)\"").find(body), pattern).groupValues[1]

  @Test
  fun dashboardShowsPendingSubmissionsAndApproveListsInTheCatalogue() = withAdmin {
    val empty = get("/admin").bodyAsText()
    assertTrue("Submissions (0)" in empty && "No pending submissions." in empty)
    assertTrue("href=\"/admin/listings\"" in empty)

    val id = pendingSubmission("zq8@first.ch", "First Place", menuUrl = "https://first.example/menu", note = "Line one\nLine two")
    val dashboard = get("/admin").bodyAsText()
    val card = dashboard.substringAfter("id=\"submissions\"").substringBefore("</table>")
    assertTrue("Submissions (1)" in card)
    for (text in listOf("First Place", "Bern", "https://first-place.example/", "https://first.example/menu", "Line one<br>Line two", "<time datetime=\"2026-12-08T10:00:00Z\">")) {
      assertTrue(text in card, "$text in $card")
    }
    assertFalse("zq8@first.ch" in dashboard, "no address on the dashboard card")

    // Approve through the form found on the page.
    val approve = formAction(card, "/admin/submissions/\\d+/approve")
    assertEquals("/admin/submissions/$id/approve", approve)
    val approved = post(approve)
    assertEquals(HttpStatusCode.SeeOther, approved.status)
    assertEquals("/admin", approved.headers[HttpHeaders.Location])
    assertEquals(listOf("First Place"), names(client.get("/catalogue").bodyAsText()))
    assertEquals(1, count(client.get("/").bodyAsText(), "catalogue-count"))
    assertTrue("Submissions (0)" in get("/admin").bodyAsText())

    // A decided submission cannot be decided again.
    for (action in listOf("approve", "reject")) {
      val again = post("/admin/submissions/$id/$action")
      assertEquals(HttpStatusCode.Conflict, again.status, action)
      assertTrue("This submission is no longer pending, was replaced or has no proof left." in again.bodyAsText())
    }
    assertEquals(HttpStatusCode.Conflict, post("/admin/submissions/999/approve").status)
    assertEquals(HttpStatusCode.NotFound, post("/admin/submissions/x/approve").status)
  }

  @Test
  fun rejectKeepsTheBusinessOffTheCatalogueAndCsrfIsRequired() = withAdmin {
    val id = pendingSubmission("zq8@second.ch", "Second Place")
    for (csrf in listOf(null, csrf.reversed())) {
      assertEquals(HttpStatusCode.Forbidden, post("/admin/submissions/$id/approve", csrf).status)
      assertEquals(HttpStatusCode.Forbidden, post("/admin/submissions/$id/reject", csrf).status)
    }
    assertEquals(HttpStatusCode.Forbidden, client.postWith(jar, "/admin/submissions/$id/approve", csrf, origin = "null").status)
    assertEquals(listOf(id), t.submissions.listPending(10).map { it.id }, "still pending")

    val rejected = post(formAction(get("/admin").bodyAsText(), "/admin/submissions/\\d+/reject"))
    assertEquals(HttpStatusCode.SeeOther, rejected.status)
    assertTrue(t.submissions.listPending(10).isEmpty())
    t.clock.advance(Duration.ofDays(31))
    assertEquals(emptyList(), names(client.get("/catalogue").bodyAsText()))
    // A rejected proof is no answer: the business returns to /no-reaction.
    assertEquals(listOf("Second Place"), names(client.get("/no-reaction").bodyAsText()))
  }

  /** The form names the revision it showed: a replacement in between makes the decision a 409. */
  @Test
  fun aDecisionOnAReplacedSubmissionIsRefused() = withAdmin {
    val row = t.sentBusiness("zq8@replaced.ch", "Replaced Place")
    assertTrue(t.submissions.submit(row.upload_token, "https://replaced.example/old", null))
    val dashboard = get("/admin").bodyAsText()
    assertTrue("name=\"revision\" value=\"0\"" in dashboard)
    val approve = formAction(dashboard, "/admin/submissions/\\d+/approve")
    // The owner uploads again while the admin looks at the old proof.
    assertTrue(t.submissions.submit(row.upload_token, "https://replaced.example/new", null))
    val stale = post(approve, revision = "0")
    assertEquals(HttpStatusCode.Conflict, stale.status)
    assertEquals(HttpStatusCode.Conflict, post(approve, revision = null).status, "a missing revision matches none")
    assertEquals(HttpStatusCode.Conflict, post(approve, revision = "x").status)
    assertEquals(listOf(1L), t.submissions.listPending(10).map { it.revision }, "still pending")
    assertTrue("name=\"revision\" value=\"1\"" in get("/admin").bodyAsText())
    assertEquals(HttpStatusCode.SeeOther, post(approve, revision = "1").status)
    assertEquals(listOf("Replaced Place"), names(client.get("/catalogue").bodyAsText()))
  }

  @Test
  fun thePhotoIsShownToTheAdminOnlyWhilePendingAndDeletedByEveryDecision() = withAdmin {
    val photo = com.plantplate.support.Images.jpeg()
    for ((address, name) in listOf("zq8@approve.ch" to "Approve Place", "zq8@reject.ch" to "Reject Place")) {
      val row = t.sentBusiness(address, name)
      assertTrue(t.submissions.submit(row.upload_token, null, null, photo = photo))
    }
    val pending = t.submissions.listPending(10)
    val dashboard = get("/admin").bodyAsText()
    for (s in pending) {
      val link = "/admin/submissions/${s.id}/photo?rev=0"
      assertTrue("href=\"$link\"" in dashboard, link)
      val response = get(link)
      assertEquals(HttpStatusCode.OK, response.status)
      assertEquals(ContentType.Image.JPEG, response.contentType()?.withoutParameters())
      assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
      assertEquals("nosniff", response.headers["X-Content-Type-Options"])
      assertEquals("inline", response.headers[HttpHeaders.ContentDisposition])
      assertTrue(response.readRawBytes().contentEquals(photo))
      assertEquals(HttpStatusCode.NotFound, get("/admin/submissions/${s.id}/photo?rev=1").status, "another revision")
    }
    // The photo route is admin-only.
    assertEquals(HttpStatusCode.Found, client.get("/admin/submissions/${pending[0].id}/photo").status)

    assertEquals(HttpStatusCode.SeeOther, post("/admin/submissions/${pending[0].id}/approve").status)
    assertEquals(HttpStatusCode.SeeOther, post("/admin/submissions/${pending[1].id}/reject").status)
    for (s in pending) {
      assertNull(t.submissions.pendingPhoto(s.id))
      assertEquals(HttpStatusCode.NotFound, get("/admin/submissions/${s.id}/photo").status)
    }
    val stored = t.db.driver.executeQuery(null, "SELECT count(*) FROM submission WHERE photo IS NOT NULL", { c ->
      app.cash.sqldelight.db.QueryResult.Value(if (c.next().value) c.getLong(0) else null)
    }, 0).value
    assertEquals(0L, stored, "no photo left after the decisions")
  }

  /** A pending submission whose photo expired (and that has no menu link) offers no Approve, and the route refuses one. */
  @Test
  fun aSubmissionWithoutAProofLeftCannotBeApproved() = withAdmin(setup = {
    // Before the login: moving the clock later would end the admin session.
    val row = sentBusiness("zq8@noproof.ch", "No Proof Place")
    assertTrue(submissions.submit(row.upload_token, null, "a note", photo = com.plantplate.support.Images.jpeg()))
    clock.advance(config.photoRetention.plusMillis(1))
  }) {
    // The startup maintenance deleted the photo.
    val pending = t.submissions.listPending(1).single()
    assertFalse(pending.hasProof)
    val card = get("/admin").bodyAsText().substringAfter("id=\"submissions\"").substringBefore("</table>")
    assertTrue("No Proof Place" in card && "No proof left" in card, card)
    assertFalse("/admin/submissions/${pending.id}/approve" in card)
    assertTrue("/admin/submissions/${pending.id}/reject" in card, "it can still be rejected")
    assertEquals(HttpStatusCode.Conflict, post("/admin/submissions/${pending.id}/approve").status)
    assertEquals(listOf(pending.id), t.submissions.listPending(10).map { it.id }, "still pending")
    assertEquals(HttpStatusCode.SeeOther, post("/admin/submissions/${pending.id}/reject").status)
  }

  @Test
  fun thePhotoRouteAnswers404OnceThePhotoExpired() = withAdmin(setup = {
    // Before the login: moving the clock later would end the admin session.
    val row = sentBusiness("zq8@expired.ch", "Expired Place")
    assertTrue(submissions.submit(row.upload_token, null, null, photo = com.plantplate.support.Images.jpeg()))
    clock.advance(config.photoRetention.plusMillis(1))
  }) {
    // The startup maintenance already deleted the photo (expire_photos); a repeat finds nothing.
    val id = t.submissions.listPending(1).single().id
    assertEquals(0L, t.submissions.expirePhotos())
    assertNull(t.submissions.pendingPhoto(id))
    assertEquals(HttpStatusCode.NotFound, get("/admin/submissions/$id/photo").status)
    assertFalse("/admin/submissions/$id/photo" in get("/admin").bodyAsText(), "no photo link once expired")
  }

  @Test
  fun listingsFindABusinessByNameAndDelistIt() = withAdmin(setup = {
    sentBusiness("owner@zq8-wanted.ch", "Zq8 Wanted Place")
    sentBusiness("owner@other.ch", "Other Place")
    sentBusiness("legacy@legacy.ch", name = null)
    clock.advance(Duration.ofDays(30))
  }) {
    val wanted = assertNotNull(t.repo.findByAddress("owner@zq8-wanted.ch"))
    val before = client.get("/").bodyAsText()
    assertEquals(2, count(before, "no-reaction-count"))
    assertEquals(3, count(before, "sent-count"))

    val all = get("/admin/listings")
    assertEquals(HttpStatusCode.OK, all.status)
    val allBody = all.bodyAsText()
    assertTrue("Zq8 Wanted Place" in allBody && "Other Place" in allBody)
    assertTrue("legacy.ch" !in allBody, "nameless rows are not listable")
    // The recipient domain only, never the full address.
    assertTrue("<code>zq8-wanted.ch</code>" in allBody)
    assertFalse("@" in allBody.substringAfter("<main").substringBefore("</main>"), "no address on the page")

    // The ?q= filter: ASCII case-insensitive substring; blank or too long means no filter.
    val found = get("/admin/listings?q=wanted").bodyAsText()
    assertTrue("Zq8 Wanted Place" in found && "Other Place" !in found)
    assertTrue("value=\"wanted\"" in found, "the filter is shown")
    assertTrue("Other Place" in get("/admin/listings?q=%20%20").bodyAsText())
    assertTrue("Other Place" in get("/admin/listings?q=${"x".repeat(101)}").bodyAsText())
    assertTrue("No listings." in get("/admin/listings?q=%25").bodyAsText(), "% is literal")
    assertTrue("name=\"lang\" value=\"de\"" in get("/admin/listings?lang=de").bodyAsText(), "a GET form carries ?lang as a field")

    // The delist form found on the page; CSRF is required.
    val action = formAction(found, "/admin/listings/\\d+/delist")
    assertEquals("/admin/listings/${wanted.id}/delist", action)
    assertEquals(HttpStatusCode.Forbidden, post(action, csrf = null).status)
    assertEquals(HttpStatusCode.Forbidden, post(action, csrf = csrf.reversed()).status)
    assertTrue("Zq8 Wanted Place" in names(client.get("/no-reaction").bodyAsText()))

    val delisted = post(action)
    assertEquals(HttpStatusCode.SeeOther, delisted.status)
    assertEquals("/admin/listings", delisted.headers[HttpHeaders.Location])
    assertTrue("Zq8 Wanted Place" !in get("/admin/listings").bodyAsText())
    assertEquals(listOf("Other Place"), names(client.get("/no-reaction").bodyAsText()))
    val after = client.get("/").bodyAsText()
    assertEquals(1, count(after, "no-reaction-count"))
    assertEquals(3, count(after, "sent-count"), "delisting leaves the sent count alone")
    // Again: idempotent.
    assertEquals(HttpStatusCode.SeeOther, post(action).status)
  }

  @Test
  fun delistedApprovedBusinessLeavesTheCatalogue() = withAdmin {
    val id = pendingSubmission("zq8@third.ch", "Third Place")
    assertTrue(t.submissions.approve(id, 0))
    assertEquals(listOf("Third Place"), names(client.get("/catalogue").bodyAsText()))
    val action = formAction(get("/admin/listings?q=Third").bodyAsText(), "/admin/listings/\\d+/delist")
    assertEquals(HttpStatusCode.SeeOther, post(action).status)
    assertEquals(emptyList(), names(client.get("/catalogue").bodyAsText()))
    assertEquals(0, count(client.get("/").bodyAsText(), "catalogue-count"))
  }

  @Test
  fun osmImportCardStartsOneImportAndShowsTheLastRun() = withAdmin {
    val empty = get("/admin").bodyAsText()
    assertTrue("No import yet." in empty && "action=\"/admin/osm-import\"" in empty)
    assertEquals(HttpStatusCode.Forbidden, post("/admin/osm-import", csrf = null).status)
    assertNull(t.discoveryRepo.lastImport())

    val queued = post("/admin/osm-import")
    assertEquals(HttpStatusCode.SeeOther, queued.status)
    assertEquals("/admin", queued.headers[HttpHeaders.Location])
    val id = assertNotNull(t.discoveryRepo.lastImport()).id
    assertTrue("Queued" in get("/admin").bodyAsText())
    post("/admin/osm-import") // one at a time
    assertEquals(id, assertNotNull(t.discoveryRepo.lastImport()).id)

    t.placeSource.tagged[Country.CH] = listOf(TaggedPlace("node/1", "Zq8 Imported", "Bern", null, "yes"))
    t.placeSource.tagged[Country.DE] = listOf(TaggedPlace("way/2", "Zq8 Ort", "Berlin", null, "only"))
    assertTrue(t.discoveryWorker().processNext())
    val done = get("/admin").bodyAsText()
    assertTrue("Done" in done && "1 / 1" in done && "2 / 0 / 0" in done, "counts of the last run")
    assertFalse("Zq8" in done || "node/1" in done, "no name or ref on the dashboard")
  }

  @Test
  fun listingsShowImportedPlacesAndDelistThem() = withAdmin {
    t.seed.sent("zq8@owner.ch", business = Business("node/7", "Zq8 Owner Place", "Bern", null))
    t.osmListings.upsert("node/1", "CH", "Zq8 Imported One", "Bern", null, "yes", 1)
    t.osmListings.upsert("way/2", "DE", "Zq8 Imported Two", null, null, "only", 1)
    val body = get("/admin/listings").bodyAsText()
    assertTrue("Zq8 Owner Place" in body && "Zq8 Imported One" in body && "Zq8 Imported Two" in body)
    assertEquals(2, Regex("badge text-bg-secondary\">OSM<").findAll(body).count())
    assertEquals("action=\"/admin/listings/osm/delist\"", Regex("action=\"/admin/listings/osm/delist\"").find(body)?.value)

    val filtered = get("/admin/listings?q=imported%20two").bodyAsText()
    assertTrue("Zq8 Imported Two" in filtered && "Zq8 Imported One" !in filtered && "Zq8 Owner Place" !in filtered)

    val form = listOf("id" to "node/1")
    assertEquals(HttpStatusCode.Forbidden, client.postWith(jar, "/admin/listings/osm/delist", null, fields = form).status)
    assertTrue(t.osmListings.isImportedListedRef("node/1"))
    val delisted = client.postWith(jar, "/admin/listings/osm/delist", csrf, fields = form)
    assertEquals(HttpStatusCode.SeeOther, delisted.status)
    assertEquals("/admin/listings", delisted.headers[HttpHeaders.Location])
    assertFalse(t.osmListings.isImportedListedRef("node/1"))
    assertTrue(t.osmListings.isImportedListedRef("way/2"))
    assertTrue("Zq8 Imported One" !in get("/admin/listings").bodyAsText())
    assertEquals(HttpStatusCode.SeeOther, client.postWith(jar, "/admin/listings/osm/delist", csrf, fields = form).status, "idempotent")

    // An owner delist of a business with an OSM ref also removes the imported place.
    t.osmListings.upsert("node/7", "CH", "Zq8 Owner Place", "Bern", null, "yes", 1)
    assertTrue(t.osmListings.isImportedListedRef("node/7"))
    val action = formAction(get("/admin/listings?q=Owner").bodyAsText(), "/admin/listings/\\d+/delist")
    assertEquals(HttpStatusCode.SeeOther, post(action).status)
    assertFalse(t.osmListings.isImportedListedRef("node/7"))
  }

  /** AC8, AC10: a chain row has no city and the summed count; an imported linked ref shows the same count. */
  @Test
  fun listingsShowAChainWithoutCityAndTheSummedCountOnImportedRefs() = withAdmin {
    t.seed.sent("zq8@kette.ch", business = Business("node/1", "Zq8 Kette", "Bern", null))
    t.seed.enqueue("zq8@kette.ch", business = Business("node/2", "Zq8 Kette", "Zürich", null))
    t.osmListings.upsert("node/2", "CH", "Zq8 Imported Two", "Zürich", null, "yes", 1)
    t.osmListings.upsert("node/9", "CH", "Zq8 Imported Nine", "Bern", null, "yes", 1)
    val body = get("/admin/listings").bodyAsText()
    val id = t.seed.recipient("zq8@kette.ch").id
    val row = body.substringAfter("id=\"listing-$id\"").substringBefore("</tr>")
    assertTrue("Zq8 Kette" in row && "<td>–</td>" in row && "<td>2</td>" in row, row)
    assertFalse("Bern" in row || "Zürich" in row, row)
    val imported = body.substringAfter("id=\"osm-listing-node-2\"").substringBefore("</tr>")
    assertTrue("<td>2</td>" in imported, imported)
    val quiet = body.substringAfter("id=\"osm-listing-node-9\"").substringBefore("</tr>")
    assertTrue("<td>0</td>" in quiet, quiet)
  }
}
