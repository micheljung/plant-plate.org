package com.plantplate.plugins

import com.plantplate.config.AppConfig
import com.plantplate.discovery.DetailsOutcome
import com.plantplate.discovery.LookupOutcome
import com.plantplate.discovery.Match
import com.plantplate.discovery.NameLookup
import com.plantplate.discovery.OsmPlace
import com.plantplate.discovery.OsmRef
import java.net.URLEncoder
import com.plantplate.discovery.PendingLookups
import com.plantplate.discovery.PendingMatch
import com.plantplate.discovery.storableUrl
import com.plantplate.i18n.UiLang
import com.plantplate.i18n.uiLang
import com.plantplate.outreach.BasketItem
import com.plantplate.outreach.Business
import com.plantplate.outreach.IntakeResult
import com.plantplate.outreach.InvalidAddress
import com.plantplate.outreach.OsmListingRepository
import com.plantplate.outreach.RecipientRepository
import com.plantplate.outreach.RequestRepository
import com.plantplate.outreach.VisitorAddressCheck
import com.plantplate.outreach.VisitorEmail
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.html.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI

/** The mail languages, in display order; [languages] is the same as a set. */
internal val requestLanguages = listOf("de", "en")
private val languages = requestLanguages.toSet()

/** The most places one basket request may carry. */
internal const val BASKET_MAX = 10

/**
 * The public intake. `POST /lookup` resolves a picked suggestion, the `osm` field (e.g. `N123`), through
 * [NameLookup.resolve]; the posted name is ignored. Without a pick (`osm` missing or empty, e.g. a
 * submit without the script) or with an unparseable ref it answers 400 "please pick a suggestion" and
 * stores nothing; a failed resolve answers 503 "temporarily unavailable". There is no search by name.
 *
 * A found place answers the intake view: name, place, website link and the live public request count
 * ([RequestRepository.countRequestsByAddress]), then, with `VISITOR_MAIL_ENABLED` off, a "requests are
 * paused" line and nothing else; with it on, the request form: the visitor's own e-mail address, two
 * unchecked consents (Reply-To; notify once listed, not offered for a restaurant already in the
 * catalogue), the mail language (a hidden field with a [Match.languageHint], else one button per
 * language) and the pending lookup ([PendingLookups], a random id spent by the first request).
 *
 * `POST /request` checks, in order: the honeypot (the neutral page, nothing happens), Origin/Referer
 * and the fragment site, the intake flag (503 paused, nothing stored), the language and the address
 * ([VisitorEmail.check]; both 400 without spending the lookup), the lookup (spent here), then stores
 * the unconfirmed request ([RequestRepository.createUnconfirmed]) and its confirm mail. Every outcome
 * after the checks (created, already asked, per-address limit) answers the same "check your inbox"
 * view, so a response never tells whether an address asked before; only the address-independent
 * daily cap answers 503. The address is never echoed. Confirming is `RequestConfirm.kt`.
 *
 * More than one distinct `lookup` field is a basket (at most [BASKET_MAX]): every id is checked before
 * any is spent (dead ones answer 400 with their positions in `data-vg-expired`), each place takes its
 * own language hint (else the posted `language`), and [RequestRepository.createBasket] stores them under
 * one confirm link. The answer is the same neutral view.
 *
 * With the `X-VG-Fragment` request header (the script's pick) `/lookup`, `/request` and their error
 * pages answer an HTML fragment (no shell, `Vary: X-VG-Fragment`) instead of the full page.
 *
 * Metrics carry outcome labels only: `lookup_total{outcome}` (only `no_pick`),
 * `lookup_resolve_total{outcome}` and `request_total{outcome}`. Nothing about the query, the places,
 * the restaurant or the visitor addresses is logged.
 */
fun Application.configureLookup(
  config: AppConfig,
  repo: RecipientRepository,
  requests: RequestRepository,
  lookup: NameLookup,
  pending: PendingLookups,
  registry: MeterRegistry,
  osmListings: OsmListingRepository,
) {
  val publicHost = URI(config.publicBaseUrl).host.lowercase()
  fun counted(outcome: String) = Counter.builder("lookup").tag("outcome", outcome).register(registry).increment()
  fun resolveCounted(outcome: String) = Counter.builder("lookup.resolve").tag("outcome", outcome).register(registry).increment()
  fun requestCounted(outcome: String) = Counter.builder("request").tag("outcome", outcome).register(registry).increment()
  fun detailsCounted(outcome: String) = Counter.builder("details").tag("outcome", outcome).register(registry).increment()
  val confirmHours = config.confirmTtl.toHours()

  // Several `lookup` fields: one basket, one confirm mail. Everything is checked before any id is spent.
  suspend fun basket(call: ApplicationCall, ui: UiLang, params: Parameters, lookupIds: List<String>) {
    if (lookupIds.size > BASKET_MAX) {
      requestCounted("too_many")
      return call.respondStatus(HttpStatusCode.BadRequest, ui, basketTooLargeView(ui))
    }
    val peeked = lookupIds.map { pending.peek(it)?.matches?.firstOrNull() }
    val dead = peeked.indices.filter { peeked[it] == null }
    if (dead.isNotEmpty()) {
      requestCounted("expired")
      return call.respondStatus(HttpStatusCode.BadRequest, ui, basketExpiredView(ui, dead))
    }
    val posted = params["language"]?.takeIf { it in languages }
    if (posted == null && peeked.any { it?.languageHint == null }) {
      requestCounted("invalid_language")
      return call.respondStatus(HttpStatusCode.BadRequest, ui, languageInvalidView(ui))
    }
    val checkedEmail = VisitorEmail.check(params["email"], config.extraJunkDomains)
    val visitor = checkedEmail as? VisitorAddressCheck.Valid
    if (visitor == null) {
      requestCounted("invalid_email")
      val reason = (checkedEmail as VisitorAddressCheck.Invalid).reason
      return call.respondStatus(HttpStatusCode.BadRequest, ui, emailInvalidView(ui, reason))
    }
    val matches = lookupIds.mapNotNull { pending.take(it)?.matches?.firstOrNull() }
    if (matches.isEmpty()) {
      requestCounted("expired")
      return call.respondStatus(HttpStatusCode.BadRequest, ui, expiredView(ui))
    }
    // An imported listed place starts no request; it is dropped without a trace in the answer.
    val items = matches.filterNot { osmListings.isImportedListedRef(it.osmId) }.map { match ->
      BasketItem(
        restaurantAddress = match.address,
        language = match.languageHint ?: checkNotNull(posted),
        business = Business(match.osmId, match.name, match.city, match.website),
        replyConsent = params["reply"] == "yes",
        notifyConsent = params["notify"] == "yes" && !repo.isListed(match.address),
      )
    }
    when (val result = requests.createBasket(visitor, items, ui.lang.code)) {
      is IntakeResult.Created -> {
        requests.enqueueConfirmMail(result.requestId)
        requestCounted("created")
      }
      IntakeResult.Refused -> requestCounted("refused")
      IntakeResult.CapReached -> {
        requestCounted("queue_full")
        return call.respondStatus(HttpStatusCode.ServiceUnavailable, ui, queueFullView(ui))
      }
    }
    call.respondStatus(ui = ui, view = checkInboxView(ui, confirmHours))
  }

  routing {
    // Per-IP outermost: a client over its own limit is stopped before it spends its network's tokens.
    rateLimit(LookupRateLimit) {
      rateLimit(LookupNetRateLimit) {
        post("/lookup") {
          val ui = call.uiLang()
          call.response.header(HttpHeaders.CacheControl, "no-store")
          val params = call.receiveParameters()
          // 1. Honeypot: a bot gets exactly the page of an empty search and nothing happens.
          if (!params["website"].isNullOrEmpty()) return@post call.respondStatus(ui = ui, view = notFoundView(ui, emptyList(), incomplete = false))
          // 2. Origin/Referer; a fragment only for a same-origin fetch.
          if (!sameOrigin(call.request.headers[HttpHeaders.Origin], call.request.headers[HttpHeaders.Referrer], publicHost) ||
            !call.fragmentSiteAllowed()
          ) {
            return@post call.respondStatus(HttpStatusCode.Forbidden, ui, forbiddenView(ui))
          }
          // 3. No pick (a typed name only, e.g. without the script): nothing is searched or stored.
          if (params["osm"].isNullOrEmpty()) {
            counted("no_pick")
            return@post call.respondStatus(HttpStatusCode.BadRequest, ui, pickSuggestionView(ui))
          }
          // 4. The picked suggestion: resolve that one object.
          val ref = OsmRef.parse(params["osm"])
          if (ref == null) {
            resolveCounted("invalid")
            return@post call.respondStatus(HttpStatusCode.BadRequest, ui, pickSuggestionView(ui))
          }
          // 5. An imported listed place needs no request: answered before any fetch, nothing is kept for a form.
          if (osmListings.isImportedListedRef(ref.osmId())) {
            resolveCounted("listed")
            return@post call.respondStatus(ui = ui, view = importedListedView(ui))
          }
          when (val outcome = lookup.resolve(ref)) {
            is LookupOutcome.Found -> {
              resolveCounted("found")
              // The pick was the visitor's choice: one object, so one match.
              val match = outcome.matches.first()
              val intake = Intake(
                match = match,
                count = requests.countRequestsByAddress(match.address),
                listed = repo.isListed(match.address),
                language = match.languageHint?.takeIf { it in languages },
                // Only an open intake has a form, so only then is the match kept for it.
                lookupId = if (config.visitorMailEnabled) pending.put(listOf(match.pending())) else null,
                confirmHours = confirmHours,
              )
              call.respondView(
                full = { intakePage(ui, intake) },
                fragment = { intakeBody(ui, intake) },
              )
            }
            is LookupOutcome.NotFound -> {
              resolveCounted(outcome.reason.label)
              call.respondStatus(ui = ui, view = notFoundView(ui, outcome.websites, outcome.incomplete))
            }
            LookupOutcome.Unavailable, LookupOutcome.LockBusy, LookupOutcome.GlobalLimited, LookupOutcome.Paused -> {
              resolveCounted(failureLabel(outcome))
              call.respondStatus(HttpStatusCode.ServiceUnavailable, ui, resolveFailedView(ui, "/lookup", ref))
            }
          }
        }
      }
    }
    rateLimit(DetailsRateLimit) {
      rateLimit(DetailsNetRateLimit) {
        post("/details") {
          val ui = call.uiLang()
          call.response.header(HttpHeaders.CacheControl, "no-store")
          val params = call.receiveParameters()
          if (!params["website"].isNullOrEmpty()) return@post call.respondStatus(ui = ui, view = notFoundDetailsView(ui))
          if (!sameOrigin(call.request.headers[HttpHeaders.Origin], call.request.headers[HttpHeaders.Referrer], publicHost) ||
            !call.fragmentSiteAllowed()
          ) {
            return@post call.respondStatus(HttpStatusCode.Forbidden, ui, forbiddenView(ui))
          }
          val ref = OsmRef.parse(params["osm"])
          if (ref == null) {
            detailsCounted("invalid")
            return@post call.respondStatus(HttpStatusCode.BadRequest, ui, pickSuggestionView(ui))
          }
          when (val outcome = lookup.details(ref)) {
            is DetailsOutcome.Found -> {
              val place = outcome.place
              val osmId = ref.osmId()
              val label = osmListings.importedLabel(osmId)
              detailsCounted(if (label != null) "listed" else "found")
              val details = Details(place, osmId, repo.countRequestsByRef(osmId), label)
              call.respondView(full = { detailsPage(ui, details) }, fragment = { detailsBody(ui, details) })
            }
            DetailsOutcome.NotFound -> {
              detailsCounted("not_found")
              call.respondStatus(HttpStatusCode.NotFound, ui, notFoundDetailsView(ui))
            }
            is DetailsOutcome.Failed -> {
              detailsCounted(failureLabel(outcome.outcome))
              call.respondStatus(HttpStatusCode.ServiceUnavailable, ui, resolveFailedView(ui, "/details", ref))
            }
          }
        }
      }
    }
    rateLimit(SubmitRateLimit) {
      post("/request") {
        val ui = call.uiLang()
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val params = call.receiveParameters()
        // 1. Honeypot: a bot gets exactly the neutral page and nothing happens.
        if (!params["website"].isNullOrEmpty()) return@post call.respondStatus(ui = ui, view = checkInboxView(ui, confirmHours))
        // 2. Origin/Referer; a fragment only for a same-origin fetch.
        if (!sameOrigin(call.request.headers[HttpHeaders.Origin], call.request.headers[HttpHeaders.Referrer], publicHost) ||
          !call.fragmentSiteAllowed()
        ) {
          return@post call.respondStatus(HttpStatusCode.Forbidden, ui, forbiddenView(ui))
        }
        // 3. Intake off: nothing is stored, the lookup is not spent.
        if (!config.visitorMailEnabled) {
          requestCounted("paused")
          return@post call.respondStatus(HttpStatusCode.ServiceUnavailable, ui, requestsPausedView(ui))
        }
        val lookupIds = params.getAll("lookup").orEmpty().distinct()
        if (lookupIds.size > 1) return@post basket(call, ui, params, lookupIds)
        // 4. Language and address are checked first, so a malformed post does not spend the lookup. In
        // fragment mode the form comes back with the message and the same, unspent lookup id.
        suspend fun invalid(view: StatusView, language: String?) {
          val match = pending.peek(params["lookup"])?.matches?.firstOrNull()
          if (!call.wantsFragment() || match == null) return call.respondStatus(HttpStatusCode.BadRequest, ui, view)
          val intake = Intake(
            match = match.shown(),
            count = requests.countRequestsByAddress(match.address),
            listed = repo.isListed(match.address),
            language = language,
            lookupId = params["lookup"],
            confirmHours = confirmHours,
            error = view.message,
          )
          call.respondView(HttpStatusCode.BadRequest, full = { intakePage(ui, intake) }, fragment = { intakeBody(ui, intake) })
        }
        val language = params["language"]?.takeIf { it in languages }
        if (language == null) {
          requestCounted("invalid_language")
          return@post invalid(languageInvalidView(ui), null)
        }
        val checkedEmail = VisitorEmail.check(params["email"], config.extraJunkDomains)
        val visitor = checkedEmail as? VisitorAddressCheck.Valid
        if (visitor == null) {
          requestCounted("invalid_email")
          return@post invalid(emailInvalidView(ui, (checkedEmail as VisitorAddressCheck.Invalid).reason), language)
        }
        // 5. The lookup is spent here, whatever follows.
        val match = pending.take(params["lookup"])?.matches?.firstOrNull()
        if (match == null) {
          requestCounted("expired")
          return@post call.respondStatus(HttpStatusCode.BadRequest, ui, expiredView(ui))
        }
        // An imported listed place starts no request: the neutral answer, nothing stored.
        if (osmListings.isImportedListedRef(match.osmId)) {
          requestCounted("refused")
          return@post call.respondStatus(ui = ui, view = checkInboxView(ui, confirmHours))
        }
        // 6. One unconfirmed request and its confirm mail; consent (b) only for a restaurant not yet listed.
        val result = requests.createUnconfirmed(
          visitor = visitor,
          restaurantAddress = match.address,
          language = language,
          uiLanguage = ui.lang.code,
          business = Business(match.osmId, match.name, match.city, match.website),
          replyConsent = params["reply"] == "yes",
          notifyConsent = params["notify"] == "yes" && !repo.isListed(match.address),
        )
        when (result) {
          is IntakeResult.Created -> {
            requests.enqueueConfirmMail(result.requestId)
            requestCounted("created")
          }
          IntakeResult.Refused -> requestCounted("refused")
          IntakeResult.CapReached -> {
            requestCounted("queue_full")
            return@post call.respondStatus(HttpStatusCode.ServiceUnavailable, ui, queueFullView(ui))
          }
        }
        call.respondStatus(ui = ui, view = checkInboxView(ui, confirmHours))
      }
    }
  }
}

/** What the intake view shows: the place and its count, and with a [lookupId] (intake open) the form. */
private class Intake(
  val match: Match,
  val count: Long,
  val listed: Boolean,
  val language: String?,
  val lookupId: String?,
  val confirmHours: Long,
  /** An invalid post's message, shown above the form shown again. */
  val error: String? = null,
)

/** The match as it waits for its request: the city from OSM (`addr:city`, else none), the website by rule W. */
private fun Match.pending() = PendingMatch(
  address, osmId, name, place, storableUrl(website), street, websiteHost,
  languageHint = languageHint?.takeIf { it in languages },
)

/** The pending match as the intake view shows it again; the form's language comes from the post. */
private fun PendingMatch.shown() = Match(name, street, city, websiteHost, address, osmId, website, languageHint)

private fun failureLabel(outcome: LookupOutcome): String = when (outcome) {
  LookupOutcome.LockBusy -> "lock_busy"
  LookupOutcome.GlobalLimited -> "global_limited"
  LookupOutcome.Paused -> "paused"
  else -> "unavailable"
}

private fun FlowContent.newSearchLink(ui: UiLang) {
  p { a(href = ui.href("/"), classes = "btn btn-outline-secondary") { +ui.t(de = "Zurück", en = "Back") } }
}

/** The endonym of a mail language, whatever the UI language. */
internal fun endonym(code: String) = if (code == "de") "Deutsch" else "English"

/** The intake view as a full page (the pick posted without the script's stage). */
private fun HTML.intakePage(ui: UiLang, intake: Intake) =
  page(ui.t(de = "Anfrage", en = "Request"), ui) {
    section(classes = "vg-narrow") {
      div(classes = "card vg-match card-body p-4 mb-3") { intakeBody(ui, intake) }
      newSearchLink(ui)
    }
  }

/**
 * The picked place and its count, then either the paused line (intake off, before any e-mail field)
 * or the request form. No placeholder or label carries an at sign.
 */
private fun FlowContent.intakeBody(ui: UiLang, intake: Intake) {
  val match = intake.match
  h1(classes = "h3 mb-2") { +match.name }
  val where = listOfNotNull(match.street, match.place).joinToString(", ")
  if (where.isNotEmpty()) p(classes = "text-body-secondary mb-0") { +where }
  websiteLine(match.website, match.websiteHost)
  mapLinks(match.name, match.street, match.place, match.osmId)
  p(classes = "fw-semibold mt-3") {
    id = "vg-request-count"
    +requestCountText(ui, intake.count)
  }
  val lookupId = intake.lookupId
  if (lookupId == null) {
    p(classes = "text-body-secondary") {
      id = "vg-requests-paused"
      +ui.t(
        de = "Anfragen sind gerade pausiert. Bitte versuche es später erneut.",
        en = "Requests are paused right now. Please try again later.",
      )
    }
    return
  }
  basketAdd(ui, match, lookupId)
  intake.error?.let { error ->
    p(classes = "alert alert-danger") {
      id = "vg-request-error"
      attributes["role"] = "alert"
      +error
    }
  }
  form(action = ui.href("/request"), method = FormMethod.post, encType = FormEncType.applicationXWwwFormUrlEncoded) {
    hiddenInput(name = "lookup") { value = lookupId }
    div(classes = "mb-3") {
      label(classes = "form-label") {
        htmlFor = "vg-email"
        +ui.t(de = "Deine E-Mail-Adresse", en = "Your e-mail address")
      }
      input(InputType.email, name = "email", classes = "form-control") {
        id = "vg-email"
        required = true
        maxLength = "254"
        autoComplete = "email"
        placeholder = ui.t(de = "deine E-Mail-Adresse", en = "your e-mail address")
        attributes["aria-describedby"] = "vg-email-help"
      }
      div(classes = "form-text") {
        id = "vg-email-help"
        +ui.t(
          de = "Wir schicken dir einen Bestätigungslink (${intake.confirmHours} Stunden gültig). Erst deine Bestätigung zählt; vorher schreiben wir dem Betrieb nicht.",
          en = "We'll send you a confirmation link (valid for ${intake.confirmHours} hours). Only your confirmation counts; until then we don't write to the business.",
        )
      }
    }
    consent(
      "reply",
      ui.t(
        de = "Der Betrieb darf mir direkt antworten: Meine Adresse steht als Antwortadresse in seiner Nachricht.",
        en = "The business may reply to me directly: my address is the reply-to address of its message.",
      ),
    )
    if (!intake.listed) {
      consent(
        "notify",
        ui.t(
          de = "Benachrichtige mich einmal, sobald der Betrieb im Verzeichnis steht.",
          en = "Notify me once when the business is in the directory.",
        ),
      )
    }
    val language = intake.language
    if (language != null) {
      hiddenInput(name = "language") { value = language }
      button(type = ButtonType.submit, classes = "btn btn-primary btn-lg w-100 mb-3") {
        +ui.t(de = "Bestätigungslink senden", en = "Send the confirmation link")
      }
    } else {
      p(classes = "mb-2") {
        +ui.t(
          de = "Die Sprache des Betriebs konnten wir nicht sicher erkennen. In welcher Sprache sollen wir schreiben?",
          en = "We could not reliably tell which language this place uses. Which language should we write in?",
        )
      }
      div(classes = "d-flex flex-wrap gap-2 mb-3") {
        // The UI language first.
        for (code in requestLanguages.sortedBy { it != ui.lang.code }) {
          button(type = ButtonType.submit, name = "language", classes = "btn btn-primary btn-lg flex-fill") {
            value = code
            attributes["lang"] = code
            +endonym(code)
          }
        }
      }
    }
    honeypot(ui)
  }
}

/**
 * "Add to list" for the script's request basket: hidden until `suggest.js` shows it, so without the
 * script there is no dead control. Carries what the browser stores for the place: its ref, name, the
 * lookup id and the mail language if recommended.
 */
private fun FlowContent.basketAdd(ui: UiLang, match: Match, lookupId: String) {
  div(classes = "vg-basket-add") {
    hidden = true
    attributes["data-vg-add"] = ""
    attributes["data-vg-ref"] = match.osmId.substringBefore('/').take(1).uppercase() + match.osmId.substringAfter('/')
    attributes["data-vg-lookup-id"] = lookupId
    // The place's own hint, never the language a visitor posted.
    attributes["data-vg-language"] = match.languageHint?.takeIf { it in languages }.orEmpty()
    p(classes = "small text-body-secondary mb-2") {
      +ui.t(
        de = "Mehrere Betriebe fragen? Setze sie auf deine Liste und sende alles mit einer Bestätigung.",
        en = "Asking several places? Put them on your list and send them all with one confirmation.",
      )
    }
    button(type = ButtonType.button, classes = "btn btn-outline-primary w-100") {
      attributes["data-vg-add-button"] = ""
      +ui.t(de = "Zur Liste hinzufügen", en = "Add to list")
    }
    p(classes = "fw-semibold mt-2 mb-2") {
      attributes["data-vg-add-status"] = ""
      attributes["role"] = "status"
    }
    div(classes = "vg-basket-next") {
      hidden = true
      attributes["data-vg-add-next"] = ""
      button(type = ButtonType.button, classes = "btn btn-primary") {
        attributes["data-vg-more"] = ""
        +ui.t(de = "Weiteren Betrieb suchen", en = "Search another place")
      }
      button(type = ButtonType.button, classes = "btn btn-outline-secondary") {
        attributes["data-vg-show"] = ""
        +ui.t(de = "Zur Liste", en = "Show your list")
      }
    }
    p(classes = "small text-body-secondary mt-3 mb-0") {
      +ui.t(de = "Oder frage nur diesen Betrieb direkt:", en = "Or ask only this place right away:")
    }
  }
}

/**
 * The place's website as a link in a new tab, so a half-filled form survives the click. A [website]
 * that rule W rejects is never linked; then only [host], if any, is shown as text.
 */
private fun FlowContent.websiteLine(website: String?, host: String?) {
  val url = storableUrl(website)
  if (url == null) {
    host?.let { p(classes = "small text-body-secondary mb-0") { +it } }
    return
  }
  p(classes = "small mb-0") {
    a(href = url) {
      rel = "noopener noreferrer"
      target = "_blank"
      +(host ?: url.toHttpUrlOrNull()?.host ?: url)
    }
  }
}

/** Links to the place on Google Maps and OpenStreetMap. */
private fun FlowContent.mapLinks(name: String, street: String?, place: String?, osmId: String) {
  val googleQuery = URLEncoder.encode(listOfNotNull(name, street, place).joinToString(", "), Charsets.UTF_8)
  p(classes = "small mb-0 mt-2") {
    id = "vg-map-links"
    a(href = "https://www.google.com/maps/search/?api=1&query=$googleQuery") {
      rel = "noopener noreferrer"
      target = "_blank"
      +"Google Maps"
    }
    +" · "
    a(href = "https://www.openstreetmap.org/$osmId") {
      rel = "noopener noreferrer"
      target = "_blank"
      +"OpenStreetMap"
    }
  }
}

/** What the details view shows: the sanitised [place], its public [count] and, for an imported place, its [label] (`yes`|`only`). */
private class Details(val place: OsmPlace, val osmId: String, val count: Long, val label: String?)

/** The details view as a full page (the pick posted without the script's stage). */
private fun HTML.detailsPage(ui: UiLang, details: Details) =
  page(ui.t(de = "Betrieb", en = "Place"), ui) {
    section(classes = "vg-narrow") {
      div(classes = "card vg-match card-body p-4 mb-3") { detailsBody(ui, details) }
      newSearchLink(ui)
    }
  }

/**
 * The picked place without any address lookup: name, street, city, website host, the public request
 * count, a neutral label for an imported place, and the button that runs the contact-address lookup
 * (`button[data-vg-lookup]`) only for a place with a website or e-mail tag that is not imported-listed.
 * The root carries the point for the map zoom. Never echoes the posted name.
 */
private fun FlowContent.detailsBody(ui: UiLang, details: Details) {
  val place = details.place
  div(classes = "vg-details") {
    place.lat?.let { attributes["data-vg-lat"] = "%.5f".format(java.util.Locale.ROOT, it) }
    place.lon?.let { attributes["data-vg-lon"] = "%.5f".format(java.util.Locale.ROOT, it) }
    h1(classes = "h3 mb-2") { +checkNotNull(place.name) }
    val where = listOfNotNull(place.street, place.place).joinToString(", ")
    if (where.isNotEmpty()) p(classes = "text-body-secondary mb-0") { +where }
    websiteLine(place.website, null)
    mapLinks(checkNotNull(place.name), place.street, place.place, details.osmId)
    p(classes = "fw-semibold mt-3") {
      id = "vg-request-count"
      +requestCountText(ui, details.count)
    }
    when {
      details.label != null -> p(classes = "vg-listed-label mb-0") {
        +if (details.label == "only") {
          ui.t(de = "Dieser Betrieb ist laut OpenStreetMap rein pflanzlich.", en = "According to OpenStreetMap, this place is purely plant-based.")
        } else {
          ui.t(de = "Dieser Betrieb bietet laut OpenStreetMap pflanzliche Optionen an.", en = "According to OpenStreetMap, this place offers plant-based options.")
        }
      }
      storableUrl(place.website) != null || place.email != null -> p(classes = "mb-0 mt-3") {
        button(type = ButtonType.button, classes = "btn btn-primary") {
          attributes["data-vg-lookup"] = ""
          +ui.t(de = "Anfrage stellen", en = "Make a request")
        }
      }
      else -> p(classes = "text-body-secondary mb-0 mt-3") {
        +ui.t(
          de = "Für diesen Betrieb sind keine Kontaktdaten in OpenStreetMap hinterlegt, deshalb können wir ihn nicht anschreiben.",
          en = "OpenStreetMap has no contact details for this place, so we can't write to it.",
        )
      }
    }
  }
}

/** The pick resolved to no restaurant, café or fast-food place. */
private fun notFoundDetailsView(ui: UiLang) = StatusView(
  Status.Warn,
  title = ui.t(de = "Nichts gefunden", en = "Nothing found"),
  message = ui.t(
    de = "Zu diesem Vorschlag haben wir keinen Betrieb gefunden.",
    en = "We could not find a place for this suggestion.",
  ),
)

/** A pick of an imported listed place on `/lookup`: nothing to request. */
private fun importedListedView(ui: UiLang) = StatusView(
  Status.Ok,
  title = ui.t(de = "Schon im Verzeichnis", en = "Already listed"),
  message = ui.t(
    de = "Dieser Betrieb steht bereits im Verzeichnis. Eine Anfrage ist nicht nötig.",
    en = "This place is already in the directory. No request is needed.",
  ),
) {
  p(classes = "mb-4") { a(href = ui.href("/catalogue")) { +ui.t(de = "Zum Verzeichnis", en = "Open the directory") } }
}

/** The key of a ref in the stored businesses and listings, like `node/123`. */
private fun OsmRef.osmId() = "${type.overpass}/$id"

/** One unchecked consent checkbox posting `[name]=yes`. */
internal fun FlowContent.consent(name: String, text: String, inputId: String = "vg-$name") {
  div(classes = "form-check mb-3") {
    input(InputType.checkBox, name = name, classes = "form-check-input") {
      id = inputId
      value = "yes"
    }
    label(classes = "form-check-label") {
      htmlFor = inputId
      +text
    }
  }
}

/**
 * No usable match. Up to three [websites] (http/https, from OSM) are linked for their contact
 * forms; [incomplete] adds a line when some websites did not answer in time.
 */
internal fun notFoundView(ui: UiLang, websites: List<String>, incomplete: Boolean) = StatusView(
  Status.Warn,
  title = ui.t(de = "Nichts gefunden", en = "Nothing found"),
  message = ui.t(
    de = "Für diese Suche haben wir keine E-Mail-Adresse gefunden.",
    en = "We could not find an e-mail address for this search.",
  ),
) {
  val links = websites.filter { it.toHttpUrlOrNull()?.scheme in setOf("http", "https") }
  if (links.isNotEmpty()) {
    p { +ui.t(de = "Vielleicht hat eine dieser Websites ein Kontaktformular:", en = "One of these websites may have a contact form:") }
    ul(classes = "list-unstyled mb-4") {
      for (website in links) {
        li { a(href = website) { rel = "noopener noreferrer"; +(website.toHttpUrlOrNull()?.host ?: website) } }
      }
    }
  }
  if (incomplete) {
    p(classes = "text-body-secondary mb-4") {
      +ui.t(
        de = "Einige Websites haben nicht rechtzeitig geantwortet. Ein späterer Versuch kann sich lohnen.",
        en = "Some websites did not respond in time, so trying again later may help.",
      )
    }
  }
}

/** `POST /lookup` without a usable pick: the search works only through the suggestion list. */
private fun pickSuggestionView(ui: UiLang) = StatusView(
  Status.Warn,
  title = ui.t(de = "Bitte wähle einen Vorschlag", en = "Please pick a suggestion"),
  message = ui.t(
    de = "Tippe den Namen und wähle den Betrieb aus der Vorschlagsliste. Die Suche braucht JavaScript.",
    en = "Type the name and choose the place from the suggestion list. The search needs JavaScript.",
  ),
)

private fun languageInvalidView(ui: UiLang) = StatusView(
  Status.Error,
  title = ui.t(de = "Sprache fehlt", en = "Language missing"),
  message = ui.t(
    de = "Bitte wähle die Sprache der E-Mail und sende die Anfrage erneut.",
    en = "Please choose the language of the e-mail and send the request again.",
  ),
)

private fun emailInvalidView(ui: UiLang, reason: InvalidAddress) = StatusView(
  Status.Error,
  title = ui.t(de = "E-Mail-Adresse prüfen", en = "Check the e-mail address"),
  message = when (reason) {
    InvalidAddress.JunkDomain -> ui.t(
      de = "Diese Adresse können wir nicht verwenden: Test- und Beispieldomains wie example.org sind ausgeschlossen. Bitte gib deine eigene E-Mail-Adresse ein und sende die Anfrage erneut.",
      en = "We can't use this address: test and example domains such as example.org are excluded. Please enter your own e-mail address and send the request again.",
    )
    InvalidAddress.Syntax, InvalidAddress.Missing, InvalidAddress.TooLong, InvalidAddress.NonAsciiLocalPart -> ui.t(
      de = "Diese Adresse können wir nicht verwenden: Sie sieht nicht wie eine gültige E-Mail-Adresse aus (Tippfehler?). Bitte prüfe sie und sende die Anfrage erneut.",
      en = "We can't use this address: it doesn't look like a valid e-mail address (typo?). Please check it and send the request again.",
    )
    InvalidAddress.PlusTag -> ui.t(
      de = "Diese Adresse können wir nicht verwenden. Bitte gib deine eigene E-Mail-Adresse ein und sende die Anfrage erneut.",
      en = "We can't use this address. Please enter your own e-mail address and send the request again.",
    )
  },
)

private fun expiredView(ui: UiLang) = StatusView(
  Status.Error,
  title = ui.t(de = "Suche abgelaufen", en = "Search expired"),
  message = ui.t(
    de = "Diese Suche ist abgelaufen, ungültig oder wurde bereits verwendet. Bitte suche erneut.",
    en = "This search has expired, is invalid or has already been used. Please search again.",
  ),
  // Position 0: the script's list of one refreshes that place, as for a basket's dead ids.
  extra = { div { attributes["data-vg-expired"] = "0" } },
)

private fun basketTooLargeView(ui: UiLang) = StatusView(
  Status.Error,
  title = ui.t(de = "Zu viele Betriebe", en = "Too many places"),
  message = ui.t(
    de = "Eine Liste kann höchstens $BASKET_MAX Betriebe enthalten. Bitte entferne einige und sende sie erneut.",
    en = "A list can hold at most $BASKET_MAX places. Please remove some and send it again.",
  ),
)

/** Dead lookups of a basket: nothing was spent. [dead] are positions in the posted order, for the script. */
private fun basketExpiredView(ui: UiLang, dead: List<Int>) = StatusView(
  Status.Error,
  title = ui.t(de = "Liste nicht mehr aktuell", en = "List out of date"),
  message = ui.t(
    de = "Einige Einträge deiner Liste sind abgelaufen. Es wurde noch nichts gesendet.",
    en = "Some entries of your list have expired. Nothing has been sent yet.",
  ),
  extra = { div { attributes["data-vg-expired"] = dead.joinToString(",") } },
)

/**
 * The one answer to every accepted `POST /request` (created, already asked, per-address limit) and to
 * the honeypot: it never tells whether the address asked before.
 */
internal fun checkInboxView(ui: UiLang, confirmHours: Long) = StatusView(
  Status.Ok,
  title = ui.t(de = "Bitte prüfe dein Postfach", en = "Please check your inbox"),
  message = ui.t(
    de = "Wenn die Adresse Nachrichten empfangen kann, ist ein Bestätigungslink unterwegs. Deine Anfrage zählt erst, wenn du sie bestätigst; der Link gilt $confirmHours Stunden. Mehrere Anfragen: bestätige zuerst die früheren Mails, die Zahl offener Anfragen pro Adresse ist begrenzt.",
    en = "If the address can receive messages, a confirmation link is on its way. Your request counts only once you confirm it; the link is valid for $confirmHours hours. Several requests at once: confirm the earlier mails first, the number of open requests per address is limited.",
  ),
  backLabel = another(ui),
  // Tells the script to empty its list; the same for every accepted outcome.
  extra = { div { attributes["data-vg-sent"] = "" } },
)

/** `VISITOR_MAIL_ENABLED` is off: requests and confirmations are paused, nothing is stored or changed. */
internal fun requestsPausedView(ui: UiLang) = StatusView(
  Status.Warn,
  title = ui.t(de = "Anfragen pausiert", en = "Requests paused"),
  message = ui.t(
    de = "Anfragen sind gerade pausiert. Bitte versuche es später erneut.",
    en = "Requests are paused right now. Please try again later.",
  ),
)

/**
 * A picked place could not be resolved (unavailable, lock busy, global limit, paused), in the pick flow:
 * the retry button posts the same pick to [action] again (`suggest.js` adopts the answer in place).
 */
private fun resolveFailedView(ui: UiLang, action: String, ref: OsmRef) = StatusView(
  Status.Warn,
  title = ui.t(de = "Vorübergehend nicht verfügbar", en = "Temporarily unavailable"),
  message = ui.t(
    de = "Dieser Eintrag lässt sich gerade nicht abrufen. Bitte versuche es in einigen Minuten erneut.",
    en = "We couldn't look up this place just now. Please try again in a few minutes.",
  ),
  extra = {
    form(action = ui.href(action), method = FormMethod.post, classes = "mb-3") {
      hiddenInput(name = "osm") { value = ref.code }
      button(type = ButtonType.submit, classes = "btn btn-primary") { +ui.t(de = "Erneut versuchen", en = "Try again") }
    }
  },
)
