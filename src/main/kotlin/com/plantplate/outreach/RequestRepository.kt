package com.plantplate.outreach

import com.plantplate.config.AppConfig
import com.plantplate.db.Database
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.util.Base64
import java.util.HexFormat

/** The outcome of an admin approval ([RequestRepository.createAdmin]). */
enum class QueueResult { Queued, AlreadyContacted, QueueCapReached }

/** The outcome of a visitor intake ([RequestRepository.createUnconfirmed]). */
sealed interface IntakeResult {
  /** A new unconfirmed request; [token] is the raw confirm token (also stored encrypted). [toString] holds neither. */
  class Created(val requestId: Long, val token: String) : IntakeResult {
    override fun toString(): String = "Created(id=$requestId)"
  }

  /** Already confirmed by this visitor, or the per-address limit: the caller answers the same neutral page. */
  data object Refused : IntakeResult

  /** `VISITOR_MAIL_DAILY_CAP` visitor requests were created today (address-independent). */
  data object CapReached : IntakeResult
}

enum class ConfirmResult {
  /** Confirmed now. */
  Confirmed,

  /** Confirmed before; the follow-ups are run again (they finish a flow a crash interrupted). */
  AlreadyConfirmed,

  /** This visitor already confirmed this restaurant; the request stays unconfirmed. */
  Duplicate,

  /** Unknown, expired or purged token. */
  Expired,

  /** `DAILY_QUEUE_CAP` requests were confirmed today; the token stays valid until its TTL. */
  CapReached,
}

/** One restaurant of a basket ([RequestRepository.createBasket]); [toString] holds nothing. */
class BasketItem(
  val restaurantAddress: String,
  val language: String,
  val business: Business?,
  val replyConsent: Boolean,
  val notifyConsent: Boolean,
) {
  override fun toString(): String = "BasketItem"
}

/** One restaurant on the confirm link's page; [toString] holds no name or address. */
class ConfirmPage(val requestId: Long, val restaurantAddress: String, val businessName: String?, val confirmed: Boolean) {
  override fun toString(): String = "ConfirmPage(id=$requestId, confirmed=$confirmed)"
}

/**
 * The outcome of a confirm link over its [total] requests (one, or a basket). [result] is the best of
 * them: confirmed now, else capped, else confirmed before, else duplicate, else expired.
 * [confirmedIds] are the rows that are confirmed now or were before; [capped] says at least one row is
 * still open because of `DAILY_QUEUE_CAP`. [toString] holds no token.
 */
class Confirmation(
  val result: ConfirmResult,
  val confirmedIds: List<Long> = emptyList(),
  val total: Int = 1,
  val capped: Boolean = false,
) {
  val requestId: Long? get() = confirmedIds.firstOrNull()

  override fun toString(): String = "Confirmation($result, ids=$confirmedIds, total=$total)"
}

/**
 * One request row as tests and tooling read it. [toString] prints only the id, origin and whether it
 * is confirmed: hashes and ciphertexts never reach a log.
 */
class RequestRow(
  val id: Long,
  val origin: String,
  val recipientId: Long?,
  val restaurantAddress: String,
  val confirmedAt: Long?,
  val visitorHash: String?,
  val rateHash: String?,
  val emailEnc: String?,
  val confirmTokenEnc: String?,
  val replyConsent: Boolean,
  val notifyConsent: Boolean,
) {
  override fun toString(): String = "RequestRow(id=$id, origin=$origin, confirmed=${confirmedAt != null})"
}

/**
 * Requests to mail a restaurant (schema v4). Every method is one autocommit statement, or a loop of
 * them; a flow interrupted between two statements is finished by [reconcileConfirmed] and
 * [reconcileUnconfirmed], which key on the request row (the first write of every flow), so they can
 * only finish a flow, never start a second.
 *
 * Caps: [dailyQueueCap] counts requests confirmed per UTC day (visitor confirms and admin requests;
 * admin stops [adminQueueReserve] earlier); [visitorMailDailyCap] bounds visitor requests created per
 * UTC day (each costs one confirm mail); [maxUnconfirmedPerAddress] bounds unexpired unconfirmed
 * requests per canonical visitor address. A basket counts once against both (one confirm mail) and once
 * per restaurant against [dailyQueueCap]. [crypto] is needed only by [createUnconfirmed] and
 * [createBasket].
 */
class RequestRepository(
  private val db: Database,
  private val clock: Clock,
  private val crypto: VisitorCrypto? = null,
  private val dailyQueueCap: Int = 100,
  private val adminQueueReserve: Int = 0,
  private val visitorMailDailyCap: Int = 200,
  private val maxUnconfirmedPerAddress: Int = 3,
  private val confirmTtl: Duration = Duration.ofHours(24),
  private val notifyRetention: Duration = Duration.ofDays(365),
) {
  constructor(db: Database, clock: Clock, config: AppConfig) : this(
    db, clock, config.visitorCrypto(), config.dailyQueueCap, config.adminQueueReserve, config.visitorMailDailyCap,
    config.maxUnconfirmedPerAddress, config.confirmTtl, config.notifyRetention,
  )

  private val queries = db.requestQueries
  private val outbox = db.outboxQueries

  /**
   * A visitor's unconfirmed request for the restaurant [restaurantAddress], one statement: the
   * address (encrypted, AAD bound to its `visitor_hash`), the confirm token (encrypted, AAD bound to
   * its hash), both hashes, the consents and the business. The confirm mail is a second statement
   * ([enqueueConfirmMail]), repaired by [reconcileUnconfirmed].
   */
  suspend fun createUnconfirmed(
    visitor: VisitorAddressCheck.Valid,
    restaurantAddress: String,
    language: String,
    uiLanguage: String,
    business: Business?,
    replyConsent: Boolean,
    notifyConsent: Boolean,
    basketLead: Boolean = false,
  ): IntakeResult {
    val crypto = checkNotNull(crypto) { "visitor keys are not configured" }
    val now = clock.millis()
    val dayStart = RecipientRepository.utcDayStart(now)
    val visitorHash = crypto.visitorHash(visitor.canonical, restaurantAddress)
    val token = newConfirmToken()
    val confirmHash = confirmHash(token)
    val id = db.io {
      queries.createUnconfirmed(
        address = restaurantAddress,
        language = language,
        uiLanguage = uiLanguage,
        osmRef = business?.osmRef,
        businessName = business?.name,
        businessCity = business?.city,
        businessWebsite = business?.website,
        visitorHash = visitorHash,
        rateHash = crypto.rateHash(visitor.canonical),
        emailEnc = crypto.encrypt(visitor.deliver, emailAad(visitorHash)),
        confirmTokenEnc = crypto.encrypt(token, confirmAad(confirmHash)),
        replyConsent = if (replyConsent) 1L else 0L,
        notifyConsent = if (notifyConsent) 1L else 0L,
        confirmHash = confirmHash,
        basketHash = confirmHash.takeIf { basketLead },
        expiresAt = now + confirmTtl.toMillis(),
        now = now,
        dayStart = dayStart,
        visitorMailDailyCap = visitorMailDailyCap.toLong(),
        maxUnconfirmed = maxUnconfirmedPerAddress.toLong(),
      ).executeAsOneOrNull()
    }
    if (id != null) return IntakeResult.Created(id, token)
    // Address-independent, so the answer reveals nothing about the address.
    val created = db.io { queries.countVisitorCreatedSince(dayStart).executeAsOne() }
    return if (created >= visitorMailDailyCap) IntakeResult.CapReached else IntakeResult.Refused
  }

  /**
   * A visitor's unconfirmed requests for several restaurants behind one confirm link. Items on one
   * address count once. The first item [createUnconfirmed] accepts is the lead and holds the token; the
   * others are one statement each. A basket of one writes exactly a single request's row. The caller
   * then queues the lead's confirm mail ([enqueueConfirmMail]).
   */
  suspend fun createBasket(visitor: VisitorAddressCheck.Valid, items: List<BasketItem>, uiLanguage: String): IntakeResult {
    val distinct = items.distinctBy { it.restaurantAddress }
    for ((index, item) in distinct.withIndex()) {
      val result = createUnconfirmed(
        visitor, item.restaurantAddress, item.language, uiLanguage, item.business,
        item.replyConsent, item.notifyConsent, basketLead = distinct.size > 1,
      )
      if (result is IntakeResult.Refused) continue
      if (result is IntakeResult.Created) {
        val basketHash = confirmHash(result.token)
        for (member in distinct.drop(index + 1)) createBasketMember(visitor, member, uiLanguage, basketHash)
      }
      return result
    }
    return IntakeResult.Refused
  }

  private suspend fun createBasketMember(
    visitor: VisitorAddressCheck.Valid,
    item: BasketItem,
    uiLanguage: String,
    basketHash: String,
  ) {
    val crypto = checkNotNull(crypto) { "visitor keys are not configured" }
    val visitorHash = crypto.visitorHash(visitor.canonical, item.restaurantAddress)
    db.io {
      queries.createBasketMember(
        address = item.restaurantAddress,
        language = item.language,
        uiLanguage = uiLanguage,
        osmRef = item.business?.osmRef,
        businessName = item.business?.name,
        businessCity = item.business?.city,
        businessWebsite = item.business?.website,
        visitorHash = visitorHash,
        emailEnc = crypto.encrypt(visitor.deliver, emailAad(visitorHash)),
        replyConsent = if (item.replyConsent) 1L else 0L,
        notifyConsent = if (item.notifyConsent) 1L else 0L,
        now = clock.millis(),
        basketHash = basketHash,
      ).value
    }
  }

  /** The confirm mail of an unconfirmed, unexpired request; false on a repeat. */
  suspend fun enqueueConfirmMail(requestId: Long): Boolean =
    db.io { outbox.enqueueConfirmMail(now = clock.millis(), requestId = requestId).value == 1L }

  /** Adds the missing confirm mail of every unexpired unconfirmed request; returns their number. */
  suspend fun reconcileUnconfirmed(): Long = db.io { outbox.reconcileUnconfirmed(now = clock.millis()).value }

  /**
   * Confirms the requests of [token] (idempotent), one statement per request, the one holding the token
   * first. The caller then runs [completeConfirmed] on every [Confirmation.confirmedIds], also for rows
   * confirmed before. A repeat finishes the rows a crash or the daily cap left open.
   */
  suspend fun confirm(token: String): Confirmation {
    val hash = confirmHash(token)
    val lead = confirmStatement { now, dayStart, cap -> queries.confirm(now = now, hash = hash, dayStart = dayStart, dailyQueueCap = cap).value }
    val rows = db.io { queries.selectBasket(hash).executeAsList() }
    val results = rows.map { row ->
      val update = if (row.confirm_hash != null) {
        lead
      } else {
        confirmStatement { now, dayStart, cap -> queries.confirmById(now = now, id = row.id, hash = hash, dayStart = dayStart, dailyQueueCap = cap).value }
      }
      row.id to (update ?: whyNotConfirmed(row.id))
    }
    val confirmedIds = results
      .filter { it.second == ConfirmResult.Confirmed || it.second == ConfirmResult.AlreadyConfirmed }
      .map { it.first }
    val outcomes = results.map { it.second }.toSet()
    val result = listOf(ConfirmResult.Confirmed, ConfirmResult.CapReached, ConfirmResult.AlreadyConfirmed, ConfirmResult.Duplicate)
      .firstOrNull { it in outcomes } ?: ConfirmResult.Expired
    return Confirmation(result, confirmedIds, rows.size, ConfirmResult.CapReached in outcomes)
  }

  /**
   * One confirming UPDATE: [ConfirmResult.Confirmed], or null when it changed nothing. A concurrent
   * confirm of the same visitor and restaurant that loses on the unique `visitor_hash` index is
   * [ConfirmResult.Duplicate], never an exception.
   */
  private suspend fun confirmStatement(update: (now: Long, dayStart: Long, cap: Long) -> Long): ConfirmResult? {
    val now = clock.millis()
    return try {
      val changed = db.io { update(now, RecipientRepository.utcDayStart(now), dailyQueueCap.toLong()) }
      ConfirmResult.Confirmed.takeIf { changed == 1L }
    } catch (e: SQLException) {
      if (!isConstraint(e)) throw e
      ConfirmResult.Duplicate
    }
  }

  private suspend fun whyNotConfirmed(id: Long): ConfirmResult {
    val now = clock.millis()
    val row = db.io { queries.findConfirmState(id).executeAsOneOrNull() } ?: return ConfirmResult.Expired
    return when {
      row.confirmed_at != null -> ConfirmResult.AlreadyConfirmed
      row.expires_at == null || row.expires_at <= now -> ConfirmResult.Expired
      countConfirmedSince(RecipientRepository.utcDayStart(now)) >= dailyQueueCap -> ConfirmResult.CapReached
      else -> ConfirmResult.Duplicate
    }
  }

  /**
   * The follow-ups of a confirmed request, one statement each and all idempotent: [upsertRecipient],
   * [linkRecipient], [enqueueRestaurantMail]. Returns whether a restaurant mail was enqueued now.
   */
  suspend fun completeConfirmed(requestId: Long): Boolean {
    upsertRecipient(requestId)
    linkRecipient(requestId)
    return enqueueRestaurantMail(requestId)
  }

  /**
   * The recipient of a confirmed request: a new row with fresh tokens, or the existing one, which
   * takes this request's business only while it has none. False when nothing changed.
   */
  suspend fun upsertRecipient(requestId: Long): Boolean = db.io {
    queries.upsertRecipient(
      token = RecipientRepository.newUploadToken(),
      pixelToken = RecipientRepository.newPixelToken(),
      now = clock.millis(),
      id = requestId,
    ).value == 1L
  }

  /** Links a confirmed request to the recipient of its address; false when already linked or none exists yet. */
  suspend fun linkRecipient(requestId: Long): Boolean = db.io { queries.linkRecipient(requestId).value == 1L }

  /** The restaurant mail of a confirmed, linked request; false on a repeat or for a stopped restaurant. */
  suspend fun enqueueRestaurantMail(requestId: Long): Boolean =
    db.io { outbox.enqueueRestaurantMail(now = clock.millis(), requestId = requestId).value == 1L }

  /**
   * Admin approval: an `admin` request for [address], confirmed at once, under
   * `DAILY_QUEUE_CAP - ADMIN_QUEUE_RESERVE`, then [completeConfirmed]. A known restaurant (a recipient
   * or a confirmed request) is [QueueResult.AlreadyContacted]; an unconfirmed visitor request never
   * blocks it, so a visitor confirm racing this on the same new address can rarely give the restaurant
   * two mails (accepted, plan Open Question 19).
   */
  suspend fun createAdmin(address: String, language: String): QueueResult {
    val now = clock.millis()
    val id = db.io {
      queries.createAdmin(
        address = address,
        language = language,
        now = now,
        dayStart = RecipientRepository.utcDayStart(now),
        cap = (dailyQueueCap - adminQueueReserve).toLong(),
      ).executeAsOneOrNull()
    }
    if (id == null) {
      return if (db.io { queries.isKnownAddress(address).executeAsOne() }) QueueResult.AlreadyContacted else QueueResult.QueueCapReached
    }
    completeConfirmed(id)
    return QueueResult.Queued
  }

  /** The public count of the restaurant [recipientId]: confirmed visitor requests (and pre-v4 visitor confirms). */
  suspend fun countRequests(recipientId: Long): Long = db.io { queries.countRequests(recipientId).executeAsOne() }

  /** [countRequests] by restaurant address, also before the requests are linked. */
  suspend fun countRequestsByAddress(address: String): Long = db.io { queries.countRequestsByAddress(address).executeAsOne() }

  /**
   * The confirm page of [token]: each restaurant (name null for none) of the requests that are confirmed
   * or still unexpired; empty for an unknown, expired or purged token.
   */
  suspend fun confirmPage(token: String): List<ConfirmPage> = db.io {
    queries.findConfirmPage(confirmHash(token), clock.millis()).executeAsList()
  }.map { ConfirmPage(it.id, it.restaurant_address, it.business_name, it.confirmed_at != null) }

  /** Unexpired unconfirmed visitor requests; an aggregate for the admin dashboard. */
  suspend fun countUnconfirmed(): Long = db.io { queries.countUnconfirmed(clock.millis()).executeAsOne() }

  /** Requests confirmed since [since] (epoch millis): the `DAILY_QUEUE_CAP` count. */
  suspend fun countConfirmedSince(since: Long): Long = db.io { queries.countConfirmedSince(since).executeAsOne() }

  /** Deletes expired unconfirmed requests and, by cascade, their mails; returns their number. */
  suspend fun purgeExpired(): Long = db.io { queries.purgeExpired(now = clock.millis()).value }

  /** Deletes the visitor addresses no pending mail needs any more; returns their number. */
  suspend fun wipeDone(): Long = db.io { queries.wipeDone().value }

  /** Deletes the confirm tokens whose mail is done; returns their number. */
  suspend fun wipeConfirmTokens(): Long = db.io { queries.wipeConfirmTokens().value }

  /** Deletes addresses older than `NOTIFY_RETENTION_DAYS`; returns their number. */
  suspend fun wipeExpiredConsent(): Long =
    db.io { queries.wipeExpiredConsent(cutoff = clock.millis() - notifyRetention.toMillis()).value }

  /** Queues the notify mail of every consenting confirmed request of a listed restaurant; returns their number. */
  suspend fun enqueueNotifications(): Long = db.io { outbox.enqueueNotifications(now = clock.millis()).value }

  /** Queued notify mails of delisted restaurants become `skipped`; returns their number. */
  suspend fun skipNotifyDelisted(): Long = db.io { outbox.skipNotifyDelisted(now = clock.millis()).value }

  /** One request, for tests and tooling. */
  suspend fun find(id: Long): RequestRow? = db.io {
    queries.findRequest(id).executeAsOneOrNull()?.let {
      RequestRow(
        id = it.id,
        origin = it.origin,
        recipientId = it.recipient_id,
        restaurantAddress = it.restaurant_address,
        confirmedAt = it.confirmed_at,
        visitorHash = it.visitor_hash,
        rateHash = it.rate_hash,
        emailEnc = it.email_enc,
        confirmTokenEnc = it.confirm_token_enc,
        replyConsent = it.reply_consent == 1L,
        notifyConsent = it.notify_consent == 1L,
      )
    }
  }

  /**
   * Finishes interrupted flows, one statement at a time per request: (1) confirmed requests without a
   * recipient link (unbounded) get their recipient, link and restaurant mail; (2) linked requests
   * without a restaurant mail whose restaurant may still be mailed are enqueued, those confirmed in
   * the last [WINDOW] on a periodic run and all of them on the [startup] run (downtime is covered
   * there). Returns the number of restaurant mails enqueued.
   */
  suspend fun reconcileConfirmed(startup: Boolean): Long {
    var enqueued = 0L
    for (id in db.io { queries.selectUnlinked().executeAsList() }) {
      if (completeConfirmed(id)) enqueued++
    }
    val since = if (startup) 0L else clock.millis() - WINDOW.toMillis()
    for (id in db.io { queries.selectUnenqueued(since).executeAsList() }) {
      if (enqueueRestaurantMail(id)) enqueued++
    }
    return enqueued
  }

  companion object {
    /** How far back a periodic [reconcileConfirmed] looks for linked requests without a mail. */
    val WINDOW: Duration = Duration.ofDays(7)

    private const val SQLITE_CONSTRAINT = 19
    private val random = SecureRandom()

    /** AAD of a visitor address ciphertext (`email_enc`), bound to its request's `visitor_hash`. */
    fun emailAad(visitorHash: String): String = "pp-email-v1\n$visitorHash"

    /** AAD of a confirm token ciphertext (`confirm_token_enc`), bound to its `confirm_hash`. */
    fun confirmAad(confirmHash: String): String = "pp-confirm-v1\n$confirmHash"

    /** `confirm_hash`: SHA-256 of the raw token, lowercase hex. */
    fun confirmHash(token: String): String =
      HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8)))

    /** 128 random bits, base64url without padding (22 characters). */
    private fun newConfirmToken(): String =
      Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also(random::nextBytes))

    private fun isConstraint(e: SQLException): Boolean = (e.errorCode and 0xff) == SQLITE_CONSTRAINT
  }
}
