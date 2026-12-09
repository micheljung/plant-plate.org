package com.vegangastro.discovery

import com.vegangastro.db.Candidate
import com.vegangastro.db.Database
import com.vegangastro.db.ListByJob
import com.vegangastro.db.Search_job
import com.vegangastro.outreach.io
import java.time.Clock

/** Single-statement wrappers for search jobs and candidates (no transactions, like `RecipientRepository`). */
class DiscoveryRepository(private val db: Database, private val clock: Clock) {
  private val jobs = db.searchJobQueries
  private val candidates = db.candidateQueries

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

  /** Startup: a job left `running` by a stop is failed, never resumed. */
  suspend fun failRunningJobs(): Long = db.io { jobs.failRunningJobs(INTERRUPTED, clock.millis()).value }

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
