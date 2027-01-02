package com.plantplate.outreach

import com.plantplate.db.Database
import com.plantplate.db.Recipient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Base64
import java.util.HexFormat
import kotlin.random.Random

/**
 * The business a visitor confirmed, stored with its recipient row: OSM ref (`node/1`), name, city and
 * website (already reduced by rule W). [toString] holds no field, so it can never reach a log.
 */
class Business(val osmRef: String, val name: String, val city: String?, val website: String?) {
  override fun toString(): String = "Business"
}

/**
 * The landing-page counts; [catalogue] and [noReaction] equal the row totals of their lists.
 *
 * The bar splits [sent] (restaurants with a sent restaurant mail) into three disjoint parts: [replied]
 * (approved submission, named, not delisted), [noReaction] (first visitor-requested mail sent 30+ days
 * ago, named, not delisted, no submission) and [open], every other mailed restaurant (younger than 30
 * days, a pending or rejected submission, delisted, unnamed admin-queued and legacy rows of any age, or
 * ones a visitor named less than 30 days after the first mail of a visitor request). [catalogue]
 * can exceed [replied]: an approved upload after a `failed post_data` mail is listed but was never `sent`.
 */
data class LandingCounts(val sent: Long, val catalogue: Long, val noReaction: Long, val replied: Long) {
  val open: Long get() = sent - replied - noReaction
}

/**
 * One row of a public list: business fields only ([menuUrl] in the catalogue only, [requests], the
 * public request count, on `/no-reaction` only). [toString] holds no field.
 */
data class Listing(val name: String, val city: String?, val website: String?, val menuUrl: String? = null, val requests: Long? = null) {
  override fun toString(): String = "Listing"
}

/**
 * One row of the admin Listings section; [status] is that of the latest restaurant mail (null: none
 * yet), [domain] the recipient domain, never the full address, [requests] the public request count.
 * [toString] holds no field.
 */
data class Listable(val id: Long, val name: String, val city: String?, val status: String?, val domain: String, val requests: Long = 0) {
  override fun toString(): String = "Listable(id=$id)"
}

/** SQLITE_BUSY, BUSY_SNAPSHOT or LOCKED persisted through every bounded retry. */
class DatabaseBusyException(cause: Throwable) : RuntimeException("database is busy", cause)

/**
 * The restaurant identity (unique address, upload and pixel tokens, business, listing). Every method
 * is a single autocommit statement, or a short chain of them (no transactions, no in-process lock):
 * correctness rests on the unique address, the single-statement queue cap and conditional updates.
 * Mails are outbox rows ([OutboxRepository]). Every recipient is born from a confirmed request
 * ([RequestRepository.upsertRecipient], which also names a nameless recipient); no method takes
 * submitter data.
 */
class RecipientRepository(
  private val db: Database,
  private val clock: Clock,
) {
  private val queries = db.queries

  /** Test seam: called with the failed try number (1-based) before each BUSY retry. */
  internal var onBusyRetry: (Int) -> Unit = {}

  suspend fun findByAddress(address: String): Recipient? = io { queries.findByAddress(address).executeAsOneOrNull() }

  suspend fun countSent(): Long = io { queries.countSent().executeAsOne() }

  /** Rows whose read-receipt pixel was loaded; shown only as a number on the admin dashboard. */
  suspend fun countOpened(): Long = io { queries.countOpened().executeAsOne() }

  suspend fun countCreatedSince(since: Long): Long = io { queries.countCreatedSince(since).executeAsOne() }

  /** Whether the restaurant at [address] is in the public catalogue. */
  suspend fun isListed(address: String): Boolean = io { queries.isListed(address).executeAsOne() }

  /**
   * Records the first load of the read-receipt pixel; false for an unknown token or a repeat load.
   * A read-only lookup comes first, so only a first load of a real token writes (the pixel URL is
   * public and may be hammered).
   */
  suspend fun markOpened(token: String): Boolean {
    if (io { queries.findUnopenedByPixelToken(token).executeAsOneOrNull() } == null) return false
    return io { queries.markOpened(now = clock.millis(), token = token).value == 1L }
  }

  /** Read-only: whether a restaurant has the upload token [token] (the opt-out page). */
  suspend fun hasUploadToken(token: String): Boolean = io { queries.hasUploadToken(token).executeAsOne() }

  /**
   * The restaurant behind [token] asks for no further mail (`mail_stopped`); false for an unknown token
   * or a repeat. The caller skips its queued mails ([OutboxRepository.skipStopped]).
   */
  suspend fun optOut(token: String): Boolean = io { queries.optOut(now = clock.millis(), token = token).value == 1L }

  /** Recipients whose mail is stopped for [reason] (`approved`, `opt_out`, `old_promise`), on the calling thread, for a gauge. */
  fun stoppedNow(reason: String): Long = db.mailStopQueries.countStopped(reason).executeAsOne()

  /** Sent, catalogue, non-responder and replied counts in one statement. */
  suspend fun landingCounts(): LandingCounts = io {
    queries.landingCounts(noReactionCutoff()).executeAsOne().let { LandingCounts(it.sent, it.catalogue, it.noReaction, it.replied) }
  }

  /** Page [page] (0-based, [PAGE_SIZE] rows) of the public catalogue, by name. */
  suspend fun catalogue(page: Int): List<Listing> = io {
    queries.listCatalogue(PAGE_SIZE.toLong(), page.toLong() * PAGE_SIZE).executeAsList()
      .map { Listing(it.business_name, it.business_city, it.business_website, it.menu_url) }
  }

  suspend fun countCatalogue(): Long = io { queries.countCatalogue().executeAsOne() }

  /**
   * Page [page] (0-based, [PAGE_SIZE] rows) of businesses whose first visitor-requested mail was sent
   * at least [NO_REACTION_DAYS] ago, without any submission.
   */
  suspend fun noReaction(page: Int): List<Listing> = io {
    queries.listNoReaction(noReactionCutoff(), PAGE_SIZE.toLong(), page.toLong() * PAGE_SIZE).executeAsList()
      .map { Listing(it.business_name, it.business_city, it.business_website, requests = it.requests) }
  }

  suspend fun countNoReaction(): Long = io { queries.countNoReaction(noReactionCutoff()).executeAsOne() }

  /**
   * Named, not delisted rows for the admin Listings section, at most [PAGE_SIZE]; [q] filters by a
   * name substring (ASCII case-insensitive), blank means no filter. The address leaves as its domain only.
   */
  suspend fun listable(q: String?): List<Listable> = io {
    val pattern = q?.takeIf { it.isNotBlank() }?.replace("\\", "\\\\")?.replace("%", "\\%")?.replace("_", "\\_")
    queries.listListable(pattern, PAGE_SIZE.toLong()).executeAsList()
      .map { Listable(it.id, it.business_name, it.business_city, it.status, it.address.substringAfterLast('@'), it.requests) }
  }

  /**
   * Removes a business from both public lists; false if unknown or already delisted. A recipient with an
   * OSM ref also marks that place in `osm_delisted`, so it leaves the imported listing and the counts too.
   */
  suspend fun delist(id: Long): Boolean {
    val now = clock.millis()
    if (io { queries.delist(now = now, id = id).value != 1L }) return false
    io { db.osmListingQueries.delistRecipientRef(now, id) }
    return true
  }

  /**
   * The summed public request count (confirmed visitor and named legacy requests) of the recipients
   * linked to [osmRef], by their own ref or by the ref of a confirmed request. Counts delisted recipients
   * too, while a pin counts only named, not delisted ones: a ref shared by a live and a delisted
   * recipient shows a higher number on `/details` than on its pin. A never-requested location of a chain
   * is linked to no recipient and shows 0.
   */
  suspend fun countRequestsByRef(osmRef: String): Long = io { db.osmListingQueries.countRequestsByRef(osmRef).executeAsOne() }

  /** One business of the hero map: its stored OSM ref, public request count and catalogue status. */
  data class MapCount(val osmRef: String, val n: Long, val listed: Boolean)

  /** Named, not delisted businesses with a request count above 0 or a catalogue entry. */
  suspend fun mapCounts(): List<MapCount> = io {
    queries.mapCounts { osmRef, n, listed -> MapCount(checkNotNull(osmRef), n, listed) }.executeAsList()
  }.filter { it.n > 0 || it.listed }

  suspend fun isHealthy(): Boolean = withContext(Dispatchers.IO) {
    try {
      db.ensureOpen()
      queries.healthCheck().executeAsOne()
      true
    } catch (e: Exception) {
      false
    }
  }

  private suspend fun <T> io(block: () -> T): T = db.io(onBusyRetry, block)

  private fun noReactionCutoff(): Long = clock.millis() - Duration.ofDays(NO_REACTION_DAYS).toMillis()

  companion object {
    private val random = SecureRandom()

    internal fun newUploadToken(): String {
      val bytes = ByteArray(16).also(random::nextBytes)
      return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** 32 lowercase hex characters, the format of the migration backfill. */
    internal fun newPixelToken(): String = HexFormat.of().formatHex(ByteArray(16).also(random::nextBytes))
    const val PAGE_SIZE = 50
    const val NO_REACTION_DAYS = 30L

    fun utcDayStart(epochMillis: Long): Long =
      LocalDate.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneOffset.UTC)
        .atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
  }
}

private const val MAX_TRIES = 5
private const val SQLITE_BUSY = 5
private const val SQLITE_LOCKED = 6

/**
 * Runs one statement on [Dispatchers.IO]; shared by every repository. busy_timeout covers ordinary
 * lock waits; BUSY/BUSY_SNAPSHOT/LOCKED get up to [MAX_TRIES] tries, then [DatabaseBusyException].
 * [onBusyRetry] is called with the failed try number (1-based) before each retry.
 */
internal suspend fun <T> Database.io(onBusyRetry: (Int) -> Unit = {}, block: () -> T): T =
  withContext(Dispatchers.IO) { retryOnBusy(onBusyRetry, block) }

private suspend fun <T> Database.retryOnBusy(onBusyRetry: (Int) -> Unit, block: () -> T): T {
  var tries = 0
  while (true) {
    ensureOpen()
    try {
      return block()
    } catch (e: SQLException) {
      if (!isBusy(e)) throw e
      tries++
      if (tries >= MAX_TRIES) throw DatabaseBusyException(e)
      onBusyRetry(tries)
      delay(Random.nextLong(10, 51))
    }
  }
}

/** sqlite-jdbc puts the extended result code in [SQLException.getErrorCode]; the low byte is the primary code. */
private fun isBusy(e: SQLException): Boolean = (e.errorCode and 0xff) in setOf(SQLITE_BUSY, SQLITE_LOCKED)
