package com.plantplate.plugins

import com.plantplate.i18n.Lang
import com.plantplate.i18n.UiLang
import com.plantplate.i18n.uiLang
import com.plantplate.outreach.LandingCounts
import com.plantplate.outreach.RecipientRepository
import com.plantplate.outreach.template.EnglishTemplate
import com.plantplate.outreach.template.GermanTemplate
import com.plantplate.outreach.template.preview
import io.ktor.server.application.*
import io.ktor.server.html.*
import io.ktor.server.routing.*
import kotlinx.html.*
import java.net.URI
import java.time.Duration

fun Application.configureTemplating(repo: RecipientRepository, suggestionsEnabled: Boolean, lookupTimeout: Duration) {
  routing {
    get("/") {
      val ui = call.uiLang()
      val counts = repo.landingCounts()
      call.respondHtml { landingPage(ui, counts, suggestionsEnabled = suggestionsEnabled, lookupTimeout = lookupTimeout) }
    }
  }
}

/**
 * `Origin` decides when present (`null` is refused: our own form never sends it); otherwise
 * `Referer`; with neither header the request is allowed.
 */
internal fun sameOrigin(origin: String?, referer: String?, publicHost: String): Boolean {
  val source = origin ?: referer ?: return true
  val host = runCatching { URI(source.trim()).host }.getOrNull() ?: return false
  return host.lowercase() == publicHost
}

private fun FlowContent.backLink(ui: UiLang) {
  p { a(href = ui.href("/"), classes = "btn btn-primary") { +ui.t(de = "Zurück", en = "Back") } }
}

internal enum class Status(val css: String) {
  Ok("vg-status-ok"),
  Warn("vg-status-warn"),
  Error("vg-status-error"),
}

/** One outcome of a flow: shown as a full page ([statusPage]) or, in the pick flow, as a fragment ([statusBody]). */
internal class StatusView(
  val status: Status,
  val title: String,
  val message: String,
  val heading: String = title,
  val extra: FlowContent.() -> Unit = {},
)

/**
 * A result page: a centred card with a status icon (drawn in CSS), the heading, the message,
 * optional [extra] content and a way back.
 */
internal fun HTML.statusPage(
  ui: UiLang,
  status: Status,
  title: String,
  message: String,
  heading: String = title,
  extra: FlowContent.() -> Unit = {},
) = statusPage(ui, StatusView(status, title, message, heading, extra))

internal fun HTML.statusPage(ui: UiLang, view: StatusView) = page(view.title, ui) { statusBody(ui, view) }

/** The result card itself; [back] adds the Back link (full page), else the retry button (fragment). */
internal fun FlowContent.statusBody(ui: UiLang, view: StatusView, back: Boolean = true) {
  section(classes = "vg-status ${view.status.css}") {
    div(classes = "vg-status-icon") { attributes["aria-hidden"] = "true" }
    h1(classes = "h3") { +view.heading }
    p(classes = "text-body-secondary mb-4") { +view.message }
    view.extra(this)
    if (back) backLink(ui) else retryButton(ui)
  }
}

/** Invisible to people, filled in by naive bots; the only inline style of the site. */
internal fun FlowContent.honeypot(ui: UiLang) {
  div(classes = "hp") {
    attributes["aria-hidden"] = "true"
    style = "position: absolute; left: -10000px; width: 1px; height: 1px; overflow: hidden;"
    label {
      +ui.t(de = "Website (leer lassen) ", en = "Website (leave empty) ")
      input(InputType.text, name = "website") {
        attributes["tabindex"] = "-1"
        autoComplete = "off"
      }
    }
  }
}

/**
 * The landing form re-shown after a picked suggestion could not be resolved (`POST /lookup` with
 * `osm`): [name] is the posted name if valid (else empty), city and country stay visible.
 */
internal data class LandingFallback(val name: String?)

/**
 * The form posts a restaurant's name, city and country to `/lookup` (with `?lang=` when chosen
 * explicitly, so the result pages stay in that language; the mail language is chosen per match on the
 * matches page, and on the pick result, not here), and the mail preview shows the UI language's template; the other one is folded into a
 * `<details>` block. With [fallback] the name is pre-filled, a notice asks for the town, and the
 * city/country wrapper (`#vg-place-fields`) carries `data-vg-reveal` so it stays shown. The hero shows
 * the three [counts]; the catalogue and no-reaction counts link to their lists. With [suggestionsEnabled]
 * the pick stage (`#vg-pick-stage`, hidden) follows the form: `suggest.js` posts a pick there and shows
 * the progress, then the server's fragment, in place; it aborts after [lookupTimeout] plus 5 s.
 */
internal fun HTML.landingPage(
  ui: UiLang,
  counts: LandingCounts,
  fallback: LandingFallback? = null,
  suggestionsEnabled: Boolean,
  lookupTimeout: Duration,
) = page("plant-plate.org", ui) {
  section(classes = "vg-hero vg-narrow") {
    h1 { +ui.t(de = "Jedes Restaurant mit klar gekennzeichneten pflanzlichen Optionen", en = "Every restaurant with clearly labeled plant-based options") }
    p(classes = "lead text-body-secondary mt-3") {
      +ui.t(
        de = "Das ist unsere Vision, und wir bauen sie Restaurant für Restaurant auf. Kennst du eins, das mitmachen sollte? Nenn uns den Namen, wir laden es herzlich ein.",
        en = "That's our vision, and we're building it one restaurant at a time. Know one that should join in? Tell us its name and we'll send a warm invitation.",
      )
    }
    // Three stat tiles: the value large, the label below; the list counts link to their lists.
    div(classes = "vg-stats") {
      stat(ui, "sent-count", counts.sent, href = null,
        one = ui.t(de = "Restaurant eingeladen", en = "restaurant invited"),
        many = ui.t(de = "Restaurants eingeladen", en = "restaurants invited"))
      stat(ui, "catalogue-count", counts.catalogue, href = "/catalogue",
        one = ui.t(de = "Betrieb im Verzeichnis", en = "business in the directory"),
        many = ui.t(de = "Betriebe im Verzeichnis", en = "businesses in the directory"))
      stat(ui, "no-reaction-count", counts.noReaction, href = "/no-reaction",
        one = ui.t(de = "Betrieb noch ohne Rückmeldung", en = "business yet to reply"),
        many = ui.t(de = "Betriebe noch ohne Rückmeldung", en = "businesses yet to reply"))
    }
  }
  form(action = ui.href("/lookup"), method = FormMethod.post, encType = FormEncType.applicationXWwwFormUrlEncoded, classes = "vg-form vg-narrow card card-body p-4 mb-5") {
    // Read by static/js/suggest.js: the endpoint and every visible string of the dropdown.
    attributes["data-vg-suggest"] = ui.href("/suggest")
    attributes["data-vg-msg-results"] = ui.t(de = "{n} Vorschläge, Auswahl mit den Pfeiltasten", en = "{n} suggestions, use the arrow keys to choose")
    attributes["data-vg-msg-none"] = ui.t(de = "Keine Vorschläge. Du kannst trotzdem suchen.", en = "No suggestions. You can still search.")
    attributes["data-vg-msg-fallback"] = ui.t(de = "Bitte gib auch den Ort an.", en = "Please also enter the town.")
    attributes["data-vg-msg-picked"] = ui.t(de = "Ausgewählt", en = "Selected")
    attributes["data-vg-msg-error"] = ui.t(de = "Die Suche ist fehlgeschlagen. Bitte versuche es erneut.", en = "The search failed. Please try again.")
    attributes["data-vg-country-ch"] = ui.t(de = "Schweiz", en = "Switzerland")
    attributes["data-vg-country-de"] = ui.t(de = "Deutschland", en = "Germany")
    if (fallback != null) {
      div(classes = "alert alert-warning") {
        role = "status"
        +fallbackNotice(ui)
      }
    }
    div(classes = "mb-3") {
      label(classes = "form-label") {
        htmlFor = "name"
        +ui.t(de = "Name des Restaurants", en = "Restaurant name")
      }
      div(classes = "vg-suggest") {
        input(InputType.text, name = "name", classes = "form-control form-control-lg") {
          id = "name"
          required = true
          maxLength = "100"
          autoComplete = "off"
          role = "combobox"
          attributes["aria-autocomplete"] = "list"
          attributes["aria-expanded"] = "false"
          attributes["aria-controls"] = "vg-suggest-list"
          fallback?.name?.let { value = it }
        }
        ul(classes = "vg-suggest-list") {
          id = "vg-suggest-list"
          role = "listbox"
          hidden = true
          attributes["aria-label"] = ui.t(de = "Vorschläge", en = "Suggestions")
        }
      }
      div(classes = "visually-hidden") {
        id = "vg-suggest-status"
        attributes["aria-live"] = "polite"
      }
      // A pick's OSM ref; always rendered empty, cleared again by the script on load.
      hiddenInput(name = "osm") { autoComplete = "off" }
    }
    div(classes = "row g-3 mb-3") {
      id = "vg-place-fields"
      if (fallback != null) attributes["data-vg-reveal"] = "true"
      div(classes = "col-sm-8") {
        label(classes = "form-label") {
          htmlFor = "city"
          +ui.t(de = "Ort", en = "Town or city")
        }
        input(InputType.text, name = "city", classes = "form-control form-control-lg") {
          id = "city"
          required = true
          maxLength = "80"
          autoComplete = "off"
        }
      }
      div(classes = "col-sm-4") {
        label(classes = "form-label") {
          htmlFor = "country"
          +ui.t(de = "Land", en = "Country")
        }
        select(classes = "form-select form-select-lg") {
          id = "country"
          name = "country"
          option { value = "CH"; selected = true; +ui.t(de = "Schweiz", en = "Switzerland") }
          option { value = "DE"; +ui.t(de = "Deutschland", en = "Germany") }
        }
      }
    }
    honeypot(ui)
    button(type = ButtonType.submit, classes = "btn btn-primary btn-lg w-100") { +ui.t(de = "Restaurant finden", en = "Find the restaurant") }
    p(classes = "vg-note text-center mt-3 mb-0") {
      +ui.t(de = "Ein freundlicher Anstoß: höchstens eine einzige E-Mail pro Restaurant.", en = "One friendly nudge: at most one e-mail per restaurant.")
    }
  }
  if (suggestionsEnabled) pickStage(ui, lookupTimeout)
  h2(classes = "h4 text-center mb-3") { +ui.t(de = "So einfach geht's", en = "How it works") }
  ol(classes = "vg-steps mb-5") {
    role = "list"
    for ((head, text) in listOf(
      ui.t(de = "Restaurant nennen", en = "Name it") to ui.t(de = "Namen eintippen und den Betrieb auswählen.", en = "Type the name and pick the place."),
      ui.t(de = "Wir übernehmen", en = "We take it from here") to ui.t(de = "Wir finden den Kontakt, ohne ihn anzuzeigen.", en = "We find the contact without showing it."),
      ui.t(de = "Einladung geht raus", en = "The invitation goes out") to ui.t(de = "Eine freundliche E-Mail, ein einziges Mal.", en = "One friendly e-mail, just once."),
    )) {
      li {
        strong { +head }
        +text
      }
    }
  }
  section(classes = "vg-vision vg-narrow mb-5") {
    h2(classes = "h3") { +ui.t(de = "Pflanzlich essen, ganz selbstverständlich", en = "Plant-based, made easy") }
    p(classes = "lead") {
      +ui.t(
        de = "Wir stellen uns eine Welt vor, in der jedes Restaurant pflanzliche Optionen anbietet und klar kennzeichnet. Auf jeder Karte findest du etwas Passendes, ohne Suchen und ohne Nachfragen.",
        en = "We picture a world where every restaurant offers plant-based options and labels them clearly. You'd find something great on every menu, with no digging and no asking.",
      )
    }
    ul(classes = "vg-points") {
      for ((head, text) in listOf(
        ui.t(de = "Für Gäste", en = "For guests") to ui.t(de = "Du siehst sofort, was pflanzlich ist.", en = "See at a glance what's plant-based."),
        ui.t(de = "Für Restaurants", en = "For restaurants") to ui.t(de = "Neue Gäste und zufriedene Stammgäste.", en = "New guests and happy regulars."),
        ui.t(de = "Für uns alle", en = "For all of us") to ui.t(de = "Genuss, der Klima und Umwelt schont.", en = "Great food that's kinder to the planet."),
      )) {
        li {
          strong { +head }
          +text
        }
      }
    }
    a(href = ui.href("/catalogue"), classes = "btn btn-outline-primary") { +ui.t(de = "Zum Verzeichnis", en = "Browse the directory") }
  }
  h2(classes = "h4 text-center mb-3") { +ui.t(de = "Unsere Einladung im Wortlaut", en = "Our invitation, word for word") }
  val (shown, other) = when (ui.lang) {
    Lang.DE -> GermanTemplate to EnglishTemplate
    Lang.EN -> EnglishTemplate to GermanTemplate
  }
  div(classes = "vg-narrow") {
    preview(shown, ui.lang)
    details(classes = "mt-3") {
      summary { +ui.t(de = "Die E-Mail auf Englisch anzeigen", en = "Show the e-mail in German") }
      div(classes = "mt-3") { preview(other, ui.lang) }
    }
  }
  if (suggestionsEnabled) script(src = StaticAssets.url("js/suggest.js")) { defer = true }
}

/** Where `suggest.js` shows a pick in place: the progress while it is looked up, then the server's fragment. */
private fun FlowContent.pickStage(ui: UiLang, lookupTimeout: Duration) {
  div(classes = "vg-pick-stage vg-narrow mb-5") {
    id = "vg-pick-stage"
    hidden = true
    attributes["tabindex"] = "-1"
    // The client gives up a little after the server's own lookup budget.
    attributes["data-vg-pick-timeout-ms"] = lookupTimeout.plusSeconds(5).toMillis().toString()
    div(classes = "vg-form card card-body p-4") {
      id = "vg-pick-progress"
      label(classes = "form-label") {
        htmlFor = "vg-pick-bar"
        +ui.t(de = "Wir suchen die Kontaktadresse …", en = "Looking up the contact address …")
      }
      progress(classes = "vg-progress") {
        id = "vg-pick-bar"
        max = "100"
        value = "0"
      }
    }
    div(classes = "visually-hidden") {
      id = "vg-pick-status"
      role = "status"
      attributes["aria-live"] = "polite"
    }
    div(classes = "vg-form card card-body p-4") {
      id = "vg-pick-result"
      hidden = true
    }
  }
}

/** Why a picked place could not be resolved: on the landing fallback and on the pick flow's 503 fragment. */
internal fun fallbackNotice(ui: UiLang) = ui.t(
  de = "Dieser Eintrag lässt sich gerade nicht abrufen. Bitte gib den Ort ein und suche erneut.",
  en = "We couldn't look up this place just now. Please enter the town and search again.",
)

/** One stat tile: [count] (element id [id]) and its label, [one] for 1 else [many]; a link to [href] if given. */
private fun FlowContent.stat(ui: UiLang, id: String, count: Long, href: String?, one: String, many: String) {
  val body: FlowContent.() -> Unit = {
    span(classes = "vg-stat-value") { this.id = id; +count.toString() }
    span(classes = "vg-stat-label") { +(if (count == 1L) one else many) }
  }
  if (href != null) a(href = ui.href(href), classes = "vg-stat vg-stat-link") { body() } else div(classes = "vg-stat") { body() }
}

internal fun queuedView(ui: UiLang) = StatusView(
  Status.Ok,
  title = ui.t(de = "Danke", en = "Thank you"),
  heading = ui.t(de = "Danke!", en = "Thank you!"),
  message = ui.t(de = "Deine Einladung ist vorgemerkt. Die E-Mail wird genau einmal versendet.", en = "Your invitation is queued. The e-mail will be sent exactly once."),
)

internal fun alreadyContactedView(ui: UiLang) = StatusView(
  Status.Warn,
  title = ui.t(de = "Bereits angeschrieben", en = "Already contacted"),
  message = ui.t(
    de = "An diese Adresse ist bereits eine Einladung vorgemerkt oder versendet. Jede Adresse erhält " +
      "nur eine einzige E-Mail, darum schreiben wir nicht erneut.",
    en = "An invitation to this address is already queued or sent. Each address gets only one e-mail, " +
      "so we will not write again.",
  ),
)

internal fun queueFullView(ui: UiLang) = StatusView(
  Status.Warn,
  title = ui.t(de = "Tageslimit erreicht", en = "Daily limit reached"),
  message = ui.t(
    de = "Für heute nehmen wir keine weiteren Einladungen an. Bitte versuche es morgen wieder.",
    en = "We can't accept any more invitations today. Please try again tomorrow.",
  ),
)

internal fun forbiddenView(ui: UiLang) = StatusView(
  Status.Error,
  title = ui.t(de = "Nicht erlaubt", en = "Not allowed"),
  message = ui.t(de = "Bitte verwende das Formular auf dieser Website.", en = "Please use the form on this website."),
)

internal fun HTML.forbiddenPage(ui: UiLang) = statusPage(ui, forbiddenView(ui))

internal fun tooManyRequestsView(ui: UiLang) = StatusView(
  Status.Warn,
  title = ui.t(de = "Zu viele Anfragen", en = "Too many requests"),
  message = ui.t(de = "Bitte versuche es später erneut.", en = "Please try again later."),
)

internal fun unavailableView(ui: UiLang) = StatusView(
  Status.Warn,
  title = ui.t(de = "Vorübergehend nicht verfügbar", en = "Temporarily unavailable"),
  message = ui.t(de = "Bitte versuche es in einigen Minuten erneut.", en = "Please try again in a few minutes."),
)
