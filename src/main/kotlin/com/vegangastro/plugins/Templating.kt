package com.vegangastro.plugins

import com.vegangastro.config.AppConfig
import com.vegangastro.i18n.Lang
import com.vegangastro.i18n.UiLang
import com.vegangastro.i18n.uiLang
import com.vegangastro.outreach.AddressCheck
import com.vegangastro.outreach.EmailAddress
import com.vegangastro.outreach.RecipientRepository
import com.vegangastro.outreach.SubmitResult
import com.vegangastro.outreach.template.EnglishTemplate
import com.vegangastro.outreach.template.GermanTemplate
import com.vegangastro.outreach.template.preview
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.html.*
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.request.*
import io.ktor.server.routing.*
import kotlinx.html.*
import java.net.URI

private val languages = setOf("de", "en")

fun Application.configureTemplating(config: AppConfig, repo: RecipientRepository) {
  val publicHost = URI(config.publicBaseUrl).host.lowercase()

  routing {
    get("/") {
      val ui = call.uiLang()
      val sent = repo.countSent()
      call.respondHtml { landingPage(ui, sent) }
    }
    rateLimit(SubmitRateLimit) {
      post("/submit") {
        val ui = call.uiLang()
        val params = call.receiveParameters()
        // 1. Honeypot: a bot gets exactly the queued page and nothing happens.
        if (!params["website"].isNullOrEmpty()) return@post call.respondHtml { queuedPage(ui) }
        // 2. Origin/Referer (X2).
        if (!sameOrigin(call.request.headers[HttpHeaders.Origin], call.request.headers[HttpHeaders.Referrer], publicHost)) {
          return@post call.respondHtml(HttpStatusCode.Forbidden) { forbiddenPage(ui) }
        }
        // 3./4. Nullable params, validation; the input is never echoed.
        val check = EmailAddress.normalize(params["emailAddress"], config.extraJunkDomains)
        val language = params["language"]?.takeIf { it in languages }
        if (check !is AddressCheck.Valid || language == null) {
          return@post call.respondHtml(HttpStatusCode.BadRequest) { invalidPage(ui) }
        }
        // 5. Submit.
        when (repo.submit(check.address, language)) {
          SubmitResult.Queued -> call.respondHtml { queuedPage(ui) }
          SubmitResult.AlreadyContacted -> call.respondHtml { alreadyContactedPage(ui) }
          SubmitResult.QueueCapReached -> call.respondHtml(HttpStatusCode.ServiceUnavailable) { queueFullPage(ui) }
        }
      }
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

private enum class Status(val css: String, val role: String) {
  Ok("vg-status-ok", "status"),
  Warn("vg-status-warn", "alert"),
  Error("vg-status-error", "alert"),
}

/** A result page: a centred card with a status icon (drawn in CSS), the heading, the message and a way back. */
private fun HTML.statusPage(ui: UiLang, status: Status, title: String, message: String, heading: String = title) =
  page(title, ui) {
    section(classes = "vg-status ${status.css}") {
      attributes["role"] = status.role
      div(classes = "vg-status-icon") { attributes["aria-hidden"] = "true" }
      h1(classes = "h3") { +heading }
      p(classes = "text-body-secondary mb-4") { +message }
      backLink(ui)
    }
  }

/**
 * The form posts to `/submit` (with `?lang=` when chosen explicitly, so the result page stays in
 * that language), the mail-language select starts at the UI language, and the mail preview shows
 * the UI language's template; the other one is folded into a `<details>` block.
 */
private fun HTML.landingPage(ui: UiLang, sent: Long) = page("vegan-gastro.com", ui) {
  section(classes = "vg-hero vg-narrow") {
    h1 { +ui.t(de = "Bitten wir alle Restaurants, vegane Menüs anzubieten", en = "Let's ask all restaurants to offer vegan menus") }
    p(classes = "lead text-body-secondary mt-3") {
      +ui.t(
        de = "Tragen Sie die E-Mail-Adresse ein. Wir senden dem Restaurant eine freundliche, einmalige Anfrage.",
        en = "Enter an e-mail address. We'll send the restaurant one friendly, one-time request.",
      )
    }
    p(classes = "mb-0") {
      span(classes = "vg-counter") {
        span(classes = "badge text-bg-success") { id = "sent-count"; +sent.toString() }
        +ui.t(de = "Restaurants wurden bereits angeschrieben", en = "restaurants have been contacted")
      }
    }
  }
  form(action = ui.href("/submit"), method = FormMethod.post, encType = FormEncType.applicationXWwwFormUrlEncoded, classes = "vg-form vg-narrow card card-body p-4 mb-5") {
    div(classes = "mb-3") {
      label(classes = "form-label") {
        htmlFor = "emailAddress"
        +ui.t(de = "E-Mail-Adresse des Restaurants", en = "Restaurant's e-mail address")
      }
      input(InputType.email, name = "emailAddress", classes = "form-control form-control-lg") {
        id = "emailAddress"
        required = true
        maxLength = "254"
        placeholder = "info@restaurant.ch"
        autoComplete = "off"
        attributes["inputmode"] = "email"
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
    // Honeypot: invisible to people, filled in by naive bots.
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
    button(type = ButtonType.submit, classes = "btn btn-primary btn-lg w-100") { +ui.t(de = "Absenden", en = "Submit") }
    p(classes = "vg-note text-center mt-3 mb-0") {
      +ui.t(de = "Jede E-Mail-Adresse wird nur ein einziges Mal angeschrieben", en = "Each e-mail address will only be contacted once")
    }
  }
  h2(classes = "h4 text-center mb-3") { +ui.t(de = "So funktioniert es", en = "How it works") }
  ol(classes = "vg-steps mb-5") {
    for (step in listOf(
      ui.t(de = "Die E-Mail-Adresse des gewünschten Restaurants eingeben", en = "Enter the e-mail address of your target restaurant"),
      ui.t(de = "Die gewünschte Sprache wählen", en = "Choose the desired language"),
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
}

internal fun HTML.queuedPage(ui: UiLang) = statusPage(
  ui, Status.Ok,
  title = ui.t(de = "Danke", en = "Thank you"),
  heading = ui.t(de = "Danke!", en = "Thank you!"),
  message = ui.t(de = "Die Anfrage ist vorgemerkt und wird einmalig versendet.", en = "The request is queued and will be sent once."),
)

private fun HTML.alreadyContactedPage(ui: UiLang) = statusPage(
  ui, Status.Warn,
  title = ui.t(de = "Bereits eingereicht", en = "Already submitted"),
  message = ui.t(
    de = "Diese Adresse wurde bereits eingereicht. Wir schreiben jeder Adresse höchstens einmal, " +
      "darum gibt es keinen weiteren Versuch.",
    en = "This address has already been submitted. We write to each address at most once, " +
      "so there will be no further attempt.",
  ),
)

private fun HTML.invalidPage(ui: UiLang) = statusPage(
  ui, Status.Error,
  title = ui.t(de = "Ungültige Eingabe", en = "Invalid input"),
  message = ui.t(
    de = "Bitte eine gültige E-Mail-Adresse eines Restaurants angeben (ohne +-Zusatz, ohne Umlaute vor dem @, " +
      "keine Beispiel-Domains) und Deutsch oder Englisch wählen.",
    en = "Please enter a valid restaurant e-mail address (no +tag, only ASCII before the @, no example domains) " +
      "and choose German or English.",
  ),
)

private fun HTML.queueFullPage(ui: UiLang) = statusPage(
  ui, Status.Warn,
  title = ui.t(de = "Tageslimit erreicht", en = "Daily limit reached"),
  message = ui.t(
    de = "Für heute sind keine weiteren Anfragen möglich. Bitte morgen erneut versuchen.",
    en = "No more requests can be accepted today. Please try again tomorrow.",
  ),
)

private fun HTML.forbiddenPage(ui: UiLang) = statusPage(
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
