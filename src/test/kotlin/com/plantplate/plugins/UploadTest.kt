package com.plantplate.plugins

import com.plantplate.support.approve
import com.plantplate.support.reject
import com.plantplate.discovery.OsmPlace
import com.plantplate.discovery.OsmRef
import com.plantplate.outreach.Business
import com.plantplate.outreach.TerminalFailure
import com.plantplate.support.TestModule
import com.plantplate.support.confirmAndComplete
import com.plantplate.support.requestAndConfirm
import com.plantplate.support.install
import com.plantplate.support.submitUpload
import com.plantplate.support.intake
import com.plantplate.support.lookup
import com.plantplate.support.lookupIdIn
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import com.plantplate.support.Images
import io.ktor.http.content.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicLong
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

/** `GET`/`POST /upload/{token}`: the page behind a mail's `{{Upload-URL}}`, proof by menu link or photo. */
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

  /** The stored photo of the single submission, or null. */
  private fun storedPhoto(): ByteArray? = DriverManager.getConnection("jdbc:sqlite:${t.path}").use { c ->
    c.createStatement().use { s -> s.executeQuery("SELECT photo FROM submission").use { rs -> if (rs.next()) rs.getBytes(1) else null } }
  }

  private fun revision(): Long = DriverManager.getConnection("jdbc:sqlite:${t.path}").use { c ->
    c.createStatement().use { s -> s.executeQuery("SELECT revision FROM submission").use { rs -> rs.getLong(1) } }
  }

  /** The multipart upload form; by default ticked with a menu link as proof. */
  private suspend fun ApplicationTestBuilder.post(
    token: String,
    confirmed: Boolean = true,
    menuUrl: String? = "https://zq8.ch/menu",
    note: String? = null,
    website: String? = null,
    photo: ByteArray? = null,
    fileName: String = "menu.jpg",
    headers: Map<String, String> = emptyMap(),
    query: String = "",
  ): HttpResponse = client.submitFormWithBinaryData(
    url = "/upload/$token$query",
    formData = formData {
      if (confirmed) append("offer_confirmed", "yes")
      menuUrl?.let { append("menu_url", it) }
      note?.let { append("note", it) }
      website?.let { append("website", it) }
      photo?.let {
        append(
          "photo", it,
          Headers.build {
            append(HttpHeaders.ContentDisposition, "filename=\"$fileName\"")
            append(HttpHeaders.ContentType, "image/jpeg")
          },
        )
      }
    },
  ) {
    headers.forEach { (name, value) -> header(name, value) }
  }

  /** A chunked body (no Content-Length) of [bytes]; [written] counts what the server let the client write. */
  private fun chunked(bytes: ByteArray, written: AtomicLong) = object : OutgoingContent.WriteChannelContent() {
    override val contentType = ContentType.MultiPart.FormData.withParameter("boundary", "zq8")
    override val contentLength: Long? = null
    override suspend fun writeTo(channel: ByteWriteChannel) {
      var i = 0
      while (i < bytes.size) {
        val n = minOf(8192, bytes.size - i)
        channel.writeFully(bytes, i, i + n)
        channel.flush()
        written.addAndGet(n.toLong())
        i += n
      }
    }
  }

  /** A multipart body with the box ticked and a [size]-byte photo part. */
  private fun bigBody(size: Int): ByteArray =
    ("--zq8\r\nContent-Disposition: form-data; name=\"offer_confirmed\"\r\n\r\nyes\r\n" +
      "--zq8\r\nContent-Disposition: form-data; name=\"photo\"; filename=\"a.jpg\"\r\nContent-Type: image/jpeg\r\n\r\n")
      .toByteArray() + ByteArray(size) { 'x'.code.toByte() } + "\r\n--zq8--\r\n".toByteArray()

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
    assertTrue("type=\"file\" name=\"photo\"" in body && "accept=\"image/jpeg,image/png\"" in body)
    assertTrue("enctype=\"multipart/form-data\"" in body)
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
    assertTrue(t.submissions.approve(t.submissions.listPending(1).single()))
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

    // The note is optional; a photo alone is proof.
    val bare = sent("bare@zq8.ch")
    assertEquals(HttpStatusCode.OK, post(bare, menuUrl = " ", note = " \u0007 ", photo = Images.jpeg()).status)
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
    // Checked first among the form checks: even an invalid form gets the thanks page.
    for (response in listOf(
      post(token, website = "bot"),
      post(token, confirmed = false, menuUrl = "javascript:alert(1)", website = "bot"),
    )) {
      assertEquals(HttpStatusCode.OK, response.status)
      assertContentEquals(thanks, response.bodyAsBytes())
    }
    // The token comes before the body: an unknown one gets the neutral page.
    assertTrue("No confirmation is possible through this link." in post("AAAAAAAAAAAAAAAAAAAAAA", website = "bot").bodyAsText())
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
      // The box and a note alone are no proof.
      Triple(true, null, "we have plant-based dishes"),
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
  fun aLinkAPhotoOrBothAreProofNeitherIsNot() = testApplication {
    install(t)
    val link = sent("link@zq8.ch")
    val photo = sent("photo@zq8.ch")
    val both = sent("both@zq8.ch")
    val neither = sent("neither@zq8.ch")
    assertEquals(HttpStatusCode.OK, post(link, menuUrl = "https://zq8.ch/menu").status)
    assertEquals(HttpStatusCode.OK, post(photo, menuUrl = null, photo = Images.png()).status)
    assertEquals(HttpStatusCode.OK, post(both, menuUrl = "https://zq8.ch/menu", photo = Images.jpeg()).status)
    assertEquals(HttpStatusCode.BadRequest, post(neither, menuUrl = null).status)
    // An empty file part (no file chosen) is no photo.
    assertEquals(HttpStatusCode.BadRequest, post(neither, menuUrl = null, photo = ByteArray(0)).status)
    assertEquals(3, submissions().size)
    // A form that is not multipart is not accepted either.
    val urlencoded = client.submitForm("/upload/$neither", parameters { append("offer_confirmed", "yes"); append("menu_url", "https://zq8.ch/") })
    assertEquals(HttpStatusCode.BadRequest, urlencoded.status)
    assertEquals(3, submissions().size)
  }

  @Test
  fun anUnreadablePhotoGets400AndStoresNothing() = testApplication {
    install(t)
    val token = sent("info@zq8.ch")
    for (bad in listOf(Images.gif(), Images.pngHeader(6000, 5000), Images.jpeg().copyOf(100))) {
      val response = post(token, menuUrl = null, photo = bad)
      assertEquals(HttpStatusCode.BadRequest, response.status)
      assertUploadHeaders(response)
      val body = response.bodyAsText()
      assertTrue("We could not read the photo." in body && checkbox in body, body)
    }
    // A valid link does not excuse an unreadable photo.
    assertEquals(HttpStatusCode.BadRequest, post(token, photo = Images.gif()).status)
    assertTrue(submissions().isEmpty())
  }

  @Test
  fun aPhotoIsStoredUprightAndWithoutMetadata() = testApplication {
    install(t)
    val token = sent("info@zq8.ch")
    val photo = Images.withExif(Images.jpeg(Images.halves(40, 20)), 6, description = "zq9sentinel")
    assertEquals(HttpStatusCode.OK, post(token, menuUrl = null, photo = photo, fileName = "zq9sentinel.jpg").status)
    val stored = assertNotNull(storedPhoto())
    assertFalse("zq9sentinel" in String(stored, Charsets.ISO_8859_1))
    val image = Images.read(stored)
    assertEquals(20 to 40, image.width to image.height)
    assertTrue(Images.isRed(image, 10, 5) && !Images.isRed(image, 10, 35), "rotated: the left half is on top")
  }

  /** The token is checked before the body: an unknown token's 6 MB body is never read. */
  @Test
  fun anUnknownTokensLargeBodyIsNotRead() = testApplication {
    install(t)
    val written = AtomicLong()
    val response = client.post("/upload/AAAAAAAAAAAAAAAAAAAAAA") { setBody(chunked(bigBody(6_000_000), written)) }
    assertEquals(HttpStatusCode.OK, response.status)
    assertTrue("No confirmation is possible through this link." in response.bodyAsText())
    // Only what the test engine buffers, far below the cap a read would consume.
    assertTrue(written.get() < 3_000_000, "written ${written.get()}")
  }

  @Test
  fun aBodyAboveTheLimitGets413WithOrWithoutContentLength() = testApplication {
    install(t)
    val token = sent("info@zq8.ch")
    val declared = client.post("/upload/$token") {
      contentType(ContentType.MultiPart.FormData.withParameter("boundary", "zq8"))
      setBody(bigBody(6_000_000))
    }
    assertEquals(HttpStatusCode.PayloadTooLarge, declared.status)
    assertUploadHeaders(declared)
    assertTrue("The photo may be at most 5 MB." in declared.bodyAsText())
    val written = AtomicLong()
    val chunkedResponse = client.post("/upload/$token") { setBody(chunked(bigBody(6_000_000), written)) }
    assertEquals(HttpStatusCode.PayloadTooLarge, chunkedResponse.status)
    assertTrue(submissions().isEmpty())
    // Just under the limit is read (and here refused as an unreadable photo, not as too large).
    val under = client.post("/upload/$token") {
      contentType(ContentType.MultiPart.FormData.withParameter("boundary", "zq8"))
      setBody(bigBody(5 * 1024 * 1024))
    }
    assertEquals(HttpStatusCode.BadRequest, under.status)
  }

  @Test
  fun aPendingAnswerIsReplacedARejectedOneMayBeResentAnApprovedOneIsFinal() = testApplication {
    install(t)
    val token = sent("info@zq8.ch")
    assertEquals(HttpStatusCode.OK, post(token, menuUrl = null, photo = Images.jpeg()).status)
    assertEquals(0L, revision())
    val pendingPage = client.get("/upload/$token").bodyAsText()
    assertTrue("A new upload replaces it." in pendingPage && checkbox in pendingPage)

    assertEquals(HttpStatusCode.OK, post(token, menuUrl = "https://zq8.ch/new").status)
    assertEquals(1L, revision())
    assertEquals(listOf(listOf("pending", "https://zq8.ch/new", null)), submissions())
    assertNull(storedPhoto(), "the replaced photo is gone")

    assertTrue(t.submissions.reject(t.submissions.listPending(1).single()))
    val rejectedPage = client.get("/upload/$token").bodyAsText()
    assertTrue("We could not accept your last submission yet." in rejectedPage && checkbox in rejectedPage)
    assertEquals(HttpStatusCode.OK, post(token, menuUrl = "https://zq8.ch/third").status)
    assertEquals(2L, revision())
    assertEquals("pending", submissions().single()[0])

    assertTrue(t.submissions.approve(t.submissions.listPending(1).single()))
    val approved = client.get("/upload/$token").bodyAsText()
    assertTrue("No confirmation is possible through this link." in approved && checkbox !in approved)
    assertTrue("No confirmation is possible through this link." in post(token).bodyAsText())
    assertEquals("approved", submissions().single()[0])
  }

  /** A body that sends [head] bytes, then waits for [release] before the rest: a slow sender. */
  private fun stalled(bytes: ByteArray, head: Int, release: CompletableDeferred<Unit>) = object : OutgoingContent.WriteChannelContent() {
    override val contentType = ContentType.MultiPart.FormData.withParameter("boundary", "zq8")
    override val contentLength: Long? = null
    override suspend fun writeTo(channel: ByteWriteChannel) {
      channel.writeFully(bytes, 0, head)
      channel.flush()
      release.await()
      channel.writeFully(bytes, head, bytes.size)
      channel.flush()
    }
  }

  /** With every upload slot taken by a slow body, a further upload gets 503 before its body is read; then slots free up. */
  @Test
  fun aFurtherUploadWaitsBrieflyForASlotThenGets503() {
    TestModule("UPLOAD_CONCURRENCY" to "1", "RATE_LIMIT_PER_HOUR" to "100").use { m ->
      testApplication {
        install(m)
        val token = m.seed.sent("info@zq8.ch", business = Business("node/1", "Zq8 Gasthaus", "Zürich", null)).upload_token
        val other = m.seed.sent("other@zq8.ch", business = Business("node/2", "Zq8 Other", "Zürich", null)).upload_token
        val release = CompletableDeferred<Unit>()
        val body = ("--zq8\r\nContent-Disposition: form-data; name=\"offer_confirmed\"\r\n\r\nyes\r\n" +
          "--zq8\r\nContent-Disposition: form-data; name=\"menu_url\"\r\n\r\nhttps://zq8.ch/menu\r\n--zq8--\r\n").toByteArray()
        coroutineScope {
          val slow = async { client.post("/upload/$token") { setBody(stalled(body, 10, release)) } }
          delay(500)
          val written = AtomicLong()
          val busy = client.post("/upload/$other") { setBody(chunked(bigBody(1_000_000), written)) }
          assertEquals(HttpStatusCode.ServiceUnavailable, busy.status)
          assertUploadHeaders(busy)
          release.complete(Unit)
          assertEquals(HttpStatusCode.OK, slow.await().status)
        }
        assertEquals(HttpStatusCode.OK, client.submitUpload("/upload/$other", listOf("offer_confirmed" to "yes", "menu_url" to "https://zq8.ch/menu")).status, "the slot is free again")
        assertEquals(2, m.submissions.listPending(10).size)
      }
    }
  }

  @Test
  fun aBodySlowerThanTheReadTimeoutGets408AndStoresNothing() {
    TestModule("UPLOAD_READ_TIMEOUT_SECONDS" to "1").use { m ->
      testApplication {
        install(m)
        val token = m.seed.sent("info@zq8.ch", business = Business("node/1", "Zq8 Gasthaus", "Zürich", null)).upload_token
        val release = CompletableDeferred<Unit>()
        val response = client.post("/upload/$token") { setBody(stalled(bigBody(1000), 10, release)) }
        release.complete(Unit)
        assertEquals(HttpStatusCode.RequestTimeout, response.status)
        assertTrue("The upload took too long." in response.bodyAsText())
        assertTrue(m.submissions.listPending(10).isEmpty())
        // The slot was released: a normal upload still works.
        assertEquals(HttpStatusCode.OK, client.submitUpload("/upload/$token", listOf("offer_confirmed" to "yes", "menu_url" to "https://zq8.ch/menu")).status)
      }
    }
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
  fun mailOptOutUrlOpensTheOptOutPage() = testApplication {
    install(t)
    val text = mailOfAConfirmedRestaurant()
    // {{Abmelde-URL}} is derived from PUBLIC_BASE_URL and the recipient's token and opens the opt-out page.
    val url = assertNotNull(Regex("""https://plant-plate\.test/optout/[A-Za-z0-9_-]{22}""").find(text)).value
    val page = client.get(url.removePrefix(t.config.publicBaseUrl))
    assertEquals(HttpStatusCode.OK, page.status)
    assertTrue("No further e-mails" in page.bodyAsText())
  }
}
