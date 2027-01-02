package com.plantplate.plugins

import com.plantplate.discovery.OsmPlace
import com.plantplate.discovery.OsmRef
import com.plantplate.outreach.Business
import com.plantplate.outreach.TerminalFailure
import com.plantplate.support.TestModule
import com.plantplate.support.confirmAndComplete
import com.plantplate.support.requestAndConfirm
import com.plantplate.support.install
import com.plantplate.support.intake
import com.plantplate.support.lookup
import com.plantplate.support.lookupIdIn
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.runBlocking
import java.io.File
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `GET`/`POST /upload/{token}` (plan AC3, AC4, AC4b): the page behind a mail's `{{Upload-URL}}`. */
class UploadTest {
  private val t = TestModule("RATE_LIMIT_PER_HOUR" to "100", "LOOKUP_RATE_LIMIT_PER_HOUR" to "100", "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100")

  @AfterTest
  fun tearDown() = t.close()

  private val checkbox = "name=\"offer_confirmed\""

  /** Queues [address] (named unless [named] is false) and returns its upload token. */
  private suspend fun queue(address: String, named: Boolean = true): String {
    val business = if (named) Business("node/1", "Zq8 Gasthaus", "Zürich", "https://zq8.ch/") else null
    return t.seed.queued(address, business = business).upload_token
  }

  /** A named row whose mail went out: uploadable. */
  private suspend fun sent(address: String, named: Boolean = true): String =
    queue(address, named).also { t.seed.send(address) }

  private fun submissions(): List<List<String?>> = DriverManager.getConnection("jdbc:sqlite:${t.path}").use { c ->
    c.createStatement().use { s ->
      s.executeQuery("SELECT status, menu_url, note FROM submission ORDER BY id").use { rs ->
        buildList { while (rs.next()) add(listOf(rs.getString(1), rs.getString(2), rs.getString(3))) }
      }
    }
  }

  private suspend fun ApplicationTestBuilder.post(
    token: String,
    confirmed: Boolean = true,
    menuUrl: String? = null,
    note: String? = null,
    website: String? = null,
    headers: Map<String, String> = emptyMap(),
    query: String = "",
  ): HttpResponse = client.submitForm(
    url = "/upload/$token$query",
    formParameters = parameters {
      if (confirmed) append("offer_confirmed", "yes")
      menuUrl?.let { append("menu_url", it) }
      note?.let { append("note", it) }
      website?.let { append("website", it) }
    },
  ) {
    headers.forEach { (name, value) -> header(name, value) }
  }

  private fun assertUploadHeaders(response: HttpResponse) {
    val what = "${response.request.method.value} ${response.status}"
    assertEquals(listOf("no-store"), response.headers.getAll(HttpHeaders.CacheControl), what)
    assertEquals(listOf("same-origin"), response.headers.getAll("Referrer-Policy"), what)
  }

  @Test
  fun getRendersTheFormForAnUploadableToken() = testApplication {
    install(t)
    val token = sent("info@zq8.ch")
    val response = client.get("/upload/$token")
    assertEquals(HttpStatusCode.OK, response.status)
    assertUploadHeaders(response)
    val body = response.bodyAsText()
    assertTrue("Zq8 Gasthaus" in body)
    assertTrue(checkbox in body && "required" in body)
    assertTrue("name=\"menu_url\"" in body && "name=\"note\"" in body)
    assertTrue("action=\"/upload/$token\"" in body)
    assertTrue("We offer clearly labelled plant-based dishes." in body)
    assertFalse("info@zq8.ch" in body || "@" in body)

    // The normal language rule: ?lang first, then Accept-Language; ?lang is carried by the form action.
    val de = client.get("/upload/$token?lang=de").bodyAsText()
    assertTrue("Wir bieten klar gekennzeichnete pflanzliche Gerichte an." in de)
    assertTrue("action=\"/upload/$token?lang=de\"" in de)
    val header = client.get("/upload/$token") { header(HttpHeaders.AcceptLanguage, "de-CH") }.bodyAsText()
    assertTrue("Wir bieten klar gekennzeichnete pflanzliche Gerichte an." in header)

    // A failed send at or after DATA may have been delivered: uploadable too.
    val postData = queue("postdata@zq8.ch").also { t.seed.fail("postdata@zq8.ch", TerminalFailure.PostData) }
    assertTrue(checkbox in client.get("/upload/$postData").bodyAsText())
  }

  @Test
  fun everyOtherTokenGetsOneNeutralPage() = testApplication {
    install(t)
    val approved = sent("used@zq8.ch")
    assertEquals(HttpStatusCode.OK, post(approved).status)
    assertTrue(t.submissions.approve(t.submissions.listPending(1).single().id))
    val tokens = listOf(
      "abc",
      "A".repeat(23),
      "AAAAAAAAAAAAAAAAAAAA.A",
      "AAAAAAAAAAAAAAAAAAAAAA", // well-formed, unknown
      sent("nameless@zq8.ch", named = false),
      queue("queued@zq8.ch"),
      queue("sending@zq8.ch").also { t.outbox.claim(t.seed.mail("sending@zq8.ch").id) },
      queue("exhausted@zq8.ch").also { t.seed.fail("exhausted@zq8.ch", TerminalFailure.RetryExhausted) },
      approved,
    )
    var neutral: ByteArray? = null
    for (token in tokens) {
      val response = client.get("/upload/$token")
      assertEquals(HttpStatusCode.OK, response.status, token)
      assertUploadHeaders(response)
      val bytes = response.bodyAsBytes()
      assertFalse(checkbox in response.bodyAsText(), token)
      assertFalse("Zq8" in response.bodyAsText(), token)
      neutral?.let { assertContentEquals(it, bytes, token) }
      neutral = bytes
    }
    assertEquals(1, submissions().size)
  }

  @Test
  fun getNeverWrites() = testApplication {
    install(t)
    val token = sent("info@zq8.ch")
    val other = sent("nameless@zq8.ch", named = false)
    client.get("/") // the app has started and opened everything it opens
    val files = listOf(File(t.path), File("${t.path}-wal"), File("${t.path}-shm"), File("${t.path}-journal"))
    fun snapshot() = files.map { if (it.exists()) it.readBytes().toList() else null }
    val rowsBefore = listOf(t.repo.findByAddress("info@zq8.ch"), t.repo.findByAddress("nameless@zq8.ch"))
    val before = snapshot()
    repeat(5) {
      for (path in listOf("/upload/$token", "/upload/$other", "/upload/AAAAAAAAAAAAAAAAAAAAAA", "/upload/x", "/upload/$token?lang=de")) {
        assertEquals(HttpStatusCode.OK, client.get(path).status, path)
      }
    }
    assertEquals(before, snapshot(), "the database files changed")
    assertEquals(rowsBefore, listOf(t.repo.findByAddress("info@zq8.ch"), t.repo.findByAddress("nameless@zq8.ch")))
    assertTrue(submissions().isEmpty())
  }

  /** A restaurant mailed under the old text (old_promise_at) that submits has its queued mails skipped at once; any other keeps them. */
  @Test
  fun aSubmissionSkipsQueuedMailsOnlyOfAnOldPromiseRestaurant() = testApplication {
    install(t)
    for ((address, oldPromise) in listOf("info@zq8.ch" to false, "old@zq8.ch" to true)) {
      val token = sent(address)
      val queuedMail = checkNotNull(t.requests.intake("v-$address", address)).let { t.requests.confirmAndComplete(it) }
      assertNotNull(queuedMail.requestId)
      if (oldPromise) t.db.driver.execute(null, "UPDATE recipient SET old_promise_at = 1 WHERE address = '$address'", 0)
      assertEquals(listOf("sent", "queued"), t.outbox.restaurantMails(t.seed.recipient(address).id).map { it.status })
      assertEquals(HttpStatusCode.OK, post(token).status)
      val expected = if (oldPromise) "skipped" else "queued"
      assertEquals(listOf("sent", expected), t.outbox.restaurantMails(t.seed.recipient(address).id).map { it.status }, address)
    }
  }

  @Test
  fun postStoresOnePendingSubmissionAndAResubmitReplacesIt() = testApplication {
    install(t)
    val token = sent("info@zq8.ch")
    val response = post(token, menuUrl = "  https://zq8.ch/menu  ", note = "  Zq8note\u0007 line\r\nnext \u0000 ")
    assertEquals(HttpStatusCode.OK, response.status)
    assertUploadHeaders(response)
    val thanks = response.bodyAsBytes()
    assertTrue("We have received your details." in response.bodyAsText())
    assertEquals(listOf(listOf("pending", "https://zq8.ch/menu", "Zq8note line\nnext")), submissions())

    val again = post(token, menuUrl = "https://other.example/")
    assertEquals(HttpStatusCode.OK, again.status)
    assertContentEquals(thanks, again.bodyAsBytes())
    assertEquals(listOf(listOf("pending", "https://other.example/", null)), submissions(), "replaced, one row")
    // While it is pending, the form stays.
    assertTrue(checkbox in client.get("/upload/$token").bodyAsText())

    // Menu URL and note are optional.
    val bare = sent("bare@zq8.ch")
    assertEquals(HttpStatusCode.OK, post(bare, menuUrl = " ", note = " \u0007 ").status)
    assertEquals(listOf("pending", null, null), submissions().last())
  }

  @Test
  fun originNullAndForeignOriginsGet403AndInsertNothing() = testApplication {
    install(t)
    val token = sent("info@zq8.ch")
    for (headers in listOf(
      mapOf("Origin" to "null"),
      mapOf("Origin" to "https://evil.ch"),
      mapOf("Referer" to "https://evil.ch/page"),
      mapOf("Origin" to "https://evil.ch", "Referer" to "https://plant-plate.test/"),
    )) {
      val response = post(token, headers = headers)
      assertEquals(HttpStatusCode.Forbidden, response.status, headers.toString())
      assertUploadHeaders(response)
      assertFalse("Zq8" in response.bodyAsText())
    }
    assertTrue(submissions().isEmpty())
    assertEquals(HttpStatusCode.OK, post(token, headers = mapOf("Origin" to "https://plant-plate.test")).status)
    assertEquals(1, submissions().size)
  }

  @Test
  fun aFilledHoneypotAnswersTheThanksPageAndInsertsNothing() = testApplication {
    install(t)
    val token = sent("info@zq8.ch")
    val real = sent("real@zq8.ch")
    val thanks = post(real).bodyAsBytes()
    assertEquals(1, submissions().size)
    // Checked first among the form checks: even an invalid form or an unknown token gets the thanks page.
    for (response in listOf(
      post(token, website = "bot"),
      post(token, confirmed = false, menuUrl = "javascript:alert(1)", website = "bot"),
      post("AAAAAAAAAAAAAAAAAAAAAA", website = "bot"),
    )) {
      assertEquals(HttpStatusCode.OK, response.status)
      assertContentEquals(thanks, response.bodyAsBytes())
    }
    assertEquals(1, submissions().size)
    assertTrue(checkbox in client.get("/upload/$token").bodyAsText(), "the honeypot did not use the token")
  }

  @Test
  fun anInvalidPostGets400WithTheFormAgain() = testApplication {
    install(t)
    val token = sent("info@zq8.ch")
    val invalid = listOf(
      Triple(false, "https://zq8.ch/menu", "fine"),
      Triple(true, "javascript:alert(1)", null),
      Triple(true, "ftp://zq8.ch/menu", null),
      Triple(true, "not a url", null),
      Triple(true, "https://zq8.ch/" + "m".repeat(486), null), // 501 characters
      Triple(true, null, "n".repeat(501)),
    )
    for ((confirmed, menuUrl, note) in invalid) {
      val response = post(token, confirmed = confirmed, menuUrl = menuUrl, note = note)
      assertEquals(HttpStatusCode.BadRequest, response.status, "$confirmed $menuUrl ${note?.length}")
      assertUploadHeaders(response)
      val body = response.bodyAsText()
      assertTrue(checkbox in body && "alert-danger" in body && "Zq8 Gasthaus" in body)
    }
    assertTrue(submissions().isEmpty())

    // Entered values come back, escaped.
    val body = post(token, confirmed = false, menuUrl = "https://zq8.ch/?a=\"><b>", note = "<script>x</script>").bodyAsText()
    assertTrue("&lt;script&gt;x&lt;/script&gt;" in body)
    assertFalse("<script>x" in body || "\"><b>" in body)
    assertTrue("https://zq8.ch/?a=&quot;&gt;&lt;b&gt;" in body)

    // Exactly 500 characters of note is fine.
    assertEquals(HttpStatusCode.OK, post(token, note = "n".repeat(500)).status)
    assertEquals(1, submissions().size)
  }

  @Test
  fun unknownAndNamelessTokensGetTheNeutralPageOnPost() = testApplication {
    install(t)
    val nameless = sent("nameless@zq8.ch", named = false)
    // A POST page's language switcher links to `/`, so it is compared with another POST.
    val neutral = post("x").bodyAsBytes()
    assertTrue("No confirmation is possible through this link." in neutral.decodeToString())
    for (token in listOf(nameless, "AAAAAAAAAAAAAAAAAAAAAA", "x", queue("queued@zq8.ch"))) {
      val response = post(token)
      assertEquals(HttpStatusCode.OK, response.status, token)
      assertContentEquals(neutral, response.bodyAsBytes(), token)
    }
    assertTrue(submissions().isEmpty())
  }

  @Test
  fun postIsRateLimitedPerClient() {
    TestModule("RATE_LIMIT_PER_HOUR" to "1").use { t ->
      testApplication {
        install(t)
        val token = runBlocking {
          t.seed.queued("info@zq8.ch", business = Business("node/1", "Zq8", null, null)).upload_token
        }
        client.submitForm("/upload/$token", parameters { append("website", "bot") })
        val limited = client.submitForm("/upload/$token", parameters { append("offer_confirmed", "yes") })
        assertEquals(HttpStatusCode.TooManyRequests, limited.status)
        assertEquals(HttpStatusCode.OK, client.get("/upload/$token").status, "GET is not rate limited")
      }
    }
  }

  /** Confirms a found restaurant through the visitor flow and sends its mail; returns the text body. */
  private suspend fun ApplicationTestBuilder.mailOfAConfirmedRestaurant(): String {
    t.placeSource.byId[OsmRef.parse("N1")!!] = OsmPlace("node/1", "Zq8 Gasthaus", "https://zq8.ch/", "info@zq8.ch", place = "Zürich")
    val id = assertNotNull(lookupIdIn(lookup(osm = "N1", name = "Zq8 Gasthaus").bodyAsText()))
    assertEquals(HttpStatusCode.OK, requestAndConfirm(t, id).status)
    t.worker().processDue()
    return t.mailer.sent.single { it.to == "info@zq8.ch" }.textBody
  }

  @Test
  fun mailUploadUrlOpensTheForm() = testApplication {
    install(t)
    val text = mailOfAConfirmedRestaurant()
    val url = assertNotNull(Regex("""https://plant-plate\.test/upload/[A-Za-z0-9_-]{22}""").find(text)).value
    assertTrue(url.startsWith("${t.config.publicBaseUrl}/upload/"))
    val response = client.get(url.removePrefix(t.config.publicBaseUrl))
    assertEquals(HttpStatusCode.OK, response.status)
    val body = response.bodyAsText()
    assertTrue(checkbox in body && "Zq8 Gasthaus" in body)
  }

  @Test
  fun mailDirectoryUrlOpensTheCatalogue() = testApplication {
    install(t)
    val text = mailOfAConfirmedRestaurant()
    // {{Verzeichnis-URL}} is derived from PUBLIC_BASE_URL and opens the catalogue in the same app.
    val url = "${t.config.publicBaseUrl}/catalogue"
    assertTrue(url in text)
    assertNull(Regex("""https://plant-plate\.test/verzeichnis""").find(text))
    val catalogue = client.get(url.removePrefix(t.config.publicBaseUrl))
    assertEquals(HttpStatusCode.OK, catalogue.status)
    assertTrue("Directory of plant-based options" in catalogue.bodyAsText())
  }
}
