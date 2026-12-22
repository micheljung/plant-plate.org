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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlin.time.toKotlinDuration

/**
 * A place the visitor may request. [address] stays on the server (it goes into [PendingLookups]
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

  /**
   * No usable match; up to three [websites] (http/https) for a contact-form hint; [incomplete] when a
   * scrape timed out, failed or read only part of the site. `incomplete` is reported only here; a
   * [Found] built from a partial scrape ignores it.
   */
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

sealed interface DetailsOutcome {
  /** The sanitised place (named); its e-mail tag is for the cache only. */
  class Found(val place: OsmPlace) : DetailsOutcome

  /** No such restaurant, café or fast-food place in CH/DE, or one without a name. */
  data object NotFound : DetailsOutcome

  /** Unavailable, lock busy, budget spent or paused ([outcome] is one of those [LookupOutcome]s). */
  class Failed(val outcome: LookupOutcome) : DetailsOutcome
}

/**
 * The visitor lookup of a picked suggestion, synchronous within one time budget: the one object through
 * Overpass (the global budget is charged inside the Overpass lock), its OSM e-mail tag, else its
 * website scraped and its address chosen by [LocationMatcher]. An address (tag or scraped) counts only
 * on the OSM website's own domain (without `www.`); a tag on a place without a website stands unchecked.
 *
 * Logs carry only outcome classes and exception class names: never the query, names, hosts or addresses.
 */
class NameLookup(
  private val placeSource: PlaceSource,
  private val scraper: Scraper,
  private val config: AppConfig,
  private val budget: GlobalBudget,
  private val cache: PlaceDetailsCache,
) {
  /**
   * The public facts of the picked object [ref] (details query: no address filter, centre point): the one
   * Overpass request charges the budget once, and the place goes into the [PlaceDetailsCache] for the
   * follow-up [resolve]. Nothing is scraped.
   */
  suspend fun details(ref: OsmRef, timeout: Duration = config.lookupTimeout): DetailsOutcome {
    if (config.lookupGlobalPerHour == 0) return DetailsOutcome.Failed(LookupOutcome.Paused)
    val places = when (val fetched = fetch(timeout.toKotlinDuration()) { listOfNotNull(placeSource.findDetails(ref, config.lookupLockWait, budget::tryCharge)) }) {
      is Fetched.Places -> fetched.places
      is Fetched.Failed -> return DetailsOutcome.Failed(fetched.outcome)
    }
    val place = places.map(DiscoveryWorker::sanitize).firstOrNull { it.name != null } ?: return DetailsOutcome.NotFound
    cache.put(ref, place)
    return DetailsOutcome.Found(place)
  }

  /**
   * A picked suggestion: the one object [ref] through Overpass (lock, global budget, [timeout]), then
   * the address logic: its e-mail tag, else its website scraped on its own domain.
   * An unknown or unsuitable object is [LookupOutcome.NotFound] without websites.
   */
  suspend fun resolve(ref: OsmRef, timeout: Duration = config.lookupTimeout): LookupOutcome {
    if (config.lookupGlobalPerHour == 0) return LookupOutcome.Paused
    val start = TimeSource.Monotonic.markNow()
    val budgetTime = timeout.toKotlinDuration()
    fun remaining() = budgetTime - start.elapsedNow()

    // A place `details` fetched a moment ago costs no second Overpass request.
    val found = cache.get(ref)?.let { listOf(it) }
      ?: when (val fetched = fetch(remaining()) { listOfNotNull(placeSource.findById(ref, config.lookupLockWait, budget::tryCharge)) }) {
        is Fetched.Places -> fetched.places
        is Fetched.Failed -> return fetched.outcome
      }
    return settle(null, found.map(DiscoveryWorker::sanitize).filter { it.name != null }, ::remaining)
  }

  private sealed interface Fetched {
    class Places(val places: List<OsmPlace>) : Fetched
    class Failed(val outcome: LookupOutcome) : Fetched
  }

  /** The Overpass step of [resolve], its failures mapped to outcomes. */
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
                val scrapeBudget = (remaining() - SCRAPE_MARGIN).coerceAtLeast(KotlinDuration.ZERO)
                withTimeoutOrNull(remaining()) { scraper.scrape(ranked[i].website!!, scrapeBudget) }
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
          if (result == null || !result.complete) incomplete = true
          if (result != null) {
            addresses[i] = LocationMatcher.choose(result.hits, result.complete, ranked[i], ranked[i].website!!)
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

    /** Kept back from the remaining lookup time when a scrape gets its own budget. */
    private val SCRAPE_MARGIN = 250.milliseconds

    /** A scraped [address] counts only on the OSM [website]'s own host, `www.` ignored. */
    internal fun ownDomain(address: String, website: String): Boolean {
      val host = website.toHttpUrlOrNull()?.host?.lowercase()?.removePrefix("www.") ?: return false
      return address.substringAfter('@').lowercase() == host
    }
  }
}
