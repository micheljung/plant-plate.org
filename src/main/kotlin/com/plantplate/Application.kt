package com.plantplate

import com.plantplate.admin.NimbusOidcClient
import com.plantplate.admin.OidcClient
import com.plantplate.admin.configureAdmin
import com.plantplate.config.AppConfig
import com.plantplate.config.ConfigException
import com.plantplate.db.Database
import com.plantplate.discovery.DisabledPlaceSource
import com.plantplate.discovery.DisabledScraper
import com.plantplate.discovery.DisabledSuggestionSource
import com.plantplate.discovery.DiscoveryRepository
import com.plantplate.discovery.DiscoveryWorker
import com.plantplate.discovery.GlobalBudget
import com.plantplate.discovery.HttpWebsiteScraper
import com.plantplate.discovery.NameLookup
import com.plantplate.discovery.OverpassPlaceSource
import com.plantplate.discovery.PendingLookups
import com.plantplate.discovery.PlaceDetailsCache
import com.plantplate.discovery.PhotonSuggestionSource
import com.plantplate.discovery.PlaceSource
import com.plantplate.discovery.SafeHttp
import com.plantplate.discovery.Scraper
import com.plantplate.discovery.SuggestionSource
import com.plantplate.mail.DisabledMailer
import com.plantplate.mail.JakartaMailer
import com.plantplate.mail.Mailer
import com.plantplate.outreach.MailKind
import com.plantplate.outreach.Maintenance
import com.plantplate.outreach.OsmListingRepository
import com.plantplate.outreach.OutboxRepository
import com.plantplate.outreach.OutreachWorker
import com.plantplate.outreach.RecipientRepository
import com.plantplate.outreach.RequestRepository
import com.plantplate.outreach.SubmissionRepository
import com.plantplate.plugins.configureAdminReview
import com.plantplate.plugins.configureHealth
import com.plantplate.plugins.configureLegal
import com.plantplate.plugins.configureListings
import com.plantplate.plugins.configureMapCounts
import com.plantplate.plugins.configureLookup
import com.plantplate.plugins.configureMonitoring
import com.plantplate.plugins.configureOptOut
import com.plantplate.plugins.configureRateLimiting
import com.plantplate.plugins.configureReadReceipt
import com.plantplate.plugins.configureRequestConfirm
import com.plantplate.plugins.configureRouting
import com.plantplate.plugins.configureSuggest
import com.plantplate.plugins.configureTemplating
import com.plantplate.plugins.configureTips
import com.plantplate.plugins.configureUpload
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.micrometer.core.instrument.Gauge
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

private val log = LoggerFactory.getLogger("com.plantplate.Application")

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

/** SMTP is built when either flag is on: restaurant mails, or visitor confirm and notify mails. */
fun defaultMailer(config: AppConfig): Mailer =
  if (config.sendingEnabled || config.visitorMailEnabled) JakartaMailer(config.smtp, config.senderName) else DisabledMailer

/**
 * The outbound HTTP client, built in every configuration: the public name lookup needs it. Tests pass
 * `safeHttp = null` to `module()` so they never build one.
 */
fun defaultSafeHttp(config: AppConfig): SafeHttp = SafeHttp(SafeHttp.userAgent(config.publicBaseUrl))

/** One instance serves both the admin worker and the name lookup, so they share its Overpass lock. */
fun defaultPlaceSource(config: AppConfig, safeHttp: SafeHttp?): PlaceSource =
  safeHttp?.let { OverpassPlaceSource(it, config.overpassUrl, config.overpassApiKey?.value) } ?: DisabledPlaceSource

/** Photon, called by the server only; tests never build it (`safeHttp = null`). */
fun defaultSuggestionSource(config: AppConfig, safeHttp: SafeHttp?): SuggestionSource =
  safeHttp?.let { PhotonSuggestionSource(it, config.photonUrl) } ?: DisabledSuggestionSource

/** The admin discovery scraper (logs the host of a failed scrape); exists only with admin configured. */
fun defaultScraper(config: AppConfig, safeHttp: SafeHttp?): Scraper =
  safeHttp?.takeIf { config.admin != null }?.let { HttpWebsiteScraper(it, config.extraJunkDomains) } ?: DisabledScraper

/** The visitor name lookup's scraper: never logs a host. */
fun defaultLookupScraper(config: AppConfig, safeHttp: SafeHttp?): Scraper =
  safeHttp?.let { HttpWebsiteScraper(it, config.extraJunkDomains, logHost = false) } ?: DisabledScraper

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
  lookupScraper: Scraper = defaultLookupScraper(config, safeHttp),
  oidcClient: OidcClient? = defaultOidcClient(config),
  suggestionSource: SuggestionSource = defaultSuggestionSource(config, safeHttp),
) {
  val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
  configureMonitoring(registry)
  val repo = RecipientRepository(database, clock)
  val outbox = OutboxRepository(database, clock, config.restaurantMinInterval, config.restaurantDailyCap)
  // Always, before any worker launch: a row left `sending` by a crash is never resent.
  val interrupted = runBlocking { outbox.failInterrupted() }
  if (interrupted > 0) log.warn("marked {} interrupted send(s) as failed", interrupted)
  if (config.mailRedirectTo != null) log.warn("MAIL_REDIRECT_TO is set: every outgoing mail goes to the redirect address")
  // Always, right after: finish flows a stop interrupted between their statements. A failure here
  // (e.g. a broken disk) is logged and the app still starts, so /health can report it.
  val requests = RequestRepository(database, clock, config)
  val submissions = SubmissionRepository(database, clock, config.photoRetention)
  val maintenance = Maintenance(requests, outbox, registry, submissions)
  // The send queue per mail kind, read at scrape time; NaN once the database is closed.
  for (kind in MailKind.entries) {
    Gauge.builder("outbox.queued") { runCatching { outbox.queuedNow(kind).toDouble() }.getOrDefault(Double.NaN) }
      .tag("mail", kind.dbValue).register(registry)
    Gauge.builder("outbox.oldest_queued_seconds") { runCatching { outbox.oldestQueuedSecondsNow(kind).toDouble() }.getOrDefault(Double.NaN) }
      .tag("mail", kind.dbValue).register(registry)
  }
  // The review backlog and the stopped restaurants per reason (from mail_stopped), read at scrape time.
  Gauge.builder("submission.oldest_pending_seconds") { runCatching { submissions.oldestPendingSecondsNow().toDouble() }.getOrDefault(Double.NaN) }
    .register(registry)
  for (reason in listOf("approved", "opt_out", "old_promise")) {
    Gauge.builder("recipients.stopped") { runCatching { repo.stoppedNow(reason).toDouble() }.getOrDefault(Double.NaN) }
      .tag("reason", reason).register(registry)
  }
  try {
    runBlocking { maintenance.runOnce(startup = true) }
  } catch (e: Exception) {
    log.error("startup maintenance failed ({})", e.javaClass.name)
  }
  val discoveryRepo = DiscoveryRepository(database, clock)
  // Likewise: a search job left running by a stop is failed, never resumed.
  val interruptedJobs = runBlocking { discoveryRepo.failRunningJobs() }
  if (interruptedJobs > 0) log.warn("marked {} interrupted search job(s) as failed", interruptedJobs)
  configureRateLimiting(config)
  configureRouting(config.tilesBaseUrl)
  configureTemplating(repo, config.lookupTimeout, config.tilesBaseUrl)
  // The public name lookup, in every configuration; it shares placeSource (and its Overpass lock) with admin discovery.
  val pendingLookups = PendingLookups(clock)
  Gauge.builder("lookup.pending", pendingLookups) { it.size.toDouble() }.register(registry)
  val nameLookup = NameLookup(placeSource, lookupScraper, config, GlobalBudget(config.lookupGlobalPerHour, clock), PlaceDetailsCache(clock))
  configureLookup(config, repo, requests, nameLookup, pendingLookups, registry, OsmListingRepository(database, clock))
  configureRequestConfirm(config, requests, registry)
  configureUpload(config, submissions, outbox, registry)
  configureOptOut(config, repo, outbox, registry)
  val osmListings = OsmListingRepository(database, clock)
  configureListings(repo, osmListings)
  val invalidateMapCounts = configureMapCounts(config, repo, osmListings, clock)
  configureSuggest(config, suggestionSource, clock, registry)
  configureHealth(repo)
  configureLegal(
    config.readReceiptEnabled,
    adminEnabled = config.admin != null,
    confirmHours = config.confirmTtl.toHours(),
    notifyRetentionDays = config.notifyRetention.toDays(),
    tilesBaseUrl = config.tilesBaseUrl,
    photoRetentionDays = config.photoRetention.toDays(),
  )
  configureTips()
  configureReadReceipt(config, repo)
  val discoveryWorker = config.admin?.let { DiscoveryWorker(discoveryRepo, placeSource, scraper, config, osmListings, invalidateMapCounts) }
  configureAdmin(config, oidcClient, clock) {
    discoveryWorker?.let { configureAdminReview(config, repo, osmListings, requests, outbox, submissions, discoveryRepo, it, clock) }
  }
  val workerJob = if (startWorker) {
    val worker = OutreachWorker(outbox, mailer, config, clock, registry)
    // Deliberately not a child of the application job: Ktor's disposeAndJoin would otherwise wait
    // another 5 s for an abandoned send, beyond the SHUTDOWN_WAIT_SECONDS budget below.
    CoroutineScope(Dispatchers.Default).launch { worker.run() }
  } else {
    null
  }
  // Not children of the application job either, for the same reason.
  val maintenanceJob = if (startWorker) CoroutineScope(Dispatchers.Default).launch { maintenance.run(config.maintenanceInterval) } else null
  val discoveryJob = if (startWorker && discoveryWorker != null) {
    CoroutineScope(Dispatchers.Default).launch { discoveryWorker.run() }
  } else {
    null
  }
  // Netty has already stopped when ApplicationStopping fires. Ktor's shutdownTimeout does not bound
  // this handler, hence its own timeout, shared by all jobs so the total stays SHUTDOWN_WAIT_SECONDS.
  // Discovery is cancelled first, so its scrapes see the cancellation before cancelAll() fails their
  // sockets; the maintenance loop is cancelled with the worker. A send that outlives the wait is
  // abandoned: its markSent then hits the closed database and the row becomes failed/interrupted at
  // the next start (at-most-once). The HTTP client's
  // threads and connections are released last, once nothing waits on them.
  monitor.subscribe(ApplicationStopping) {
    discoveryJob?.cancel()
    safeHttp?.cancelAll()
    workerJob?.cancel()
    maintenanceJob?.cancel()
    val jobs = listOfNotNull(workerJob, maintenanceJob, discoveryJob)
    if (jobs.isNotEmpty()) {
      val joined = runBlocking { withTimeoutOrNull(config.shutdownWait.toMillis()) { jobs.joinAll() } }
      if (joined == null) {
        val active = listOfNotNull(
          "worker".takeIf { workerJob?.isActive == true },
          "maintenance".takeIf { maintenanceJob?.isActive == true },
          "discovery".takeIf { discoveryJob?.isActive == true },
        )
        log.error("{} did not stop within {} s; closing the database anyway", active.joinToString(" and "), config.shutdownWait.seconds)
      }
    }
    safeHttp?.shutdown()
    database.close()
  }
}
