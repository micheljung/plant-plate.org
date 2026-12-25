package com.plantplate.discovery

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import java.net.InetAddress
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.assertNotNull

class HttpWebsiteScraperTest {
  private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
  private val server = MockWebServer().also { it.start(loopback, 0) }
  private val http = SafeHttp("test-agent", { it == loopback }, setOf(server.port), { error("no DNS in tests") })
  private val scraper = HttpWebsiteScraper(http, emptySet())

  @AfterTest
  fun tearDown() {
    server.close()
  }

  /** The server's URL with the 127.0.0.1 literal (MockWebServer names it `localhost`). */
  private fun url(path: String) = server.url(path).newBuilder().host("127.0.0.1").build()

  private fun html(body: String) = MockResponse.Builder().addHeader("Content-Type", "text/html").body(body).build()

  @Test
  fun followsTheContactLinkWhenTheHomePageHasNoAddress() = runBlocking {
    server.enqueue(html("""<html lang="de-CH"><a href="/kontakt">Kontakt</a></html>"""))
    server.enqueue(html("""<p>info@roessli.ch</p>"""))
    val result = scraper.scrape(url("/").toString())
    assertEquals("info@roessli.ch", result.address)
    assertEquals("de-ch", result.htmlLang)
    assertEquals(listOf("info@roessli.ch"), result.hits.map { it.address })
    assertTrue(result.complete)
    server.takeRequest()
    assertEquals("/kontakt", server.takeRequest().url.encodedPath)
  }

  @Test
  fun anUnreachableOrOddSiteGivesAnEmptyResult() = runBlocking {
    assertEquals(ScrapeResult(null, null), scraper.scrape("not a url"))
    assertEquals(ScrapeResult(null, null, hits = emptyList(), complete = false), scraper.scrape("http://10.0.0.1/"))
    server.enqueue(MockResponse.Builder().code(500).build())
    assertEquals(ScrapeResult(null, null, hits = emptyList(), complete = false), scraper.scrape(url("/").toString()))
  }

  @Test
  fun cancellationIsRethrownNotTurnedIntoAnEmptyResult() = runBlocking {
    server.enqueue(MockResponse.Builder().headersDelay(30, TimeUnit.SECONDS).build())
    var returned: ScrapeResult? = null
    val scrape = async(Dispatchers.Default) { scraper.scrape(url("/").toString()).also { returned = it } }
    server.takeRequest(5, TimeUnit.SECONDS)
    scrape.cancel()
    // The shutdown backstop fails the socket while the coroutine is already cancelled.
    http.cancelAll()
    assertFailsWith<CancellationException> { withTimeout(5_000) { scrape.await() } }
    assertEquals(null, returned)
  }

  @Test
  fun cancelAllWithoutCancellationEndsInAnEmptyResult() = runBlocking {
    server.enqueue(MockResponse.Builder().headersDelay(30, TimeUnit.SECONDS).build())
    val scrape = async(Dispatchers.Default) { scraper.scrape(url("/").toString()) }
    server.takeRequest(5, TimeUnit.SECONDS)
    http.cancelAll()
    assertEquals(ScrapeResult(null, null, hits = emptyList(), complete = false), withTimeout(5_000) { scrape.await() })
    assertTrue(scrape.isCompleted)
  }

  // --- lookup instance (logHost = false) ----------------------------------------------------------------

  private val lookup = HttpWebsiteScraper(http, emptySet(), logHost = false)

  private fun status(code: Int) = MockResponse.Builder().code(code).build()

  private val homeWithContact = """<html lang="de"><div><a href="/kontakt">Kontakt</a></div>"""

  @Test
  fun aContactPage404KeepsTheHomeHitsAndStaysComplete() = runBlocking {
    server.enqueue(html("""$homeWithContact <p>info@x.ch</p></html>"""))
    server.enqueue(status(404))
    val result = lookup.scrape(url("/").toString())
    assertEquals(listOf("info@x.ch"), result.hits.map { it.address })
    assertTrue(result.complete)
    assertEquals("info@x.ch", result.address)
    assertEquals(2, server.requestCount)

    server.enqueue(html("""$homeWithContact <p>filiale.a@x.ch</p></html>"""))
    server.enqueue(status(410))
    val second = lookup.scrape(url("/").toString())
    assertEquals("filiale.a@x.ch", second.address)
    assertTrue(second.complete)
  }

  @Test
  fun aDeadHomePageIsCompleteWithNoHitsAndOneFetch() = runBlocking {
    val dead = ScrapeResult(null, null, hits = emptyList(), complete = true)
    server.enqueue(status(404))
    assertEquals(dead, lookup.scrape(url("/").toString()))
    server.enqueue(status(410))
    assertEquals(dead, lookup.scrape(url("/").toString()))
    server.enqueue(MockResponse.Builder().addHeader("Content-Type", "application/pdf").body("%PDF").build())
    assertEquals(dead, lookup.scrape(url("/").toString()))
    assertEquals(3, server.requestCount)
  }

  @Test
  fun aRedirectErrorOnTheHomePageIsIncomplete() = runBlocking {
    val incomplete = ScrapeResult(null, null, hits = emptyList(), complete = false)
    server.enqueue(MockResponse.Builder().code(302).build())
    assertEquals(incomplete, lookup.scrape(url("/").toString()))
    repeat(4) { server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "/r$it").build()) }
    assertEquals(incomplete, lookup.scrape(url("/").toString()))
    server.enqueue(status(503))
    assertEquals(incomplete, lookup.scrape(url("/").toString()))
  }

  @Test
  fun aForbiddenOrFailingContactPageBarsCompleteButKeepsTheHomeHit() = runBlocking {
    for (code in listOf(403, 503)) {
      server.enqueue(html("""$homeWithContact <p>Marktgasse 3, Bern filiale.a@x.ch</p></html>"""))
      server.enqueue(status(code))
      val result = lookup.scrape(url("/").toString())
      assertEquals(listOf("filiale.a@x.ch"), result.hits.map { it.address }, "$code")
      assertEquals("Marktgasse 3, Bern", result.hits.single().context.trim(), "$code")
      assertEquals(false, result.complete, "$code")
    }
  }

  @Test
  fun aContactPageOutOfBudgetKeepsTheHomeHitsAndIsIncomplete() = runBlocking {
    server.enqueue(html("""$homeWithContact <p>info@x.ch</p></html>"""))
    server.enqueue(MockResponse.Builder().addHeader("Content-Type", "text/html").body("<p>late@x.ch</p>").bodyDelay(5, TimeUnit.SECONDS).build())
    val begin = System.nanoTime()
    val result = lookup.scrape(url("/").toString(), 1500.milliseconds)
    val tookMs = (System.nanoTime() - begin) / 1_000_000
    assertEquals(listOf("info@x.ch"), result.hits.map { it.address })
    assertEquals(false, result.complete)
    assertTrue(result.timedOut)
    assertEquals("info@x.ch", result.address)
    assertTrue(tookMs < 4_000, "took $tookMs ms")
  }

  @Test
  fun theLookupParsesOnlyTheFirstPartOfAPage() = runBlocking {
    val filler = " ".repeat(HttpWebsiteScraper.PARSE_MAX)
    server.enqueue(html("<p>Bern filiale.a@x.ch</p>$filler<p>Zürich filiale.b@x.ch</p>"))
    val result = lookup.scrape(url("/").toString())
    assertEquals(listOf("filiale.a@x.ch"), result.hits.map { it.address })
  }

  @Test
  fun aZeroBudgetFetchesNothingAndIsIncomplete() = runBlocking {
    val result = lookup.scrape(url("/").toString(), kotlin.time.Duration.ZERO)
    assertEquals(ScrapeResult(null, null, hits = emptyList(), complete = false, timedOut = true), result)
    val negative = lookup.scrape(url("/").toString(), (-5).milliseconds)
    assertEquals(false, negative.complete)
  }

  @Test
  fun theAdminInstanceReadsEveryPageLikeTheLookup() = runBlocking {
    // An address on the home page no longer stops the scrape: the contact page is read too.
    server.enqueue(html("""<p>info@x.ch</p><a href="/kontakt">Kontakt</a>"""))
    server.enqueue(html("<p>Bern bern@x.ch</p>"))
    val first = scraper.scrape(url("/").toString())
    assertEquals("info@x.ch", first.address)
    assertEquals(listOf("info@x.ch", "bern@x.ch"), first.hits.map { it.address })
    assertTrue(first.complete)
    assertEquals(2, server.requestCount)

    // Home, contact and impressum: at most three fetches, the first page's address stays informational.
    server.enqueue(html("""<a href="/kontakt">Kontakt</a><a href="/impressum">Impressum</a>"""))
    server.enqueue(html("<p>nothing</p>"))
    server.enqueue(html("<p>kueche@x.ch</p>"))
    val second = scraper.scrape(url("/").toString())
    assertEquals("kueche@x.ch", second.address)
    assertEquals(listOf("kueche@x.ch"), second.hits.map { it.address })
    assertTrue(second.complete)
    assertEquals(5, server.requestCount)

    // A failing contact page keeps going to the impressum and marks the result incomplete.
    server.enqueue(html("""<a href="/kontakt">Kontakt</a><a href="/impressum">Impressum</a>"""))
    server.enqueue(status(500))
    server.enqueue(html("<p>kueche@x.ch</p>"))
    val failed = scraper.scrape(url("/").toString())
    assertEquals(listOf("kueche@x.ch"), failed.hits.map { it.address })
    assertEquals(false, failed.complete)
    assertEquals(8, server.requestCount)
  }

  @Test
  fun withoutAContactOrImpressumLinkAPrivacyAboutOrFooterLinkIsReadWithinThreeFetches() = runBlocking {
    // neither contact nor impressum: privacy and about fill both slots, the footer link is not read
    server.enqueue(html("""<a href="/datenschutz">Datenschutz</a><a href="/ueber-uns">Über uns</a><footer><a href="/team">Team</a></footer>"""))
    server.enqueue(html("<p>nothing</p>"))
    server.enqueue(html("<p>Marktgasse 3, Bern filiale.a@x.ch</p>"))
    val both = lookup.scrape(url("/").toString())
    assertEquals(listOf("filiale.a@x.ch"), both.hits.map { it.address })
    assertTrue(both.complete)
    assertEquals(listOf("/", "/datenschutz", "/ueber-uns"), List(3) { server.takeRequest().url.encodedPath })
    assertEquals(3, server.requestCount)

    // a contact link but no impressum: the one free slot goes to the privacy link
    server.enqueue(html("""<a href="/kontakt">Kontakt</a><a href="/privacy">Privacy</a><a href="/about">About</a>"""))
    server.enqueue(html("<p>nothing</p>"))
    server.enqueue(html("<p>info@x.ch</p>"))
    assertEquals(listOf("info@x.ch"), lookup.scrape(url("/").toString()).hits.map { it.address })
    assertEquals(listOf("/", "/kontakt", "/privacy"), List(3) { server.takeRequest().url.encodedPath })

    // nothing named: a link in the footer
    server.enqueue(html("""<a href="/menu">Menu</a><footer><a href="/">Home</a><a href="/legal">Rechtliches</a></footer>"""))
    server.enqueue(html("<p>info@x.ch</p>"))
    assertEquals(listOf("info@x.ch"), lookup.scrape(url("/").toString()).hits.map { it.address })
    assertEquals(listOf("/", "/legal"), List(2) { server.takeRequest().url.encodedPath })
    assertEquals(8, server.requestCount)
  }

  @Test
  fun aCloudflareEmailProtectionFooterLinkIsNotFetched() = runBlocking {
    server.enqueue(html("""<p>info@x.ch</p><footer><a href="/cdn-cgi/l/email-protection">E-Mail</a></footer>"""))
    val result = lookup.scrape(url("/").toString())
    assertEquals(listOf("info@x.ch"), result.hits.map { it.address })
    assertTrue(result.complete)
    assertEquals("/", server.takeRequest().url.encodedPath)
    assertEquals(1, server.requestCount)
  }

  @Test
  fun aContactFormOnAnyReadPageIsSeen() = runBlocking {
    server.enqueue(html("""<a href="/kontakt">Kontakt</a><form action="/search"><input name="q"></form>"""))
    server.enqueue(html("""<form method="post"><input name="name"><textarea name="message"></textarea></form>"""))
    val seen = lookup.scrape(url("/").toString())
    assertTrue(seen.formSeen)
    assertTrue(seen.hits.isEmpty())
    // a search form without a text area is no contact form
    server.enqueue(html("""<form action="/search"><input name="q"></form>"""))
    assertEquals(false, lookup.scrape(url("/").toString()).formSeen)
  }

  @Test
  fun anInvalidUrlKeepsTheDefaultsOnTheLookupInstanceToo() = runBlocking {
    assertEquals(ScrapeResult(null, null), lookup.scrape("not a url"))
    assertEquals(0, server.requestCount)
  }

  @Test
  fun aSuccessfulAdminScrapeCarriesTheHitsWithTheirContext() = runBlocking {
    server.enqueue(html("<p>Marktgasse 3, Bern info@x.ch</p>"))
    val result = scraper.scrape(url("/").toString())
    assertEquals(listOf("info@x.ch"), result.hits.map { it.address })
    assertEquals("Marktgasse 3, Bern", result.hits.single().context.trim())
    assertTrue(result.complete)
    assertEquals(1, server.requestCount)
  }

  @Test
  fun failureLogsCarryOnlyTheExceptionClass() = runBlocking {
    val logger = LoggerFactory.getLogger(HttpWebsiteScraper::class.java) as Logger
    val appender = ListAppender<ILoggingEvent>().also { it.start() }
    logger.addAppender(appender)
    try {
      server.enqueue(html("""<a href="/kontakt">Kontakt</a><a href="/impressum">Impressum</a><p>Zq9strasse 7 zq9sentinel@x.ch</p>"""))
      server.enqueue(status(500))
      server.enqueue(MockResponse.Builder().addHeader("Content-Type", "text/html").body("x").bodyDelay(5, TimeUnit.SECONDS).build())
      val result = lookup.scrape(url("/").toString(), 1500.milliseconds)
      assertEquals(false, result.complete)
      assertNotNull(result.hits.singleOrNull())
      val messages = appender.list.map { it.formattedMessage }
      assertTrue(messages.isNotEmpty())
      for (m in messages) {
        assertEquals("scrape failed (UnacceptableResponseException)", m)
      }
      val all = messages.joinToString("\n")
      for (secret in listOf("127.0.0.1", server.port.toString(), "kontakt", "HTTP 500", "zq9sentinel", "Zq9strasse")) {
        assertTrue(secret !in all, secret)
      }
    } finally {
      logger.detachAppender(appender)
    }
  }
}
