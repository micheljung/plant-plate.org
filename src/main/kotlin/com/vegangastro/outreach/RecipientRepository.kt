package com.vegangastro.outreach

import com.vegangastro.db.Database
import com.vegangastro.db.Recipient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Base64
import java.util.HexFormat
import kotlin.random.Random

enum class SubmitResult { Queued, AlreadyContacted, QueueCapReached }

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
 * No method takes submitter data.
 */
class RecipientRepository(
  private val db: Database,
  private val clock: Clock,
  private val dailyQueueCap: Int,
) {
  private val queries = db.queries

  /** Test seam: called with the failed try number (1-based) before each BUSY retry. */
  internal var onBusyRetry: (Int) -> Unit = {}

  /** [cap] bounds the rows created today; callers other than visitors pass a lower one. */
  suspend fun submit(address: String, language: String, cap: Int = dailyQueueCap): SubmitResult = io {
    val now = clock.millis()
    val inserted = queries.insertIfAllowed(
      address = address,
      language = language,
      token = newUploadToken(),
      pixelToken = newPixelToken(),
      now = now,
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

  private fun newUploadToken(): String {
    val bytes = ByteArray(16).also(random::nextBytes)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
  }

  /** 32 lowercase hex characters, the format of the migration backfill. */
  private fun newPixelToken(): String = HexFormat.of().formatHex(ByteArray(16).also(random::nextBytes))

  companion object {
    private val random = SecureRandom()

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
