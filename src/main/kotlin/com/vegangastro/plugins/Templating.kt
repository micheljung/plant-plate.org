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
  p { a(href = ui.href("/"), classes = "btn btn-outline-secondary") { +ui.t(de = "Zurück", en = "Back") } }
}

/**
 * The form posts to `/submit` (with `?lang=` when chosen explicitly, so the result page stays in
 * that language), the mail-language select starts at the UI language, and the mail preview shows
 * the UI language's template; the other one is folded into a `<details>` block.
 */
private fun HTML.landingPage(ui: UiLang, sent: Long) = page("vegan-gastro.com", ui) {
  h1(classes = "display-6") {
    +ui.t(de = "Bitten wir alle Restaurants, vegane Menüs anzubieten", en = "Let's ask all restaurants to offer vegan menus")
  }
  p(classes = "lead") {
    span(classes = "badge text-bg-success") { id = "sent-count"; +sent.toString() }
    +ui.t(de = " Restaurants wurden bereits angeschrieben", en = " restaurants have been contacted")
  }
  h2 { +ui.t(de = "So funktioniert es", en = "How it works") }
  ol {
    li { +ui.t(de = "Die E-Mail-Adresse des gewünschten Restaurants eingeben", en = "Enter the e-mail address of your target restaurant") }
    li { +ui.t(de = "Die gewünschte Sprache wählen", en = "Choose the desired language") }
    li { +ui.t(de = "Wir senden dem Restaurant die unten gezeigte E-Mail", en = "We'll send them the e-mail shown below") }
  }
  p { +ui.t(de = "Jede E-Mail-Adresse wird nur ein einziges Mal angeschrieben", en = "Each e-mail address will only be contacted once") }
  form(action = ui.href("/submit"), method = FormMethod.post, encType = FormEncType.applicationXWwwFormUrlEncoded, classes = "row g-2 align-items-end mb-4") {
    div(classes = "col-12 col-md") {
      label(classes = "form-label w-100") {
        +ui.t(de = "E-Mail ", en = "E-mail ")
        input(InputType.email, name = "emailAddress", classes = "form-control") {
          required = true
          maxLength = "254"
          placeholder = "info@restaurant.ch"
        }
      }
    }
    div(classes = "col-12 col-md") {
      label(classes = "form-label w-100") {
        +ui.t(de = " Sprache der E-Mail ", en = " Language of the e-mail ")
        select(classes = "form-select") {
          name = "language"
          // Each language under its own name (endonym), whatever the UI language.
          option { value = "de"; selected = ui.lang.code == "de"; +"Deutsch" }
          option { value = "en"; selected = ui.lang.code == "en"; +"English" }
        }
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
    div(classes = "col-12 col-md-auto") {
      button(type = ButtonType.submit, classes = "btn btn-primary w-100 mb-2") { +ui.t(de = "Absenden", en = "Submit") }
    }
  }
  val (shown, other) = when (ui.lang) {
    Lang.DE -> GermanTemplate to EnglishTemplate
    Lang.EN -> EnglishTemplate to GermanTemplate
  }
  preview(shown, ui.lang)
  details(classes = "mt-3") {
    summary { +ui.t(de = "Die E-Mail auf Englisch anzeigen", en = "Show the e-mail in German") }
    div(classes = "mt-3") { preview(other, ui.lang) }
  }
}

internal fun HTML.queuedPage(ui: UiLang) = page(ui.t(de = "Danke", en = "Thank you"), ui) {
  h1 { +ui.t(de = "Danke!", en = "Thank you!") }
  div(classes = "alert alert-success") {
    p { +ui.t(de = "Die Anfrage ist vorgemerkt und wird einmalig versendet.", en = "The request is queued and will be sent once.") }
  }
  backLink(ui)
}

private fun HTML.alreadyContactedPage(ui: UiLang) = page(ui.t(de = "Bereits eingereicht", en = "Already submitted"), ui) {
  h1 { +ui.t(de = "Bereits eingereicht", en = "Already submitted") }
  div(classes = "alert alert-warning") {
    p {
      +ui.t(
        de = "Diese Adresse wurde bereits eingereicht. Wir schreiben jeder Adresse höchstens einmal, " +
          "darum gibt es keinen weiteren Versuch.",
        en = "This address has already been submitted. We write to each address at most once, " +
          "so there will be no further attempt.",
      )
    }
  }
  backLink(ui)
}

private fun HTML.invalidPage(ui: UiLang) = page(ui.t(de = "Ungültige Eingabe", en = "Invalid input"), ui) {
  h1 { +ui.t(de = "Ungültige Eingabe", en = "Invalid input") }
  div(classes = "alert alert-danger") {
    p {
      +ui.t(
        de = "Bitte eine gültige E-Mail-Adresse eines Restaurants angeben (ohne +-Zusatz, ohne Umlaute vor dem @, " +
          "keine Beispiel-Domains) und Deutsch oder Englisch wählen.",
        en = "Please enter a valid restaurant e-mail address (no +tag, only ASCII before the @, no example domains) " +
          "and choose German or English.",
      )
    }
  }
  backLink(ui)
}

private fun HTML.queueFullPage(ui: UiLang) = page(ui.t(de = "Tageslimit erreicht", en = "Daily limit reached"), ui) {
  h1 { +ui.t(de = "Tageslimit erreicht", en = "Daily limit reached") }
  div(classes = "alert alert-warning") {
    p {
      +ui.t(
        de = "Für heute sind keine weiteren Anfragen möglich. Bitte morgen erneut versuchen.",
        en = "No more requests can be accepted today. Please try again tomorrow.",
      )
    }
  }
  backLink(ui)
}

private fun HTML.forbiddenPage(ui: UiLang) = page(ui.t(de = "Nicht erlaubt", en = "Forbidden"), ui) {
  h1 { +ui.t(de = "Nicht erlaubt", en = "Forbidden") }
  div(classes = "alert alert-danger") {
    p { +ui.t(de = "Bitte das Formular auf dieser Website verwenden.", en = "Please use the form on this website.") }
  }
  backLink(ui)
}

internal fun HTML.tooManyRequestsPage(ui: UiLang) = page(ui.t(de = "Zu viele Anfragen", en = "Too many requests"), ui) {
  h1 { +ui.t(de = "Zu viele Anfragen", en = "Too many requests") }
  div(classes = "alert alert-warning") {
    p { +ui.t(de = "Bitte später erneut versuchen.", en = "Please try again later.") }
  }
  backLink(ui)
}

internal fun HTML.unavailablePage(ui: UiLang) = page(ui.t(de = "Vorübergehend nicht verfügbar", en = "Temporarily unavailable"), ui) {
  h1 { +ui.t(de = "Vorübergehend nicht verfügbar", en = "Temporarily unavailable") }
  div(classes = "alert alert-warning") {
    p { +ui.t(de = "Bitte in einigen Minuten erneut versuchen.", en = "Please try again in a few minutes.") }
  }
  backLink(ui)
}
