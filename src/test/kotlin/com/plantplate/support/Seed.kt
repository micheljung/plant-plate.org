package com.plantplate.support

import app.cash.sqldelight.db.QueryResult
import com.plantplate.db.Database
import com.plantplate.db.Outbox
import com.plantplate.db.Recipient
import com.plantplate.outreach.Business
import com.plantplate.outreach.Confirmation
import com.plantplate.outreach.IntakeResult
import com.plantplate.outreach.OutboxRepository
import com.plantplate.outreach.RecipientRepository
import com.plantplate.outreach.RequestRepository
import com.plantplate.outreach.SubmitResult
import com.plantplate.outreach.TerminalFailure
import com.plantplate.outreach.VisitorAddressCheck
import com.plantplate.outreach.VisitorEmail
import java.time.Clock

/**
 * Seeds recipients and their restaurant mail through the production path (`submit`, then the
 * outbox's `claim`, `markSent`, `markFailed`). Every test seeds recipients here, never by calling
 * `submit` or `insertIfAllowed` itself, so a change of the seeding path touches this file only.
 */
class Seed(private val repo: RecipientRepository, private val outbox: OutboxRepository) {
  /** The production submit (dedupe and daily cap, [cap] null: the configured one) and its result. */
  suspend fun submit(address: String, language: String = "de", cap: Int? = null, business: Business? = null): SubmitResult =
    if (cap == null) repo.submit(address, language, business = business) else repo.submit(address, language, cap, business)

  /** A recipient whose restaurant mail is `queued`. */
  suspend fun queued(address: String, language: String = "de", business: Business? = null): Recipient {
    check(submit(address, language, business = business) == SubmitResult.Queued) { "not queued" }
    return recipient(address)
  }

  /** A recipient whose restaurant mail was claimed and is `sending`. */
  suspend fun sending(address: String, language: String = "de", business: Business? = null): Recipient =
    queued(address, language, business).also { check(outbox.claim(mail(address).id)) { "claim refused" } }

  /** A recipient whose restaurant mail was sent at the current clock time. */
  suspend fun sent(address: String, language: String = "de", business: Business? = null): Recipient =
    queued(address, language, business).also { send(address) }

  /**
   * A recipient whose restaurant mail failed with [kind]; an [TerminalFailure.Internal] failure comes
   * from `queued` (a render failure), every other one after a claim.
   */
  suspend fun failed(address: String, kind: TerminalFailure, language: String = "de", business: Business? = null): Recipient =
    queued(address, language, business).also { fail(address, kind) }

  /** Claims and sends the queued restaurant mail of [address] (queued by the test, e.g. through `/confirm`). */
  suspend fun send(address: String) {
    val id = mail(address).id
    check(outbox.claim(id) && outbox.markSent(id)) { "not sent" }
  }

  /** Fails the queued restaurant mail of [address] with [kind], after a claim unless [kind] is internal. */
  suspend fun fail(address: String, kind: TerminalFailure) {
    val id = mail(address).id
    if (kind != TerminalFailure.Internal) check(outbox.claim(id)) { "claim refused" }
    check(outbox.markFailed(id, kind))
  }

  /** The recipient row of [address]. */
  suspend fun recipient(address: String): Recipient = checkNotNull(repo.findByAddress(address)) { "no recipient" }

  /** The single restaurant mail of [address]. */
  suspend fun mail(address: String): Outbox = outbox.restaurantMails(recipient(address).id).single()
}

/**
 * Another confirmed `visitor` request for the existing restaurant at [address] and its restaurant
 * mail, as a further visitor's confirm adds once the visitor intake exists (it then replaces this
 * raw insert). Returns the new mail's id, or null when none was enqueued (a stopped restaurant).
 */
suspend fun anotherRequest(db: Database, clock: Clock, address: String): Long? {
  val recipient = checkNotNull(db.queries.findByAddress(address).executeAsOneOrNull()) { "no recipient" }
  val now = clock.millis()
  val requestId = db.driver.executeQuery(
    identifier = null,
    sql = "INSERT INTO request (origin, recipient_id, restaurant_address, language, confirmed_at, created_at) " +
      "VALUES ('visitor', ?, ?, ?, ?, ?) RETURNING id",
    mapper = { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0) else null) },
    parameters = 5,
  ) {
    bindLong(0, recipient.id)
    bindString(1, address)
    bindString(2, recipient.language)
    bindLong(3, now)
    bindLong(4, now)
  }.value
  if (!RequestRepository(db, clock).enqueueRestaurantMail(checkNotNull(requestId))) return null
  return db.outboxQueries.listRestaurantMails(recipient.id).executeAsList().last().id
}

/** A visitor's address, checked like the intake does; fails the test for an invalid one. */
fun visitor(email: String): VisitorAddressCheck.Valid = VisitorEmail.check(email) as VisitorAddressCheck.Valid

/**
 * A visitor's intake through the production path: [RequestRepository.createUnconfirmed], then its
 * confirm mail. Returns the raw confirm token, or null when the intake was refused.
 */
suspend fun RequestRepository.intake(
  email: String,
  restaurant: String,
  business: Business? = Business("node/1", "A", "Bern", null),
  reply: Boolean = false,
  notify: Boolean = false,
  language: String = "de",
  uiLanguage: String = "en",
): String? {
  val created = createUnconfirmed(visitor(email), restaurant, language, uiLanguage, business, reply, notify) as? IntakeResult.Created
    ?: return null
  enqueueConfirmMail(created.requestId)
  return created.token
}

/** Confirms [token] and runs the follow-ups, as `POST /request/confirm/{token}` will; returns the outcome. */
suspend fun RequestRepository.confirmAndComplete(token: String): Confirmation {
  val confirmation = confirm(token)
  confirmation.requestId?.let { completeConfirmed(it) }
  return confirmation
}
