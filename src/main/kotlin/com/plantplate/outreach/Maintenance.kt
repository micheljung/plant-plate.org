package com.plantplate.outreach

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.slf4j.LoggerFactory
import java.time.Duration

/**
 * The reconciles that finish flows interrupted between their single statements. `module()` runs
 * [runOnce] with `startup = true` synchronously after `failInterrupted`; [run] repeats it every
 * `MAINTENANCE_INTERVAL_SECONDS` while the workers run. Logs and the `maintenance.rows{action}` metric
 * carry counts only.
 */
class Maintenance(
  private val requests: RequestRepository,
  private val outbox: OutboxRepository,
  private val registry: MeterRegistry,
) {
  /**
   * In this order: link and enqueue confirmed requests; adopt recipients written without a request
   * (while `RecipientRepository.submit` writes the recipient first); enqueue what adopt created; skip
   * queued restaurant mails of restaurants that have answered.
   */
  suspend fun runOnce(startup: Boolean) {
    count("reconcile_confirmed", requests.reconcileConfirmed(startup))
    count("adopt", requests.adoptOrphanRecipients())
    count("reconcile_confirmed", requests.reconcileConfirmed(startup))
    count("skip_answered", outbox.skipAnswered())
  }

  suspend fun run(interval: Duration) {
    while (true) {
      delay(interval.toMillis())
      try {
        runOnce(startup = false)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        log.error("maintenance run failed ({})", e.javaClass.name)
      }
    }
  }

  private fun count(action: String, rows: Long) {
    if (rows == 0L) return
    Counter.builder("maintenance.rows").tag("action", action).register(registry).increment(rows.toDouble())
    log.info("maintenance {}: {} row(s)", action, rows)
  }

  companion object {
    private val log = LoggerFactory.getLogger(Maintenance::class.java)
  }
}
