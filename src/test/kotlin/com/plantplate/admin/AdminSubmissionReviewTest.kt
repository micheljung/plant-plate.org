package com.plantplate.admin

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

    suspend fun post(path: String, csrf: String? = this.csrf): HttpResponse = client.postWith(jar, path, csrf)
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
    assertTrue(t.submissions.submit(row.upload_token, menuUrl, note))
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
      assertTrue("This submission is no longer pending." in again.bodyAsText())
    }
    assertEquals(HttpStatusCode.Conflict, post("/admin/submissions/999/approve").status)
    assertEquals(HttpStatusCode.NotFound, post("/admin/submissions/x/approve").status)
  }

  @Test
  fun rejectKeepsTheBusinessOffBothListsAndCsrfIsRequired() = withAdmin {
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
    assertEquals(emptyList(), names(client.get("/no-reaction").bodyAsText()), "a rejected business does not return to /no-reaction")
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
    assertTrue(t.submissions.approve(id))
    assertEquals(listOf("Third Place"), names(client.get("/catalogue").bodyAsText()))
    val action = formAction(get("/admin/listings?q=Third").bodyAsText(), "/admin/listings/\\d+/delist")
    assertEquals(HttpStatusCode.SeeOther, post(action).status)
    assertEquals(emptyList(), names(client.get("/catalogue").bodyAsText()))
    assertEquals(0, count(client.get("/").bodyAsText(), "catalogue-count"))
  }
}
