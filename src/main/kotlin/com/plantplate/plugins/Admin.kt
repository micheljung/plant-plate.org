package com.plantplate.plugins

import com.plantplate.admin.AdminSession
import com.plantplate.admin.adminForm
import com.plantplate.admin.adminNav
import com.plantplate.admin.adminPostForm
import com.plantplate.admin.adminSession
import com.plantplate.config.AppConfig
import com.plantplate.db.Candidate
import com.plantplate.db.Import_job
import com.plantplate.db.ListByJob
import com.plantplate.db.Search_job
import com.plantplate.discovery.Country
import com.plantplate.discovery.DiscoveryRepository
import com.plantplate.discovery.DiscoveryWorker
import com.plantplate.discovery.PlaceName
import com.plantplate.discovery.ReviewHeuristic
import com.plantplate.i18n.UiLang
import com.plantplate.i18n.uiLang
import com.plantplate.outreach.AddressCheck
import com.plantplate.outreach.EmailAddress
import com.plantplate.outreach.Listable
import com.plantplate.outreach.MailKind
import com.plantplate.outreach.OsmAdminRow
import com.plantplate.outreach.OsmListingRepository
import com.plantplate.outreach.OutboxRepository
import com.plantplate.outreach.PendingSubmission
import com.plantplate.outreach.RecipientRepository
import com.plantplate.outreach.SubmissionRepository
import com.plantplate.outreach.QueueResult
import com.plantplate.outreach.RequestRepository
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.html.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.html.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

private const val JOB_LIST_LIMIT = 50
private const val SUBMISSION_LIST_LIMIT = 50
private const val MAX_LISTING_QUERY = 100
private const val REFRESH_SECONDS = 5
private const val OSM_COPYRIGHT_URL = "https://www.openstreetmap.org/copyright"
private val mailLanguages = setOf("de", "en")
private val whenFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC)

/**
 * The admin review pages, registered inside the admin area (the guard in `configureAdmin` has
 * checked the session and, for POSTs, the origin and CSRF token):
 * - `GET /admin`: today's remaining admin slots, the opened-mail count (only with
 *   `READ_RECEIPT_ENABLED`), the search form and the job list;
 * - `POST /admin/jobs`: queues a search and nudges the discovery worker;
 * - `GET /admin/jobs/{id}`: progress (meta refresh while queued or running) and the candidates,
 *   split into "looks safe" and "needs review" by [ReviewHeuristic];
 * - `POST /admin/candidates/{id}/approve|ignore|edit` and `POST /admin/jobs/{id}/approve-safe`;
 * - `POST /admin/submissions/{id}/approve|reject`: one conditional statement each, 409 unless pending in
 *   the revision the form showed (field `revision`; a replacement in between changes it), and for an
 *   approval unless a proof is left (a menu URL or an unexpired photo; the card then offers no Approve);
 * - `GET /admin/submissions/{id}/photo?rev=`: the stored menu photo of a pending submission (`image/jpeg`,
 *   inline, never cached), 404 once decided, expired or replaced;
 * - `POST /admin/osm-import`: queues an OSM import (one at a time) and nudges the worker; the dashboard shows
 *   the last run (status, counts, failure kind, times; no ref or name);
 * - `GET /admin/listings?q=`: named, not delisted businesses (recipient domain only, never the full
 *   address) and OSM-imported places (tag "OSM", no domain), each with a delist form;
 *   `POST /admin/listings/{id}/delist` removes an owner row from both public lists (and from the OSM
 *   section if it has a ref), `POST /admin/listings/osm/delist` (field `id` = the ref) an imported one.
 *   None of these routes logs anything (no `q`, no row field).
 *
 * Approval is [RequestRepository.createAdmin]: an `admin` request under the admin cap
 * `DAILY_QUEUE_CAP - ADMIN_QUEUE_RESERVE` (requests confirmed today), refused for a restaurant that is
 * already known (a recipient or a confirmed request), then its recipient and restaurant mail.
 * The candidate status is written in a second statement and is informational: after a crash in
 * between, approving again yields "already contacted". Scraped and OSM text is rendered only through
 * kotlinx.html escaping; candidate websites are linked only as http(s) URLs.
 */
fun Route.configureAdminReview(
  config: AppConfig,
  recipients: RecipientRepository,
  osm: OsmListingRepository,
  requests: RequestRepository,
  outbox: OutboxRepository,
  submissions: SubmissionRepository,
  discovery: DiscoveryRepository,
  worker: DiscoveryWorker,
  clock: Clock,
) {
  val adminCap = config.dailyQueueCap - config.adminQueueReserve

  suspend fun room(): Room {
    val confirmed = requests.countConfirmedSince(RecipientRepository.utcDayStart(clock.millis()))
    return Room((adminCap - confirmed).coerceAtLeast(0).toInt(), config.dailyQueueCap, config.adminQueueReserve)
  }

  /** Queues [address]; on success or a duplicate the candidate's status follows (second statement). */
  suspend fun approve(candidate: Candidate, address: String): QueueResult {
    val result = requests.createAdmin(address, candidate.language)
    when (result) {
      QueueResult.Queued -> discovery.setStatus(candidate.id, "approved")
      QueueResult.AlreadyContacted -> discovery.setStatus(candidate.id, "duplicate")
      QueueResult.QueueCapReached -> Unit
    }
    return result
  }

  get {
    val ui = call.uiLang()
    val jobs = discovery.listJobs(JOB_LIST_LIMIT)
    val room = room()
    val opened = if (config.readReceiptEnabled) recipients.countOpened() else null
    val pending = submissions.listPending(SUBMISSION_LIST_LIMIT)
    val queue = QueueStats(
      queued = MailKind.entries.associateWith { outbox.countQueued(it) },
      unconfirmed = requests.countUnconfirmed(),
      oldestRestaurantSeconds = outbox.oldestQueuedSeconds(MailKind.Restaurant),
    )
    val lastImport = discovery.lastImport()
    call.respondHtml { dashboardPage(ui, call.adminSession, room, jobs, opened, pending, queue, lastImport) }
  }

  route("/submissions/{id}") {
    get("/photo") {
      val ui = call.uiLang()
      val id = call.parameters["id"]?.toLongOrNull()
      val revision = call.request.queryParameters["rev"]?.let { it.toLongOrNull() ?: -1L }
      val photo = id?.let { submissions.pendingPhoto(it, revision) }
        ?: return@get call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(ui, call.adminSession) }
      call.response.headers.append(HttpHeaders.ContentDisposition, "inline")
      call.respondBytes(photo, ContentType.Image.JPEG)
    }
    for ((action, decide) in listOf<Pair<String, suspend (Long, Long) -> Boolean>>("approve" to submissions::approve, "reject" to submissions::reject)) {
      post("/$action") {
        val ui = call.uiLang()
        val id = call.parameters["id"]?.toLongOrNull()
          ?: return@post call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(ui, call.adminSession) }
        // One conditional UPDATE in the revision the admin saw: false for an unknown, already decided or
        // meanwhile replaced submission (a missing revision matches none).
        val revision = call.adminForm["revision"]?.toLongOrNull() ?: -1L
        if (!decide(id, revision)) {
          return@post call.respondHtml(HttpStatusCode.Conflict) { submissionNotPendingPage(ui, call.adminSession) }
        }
        // An approval lists the restaurant and stops its mail: skip its queued restaurant mails and queue
        // the notify mails of its consenting visitors (both idempotent; Maintenance repeats them after a crash).
        if (action == "approve") {
          outbox.skipStopped()
          requests.enqueueNotifications()
        }
        call.seeOther(ui, "/admin")
      }
    }
  }

  get("/listings") {
    val ui = call.uiLang()
    val q = call.request.queryParameters["q"]?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_LISTING_QUERY }
    val rows = recipients.listable(q)
    val osmRows = osm.listAdmin(q)
    call.respondHtml { listingsPage(ui, call.adminSession, q, rows, osmRows) }
  }

  post("/listings/osm/delist") {
    val ui = call.uiLang()
    val ref = call.adminForm["id"]?.takeIf { it.isNotBlank() }
      ?: return@post call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(ui, call.adminSession) }
    // Idempotent: an unknown or already delisted ref changes nothing.
    osm.delist(ref)
    call.seeOther(ui, "/admin/listings")
  }

  post("/osm-import") {
    val ui = call.uiLang()
    // Null: an import is already queued or running; either way one runs.
    discovery.enqueueImport()
    worker.nudge()
    call.seeOther(ui, "/admin")
  }

  post("/listings/{id}/delist") {
    val ui = call.uiLang()
    val id = call.parameters["id"]?.toLongOrNull()
      ?: return@post call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(ui, call.adminSession) }
    // Idempotent: an already delisted or unknown row changes nothing.
    recipients.delist(id)
    // Queued notify mails of a delisted restaurant are skipped at once (the claim re-checks it too).
    requests.skipNotifyDelisted()
    call.seeOther(ui, "/admin/listings")
  }

  post("/jobs") {
    val ui = call.uiLang()
    val form = call.adminForm
    val country = Country.fromIso(form["country"])
      ?: return@post call.respondHtml(HttpStatusCode.BadRequest) { invalidSearchPage(ui, call.adminSession, ui.t(de = "Land", en = "Country")) }
    val city = PlaceName.normalize(form["city"])
      ?: return@post call.respondHtml(HttpStatusCode.BadRequest) { invalidSearchPage(ui, call.adminSession, ui.t(de = "Ort", en = "City")) }
    val rawRegion = form["region"]?.takeIf { it.isNotBlank() }
    val region = rawRegion?.let {
      PlaceName.normalize(it) ?: return@post call.respondHtml(HttpStatusCode.BadRequest) { invalidSearchPage(ui, call.adminSession, "Region") }
    }
    val id = discovery.insertJob(country, city, region)
    worker.nudge()
    call.seeOther(ui, "/admin/jobs/$id")
  }

  get("/jobs/{id}") {
    val ui = call.uiLang()
    val job = call.parameters["id"]?.toLongOrNull()?.let { discovery.findJob(it) }
      ?: return@get call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(ui, call.adminSession) }
    val candidates = discovery.listByJob(job.id)
    val room = room()
    call.respondHtml { jobPage(ui, call.adminSession, room, job, candidates) }
  }

  post("/jobs/{id}/approve-safe") {
    val ui = call.uiLang()
    val job = call.parameters["id"]?.toLongOrNull()?.let { discovery.findJob(it) }
      ?: return@post call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(ui, call.adminSession) }
    // Only the ids rendered on the page, each re-checked: same job, safe, pending, with an address.
    val ids = call.adminForm.getAll("id").orEmpty().mapNotNull { it.toLongOrNull() }.distinct()
    val counts = BulkCounts()
    var capReached = false
    for (id in ids) {
      val candidate = discovery.findCandidate(id)
      val address = candidate?.address
      if (candidate == null || candidate.job_id != job.id || candidate.looks_safe != 1L || candidate.status != "pending" || address == null) {
        counts.notEligible++
      } else if (capReached) {
        counts.skipped++
      } else {
        when (approve(candidate, address)) {
          QueueResult.Queued -> counts.approved++
          QueueResult.AlreadyContacted -> counts.duplicate++
          QueueResult.QueueCapReached -> {
            capReached = true
            counts.skipped++
          }
        }
      }
    }
    val room = room()
    call.respondHtml { bulkResultPage(ui, call.adminSession, room, job, counts) }
  }

  route("/candidates/{id}") {
    post("/approve") {
      val ui = call.uiLang()
      val candidate = call.parameters["id"]?.toLongOrNull()?.let { discovery.findCandidate(it) }
        ?: return@post call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(ui, call.adminSession) }
      val address = candidate.address
        ?: return@post call.respondHtml(HttpStatusCode.BadRequest) { noAddressPage(ui, call.adminSession, candidate.job_id) }
      // An ignored candidate stays ignored; any other status goes to the registry, which decides.
      val result = if (candidate.status == "ignored") null else approve(candidate, address)
      val room = room()
      val status = if (result == null) HttpStatusCode.Conflict else HttpStatusCode.OK
      call.respondHtml(status) { approveResultPage(ui, call.adminSession, room, candidate, result) }
    }

    post("/ignore") {
      val ui = call.uiLang()
      val candidate = call.parameters["id"]?.toLongOrNull()?.let { discovery.findCandidate(it) }
        ?: return@post call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(ui, call.adminSession) }
      if (!discovery.setStatus(candidate.id, "ignored")) {
        return@post call.respondHtml(HttpStatusCode.Conflict) { notPendingPage(ui, call.adminSession, candidate.job_id) }
      }
      call.seeOther(ui, "/admin/jobs/${candidate.job_id}")
    }

    post("/edit") {
      val ui = call.uiLang()
      val candidate = call.parameters["id"]?.toLongOrNull()?.let { discovery.findCandidate(it) }
        ?: return@post call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(ui, call.adminSession) }
      val form = call.adminForm
      val check = EmailAddress.normalize(form["address"], config.extraJunkDomains)
      val language = form["language"]?.takeIf { it in mailLanguages }
      if (check !is AddressCheck.Valid || language == null) {
        return@post call.respondHtml(HttpStatusCode.BadRequest) { invalidEditPage(ui, call.adminSession, candidate.job_id) }
      }
      val looksSafe = ReviewHeuristic.looksSafe(check.address, candidate.website)
      if (!discovery.editCandidate(candidate.id, check.address, language, looksSafe)) {
        return@post call.respondHtml(HttpStatusCode.Conflict) { notPendingPage(ui, call.adminSession, candidate.job_id) }
      }
      call.seeOther(ui, "/admin/jobs/${candidate.job_id}")
    }
  }
}

/** POST-redirect-GET: the browser fetches [path] with GET (with `?lang=` when chosen explicitly). */
private suspend fun ApplicationCall.seeOther(ui: UiLang, path: String) {
  response.header(HttpHeaders.Location, ui.href(path))
  respond(HttpStatusCode.SeeOther)
}

/** Send-queue aggregates for the dashboard: queued mails per kind, open intake, oldest queued restaurant mail. */
private class QueueStats(val queued: Map<MailKind, Long>, val unconfirmed: Long, val oldestRestaurantSeconds: Long)

/** Today's admin slots: [left] more approvals can be queued under `DAILY_QUEUE_CAP - ADMIN_QUEUE_RESERVE`. */
private class Room(val left: Int, val cap: Int, val reserve: Int)

private class BulkCounts {
  var approved = 0
  var duplicate = 0
  var notEligible = 0
  var skipped = 0
}

private fun FlowContent.roomLine(ui: UiLang, room: Room) {
  div(classes = "alert alert-info") {
    id = "room"
    p(classes = "mb-2") {
      strong { +ui.t(de = "Heute noch ${room.left} Freigaben möglich", en = "${room.left} approvals left today") }
      +ui.t(
        de = " (Tageslimit ${room.cap}, davon für Besucher reserviert ${room.reserve}). " +
          "Freigaben und Besucher-Einreichungen belegen dieselben Plätze.",
        en = " (daily limit ${room.cap}, reserved for visitors ${room.reserve}). " +
          "Approvals and visitor submissions use the same slots.",
      )
    }
    val total = room.cap - room.reserve
    if (total > 0) {
      progress(classes = "vg-progress") {
        attributes["max"] = total.toString()
        attributes["value"] = (total - room.left).coerceIn(0, total).toString()
        attributes["aria-label"] = ui.t(de = "Heute belegte Plätze", en = "Slots used today")
      }
    }
  }
}

/** A UTC date and time, machine-readable in `datetime`; the same format everywhere in the admin area. */
private fun FlowOrPhrasingContent.whenText(millis: Long) {
  val instant = Instant.ofEpochMilli(millis)
  time {
    dateTime = instant.toString()
    +whenFormat.format(instant)
  }
}

private fun FlowContent.statCard(label: String, valueId: String, value: String) {
  div(classes = "col-6 col-md-3") {
    div(classes = "card h-100 shadow-sm") {
      div(classes = "card-body py-2") {
        div(classes = "small text-body-secondary") { +label }
        div(classes = "fs-3 fw-semibold") {
          id = valueId
          +value
        }
      }
    }
  }
}

/** ODbL attribution, required wherever OSM data is shown. */
private fun FlowContent.osmAttribution(ui: UiLang) {
  p {
    +ui.t(de = "Daten von OpenStreetMap-Mitwirkenden (", en = "Data by OpenStreetMap contributors (")
    a(href = OSM_COPYRIGHT_URL) {
      rel = "noopener noreferrer"
      +"ODbL"
    }
    +")"
  }
}

private fun FlowContent.backToJob(ui: UiLang, jobId: Long) {
  p {
    a(href = ui.href("/admin/jobs/$jobId"), classes = "btn btn-outline-secondary") {
      +ui.t(de = "Zurück zur Suche", en = "Back to the search")
    }
  }
}

private fun FlowContent.backToDashboard(ui: UiLang) {
  p {
    a(href = ui.href("/admin"), classes = "btn btn-outline-secondary") {
      +ui.t(de = "Zurück zum Admin-Bereich", en = "Back to the admin area")
    }
  }
}

private fun jobStatusBadge(status: String): String = when (status) {
  "queued" -> "text-bg-secondary"
  "running" -> "text-bg-primary"
  "done" -> "text-bg-success"
  "failed" -> "text-bg-danger"
  else -> "text-bg-light"
}

private fun candidateStatusBadge(status: String): String = when (status) {
  "pending" -> "text-bg-secondary"
  "approved" -> "text-bg-success"
  "duplicate" -> "text-bg-warning"
  else -> "text-bg-light"
}

private fun jobStatusText(ui: UiLang, status: String): String = when (status) {
  "queued" -> ui.t(de = "Wartet", en = "Queued")
  "running" -> ui.t(de = "Läuft", en = "Running")
  "done" -> ui.t(de = "Fertig", en = "Done")
  "failed" -> ui.t(de = "Fehlgeschlagen", en = "Failed")
  else -> status
}

private fun alreadyContactedText(ui: UiLang) = ui.t(de = "Bereits kontaktiert oder vorgemerkt", en = "Already contacted or queued")

private fun candidateStatusText(ui: UiLang, status: String): String = when (status) {
  "pending" -> ui.t(de = "Offen", en = "Pending")
  "approved" -> ui.t(de = "Freigegeben", en = "Approved")
  "duplicate" -> alreadyContactedText(ui)
  "ignored" -> ui.t(de = "Ignoriert", en = "Ignored")
  else -> status
}

private fun isActive(job: Search_job): Boolean = job.status == "queued" || job.status == "running"

/** [opened] is the read-receipt count, null (not shown) when `READ_RECEIPT_ENABLED` is off. */
private fun HTML.dashboardPage(
  ui: UiLang,
  session: AdminSession,
  room: Room,
  jobs: List<Search_job>,
  opened: Long?,
  pending: List<PendingSubmission>,
  queue: QueueStats,
  lastImport: Import_job?,
) =
  adminPage("Admin", ui, navEnd = { adminNav(session, ui) }) {
    h1(classes = "h2 mb-3") { +"Admin" }
    roomLine(ui, room)
    div(classes = "row g-3 mb-4") {
      statCard(ui.t(de = "Aktive Suchen", en = "Active searches"), "active-count", jobs.count { isActive(it) }.toString())
      if (opened != null) {
        statCard(ui.t(de = "Geöffnete Mails", en = "Opened mails"), "opened-count", opened.toString())
      }
      statCard(ui.t(de = "Wartende Betriebs-Mails", en = "Queued business mails"), "queued-restaurant-count", queue.queued[MailKind.Restaurant].toString())
      statCard(ui.t(de = "Wartende Bestätigungs-Mails", en = "Queued confirm mails"), "queued-confirm-count", queue.queued[MailKind.Confirm].toString())
      statCard(ui.t(de = "Wartende Benachrichtigungen", en = "Queued notifications"), "queued-notify-count", queue.queued[MailKind.Notify].toString())
      statCard(ui.t(de = "Unbestätigte Anfragen", en = "Unconfirmed requests"), "unconfirmed-count", queue.unconfirmed.toString())
      statCard(
        ui.t(de = "Älteste wartende Betriebs-Mail (h)", en = "Oldest queued business mail (h)"),
        "oldest-queued-hours",
        (queue.oldestRestaurantSeconds / 3600).toString(),
      )
    }
    submissionsCard(ui, session, pending)
    osmImportCard(ui, session, lastImport)
    div(classes = "card shadow-sm mb-4") {
      div(classes = "card-body") {
        h2(classes = "h5 card-title") { +ui.t(de = "Neue Suche", en = "New search") }
        adminPostForm(ui.href("/admin/jobs"), session) {
          div(classes = "row g-3 align-items-end") {
            div(classes = "col-12 col-md-2") {
              label(classes = "form-label") {
                htmlFor = "search-country"
                +ui.t(de = "Land", en = "Country")
              }
              select(classes = "form-select") {
                id = "search-country"
                name = "country"
                Country.entries.forEach { option { value = it.iso; +it.iso } }
              }
            }
            div(classes = "col-12 col-md") {
              label(classes = "form-label") {
                htmlFor = "search-city"
                +ui.t(de = "Ort", en = "City")
              }
              input(InputType.text, name = "city", classes = "form-control") {
                id = "search-city"
                required = true
                maxLength = "80"
                attributes["autocomplete"] = "off"
              }
            }
            div(classes = "col-12 col-md") {
              label(classes = "form-label") {
                htmlFor = "search-region"
                +ui.t(de = "Region (optional)", en = "Region (optional)")
              }
              input(InputType.text, name = "region", classes = "form-control") {
                id = "search-region"
                maxLength = "80"
                attributes["autocomplete"] = "off"
                attributes["aria-describedby"] = "search-region-help"
              }
            }
            div(classes = "col-12 col-md-auto") {
              button(type = ButtonType.submit, classes = "btn btn-primary w-100") { +ui.t(de = "Suchen", en = "Search") }
            }
          }
          div(classes = "form-text") {
            id = "search-region-help"
            +ui.t(de = "Region: Kanton oder Bundesland.", en = "Region: canton or German state.")
          }
        }
      }
    }
    h2(classes = "h4 mb-3") { +ui.t(de = "Suchen", en = "Searches") }
    if (jobs.isEmpty()) {
      div(classes = "card card-body text-center text-body-secondary mb-4") {
        +ui.t(de = "Noch keine Suche.", en = "No search yet.")
      }
    } else {
      p(classes = "small text-body-secondary") { +ui.t(de = "Neu laden für den aktuellen Stand. Zeiten in UTC.", en = "Reload for the current state. Times are UTC.") }
      div(classes = "table-responsive") {
        table(classes = "table table-sm table-striped table-hover align-middle") {
          thead {
            tr {
              th(classes = "text-nowrap") { +"#" }
              th(classes = "text-nowrap") { +ui.t(de = "Gestartet", en = "Started") }
              th(classes = "text-nowrap") { +ui.t(de = "Land", en = "Country") }
              th(classes = "text-nowrap") { +ui.t(de = "Ort", en = "City") }
              th(classes = "text-nowrap") { +"Region" }
              th(classes = "text-nowrap") { +"Status" }
              th(classes = "text-nowrap") { +ui.t(de = "Gefunden", en = "Found") }
              th(classes = "text-nowrap") { +ui.t(de = "Durchsucht", en = "Scraped") }
              th(classes = "text-nowrap") { +ui.t(de = "Meldung", en = "Message") }
            }
          }
          tbody {
            for (job in jobs) {
              tr {
                td { +job.id.toString() }
                td(classes = "text-nowrap") { whenText(job.created_at) }
                td { +job.country }
                td { a(href = ui.href("/admin/jobs/${job.id}")) { +job.city } }
                td { +(job.region ?: "") }
                td { span(classes = "badge ${jobStatusBadge(job.status)}") { +jobStatusText(ui, job.status) } }
                td { +job.places_found.toString() }
                td { +job.scraped.toString() }
                td(classes = "text-break") { +(job.message ?: "") }
              }
            }
          }
        }
      }
    }
    osmAttribution(ui)
  }

private fun importStatusText(ui: UiLang, status: String): String = when (status) {
  "queued" -> ui.t(de = "Wartet", en = "Queued")
  "running" -> ui.t(de = "Läuft", en = "Running")
  "done" -> ui.t(de = "Fertig", en = "Done")
  "failed" -> ui.t(de = "Fehlgeschlagen", en = "Failed")
  else -> status
}

/** The OSM import: a start button and the last run (status, counts, failure kind, times in UTC). */
private fun FlowContent.osmImportCard(ui: UiLang, session: AdminSession, last: Import_job?) {
  div(classes = "card shadow-sm mb-4") {
    id = "osm-import"
    div(classes = "card-body") {
      div(classes = "d-flex flex-wrap justify-content-between align-items-center gap-2 mb-2") {
        h2(classes = "h5 card-title mb-0") { +ui.t(de = "OSM-Import", en = "OSM import") }
        adminPostForm(ui.href("/admin/osm-import"), session) {
          button(type = ButtonType.submit, classes = "btn btn-sm btn-outline-primary") { +ui.t(de = "Import starten", en = "Start import") }
        }
      }
      p(classes = "small text-body-secondary") {
        +ui.t(
          de = "Hält die gemeinsame Overpass-Sperre je Land bis zu 80 s; Auswahlen antworten währenddessen mit 503. Am besten außerhalb der Stoßzeiten starten. Zeiten in UTC.",
          en = "Holds the shared Overpass lock for up to 80 s per country, so picks answer 503 meanwhile. Best started off-peak. Times are UTC.",
        )
      }
      if (last == null) {
        p(classes = "text-body-secondary mb-0") { +ui.t(de = "Noch kein Import.", en = "No import yet.") }
        return@div
      }
      dl(classes = "row mb-0 small") {
        id = "osm-import-last"
        dt(classes = "col-sm-3") { +"Status" }
        dd(classes = "col-sm-9") {
          span(classes = "badge ${jobStatusBadge(last.status)}") { +importStatusText(ui, last.status) }
          last.failure_kind?.let { +" "; code { +it } }
        }
        dt(classes = "col-sm-3") { +ui.t(de = "Gesehen CH / DE", en = "Seen CH / DE") }
        dd(classes = "col-sm-9") { +"${last.ch_seen} / ${last.de_seen}" }
        dt(classes = "col-sm-3") { +ui.t(de = "Neu / aktualisiert / ausgeblendet", en = "Added / updated / hidden") }
        dd(classes = "col-sm-9") { +"${last.added} / ${last.updated} / ${last.stale}" }
        dt(classes = "col-sm-3") { +ui.t(de = "Zeiten", en = "Times") }
        dd(classes = "col-sm-9") {
          whenText(last.created_at)
          last.started_at?.let { +" → "; whenText(it) }
          last.finished_at?.let { +" → "; whenText(it) }
        }
      }
    }
  }
}

private fun FlowContent.submissionsCard(ui: UiLang, session: AdminSession, pending: List<PendingSubmission>) {
  div(classes = "card shadow-sm mb-4") {
    id = "submissions"
    div(classes = "card-body") {
      div(classes = "d-flex flex-wrap justify-content-between align-items-center gap-2 mb-2") {
        h2(classes = "h5 card-title mb-0") { +ui.t(de = "Einreichungen (${pending.size})", en = "Submissions (${pending.size})") }
        a(href = ui.href("/admin/listings"), classes = "btn btn-sm btn-outline-secondary") { +ui.t(de = "Einträge verwalten", en = "Manage listings") }
      }
      if (pending.isEmpty()) {
        p(classes = "text-body-secondary mb-0") { +ui.t(de = "Keine offenen Einreichungen.", en = "No pending submissions.") }
        return@div
      }
      p(classes = "small text-body-secondary") { +ui.t(de = "Zeiten in UTC.", en = "Times are UTC.") }
      div(classes = "table-responsive") {
        table(classes = "table table-sm table-striped align-middle mb-0") {
          thead {
            tr {
              th { +"Name" }
              th { +ui.t(de = "Ort", en = "City") }
              th { +"Website" }
              th { +ui.t(de = "Speisekarte", en = "Menu") }
              th { +ui.t(de = "Foto", en = "Photo") }
              th { +ui.t(de = "Notiz", en = "Note") }
              th(classes = "text-nowrap") { +ui.t(de = "Versendet", en = "Sent") }
              th { +ui.t(de = "Aktionen", en = "Actions") }
            }
          }
          tbody {
            for (s in pending) {
              tr {
                id = "submission-${s.id}"
                td(classes = "fw-semibold") { +(s.name ?: "–") }
                td { +(s.city ?: "–") }
                td(classes = "text-break") { websiteLink(s.website) }
                td(classes = "text-break") { websiteLink(s.menuUrl) }
                td {
                  if (s.hasPhoto) {
                    a(href = ui.href("/admin/submissions/${s.id}/photo?rev=${s.revision}")) {
                      target = "_blank"
                      rel = "noopener noreferrer"
                      +ui.t(de = "Foto ansehen", en = "View photo")
                    }
                  } else {
                    +"–"
                  }
                }
                td(classes = "text-break") {
                  val lines = s.note?.lines().orEmpty()
                  if (lines.isEmpty()) +"–"
                  lines.forEachIndexed { index, line ->
                    if (index > 0) br()
                    +line
                  }
                }
                td(classes = "text-nowrap") {
                  val sentAt = s.sentAt
                  if (sentAt == null) +"–" else whenText(sentAt)
                }
                td(classes = "vg-actions") {
                  div(classes = "d-flex flex-wrap gap-1") {
                    // Nothing to approve once neither a menu link nor a photo is left (the photo expired).
                    if (s.hasProof) {
                      adminPostForm(ui.href("/admin/submissions/${s.id}/approve"), session) {
                        hiddenInput(name = "revision") { value = s.revision.toString() }
                        button(type = ButtonType.submit, classes = "btn btn-sm btn-success") { +ui.t(de = "Freigeben", en = "Approve") }
                      }
                    } else {
                      span(classes = "small text-body-secondary align-self-center") { +ui.t(de = "Kein Nachweis mehr", en = "No proof left") }
                    }
                    adminPostForm(ui.href("/admin/submissions/${s.id}/reject"), session) {
                      hiddenInput(name = "revision") { value = s.revision.toString() }
                      button(type = ButtonType.submit, classes = "btn btn-sm btn-outline-danger") { +ui.t(de = "Ablehnen", en = "Reject") }
                    }
                  }
                }
              }
            }
          }
        }
      }
    }
  }
}

/** The status of the latest restaurant mail; null: none yet. */
private fun listableStatusText(ui: UiLang, status: String?): String = when (status) {
  null -> "–"
  "queued" -> ui.t(de = "Vorgemerkt", en = "Queued")
  "sending" -> ui.t(de = "Wird gesendet", en = "Sending")
  "sent" -> ui.t(de = "Versendet", en = "Sent")
  "failed" -> ui.t(de = "Fehlgeschlagen", en = "Failed")
  "skipped" -> ui.t(de = "Übersprungen", en = "Skipped")
  else -> status
}

/** [q] is the applied filter (null: none); rows carry the recipient domain only. */
private fun HTML.listingsPage(ui: UiLang, session: AdminSession, q: String?, rows: List<Listable>, osmRows: List<OsmAdminRow>) =
  adminPage(ui.t(de = "Einträge", en = "Listings"), ui, navEnd = { adminNav(session, ui) }) {
    backToDashboard(ui)
    h1(classes = "h2 mb-3") { +ui.t(de = "Einträge", en = "Listings") }
    p(classes = "text-body-secondary") {
      +ui.t(
        de = "Benannte Betriebe, die in den öffentlichen Listen erscheinen können. Entfernen nimmt einen Betrieb aus dem Verzeichnis " +
          "und aus der Liste ohne Rückmeldung; die Zahl der angeschriebenen bleibt gleich.",
        en = "Named businesses that can appear on the public lists. Removing one takes it off the directory and the no-reply list; " +
          "the count of contacted ones stays the same.",
      )
    }
    // A GET form drops the action's query, so an explicit language rides along as a field.
    form(action = "/admin/listings", method = FormMethod.get, classes = "row g-2 align-items-end mb-3") {
      if (ui.explicit) hiddenInput(name = "lang") { value = ui.lang.code }
      div(classes = "col-12 col-md") {
        label(classes = "form-label") {
          htmlFor = "listings-q"
          +"Name"
        }
        input(InputType.search, name = "q", classes = "form-control") {
          id = "listings-q"
          maxLength = MAX_LISTING_QUERY.toString()
          attributes["autocomplete"] = "off"
          q?.let { value = it }
        }
      }
      div(classes = "col-12 col-md-auto") {
        button(type = ButtonType.submit, classes = "btn btn-primary w-100") { +ui.t(de = "Filtern", en = "Filter") }
      }
    }
    if (rows.isEmpty() && osmRows.isEmpty()) {
      div(classes = "card card-body text-center text-body-secondary") { +ui.t(de = "Keine Einträge.", en = "No listings.") }
      return@adminPage
    }
    div(classes = "table-responsive") {
      table(classes = "table table-sm table-striped table-hover align-middle") {
        thead {
          tr {
            th { +"Name" }
            th { +ui.t(de = "Ort", en = "City") }
            th { +"Status" }
            th { +ui.t(de = "Anfragen", en = "Requests") }
            th { +ui.t(de = "Domain", en = "Domain") }
            th { +ui.t(de = "Aktionen", en = "Actions") }
          }
        }
        tbody {
          for (row in rows) {
            tr {
              id = "listing-${row.id}"
              td(classes = "fw-semibold") { +row.name }
              td { +(row.city ?: "–") }
              td { span(classes = "badge text-bg-light border") { +listableStatusText(ui, row.status) } }
              td { +row.requests.toString() }
              td { code { +row.domain } }
              td(classes = "vg-actions") {
                adminPostForm(ui.href("/admin/listings/${row.id}/delist"), session) {
                  button(type = ButtonType.submit, classes = "btn btn-sm btn-outline-danger") { +ui.t(de = "Entfernen", en = "Remove") }
                }
              }
            }
          }
          for (row in osmRows) {
            tr {
              id = "osm-listing-" + row.osmRef.replace('/', '-')
              td(classes = "fw-semibold") {
                +row.name
                +" "
                span(classes = "badge text-bg-secondary") { +"OSM" }
              }
              td { +(row.city ?: "–") }
              td { span(classes = "badge text-bg-light border") { +row.label } }
              td { +row.requests.toString() }
              td { }
              td(classes = "vg-actions") {
                adminPostForm(ui.href("/admin/listings/osm/delist"), session) {
                  hiddenInput(name = "id") { value = row.osmRef }
                  button(type = ButtonType.submit, classes = "btn btn-sm btn-outline-danger") { +ui.t(de = "Entfernen", en = "Remove") }
                }
              }
            }
          }
        }
      }
    }
  }

private fun HTML.submissionNotPendingPage(ui: UiLang, session: AdminSession) =
  adminPage(ui.t(de = "Bereits entschieden", en = "Already decided"), ui, navEnd = { adminNav(session, ui) }) {
    h1 { +ui.t(de = "Bereits entschieden", en = "Already decided") }
    p(classes = "alert alert-warning") {
      +ui.t(
        de = "Diese Einreichung ist nicht mehr offen, wurde ersetzt oder hat keinen Nachweis mehr.",
        en = "This submission is no longer pending, was replaced or has no proof left.",
      )
    }
    backToDashboard(ui)
  }

private fun HTML.jobPage(ui: UiLang, session: AdminSession, room: Room, job: Search_job, candidates: List<ListByJob>) =
  adminPage(
    ui.t(de = "Suche #${job.id}", en = "Search #${job.id}"),
    ui,
    refreshSeconds = if (isActive(job)) REFRESH_SECONDS else null,
    navEnd = { adminNav(session, ui) },
  ) {
    backToDashboard(ui)
    h1(classes = "h2") { +"${ui.t(de = "Suche", en = "Search")} #${job.id}: ${job.city}${job.region?.let { " ($it)" } ?: ""}, ${job.country}" }
    p(classes = "text-body-secondary") {
      id = "search-times"
      +ui.t(de = "Gestartet: ", en = "Started: ")
      whenText(job.created_at)
      if (!isActive(job)) {
        +ui.t(de = " · Beendet: ", en = " · Finished: ")
        whenText(job.updated_at)
      }
    }
    if (job.places_found > 0) {
      progress(classes = "vg-progress mb-2") {
        attributes["max"] = job.places_found.toString()
        attributes["value"] = job.scraped.coerceAtMost(job.places_found).toString()
        attributes["aria-label"] = ui.t(de = "Fortschritt der Suche", en = "Search progress")
      }
    }
    p {
      id = "progress"
      +ui.t(
        de = "${jobStatusText(ui, job.status)}. Gefunden: ${job.places_found}, durchsucht: ${job.scraped}.",
        en = "${jobStatusText(ui, job.status)}. Found: ${job.places_found}, scraped: ${job.scraped}.",
      )
      if (isActive(job)) {
        +ui.t(de = " Die Seite lädt sich alle $REFRESH_SECONDS s neu.", en = " This page reloads every $REFRESH_SECONDS s.")
      }
    }
    job.message?.let { p(classes = "alert alert-warning") { +"${ui.t(de = "Meldung", en = "Message")}: $it" } }
    roomLine(ui, room)

    val safe = candidates.filter { it.looks_safe == 1L }
    val review = candidates.filter { it.looks_safe != 1L }
    val bulk = safe.filter { it.status == "pending" && it.address != null }
    h2(classes = "h4 mt-4") { +ui.t(de = "Sieht sicher aus (${safe.size})", en = "Looks safe (${safe.size})") }
    if (bulk.isNotEmpty()) {
      val willUse = minOf(bulk.count { !it.in_registry }, room.left)
      div {
        id = "approve-safe"
        adminPostForm(ui.href("/admin/jobs/${job.id}/approve-safe"), session) {
          bulk.forEach { hiddenInput(name = "id") { value = it.id.toString() } }
          p {
            +ui.t(
              de = "Gibt ${bulk.size} offene sichere Kandidaten frei und belegt dabei bis zu $willUse der heute noch " +
                "${room.left} freien Plätze.",
              en = "Approves ${bulk.size} pending safe candidates and uses up to $willUse of the ${room.left} slots left today.",
            )
          }
          if (room.reserve == 0 && willUse > 0 && willUse >= room.left) {
            p {
              id = "queue-warning"
              strong {
                +ui.t(
                  de = "Achtung: Das belegt alle freien Plätze von heute. Besucher sehen dann bis morgen (UTC) " +
                    "\"Tageslimit erreicht\".",
                  en = "Warning: this uses all of today's free slots. Visitors then see \"daily limit reached\" " +
                    "until tomorrow (UTC).",
                )
              }
            }
          }
          button(type = ButtonType.submit, classes = "btn btn-success") { +ui.t(de = "Alle sicheren freigeben", en = "Approve all safe") }
        }
      }
    }
    candidateTable(ui, session, safe)
    h2(classes = "h4 mt-4") { +ui.t(de = "Prüfen (${review.size})", en = "Needs review (${review.size})") }
    candidateTable(ui, session, review)
    osmAttribution(ui)
  }

private fun FlowContent.candidateTable(ui: UiLang, session: AdminSession, candidates: List<ListByJob>) {
  if (candidates.isEmpty()) {
    p { +ui.t(de = "Keine.", en = "None.") }
    return
  }
  div(classes = "table-responsive") {
    table(classes = "table table-sm table-striped table-hover align-middle") {
      thead {
        tr {
          th { +"Name" }
          th { +"Website" }
          th { +ui.t(de = "Adresse", en = "Address") }
          th { +ui.t(de = "Sprache", en = "Language") }
          th { +"Status" }
          th { +ui.t(de = "Aktionen", en = "Actions") }
        }
      }
      tbody {
        // Open candidates first; decided ones stay visible but muted.
        for (c in candidates.sortedBy { it.status != "pending" }) {
          tr(classes = if (c.status == "pending") null else "text-body-secondary") {
            id = "candidate-${c.id}"
            td(classes = "fw-semibold") { +(c.name ?: "–") }
            td(classes = "text-break") { websiteLink(c.website) }
            td {
              if (c.address == null) +ui.t(de = "keine Adresse", en = "no address") else code { +c.address }
              if (c.in_registry) +ui.t(de = " (bereits im Register)", en = " (already in the registry)")
            }
            td { span(classes = "badge text-bg-light border") { +c.language.uppercase() } }
            td { span(classes = "badge ${candidateStatusBadge(c.status)}") { +candidateStatusText(ui, c.status) } }
            td(classes = "vg-actions") { if (c.status == "pending") candidateActions(ui, session, c) }
          }
        }
      }
    }
  }
}

/** A link only for an http(s) URL, never followed with our referrer; anything else is plain text. */
private fun FlowContent.websiteLink(website: String?) {
  val url = website?.toHttpUrlOrNull()
  if (website == null || url == null) {
    +(website ?: "–")
    return
  }
  a(href = url.toString()) {
    rel = "noopener noreferrer nofollow"
    +website
  }
}

private fun FlowContent.candidateActions(ui: UiLang, session: AdminSession, c: ListByJob) {
  div(classes = "d-flex flex-wrap gap-1 mb-1") {
    if (c.address != null) {
      adminPostForm(ui.href("/admin/candidates/${c.id}/approve"), session) {
        button(type = ButtonType.submit, classes = "btn btn-sm btn-success") { +ui.t(de = "Freigeben", en = "Approve") }
      }
    }
    adminPostForm(ui.href("/admin/candidates/${c.id}/ignore"), session) {
      button(type = ButtonType.submit, classes = "btn btn-sm btn-outline-secondary") { +ui.t(de = "Ignorieren", en = "Ignore") }
    }
  }
  details {
    summary(classes = "small") { +ui.t(de = "Adresse bearbeiten", en = "Edit address") }
    adminPostForm(ui.href("/admin/candidates/${c.id}/edit"), session) {
      input(InputType.email, name = "address", classes = "form-control form-control-sm my-1") {
        required = true
        maxLength = "254"
        attributes["aria-label"] = ui.t(de = "Adresse", en = "Address")
        c.address?.let { value = it }
      }
      select(classes = "form-select form-select-sm mb-1") {
        name = "language"
        attributes["aria-label"] = ui.t(de = "Sprache", en = "Language")
        for (language in listOf("de", "en")) {
          option {
            value = language
            selected = language == c.language
            +language
          }
        }
      }
      button(type = ButtonType.submit, classes = "btn btn-sm btn-outline-secondary") { +ui.t(de = "Speichern", en = "Save") }
    }
  }
}

private fun HTML.approveResultPage(ui: UiLang, session: AdminSession, room: Room, candidate: Candidate, result: QueueResult?) =
  adminPage(ui.t(de = "Freigabe", en = "Approval"), ui, navEnd = { adminNav(session, ui) }) {
    h1 { +ui.t(de = "Freigabe", en = "Approval") }
    p(classes = "alert alert-secondary") {
      +(candidate.name ?: "–")
      +": "
      strong {
        id = "outcome"
        +when (result) {
          QueueResult.Queued -> ui.t(de = "Vorgemerkt", en = "Queued")
          QueueResult.AlreadyContacted -> alreadyContactedText(ui)
          QueueResult.QueueCapReached -> ui.t(de = "Tageslimit erreicht, nicht vorgemerkt", en = "Daily limit reached, not queued")
          null -> ui.t(de = "Nicht freigebbar (ignoriert)", en = "Not eligible (ignored)")
        }
      }
    }
    roomLine(ui, room)
    backToJob(ui, candidate.job_id)
  }

private fun HTML.bulkResultPage(ui: UiLang, session: AdminSession, room: Room, job: Search_job, counts: BulkCounts) =
  adminPage(ui.t(de = "Freigabe", en = "Approval"), ui, navEnd = { adminNav(session, ui) }) {
    h1 { +ui.t(de = "Alle sicheren freigeben", en = "Approve all safe") }
    ul(classes = "list-group mb-3") {
      id = "bulk-result"
      li(classes = "list-group-item") { +"${ui.t(de = "Vorgemerkt", en = "Approved")}: ${counts.approved}" }
      li(classes = "list-group-item") { +"${alreadyContactedText(ui)}: ${counts.duplicate}" }
      li(classes = "list-group-item") { +"${ui.t(de = "Nicht freigebbar", en = "Not eligible")}: ${counts.notEligible}" }
      li(classes = "list-group-item") {
        +"${ui.t(de = "Übersprungen, Tageslimit erreicht", en = "Skipped, daily limit reached")}: ${counts.skipped}"
      }
    }
    roomLine(ui, room)
    backToJob(ui, job.id)
  }

private fun HTML.invalidSearchPage(ui: UiLang, session: AdminSession, field: String) =
  adminPage(ui.t(de = "Ungültige Suche", en = "Invalid search"), ui, navEnd = { adminNav(session, ui) }) {
    h1 { +ui.t(de = "Ungültige Suche", en = "Invalid search") }
    div(classes = "alert alert-danger") {
      p { +"${ui.t(de = "Ungültiges Feld", en = "Invalid field")}: $field" }
      p {
        +ui.t(
          de = "Land: CH oder DE. Ort und Region: nur Buchstaben, Leerzeichen und . ' / ( ) -, höchstens 80 Zeichen.",
          en = "Country: CH or DE. City and region: letters, spaces and . ' / ( ) - only, at most 80 characters.",
        )
      }
    }
    backToDashboard(ui)
  }

private fun HTML.noAddressPage(ui: UiLang, session: AdminSession, jobId: Long) =
  adminPage(ui.t(de = "Keine Adresse", en = "No address"), ui, navEnd = { adminNav(session, ui) }) {
    h1 { +ui.t(de = "Keine Adresse", en = "No address") }
    p(classes = "alert alert-warning") {
      +ui.t(
        de = "Dieser Kandidat hat keine E-Mail-Adresse. Erst eine eintragen.",
        en = "This candidate has no e-mail address. Add one first.",
      )
    }
    backToJob(ui, jobId)
  }

private fun HTML.invalidEditPage(ui: UiLang, session: AdminSession, jobId: Long) =
  adminPage(ui.t(de = "Ungültige Eingabe", en = "Invalid input"), ui, navEnd = { adminNav(session, ui) }) {
    h1 { +ui.t(de = "Ungültige Eingabe", en = "Invalid input") }
    p(classes = "alert alert-danger") {
      +ui.t(
        de = "Bitte eine gültige E-Mail-Adresse (ohne +-Zusatz, keine Beispiel-Domains) und de oder en angeben.",
        en = "Please enter a valid e-mail address (no +tag, no example domains) and de or en.",
      )
    }
    backToJob(ui, jobId)
  }

private fun HTML.notPendingPage(ui: UiLang, session: AdminSession, jobId: Long) =
  adminPage(ui.t(de = "Bereits entschieden", en = "Already decided"), ui, navEnd = { adminNav(session, ui) }) {
    h1 { +ui.t(de = "Bereits entschieden", en = "Already decided") }
    p(classes = "alert alert-warning") { +ui.t(de = "Dieser Kandidat ist nicht mehr offen.", en = "This candidate is no longer pending.") }
    backToJob(ui, jobId)
  }

private fun HTML.notFoundPage(ui: UiLang, session: AdminSession) =
  adminPage(ui.t(de = "Nicht gefunden", en = "Not found"), ui, navEnd = { adminNav(session, ui) }) {
    h1 { +ui.t(de = "Nicht gefunden", en = "Not found") }
    backToDashboard(ui)
  }
