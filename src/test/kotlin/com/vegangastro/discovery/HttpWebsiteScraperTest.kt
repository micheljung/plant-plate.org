package com.vegangastro.discovery

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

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
    assertEquals(ScrapeResult("info@roessli.ch", "de-ch"), scraper.scrape(url("/").toString()))
    server.takeRequest()
    assertEquals("/kontakt", server.takeRequest().url.encodedPath)
  }

  @Test
  fun anUnreachableOrOddSiteGivesAnEmptyResult() = runBlocking {
    assertEquals(ScrapeResult(null, null), scraper.scrape("not a url"))
    assertEquals(ScrapeResult(null, null), scraper.scrape("http://10.0.0.1/"))
    server.enqueue(MockResponse.Builder().code(500).build())
    assertEquals(ScrapeResult(null, null), scraper.scrape(url("/").toString()))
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
    assertEquals(ScrapeResult(null, null), withTimeout(5_000) { scrape.await() })
    assertTrue(scrape.isCompleted)
  }
}
