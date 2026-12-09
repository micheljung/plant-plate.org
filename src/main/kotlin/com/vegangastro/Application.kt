package com.vegangastro

import com.vegangastro.config.AppConfig
import com.vegangastro.config.ConfigException
import com.vegangastro.db.Database
import com.vegangastro.mail.DisabledMailer
import com.vegangastro.mail.JakartaMailer
import com.vegangastro.mail.Mailer
import com.vegangastro.outreach.OutreachWorker
import com.vegangastro.outreach.RecipientRepository
import com.vegangastro.plugins.configureHealth
import com.vegangastro.plugins.configureLegal
import com.vegangastro.plugins.configureMonitoring
import com.vegangastro.plugins.configureRateLimiting
import com.vegangastro.plugins.configureReadReceipt
import com.vegangastro.plugins.configureRouting
import com.vegangastro.plugins.configureTemplating
import com.vegangastro.plugins.configureTips
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.time.Clock
import kotlin.system.exitProcess

private val log = LoggerFactory.getLogger("com.vegangastro.Application")

fun main() {
  val config = try {
    AppConfig.fromEnv()
  } catch (e: ConfigException) {
    log.error(e.message)
    exitProcess(1)
  }
  embeddedServer(Netty, configure = {
    connector {
      port = config.port
      host = "0.0.0.0"
    }
    shutdownGracePeriod = 5_000
    shutdownTimeout = 10_000
  }) { module(config) }.start(wait = true)
}

fun defaultMailer(config: AppConfig): Mailer =
  if (config.sendingEnabled) JakartaMailer(config.smtp, config.senderName) else DisabledMailer

fun Application.module(
  config: AppConfig,
  mailer: Mailer = defaultMailer(config),
  database: Database = Database.open(config.dbPath),
  clock: Clock = Clock.systemUTC(),
  startWorker: Boolean = true,
) {
  val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
  configureMonitoring(registry)
  val repo = RecipientRepository(database, clock, config.dailyQueueCap)
  // Always, before any worker launch: a row left `sending` by a crash is never resent.
  val interrupted = runBlocking { repo.failInterrupted() }
  if (interrupted > 0) log.warn("marked {} interrupted send(s) as failed", interrupted)
  configureRateLimiting(config)
  configureRouting()
  configureTemplating(config, repo)
  configureHealth(repo)
  configureLegal(config.readReceiptEnabled)
  configureTips()
  configureReadReceipt(config, repo)
  val workerJob = if (startWorker) {
    val worker = OutreachWorker(repo, mailer, config, clock, registry)
    // Deliberately not a child of the application job: Ktor's disposeAndJoin would otherwise wait
    // another 5 s for an abandoned send, beyond the SHUTDOWN_WAIT_SECONDS budget below.
    CoroutineScope(Dispatchers.Default).launch { worker.run() }
  } else {
    null
  }
  // Netty has already stopped when ApplicationStopping fires. Ktor's shutdownTimeout does not bound
  // this handler, hence its own timeout. A send that outlives it is abandoned: its markSent then hits
  // the closed database and the row becomes failed/interrupted at the next start (at-most-once).
  monitor.subscribe(ApplicationStopping) {
    if (workerJob != null) {
      val joined = runBlocking { withTimeoutOrNull(config.shutdownWait.toMillis()) { workerJob.cancelAndJoin() } }
      if (joined == null) log.error("worker did not stop within {} s; closing the database anyway", config.shutdownWait.seconds)
    }
    database.close()
  }
}
