package com.vegangastro.discovery

import com.vegangastro.config.AppConfig
import com.vegangastro.db.Search_job
import com.vegangastro.outreach.AddressCheck
import com.vegangastro.outreach.EmailAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.slf4j.LoggerFactory

/**
 * Runs queued search jobs one at a time, so at most one Overpass query is in flight. [run] polls
 * every `WORKER_POLL_SECONDS` or on [nudge]; tests call [processNext] directly.
 *
 * Per job: the places from [PlaceSource] (at most `DISCOVERY_MAX_PLACES`) become candidates; an OSM
 * e-mail tag is used as is, otherwise the website is scraped (4 at a time). A known place that a
 * stopped job left unscraped is adopted and scraped. On cancellation nothing more is written: the
 * job stays `running` and [DiscoveryRepository.failRunningJobs] fails it at the next start.
 *
 * Logs carry only the job id, counts and exception class names; no address, name or URL.
 */
class DiscoveryWorker(
  private val repo: DiscoveryRepository,
  private val placeSource: PlaceSource,
  private val scraper: Scraper,
  private val config: AppConfig,
) {
  private val nudges = Channel<Unit>(Channel.CONFLATED)

  /** Wakes [run] early, e.g. after a search was queued. */
  fun nudge() {
    nudges.trySend(Unit)
  }

  suspend fun run() {
    while (true) {
      try {
        while (processNext()) continue
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        log.error("discovery iteration failed ({})", e.javaClass.name)
      }
      withTimeoutOrNull(config.workerPoll.toMillis()) { nudges.receive() }
    }
  }

  /** Runs the oldest queued job; false if there was none. */
  suspend fun processNext(): Boolean {
    val job = repo.nextQueued() ?: return false
    if (!repo.claimJob(job.id)) return true
    try {
      runJob(job)
      repo.finishJob(job.id)
      log.info("job {}: done", job.id)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      // A failure caused by a shutdown's cancelAll() leaves the job running, like a cancellation.
      currentCoroutineContext().ensureActive()
      if (e is DiscoveryException) {
        log.warn("job {}: failed ({})", job.id, e.javaClass.simpleName)
        repo.failJob(job.id, e.message ?: "Search failed")
      } else {
        log.error("job {}: failed ({})", job.id, e.javaClass.name)
        repo.failJob(job.id, "Internal error (${e.javaClass.simpleName})")
      }
    }
    return true
  }

  private suspend fun runJob(job: Search_job) {
    val country = Country.fromIso(job.country) ?: throw DiscoveryException("Unknown country")
    val found = placeSource.find(country, job.city, job.region)
    val places = found.take(config.discoveryMaxPlaces)
    repo.setPlacesFound(job.id, places.size)
    log.info("job {}: {} places found, {} kept", job.id, found.size, places.size)
    val toScrape = mutableListOf<Pair<Long, String>>()
    for (raw in places) {
      val place = sanitize(raw)
      val address = osmTagAddress(raw.email, config.extraJunkDomains)
      val website = place.website
      val settled = address != null || website == null
      val id = repo.insertCandidate(
        jobId = job.id,
        place = place,
        address = address,
        language = country.defaultLanguage,
        looksSafe = ReviewHeuristic.looksSafe(address, website),
        scraped = settled,
      ) ?: if (settled) null else repo.adoptUnscraped(job.id, place.osmId)
      if (id != null && !settled) toScrape += id to website else repo.incrementScraped(job.id)
    }
    val permits = Semaphore(SCRAPE_PARALLELISM)
    coroutineScope {
      for ((id, website) in toScrape) {
        launch {
          permits.withPermit {
            val result = scraper.scrape(website)
            val language = ReviewHeuristic.language(result.htmlLang, country)
            repo.setScrapeResult(id, result.address, language, ReviewHeuristic.looksSafe(result.address, website))
            repo.incrementScraped(job.id)
          }
        }
      }
    }
  }

  companion object {
    private val log = LoggerFactory.getLogger(DiscoveryWorker::class.java)
    private const val SCRAPE_PARALLELISM = 4
    private const val MAX_NAME_LENGTH = 200
    private const val MAX_WEBSITE_LENGTH = 500

    /**
     * OSM data is untrusted: the name (and the street and city) is kept as plain text without control
     * characters and cut to length; the website is kept only as an http(s) URL (a bare host gets `http://`).
     */
    internal fun sanitize(place: OsmPlace): OsmPlace {
      fun text(s: String?) = s?.filterNot { it.isISOControl() }?.trim()?.take(MAX_NAME_LENGTH)?.takeIf { it.isNotEmpty() }
      val name = text(place.name)
      val website = place.website?.trim()?.takeIf { it.length <= MAX_WEBSITE_LENGTH }
        ?.let { if ("://" in it) it else "http://$it" }
        ?.toHttpUrlOrNull()
        ?.toString()
        ?.takeIf { it.length <= MAX_WEBSITE_LENGTH }
      return place.copy(name = name, website = website, street = text(place.street), place = text(place.place))
    }
  }
}

/** The first valid address of an OSM e-mail tag (which may list several), normalised and junk-filtered. */
internal fun osmTagAddress(tag: String?, extraJunkDomains: Set<String>): String? =
  tag?.split(';', ',', ' ')?.firstNotNullOfOrNull {
    (EmailAddress.normalize(it, extraJunkDomains) as? AddressCheck.Valid)?.address
  }
