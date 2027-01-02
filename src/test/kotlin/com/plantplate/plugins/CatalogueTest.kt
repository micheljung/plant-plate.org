package com.plantplate.plugins

import com.plantplate.support.PROOF_PHOTO
import com.plantplate.support.approve
import com.plantplate.support.reject
import com.plantplate.support.anotherRequest
import com.plantplate.outreach.Business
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
    // Without a menu link a photo is the proof (an approval needs one).
    assertTrue(t.submissions.submit(row.upload_token, menuUrl, "a note", photo = if (menuUrl == null) PROOF_PHOTO else null))
    val pending = t.submissions.listPending(100).single { it.name == name }
    when (decision) {
      "approved" -> assertTrue(t.submissions.approve(pending))
      "rejected" -> assertTrue(t.submissions.reject(pending))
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
    assertTrue(t.submissions.approve(t.submissions.listPending(1).single()))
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
    val row = t.seed.failed("zq8@failed.ch", TerminalFailure.PostData, business = Business("node/9", "Failed Place", null, null))
    assertTrue(t.submissions.submit(row.upload_token, null, null, photo = PROOF_PHOTO))
    assertTrue(t.submissions.approve(t.submissions.listPending(1).single()))
    val body = client.get("/catalogue").bodyAsText()
    assertEquals(listOf("Failed Place"), names(body))
    assertFalse("–" in body.substringAfter("vg-listing"), "a missing city renders nothing")
  }

  private suspend fun imported(n: Int, label: String, name: String = "Imp %03d".format(n), city: String? = "Bern") =
    t.osmListings.upsert("node/$n", "CH", name, city, "https://imp$n.example/", label, 1)

  private fun osmNames(body: String): List<String> = names(body.substringAfter("id=\"osm-listings\"", ""))

  @Test
  fun osmSectionGroupsByLabelAfterTheOwnerListWithSourceNote() = testApplication {
    install(t)
    assertFalse("osm-listings" in client.get("/catalogue").bodyAsText(), "no section without imported places")
    submitted("zq8@owner.ch", "Owner Place", "approved")
    imported(1, "yes", "Options Place")
    imported(2, "only", "Pure Place")
    imported(3, "only", "Gone Place")
    assertTrue(t.osmListings.delist("node/3"))
    val body = client.get("/catalogue").bodyAsText()
    assertEquals(listOf("Owner Place", "Pure Place", "Options Place"), names(body), "owner first, then only, then yes")
    assertTrue(body.indexOf("Owner Place") < body.indexOf("id=\"osm-listings\""))
    assertTrue("From OpenStreetMap" in body && "© OpenStreetMap contributors (ODbL)" in body)
    assertTrue("Purely plant-based" in body && "Offers plant-based options" in body)
    assertTrue(body.indexOf("Purely plant-based") < body.indexOf("Pure Place") && body.indexOf("Pure Place") < body.indexOf("Offers plant-based options"))
    assertFalse("vegan" in body.lowercase())
    assertTrue("Aus OpenStreetMap" in client.get("/catalogue?lang=de").bodyAsText())
    // The landing catalogue count stays owner-only.
    assertEquals(1, landingCount(client.get("/").bodyAsText(), "catalogue-count"))
  }

  @Test
  fun anOwnerEntryHidesTheSamePlaceInTheOsmSection() = testApplication {
    install(t)
    val row = t.seed.sent("zq8@dup.ch", business = Business("node/5", "Dup Place", "Bern", null))
    assertTrue(t.submissions.submit(row.upload_token, null, null, photo = PROOF_PHOTO))
    assertTrue(t.submissions.approve(t.submissions.listPending(10).single()))
    imported(5, "yes", "Dup Place")
    imported(6, "yes", "Other Imported")
    val body = client.get("/catalogue").bodyAsText()
    assertEquals(listOf("Dup Place", "Other Imported"), names(body))
    assertEquals(listOf("Other Imported"), osmNames(body))
  }

  @Test
  fun osmListIsPagedIndependentlyAndKeepsTheOtherParameters() = testApplication {
    install(t)
    submitted("zq8@a.ch", "Owner A", "approved")
    for (n in 1..51) imported(n, "yes")
    val first = client.get("/catalogue").bodyAsText()
    assertEquals(50, osmNames(first).size)
    assertTrue("href=\"/catalogue?osm=1\"" in first, "next osm link")
    val second = client.get("/catalogue?osm=1").bodyAsText()
    assertEquals(listOf("Imp 051"), osmNames(second))
    assertEquals(listOf("Owner A"), names(second).take(1), "the owner list stays on its page")
    assertTrue("href=\"/catalogue?osm=0\"" in second, "previous osm link")
    // The owner pager keeps ?osm=n, the OSM pager keeps ?page=n and ?lang.
    for (n in 1..50) submitted("zq8@o$n.ch", "Owner %03d".format(n), "approved")
    val both = client.get("/catalogue?page=1&osm=1&lang=de").bodyAsText()
    assertTrue("href=\"/catalogue?page=0&amp;osm=1&amp;lang=de\"" in both, both.substringAfter("Seiten"))
    assertTrue("href=\"/catalogue?osm=0&amp;page=1&amp;lang=de\"" in both)
  }

  private val web = "https://example.org/"

  /** A sent, approved recipient: its first request names [firstRef]/[firstCity], each of [more] adds a confirmed visitor request. */
  private suspend fun approvedChain(address: String, name: String, firstRef: String, firstCity: String, vararg more: Pair<String, String>): Long {
    val row = t.seed.sent(address, business = Business(firstRef, name, firstCity, web))
    for ((ref, city) in more) t.seed.enqueue(address, business = Business(ref, name, city, web))
    assertTrue(t.submissions.submit(row.upload_token, null, null, photo = PROOF_PHOTO))
    assertTrue(t.submissions.approve(t.submissions.listPending(100).single { it.name == name }))
    return row.id
  }

  /** AC8: the city of a recipient with confirmed requests for several refs is not shown; one ref keeps it. */
  @Test
  fun aChainShowsNoCityAndASingleRefKeepsIt() = testApplication {
    install(t)
    approvedChain("zq8@kette.ch", "Kette", "node/1", "Bern", "node/2" to "Zürich")
    approvedChain("zq8@twice.ch", "Twice", "node/3", "Basel", "node/3" to "Basel")
    val body = client.get("/catalogue").bodyAsText()
    assertEquals(listOf("Kette", "Twice"), names(body))
    assertFalse("Bern" in body || "Zürich" in body, body)
    assertTrue("Basel" in body, "two requests for the same ref keep the city")
  }

  /** AC10 and AC11 (Q4): the OSM section dedupes over every linked ref, NULL refs stay harmless, a delist writes all refs. */
  @Test
  fun theOsmSectionDedupesOverLinkedRefsAndAChainDelistHidesAllOfThem() = testApplication {
    install(t)
    val kette = approvedChain("zq8@kette.ch", "Kette", "node/1", "Bern", "node/2" to "Zürich")
    approvedChain("zq8@nullref.ch", "Null Ref", "node/5", "Bern")
    anotherRequest(t.db, t.clock, "zq8@nullref.ch") // a confirmed request without a ref (the row is what matters)
    for (n in 1..4) imported(n, "yes")
    val body = client.get("/catalogue").bodyAsText()
    assertEquals(listOf("Imp 003", "Imp 004"), osmNames(body), "node/1 and node/2 are owner refs")

    assertTrue(t.repo.delist(kette))
    val after = client.get("/catalogue").bodyAsText()
    assertEquals(listOf("Imp 003", "Imp 004"), osmNames(after), "both refs are in osm_delisted")
    assertFalse(t.osmListings.isImportedListedRef("node/1") || t.osmListings.isImportedListedRef("node/2"))

    // AC11b: a request confirmed after the delist is not written.
    anotherRequest(t.db, t.clock, "zq8@kette.ch", osmRef = "node/3") // no mail for a delisted business, the request row stays
    assertTrue(t.osmListings.isImportedListedRef("node/3"))
    assertEquals(listOf("Imp 003", "Imp 004"), osmNames(client.get("/catalogue").bodyAsText()))
  }
}
