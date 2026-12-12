package com.plantplate.plugins

import com.plantplate.outreach.Business
import com.plantplate.outreach.SubmitResult
import com.plantplate.outreach.TerminalFailure
import com.plantplate.support.TestModule
import com.plantplate.support.install
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** AC6, AC8, AC9, AC12 (public side): `GET /catalogue`. */
class CatalogueTest {
  private val t = TestModule()

  @AfterTest
  fun tearDown() = t.close()

  /** The business names listed on [body], in page order. */
  private fun names(body: String): List<String> =
    Regex("<div class=\"fw-semibold\">([^<]*)</div>").findAll(body).map { it.groupValues[1] }.toList()

  private fun landingCount(body: String, id: String): Long =
    assertNotNull(Regex("id=\"$id\">(\\d+)<").find(body), id).groupValues[1].toLong()

  /** A sent, named business with a submission decided as [decision] (null: stays pending). */
  private suspend fun submitted(address: String, name: String, decision: String?, menuUrl: String? = null): Long {
    val row = t.sentBusiness(address, name)
    assertTrue(t.submissions.submit(row.upload_token, menuUrl, "a note"))
    val id = t.submissions.listPending(100).single { it.name == name }.id
    when (decision) {
      "approved" -> assertTrue(t.submissions.approve(id))
      "rejected" -> assertTrue(t.submissions.reject(id))
    }
    return row.id
  }

  @Test
  fun listsOnlyApprovedNamedNotDelistedBusinesses() = testApplication {
    install(t)
    val empty = client.get("/catalogue")
    assertEquals(HttpStatusCode.OK, empty.status)
    assertTrue("No entries yet." in empty.bodyAsText())

    submitted("zq8a@approved.ch", "Approved Place", "approved", menuUrl = "https://approved.ch/menu")
    submitted("zq8b@pending.ch", "Pending Place", null)
    submitted("zq8c@rejected.ch", "Rejected Place", "rejected")
    val delisted = submitted("zq8d@delisted.ch", "Delisted Place", "approved")
    assertTrue(t.repo.delist(delisted))
    t.sentBusiness("zq8e@legacy.ch", name = null) // legacy / admin-queued: never listed, counted as sent
    t.sentBusiness("zq8f@silent.ch", "Silent Place") // no submission: not in the catalogue

    val body = client.get("/catalogue").bodyAsText()
    assertEquals(listOf("Approved Place"), names(body))
    assertTrue("Zürich" in body)
    // Website host linked to the stored URL, and the menu link, both with the outgoing rel.
    assertTrue("<a href=\"https://example.org/\" rel=\"nofollow noopener noreferrer\">example.org</a>" in body, body)
    assertTrue("<a href=\"https://approved.ch/menu\" rel=\"nofollow noopener noreferrer\">Menu</a>" in body, body)
    // No address, token, pixel token, date or @ anywhere in the page.
    val row = assertNotNull(t.repo.findByAddress("zq8a@approved.ch"))
    for (secret in listOf("@", "zq8a", row.upload_token, assertNotNull(row.pixel_token), "2026-", "<time")) {
      assertFalse(secret in body, secret)
    }
    // The removal line links the legal notice.
    val removal = body.substringAfter("id=\"removal\"").substringBefore("</p>")
    assertTrue("href=\"/impressum\"" in removal, removal)
    assertTrue("href=\"/impressum?lang=de\"" in client.get("/catalogue?lang=de").bodyAsText())

    // The landing count equals the list's total; delisted and nameless rows only count as sent.
    val landing = client.get("/").bodyAsText()
    assertEquals(1, landingCount(landing, "catalogue-count"))
    assertEquals(6, landingCount(landing, "sent-count"))
  }

  @Test
  fun unsafeStoredUrlsAreNotLinked() = testApplication {
    install(t)
    val row = t.sentBusiness("zq8a@approved.ch", "Approved Place", website = "javascript:alert(1)")
    assertTrue(t.submissions.submit(row.upload_token, "ftp://approved.ch/menu", null))
    assertTrue(t.submissions.approve(t.submissions.listPending(1).single().id))
    val body = client.get("/catalogue").bodyAsText()
    assertEquals(listOf("Approved Place"), names(body))
    assertFalse("javascript:" in body)
    assertFalse("ftp:" in body)
  }

  @Test
  fun pagesHoldFiftyRowsOrderedByName() = testApplication {
    install(t)
    // 51 approved businesses, inserted in reverse name order.
    for (i in 51 downTo 1) submitted("zq8-$i@b$i.ch", "Place %02d".format(i), "approved")
    val first = client.get("/catalogue").bodyAsText()
    assertEquals((1..50).map { "Place %02d".format(it) }, names(first))
    assertTrue("href=\"/catalogue?page=1\"" in first, "next link")
    assertFalse("page=-1" in first)
    val second = client.get("/catalogue?page=1").bodyAsText()
    assertEquals(listOf("Place 51"), names(second))
    assertTrue("href=\"/catalogue?page=0\"" in second, "previous link")
    assertFalse("page=2" in second)
    assertTrue("href=\"/catalogue?page=1&amp;lang=de\"" in client.get("/catalogue?lang=de").bodyAsText())
    // A bad page parameter is page 0; a page beyond the end is empty.
    for (page in listOf("abc", "-1", "1001", "")) assertEquals(names(first), names(client.get("/catalogue?page=$page").bodyAsText()), page)
    assertTrue("No entries yet." in client.get("/catalogue?page=5").bodyAsText())
    assertEquals(51, landingCount(client.get("/").bodyAsText(), "catalogue-count"))
  }

  @Test
  fun failedRowsWithAnApprovedSubmissionAreStillListed() = testApplication {
    install(t)
    // The upload rule accepts failed/post_data rows (the mail may have arrived); once approved they list.
    assertEquals(SubmitResult.Queued, t.repo.submit("zq8@failed.ch", "de", business = Business("node/9", "Failed Place", null, null)))
    val row = assertNotNull(t.repo.findByAddress("zq8@failed.ch"))
    t.repo.claim(row.id)
    t.repo.markFailed(row.id, TerminalFailure.PostData)
    assertTrue(t.submissions.submit(row.upload_token, null, null))
    assertTrue(t.submissions.approve(t.submissions.listPending(1).single().id))
    val body = client.get("/catalogue").bodyAsText()
    assertEquals(listOf("Failed Place"), names(body))
    assertFalse("–" in body.substringAfter("vg-listing"), "a missing city renders nothing")
  }
}
