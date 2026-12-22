package com.plantplate.tools

import com.plantplate.config.AppConfig
import com.plantplate.discovery.HttpWebsiteScraper
import com.plantplate.discovery.LocationMatcher
import com.plantplate.discovery.NameLookup
import com.plantplate.discovery.OsmPlace
import com.plantplate.discovery.SafeHttp
import com.plantplate.discovery.ScrapeResult
import com.plantplate.discovery.Scraper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.io.File
import java.sql.DriverManager
import kotlin.random.Random
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Offline replay of the address choice before a deploy:
 * `./gradlew replayResolution --args="data/plant-plate.db --sample 200 --seed 1"`. It **contacts the
 * third-party websites** of the sampled `osm_listing` rows (public hosts only, through [SafeHttp]'s
 * SSRF guard, one site at a time, each within [SITE_BUDGET]) and compares the old choice (the first
 * page that shows any address; kept only if on the own domain, as `NameLookup` took it before the
 * location matcher) with the new one ([LocationMatcher]). It prints aggregate counts only: never a website, host, name,
 * address, ref or context (the scraper runs with `logHost = false`).
 *
 * A row gives only its website and city: `osm_listing` stores no street or postcode, so the matcher
 * sees a city-only place, and no e-mail, so rule (d) never applies. Both choices come from one full
 * read per site: the old one is [ScrapeResult.address] (the first page with an address). The old early
 * stop ended with none when a page failed before that one, so the old side may count a few more
 * resolutions than it had: `old_resolved_new_not_found` is an upper bound.
 */
fun main(args: Array<String>) {
  val options = parseReplayArgs(args) ?: run {
    System.err.println("usage: replayResolution --args=\"<path to existing SQLite file> [--sample N] [--seed S]\"")
    exitProcess(2)
  }
  val sites = sampleSites(readSites(options.path), options.sample, options.seed)
  val junk = AppConfig.junkDomains(System.getenv("EXTRA_JUNK_DOMAINS"))
  val http = SafeHttp(SafeHttp.userAgent(System.getenv("PUBLIC_BASE_URL") ?: "https://plant-plate.org"))
  try {
    val counts = runBlocking { replay(sites, HttpWebsiteScraper(http, junk, logHost = false), SITE_BUDGET) }
    print(counts.report())
  } finally {
    http.shutdown()
  }
}

/**
 * One scraped site's per-site budget (home, contact and impressum page). Not the lookup's
 * `LOOKUP_TIMEOUT_SECONDS` (which also covers the Overpass query), so `unresolved_incomplete_read`
 * is not directly comparable with the lookup's incomplete reads.
 */
private val SITE_BUDGET = 20.seconds

internal class ReplayOptions(val path: String, val sample: Int, val seed: Long)

internal fun parseReplayArgs(args: Array<String>): ReplayOptions? {
  val path = args.firstOrNull()?.takeIf { File(it).isFile } ?: return null
  var sample = 100
  var seed = 1L
  var i = 1
  while (i < args.size) {
    val value = args.getOrNull(i + 1) ?: return null
    when (args[i]) {
      "--sample" -> sample = value.toIntOrNull()?.takeIf { it > 0 } ?: return null
      "--seed" -> seed = value.toLongOrNull() ?: return null
      else -> return null
    }
    i += 2
  }
  return ReplayOptions(path, sample, seed)
}

/** What the matcher needs of one `osm_listing` row; [toString] is opaque so no website reaches a log. */
internal class ReplaySite(val website: String, val city: String?) {
  override fun toString(): String = "ReplaySite"
}

/** The visible, non-delisted `osm_listing` rows with a website, in a stable order; read-only, name-free. */
internal fun readSites(path: String): List<ReplaySite> =
  DriverManager.getConnection("jdbc:sqlite:file:$path?mode=ro").use { connection ->
    connection.createStatement().use { statement ->
      statement.executeQuery(
        """
        SELECT website, city FROM osm_listing
        WHERE website IS NOT NULL AND stale_at IS NULL AND osm_ref NOT IN (SELECT osm_ref FROM osm_delisted)
        ORDER BY osm_ref
        """.trimIndent(),
      ).use { rows ->
        buildList { while (rows.next()) add(ReplaySite(rows.getString(1), rows.getString(2))) }
      }
    }
  }

internal fun sampleSites(sites: List<ReplaySite>, sample: Int, seed: Long): List<ReplaySite> = sites.shuffled(Random(seed)).take(sample)

/**
 * The aggregate outcome. The five comparison counts ([same] to [bothNone]) add up to [sampled]; the
 * three reasons ([incomplete], [ambiguous], [noneFound]) explain every site the new choice leaves
 * unresolved ([oldOnly] + [bothNone]).
 */
internal data class ReplayCounts(
  val sampled: Int = 0,
  /** The scrape read the whole site (a dead home page included). */
  val fetchedOk: Int = 0,
  val same: Int = 0,
  /** Both resolve, to different addresses (a chain's location address instead of the first one). */
  val different: Int = 0,
  val newOnly: Int = 0,
  /** Old resolved, new not: the regression the RUNBOOK monitoring watches. */
  val oldOnly: Int = 0,
  val bothNone: Int = 0,
  /** New unresolved: a page failed or the budget ran out. */
  val incomplete: Int = 0,
  /** New unresolved on a complete read with own addresses (none fits the place, none generic). */
  val ambiguous: Int = 0,
  /** New unresolved on a complete read without any own address. */
  val noneFound: Int = 0,
) {
  fun report(): String = listOf(
    "sampled" to sampled,
    "fetched_ok" to fetchedOk,
    "both_resolved_same" to same,
    "both_resolved_different" to different,
    "new_resolves_old_not" to newOnly,
    "old_resolved_new_not_found" to oldOnly,
    "both_none" to bothNone,
    "unresolved_incomplete_read" to incomplete,
    "unresolved_ambiguous" to ambiguous,
    "unresolved_none_found" to noneFound,
  ).joinToString("") { (key, n) -> "$key\t$n\n" }
}

/**
 * Scrapes every site in turn with [scraper] and counts the old against the new choice. Nothing is
 * logged or kept beyond the counts; a scraper exception counts as an incomplete read.
 */
internal suspend fun replay(sites: List<ReplaySite>, scraper: Scraper, budget: Duration): ReplayCounts {
  var c = ReplayCounts()
  for (site in sites) {
    val result: ScrapeResult? = try {
      scraper.scrape(site.website, budget)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      null
    }
    val place = OsmPlace("", null, site.website, null, place = site.city)
    val old = result?.address?.takeIf { NameLookup.ownDomain(it, site.website) }
    val new = result?.let { LocationMatcher.choose(it.hits, it.complete, place, site.website) }
    c = c.copy(sampled = c.sampled + 1, fetchedOk = c.fetchedOk + if (result?.complete == true) 1 else 0)
    c = when {
      old != null && new != null && old == new -> c.copy(same = c.same + 1)
      old != null && new != null -> c.copy(different = c.different + 1)
      new != null -> c.copy(newOnly = c.newOnly + 1)
      old != null -> c.copy(oldOnly = c.oldOnly + 1)
      else -> c.copy(bothNone = c.bothNone + 1)
    }
    if (new == null) {
      c = when {
        result == null || !result.complete -> c.copy(incomplete = c.incomplete + 1)
        result.hits.any { NameLookup.ownDomain(it.address, site.website) } -> c.copy(ambiguous = c.ambiguous + 1)
        else -> c.copy(noneFound = c.noneFound + 1)
      }
    }
  }
  return c
}
