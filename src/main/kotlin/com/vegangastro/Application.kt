package com.vegangastro

import com.vegangastro.admin.NimbusOidcClient
import com.vegangastro.admin.OidcClient
import com.vegangastro.admin.configureAdmin
import com.vegangastro.config.AppConfig
import com.vegangastro.config.ConfigException
import com.vegangastro.db.Database
import com.vegangastro.discovery.DisabledPlaceSource
import com.vegangastro.discovery.DisabledScraper
import com.vegangastro.discovery.DiscoveryRepository
import com.vegangastro.discovery.DiscoveryWorker
import com.vegangastro.discovery.HttpWebsiteScraper
import com.vegangastro.discovery.OverpassPlaceSource
import com.vegangastro.discovery.PlaceSource
import com.vegangastro.discovery.SafeHttp
import com.vegangastro.discovery.Scraper
import com.vegangastro.mail.DisabledMailer
import com.vegangastro.mail.JakartaMailer
import com.vegangastro.mail.Mailer
import com.vegangastro.outreach.OutreachWorker
import com.vegangastro.outreach.RecipientRepository
import com.vegangastro.plugins.configureAdminReview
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
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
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

/** The outbound HTTP client exists only with admin configured; without it nothing can reach the network. */
fun defaultSafeHttp(config: AppConfig): SafeHttp? = config.admin?.let { SafeHttp(SafeHttp.userAgent(config.publicBaseUrl)) }

fun defaultPlaceSource(config: AppConfig, safeHttp: SafeHttp?): PlaceSource =
  safeHttp?.let { OverpassPlaceSource(it, config.overpassUrl) } ?: DisabledPlaceSource

fun defaultScraper(config: AppConfig, safeHttp: SafeHttp?): Scraper =
  safeHttp?.let { HttpWebsiteScraper(it, config.extraJunkDomains) } ?: DisabledScraper

/** The OIDC client exists only with admin configured; it contacts the issuer at the first login. */
fun defaultOidcClient(config: AppConfig): OidcClient? = config.admin?.let { admin ->
  val http = SafeHttp.forIssuer(SafeHttp.userAgent(config.publicBaseUrl), admin.issuer.toHttpUrl(), admin.allowPrivateIssuer)
  NimbusOidcClient(admin, "${config.publicBaseUrl}/admin/callback", http)
}

fun Application.module(
  config: AppConfig,
  mailer: Mailer = defaultMailer(config),
  database: Database = Database.open(config.dbPath),
  clock: Clock = Clock.systemUTC(),
  startWorker: Boolean = true,
  safeHttp: SafeHttp? = defaultSafeHttp(config),
  placeSource: PlaceSource = defaultPlaceSource(config, safeHttp),
  scraper: Scraper = defaultScraper(config, safeHttp),
  oidcClient: OidcClient? = defaultOidcClient(config),
) {
  val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
  configureMonitoring(registry)
  val repo = RecipientRepository(database, clock, config.dailyQueueCap)
  // Always, before any worker launch: a row left `sending` by a crash is never resent.
  val interrupted = runBlocking { repo.failInterrupted() }
  if (interrupted > 0) log.warn("marked {} interrupted send(s) as failed", interrupted)
  val discoveryRepo = DiscoveryRepository(database, clock)
  // Likewise: a search job left running by a stop is failed, never resumed.
  val interruptedJobs = runBlocking { discoveryRepo.failRunningJobs() }
  if (interruptedJobs > 0) log.warn("marked {} interrupted search job(s) as failed", interruptedJobs)
  configureRateLimiting(config)
  configureRouting()
  configureTemplating(config, repo)
  configureHealth(repo)
  configureLegal(config.readReceiptEnabled, adminEnabled = config.admin != null)
  configureTips()
  configureReadReceipt(config, repo)
  val discoveryWorker = config.admin?.let { DiscoveryWorker(discoveryRepo, placeSource, scraper, config) }
  configureAdmin(config, oidcClient, clock) {
    discoveryWorker?.let { configureAdminReview(config, repo, discoveryRepo, it, clock) }
  }
  val workerJob = if (startWorker) {
    val worker = OutreachWorker(repo, mailer, config, clock, registry)
    // Deliberately not a child of the application job: Ktor's disposeAndJoin would otherwise wait
    // another 5 s for an abandoned send, beyond the SHUTDOWN_WAIT_SECONDS budget below.
    CoroutineScope(Dispatchers.Default).launch { worker.run() }
  } else {
    null
  }
  // Not a child of the application job either, for the same reason.
  val discoveryJob = if (startWorker && discoveryWorker != null) {
    CoroutineScope(Dispatchers.Default).launch { discoveryWorker.run() }
  } else {
    null
  }
  // Netty has already stopped when ApplicationStopping fires. Ktor's shutdownTimeout does not bound
  // this handler, hence its own timeout, shared by both workers so the total stays SHUTDOWN_WAIT_SECONDS.
  // Discovery is cancelled first, so its scrapes see the cancellation before cancelAll() fails their
  // sockets. A send that outlives the wait is abandoned: its markSent then hits the closed database
  // and the row becomes failed/interrupted at the next start (at-most-once). The HTTP client's
  // threads and connections are released last, once nothing waits on them.
  monitor.subscribe(ApplicationStopping) {
    discoveryJob?.cancel()
    safeHttp?.cancelAll()
    workerJob?.cancel()
    val jobs = listOfNotNull(workerJob, discoveryJob)
    if (jobs.isNotEmpty()) {
      val joined = runBlocking { withTimeoutOrNull(config.shutdownWait.toMillis()) { jobs.joinAll() } }
      if (joined == null) {
        val active = listOfNotNull("worker".takeIf { workerJob?.isActive == true }, "discovery".takeIf { discoveryJob?.isActive == true })
        log.error("{} did not stop within {} s; closing the database anyway", active.joinToString(" and "), config.shutdownWait.seconds)
      }
    }
    safeHttp?.shutdown()
    database.close()
  }
}
