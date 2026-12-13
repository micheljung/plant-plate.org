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

fun Application.configureTemplating(repo: RecipientRepository, lookupTimeout: Duration) {
  routing {
    get("/") {
      val ui = call.uiLang()
      val counts = repo.landingCounts()
      call.respondHtml { landingPage(ui, counts, lookupTimeout) }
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
 * The landing page, full width ([page] with `wide`), each section bringing its own container, in this
 * order: the hero `#vg-hero` (headline, the lookup form, the pick stage), the three steps `#how`, the
 * dark numbers band `#numbers` (three tiles and the bar), the vision `#vg-vision`, the invitation text
 * `#vg-invitation` and the business band `#businesses`. The main nav links `#how`, `#numbers` and
 * `#businesses`.
 *
 * The form posts a picked suggestion's OSM ref (`osm`, set by `suggest.js`) to `/lookup` (with `?lang=`
 * when chosen explicitly, so the result pages stay in that language); the name field only feeds the
 * suggestions. Without a pick the server answers "please pick a suggestion", so the search needs the
 * script. The mail language is asked on the pick result, not here. The pick stage (`#vg-pick-stage`,
 * hidden) follows the form: `suggest.js` posts a pick there and shows the progress, then the server's
 * fragment, in place; it aborts after [lookupTimeout] plus 5 s.
 *
 * The numbers band shows the three [counts] (the catalogue and no-reaction tiles link to their lists)
 * and a bar that splits the sent count into replied, open and no reaction ([barPercents]); the bar is
 * decoration (`aria-hidden`), its legend carries the counts. The mail preview shows the UI language's
 * template; the other one is folded into a `<details>` block.
 */
internal fun HTML.landingPage(
  ui: UiLang,
  counts: LandingCounts,
  lookupTimeout: Duration,
) = page("plant-plate.org", ui, wide = true) {
  section(classes = "vg-hero") {
    id = "vg-hero"
    div(classes = "container") {
      p(classes = "vg-eyebrow") { +ui.t(de = "Einladungen für pflanzliche Menüs", en = "Invitations for plant-based menus") }
      h1 {
        +ui.t(de = "Wo gibt's pflanzlich – ", en = "Where's the plant-based food – ")
        span(classes = "vg-accent") { +ui.t(de = "klar gekennzeichnet?", en = "clearly labelled?") }
      }
      p(classes = "vg-lead") {
        +ui.t(
          de = "Kennst du ein Restaurant, das pflanzliche Gerichte anbieten und klar kennzeichnen sollte? Wähl es aus, wir laden es mit einer einzigen freundlichen E-Mail ein.",
          en = "Know a restaurant that should offer and clearly label plant-based dishes? Pick it and we'll invite it with one friendly e-mail.",
        )
      }
      lookupForm(ui)
      pickStage(ui, lookupTimeout)
    }
  }
  section(classes = "vg-how") {
    id = "how"
    div(classes = "container") {
      p(classes = "vg-eyebrow") { +ui.t(de = "So funktioniert's", en = "How it works") }
      h2 { +ui.t(de = "Drei Schritte von «weiss nicht» zu «steht im Verzeichnis».", en = "Three steps from “don't know” to “listed in the directory”.") }
      ol(classes = "vg-steps") {
        role = "list"
        for ((index, step) in listOf(
          ui.t(de = "Suchen", en = "Search") to ui.t(
            de = "Tippe den Namen und wähle den Betrieb aus den Vorschlägen.",
            en = "Type the name and pick the place from the suggestions.",
          ),
          ui.t(de = "Einladen", en = "Invite") to ui.t(
            de = "Wir finden die Kontaktadresse, ohne sie anzuzeigen, und schreiben genau einmal.",
            en = "We find the contact address without showing it and write exactly once.",
          ),
          ui.t(de = "Der Betrieb antwortet", en = "The business replies") to ui.t(
            de = "Über den Link in der E-Mail bestätigt er sein Angebot; nach unserer Prüfung erscheint er im Verzeichnis.",
            en = "Through the link in the e-mail it confirms its offer; once we've checked it, it appears in the directory.",
          ),
        ).withIndex()) {
          li(classes = "vg-step") {
            div(classes = "vg-step-num") {
              attributes["aria-hidden"] = "true"
              +(index + 1).toString()
            }
            h3 { +step.first }
            p { +step.second }
          }
        }
      }
    }
  }
  numbersBand(ui, counts)
  section(classes = "vg-vision") {
    id = "vg-vision"
    div(classes = "container") {
      div(classes = "vg-vision-card") {
        h2 { +ui.t(de = "Pflanzlich essen, ganz selbstverständlich", en = "Plant-based, made easy") }
        p(classes = "vg-lead") {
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
    }
  }
  section(classes = "vg-invitation") {
    id = "vg-invitation"
    div(classes = "container") {
      h2 { +ui.t(de = "Unsere Einladung im Wortlaut", en = "Our invitation, word for word") }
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
    }
  }
  section(classes = "vg-businesses") {
    id = "businesses"
    div(classes = "container") {
      div(classes = "vg-business-card") {
        div(classes = "vg-business-text") {
          p(classes = "vg-eyebrow") { +ui.t(de = "Für Betriebe", en = "For businesses") }
          h2 { +ui.t(de = "Sie haben unsere Einladung erhalten?", en = "Received our invitation?") }
          p {
            +ui.t(
              de = "Über den persönlichen Link in der E-Mail bestätigen Sie Ihr pflanzliches Angebot, auf Wunsch mit Link zur Speisekarte. Nach unserer Prüfung erscheinen Sie im Verzeichnis. Ohne Anmeldung, ohne Konto.",
              en = "Use the personal link in the e-mail to confirm your plant-based offer, optionally with a link to your menu. Once we've checked it, you appear in the directory. No sign-up, no account.",
            )
          }
        }
        div(classes = "vg-business-links") {
          a(href = ui.href("/catalogue"), classes = "vg-pill vg-pill-dark") { +ui.t(de = "Zum Verzeichnis", en = "Browse the directory") }
          a(href = ui.href("/impressum"), classes = "vg-pill vg-pill-light") { +ui.t(de = "Kontakt", en = "Contact") }
        }
      }
    }
  }
  script(src = StaticAssets.url("js/suggest.js")) { defer = true }
}

/** The lookup form card: the name field with its suggestion list, the hidden pick, the honeypot. */
private fun FlowContent.lookupForm(ui: UiLang) {
  form(action = ui.href("/lookup"), method = FormMethod.post, encType = FormEncType.applicationXWwwFormUrlEncoded, classes = "vg-form vg-narrow card card-body p-4") {
    // Read by static/js/suggest.js: the endpoint and every visible string of the dropdown.
    attributes["data-vg-suggest"] = ui.href("/suggest")
    attributes["data-vg-msg-results"] = ui.t(de = "{n} Vorschläge, Auswahl mit den Pfeiltasten", en = "{n} suggestions, use the arrow keys to choose")
    attributes["data-vg-msg-none"] = ui.t(de = "Keine Vorschläge. Versuche eine andere Schreibweise.", en = "No suggestions. Try another spelling.")
    attributes["data-vg-msg-pick"] = ui.t(de = "Tippe den Namen und wähle den Betrieb aus der Vorschlagsliste.", en = "Type the name and choose the place from the suggestion list.")
    attributes["data-vg-msg-unavailable"] = ui.t(de = "Vorschläge sind gerade nicht verfügbar. Bitte versuche es später erneut.", en = "Suggestions are unavailable right now. Please try again later.")
    attributes["data-vg-msg-picked"] = ui.t(de = "Ausgewählt", en = "Selected")
    attributes["data-vg-msg-error"] = ui.t(de = "Die Suche ist fehlgeschlagen. Bitte versuche es erneut.", en = "The search failed. Please try again.")
    attributes["data-vg-country-ch"] = ui.t(de = "Schweiz", en = "Switzerland")
    attributes["data-vg-country-de"] = ui.t(de = "Deutschland", en = "Germany")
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
    honeypot(ui)
    button(type = ButtonType.submit, classes = "btn btn-primary btn-lg w-100") { +ui.t(de = "Restaurant finden", en = "Find the restaurant") }
    p(classes = "vg-note text-center mt-3 mb-0") {
      +ui.t(de = "Ein freundlicher Anstoß: höchstens eine einzige E-Mail pro Restaurant.", en = "One friendly nudge: at most one e-mail per restaurant.")
    }
  }
}

/** The dark numbers band: the three tiles, then the bar and its legend (the counts as text). */
private fun FlowContent.numbersBand(ui: UiLang, counts: LandingCounts) {
  section(classes = "vg-numbers") {
    id = "numbers"
    div(classes = "container") {
      div(classes = "vg-numbers-head") {
        h2 { +ui.t(de = "Gemeinsam machen wir pflanzliche Gerichte sichtbar.", en = "Together we make plant-based dishes visible.") }
        p(classes = "vg-numbers-note") { +ui.t(de = "Live-Zähler", en = "Live counts") }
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
      val segments = listOf(
        Triple("vg-bar-replied", counts.replied, ui.t(de = "im Verzeichnis", en = "in the directory")),
        Triple("vg-bar-open", counts.open, ui.t(de = "noch offen", en = "still open")),
        Triple("vg-bar-none", counts.noReaction, ui.t(de = "keine Reaktion (30+ Tage)", en = "no reaction (30+ days)")),
      )
      val percents = barPercents(counts.replied, counts.open, counts.noReaction)
      div(classes = "vg-bar-block") {
        p(classes = "vg-bar-label") { +ui.t(de = "Was aus den Einladungen wurde", en = "What became of the invitations") }
        div(classes = "vg-bar") {
          attributes["aria-hidden"] = "true"
          for ((segment, percent) in segments.zip(percents)) {
            if (segment.second > 0) span(classes = "vg-bar-seg ${segment.first} vg-pct-$percent") {}
          }
        }
        ul(classes = "vg-bar-legend") {
          for ((css, count, label) in segments) {
            li {
              span(classes = "vg-bar-dot $css") { attributes["aria-hidden"] = "true" }
              b { +count.toString() }
              +" $label"
            }
          }
        }
      }
    }
  }
}

/**
 * The bar's whole percentages for [replied], [open] and [noReaction], summing to 100 by the largest
 * remainder (ties to the earlier segment). A non-zero count gets at least 1, taken from the largest
 * segment; all zero gives all 0 (an empty track).
 */
internal fun barPercents(replied: Long, open: Long, noReaction: Long): List<Int> {
  val counts = listOf(replied, open, noReaction)
  val total = counts.sum()
  if (total <= 0) return listOf(0, 0, 0)
  val percents = counts.map { (it * 100 / total).toInt() }.toMutableList()
  var left = 100 - percents.sum()
  for (i in counts.indices.sortedByDescending { counts[it] * 100 % total }) {
    if (left == 0) break
    percents[i]++
    left--
  }
  for (i in counts.indices) {
    if (counts[i] > 0 && percents[i] == 0) {
      percents[percents.indices.maxBy { percents[it] }]--
      percents[i] = 1
    }
  }
  return percents
}

/** Where `suggest.js` shows a pick in place: the progress while it is looked up, then the server's fragment. */
private fun FlowContent.pickStage(ui: UiLang, lookupTimeout: Duration) {
  div(classes = "vg-pick-stage vg-narrow") {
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
