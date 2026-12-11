package com.vegangastro.plugins

import com.vegangastro.config.AppConfig
import com.vegangastro.discovery.Country
import com.vegangastro.discovery.LookupOutcome
import com.vegangastro.discovery.Match
import com.vegangastro.discovery.NameLookup
import com.vegangastro.discovery.PendingLookups
import com.vegangastro.discovery.PlaceName
import com.vegangastro.discovery.RestaurantName
import com.vegangastro.i18n.UiLang
import com.vegangastro.i18n.uiLang
import com.vegangastro.outreach.RecipientRepository
import com.vegangastro.outreach.SubmitResult
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.html.*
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

private val languages = setOf("de", "en")

/**
 * The public intake: `POST /lookup` searches a restaurant by name, city and country ([NameLookup])
 * and shows up to five matches without their addresses; the found addresses wait in [PendingLookups]
 * under a random id that each match's form posts to `POST /confirm`, which queues the chosen one
 * through [RecipientRepository.submit]. One confirm per lookup: the id is spent by the first one.
 *
 * Metrics carry outcome labels only: `lookup_total{outcome}` and `lookup_confirm_total{outcome}`.
 * Nothing about the query, the places or the addresses is logged.
 */
fun Application.configureLookup(
  config: AppConfig,
  repo: RecipientRepository,
  lookup: NameLookup,
  pending: PendingLookups,
  clock: Clock,
  registry: MeterRegistry,
) {
  val publicHost = URI(config.publicBaseUrl).host.lowercase()
  fun counted(outcome: String) = Counter.builder("lookup").tag("outcome", outcome).register(registry).increment()
  fun confirmCounted(outcome: String) = Counter.builder("lookup.confirm").tag("outcome", outcome).register(registry).increment()

  routing {
    // Per-IP outermost: a client over its own limit is stopped before it spends its network's tokens.
    rateLimit(LookupRateLimit) {
      rateLimit(LookupNetRateLimit) {
        post("/lookup") {
          val ui = call.uiLang()
          call.response.header(HttpHeaders.CacheControl, "no-store")
          val params = call.receiveParameters()
          // 1. Honeypot: a bot gets exactly the page of an empty search and nothing happens.
          if (!params["website"].isNullOrEmpty()) return@post call.respondHtml { notFoundPage(ui, emptyList(), incomplete = false) }
          // 2. Origin/Referer.
          if (!sameOrigin(call.request.headers[HttpHeaders.Origin], call.request.headers[HttpHeaders.Referrer], publicHost)) {
            return@post call.respondHtml(HttpStatusCode.Forbidden) { forbiddenPage(ui) }
          }
          // 3. Validation; the input is never echoed.
          val name = RestaurantName.normalize(params["name"])
          val city = PlaceName.normalize(params["city"])
          val country = Country.fromIso(params["country"])
          val language = params["language"]?.takeIf { it in languages }
          if (name == null || city == null || country == null || language == null) {
            counted("invalid")
            return@post call.respondHtml(HttpStatusCode.BadRequest) { lookupInvalidPage(ui) }
          }
          // 4. Nothing can be queued today: no Overpass request either.
          if (repo.countCreatedSince(RecipientRepository.utcDayStart(clock.millis())) >= config.dailyQueueCap) {
            counted("queue_full")
            return@post call.respondHtml(HttpStatusCode.ServiceUnavailable) { queueFullPage(ui) }
          }
          // 5. The search.
          when (val outcome = lookup.lookup(country, city, name)) {
            is LookupOutcome.Found -> {
              val id = pending.put(language, outcome.matches.map { it.address })
              counted("found")
              call.respondHtml { matchesPage(ui, outcome.matches, id) }
            }
            is LookupOutcome.NotFound -> {
              counted("not_found")
              call.respondHtml { notFoundPage(ui, outcome.websites, outcome.incomplete) }
            }
            LookupOutcome.Unavailable, LookupOutcome.LockBusy, LookupOutcome.GlobalLimited, LookupOutcome.Paused -> {
              counted(
                when (outcome) {
                  LookupOutcome.LockBusy -> "lock_busy"
                  LookupOutcome.GlobalLimited -> "global_limited"
                  LookupOutcome.Paused -> "paused"
                  else -> "unavailable"
                },
              )
              call.respondHtml(HttpStatusCode.ServiceUnavailable) { unavailablePage(ui) }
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
        if (!params["website"].isNullOrEmpty()) return@post call.respondHtml { queuedPage(ui) }
        // 2. Origin/Referer.
        if (!sameOrigin(call.request.headers[HttpHeaders.Origin], call.request.headers[HttpHeaders.Referrer], publicHost)) {
          return@post call.respondHtml(HttpStatusCode.Forbidden) { forbiddenPage(ui) }
        }
        // 3. The lookup is spent here, whatever follows (a bad index included).
        val entry = pending.take(params["lookup"])
        val address = params["match"]?.toIntOrNull()?.let { entry?.addresses?.getOrNull(it) }
        if (entry == null || address == null) {
          confirmCounted("expired")
          return@post call.respondHtml(HttpStatusCode.BadRequest) { expiredPage(ui) }
        }
        // 4. The one queueing path: unique address, daily cap.
        when (repo.submit(address, entry.language)) {
          SubmitResult.Queued -> {
            confirmCounted("queued")
            call.respondHtml { queuedPage(ui) }
          }
          SubmitResult.AlreadyContacted -> {
            confirmCounted("already_contacted")
            call.respondHtml { alreadyContactedPage(ui) }
          }
          SubmitResult.QueueCapReached -> {
            confirmCounted("queue_full")
            call.respondHtml(HttpStatusCode.ServiceUnavailable) { queueFullPage(ui) }
          }
        }
      }
    }
  }
}

/** One card per match: name, street and town, the website host as text, and its own confirm form. */
private fun HTML.matchesPage(ui: UiLang, matches: List<Match>, id: String) =
  page(ui.t(de = "Treffer", en = "Matches"), ui) {
    section(classes = "vg-narrow") {
      h1(classes = "h3 mb-3") { +ui.t(de = "Welches ist es?", en = "Which one is it?") }
      p(classes = "text-body-secondary") {
        +ui.t(
          de = "Pro Suche lässt sich ein Treffer bestätigen. Die gefundene Adresse zeigen wir nicht an.",
          en = "You can confirm one match per search. We do not show the address we found.",
        )
      }
      matches.forEachIndexed { index, match ->
        div(classes = "card mb-3") {
          div(classes = "card-body") {
            h2(classes = "h5 card-title") { +match.name }
            val where = listOfNotNull(match.street, match.place).joinToString(", ")
            if (where.isNotEmpty()) p(classes = "card-text mb-1") { +where }
            match.websiteHost?.let { p(classes = "card-text small text-body-secondary") { +it } }
            form(action = ui.href("/confirm"), method = FormMethod.post, encType = FormEncType.applicationXWwwFormUrlEncoded) {
              hiddenInput(name = "lookup") { value = id }
              hiddenInput(name = "match") { value = index.toString() }
              honeypot(ui)
              button(type = ButtonType.submit, classes = "btn btn-primary") { +ui.t(de = "Diesen bestätigen", en = "Confirm this one") }
            }
          }
        }
      }
      p { a(href = ui.href("/"), classes = "btn btn-outline-secondary") { +ui.t(de = "Neue Suche", en = "New search") } }
    }
  }

/**
 * No usable match. Up to three [websites] (http/https, from OSM) are linked for their contact
 * forms; [incomplete] adds a line when some websites did not answer in time.
 */
internal fun HTML.notFoundPage(ui: UiLang, websites: List<String>, incomplete: Boolean) = statusPage(
  ui, Status.Warn,
  title = ui.t(de = "Nichts gefunden", en = "Nothing found"),
  message = ui.t(
    de = "Für diesen Namen an diesem Ort haben wir keine Kontaktadresse gefunden.",
    en = "We found no contact address for this name in this town.",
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
        de = "Einige Websites haben nicht rechtzeitig geantwortet; ein späterer Versuch kann helfen.",
        en = "Some websites did not answer in time; you can try again later.",
      )
    }
  }
}

private fun HTML.lookupInvalidPage(ui: UiLang) = statusPage(
  ui, Status.Error,
  title = ui.t(de = "Ungültige Eingabe", en = "Invalid input"),
  message = ui.t(
    de = "Bitte einen Namen (bis 100 Zeichen: Buchstaben, Ziffern, Leerzeichen und & ' . , / ( ) + -) und einen Ort " +
      "(nur Buchstaben) eingeben und Land und Sprache wählen.",
    en = "Please enter a name (up to 100 characters: letters, digits, spaces and & ' . , / ( ) + -) and a town " +
      "(letters only), and choose a country and a language.",
  ),
)

private fun HTML.expiredPage(ui: UiLang) = statusPage(
  ui, Status.Error,
  title = ui.t(de = "Suche abgelaufen", en = "Search expired"),
  message = ui.t(
    de = "Diese Suche ist abgelaufen, ungültig oder wurde schon verwendet. Bitte erneut suchen.",
    en = "This search has expired, is invalid or was already used. Please search again.",
  ),
)
