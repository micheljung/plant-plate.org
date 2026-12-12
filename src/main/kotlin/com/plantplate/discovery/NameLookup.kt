package com.plantplate.discovery

import com.plantplate.config.AppConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration as KotlinDuration
import kotlin.time.TimeSource
import kotlin.time.toKotlinDuration

/**
 * A place the visitor may confirm. [address] stays on the server (it goes into [PendingLookups]
 * only), as do [osmId] (`node/123`) and the OSM [website] value as [DiscoveryWorker.sanitize] left it;
 * [toString] omits all three.
 */
class Match(
  val name: String,
  val street: String?,
  val place: String?,
  val websiteHost: String?,
  val address: String,
  val osmId: String,
  val website: String?,
  val languageHint: String?,
) {
  override fun toString(): String = "Match(name=$name, street=$street, place=$place, websiteHost=$websiteHost, languageHint=$languageHint)"
}

sealed interface LookupOutcome {
  /** One to five matches, best first. */
  class Found(val matches: List<Match>) : LookupOutcome

  /** No usable match; up to three [websites] (http/https) for a contact-form hint; [incomplete] when a scrape timed out or failed. */
  data class NotFound(val websites: List<String>, val incomplete: Boolean) : LookupOutcome

  /** Overpass failed or the time budget ran out before it answered. */
  data object Unavailable : LookupOutcome

  /** An admin job held the Overpass lock beyond the lock wait; nothing was charged. */
  data object LockBusy : LookupOutcome

  /** The global hourly Overpass budget is spent. */
  data object GlobalLimited : LookupOutcome

  /** `LOOKUP_GLOBAL_PER_HOUR=0`: no lock, no Overpass request, no scrape. */
  data object Paused : LookupOutcome
}

/**
 * The visitor name lookup, synchronous within one time budget: Overpass by name in the city (the
 * global budget is charged inside the Overpass lock), the [foldName] filter and ranking (exact, then
 * prefix, then substring), OSM e-mail tags, then the remaining websites scraped in rank order,
 * at most three at a time, until the best five usable matches are settled. An address (tag or scraped)
 * counts only on the OSM website's own domain (without `www.`); a tag on a place without a website
 * stands unchecked.
 *
 * Logs carry only outcome classes and exception class names: never the query, names, hosts or addresses.
 */
class NameLookup(
  private val placeSource: PlaceSource,
  private val scraper: Scraper,
  private val config: AppConfig,
  private val budget: GlobalBudget,
) {
  /** [name] and [city] are already normalised ([RestaurantName], [PlaceName]). */
  suspend fun lookup(country: Country, city: String, name: String, timeout: Duration = config.lookupTimeout): LookupOutcome {
    if (config.lookupGlobalPerHour == 0) return LookupOutcome.Paused
    val start = TimeSource.Monotonic.markNow()
    val budgetTime = timeout.toKotlinDuration()
    fun remaining() = budgetTime - start.elapsedNow()

    val found = when (val fetched = fetch(remaining()) { placeSource.findByName(country, city, name, config.lookupLockWait, budget::tryCharge) }) {
      is Fetched.Places -> fetched.places
      is Fetched.Failed -> return fetched.outcome
    }

    val query = foldName(name)
    val ranked = found.asSequence()
      .map(DiscoveryWorker::sanitize)
      .filter { it.name != null && foldName(it.name).contains(query) }
      .distinctBy { it.osmId }
      .sortedBy { rank(foldName(it.name!!), query) }
      .toList()
    return settle(country, ranked, ::remaining)
  }

  /**
   * A picked suggestion: the one object [ref] through Overpass (same lock, budget and time budget as
   * [lookup]), then the same address logic: its e-mail tag, else its website scraped on its own domain.
   * An unknown or unsuitable object is [LookupOutcome.NotFound] without websites.
   */
  suspend fun resolve(ref: OsmRef, timeout: Duration = config.lookupTimeout): LookupOutcome {
    if (config.lookupGlobalPerHour == 0) return LookupOutcome.Paused
    val start = TimeSource.Monotonic.markNow()
    val budgetTime = timeout.toKotlinDuration()
    fun remaining() = budgetTime - start.elapsedNow()

    val found = when (val fetched = fetch(remaining()) { listOfNotNull(placeSource.findById(ref, config.lookupLockWait, budget::tryCharge)) }) {
      is Fetched.Places -> fetched.places
      is Fetched.Failed -> return fetched.outcome
    }
    return settle(null, found.map(DiscoveryWorker::sanitize).filter { it.name != null }, ::remaining)
  }

  private sealed interface Fetched {
    class Places(val places: List<OsmPlace>) : Fetched
    class Failed(val outcome: LookupOutcome) : Fetched
  }

  /** The Overpass step of both [lookup] and [resolve], its failures mapped to outcomes. */
  private suspend fun fetch(within: KotlinDuration, block: suspend () -> List<OsmPlace>): Fetched =
    try {
      Fetched.Places(withTimeout(within) { block() })
    } catch (e: OverpassLockBusy) {
      Fetched.Failed(LookupOutcome.LockBusy)
    } catch (e: GlobalBudgetExhausted) {
      Fetched.Failed(LookupOutcome.GlobalLimited)
    } catch (e: TimeoutCancellationException) {
      log.warn("lookup unavailable ({})", e.javaClass.simpleName)
      Fetched.Failed(LookupOutcome.Unavailable)
    } catch (e: DiscoveryException) {
      log.warn("lookup unavailable ({})", e.javaClass.simpleName)
      Fetched.Failed(LookupOutcome.Unavailable)
    }

  /**
   * The address of each [ranked] place (named, sanitised, best first): its OSM e-mail tag as is, else
   * its website scraped, at most three at a time, until the best five usable matches are settled.
   */
  private suspend fun settle(searched: Country?, ranked: List<OsmPlace>, remaining: () -> KotlinDuration): LookupOutcome {
    val addresses = arrayOfNulls<String>(ranked.size)
    val htmlLangs = arrayOfNulls<String>(ranked.size)
    val settled = BooleanArray(ranked.size)
    val toScrape = mutableListOf<Int>()
    ranked.forEachIndexed { i, place ->
      // A tag next to a website must be on that website's own domain: anyone can edit an OSM tag, so a
      // foreign address is ignored and the website is scraped instead. Without a website the tag
      // cannot be checked and stands (the daily queue cap is the backstop).
      val tagged = osmTagAddress(place.email, config.extraJunkDomains)
        ?.takeIf { place.website == null || ownDomain(it, place.website) }
      when {
        tagged != null -> { addresses[i] = tagged; settled[i] = true }
        place.website != null -> toScrape += i
        else -> settled[i] = true
      }
    }

    // True once the best MAX_MATCHES usable places are known: every place ranked above them is settled.
    fun decided(): Boolean {
      var usable = 0
      for (i in ranked.indices) {
        if (!settled[i]) return false
        if (addresses[i] != null && ++usable == MAX_MATCHES) return true
      }
      return true
    }

    var incomplete = false
    if (!decided()) {
      coroutineScope {
        val results = Channel<Pair<Int, ScrapeResult?>>(Channel.UNLIMITED)
        val next = AtomicInteger()
        repeat(minOf(SCRAPE_PARALLELISM, toScrape.size)) {
          launch {
            while (true) {
              val i = toScrape.getOrNull(next.getAndIncrement()) ?: break
              val result = try {
                withTimeoutOrNull(remaining()) { scraper.scrape(ranked[i].website!!) }
              } catch (e: CancellationException) {
                throw e
              } catch (e: Exception) {
                log.info("lookup scrape failed ({})", e.javaClass.simpleName)
                null
              }
              results.send(i to result)
            }
          }
        }
        var pending = toScrape.size
        while (pending > 0 && !decided()) {
          val (i, result) = results.receive()
          pending--
          settled[i] = true
          if (result == null) {
            incomplete = true
          } else {
            addresses[i] = result.address?.takeIf { ownDomain(it, ranked[i].website!!) }
            htmlLangs[i] = result.htmlLang
          }
        }
        coroutineContext.cancelChildren()
      }
    }

    val matches = ranked.indices.filter { addresses[it] != null }.take(MAX_MATCHES).map { i ->
      val place = ranked[i]
      Match(place.name!!, place.street, place.place, place.website?.toHttpUrlOrNull()?.host, addresses[i]!!, place.osmId, place.website,
        MailLanguage.recommend(searched, place, htmlLangs[i]))
    }
    return if (matches.isNotEmpty()) {
      LookupOutcome.Found(matches)
    } else {
      LookupOutcome.NotFound(ranked.mapNotNull { it.website }.distinct().take(MAX_WEBSITES), incomplete)
    }
  }

  companion object {
    private val log = LoggerFactory.getLogger(NameLookup::class.java)
    const val MAX_MATCHES = 5
    const val MAX_WEBSITES = 3
    private const val SCRAPE_PARALLELISM = 3

    /** 0 exact, 1 prefix, 2 substring, both sides folded. */
    internal fun rank(foldedName: String, foldedQuery: String): Int = when {
      foldedName == foldedQuery -> 0
      foldedName.startsWith(foldedQuery) -> 1
      else -> 2
    }

    /** A scraped [address] counts only on the OSM [website]'s own host, `www.` ignored. */
    internal fun ownDomain(address: String, website: String): Boolean {
      val host = website.toHttpUrlOrNull()?.host?.lowercase()?.removePrefix("www.") ?: return false
      return address.substringAfter('@').lowercase() == host
    }
  }
}
