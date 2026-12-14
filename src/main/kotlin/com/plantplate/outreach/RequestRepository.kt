package com.plantplate.outreach

import com.plantplate.db.Database
import java.time.Clock
import java.time.Duration

/**
 * Requests to mail a restaurant (schema v4). Every method is one autocommit statement, or a loop of
 * them; a flow interrupted between two statements is finished by [reconcileConfirmed], which keys on
 * the request row (the first write of every flow), so it can only finish a flow, never start a second.
 */
class RequestRepository(private val db: Database, private val clock: Clock) {
  private val queries = db.requestQueries
  private val outbox = db.outboxQueries

  /**
   * The request of the recipient [recipientId] just written by [RecipientRepository.submit], confirmed
   * at once; null when [adoptOrphanRecipients] already gave the recipient one.
   */
  suspend fun insertForRecipient(recipientId: Long, origin: String): Long? =
    db.io { queries.insertForRecipient(origin = origin, recipientId = recipientId).executeAsOneOrNull() }

  /** The restaurant mail of a confirmed, linked request; false on a repeat or for a stopped restaurant. */
  suspend fun enqueueRestaurantMail(requestId: Long): Boolean =
    db.io { outbox.enqueueRestaurantMail(now = clock.millis(), requestId = requestId).value == 1L }

  /**
   * Finishes interrupted flows, one statement at a time per request: (1) confirmed requests without a
   * recipient link (unbounded) are linked and enqueued; (2) linked requests without a restaurant mail
   * whose restaurant may still be mailed are enqueued, those confirmed in the last [WINDOW] on a
   * periodic run and all of them on the [startup] run (downtime is covered there). Returns the number
   * of restaurant mails enqueued.
   */
  suspend fun reconcileConfirmed(startup: Boolean): Long {
    var enqueued = 0L
    for (id in db.io { queries.selectUnlinked().executeAsList() }) {
      db.io { queries.linkRecipient(id) }
      if (enqueueRestaurantMail(id)) enqueued++
    }
    val since = if (startup) 0L else clock.millis() - WINDOW.toMillis()
    for (id in db.io { queries.selectUnenqueued(since).executeAsList() }) {
      if (enqueueRestaurantMail(id)) enqueued++
    }
    return enqueued
  }

  /**
   * Migration B1, also run by `Maintenance` while [RecipientRepository.submit] writes a recipient before
   * its request: a `legacy` request for every recipient without one. Returns the number adopted.
   */
  suspend fun adoptOrphanRecipients(): Long = db.io { queries.adoptOrphanRecipients().value }

  companion object {
    /** How far back a periodic [reconcileConfirmed] looks for linked requests without a mail. */
    val WINDOW: Duration = Duration.ofDays(7)
  }
}
