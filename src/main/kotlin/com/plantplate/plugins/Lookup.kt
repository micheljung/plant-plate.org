package com.plantplate.plugins

import com.plantplate.config.AppConfig
import com.plantplate.discovery.LookupOutcome
import com.plantplate.discovery.Match
import com.plantplate.discovery.NameLookup
import com.plantplate.discovery.OsmRef
import com.plantplate.discovery.PendingLookups
import com.plantplate.discovery.PendingMatch
import com.plantplate.discovery.storableUrl
import com.plantplate.i18n.UiLang
import com.plantplate.i18n.uiLang
import com.plantplate.outreach.Business
import com.plantplate.outreach.RecipientRepository
import com.plantplate.outreach.RequestRepository
import com.plantplate.outreach.SubmitResult
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.*
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.html.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI
import java.time.Clock

/** The mail languages, in display order; [languages] is the same as a set. */
private val mailLanguages = listOf("de", "en")
private val languages = mailLanguages.toSet()

/**
 * The public intake: `POST /lookup` resolves a picked suggestion, the `osm` field (e.g. `N123`), through
 * [NameLookup.resolve]; the posted name is ignored. Without a pick (`osm` missing or empty, e.g. a
 * submit without the script) or with an unparseable ref it answers 400 "please pick a suggestion" and
 * stores nothing; a failed resolve answers 503 "temporarily unavailable". There is no search by name.
 * The pick is the visitor's confirmation: with a language hint ([Match.languageHint]) the found
 * address is queued at once through [RecipientRepository.submit]; without one the only question left
 * is the mail language, whose buttons post the pending lookup ([PendingLookups], a random id spent by
 * the first confirm) to `POST /confirm`.
 *
 * With the `X-VG-Fragment` request header (the script's pick) `/lookup`, `/confirm` and their error pages
 * answer an HTML fragment (no shell, `Vary: X-VG-Fragment`) instead of the full page. `/confirm` requires
 * a `language` (`de` or `en`), checked before the lookup is spent, so an invalid one counts as `invalid`
 * and the visitor can retry.
 *
 * Metrics carry outcome labels only: `lookup_total{outcome}` (only `no_pick`), `lookup_resolve_total{outcome}`
 * and `lookup_confirm_total{outcome}`. Nothing about the query, the places or the addresses is logged.
 */
fun Application.configureLookup(
  config: AppConfig,
  repo: RecipientRepository,
  requests: RequestRepository,
  lookup: NameLookup,
  pending: PendingLookups,
  clock: Clock,
  registry: MeterRegistry,
) {
  val publicHost = URI(config.publicBaseUrl).host.lowercase()
  fun counted(outcome: String) = Counter.builder("lookup").tag("outcome", outcome).register(registry).increment()
  fun resolveCounted(outcome: String) = Counter.builder("lookup.resolve").tag("outcome", outcome).register(registry).increment()
  fun confirmCounted(outcome: String) = Counter.builder("lookup.confirm").tag("outcome", outcome).register(registry).increment()

  // A pick queued at once pays like a confirm: RATE_LIMIT_PER_HOUR per client, its own bucket.
  val pickQueueBudget = ClientBudget(config.rateLimitPerHour, clock)

  /**
   * The one queueing path (unique address, daily cap): its status and result view. Counted as a
   * confirm; a pick queued at once ([pick]) carries a `pick_` prefix on the outcome.
   */
  suspend fun ApplicationCall.queue(match: PendingMatch, language: String, pick: Boolean = false): Pair<HttpStatusCode, StatusView> {
    val ui = uiLang()
    fun count(outcome: String) = confirmCounted(if (pick) "pick_$outcome" else outcome)
    val business = Business(match.osmId, match.name, match.city, match.website)
    return when (repo.submit(match.address, language, business = business)) {
      SubmitResult.Queued -> {
        count("queued")
        HttpStatusCode.OK to queuedView(ui)
      }
      SubmitResult.AlreadyContacted -> {
        count("already_contacted")
        HttpStatusCode.OK to alreadyContactedView(ui)
      }
      SubmitResult.QueueCapReached -> {
        count("queue_full")
        HttpStatusCode.ServiceUnavailable to queueFullView(ui)
      }
    }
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
          if (requests.countConfirmedSince(RecipientRepository.utcDayStart(clock.millis())) >= config.dailyQueueCap) {
            resolveCounted("queue_full")
            return@post call.respondStatus(HttpStatusCode.ServiceUnavailable, ui, queueFullView(ui))
          }
          when (val outcome = lookup.resolve(ref)) {
            is LookupOutcome.Found -> {
              resolveCounted("found")
              // The pick was the visitor's confirmation: one object, so one match.
              val match = outcome.matches.first()
              val pendingMatch = match.pending()
              // Queued at once only with positive same-origin evidence (`sameOrigin` lets a request
              // without Origin and Referer through; here no lookup id guards the write) and within
              // the client's queue budget; otherwise the language question, through `/confirm`.
              val language = match.languageHint?.takeIf { it in languages && call.provenSameOrigin() }
              if (language != null) {
                if (!pickQueueBudget.tryCharge(call.request.origin.remoteAddress)) {
                  confirmCounted("pick_rate_limited")
                  return@post call.respondStatus(HttpStatusCode.TooManyRequests, ui, tooManyRequestsView(ui))
                }
                val (status, view) = call.queue(pendingMatch, language, pick = true)
                return@post call.respondStatus(status, ui, view)
              }
              // No language signal: the one question left, answered through `/confirm`.
              val id = pending.put(listOf(pendingMatch))
              call.respondView(
                full = { languagePage(ui, match, id) },
                fragment = {
                  languageBody(ui, match, id)
                  retryButton(ui, primary = false)
                },
              )
            }
            is LookupOutcome.NotFound -> {
              resolveCounted(if (outcome.websites.isEmpty()) "not_found" else "not_found_website")
              call.respondStatus(ui = ui, view = notFoundView(ui, outcome.websites, outcome.incomplete))
            }
            LookupOutcome.Unavailable, LookupOutcome.LockBusy, LookupOutcome.GlobalLimited, LookupOutcome.Paused -> {
              resolveCounted(failureLabel(outcome))
              call.respondStatus(HttpStatusCode.ServiceUnavailable, ui, resolveFailedView(ui))
            }
          }
        }
      }
    }
    rateLimit(SubmitRateLimit) {
      post("/confirm") {
        val ui = call.uiLang()
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val params = call.receiveParameters()
        // 1. Honeypot: a bot gets exactly the queued page and nothing happens.
        if (!params["website"].isNullOrEmpty()) return@post call.respondStatus(ui = ui, view = queuedView(ui))
        // 2. Origin/Referer; a fragment only for a same-origin fetch.
        if (!sameOrigin(call.request.headers[HttpHeaders.Origin], call.request.headers[HttpHeaders.Referrer], publicHost) ||
          !call.fragmentSiteAllowed()
        ) {
          return@post call.respondStatus(HttpStatusCode.Forbidden, ui, forbiddenView(ui))
        }
        // 3. The language is checked first, so a malformed post does not spend the lookup.
        val language = params["language"]?.takeIf { it in languages }
        if (language == null) {
          confirmCounted("invalid")
          return@post call.respondStatus(HttpStatusCode.BadRequest, ui, languageInvalidView(ui))
        }
        // 4. The lookup is spent here, whatever follows (a bad index included).
        val entry = pending.take(params["lookup"])
        val match = params["match"]?.toIntOrNull()?.let { entry?.matches?.getOrNull(it) }
        if (entry == null || match == null) {
          confirmCounted("expired")
          return@post call.respondStatus(HttpStatusCode.BadRequest, ui, expiredView(ui))
        }
        // 5. The queueing step shared with a pick whose language is known.
        val (status, view) = call.queue(match, language)
        call.respondStatus(status, ui, view)
      }
    }
  }
}

/**
 * The request shows where it came from: an Origin or Referer header (which [sameOrigin] has already
 * matched against the public host) or `Sec-Fetch-Site: same-origin`.
 */
private fun ApplicationCall.provenSameOrigin(): Boolean =
  request.headers[HttpHeaders.Origin] != null || request.headers[HttpHeaders.Referrer] != null ||
    request.headers["Sec-Fetch-Site"] == "same-origin"

/** The match as it waits for its confirm: the city from OSM (`addr:city`, else none), the website by rule W. */
private fun Match.pending() = PendingMatch(address, osmId, name, place, storableUrl(website))

private fun failureLabel(outcome: LookupOutcome): String = when (outcome) {
  LookupOutcome.LockBusy -> "lock_busy"
  LookupOutcome.GlobalLimited -> "global_limited"
  LookupOutcome.Paused -> "paused"
  else -> "unavailable"
}

private fun FlowContent.newSearchLink(ui: UiLang) {
  p { a(href = ui.href("/"), classes = "btn btn-outline-secondary") { +ui.t(de = "Neue Suche", en = "New search") } }
}

/** The endonym of a mail language, whatever the UI language. */
private fun endonym(code: String) = if (code == "de") "Deutsch" else "English"

/** A picked place without a language signal, as a full page (the pick posted without the script's stage). */
private fun HTML.languagePage(ui: UiLang, match: Match, id: String) =
  page(ui.t(de = "Sprache wählen", en = "Choose the language"), ui) {
    section(classes = "vg-narrow") {
      div(classes = "card vg-match card-body p-4 mb-3") { languageBody(ui, match, id) }
      newSearchLink(ui)
    }
  }

/**
 * The one question left after a pick: the mail language, as one button per language (endonyms),
 * each posting the pending lookup to `/confirm`. The picked name and place stay visible.
 */
private fun FlowContent.languageBody(ui: UiLang, match: Match, id: String) {
  h1(classes = "h3 mb-2") { +ui.t(de = "In welcher Sprache sollen wir schreiben?", en = "Which language should we write in?") }
  p(classes = "fw-semibold mb-0") { +match.name }
  val where = listOfNotNull(match.street, match.place).joinToString(", ")
  if (where.isNotEmpty()) p(classes = "text-body-secondary mb-0") { +where }
  match.websiteHost?.let { p(classes = "small text-body-secondary mb-0") { +it } }
  p(classes = "text-body-secondary mt-3") {
    +ui.t(
      de = "Die Sprache des Betriebs konnten wir nicht sicher erkennen.",
      en = "We could not reliably tell which language this place uses.",
    )
  }
  form(action = ui.href("/confirm"), method = FormMethod.post, encType = FormEncType.applicationXWwwFormUrlEncoded) {
    hiddenInput(name = "lookup") { value = id }
    hiddenInput(name = "match") { value = "0" }
    div(classes = "d-flex flex-wrap gap-2 mb-3") {
      // The UI language first.
      for (code in mailLanguages.sortedBy { it != ui.lang.code }) {
        button(type = ButtonType.submit, name = "language", classes = "btn btn-primary btn-lg flex-fill") {
          value = code
          attributes["lang"] = code
          +endonym(code)
        }
      }
    }
    honeypot(ui)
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
    de = "Bitte wähle die Sprache der E-Mail und sende die Einladung erneut.",
    en = "Please choose the language of the e-mail and send the request again.",
  ),
)

private fun expiredView(ui: UiLang) = StatusView(
  Status.Error,
  title = ui.t(de = "Suche abgelaufen", en = "Search expired"),
  message = ui.t(
    de = "Diese Suche ist abgelaufen, ungültig oder wurde bereits verwendet. Bitte suche erneut.",
    en = "This search has expired, is invalid or has already been used. Please search again.",
  ),
)

/** A picked place could not be resolved (unavailable, lock busy, global limit, paused), in the pick flow. */
private fun resolveFailedView(ui: UiLang) = StatusView(
  Status.Warn,
  title = ui.t(de = "Vorübergehend nicht verfügbar", en = "Temporarily unavailable"),
  message = ui.t(
    de = "Dieser Eintrag lässt sich gerade nicht abrufen. Bitte versuche es in einigen Minuten erneut.",
    en = "We couldn't look up this place just now. Please try again in a few minutes.",
  ),
)
