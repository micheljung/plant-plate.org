package com.plantplate.admin

import com.plantplate.discovery.Country
import com.plantplate.discovery.OsmPlace
import com.plantplate.discovery.ScrapeResult
import com.plantplate.outreach.QueueResult
import com.plantplate.support.intake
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** AC 7-13: search, job progress, the two review lists, approve/ignore/edit, bulk approve and the admin cap. */
class AdminReviewTest {
  private val adminEnv = arrayOf(
    "OIDC_ISSUER" to "https://id.plant-plate.test",
    "OIDC_CLIENT_ID" to "plant-plate",
    "OIDC_CLIENT_SECRET" to "secret",
    "OIDC_ADMIN_GROUP" to "vegan-admins",
    "RATE_LIMIT_PER_HOUR" to "100",
  )

  /** Two safe places (OSM tag, scraped), one with a foreign address, one without any address. */
  private val places = listOf(
    OsmPlace("node/1", "Safe One", "https://www.safe-one.ch", "info@safe-one.ch"),
    OsmPlace("node/2", "Safe Two", "https://two.ch", null),
    OsmPlace("node/3", "Review Three", "https://three.ch", "chef@gmail.com"),
    OsmPlace("node/4", "Review Four", "https://four.ch", null),
  )

  private fun withAdmin(vararg overrides: Pair<String, String>, block: suspend Admin.() -> Unit) {
    TestModule(*adminEnv, *overrides).use { t ->
      testApplication {
        install(t)
        val client = createClient { followRedirects = false }
        val jar = CookieJar()
        client.getWith(jar, "/admin/login")
        client.getWith(jar, "/admin/callback?code=the-code&state=${t.oidc.begun.last().state}")
        val csrf = csrfOf(client.getWith(jar, "/admin").bodyAsText())
        Admin(t, this, client, jar, csrf).block()
      }
    }
  }

  private class Admin(val t: TestModule, val app: ApplicationTestBuilder, val client: HttpClient, val jar: CookieJar, val csrf: String) {
    suspend fun get(path: String): HttpResponse = client.getWith(jar, path)

    suspend fun post(path: String, vararg fields: Pair<String, String>): HttpResponse =
      client.postWith(jar, path, csrf, fields = fields.toList())

    /** Starts a search, runs it through the discovery worker and returns the job id. */
    suspend fun search(places: List<OsmPlace>, city: String = "Bern"): Long {
      t.placeSource.places = places
      val response = post("/admin/jobs", "country" to "CH", "city" to city)
      assertEquals(HttpStatusCode.SeeOther, response.status)
      val id = response.headers[HttpHeaders.Location]!!.removePrefix("/admin/jobs/").toLong()
      assertTrue(t.discoveryWorker().processNext())
      return id
    }

    /** Candidate ids by OSM id. */
    suspend fun ids(jobId: Long): Map<String, Long> = t.discoveryRepo.listByJob(jobId).associate { it.osm_id to it.id }

    suspend fun status(id: Long): String = t.discoveryRepo.findCandidate(id)!!.status
  }

  private fun scrapeTwo(t: TestModule) {
    t.scraper.results["https://two.ch/"] = ScrapeResult("kontakt@two.ch", "de")
  }

  @Test
  fun searchValidatesTheInputAndQueuesAJobWithProgressRefresh() = withAdmin {
    for (fields in listOf(
      arrayOf("country" to "FR", "city" to "Bern"),
      arrayOf("country" to "CH", "city" to "Bern<script>"),
      arrayOf("country" to "CH", "city" to ""),
      arrayOf("country" to "CH", "city" to "Bern", "region" to "Be;rn"),
    )) {
      val refused = post("/admin/jobs", *fields)
      assertEquals(HttpStatusCode.BadRequest, refused.status, fields.toList().toString())
      assertTrue("Invalid search" in refused.bodyAsText())
    }
    assertTrue(t.discoveryRepo.listJobs(10).isEmpty())

    t.placeSource.places = places
    val started = post("/admin/jobs", "country" to "CH", "city" to " Bern ", "region" to "Bern")
    assertEquals(HttpStatusCode.SeeOther, started.status)
    assertEquals("/admin/jobs/1", started.headers[HttpHeaders.Location])
    val job = t.discoveryRepo.findJob(1)!!
    assertEquals(listOf("CH", "Bern", "Bern", "queued"), listOf(job.country, job.city, job.region, job.status))

    val refresh = """<meta http-equiv="refresh" content="5">"""
    val queued = get("/admin/jobs/1").bodyAsText()
    assertTrue(refresh in queued, "refresh while queued")
    assertTrue(">Queued." in queued)
    assertTrue(refresh !in get("/admin").bodyAsText(), "the dashboard with its form never refreshes")

    assertTrue(t.discoveryWorker().processNext())
    assertEquals(Country.CH, t.placeSource.searches.single().country)
    val done = get("/admin/jobs/1").bodyAsText()
    assertTrue(refresh !in done, "no refresh once done")
    assertTrue("Found: 4, scraped: 4" in done)
    val dashboard = get("/admin").bodyAsText()
    assertTrue("href=\"/admin/jobs/1\"" in dashboard)
    assertTrue(Regex("""<time datetime="\d{4}-\d\d-\d\dT[\d:.]+Z">\d{4}-\d\d-\d\d \d\d:\d\d UTC</time>""").containsMatchIn(dashboard), "search time on the dashboard")
    assertTrue("Started: <time" in done && "Finished: <time" in done, "search times on the job page")
    assertTrue(">Done</span>" in dashboard)
    assertTrue("Data by OpenStreetMap contributors" in dashboard && "Data by OpenStreetMap contributors" in done)
    assertTrue("href=\"https://www.openstreetmap.org/copyright\"" in done)
    assertEquals(HttpStatusCode.NotFound, get("/admin/jobs/99").status)
  }

  @Test
  fun jobPageSplitsLooksSafeFromNeedsReview() = withAdmin {
    scrapeTwo(t)
    val jobId = search(places)
    val ids = ids(jobId)
    val body = get("/admin/jobs/$jobId").bodyAsText()
    val (safe, review) = body.split("Needs review").let { it[0] to it[1] }
    assertTrue("Looks safe (2)" in safe)
    assertTrue("Safe One" in safe && "Safe Two" in safe && "kontakt@two.ch" in safe)
    assertTrue("Review Three" in review && "Review Four" in review)
    assertTrue("Review" !in safe.substringAfter("Looks safe"))
    // No approve button without an address; edit and ignore remain.
    assertFalse("/admin/candidates/${ids["node/4"]}/approve" in body)
    assertTrue("/admin/candidates/${ids["node/4"]}/edit" in body && "/admin/candidates/${ids["node/4"]}/ignore" in body)
    assertTrue("/admin/candidates/${ids["node/3"]}/approve" in body)
    // Bulk approve carries exactly the safe pending ids and says how many slots it uses.
    val bulkForm = body.substringAfter("id=\"approve-safe\"").substringBefore("</form>")
    val hidden = Regex("name=\"id\" value=\"(\\d+)\"").findAll(bulkForm).map { it.groupValues[1].toLong() }.toList()
    assertEquals(listOf(ids["node/1"], ids["node/2"]), hidden)
    assertTrue("uses up to 2 of the 100 slots left today" in bulkForm)
    assertTrue("100 approvals left today" in body)
    // Nothing is queued by discovery itself (AC 13).
    assertEquals(0, t.rowCount())
  }

  @Test
  fun approveIgnoreAndEdit() = withAdmin {
    scrapeTwo(t)
    val jobId = search(places)
    val ids = ids(jobId)
    val one = ids.getValue("node/1")

    val approved = post("/admin/candidates/$one/approve")
    assertEquals(HttpStatusCode.OK, approved.status)
    assertTrue("id=\"outcome\">Queued<" in approved.bodyAsText())
    assertEquals("approved", status(one))
    assertEquals("queued", t.seed.mail("info@safe-one.ch").status)
    assertTrue("99 approvals left today" in approved.bodyAsText())

    // Approving again goes to the registry, which refuses it (AC 12).
    val again = post("/admin/candidates/$one/approve")
    assertTrue("Already contacted or queued" in again.bodyAsText())
    assertEquals(1, t.rowCount())

    // A second candidate with the same address is a duplicate.
    val two = ids.getValue("node/2")
    assertEquals(HttpStatusCode.SeeOther, post("/admin/candidates/$two/edit", "address" to " INFO@safe-one.ch ", "language" to "en").status)
    assertTrue("already in the registry" in get("/admin/jobs/$jobId").bodyAsText())
    assertTrue("Already contacted or queued" in post("/admin/candidates/$two/approve").bodyAsText())
    assertEquals("duplicate", status(two))
    assertEquals(1, t.rowCount())

    // Ignore; an ignored candidate cannot be approved, edited or ignored again.
    val three = ids.getValue("node/3")
    assertEquals(HttpStatusCode.SeeOther, post("/admin/candidates/$three/ignore").status)
    assertEquals("ignored", status(three))
    assertEquals(HttpStatusCode.Conflict, post("/admin/candidates/$three/approve").status)
    assertEquals(HttpStatusCode.Conflict, post("/admin/candidates/$three/edit", "address" to "info@three.ch", "language" to "de").status)
    assertEquals(HttpStatusCode.Conflict, post("/admin/candidates/$three/ignore").status)
    assertNull(t.repo.findByAddress("chef@gmail.com"))

    // Edit re-evaluates looks_safe and sets the language.
    val four = ids.getValue("node/4")
    assertEquals(HttpStatusCode.SeeOther, post("/admin/candidates/$four/edit", "address" to "info@four.ch", "language" to "en").status)
    val edited = t.discoveryRepo.findCandidate(four)!!
    assertEquals(listOf("info@four.ch", "en", 1L), listOf(edited.address, edited.language, edited.looks_safe))
    post("/admin/candidates/$four/edit", "address" to "owner@gmail.com", "language" to "de")
    assertEquals(0L, t.discoveryRepo.findCandidate(four)!!.looks_safe)
    for (fields in listOf(arrayOf("address" to "not-an-address", "language" to "de"), arrayOf("address" to "info@four.ch", "language" to "fr"))) {
      assertEquals(HttpStatusCode.BadRequest, post("/admin/candidates/$four/edit", *fields).status)
    }
    assertEquals("owner@gmail.com", t.discoveryRepo.findCandidate(four)!!.address)
    // The approved language is the edited one.
    post("/admin/candidates/$four/edit", "address" to "info@four.ch", "language" to "en")
    post("/admin/candidates/$four/approve")
    assertEquals("en", t.repo.findByAddress("info@four.ch")!!.language)
    assertEquals(HttpStatusCode.NotFound, post("/admin/candidates/999/approve").status)
  }

  @Test
  fun anUnconfirmedVisitorRequestNeverBlocksAnApproval() = withAdmin {
    val jobId = search(places)
    val one = ids(jobId).getValue("node/1")
    checkNotNull(t.requests.intake("v@mailbox.ch", "info@safe-one.ch"))
    assertTrue("id=\"outcome\">Queued<" in post("/admin/candidates/$one/approve").bodyAsText())
    assertEquals("approved", status(one))
    assertEquals("queued", t.seed.mail("info@safe-one.ch").status)
  }

  @Test
  fun visitorSubmittedAddressIsAlreadyInTheRegistry() = withAdmin {
    val jobId = search(places)
    val one = ids(jobId).getValue("node/1")
    assertEquals(QueueResult.Queued, t.seed.enqueue("info@safe-one.ch", "de"))
    assertTrue("already in the registry" in get("/admin/jobs/$jobId").bodyAsText())
    assertTrue("Already contacted or queued" in post("/admin/candidates/$one/approve").bodyAsText())
    assertEquals("duplicate", status(one))
    assertEquals(1, t.rowCount())
  }

  @Test
  fun approvingACandidateWithoutAnAddressIs400() = withAdmin {
    val jobId = search(places)
    val four = ids(jobId).getValue("node/4")
    val response = post("/admin/candidates/$four/approve")
    assertEquals(HttpStatusCode.BadRequest, response.status)
    assertTrue("no e-mail address" in response.bodyAsText())
    assertEquals(0, t.rowCount())
    assertEquals("pending", status(four))
  }

  @Test
  fun nothingIsSentWithSendingDisabled() = withAdmin("SENDING_ENABLED" to "false") {
    val jobId = search(places)
    assertEquals(0, t.rowCount())
    post("/admin/candidates/${ids(jobId).getValue("node/1")}/approve")
    assertEquals(1, t.rowCount())
    t.worker().processDue()
    assertTrue(t.mailer.attempts.isEmpty())
    assertEquals("queued", t.seed.mail("info@safe-one.ch").status)
  }

  @Test
  fun bulkApprovesOnlySafePendingCandidatesOfTheJob() = withAdmin {
    scrapeTwo(t)
    val jobId = search(places)
    val ids = ids(jobId)
    val otherJob = search(listOf(OsmPlace("node/9", "Elsewhere", "https://nine.ch", "info@nine.ch")), city = "Thun")
    val nine = ids(otherJob).getValue("node/9")
    assertEquals(QueueResult.Queued, t.seed.enqueue("kontakt@two.ch", "de"))

    // Injected: a review id, one without an address, another job's safe id and an unknown id.
    val posted = listOf(ids["node/1"], ids["node/3"], ids["node/4"], ids["node/2"], nine, 999L).map { "id" to it.toString() }
    val response = post("/admin/jobs/$jobId/approve-safe", *posted.toTypedArray())
    assertEquals(HttpStatusCode.OK, response.status)
    val result = response.bodyAsText().substringAfter("id=\"bulk-result\"").substringBefore("</ul>")
    assertTrue("Approved: 1<" in result, result)
    assertTrue("Already contacted or queued: 1<" in result, result)
    assertTrue("Not eligible: 4<" in result, result)
    assertTrue("daily limit reached: 0<" in result, result)
    assertEquals("approved", status(ids.getValue("node/1")))
    assertEquals("duplicate", status(ids.getValue("node/2")))
    assertEquals("pending", status(ids.getValue("node/3")))
    assertEquals("pending", status(nine))
    assertNull(t.repo.findByAddress("chef@gmail.com"))
    assertNull(t.repo.findByAddress("info@nine.ch"))
    assertEquals(2, t.rowCount())
  }

  @Test
  fun adminReserveStopsBulkApproveAndKeepsVisitorsSlots() =
    withAdmin("DAILY_QUEUE_CAP" to "5", "ADMIN_QUEUE_RESERVE" to "2") {
      val safe = (1..5).map { OsmPlace("node/$it", "Place $it", "https://p$it.ch", "info@p$it.ch") }
      val jobId = search(safe)
      val page = get("/admin/jobs/$jobId").bodyAsText()
      assertTrue("3 approvals left today" in page)
      assertTrue("uses up to 3 of the 3 slots left today" in page)
      assertFalse("queue-warning" in page, "visitors keep their reserve")

      val result = post("/admin/jobs/$jobId/approve-safe", *safe.indices.map { "id" to (it + 1).toString() }.toTypedArray()).bodyAsText()
      assertTrue("Approved: 3<" in result && "daily limit reached: 2<" in result && "Not eligible: 0<" in result, result)
      assertTrue("0 approvals left today" in result)
      val statuses = t.discoveryRepo.listByJob(jobId).map { it.status }
      assertEquals(listOf("approved", "approved", "approved", "pending", "pending"), statuses)

      // A single approve reports the limit and leaves the candidate pending.
      val single = post("/admin/candidates/4/approve").bodyAsText()
      assertTrue("Daily limit reached, not queued" in single)
      assertEquals("pending", status(4))

      // Visitors still have the reserve: confirms 4 and 5, then their own cap.
      val business = com.plantplate.outreach.Business("node/1", "A", null, null)
      assertEquals(QueueResult.Queued, t.seed.enqueue("a@restaurant.ch", "de", business))
      assertEquals(QueueResult.Queued, t.seed.enqueue("b@restaurant.ch", "de", business))
      assertEquals(QueueResult.QueueCapReached, t.seed.enqueue("c@restaurant.ch", "de", business))
      assertTrue("0 approvals left today" in get("/admin").bodyAsText())
      assertEquals(5, t.rowCount())
      // The admin path itself: cap minus reserve reached, and a known address is a duplicate.
      assertEquals(QueueResult.AlreadyContacted, t.requests.createAdmin("a@restaurant.ch", "de"))
      assertEquals(QueueResult.QueueCapReached, t.requests.createAdmin("d@restaurant.ch", "de"))
    }

  @Test
  fun withoutReserveBulkApproveWarnsAndCanFillTheVisitorsQueue() = withAdmin("DAILY_QUEUE_CAP" to "2") {
    val safe = (1..3).map { OsmPlace("node/$it", "Place $it", "https://p$it.ch", "info@p$it.ch") }
    val jobId = search(safe)
    val page = get("/admin/jobs/$jobId").bodyAsText()
    assertTrue("uses up to 2 of the 2 slots left today" in page)
    val warning = page.substringAfter("id=\"queue-warning\"", "")
    assertTrue("Visitors then see" in warning, "the bulk button warns before it uses every slot")

    val result = post("/admin/jobs/$jobId/approve-safe", "id" to "1", "id" to "2", "id" to "3").bodyAsText()
    assertTrue("Approved: 2<" in result && "daily limit reached: 1<" in result, result)
    assertEquals(QueueResult.QueueCapReached, t.seed.enqueue("a@restaurant.ch", "de"))
    assertEquals(QueueResult.QueueCapReached, t.requests.createAdmin("a@restaurant.ch", "de"))
    assertEquals(QueueResult.AlreadyContacted, t.requests.createAdmin("info@p1.ch", "de"))
    assertEquals(2, t.rowCount())
  }

  @Test
  fun everyPostNeedsTheCsrfTokenAndOurOrigin() = withAdmin {
    val jobId = search(places)
    val ids = ids(jobId)
    val one = ids.getValue("node/1")
    val posts = listOf(
      "/admin/jobs" to listOf("country" to "CH", "city" to "Thun"),
      "/admin/jobs/$jobId/approve-safe" to listOf("id" to one.toString()),
      "/admin/candidates/$one/approve" to emptyList(),
      "/admin/candidates/$one/ignore" to emptyList(),
      "/admin/candidates/$one/edit" to listOf("address" to "info@other.ch", "language" to "en"),
    )
    for ((path, fields) in posts) {
      assertEquals(HttpStatusCode.Forbidden, client.postWith(jar, path, csrf = null, fields = fields).status, path)
      assertEquals(HttpStatusCode.Forbidden, client.postWith(jar, path, csrf = csrf.reversed(), fields = fields).status, path)
      assertEquals(HttpStatusCode.Forbidden, client.postWith(jar, path, csrf = csrf, origin = "https://evil.example", fields = fields).status, path)
    }
    assertEquals(1, t.discoveryRepo.listJobs(10).size)
    assertEquals(0, t.rowCount())
    val candidate = t.discoveryRepo.findCandidate(one)!!
    assertEquals(listOf("pending", "info@safe-one.ch", "de"), listOf(candidate.status, candidate.address, candidate.language))
  }

  @Test
  fun notLoggedInRedirectsToTheLogin() {
    TestModule(*adminEnv).use { t ->
      testApplication {
        install(t)
        val client = createClient { followRedirects = false }
        for (response in listOf(
          client.get("/admin"),
          client.get("/admin/jobs/1"),
          client.postWith(CookieJar(), "/admin/jobs", csrf = "x", fields = listOf("country" to "CH", "city" to "Bern")),
          client.postWith(CookieJar(), "/admin/candidates/1/approve", csrf = "x"),
        )) {
          assertEquals(HttpStatusCode.Found, response.status, response.request.url.toString())
          assertEquals("/admin/login", response.headers[HttpHeaders.Location])
        }
        assertTrue(t.discoveryRepo.listJobs(10).isEmpty())
      }
    }
  }

  @Test
  fun scrapedTextIsEscapedAndOnlyHttpWebsitesAreLinked() = withAdmin {
    // Stored directly, past the worker's sanitising, as hostile as the columns allow.
    val jobId = t.discoveryRepo.insertJob(Country.CH, "Bern", null)
    val hostile = listOf(
      OsmPlace("node/1", "<script>alert(1)</script>\"'&", "javascript:alert(1)", null),
      OsmPlace("node/2", "Quote\" onmouseover=\"alert(2)", "https://evil.example/\"><script>alert(3)</script>", null),
    )
    t.discoveryRepo.insertCandidate(jobId, hostile[0], "a\"<script>alert(4)</script>@x.ch", "de", looksSafe = false, scraped = true)
    t.discoveryRepo.insertCandidate(jobId, hostile[1], null, "de", looksSafe = false, scraped = true)
    val body = get("/admin/jobs/$jobId").bodyAsText()
    assertFalse("<script" in body, "no script element survives")
    assertTrue("&lt;script&gt;alert(1)&lt;/script&gt;" in body)
    // The address lands in the edit form's value attribute, where the quote must not end it.
    assertFalse("value=\"a\"" in body)
    assertFalse("href=\"javascript:" in body, "a non-http website is not linked")
    assertTrue("javascript:alert(1)" in body, "but shown as text")
    val link = Regex("<a href=\"https://evil\\.example/[^\"]*\"[^>]*>").find(body)
    assertNotNull(link)
    assertTrue("rel=\"noopener noreferrer nofollow\"" in link.value, link.value)
  }

  @Test
  fun dashboardShowsOnlyTheOpenedCountWithTheReadReceipt() = withAdmin("READ_RECEIPT_ENABLED" to "true") {
    val tokens = listOf("a@one.ch", "b@two.ch", "c@three.ch").map { address ->
      t.seed.enqueue(address, "de")
      t.repo.findByAddress(address)!!.pixel_token!!
    }
    assertTrue(Regex("id=\"opened-count\">0<").containsMatchIn(get("/admin").bodyAsText()))
    assertTrue(t.repo.markOpened(tokens[0]))
    assertTrue(t.repo.markOpened(tokens[2]))
    val body = get("/admin").bodyAsText()
    assertTrue(">Opened mails<" in body)
    assertTrue(Regex("id=\"opened-count\">2<").containsMatchIn(body))
    // An aggregate only: no address or pixel token reaches the page.
    for (secret in tokens + listOf("one.ch", "two.ch", "three.ch")) assertFalse(secret in body, secret)
  }

  @Test
  fun dashboardShowsTheSendQueueAggregates() = withAdmin {
    t.seed.enqueue("a@one.ch", "de")
    t.seed.enqueue("b@two.ch", "de")
    assertNotNull(t.requests.intake("v@mailbox.ch", "c@three.ch"))
    t.clock.advance(java.time.Duration.ofHours(3))
    val body = get("/admin").bodyAsText()
    assertTrue(Regex("id=\"queued-restaurant-count\">2<").containsMatchIn(body), body)
    assertTrue(Regex("id=\"queued-confirm-count\">1<").containsMatchIn(body), body)
    assertTrue(Regex("id=\"queued-notify-count\">0<").containsMatchIn(body), body)
    assertTrue(Regex("id=\"unconfirmed-count\">1<").containsMatchIn(body), body)
    assertTrue(Regex("id=\"oldest-queued-hours\">3<").containsMatchIn(body), body)
    for (secret in listOf("one.ch", "two.ch", "three.ch", "mailbox")) assertFalse(secret in body, secret)
  }

  @Test
  fun dashboardShowsNoOpenedCountWithoutTheReadReceipt() = withAdmin("READ_RECEIPT_ENABLED" to "false") {
    t.seed.enqueue("a@one.ch", "de")
    val body = get("/admin").bodyAsText()
    assertFalse("opened-count" in body)
    assertFalse("Opened" in body)
  }
}
