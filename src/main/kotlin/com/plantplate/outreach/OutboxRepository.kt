package com.plantplate.outreach

import com.plantplate.db.Database
import com.plantplate.db.Outbox
import java.time.Clock
import java.time.Duration

/** The kind of an outbox row: a restaurant mail, or a confirm or notify mail to a visitor. */
enum class MailKind(val dbValue: String) {
  Confirm("confirm"),
  Restaurant("restaurant"),
  Notify("notify"),
  ;

  companion object {
    fun fromDb(value: String): MailKind = entries.first { it.dbValue == value }
  }
}

/** Terminal failure kinds set by the worker; `interrupted` is only set by [OutboxRepository.failInterrupted]. */
enum class TerminalFailure(val dbValue: String) {
  PreDataPermanent("pre_data_permanent"),
  RetryExhausted("retry_exhausted"),
  PostData("post_data"),
  Internal("internal"),
}

/**
 * A due outbox row with what the worker needs to render it. [toString] prints only id, kind and
 * status, so neither the address nor a token can reach a log; generated row classes are never logged.
 */
class OutboxRow(
  val id: Long,
  val kind: MailKind,
  val status: String,
  val attempts: Long,
  val recipientId: Long?,
  val language: String,
  val address: String,
  val uploadToken: String,
  val pixelToken: String?,
) {
  override fun toString(): String = "OutboxRow(id=$id, kind=${kind.dbValue}, status=$status)"
}

/**
 * The send queue (schema v4): one row per mail, each a single autocommit statement, like
 * [RecipientRepository]. A restaurant gets at most one mail per [restaurantMinInterval] and at most
 * [restaurantDailyCap] (0 = no cap) per UTC day; both are checked by [selectDueRestaurant] and again
 * inside [claim]'s one statement.
 */
class OutboxRepository(
  private val db: Database,
  private val clock: Clock,
  private val restaurantMinInterval: Duration,
  private val restaurantDailyCap: Int,
) {
  private val queries = db.outboxQueries

  /** Due restaurant mails, at most one per restaurant and [limit] in all, oldest first. */
  suspend fun selectDueRestaurant(limit: Int): List<OutboxRow> = db.io {
    val now = clock.millis()
    queries.selectDueRestaurant(
      now = now,
      throttleSince = now - restaurantMinInterval.toMillis(),
      dailyCap = restaurantDailyCap.toLong(),
      dayStart = RecipientRepository.utcDayStart(now),
      limit = limit.toLong(),
    ).executeAsList().map {
      OutboxRow(
        id = it.id,
        kind = MailKind.fromDb(it.kind),
        status = it.status,
        attempts = it.attempts,
        recipientId = it.recipient_id,
        language = it.language,
        address = it.address,
        uploadToken = it.upload_token,
        pixelToken = it.pixel_token,
      )
    }
  }

  /** `queued` -> `sending`; false if another claimer won, the row is no longer queued or its restaurant may not be mailed now. */
  suspend fun claim(id: Long): Boolean = db.io {
    val now = clock.millis()
    queries.claim(
      now = now,
      id = id,
      throttleSince = now - restaurantMinInterval.toMillis(),
      dailyCap = restaurantDailyCap.toLong(),
      dayStart = RecipientRepository.utcDayStart(now),
    ).value == 1L
  }

  /** `sending` -> `queued`, attempts unchanged, `last_attempt_at` cleared (transport pause). */
  suspend fun revertToQueued(id: Long): Boolean = db.io { queries.revertToQueued(now = clock.millis(), id = id).value == 1L }

  suspend fun markSent(id: Long): Boolean = db.io { queries.markSent(now = clock.millis(), id = id).value == 1L }

  /** `sending` -> `queued`, attempts + 1, due at [nextAttemptAt]. */
  suspend fun markRetry(id: Long, nextAttemptAt: Long): Boolean =
    db.io { queries.markRetry(nextAttemptAt = nextAttemptAt, now = clock.millis(), id = id).value == 1L }

  /**
   * `queued` or `sending` -> `failed`. An [TerminalFailure.Internal] failure happens before any
   * connection, so it does not count as an attempt; every other kind does.
   */
  suspend fun markFailed(id: Long, kind: TerminalFailure): Boolean = db.io {
    queries.markFailed(
      kind = kind.dbValue,
      attemptDelta = if (kind == TerminalFailure.Internal) 0L else 1L,
      now = clock.millis(),
      id = id,
    ).value == 1L
  }

  /** Startup: every `sending` row becomes `failed/interrupted` and is never resent. */
  suspend fun failInterrupted(): Long = db.io { queries.failInterrupted(now = clock.millis()).value }

  /** Queued restaurant mails of restaurants with a submission become `skipped`; returns their number. */
  suspend fun skipAnswered(): Long = db.io { queries.skipAnswered(now = clock.millis()).value }

  /** D5 daily send-cap count of [kinds] since [since] (epoch millis), by `last_attempt_at`. */
  suspend fun countSendCapSince(since: Long, kinds: Set<MailKind>): Long =
    db.io { queries.countSendCapSince(kinds.map { it.dbValue }, since).executeAsOne() }

  /** The restaurant mails of [recipientId], oldest first. */
  suspend fun restaurantMails(recipientId: Long): List<Outbox> =
    db.io { queries.listRestaurantMails(recipientId).executeAsList() }
}
