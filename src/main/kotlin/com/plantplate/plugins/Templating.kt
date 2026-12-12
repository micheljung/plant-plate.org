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
    h1 { +ui.t(de = "Bitten wir alle Restaurants um vegane Menüs", en = "Let's ask all restaurants to offer vegan menus") }
    p(classes = "lead text-body-secondary mt-3") {
      +ui.t(
        de = "Geben Sie den Namen eines Restaurants ein und wählen Sie es aus. Wir suchen die Kontaktadresse heraus und schicken eine freundliche, einmalige Anfrage.",
        en = "Type a restaurant's name and pick it. We'll look up its contact address and send a single, friendly request.",
      )
    }
    div(classes = "d-flex flex-wrap justify-content-center gap-2") {
      span(classes = "vg-counter") {
        span(classes = "badge text-bg-success") { id = "sent-count"; +counts.sent.toString() }
        +" "
        +plural(counts.sent, ui.t(de = "Restaurant angeschrieben", en = "restaurant contacted"), ui.t(de = "Restaurants angeschrieben", en = "restaurants contacted"))
      }
      span(classes = "vg-counter") {
        a(href = ui.href("/catalogue")) {
          span(classes = "badge text-bg-success") { id = "catalogue-count"; +counts.catalogue.toString() }
          +" "
          +plural(
            counts.catalogue,
            ui.t(de = "Betrieb im veganen Verzeichnis", en = "business in the vegan directory"),
            ui.t(de = "Betriebe im veganen Verzeichnis", en = "businesses in the vegan directory"),
          )
        }
      }
      span(classes = "vg-counter") {
        a(href = ui.href("/no-reaction")) {
          span(classes = "badge text-bg-success") { id = "no-reaction-count"; +counts.noReaction.toString() }
          +" "
          +plural(
            counts.noReaction,
            ui.t(de = "Betrieb ohne Rückmeldung", en = "business without a reply"),
            ui.t(de = "Betriebe ohne Rückmeldung", en = "businesses without a reply"),
          )
        }
      }
    }
  }
  form(action = ui.href("/lookup"), method = FormMethod.post, encType = FormEncType.applicationXWwwFormUrlEncoded, classes = "vg-form vg-narrow card card-body p-4 mb-5") {
    // Read by static/js/suggest.js: the endpoint and every visible string of the dropdown.
    attributes["data-vg-suggest"] = ui.href("/suggest")
    attributes["data-vg-msg-results"] = ui.t(de = "{n} Vorschläge, Auswahl mit den Pfeiltasten", en = "{n} suggestions, use the arrow keys to choose")
    attributes["data-vg-msg-none"] = ui.t(de = "Keine Vorschläge. Sie können trotzdem suchen.", en = "No suggestions. You can still search.")
    attributes["data-vg-msg-fallback"] = ui.t(de = "Bitte geben Sie auch den Ort an.", en = "Please also enter the town.")
    attributes["data-vg-msg-picked"] = ui.t(de = "Ausgewählt", en = "Selected")
    attributes["data-vg-msg-error"] = ui.t(de = "Die Suche ist fehlgeschlagen. Bitte versuchen Sie es erneut.", en = "The search failed. Please try again.")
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
    button(type = ButtonType.submit, classes = "btn btn-primary btn-lg w-100") { +ui.t(de = "Suchen", en = "Search") }
    p(classes = "vg-note text-center mt-3 mb-0") {
      +ui.t(de = "Jedes Restaurant erhält höchstens eine E-Mail von uns.", en = "Each restaurant gets at most one e-mail from us.")
    }
  }
  if (suggestionsEnabled) pickStage(ui, lookupTimeout)
  h2(classes = "h4 text-center mb-3") { +ui.t(de = "So funktioniert es", en = "How it works") }
  ol(classes = "vg-steps mb-5") {
    role = "list"
    for (step in listOf(
      ui.t(de = "Namen des Restaurants eingeben und den passenden Treffer wählen", en = "Enter the restaurant's name and pick the right match"),
      ui.t(de = "Sprache der E-Mail prüfen und die Anfrage senden", en = "Check the language of the e-mail and send the request"),
      ui.t(de = "Wir schicken dem Restaurant einmalig die E-Mail unten", en = "We send the restaurant the e-mail below, just once"),
    )) {
      li { +step }
    }
  }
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
  if (suggestionsEnabled) script(src = "/static/js/suggest.js") { defer = true }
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
  de = "Dieser Eintrag lässt sich gerade nicht abrufen. Bitte geben Sie den Ort ein und suchen Sie erneut.",
  en = "We couldn't look up this place just now. Please enter the town and search again.",
)

/** [one] for a count of 1, else [many] (German and English agree on this rule). */
private fun plural(count: Long, one: String, many: String) = if (count == 1L) one else many

internal fun queuedView(ui: UiLang) = StatusView(
  Status.Ok,
  title = ui.t(de = "Danke", en = "Thank you"),
  heading = ui.t(de = "Danke!", en = "Thank you!"),
  message = ui.t(de = "Ihre Anfrage ist vorgemerkt. Die E-Mail wird genau einmal versendet.", en = "Your request is queued. The e-mail will be sent exactly once."),
)

internal fun alreadyContactedView(ui: UiLang) = StatusView(
  Status.Warn,
  title = ui.t(de = "Bereits angeschrieben", en = "Already contacted"),
  message = ui.t(
    de = "An diese Adresse ist bereits eine Anfrage vorgemerkt oder versendet. Jede Adresse erhält " +
      "nur eine einzige E-Mail, darum schreiben wir nicht erneut.",
    en = "A request to this address is already queued or sent. Each address gets only one e-mail, " +
      "so we will not write again.",
  ),
)

internal fun queueFullView(ui: UiLang) = StatusView(
  Status.Warn,
  title = ui.t(de = "Tageslimit erreicht", en = "Daily limit reached"),
  message = ui.t(
    de = "Für heute nehmen wir keine weiteren Anfragen an. Bitte versuchen Sie es morgen wieder.",
    en = "We can't accept any more requests today. Please try again tomorrow.",
  ),
)

internal fun forbiddenView(ui: UiLang) = StatusView(
  Status.Error,
  title = ui.t(de = "Nicht erlaubt", en = "Not allowed"),
  message = ui.t(de = "Bitte verwenden Sie das Formular auf dieser Website.", en = "Please use the form on this website."),
)

internal fun HTML.forbiddenPage(ui: UiLang) = statusPage(ui, forbiddenView(ui))

internal fun tooManyRequestsView(ui: UiLang) = StatusView(
  Status.Warn,
  title = ui.t(de = "Zu viele Anfragen", en = "Too many requests"),
  message = ui.t(de = "Bitte versuchen Sie es später erneut.", en = "Please try again later."),
)

internal fun unavailableView(ui: UiLang) = StatusView(
  Status.Warn,
  title = ui.t(de = "Vorübergehend nicht verfügbar", en = "Temporarily unavailable"),
  message = ui.t(de = "Bitte versuchen Sie es in einigen Minuten erneut.", en = "Please try again in a few minutes."),
)
