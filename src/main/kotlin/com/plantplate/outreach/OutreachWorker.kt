package com.plantplate.outreach

import com.plantplate.config.AppConfig
import com.plantplate.db.Recipient
import com.plantplate.mail.FailureKind
import com.plantplate.mail.Mailer
import com.plantplate.mail.MailerException
import com.plantplate.mail.OutgoingMail
import com.plantplate.outreach.template.EnglishTemplate
import com.plantplate.outreach.template.GermanTemplate
import com.plantplate.outreach.template.OutreachTemplate
import com.plantplate.outreach.template.Placeholder
import com.plantplate.outreach.template.RenderedMail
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
 * Sends `queued` rows (plan Step 4, D5, D6). Single-threaded: [run] calls [processDue] every
 * `WORKER_POLL_SECONDS`; tests call [processDue] directly.
 *
 * Logging rule: log lines carry only the row id, recipient domain, [FailureKind], SMTP command verb,
 * reply code and enhanced code; never a throwable, its message, the full address, the upload
 * token or the pixel token. Unexpected throwables are logged by class name only.
 */
class OutreachWorker(
  private val repo: RecipientRepository,
  private val mailer: Mailer,
  private val config: AppConfig,
  private val clock: Clock,
  private val registry: MeterRegistry,
  private val renderer: (OutreachTemplate, Map<String, String>) -> RenderedMail = TemplateRenderer::render,
) {
  private val sentCounter = Counter.builder("outreach.sent").register(registry)
  private val transportUnavailableCounter = Counter.builder("outreach.transport.unavailable").register(registry)

  @Volatile private var transportPausedUntil = 0L
  @Volatile private var breakerPausedUntil = 0L

  /** The last transport pause; null after a success (the next pause starts at `TRANSPORT_PAUSE_SECONDS`). */
  private var lastTransportPause: Duration? = null

  /** Consecutive breaker trips since the last success; the next pause is `BREAKER_PAUSE_SECONDS * 2^level`. */
  private var breakerLevel = 0
  private var streakCount = 0

  /** Distinct domains in the current streak; only "at least 3" matters, so it holds at most 3. */
  private val streakDomains = mutableSetOf<String>()

  private var disabledLogged = false
  private var capLoggedForDay = -1L

  init {
    Gauge.builder("outreach.worker.paused") { if (transportPausedUntil > clock.millis()) 1.0 else 0.0 }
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
    if (!config.sendingEnabled) {
      if (!disabledLogged) {
        log.info("sending disabled (SENDING_ENABLED is not true); queued rows are left untouched")
        disabledLogged = true
      }
      return
    }
    if (clock.millis() < maxOf(transportPausedUntil, breakerPausedUntil)) return
    for (row in repo.selectDue(BATCH_SIZE)) {
      val dayStart = RecipientRepository.utcDayStart(clock.millis())
      if (repo.countSendCapSince(dayStart) >= config.dailySendCap) {
        if (capLoggedForDay != dayStart) {
          log.info("daily send cap of {} reached; remaining rows wait for the next UTC day", config.dailySendCap)
          capLoggedForDay = dayStart
        }
        return
      }
      if (!processRow(row)) return
    }
  }

  /** Returns false when the batch must end (worker paused). */
  private suspend fun processRow(row: Recipient): Boolean {
    val domain = row.address.substringAfterLast('@')
    val mail = try {
      render(row)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      log.error("row {} ({}): render failed ({}); marking failed/internal", row.id, domain, e.javaClass.name)
      if (!repo.markFailed(row.id, TerminalFailure.Internal)) log.error("row {} ({}): markFailed changed no row", row.id, domain)
      failed(TerminalFailure.Internal)
      return true
    }
    // From the claim on, finish the send and record its outcome even if the worker is cancelled.
    return withContext(NonCancellable) {
      if (!repo.claim(row.id)) {
        log.info("row {} ({}): claim lost, skipping", row.id, domain)
        return@withContext true
      }
      val error = try {
        mailer.send(mail)
        null
      } catch (e: Throwable) {
        e
      }
      try {
        if (error == null) onSent(row, domain) else onFailure(row, domain, error)
      } catch (e: Exception) {
        log.error("row {} ({}): recording the outcome failed ({}); row stays sending", row.id, domain, e.javaClass.name)
        true
      }
    }
  }

  private fun render(row: Recipient): OutgoingMail {
    val template = if (row.language == "en") EnglishTemplate else GermanTemplate
    val values = mapOf(
      Placeholder.WEBSITE_URL to (config.websiteUrl ?: "${config.publicBaseUrl}/tips/${template.language}"),
      // Both derived: the catalogue is the directory, and the upload page lives on this server.
      Placeholder.DIRECTORY_URL to "${config.publicBaseUrl}/catalogue",
      Placeholder.UPLOAD_URL to "${config.publicBaseUrl}/upload/${row.upload_token}",
      Placeholder.SENDER_NAME to config.senderName,
      Placeholder.INITIATIVE_NAME to config.initiativeName,
    )
    val pixel = row.pixel_token?.takeIf { config.readReceiptEnabled }
      ?.let { Placeholder.PIXEL_URL to "${config.publicBaseUrl}/o/$it.gif" }
    val rendered = renderer(template, if (pixel == null) values else values + pixel)
    return OutgoingMail(to = row.address, subject = rendered.subject, textBody = rendered.text, htmlBody = rendered.html)
  }

  private suspend fun onSent(row: Recipient, domain: String): Boolean {
    sentCounter.increment()
    lastTransportPause = null
    breakerLevel = 0
    resetStreak()
    try {
      if (!repo.markSent(row.id)) log.error("row {} ({}): sent, but markSent changed no row", row.id, domain)
      else log.info("row {} ({}): sent", row.id, domain)
    } catch (e: Exception) {
      log.error("row {} ({}): sent, but markSent failed ({}); row stays sending", row.id, domain, e.javaClass.name)
    }
    return true
  }

  private suspend fun onFailure(row: Recipient, domain: String, error: Throwable): Boolean {
    val e = error as? MailerException
    if (e == null) {
      log.warn("row {} ({}): send failed with {}; marking failed/post_data", row.id, domain, error.javaClass.name)
      markFailed(row, domain, TerminalFailure.PostData)
      countStreakEvent(domain)
      return !breakerTripped()
    }
    log.warn(
      "row {} ({}): send failed kind={} command={} code={} enhanced={}",
      row.id, domain, e.kind, e.command, e.code, e.enhanced,
    )
    when (e.kind) {
      FailureKind.Internal -> markFailed(row, domain, TerminalFailure.Internal)
      FailureKind.TransportUnavailable -> {
        revertToQueued(row, domain)
        pauseForTransport()
        return false
      }
      FailureKind.TransientBeforeData -> {
        val k = row.attempts + 1
        if (k >= config.maxAttempts) {
          markFailed(row, domain, TerminalFailure.RetryExhausted)
        } else {
          val next = clock.millis() + backoffMillis(k)
          if (!repo.markRetry(row.id, next)) log.error("row {} ({}): markRetry changed no row", row.id, domain)
        }
      }
      FailureKind.PermanentBeforeData -> {
        markFailed(row, domain, TerminalFailure.PreDataPermanent)
        if (e.enhanced?.startsWith("5.7.") == true) countStreakEvent(domain)
      }
      FailureKind.AfterDataOrUnknown -> {
        markFailed(row, domain, TerminalFailure.PostData)
        val enhanced = e.enhanced
        if (enhanced == null || !(enhanced.startsWith("5.1.") || enhanced.startsWith("5.2."))) countStreakEvent(domain)
      }
    }
    return !breakerTripped()
  }

  private suspend fun markFailed(row: Recipient, domain: String, kind: TerminalFailure) {
    if (!repo.markFailed(row.id, kind)) log.error("row {} ({}): markFailed({}) changed no row", row.id, domain, kind.dbValue)
    failed(kind)
  }

  private fun failed(kind: TerminalFailure) {
    Counter.builder("outreach.failed").tag("kind", kind.dbValue).register(registry).increment()
  }

  private suspend fun revertToQueued(row: Recipient, domain: String) {
    val reverted = try {
      repo.revertToQueued(row.id)
    } catch (e: Exception) {
      log.error("row {} ({}): revertToQueued failed ({}); row stays sending", row.id, domain, e.javaClass.name)
      return
    }
    if (!reverted) log.error("row {} ({}): revertToQueued changed no row", row.id, domain)
  }

  private fun pauseForTransport() {
    val pause = lastTransportPause?.let { minOf(it.multipliedBy(2), MAX_TRANSPORT_PAUSE) } ?: config.transportPause
    lastTransportPause = pause
    transportPausedUntil = clock.millis() + pause.toMillis()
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

  private fun countStreakEvent(domain: String) {
    streakCount++
    if (streakDomains.size < MIN_BREAKER_DOMAINS) streakDomains += domain
  }

  /** Trips the breaker when the streak reaches the threshold across enough domains. */
  private fun breakerTripped(): Boolean {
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
    private const val BATCH_SIZE = 10
    private const val MIN_BREAKER_DOMAINS = 3
    private val MAX_TRANSPORT_PAUSE: Duration = Duration.ofMinutes(30)
  }
}
