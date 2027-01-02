package com.plantplate.outreach

import com.plantplate.config.AppConfig
import com.plantplate.mail.FailureKind
import com.plantplate.mail.Mailer
import com.plantplate.mail.MailerException
import com.plantplate.mail.OutgoingMail
import com.plantplate.mail.RedirectingMailer
import com.plantplate.outreach.template.EnglishConfirmTemplate
import com.plantplate.outreach.template.EnglishNotifyTemplate
import com.plantplate.outreach.template.EnglishTemplate
import com.plantplate.outreach.template.GermanConfirmTemplate
import com.plantplate.outreach.template.GermanNotifyTemplate
import com.plantplate.outreach.template.GermanTemplate
import com.plantplate.outreach.template.OutreachTemplate
import com.plantplate.outreach.template.Placeholder
import com.plantplate.outreach.template.RenderedMail
import com.plantplate.outreach.template.RestaurantPhrases
import com.plantplate.outreach.template.TemplateRenderer
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration

/**
 * Sends `queued` outbox rows (plan Step 4, D5, D6). Single-threaded: [run] calls [processDue] every
 * `WORKER_POLL_SECONDS`; tests call [processDue] directly.
 *
 * Rows are sent per kind group ([Group]), each with its own gate (flag), daily send cap and transport
 * pause; a closed gate skips that group only. The policy breaker counts and gates only restaurant
 * mail. The groups, in order: confirm and notify mails to visitors (`VISITOR_MAIL_ENABLED`,
 * `VISITOR_MAIL_DAILY_CAP`), then restaurant mails (`SENDING_ENABLED`, `DAILY_SEND_CAP`).
 *
 * Visitor addresses are decrypted with [crypto] only to send. A confirm or notify mail whose address
 * or token cannot be decrypted fails as `internal`; a restaurant mail whose Reply-To cannot be
 * decrypted is sent without it (`outreach.reply_to.dropped`): a restaurant mail is never dropped for
 * a visitor-data problem.
 *
 * Logging rule: log lines carry only the row id, mail kind, the recipient domain of a restaurant mail,
 * [FailureKind], SMTP command verb, reply code and enhanced code; never a throwable, its message, the
 * full address, a visitor's address or domain, a token, a hash, the upload token or the pixel token.
 * Unexpected throwables are logged by class name only.
 */
class OutreachWorker(
  private val outbox: OutboxRepository,
  transport: Mailer,
  private val config: AppConfig,
  private val clock: Clock,
  private val registry: MeterRegistry,
  private val crypto: VisitorCrypto? = config.visitorCrypto(),
  private val renderer: (OutreachTemplate, Map<String, String>) -> RenderedMail = TemplateRenderer::render,
) {
  /** With `MAIL_REDIRECT_TO` every mail goes to that one address; outcomes are handled as usual. */
  private val mailer: Mailer = config.mailRedirectTo?.let { RedirectingMailer(transport, it.value) } ?: transport

  /** One kind group: its gate, daily cap, transport pause and whether the breaker gates it. */
  private class Group(
    val kinds: Set<MailKind>,
    val enabled: Boolean,
    val disabledMessage: String,
    val dailyCap: Int,
    val capName: String,
    val breaker: Boolean,
    val select: suspend (Int) -> List<OutboxRow>,
  ) {
    @Volatile var transportPausedUntil = 0L

    /** The last transport pause; null after a success (the next pause starts at `TRANSPORT_PAUSE_SECONDS`). */
    var lastTransportPause: Duration? = null
    var disabledLogged = false
    var capLoggedForDay = -1L
  }

  private val groups = listOf(
    Group(
      kinds = setOf(MailKind.Confirm, MailKind.Notify),
      enabled = config.visitorMailEnabled,
      disabledMessage = "visitor mail disabled (VISITOR_MAIL_ENABLED is not true); queued confirm and notify mails are left untouched",
      dailyCap = config.visitorMailDailyCap,
      capName = "visitor mail daily cap",
      breaker = false,
      select = outbox::selectDueVisitor,
    ),
    Group(
      kinds = setOf(MailKind.Restaurant),
      enabled = config.sendingEnabled,
      disabledMessage = "sending disabled (SENDING_ENABLED is not true); queued restaurant mails are left untouched",
      dailyCap = config.dailySendCap,
      capName = "daily send cap",
      breaker = true,
      select = outbox::selectDueRestaurant,
    ),
  )

  private val transportUnavailableCounter = Counter.builder("outreach.transport.unavailable").register(registry)
  private val replyToDroppedCounter = Counter.builder("outreach.reply_to.dropped").register(registry)

  @Volatile private var breakerPausedUntil = 0L

  /** Consecutive breaker trips since the last restaurant success; the next pause is `BREAKER_PAUSE_SECONDS * 2^level`. */
  private var breakerLevel = 0
  private var streakCount = 0

  /** Distinct domains in the current streak; only "at least 3" matters, so it holds at most 3. */
  private val streakDomains = mutableSetOf<String>()

  init {
    Gauge.builder("outreach.worker.paused") { if (groups.any { it.transportPausedUntil > clock.millis() }) 1.0 else 0.0 }
      .tag("reason", "transport").register(registry)
    Gauge.builder("outreach.worker.paused") { if (breakerPausedUntil > clock.millis()) 1.0 else 0.0 }
      .tag("reason", "breaker").register(registry)
  }

  suspend fun run() {
    while (true) {
      try {
        processDue()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        log.error("worker iteration failed ({})", e.javaClass.name)
      }
      delay(config.workerPoll.toMillis())
    }
  }

  suspend fun processDue() {
    for (group in groups) processGroup(group)
  }

  private suspend fun processGroup(group: Group) {
    if (!group.enabled) {
      if (!group.disabledLogged) {
        log.info(group.disabledMessage)
        group.disabledLogged = true
      }
      return
    }
    val now = clock.millis()
    if (now < group.transportPausedUntil || (group.breaker && now < breakerPausedUntil)) return
    for (row in group.select(BATCH_SIZE)) {
      val dayStart = RecipientRepository.utcDayStart(clock.millis())
      if (outbox.countSendCapSince(dayStart, group.kinds) >= group.dailyCap) {
        if (group.capLoggedForDay != dayStart) {
          log.info("{} of {} reached; remaining rows wait for the next UTC day", group.capName, group.dailyCap)
          group.capLoggedForDay = dayStart
        }
        return
      }
      if (!processRow(group, row)) return
    }
  }

  /** Returns false when the group's batch must end (group paused or breaker tripped). */
  private suspend fun processRow(group: Group, row: OutboxRow): Boolean {
    val label = label(row)
    val mail = try {
      render(row)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      log.error("row {} ({}): render failed ({}); marking failed/internal", row.id, label, e.javaClass.name)
      if (!outbox.markFailed(row.id, TerminalFailure.Internal)) log.error("row {} ({}): markFailed changed no row", row.id, label)
      failed(row, TerminalFailure.Internal)
      return true
    }
    // From the claim on, finish the send and record its outcome even if the worker is cancelled.
    return withContext(NonCancellable) {
      if (!outbox.claim(row.id)) {
        log.info("row {} ({}): claim lost, skipping", row.id, label)
        return@withContext true
      }
      val error = try {
        mailer.send(mail)
        null
      } catch (e: Throwable) {
        e
      }
      try {
        if (error == null) onSent(group, row, label) else onFailure(group, row, label, error)
      } catch (e: Exception) {
        log.error("row {} ({}): recording the outcome failed ({}); row stays sending", row.id, label, e.javaClass.name)
        true
      }
    }
  }

  /** The row's mail kind, plus the recipient domain for a restaurant mail (never a visitor's). */
  private fun label(row: OutboxRow): String =
    if (row.kind == MailKind.Restaurant) "${row.kind.dbValue} ${row.address?.substringAfterLast('@')}" else row.kind.dbValue

  private fun render(row: OutboxRow): OutgoingMail = when (row.kind) {
    MailKind.Restaurant -> renderRestaurant(row)
    MailKind.Confirm -> renderConfirm(row)
    MailKind.Notify -> renderNotify(row)
  }

  /** The visitor's address of a confirm or notify mail; throws (render failure, `internal`) when it cannot be decrypted. */
  private fun visitorAddress(row: OutboxRow): String {
    val crypto = checkNotNull(crypto) { "visitor keys are not configured" }
    return crypto.decrypt(checkNotNull(row.emailEnc) { "no visitor address" }, RequestRepository.emailAad(checkNotNull(row.visitorHash)))
  }

  private fun renderConfirm(row: OutboxRow): OutgoingMail {
    val crypto = checkNotNull(crypto) { "visitor keys are not configured" }
    val confirmHash = checkNotNull(row.confirmHash)
    val token = crypto.decrypt(checkNotNull(row.confirmTokenEnc) { "no confirm token" }, RequestRepository.confirmAad(confirmHash))
    val template = if (row.language == "en") EnglishConfirmTemplate else GermanConfirmTemplate
    val rendered = renderer(
      template,
      mapOf(
        Placeholder.CONFIRM_URL to "${config.publicBaseUrl}/request/confirm/$token",
        Placeholder.CONFIRM_HOURS to config.confirmTtl.toHours().toString(),
        Placeholder.INITIATIVE_NAME to config.initiativeName,
      ),
    )
    return OutgoingMail(to = visitorAddress(row), subject = rendered.subject, textBody = rendered.text, htmlBody = rendered.html)
  }

  private fun renderNotify(row: OutboxRow): OutgoingMail {
    val template = if (row.language == "en") EnglishNotifyTemplate else GermanNotifyTemplate
    val rendered = renderer(
      template,
      mapOf(
        Placeholder.RESTAURANT_NAME to plainName(checkNotNull(row.businessName) { "no business name" }),
        Placeholder.DIRECTORY_URL to "${config.publicBaseUrl}/catalogue",
        Placeholder.INITIATIVE_NAME to config.initiativeName,
      ),
    )
    return OutgoingMail(to = visitorAddress(row), subject = rendered.subject, textBody = rendered.text, htmlBody = rendered.html)
  }

  /**
   * The visitor's address as Reply-To, only with consent (a) and while the ciphertext exists. A
   * decrypt failure (or missing keys) drops the Reply-To, never the mail.
   */
  private fun replyTo(row: OutboxRow): String? {
    if (!row.replyConsent) return null
    val enc = row.emailEnc ?: return null
    val hash = row.visitorHash
    return try {
      checkNotNull(crypto).decrypt(enc, RequestRepository.emailAad(checkNotNull(hash)))
    } catch (e: Exception) {
      replyToDroppedCounter.increment()
      log.warn("row {} ({}): Reply-To dropped (visitor address unreadable)", row.id, label(row))
      null
    }
  }

  /**
   * The restaurant's opt-out link (its upload token). Under `MAIL_REDIRECT_TO` a dead link instead
   * (`redirect-test` fails the token format, so it answers the neutral page): a redirected test mail
   * never carries a working opt-out for the real restaurant.
   */
  private fun optOutUrl(row: OutboxRow): String =
    if (config.mailRedirectTo != null) "${config.publicBaseUrl}/optout/redirect-test" else "${config.publicBaseUrl}/optout/${checkNotNull(row.uploadToken)}"

  private fun renderRestaurant(row: OutboxRow): OutgoingMail {
    val template = if (row.language == "en") EnglishTemplate else GermanTemplate
    val replyTo = replyTo(row)
    val values = mapOf(
      Placeholder.REASON to RestaurantPhrases.reason(template.language, row.guestRequested, row.requestCount),
      Placeholder.REPLY_NOTE to RestaurantPhrases.replyNote(
        template.language,
        toGuest = replyTo != null,
        // "Did not share" only when no consent was given; consent without a readable address stays neutral.
        guestRequested = row.guestRequested && !row.replyConsent,
      ),
      Placeholder.DAILY_LIMIT to RestaurantPhrases.dailyLimit(template.language, config.restaurantDailyCap),
      Placeholder.WEBSITE_URL to (config.websiteUrl ?: "${config.publicBaseUrl}/tips/${template.language}"),
      // Both derived: the catalogue is the directory, and the upload page lives on this server.
      Placeholder.DIRECTORY_URL to "${config.publicBaseUrl}/catalogue",
      Placeholder.UPLOAD_URL to "${config.publicBaseUrl}/upload/${checkNotNull(row.uploadToken)}",
      Placeholder.SENDER_NAME to config.senderName,
      Placeholder.INITIATIVE_NAME to config.initiativeName,
    )
    val pixel = row.pixelToken?.takeIf { config.readReceiptEnabled }
      ?.let { Placeholder.PIXEL_URL to "${config.publicBaseUrl}/o/$it.gif" }
    val rendered = renderer(template, if (pixel == null) values else values + pixel)
    return OutgoingMail(
      to = checkNotNull(row.address),
      subject = rendered.subject,
      textBody = rendered.text,
      htmlBody = rendered.html,
      replyTo = replyTo,
      // Never under MAIL_REDIRECT_TO: a test recipient's client could opt out the real restaurant.
      listUnsubscribe = optOutUrl(row).takeIf { config.listUnsubscribeEnabled && config.mailRedirectTo == null },
    )
  }

  private suspend fun onSent(group: Group, row: OutboxRow, label: String): Boolean {
    Counter.builder("outreach.sent").tag("mail", row.kind.dbValue).register(registry).increment()
    group.lastTransportPause = null
    if (group.breaker) {
      breakerLevel = 0
      resetStreak()
    }
    try {
      if (!outbox.markSent(row.id)) log.error("row {} ({}): sent, but markSent changed no row", row.id, label)
      else log.info("row {} ({}): sent", row.id, label)
    } catch (e: Exception) {
      log.error("row {} ({}): sent, but markSent failed ({}); row stays sending", row.id, label, e.javaClass.name)
    }
    return true
  }

  private suspend fun onFailure(group: Group, row: OutboxRow, label: String, error: Throwable): Boolean {
    val e = error as? MailerException
    if (e == null) {
      log.warn("row {} ({}): send failed with {}; marking failed/post_data", row.id, label, error.javaClass.name)
      markFailed(row, label, TerminalFailure.PostData)
      countStreakEvent(group, row)
      return !breakerTripped(group)
    }
    log.warn(
      "row {} ({}): send failed kind={} command={} code={} enhanced={}",
      row.id, label, e.kind, e.command, e.code, e.enhanced,
    )
    when (e.kind) {
      FailureKind.Internal -> markFailed(row, label, TerminalFailure.Internal)
      FailureKind.TransportUnavailable -> {
        revertToQueued(row, label)
        pauseForTransport(group)
        return false
      }
      FailureKind.TransientBeforeData -> {
        val k = row.attempts + 1
        if (k >= config.maxAttempts) {
          markFailed(row, label, TerminalFailure.RetryExhausted)
        } else {
          val next = clock.millis() + backoffMillis(k)
          if (!outbox.markRetry(row.id, next)) log.error("row {} ({}): markRetry changed no row", row.id, label)
        }
      }
      FailureKind.PermanentBeforeData -> {
        markFailed(row, label, TerminalFailure.PreDataPermanent)
        if (e.enhanced?.startsWith("5.7.") == true) countStreakEvent(group, row)
      }
      FailureKind.AfterDataOrUnknown -> {
        markFailed(row, label, TerminalFailure.PostData)
        val enhanced = e.enhanced
        if (enhanced == null || !(enhanced.startsWith("5.1.") || enhanced.startsWith("5.2."))) countStreakEvent(group, row)
      }
    }
    return !breakerTripped(group)
  }

  private suspend fun markFailed(row: OutboxRow, label: String, kind: TerminalFailure) {
    if (!outbox.markFailed(row.id, kind)) log.error("row {} ({}): markFailed({}) changed no row", row.id, label, kind.dbValue)
    failed(row, kind)
  }

  private fun failed(row: OutboxRow, kind: TerminalFailure) {
    Counter.builder("outreach.failed").tag("kind", kind.dbValue).tag("mail", row.kind.dbValue).register(registry).increment()
  }

  private suspend fun revertToQueued(row: OutboxRow, label: String) {
    val reverted = try {
      outbox.revertToQueued(row.id)
    } catch (e: Exception) {
      log.error("row {} ({}): revertToQueued failed ({}); row stays sending", row.id, label, e.javaClass.name)
      return
    }
    if (!reverted) log.error("row {} ({}): revertToQueued changed no row", row.id, label)
  }

  private fun pauseForTransport(group: Group) {
    val pause = group.lastTransportPause?.let { minOf(it.multipliedBy(2), MAX_TRANSPORT_PAUSE) } ?: config.transportPause
    group.lastTransportPause = pause
    group.transportPausedUntil = clock.millis() + pause.toMillis()
    transportUnavailableCounter.increment()
    log.error("worker paused for {} s: SMTP transport unavailable (check SMTP_HOST, credentials, TLS)", pause.seconds)
  }

  /** `RETRY_BASE_SECONDS * 4^(k-1)`, capped at `RETRY_MAX_SECONDS`; k is the attempt count after the increment. */
  private fun backoffMillis(k: Long): Long {
    val max = config.retryMax.toMillis()
    var delay = minOf(config.retryBase.toMillis(), max)
    repeat((k - 1).toInt()) { delay = minOf(delay * 4, max) }
    return delay
  }

  /** Only restaurant mail feeds the breaker; a failed visitor mail never does. */
  private fun countStreakEvent(group: Group, row: OutboxRow) {
    if (!group.breaker) return
    streakCount++
    val domain = row.address?.substringAfterLast('@') ?: return
    if (streakDomains.size < MIN_BREAKER_DOMAINS) streakDomains += domain
  }

  /** Trips the breaker when the streak reaches the threshold across enough domains. */
  private fun breakerTripped(group: Group): Boolean {
    if (!group.breaker) return false
    if (streakCount < config.breakerThreshold || streakDomains.size < MIN_BREAKER_DOMAINS) return false
    var pause = minOf(config.breakerPause, config.breakerMaxPause)
    repeat(breakerLevel) { pause = minOf(pause.multipliedBy(2), config.breakerMaxPause) }
    breakerLevel++
    resetStreak()
    breakerPausedUntil = clock.millis() + pause.toMillis()
    log.error(
      "worker paused for {} s: policy rejections across domains; check SMTP_FROM, SPF/DKIM, provider status (see runbook)",
      pause.seconds,
    )
    return true
  }

  private fun resetStreak() {
    streakCount = 0
    streakDomains.clear()
  }

  companion object {
    private val log = LoggerFactory.getLogger(OutreachWorker::class.java)
    private const val MAX_NAME_LENGTH = 80

    /** A restaurant name as plain mail text: no control characters, no braces (template syntax), at most 80 characters. */
    internal fun plainName(name: String): String =
      name.filterNot { it.isISOControl() || it == '{' || it == '}' }.trim().take(MAX_NAME_LENGTH)
    private const val BATCH_SIZE = 10
    private const val MIN_BREAKER_DOMAINS = 3
    private val MAX_TRANSPORT_PAUSE: Duration = Duration.ofMinutes(30)
  }
}
