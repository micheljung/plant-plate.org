package com.plantplate.plugins

import com.plantplate.outreach.Business
import com.plantplate.support.TestModule
import com.plantplate.support.anotherRequest
import com.plantplate.support.install
import com.plantplate.support.submitUpload
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.runBlocking
import java.io.File
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `GET`/`POST /optout/{token}`: the restaurant mail's "no further mails" link. */
class OptOutTest {
  private val t = TestModule("RATE_LIMIT_PER_HOUR" to "100")

  @AfterTest
  fun tearDown() = t.close()

  private val business = Business("node/1", "Zq8 Gasthaus", "Zürich", "https://zq8.ch/")

  private suspend fun ApplicationTestBuilder.optOut(token: String, headers: Map<String, String> = emptyMap()): HttpResponse =
    client.submitForm("/optout/$token", parameters { }) { headers.forEach { (name, value) -> header(name, value) } }

  private fun assertHeaders(response: HttpResponse) {
    assertEquals(listOf("no-store"), response.headers.getAll(HttpHeaders.CacheControl))
    assertEquals(listOf("same-origin"), response.headers.getAll("Referrer-Policy"))
  }

  @Test
  fun theGetPageOffersOneButtonAndNeverWrites() = testApplication {
    install(t)
    val row = t.seed.sent("info@zq8.ch", business = business)
    client.get("/")
    val files = listOf(File(t.path), File("${t.path}-wal"), File("${t.path}-shm"))
    fun snapshot() = files.map { if (it.exists()) it.readBytes().toList() else null }
    val before = snapshot()
    val page = client.get("/optout/${row.upload_token}")
    assertEquals(HttpStatusCode.OK, page.status)
    assertHeaders(page)
    val body = page.bodyAsText()
    assertTrue("<form action=\"/optout/${row.upload_token}\" enctype=\"application/x-www-form-urlencoded\" method=\"post\"" in body, body)
    assertTrue("No further e-mails" in body)
    assertFalse("@" in body || "Zq8" in body)
    assertTrue("Keine weiteren Mails" in client.get("/optout/${row.upload_token}?lang=de").bodyAsText())
    // Unknown and malformed tokens: the neutral page.
    for (token in listOf("AAAAAAAAAAAAAAAAAAAAAA", "x", "A".repeat(23))) {
      val neutral = client.get("/optout/$token")
      assertEquals(HttpStatusCode.OK, neutral.status)
      assertTrue("No confirmation is possible through this link." in neutral.bodyAsText())
    }
    assertEquals(before, snapshot(), "GET wrote to the database")
    assertNull(t.seed.recipient("info@zq8.ch").opted_out_at)
  }

  @Test
  fun anOptOutSkipsQueuedMailsBlocksLaterOnesAndListsNothing() = testApplication {
    install(t)
    val row = t.seed.sent("info@zq8.ch", business = business)
    t.clock.advance(Duration.ofMinutes(1))
    checkNotNull(anotherRequest(t.db, t.clock, "info@zq8.ch"))
    val response = optOut(row.upload_token)
    assertEquals(HttpStatusCode.OK, response.status)
    assertHeaders(response)
    val done = response.bodyAsBytes()
    assertTrue("You will receive no further e-mails through plant-plate.org." in done.decodeToString())
    assertEquals(t.clock.millis(), t.seed.recipient("info@zq8.ch").opted_out_at)
    assertEquals(listOf("sent", "skipped"), t.outbox.restaurantMails(row.id).map { it.status })
    // Later confirms queue nothing; the requests still count.
    assertNull(anotherRequest(t.db, t.clock, "info@zq8.ch"))
    assertEquals(3L, t.requests.countRequests(row.id))
    // A repeat and an unknown well-formed token get the same page; nothing changes.
    val stamp = t.seed.recipient("info@zq8.ch").opted_out_at
    t.clock.advance(Duration.ofMinutes(1))
    assertContentEquals(done, optOut(row.upload_token).bodyAsBytes())
    assertContentEquals(done, optOut("AAAAAAAAAAAAAAAAAAAAAA").bodyAsBytes())
    assertEquals(stamp, t.seed.recipient("info@zq8.ch").opted_out_at)
    assertTrue("No confirmation is possible through this link." in optOut("bogus").bodyAsText())

    // Neither listed nor shown as a non-responder, still counted as mailed.
    t.clock.advance(Duration.ofDays(31))
    assertFalse("Zq8 Gasthaus" in client.get("/catalogue").bodyAsText())
    assertFalse("Zq8 Gasthaus" in client.get("/no-reaction").bodyAsText())
    assertEquals(1L, t.repo.landingCounts().sent)
  }

  @Test
  fun theUploadLinkStillWorksAfterAnOptOut() = testApplication {
    install(t)
    val row = t.seed.sent("info@zq8.ch", business = business)
    assertEquals(HttpStatusCode.OK, optOut(row.upload_token).status)
    assertTrue("name=\"offer_confirmed\"" in client.get("/upload/${row.upload_token}").bodyAsText())
    val upload = client.submitUpload("/upload/${row.upload_token}", listOf("offer_confirmed" to "yes", "menu_url" to "https://zq8.ch/menu"))
    assertEquals(HttpStatusCode.OK, upload.status)
    assertEquals(1, t.submissions.listPending(10).size)
  }

  @Test
  fun aForeignOriginIsRefusedUnlessItIsTheOneClickRequestWithTheFlag() = runBlocking<Unit> {
    for (flag in listOf(false, true)) {
      TestModule("LIST_UNSUBSCRIBE_ENABLED" to flag.toString()).use { m ->
        testApplication {
          install(m)
          val row = m.seed.sent("info@zq8.ch", business = business)
          val foreign = mapOf("Origin" to "https://mail.example")
          val refused = client.submitForm("/optout/${row.upload_token}", parameters { }) { header(HttpHeaders.Origin, "https://mail.example") }
          assertEquals(HttpStatusCode.Forbidden, refused.status)
          assertEquals(HttpStatusCode.Forbidden, client.submitForm("/optout/${row.upload_token}", parameters { append("List-Unsubscribe", "Other") }) {
            foreign.forEach { (name, value) -> header(name, value) }
          }.status)
          assertNull(m.seed.recipient("info@zq8.ch").opted_out_at)
          val oneClick = client.submitForm("/optout/${row.upload_token}", parameters { append("List-Unsubscribe", "One-Click") }) {
            foreign.forEach { (name, value) -> header(name, value) }
          }
          if (flag) {
            assertEquals(HttpStatusCode.OK, oneClick.status)
            assertTrue(m.seed.recipient("info@zq8.ch").opted_out_at != null)
          } else {
            assertEquals(HttpStatusCode.Forbidden, oneClick.status)
            assertNull(m.seed.recipient("info@zq8.ch").opted_out_at)
          }
          // RFC 8058 also allows multipart.
          val other = m.seed.sent("info@other.ch", business = business)
          val multipart = client.submitFormWithBinaryData("/optout/${other.upload_token}", formData { append("List-Unsubscribe", "One-Click") }) {
            foreign.forEach { (name, value) -> header(name, value) }
          }
          assertEquals(if (flag) HttpStatusCode.OK else HttpStatusCode.Forbidden, multipart.status)
          // Origin: null is refused like every foreign origin.
          assertEquals(HttpStatusCode.Forbidden, client.submitForm("/optout/${other.upload_token}", parameters { }) { header(HttpHeaders.Origin, "null") }.status)
        }
      }
    }
  }

  @Test
  fun postIsRateLimitedPerClient() {
    TestModule("RATE_LIMIT_PER_HOUR" to "1").use { m ->
      testApplication {
        install(m)
        client.submitForm("/optout/AAAAAAAAAAAAAAAAAAAAAA", parameters { })
        assertEquals(HttpStatusCode.TooManyRequests, client.submitForm("/optout/AAAAAAAAAAAAAAAAAAAAAA", parameters { }).status)
        assertEquals(HttpStatusCode.OK, client.get("/optout/AAAAAAAAAAAAAAAAAAAAAA").status, "GET is not rate limited")
      }
    }
  }
}
