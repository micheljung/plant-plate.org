package com.vegangastro.plugins

import com.vegangastro.config.AppConfig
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
      val sent = repo.countSent()
      call.respondHtml { landingPage(sent) }
    }
    rateLimit(SubmitRateLimit) {
      post("/submit") {
        val params = call.receiveParameters()
        // 1. Honeypot: a bot gets exactly the queued page and nothing happens.
        if (!params["website"].isNullOrEmpty()) return@post call.respondHtml { queuedPage() }
        // 2. Origin/Referer (X2).
        if (!sameOrigin(call.request.headers[HttpHeaders.Origin], call.request.headers[HttpHeaders.Referrer], publicHost)) {
          return@post call.respondHtml(HttpStatusCode.Forbidden) { forbiddenPage() }
        }
        // 3./4. Nullable params, validation; the input is never echoed.
        val check = EmailAddress.normalize(params["emailAddress"], config.extraJunkDomains)
        val language = params["language"]?.takeIf { it in languages }
        if (check !is AddressCheck.Valid || language == null) {
          return@post call.respondHtml(HttpStatusCode.BadRequest) { invalidPage() }
        }
        // 5. Submit.
        when (repo.submit(check.address, language)) {
          SubmitResult.Queued -> call.respondHtml { queuedPage() }
          SubmitResult.AlreadyContacted -> call.respondHtml { alreadyContactedPage() }
          SubmitResult.QueueCapReached -> call.respondHtml(HttpStatusCode.ServiceUnavailable) { queueFullPage() }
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

/**
 * The shared shell of every HTML page: head, the page content and the legal footer. With
 * [refreshSeconds] the browser reloads the page by itself (plain meta refresh, no script).
 */
internal fun HTML.page(title: String, language: String = "de", refreshSeconds: Int? = null, content: FlowContent.() -> Unit) {
  lang = language
  head {
    meta(charset = "utf-8")
    meta(name = "viewport", content = "width=device-width, initial-scale=1")
    refreshSeconds?.let { meta { httpEquiv = "refresh"; this.content = it.toString() } }
    title { +title }
  }
  body {
    main { content() }
    footer {
      a(href = "/impressum") { +"Impressum" }
      +" · "
      a(href = "/privacy") { +"Datenschutz / Privacy" }
    }
  }
}

private fun FlowContent.backLink() {
  p { a(href = "/") { +"Zurück / Back" } }
}

private fun HTML.landingPage(sent: Long) = page("vegan-gastro.com") {
  h1 { +"Let's ask all restaurants to offer vegan menus" }
  p {
    span { id = "sent-count"; +sent.toString() }
    +" restaurants have been contacted"
  }
  h2 { +"How it works" }
  ol {
    li { +"Enter the e-mail address of your target restaurant" }
    li { +"Choose the desired language" }
    li { +"We'll send them the e-mail shown below" }
  }
  p { +"Each e-mail address will only be contacted once" }
  form(action = "/submit", method = FormMethod.post, encType = FormEncType.applicationXWwwFormUrlEncoded) {
    label {
      +"E-Mail "
      input(InputType.email, name = "emailAddress") {
        required = true
        maxLength = "254"
        placeholder = "info@restaurant.ch"
      }
    }
    label {
      +" Sprache / Language "
      select {
        name = "language"
        option { value = "de"; +"Deutsch" }
        option { value = "en"; +"English" }
      }
    }
    // Honeypot: invisible to people, filled in by naive bots.
    div(classes = "hp") {
      attributes["aria-hidden"] = "true"
      style = "position: absolute; left: -10000px; width: 1px; height: 1px; overflow: hidden;"
      label {
        +"Website (leer lassen / leave empty) "
        input(InputType.text, name = "website") {
          attributes["tabindex"] = "-1"
          autoComplete = "off"
        }
      }
    }
    button(type = ButtonType.submit) { +"Submit" }
  }
  preview(GermanTemplate)
  preview(EnglishTemplate)
}

internal fun HTML.queuedPage() = page("Danke / Thank you") {
  h1 { +"Danke! / Thank you!" }
  p { +"Danke! Die Anfrage ist vorgemerkt und wird einmalig versendet." }
  p { +"Thank you! The request is queued and will be sent once." }
  backLink()
}

private fun HTML.alreadyContactedPage() = page("Bereits eingereicht / Already submitted") {
  h1 { +"Bereits eingereicht / Already submitted" }
  p {
    +("Diese Adresse wurde bereits eingereicht. Wir schreiben jeder Adresse höchstens einmal, " +
      "darum gibt es keinen weiteren Versuch.")
  }
  p {
    +("This address has already been submitted. We write to each address at most once, " +
      "so there will be no further attempt.")
  }
  backLink()
}

private fun HTML.invalidPage() = page("Ungültige Eingabe / Invalid input") {
  h1 { +"Ungültige Eingabe / Invalid input" }
  p {
    +("Bitte eine gültige E-Mail-Adresse eines Restaurants angeben (ohne +-Zusatz, ohne Umlaute vor dem @, " +
      "keine Beispiel-Domains) und Deutsch oder Englisch wählen.")
  }
  p {
    +("Please enter a valid restaurant e-mail address (no +tag, only ASCII before the @, no example domains) " +
      "and choose German or English.")
  }
  backLink()
}

private fun HTML.queueFullPage() = page("Tageslimit erreicht / Daily limit reached") {
  h1 { +"Tageslimit erreicht / Daily limit reached" }
  p { +"Für heute sind keine weiteren Anfragen möglich. Bitte morgen erneut versuchen." }
  p { +"No more requests can be accepted today. Please try again tomorrow." }
  backLink()
}

private fun HTML.forbiddenPage() = page("Nicht erlaubt / Forbidden") {
  h1 { +"Nicht erlaubt / Forbidden" }
  p { +"Bitte das Formular auf dieser Website verwenden. / Please use the form on this website." }
  backLink()
}

internal fun HTML.tooManyRequestsPage() = page("Zu viele Anfragen / Too many requests") {
  h1 { +"Zu viele Anfragen / Too many requests" }
  p { +"Bitte später erneut versuchen. / Please try again later." }
  backLink()
}

internal fun HTML.unavailablePage() = page("Vorübergehend nicht verfügbar / Temporarily unavailable") {
  h1 { +"Vorübergehend nicht verfügbar / Temporarily unavailable" }
  p { +"Bitte in einigen Minuten erneut versuchen. / Please try again in a few minutes." }
  backLink()
}
