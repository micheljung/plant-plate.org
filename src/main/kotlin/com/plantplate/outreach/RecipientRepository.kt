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

enum class SubmitResult { Queued, AlreadyContacted, QueueCapReached }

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
 * The bar splits [sent] (`status='sent'`) into three disjoint parts: [replied] (approved submission,
 * named, not delisted), [noReaction] (mailed 30+ days ago, named, not delisted, no submission) and
 * [open], every other sent row (younger than 30 days, a pending or rejected submission, delisted, or
 * unnamed admin-queued and legacy rows of any age). [catalogue] can exceed [replied]: an approved
 * upload on a `failed post_data` row is listed but was never `sent`.
 */
data class LandingCounts(val sent: Long, val catalogue: Long, val noReaction: Long, val replied: Long) {
  val open: Long get() = sent - replied - noReaction
}

/** One row of a public list: business fields only ([menuUrl] in the catalogue only). [toString] holds no field. */
data class Listing(val name: String, val city: String?, val website: String?, val menuUrl: String? = null) {
  override fun toString(): String = "Listing"
}

/** One row of the admin Listings section; [domain] is the recipient domain, never the full address. [toString] holds no field. */
data class Listable(val id: Long, val name: String, val city: String?, val status: String, val domain: String) {
  override fun toString(): String = "Listable(id=$id)"
}

/** Terminal failure kinds set by the worker; `interrupted` is only set by [RecipientRepository.failInterrupted]. */
enum class TerminalFailure(val dbValue: String) {
  PreDataPermanent("pre_data_permanent"),
  RetryExhausted("retry_exhausted"),
  PostData("post_data"),
  Internal("internal"),
}

/** SQLITE_BUSY, BUSY_SNAPSHOT or LOCKED persisted through every bounded retry. */
class DatabaseBusyException(cause: Throwable) : RuntimeException("database is busy", cause)

/**
 * Every method is a single autocommit statement (no transactions, no in-process lock):
 * correctness rests on the unique address, the single-statement queue cap and conditional updates.
 * No method takes submitter data; business data comes only from a visitor confirm ([submit]).
 */
class RecipientRepository(
  private val db: Database,
  private val clock: Clock,
  private val dailyQueueCap: Int,
) {
  private val queries = db.queries

  /** Test seam: called with the failed try number (1-based) before each BUSY retry. */
  internal var onBusyRetry: (Int) -> Unit = {}

  /**
   * [cap] bounds the rows created today; callers other than visitors pass a lower one. [business] is
   * stored by the same insert; an existing row keeps its own (first confirm wins).
   */
  suspend fun submit(address: String, language: String, cap: Int = dailyQueueCap, business: Business? = null): SubmitResult = io {
    val now = clock.millis()
    val inserted = queries.insertIfAllowed(
      address = address,
      language = language,
      token = newUploadToken(),
      pixelToken = newPixelToken(),
      now = now,
      osmRef = business?.osmRef,
      businessName = business?.name,
      businessCity = business?.city,
      businessWebsite = business?.website,
      dayStart = utcDayStart(now),
      queueCap = cap.toLong(),
    ).value
    when {
      inserted == 1L -> SubmitResult.Queued
      queries.findByAddress(address).executeAsOneOrNull() != null -> SubmitResult.AlreadyContacted
      else -> SubmitResult.QueueCapReached
    }
  }

  suspend fun findByAddress(address: String): Recipient? = io { queries.findByAddress(address).executeAsOneOrNull() }

  suspend fun countSent(): Long = io { queries.countSent().executeAsOne() }

  /** Rows whose read-receipt pixel was loaded; shown only as a number on the admin dashboard. */
  suspend fun countOpened(): Long = io { queries.countOpened().executeAsOne() }

  suspend fun countCreatedSince(since: Long): Long = io { queries.countCreatedSince(since).executeAsOne() }

  /** D5 daily send-cap count since [since] (epoch millis), by `updated_at`. */
  suspend fun countSendCapSince(since: Long): Long = io { queries.countSendCapSince(since).executeAsOne() }

  suspend fun selectDue(limit: Int): List<Recipient> =
    io { queries.selectDue(now = clock.millis(), limit = limit.toLong()).executeAsList() }

  /** `queued` -> `sending`; false if another claimer won or the row is no longer queued. */
  suspend fun claim(id: Long): Boolean = io { queries.claim(now = clock.millis(), id = id).value == 1L }

  /** `sending` -> `queued`, attempts unchanged (transport pause). */
  suspend fun revertToQueued(id: Long): Boolean =
    io { queries.revertToQueued(now = clock.millis(), id = id).value == 1L }

  suspend fun markSent(id: Long): Boolean = io {
    val now = clock.millis()
    queries.markSent(now = now, id = id).value == 1L
  }

  /** `sending` -> `queued`, attempts + 1, due at [nextAttemptAt]. */
  suspend fun markRetry(id: Long, nextAttemptAt: Long): Boolean =
    io { queries.markRetry(nextAttemptAt = nextAttemptAt, now = clock.millis(), id = id).value == 1L }

  /**
   * `queued` or `sending` -> `failed`. An [TerminalFailure.Internal] failure happens before any
   * connection, so it does not count as an attempt; every other kind does.
   */
  suspend fun markFailed(id: Long, kind: TerminalFailure): Boolean = io {
    queries.markFailed(
      kind = kind.dbValue,
      attemptDelta = if (kind == TerminalFailure.Internal) 0L else 1L,
      now = clock.millis(),
      id = id,
    ).value == 1L
  }

  /**
   * Records the first load of the read-receipt pixel; false for an unknown token or a repeat load.
   * A read-only lookup comes first, so only a first load of a real token writes (the pixel URL is
   * public and may be hammered).
   */
  suspend fun markOpened(token: String): Boolean {
    if (io { queries.findUnopenedByPixelToken(token).executeAsOneOrNull() } == null) return false
    return io { queries.markOpened(now = clock.millis(), token = token).value == 1L }
  }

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

  /** Page [page] (0-based, [PAGE_SIZE] rows) of businesses mailed at least [NO_REACTION_DAYS] ago without any submission. */
  suspend fun noReaction(page: Int): List<Listing> = io {
    queries.listNoReaction(noReactionCutoff(), PAGE_SIZE.toLong(), page.toLong() * PAGE_SIZE).executeAsList()
      .map { Listing(it.business_name, it.business_city, it.business_website) }
  }

  suspend fun countNoReaction(): Long = io { queries.countNoReaction(noReactionCutoff()).executeAsOne() }

  /**
   * Named, not delisted rows for the admin Listings section, at most [PAGE_SIZE]; [q] filters by a
   * name substring (ASCII case-insensitive), blank means no filter. The address leaves as its domain only.
   */
  suspend fun listable(q: String?): List<Listable> = io {
    val pattern = q?.takeIf { it.isNotBlank() }?.replace("\\", "\\\\")?.replace("%", "\\%")?.replace("_", "\\_")
    queries.listListable(pattern, PAGE_SIZE.toLong()).executeAsList()
      .map { Listable(it.id, it.business_name, it.business_city, it.status, it.address.substringAfterLast('@')) }
  }

  /** Removes a business from both public lists; false if unknown or already delisted. */
  suspend fun delist(id: Long): Boolean = io { queries.delist(now = clock.millis(), id = id).value == 1L }

  /** Startup: every `sending` row becomes `failed/interrupted` and is never resent. */
  suspend fun failInterrupted(): Long = io { queries.failInterrupted(now = clock.millis()).value }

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

  private fun newUploadToken(): String {
    val bytes = ByteArray(16).also(random::nextBytes)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
  }

  /** 32 lowercase hex characters, the format of the migration backfill. */
  private fun newPixelToken(): String = HexFormat.of().formatHex(ByteArray(16).also(random::nextBytes))

  companion object {
    private val random = SecureRandom()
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
