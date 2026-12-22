package com.plantplate.tools

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.plantplate.discovery.AddressHit
import com.plantplate.discovery.HttpWebsiteScraper
import com.plantplate.discovery.SafeHttp
import com.plantplate.discovery.ScrapeResult
import com.plantplate.support.FakeScraper
import com.plantplate.support.TestModule
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.slf4j.LoggerFactory
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ReplayResolutionTest {
  private val scraper = FakeScraper()

  private fun run(vararg sites: ReplaySite) = runBlocking { replay(sites.toList(), scraper, 5.seconds) }

  private fun hit(address: String, context: String = "") = AddressHit(address, context)

  @Test
  fun bothResolvedTheSame() {
    scraper.results["https://a.ch"] = ScrapeResult("info@a.ch", "de")
    assertEquals(ReplayCounts(sampled = 1, fetchedOk = 1, same = 1), run(ReplaySite("https://a.ch", "Bern")))
  }

  @Test
  fun aChainResolvesToTheLocationInsteadOfTheFirstAddress() {
    // Local parts name no city: the context of each address (its own block with street and city) decides.
    scraper.results["https://k.ch"] = ScrapeResult(
      "filiale1@k.ch",
      "de",
      listOf(hit("filiale1@k.ch", "Bahnhofstrasse 10, 8001 Zürich"), hit("filiale2@k.ch", "Marktgasse 3, 3011 Bern")),
      complete = true,
    )
    assertEquals(ReplayCounts(sampled = 1, fetchedOk = 1, different = 1), run(ReplaySite("https://k.ch", "Bern")))
  }

  @Test
  fun newResolvesWhereOldDidNot() {
    // The first address was foreign (old: none); the own one sits next to the city.
    scraper.results["https://n.ch"] = ScrapeResult("x@gmail.com", "de", listOf(hit("x@gmail.com"), hit("filiale1@n.ch", "Marktgasse 3, 3011 Bern")), complete = true)
    assertEquals(ReplayCounts(sampled = 1, fetchedOk = 1, newOnly = 1), run(ReplaySite("https://n.ch", "Bern")))
  }

  @Test
  fun oldResolvedButTheAmbiguousSiteNowGivesNone() {
    scraper.results["https://k.ch"] = ScrapeResult("a@k.ch", "de", listOf(hit("a@k.ch", "Thun"), hit("b@k.ch", "Basel")), complete = true)
    assertEquals(ReplayCounts(sampled = 1, fetchedOk = 1, oldOnly = 1, ambiguous = 1), run(ReplaySite("https://k.ch", "Bern")))
  }

  @Test
  fun oldResolvedButTheIncompleteReadNowGivesNone() {
    scraper.results["https://p.ch"] = ScrapeResult("reservation@p.ch", "de", listOf(hit("reservation@p.ch")), complete = false)
    assertEquals(ReplayCounts(sampled = 1, oldOnly = 1, incomplete = 1), run(ReplaySite("https://p.ch", null)))
  }

  @Test
  fun bothNoneByReason() {
    scraper.results["https://f.ch"] = ScrapeResult("x@gmail.com", "de", listOf(hit("x@gmail.com", "Bern")), complete = true)
    scraper.results["https://dead.ch"] = ScrapeResult(null, null, hits = emptyList(), complete = true)
    scraper.results["https://slow.ch"] = ScrapeResult(null, null, hits = emptyList(), complete = false)
    scraper.behaviour = { url -> if (url == "https://boom.ch") error("boom") else scraper.results.getValue(url) }
    assertEquals(
      ReplayCounts(sampled = 4, fetchedOk = 2, bothNone = 4, incomplete = 2, noneFound = 2),
      run(ReplaySite("https://f.ch", "Bern"), ReplaySite("https://dead.ch", "Bern"), ReplaySite("https://slow.ch", "Bern"), ReplaySite("https://boom.ch", "Bern")),
    )
  }

  @Test
  fun theComparisonCountsAddUpAndTheReportListsEveryCount() {
    val report = ReplayCounts(sampled = 5, fetchedOk = 4, same = 1, different = 1, newOnly = 1, oldOnly = 1, bothNone = 1, incomplete = 1, ambiguous = 1).report()
    assertEquals(
      listOf(
        "sampled\t5", "fetched_ok\t4", "both_resolved_same\t1", "both_resolved_different\t1", "new_resolves_old_not\t1",
        "old_resolved_new_not_found\t1", "both_none\t1", "unresolved_incomplete_read\t1", "unresolved_ambiguous\t1", "unresolved_none_found\t0",
      ),
      report.lines().filter { it.isNotEmpty() },
    )
  }

  @Test
  fun neitherTheOutputNorTheLogsCarryAWebsiteHostOrAddress() = runBlocking {
    val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
    val logs = ListAppender<ILoggingEvent>().also {
      it.start()
      root.addAppender(it)
    }
    try {
      replayAgainstSentinels(logs)
    } finally {
      root.detachAppender(logs)
    }
  }

  private suspend fun replayAgainstSentinels(logs: ListAppender<ILoggingEvent>) {
    val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    MockWebServer().use { server ->
      server.start(loopback, 0)
      val http = SafeHttp("test-agent", { it == loopback }, setOf(server.port), { error("no DNS in tests") })
      server.enqueue(
        MockResponse.Builder().addHeader("Content-Type", "text/html")
          .body("""<p>Zq9gasse 1, Zq9stadt zq9sentinel@zq9host.ch</p><a href="/zq9kontakt">Kontakt</a>""").build(),
      )
      server.enqueue(MockResponse.Builder().code(500).build())
      val website = server.url("/zq9path").newBuilder().host("127.0.0.1").build().toString()
      val counts = replay(listOf(ReplaySite(website, "Zq9stadt")), HttpWebsiteScraper(http, emptySet(), logHost = false), 5.seconds)
      assertEquals(2, server.requestCount)
      val report = counts.report()
      val secrets = listOf("127.0.0.1", server.port.toString(), "zq9", "Zq9", "@")
      for (secret in secrets) assertTrue(secret !in report, secret)
      assertEquals("ReplaySite", ReplaySite(website, "Zq9stadt").toString())
      // The failed contact page is logged (by exception class only); the test server's own loggers are not ours.
      val events = logs.list.filterNot { it.loggerName.startsWith("mockwebserver") }
      assertTrue(events.any { "scrape failed" in it.formattedMessage }, "the failed page is logged")
      for (event in events) {
        val texts = listOfNotNull(event.formattedMessage, event.message) +
          event.argumentArray.orEmpty().map { it.toString() } +
          generateSequence(event.throwableProxy) { it.cause }.flatMap { listOfNotNull(it.className, it.message) }
        for (secret in secrets) for (text in texts) assertTrue(secret !in text, "log event leaks $secret: ${event.loggerName}")
      }
    }
  }

  @Test
  fun readsVisibleRowsWithAWebsiteAndSamplesBySeed() = runBlocking {
    TestModule().use { t ->
      t.osmListings.upsert("node/1", "CH", "Zq9 Eins", "Bern", "https://eins.ch/", "yes", 1)
      t.osmListings.upsert("node/2", "CH", "Zq9 Zwei", null, null, "yes", 1)
      t.osmListings.upsert("node/3", "CH", "Zq9 Drei", "Thun", "https://drei.ch/", "only", 1)
      t.osmListings.upsert("node/4", "CH", "Zq9 Vier", "Basel", "https://vier.ch/", "yes", 1)
      t.osmListings.delist("node/4")
      val sites = readSites(t.path)
      assertEquals(listOf("https://eins.ch/" to "Bern", "https://drei.ch/" to "Thun"), sites.map { it.website to it.city })
      assertEquals(sampleSites(sites, 1, 7).map { it.website }, sampleSites(sites, 1, 7).map { it.website })
      assertEquals(2, sampleSites(sites, 10, 7).size)
    }
  }

  @Test
  fun argumentsNeedAnExistingFileAndKnownOptions() {
    TestModule().use { t ->
      val options = parseReplayArgs(arrayOf(t.path, "--sample", "20", "--seed", "3"))!!
      assertEquals(20 to 3L, options.sample to options.seed)
      assertEquals(100 to 1L, parseReplayArgs(arrayOf(t.path))!!.let { it.sample to it.seed })
      assertNull(parseReplayArgs(arrayOf(t.path + ".missing")))
      assertNull(parseReplayArgs(arrayOf(t.path, "--sample", "0")))
      assertNull(parseReplayArgs(arrayOf(t.path, "--sample")))
      assertNull(parseReplayArgs(arrayOf(t.path, "--name", "x")))
    }
  }
}
