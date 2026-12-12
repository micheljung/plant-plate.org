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

fun Application.configureTemplating(repo: RecipientRepository, suggestionsEnabled: Boolean) {
  routing {
    get("/") {
      val ui = call.uiLang()
      val counts = repo.landingCounts()
      call.respondHtml { landingPage(ui, counts, suggestionsEnabled = suggestionsEnabled) }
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
) =
  page(title, ui) {
    section(classes = "vg-status ${status.css}") {
      div(classes = "vg-status-icon") { attributes["aria-hidden"] = "true" }
      h1(classes = "h3") { +heading }
      p(classes = "text-body-secondary mb-4") { +message }
      extra()
      backLink(ui)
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
 * explicitly, so the result pages stay in that language); the mail-language select starts at the UI
 * language, and the mail preview shows the UI language's template; the other one is folded into a
 * `<details>` block. With [fallback] the name is pre-filled, a notice asks for the town, and the
 * city/country wrapper (`#vg-place-fields`) carries `data-vg-reveal` so it stays shown. The hero shows
 * the three [counts]; the catalogue and no-reaction counts link to their lists.
 */
internal fun HTML.landingPage(ui: UiLang, counts: LandingCounts, fallback: LandingFallback? = null, suggestionsEnabled: Boolean) = page("plant-plate.org", ui) {
  section(classes = "vg-hero vg-narrow") {
    h1 { +ui.t(de = "Bitten wir alle Restaurants, vegane Menüs anzubieten", en = "Let's ask all restaurants to offer vegan menus") }
    p(classes = "lead text-body-secondary mt-3") {
      +ui.t(
        de = "Geben Sie den Namen des Restaurants ein und wählen Sie es aus. Wir finden seine Kontaktadresse und senden ihm eine freundliche, einmalige Anfrage.",
        en = "Type the restaurant's name and pick it. We'll find its contact address and send it one friendly, one-time request.",
      )
    }
    div(classes = "d-flex flex-wrap justify-content-center gap-2") {
      span(classes = "vg-counter") {
        span(classes = "badge text-bg-success") { id = "sent-count"; +counts.sent.toString() }
        +" "
        +ui.t(de = "Restaurants wurden bereits angeschrieben", en = "restaurants have been contacted")
      }
      span(classes = "vg-counter") {
        a(href = ui.href("/catalogue")) {
          span(classes = "badge text-bg-success") { id = "catalogue-count"; +counts.catalogue.toString() }
          +" "
          +ui.t(de = "Betriebe mit veganem Angebot im Verzeichnis", en = "businesses with vegan options in the directory")
        }
      }
      span(classes = "vg-counter") {
        a(href = ui.href("/no-reaction")) {
          span(classes = "badge text-bg-success") { id = "no-reaction-count"; +counts.noReaction.toString() }
          +" "
          +ui.t(de = "Betriebe ohne Rückmeldung", en = "businesses with no reply received")
        }
      }
    }
  }
  form(action = ui.href("/lookup"), method = FormMethod.post, encType = FormEncType.applicationXWwwFormUrlEncoded, classes = "vg-form vg-narrow card card-body p-4 mb-5") {
    // Read by static/js/suggest.js: the endpoint and every visible string of the dropdown.
    attributes["data-vg-suggest"] = ui.href("/suggest")
    attributes["data-vg-msg-results"] = ui.t(de = "{n} Vorschläge, mit Pfeiltasten wählen", en = "{n} suggestions, choose with the arrow keys")
    attributes["data-vg-msg-none"] = ui.t(de = "Keine Vorschläge. Sie können trotzdem suchen.", en = "No suggestions. You can still search.")
    attributes["data-vg-msg-fallback"] = ui.t(de = "Bitte auch den Ort angeben.", en = "Please also enter the town.")
    attributes["data-vg-msg-picked"] = ui.t(de = "Ausgewählt", en = "Selected")
    attributes["data-vg-country-ch"] = ui.t(de = "Schweiz", en = "Switzerland")
    attributes["data-vg-country-de"] = ui.t(de = "Deutschland", en = "Germany")
    if (fallback != null) {
      div(classes = "alert alert-warning") {
        role = "status"
        +ui.t(
          de = "Diesen Ort konnten wir gerade nicht prüfen. Bitte Ort ergänzen und erneut suchen.",
          en = "We could not check this place just now. Please add the town and search again.",
        )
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
    div(classes = "mb-4") {
      label(classes = "form-label") {
        htmlFor = "language"
        +ui.t(de = "Sprache der E-Mail", en = "Language of the e-mail")
      }
      select(classes = "form-select form-select-lg") {
        id = "language"
        name = "language"
        // Each language under its own name (endonym), whatever the UI language.
        option { value = "de"; selected = ui.lang.code == "de"; +"Deutsch" }
        option { value = "en"; selected = ui.lang.code == "en"; +"English" }
      }
    }
    honeypot(ui)
    button(type = ButtonType.submit, classes = "btn btn-primary btn-lg w-100") { +ui.t(de = "Suchen", en = "Search") }
    p(classes = "vg-note text-center mt-3 mb-0") {
      +ui.t(de = "Jedes Restaurant wird nur ein einziges Mal angeschrieben", en = "Each restaurant will only be contacted once")
    }
  }
  h2(classes = "h4 text-center mb-3") { +ui.t(de = "So funktioniert es", en = "How it works") }
  ol(classes = "vg-steps mb-5") {
    role = "list"
    for (step in listOf(
      ui.t(de = "Name und Ort des gewünschten Restaurants eingeben", en = "Enter the name and town of your target restaurant"),
      ui.t(de = "Unter den Treffern das richtige Restaurant bestätigen", en = "Confirm the right restaurant among the matches"),
      ui.t(de = "Wir senden dem Restaurant die unten gezeigte E-Mail", en = "We'll send them the e-mail shown below"),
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

internal fun HTML.queuedPage(ui: UiLang) = statusPage(
  ui, Status.Ok,
  title = ui.t(de = "Danke", en = "Thank you"),
  heading = ui.t(de = "Danke!", en = "Thank you!"),
  message = ui.t(de = "Die Anfrage ist vorgemerkt und wird einmalig versendet.", en = "The request is queued and will be sent once."),
)

internal fun HTML.alreadyContactedPage(ui: UiLang) = statusPage(
  ui, Status.Warn,
  title = ui.t(de = "Bereits eingereicht", en = "Already submitted"),
  message = ui.t(
    de = "Diese Adresse wurde bereits eingereicht. Wir schreiben jeder Adresse höchstens einmal, " +
      "darum gibt es keinen weiteren Versuch.",
    en = "This address has already been submitted. We write to each address at most once, " +
      "so there will be no further attempt.",
  ),
)

internal fun HTML.queueFullPage(ui: UiLang) = statusPage(
  ui, Status.Warn,
  title = ui.t(de = "Tageslimit erreicht", en = "Daily limit reached"),
  message = ui.t(
    de = "Für heute sind keine weiteren Anfragen möglich. Bitte morgen erneut versuchen.",
    en = "No more requests can be accepted today. Please try again tomorrow.",
  ),
)

internal fun HTML.forbiddenPage(ui: UiLang) = statusPage(
  ui, Status.Error,
  title = ui.t(de = "Nicht erlaubt", en = "Forbidden"),
  message = ui.t(de = "Bitte das Formular auf dieser Website verwenden.", en = "Please use the form on this website."),
)

internal fun HTML.tooManyRequestsPage(ui: UiLang) = statusPage(
  ui, Status.Warn,
  title = ui.t(de = "Zu viele Anfragen", en = "Too many requests"),
  message = ui.t(de = "Bitte später erneut versuchen.", en = "Please try again later."),
)

internal fun HTML.unavailablePage(ui: UiLang) = statusPage(
  ui, Status.Warn,
  title = ui.t(de = "Vorübergehend nicht verfügbar", en = "Temporarily unavailable"),
  message = ui.t(de = "Bitte in einigen Minuten erneut versuchen.", en = "Please try again in a few minutes."),
)
