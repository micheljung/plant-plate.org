package com.plantplate.discovery

import com.plantplate.config.AppConfig
import com.plantplate.db.Import_job
import com.plantplate.db.Search_job
import com.plantplate.outreach.AddressCheck
import com.plantplate.outreach.EmailAddress
import com.plantplate.outreach.OsmListingRepository
import com.plantplate.outreach.UpsertResult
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
 * An OSM import job (`import_job`, queued by an admin) comes first: [PlaceSource.findTagged] for CH, then
 * DE, then every named place is upserted into [listings] (no address or e-mail is ever read) and a
 * country's rows the run did not see are hidden, only if both countries succeeded and the prune guard
 * allows it. [onImportDone] runs after a successful import (the map snapshot is invalidated there).
 *
 * Logs carry only the job id, counts and exception class names; no address, name or URL.
 */
class DiscoveryWorker(
  private val repo: DiscoveryRepository,
  private val placeSource: PlaceSource,
  private val scraper: Scraper,
  private val config: AppConfig,
  private val listings: OsmListingRepository? = null,
  private val onImportDone: () -> Unit = {},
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

  /** Runs one queued job, an import before a search; false if there was none. */
  suspend fun processNext(): Boolean {
    repo.nextQueuedImport()?.let { return processImport(it) }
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

  private suspend fun processImport(job: Import_job): Boolean {
    if (!repo.claimImport(job.id)) return true
    try {
      val summary = runImport(job.id)
      repo.finishImport(job.id, summary.chSeen, summary.deSeen, summary.added, summary.updated, summary.stale)
      log.info("import {}: done, {} added, {} updated, {} hidden", job.id, summary.added, summary.updated, summary.stale)
      onImportDone()
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      currentCoroutineContext().ensureActive()
      val kind = when (e) {
        is ImportRefused -> "prune_guard"
        is DiscoveryException -> "overpass"
        else -> "internal"
      }
      log.warn("import {}: failed ({}, {})", job.id, kind, e.javaClass.simpleName)
      repo.failImport(job.id, kind)
    }
    return true
  }

  private class ImportRefused : RuntimeException("import refused by the prune guard")

  private class ImportSummary(val chSeen: Int, val deSeen: Int, val added: Int, val updated: Int, val stale: Long)

  /**
   * Fetches every country first (nothing is written if one fails), upserts all, then prunes. A prune
   * the guard refuses fails the run with nothing hidden; the upserts of that run stay.
   */
  private suspend fun runImport(runId: Long): ImportSummary {
    val store = checkNotNull(listings) { "no OSM listing repository" }
    val fetched = Country.entries.associateWith { country ->
      val seen = LinkedHashMap<String, TaggedPlace>()
      for (raw in placeSource.findTagged(country)) {
        val place = sanitize(OsmPlace(raw.osmId, raw.name, raw.website, null, place = raw.city))
        val name = place.name ?: continue
        seen.putIfAbsent(raw.osmId, TaggedPlace(raw.osmId, name, place.place, storableUrl(place.website), raw.label))
      }
      seen.values.toList()
    }
    var added = 0
    var updated = 0
    for ((country, places) in fetched) {
      for (p in places) {
        when (store.upsert(p.osmId, country.iso, checkNotNull(p.name), p.city, p.website, p.label, runId)) {
          UpsertResult.Added -> added++
          UpsertResult.Updated -> updated++
        }
      }
    }
    for ((country, places) in fetched) if (!store.canPrune(country.iso, places.size)) throw ImportRefused()
    val stale = fetched.keys.sumOf { store.markStale(it.iso, runId) }
    return ImportSummary(fetched.getValue(Country.CH).size, fetched.getValue(Country.DE).size, added, updated, stale)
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
