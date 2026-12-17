package com.plantplate.discovery

import com.plantplate.db.Candidate
import com.plantplate.db.Database
import com.plantplate.db.Import_job
import com.plantplate.db.ListByJob
import com.plantplate.db.Search_job
import com.plantplate.outreach.io
import java.time.Clock

/** Single-statement wrappers for search jobs and candidates (no transactions, like `RecipientRepository`). */
class DiscoveryRepository(private val db: Database, private val clock: Clock) {
  private val jobs = db.searchJobQueries
  private val candidates = db.candidateQueries
  private val imports = db.importJobQueries

  /** Queues a search; returns the job id. */
  suspend fun insertJob(country: Country, city: String, region: String?): Long =
    db.io { jobs.insertJob(country.iso, city, region, clock.millis()).executeAsOne() }

  suspend fun nextQueued(): Search_job? = db.io { jobs.selectNextQueued().executeAsOneOrNull() }

  /** `queued` -> `running`; false if the job was already claimed. */
  suspend fun claimJob(id: Long): Boolean = db.io { jobs.claimJob(clock.millis(), id).value == 1L }

  suspend fun setPlacesFound(id: Long, count: Int) {
    db.io { jobs.setPlacesFound(count.toLong(), clock.millis(), id) }
  }

  suspend fun incrementScraped(id: Long) {
    db.io { jobs.incrementScraped(clock.millis(), id) }
  }

  suspend fun finishJob(id: Long) {
    db.io { jobs.finishJob(clock.millis(), id) }
  }

  suspend fun failJob(id: Long, message: String) {
    db.io { jobs.failJob(message, clock.millis(), id) }
  }

  /** Startup: a search or import job left `running` by a stop is failed, never resumed; returns how many. */
  suspend fun failRunningJobs(): Long = db.io {
    jobs.failRunningJobs(INTERRUPTED, clock.millis()).value + imports.failRunning("interrupted", clock.millis()).value
  }

  /** Queues an OSM import; null if one is already queued or running (one statement, no race). */
  suspend fun enqueueImport(): Long? = db.io { imports.enqueue(clock.millis()).executeAsOneOrNull() }

  suspend fun nextQueuedImport(): Import_job? = db.io { imports.selectNextQueued().executeAsOneOrNull() }

  /** `queued` -> `running`; false if the import was already claimed. */
  suspend fun claimImport(id: Long): Boolean = db.io { imports.claim(clock.millis(), id).value == 1L }

  suspend fun finishImport(id: Long, chSeen: Int, deSeen: Int, added: Int, updated: Int, stale: Long) {
    db.io { imports.finish(chSeen.toLong(), deSeen.toLong(), added.toLong(), updated.toLong(), stale, clock.millis(), id) }
  }

  /** [kind] is a fixed word (`overpass`, `prune_guard`, `internal`), never a message with data. */
  suspend fun failImport(id: Long, kind: String) {
    db.io { imports.fail(kind, clock.millis(), id) }
  }

  suspend fun findImport(id: Long): Import_job? = db.io { imports.find(id).executeAsOneOrNull() }

  /** The most recent import, for the admin dashboard. */
  suspend fun lastImport(): Import_job? = db.io { imports.findLast().executeAsOneOrNull() }

  suspend fun listJobs(limit: Int): List<Search_job> = db.io { jobs.listJobs(limit.toLong()).executeAsList() }

  suspend fun findJob(id: Long): Search_job? = db.io { jobs.findJob(id).executeAsOneOrNull() }

  /**
   * Stores a new place; null if its OSM id is already known. [scraped] marks the address source as
   * settled (an OSM e-mail tag), so the place is never scraped.
   */
  suspend fun insertCandidate(
    jobId: Long,
    place: OsmPlace,
    address: String?,
    language: String,
    looksSafe: Boolean,
    scraped: Boolean,
  ): Long? = db.io {
    val now = clock.millis()
    candidates.insertCandidate(
      jobId = jobId,
      osmId = place.osmId,
      name = place.name,
      website = place.website,
      address = address,
      language = language,
      looksSafe = if (looksSafe) 1L else 0L,
      scrapedAt = if (scraped) now else null,
      now = now,
    ).executeAsOneOrNull()
  }

  /** Moves a known, still pending and unscraped place to [jobId]; returns its id, or null. */
  suspend fun adoptUnscraped(jobId: Long, osmId: String): Long? =
    db.io { candidates.adoptUnscraped(jobId, clock.millis(), osmId).executeAsOneOrNull() }

  /** Stores a scrape's outcome unless the place is no longer pending or was already settled (e.g. edited). */
  suspend fun setScrapeResult(id: Long, address: String?, language: String, looksSafe: Boolean) {
    db.io { candidates.setScrapeResult(address, language, if (looksSafe) 1L else 0L, clock.millis(), id) }
  }

  /** The job's candidates in id order; `in_registry` is true when the address is already a recipient. */
  suspend fun listByJob(jobId: Long): List<ListByJob> = db.io { candidates.listByJob(jobId).executeAsList() }

  suspend fun findCandidate(id: Long): Candidate? = db.io { candidates.findCandidate(id).executeAsOneOrNull() }

  /**
   * Corrects a pending candidate's address and language; false if it is no longer pending. Marks the
   * place as scraped, so a running or later scrape never replaces the correction.
   */
  suspend fun editCandidate(id: Long, address: String, language: String, looksSafe: Boolean): Boolean =
    db.io {
      candidates.editCandidate(
        address = address,
        language = language,
        looksSafe = if (looksSafe) 1L else 0L,
        now = clock.millis(),
        id = id,
      ).value == 1L
    }

  /**
   * `pending` -> [status] (`approved`, `duplicate` or `ignored`); false if it is no longer pending.
   * Informational only: the recipient table decides whether an address is queued.
   */
  suspend fun setStatus(id: Long, status: String): Boolean =
    db.io { candidates.setStatus(status, clock.millis(), id).value == 1L }

  companion object {
    const val INTERRUPTED = "interrupted by restart"
  }
}
