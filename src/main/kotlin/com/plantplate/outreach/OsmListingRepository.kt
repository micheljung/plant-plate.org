package com.plantplate.outreach

import com.plantplate.db.Database
import java.time.Clock

/**
 * One imported OSM place: public OSM data only ([osmRef] `node/123`, [label] `yes` or `only`). [toString]
 * holds no field.
 */
data class OsmEntry(val osmRef: String, val name: String, val city: String?, val website: String?, val label: String) {
  override fun toString(): String = "OsmEntry"
}

/** One imported place of the admin Listings (name, city, label, public request count); [toString] holds no field. */
data class OsmAdminRow(val osmRef: String, val name: String, val city: String?, val label: String, val requests: Long) {
  override fun toString(): String = "OsmAdminRow"
}

/** What one [OsmListingRepository.upsert] did. */
enum class UpsertResult { Added, Updated }

/**
 * The OSM-imported places (`osm_listing`) and their delist mark (`osm_delisted`). Single statements
 * only, like [RecipientRepository]. An imported place is listed when present, not stale and not in
 * `osm_delisted` ([isImportedListedRef]); the table holds no address, so nothing here can start a mail.
 */
class OsmListingRepository(private val db: Database, private val clock: Clock) {
  private val queries = db.osmListingQueries

  /** Inserts or refreshes [osmRef] as seen by import run [runId]; a stale row returns. Never touches `osm_delisted`. */
  suspend fun upsert(osmRef: String, country: String, name: String, city: String?, website: String?, label: String, runId: Long): UpsertResult =
    db.io {
      val known = queries.isPresent(osmRef).executeAsOne()
      queries.upsert(osmRef, country, name, city, website, label, runId, clock.millis())
      if (known) UpsertResult.Updated else UpsertResult.Added
    }

  /** Rows of [country] that are not stale. */
  suspend fun countActive(country: String): Long = db.io { queries.countActive(country).executeAsOne() }

  /**
   * The prune guard: a country may be pruned only if its run saw at least one place and the places it
   * did not see do not outnumber the ones it saw (it returned at least half of the active rows).
   * Call after the run's upserts, with the number of places the run saw for [country].
   */
  suspend fun canPrune(country: String, seen: Int): Boolean = seen > 0 && seen.toLong() * 2 >= countActive(country)

  /** Hides the rows of [country] that run [runId] did not see; returns how many. */
  suspend fun markStale(country: String, runId: Long): Long = db.io { queries.markStale(clock.millis(), country, runId).value }

  suspend fun isImportedListedRef(osmRef: String): Boolean = db.io { queries.isImportedListed(osmRef).executeAsOne() }

  /** The label (`yes` or `only`) of a listed imported place, null when [osmRef] is not listed. */
  suspend fun importedLabel(osmRef: String): String? = db.io { queries.importedLabel(osmRef).executeAsOneOrNull() }

  /** Page [page] (0-based, [RecipientRepository.PAGE_SIZE] rows) of one [label] (`yes`|`only`), by name; owner-catalogue refs are left out. */
  suspend fun list(label: String, page: Int): List<OsmEntry> = db.io {
    queries.listByLabel(label, RecipientRepository.PAGE_SIZE.toLong(), page.toLong() * RecipientRepository.PAGE_SIZE).executeAsList()
      .map { OsmEntry(it.osm_ref, it.name, it.city, it.website, it.label) }
  }

  suspend fun count(label: String): Long = db.io { queries.countByLabel(label).executeAsOne() }

  /** Delists an imported place; false if it is unknown or already delisted. */
  suspend fun delist(osmRef: String): Boolean = db.io { queries.delist(osmRef, clock.millis()).value == 1L }

  /** The summed public request count of the recipients linked to each ref (own ref or a confirmed request's ref), all refs in one query. */
  suspend fun countRequestsByLinkedRef(): Map<String, Long> = db.io {
    queries.countRequestsByLinkedRef().executeAsList()
      .mapNotNull { row -> row.ref?.let { it to (row.n ?: 0L) } }.toMap()
  }

  /** Imported, not stale, not delisted places for the admin Listings, at most [RecipientRepository.PAGE_SIZE]; [q] is a name substring (blank: none). */
  suspend fun listAdmin(q: String?): List<OsmAdminRow> = db.io {
    val pattern = q?.takeIf { it.isNotBlank() }?.replace("\\", "\\\\")?.replace("%", "\\%")?.replace("_", "\\_")
    queries.listAdmin(pattern, RecipientRepository.PAGE_SIZE.toLong()).executeAsList()
      .map { OsmAdminRow(it.osm_ref, it.name, it.city, it.label, it.requests) }
  }

  /** The refs of all places for which [isImportedListedRef] holds (the map counts). */
  suspend fun listedRefs(): List<String> = db.io { queries.listActiveRefs().executeAsList() }
}
