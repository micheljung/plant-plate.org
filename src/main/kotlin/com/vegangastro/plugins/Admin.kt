package com.vegangastro.plugins

import com.vegangastro.admin.AdminSession
import com.vegangastro.admin.adminForm
import com.vegangastro.admin.adminNav
import com.vegangastro.admin.adminPostForm
import com.vegangastro.admin.adminSession
import com.vegangastro.config.AppConfig
import com.vegangastro.db.Candidate
import com.vegangastro.db.ListByJob
import com.vegangastro.db.Search_job
import com.vegangastro.discovery.Country
import com.vegangastro.discovery.DiscoveryRepository
import com.vegangastro.discovery.DiscoveryWorker
import com.vegangastro.discovery.PlaceName
import com.vegangastro.discovery.ReviewHeuristic
import com.vegangastro.outreach.AddressCheck
import com.vegangastro.outreach.EmailAddress
import com.vegangastro.outreach.RecipientRepository
import com.vegangastro.outreach.SubmitResult
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.html.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.html.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.time.Clock

private const val JOB_LIST_LIMIT = 50
private const val REFRESH_SECONDS = 5
private const val OSM_COPYRIGHT_URL = "https://www.openstreetmap.org/copyright"
private val mailLanguages = setOf("de", "en")

/**
 * The admin review pages, registered inside the admin area (the guard in `configureAdmin` has
 * checked the session and, for POSTs, the origin and CSRF token):
 * - `GET /admin`: today's remaining admin slots, the opened-mail count (only with
 *   `READ_RECEIPT_ENABLED`), the search form and the job list;
 * - `POST /admin/jobs`: queues a search and nudges the discovery worker;
 * - `GET /admin/jobs/{id}`: progress (meta refresh while queued or running) and the candidates,
 *   split into "looks safe" and "needs review" by [ReviewHeuristic];
 * - `POST /admin/candidates/{id}/approve|ignore|edit` and `POST /admin/jobs/{id}/approve-safe`.
 *
 * Approval is [RecipientRepository.submit] with the admin cap `DAILY_QUEUE_CAP - ADMIN_QUEUE_RESERVE`,
 * the same single statement visitors use, so the recipient table stays the only dedupe registry.
 * The candidate status is written in a second statement and is informational: after a crash in
 * between, approving again yields "already contacted". Scraped and OSM text is rendered only through
 * kotlinx.html escaping; candidate websites are linked only as http(s) URLs.
 */
fun Route.configureAdminReview(
  config: AppConfig,
  recipients: RecipientRepository,
  discovery: DiscoveryRepository,
  worker: DiscoveryWorker,
  clock: Clock,
) {
  val adminCap = config.dailyQueueCap - config.adminQueueReserve

  suspend fun room(): Room {
    val created = recipients.countCreatedSince(RecipientRepository.utcDayStart(clock.millis()))
    return Room((adminCap - created).coerceAtLeast(0).toInt(), config.dailyQueueCap, config.adminQueueReserve)
  }

  /** Queues [address]; on success or a duplicate the candidate's status follows (second statement). */
  suspend fun approve(candidate: Candidate, address: String): SubmitResult {
    val result = recipients.submit(address, candidate.language, adminCap)
    when (result) {
      SubmitResult.Queued -> discovery.setStatus(candidate.id, "approved")
      SubmitResult.AlreadyContacted -> discovery.setStatus(candidate.id, "duplicate")
      SubmitResult.QueueCapReached -> Unit
    }
    return result
  }

  get {
    val jobs = discovery.listJobs(JOB_LIST_LIMIT)
    val room = room()
    val opened = if (config.readReceiptEnabled) recipients.countOpened() else null
    call.respondHtml { dashboardPage(call.adminSession, room, jobs, opened) }
  }

  post("/jobs") {
    val form = call.adminForm
    val country = Country.fromIso(form["country"])
      ?: return@post call.respondHtml(HttpStatusCode.BadRequest) { invalidSearchPage(call.adminSession, "Land / Country") }
    val city = PlaceName.normalize(form["city"])
      ?: return@post call.respondHtml(HttpStatusCode.BadRequest) { invalidSearchPage(call.adminSession, "Ort / City") }
    val rawRegion = form["region"]?.takeIf { it.isNotBlank() }
    val region = rawRegion?.let {
      PlaceName.normalize(it) ?: return@post call.respondHtml(HttpStatusCode.BadRequest) { invalidSearchPage(call.adminSession, "Region") }
    }
    val id = discovery.insertJob(country, city, region)
    worker.nudge()
    call.seeOther("/admin/jobs/$id")
  }

  get("/jobs/{id}") {
    val job = call.parameters["id"]?.toLongOrNull()?.let { discovery.findJob(it) }
      ?: return@get call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(call.adminSession) }
    val candidates = discovery.listByJob(job.id)
    val room = room()
    call.respondHtml { jobPage(call.adminSession, room, job, candidates) }
  }

  post("/jobs/{id}/approve-safe") {
    val job = call.parameters["id"]?.toLongOrNull()?.let { discovery.findJob(it) }
      ?: return@post call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(call.adminSession) }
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
          SubmitResult.Queued -> counts.approved++
          SubmitResult.AlreadyContacted -> counts.duplicate++
          SubmitResult.QueueCapReached -> {
            capReached = true
            counts.skipped++
          }
        }
      }
    }
    val room = room()
    call.respondHtml { bulkResultPage(call.adminSession, room, job, counts) }
  }

  route("/candidates/{id}") {
    post("/approve") {
      val candidate = call.parameters["id"]?.toLongOrNull()?.let { discovery.findCandidate(it) }
        ?: return@post call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(call.adminSession) }
      val address = candidate.address
        ?: return@post call.respondHtml(HttpStatusCode.BadRequest) { noAddressPage(call.adminSession, candidate.job_id) }
      // An ignored candidate stays ignored; any other status goes to the registry, which decides.
      val result = if (candidate.status == "ignored") null else approve(candidate, address)
      val room = room()
      val status = if (result == null) HttpStatusCode.Conflict else HttpStatusCode.OK
      call.respondHtml(status) { approveResultPage(call.adminSession, room, candidate, result) }
    }

    post("/ignore") {
      val candidate = call.parameters["id"]?.toLongOrNull()?.let { discovery.findCandidate(it) }
        ?: return@post call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(call.adminSession) }
      if (!discovery.setStatus(candidate.id, "ignored")) {
        return@post call.respondHtml(HttpStatusCode.Conflict) { notPendingPage(call.adminSession, candidate.job_id) }
      }
      call.seeOther("/admin/jobs/${candidate.job_id}")
    }

    post("/edit") {
      val candidate = call.parameters["id"]?.toLongOrNull()?.let { discovery.findCandidate(it) }
        ?: return@post call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(call.adminSession) }
      val form = call.adminForm
      val check = EmailAddress.normalize(form["address"], config.extraJunkDomains)
      val language = form["language"]?.takeIf { it in mailLanguages }
      if (check !is AddressCheck.Valid || language == null) {
        return@post call.respondHtml(HttpStatusCode.BadRequest) { invalidEditPage(call.adminSession, candidate.job_id) }
      }
      val looksSafe = ReviewHeuristic.looksSafe(check.address, candidate.website)
      if (!discovery.editCandidate(candidate.id, check.address, language, looksSafe)) {
        return@post call.respondHtml(HttpStatusCode.Conflict) { notPendingPage(call.adminSession, candidate.job_id) }
      }
      call.seeOther("/admin/jobs/${candidate.job_id}")
    }
  }
}

/** POST-redirect-GET: the browser fetches [path] with GET. */
private suspend fun ApplicationCall.seeOther(path: String) {
  response.header(HttpHeaders.Location, path)
  respond(HttpStatusCode.SeeOther)
}

/** Today's admin slots: [left] more approvals can be queued under `DAILY_QUEUE_CAP - ADMIN_QUEUE_RESERVE`. */
private class Room(val left: Int, val cap: Int, val reserve: Int)

private class BulkCounts {
  var approved = 0
  var duplicate = 0
  var notEligible = 0
  var skipped = 0
}

private fun FlowContent.roomLine(room: Room) {
  p(classes = "alert alert-info") {
    id = "room"
    strong { +"Heute noch ${room.left} Freigaben möglich / ${room.left} approvals left today" }
    +" (Tageslimit / daily limit ${room.cap}, davon für Besucher reserviert / reserved for visitors ${room.reserve}). "
    +"Freigaben und Besucher-Einreichungen belegen dieselben Plätze. / Approvals and visitor submissions use the same slots."
  }
}

/** ODbL attribution, required wherever OSM data is shown. */
private fun FlowContent.osmAttribution() {
  p {
    +"Daten von OpenStreetMap-Mitwirkenden / Data by OpenStreetMap contributors ("
    a(href = OSM_COPYRIGHT_URL) {
      rel = "noopener noreferrer"
      +"ODbL"
    }
    +")"
  }
}

private fun FlowContent.backToJob(jobId: Long) {
  p { a(href = "/admin/jobs/$jobId", classes = "btn btn-outline-secondary") { +"Zurück zur Suche / Back to the search" } }
}

private fun FlowContent.backToDashboard() {
  p { a(href = "/admin", classes = "btn btn-outline-secondary") { +"Zurück zum Admin-Bereich / Back to the admin area" } }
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

private fun jobStatusText(status: String): String = when (status) {
  "queued" -> "Wartet / Queued"
  "running" -> "Läuft / Running"
  "done" -> "Fertig / Done"
  "failed" -> "Fehlgeschlagen / Failed"
  else -> status
}

private fun candidateStatusText(status: String): String = when (status) {
  "pending" -> "Offen / Pending"
  "approved" -> "Freigegeben / Approved"
  "duplicate" -> "Bereits kontaktiert oder vorgemerkt / Already contacted or queued"
  "ignored" -> "Ignoriert / Ignored"
  else -> status
}

private fun isActive(job: Search_job): Boolean = job.status == "queued" || job.status == "running"

/** [opened] is the read-receipt count, null (not shown) when `READ_RECEIPT_ENABLED` is off. */
private fun HTML.dashboardPage(session: AdminSession, room: Room, jobs: List<Search_job>, opened: Long?) = page("Admin", navEnd = { adminNav(session) }) {
  h1 { +"Admin" }
  roomLine(room)
  if (opened != null) {
    p {
      +"Geöffnete Mails / Opened mails: "
      span(classes = "badge text-bg-secondary") {
        id = "opened-count"
        +opened.toString()
      }
    }
  }
  h2 { +"Neue Suche / New search" }
  adminPostForm("/admin/jobs", session) {
    div(classes = "row g-2 align-items-end mb-4") {
      div(classes = "col-12 col-md-2") {
        label(classes = "form-label w-100") {
          +"Land / Country "
          select(classes = "form-select") {
            name = "country"
            Country.entries.forEach { option { value = it.iso; +it.iso } }
          }
        }
      }
      div(classes = "col-12 col-md") {
        label(classes = "form-label w-100") {
          +" Ort / City "
          input(InputType.text, name = "city", classes = "form-control") {
            required = true
            maxLength = "80"
          }
        }
      }
      div(classes = "col-12 col-md") {
        label(classes = "form-label w-100") {
          +" Region (optional: Kanton oder Bundesland / canton or German state) "
          input(InputType.text, name = "region", classes = "form-control") { maxLength = "80" }
        }
      }
      div(classes = "col-12 col-md-auto") {
        button(type = ButtonType.submit, classes = "btn btn-primary w-100 mb-2") { +"Suchen / Search" }
      }
    }
  }
  h2 { +"Suchen / Searches" }
  if (jobs.isEmpty()) {
    p { +"Noch keine Suche. / No search yet." }
  } else {
    p { +"Neu laden für den aktuellen Stand. / Reload for the current state." }
    div(classes = "table-responsive") {
      table(classes = "table table-sm table-striped table-hover align-middle") {
        thead {
          tr {
            th(classes = "text-nowrap") { +"#" }
            th(classes = "text-nowrap") { +"Land / Country" }
            th(classes = "text-nowrap") { +"Ort / City" }
            th(classes = "text-nowrap") { +"Region" }
            th(classes = "text-nowrap") { +"Status" }
            th(classes = "text-nowrap") { +"Gefunden / Found" }
            th(classes = "text-nowrap") { +"Durchsucht / Scraped" }
            th(classes = "text-nowrap") { +"Meldung / Message" }
          }
        }
        tbody {
          for (job in jobs) {
            tr {
              td { a(href = "/admin/jobs/${job.id}") { +job.id.toString() } }
              td { +job.country }
              td { +job.city }
              td { +(job.region ?: "") }
              td { span(classes = "badge ${jobStatusBadge(job.status)}") { +jobStatusText(job.status) } }
              td { +job.places_found.toString() }
              td { +job.scraped.toString() }
              td { +(job.message ?: "") }
            }
          }
        }
      }
    }
  }
  osmAttribution()
}

private fun HTML.jobPage(session: AdminSession, room: Room, job: Search_job, candidates: List<ListByJob>) =
  page("Suche / Search #${job.id}", refreshSeconds = if (isActive(job)) REFRESH_SECONDS else null, navEnd = { adminNav(session) }) {
    backToDashboard()
    h1 { +"Suche / Search #${job.id}: ${job.city}${job.region?.let { " ($it)" } ?: ""}, ${job.country}" }
    p {
      id = "progress"
      +"${jobStatusText(job.status)}. Gefunden / Found: ${job.places_found}, durchsucht / scraped: ${job.scraped}."
      if (isActive(job)) +" Die Seite lädt sich alle $REFRESH_SECONDS s neu. / This page reloads every $REFRESH_SECONDS s."
    }
    job.message?.let { p { +"Meldung / Message: $it" } }
    roomLine(room)

    val safe = candidates.filter { it.looks_safe == 1L }
    val review = candidates.filter { it.looks_safe != 1L }
    val bulk = safe.filter { it.status == "pending" && it.address != null }
    h2 { +"Sieht sicher aus / Looks safe (${safe.size})" }
    if (bulk.isNotEmpty()) {
      val willUse = minOf(bulk.count { !it.in_registry }, room.left)
      div {
        id = "approve-safe"
        adminPostForm("/admin/jobs/${job.id}/approve-safe", session) {
          bulk.forEach { hiddenInput(name = "id") { value = it.id.toString() } }
          p {
            +("Gibt ${bulk.size} offene sichere Kandidaten frei und belegt dabei bis zu $willUse der heute noch ${room.left} " +
              "freien Plätze. / Approves ${bulk.size} pending safe candidates and uses up to $willUse of the ${room.left} " +
              "slots left today.")
          }
          if (room.reserve == 0 && willUse > 0 && willUse >= room.left) {
            p {
              id = "queue-warning"
              strong {
                +("Achtung: Das belegt alle freien Plätze von heute. Besucher sehen dann bis morgen (UTC) " +
                  "\"Tageslimit erreicht\". / Warning: this uses all of today's free slots. Visitors then see " +
                  "\"daily limit reached\" until tomorrow (UTC).")
              }
            }
          }
          button(type = ButtonType.submit, classes = "btn btn-success") { +"Alle sicheren freigeben / Approve all safe" }
        }
      }
    }
    candidateTable(session, safe)
    h2 { +"Prüfen / Needs review (${review.size})" }
    candidateTable(session, review)
    osmAttribution()
  }

private fun FlowContent.candidateTable(session: AdminSession, candidates: List<ListByJob>) {
  if (candidates.isEmpty()) {
    p { +"Keine. / None." }
    return
  }
  div(classes = "table-responsive") {
    table(classes = "table table-sm table-striped table-hover align-middle") {
      thead {
        tr {
          th { +"Name" }
          th { +"Website" }
          th { +"Adresse / Address" }
          th { +"Sprache / Language" }
          th { +"Status" }
          th { +"Aktionen / Actions" }
        }
      }
      tbody {
        for (c in candidates) {
          tr {
            id = "candidate-${c.id}"
            td { +(c.name ?: "–") }
            td { websiteLink(c.website) }
            td {
              if (c.address == null) +"keine Adresse / no address" else code { +c.address }
              if (c.in_registry) +" (bereits im Register / already in the registry)"
            }
            td { +c.language }
            td { span(classes = "badge ${candidateStatusBadge(c.status)}") { +candidateStatusText(c.status) } }
            td(classes = "vg-actions") { if (c.status == "pending") candidateActions(session, c) }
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

private fun FlowContent.candidateActions(session: AdminSession, c: ListByJob) {
  if (c.address != null) {
    adminPostForm("/admin/candidates/${c.id}/approve", session) {
      button(type = ButtonType.submit, classes = "btn btn-sm btn-success mb-1") { +"Freigeben / Approve" }
    }
  }
  adminPostForm("/admin/candidates/${c.id}/ignore", session) {
    button(type = ButtonType.submit, classes = "btn btn-sm btn-outline-secondary mb-1") { +"Ignorieren / Ignore" }
  }
  adminPostForm("/admin/candidates/${c.id}/edit", session) {
    input(InputType.email, name = "address", classes = "form-control form-control-sm mb-1") {
      required = true
      maxLength = "254"
      c.address?.let { value = it }
    }
    select(classes = "form-select form-select-sm mb-1") {
      name = "language"
      for (language in listOf("de", "en")) {
        option {
          value = language
          selected = language == c.language
          +language
        }
      }
    }
    button(type = ButtonType.submit, classes = "btn btn-sm btn-outline-secondary") { +"Speichern / Save" }
  }
}

private fun HTML.approveResultPage(session: AdminSession, room: Room, candidate: Candidate, result: SubmitResult?) =
  page("Freigabe / Approval", navEnd = { adminNav(session) }) {
    h1 { +"Freigabe / Approval" }
    p(classes = "alert alert-secondary") {
      +(candidate.name ?: "–")
      +": "
      strong {
        id = "outcome"
        +when (result) {
          SubmitResult.Queued -> "Vorgemerkt / Queued"
          SubmitResult.AlreadyContacted -> "Bereits kontaktiert oder vorgemerkt / Already contacted or queued"
          SubmitResult.QueueCapReached -> "Tageslimit erreicht, nicht vorgemerkt / Daily limit reached, not queued"
          null -> "Nicht freigebbar (ignoriert) / Not eligible (ignored)"
        }
      }
    }
    roomLine(room)
    backToJob(candidate.job_id)
  }

private fun HTML.bulkResultPage(session: AdminSession, room: Room, job: Search_job, counts: BulkCounts) =
  page("Freigabe / Approval", navEnd = { adminNav(session) }) {
    h1 { +"Alle sicheren freigeben / Approve all safe" }
    ul(classes = "list-group mb-3") {
      id = "bulk-result"
      li(classes = "list-group-item") { +"Vorgemerkt / Approved: ${counts.approved}" }
      li(classes = "list-group-item") { +"Bereits kontaktiert oder vorgemerkt / Already contacted or queued: ${counts.duplicate}" }
      li(classes = "list-group-item") { +"Nicht freigebbar / Not eligible: ${counts.notEligible}" }
      li(classes = "list-group-item") { +"Übersprungen, Tageslimit erreicht / Skipped, daily limit reached: ${counts.skipped}" }
    }
    roomLine(room)
    backToJob(job.id)
  }

private fun HTML.invalidSearchPage(session: AdminSession, field: String) = page("Ungültige Suche / Invalid search", navEnd = { adminNav(session) }) {
  h1 { +"Ungültige Suche / Invalid search" }
  div(classes = "alert alert-danger") {
    p { +"Ungültiges Feld / Invalid field: $field" }
    p {
      +("Land: CH oder DE. Ort und Region: nur Buchstaben, Leerzeichen und . ' / ( ) -, höchstens 80 Zeichen. / " +
        "Country: CH or DE. City and region: letters, spaces and . ' / ( ) - only, at most 80 characters.")
    }
  }
  backToDashboard()
}

private fun HTML.noAddressPage(session: AdminSession, jobId: Long) = page("Keine Adresse / No address", navEnd = { adminNav(session) }) {
  h1 { +"Keine Adresse / No address" }
  p(classes = "alert alert-warning") { +"Dieser Kandidat hat keine E-Mail-Adresse. Erst eine eintragen. / This candidate has no e-mail address. Add one first." }
  backToJob(jobId)
}

private fun HTML.invalidEditPage(session: AdminSession, jobId: Long) = page("Ungültige Eingabe / Invalid input", navEnd = { adminNav(session) }) {
  h1 { +"Ungültige Eingabe / Invalid input" }
  p(classes = "alert alert-danger") {
    +("Bitte eine gültige E-Mail-Adresse (ohne +-Zusatz, keine Beispiel-Domains) und de oder en angeben. / " +
      "Please enter a valid e-mail address (no +tag, no example domains) and de or en.")
  }
  backToJob(jobId)
}

private fun HTML.notPendingPage(session: AdminSession, jobId: Long) = page("Bereits entschieden / Already decided", navEnd = { adminNav(session) }) {
  h1 { +"Bereits entschieden / Already decided" }
  p(classes = "alert alert-warning") { +"Dieser Kandidat ist nicht mehr offen. / This candidate is no longer pending." }
  backToJob(jobId)
}

private fun HTML.notFoundPage(session: AdminSession) = page("Nicht gefunden / Not found", navEnd = { adminNav(session) }) {
  h1 { +"Nicht gefunden / Not found" }
  backToDashboard()
}
