package com.plantplate.plugins

import com.plantplate.config.AppConfig
import com.plantplate.i18n.UiLang
import com.plantplate.i18n.uiLang
import com.plantplate.outreach.OutboxRepository
import com.plantplate.outreach.RecipientRepository
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.html.*
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.request.*
import io.ktor.server.routing.*
import io.ktor.utils.io.*
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.html.*
import kotlinx.io.readByteArray
import java.net.URI

/** The largest opt-out request body read (a button or the RFC 8058 one-click field). */
private const val MAX_OPT_OUT_BODY = 8 * 1024L

/**
 * The restaurant mail's "no further mails" link (`/optout/<token>`, the recipient's upload token). `GET`
 * never writes: a page with one POST button for a known token, the neutral upload page for any other.
 * `POST` checks the per-IP [OptOutRateLimit], then same origin, or, with `LIST_UNSUBSCRIBE_ENABLED`, the
 * RFC 8058 one-click body `List-Unsubscribe=One-Click` (urlencoded or multipart) a mail client posts
 * from elsewhere; it then records the opt-out (one conditional statement, a repeat changes nothing) and
 * skips the restaurant's queued mails. Every well-formed token gets the same "no further mails" page, so
 * a POST tells nothing about the token; a malformed one the neutral page. An opted-out restaurant is
 * never mailed again, is not listed and is left off `/no-reaction`; its requests are still counted and
 * its upload link still works.
 *
 * The token is never logged or put in metrics (`optout_total{outcome}`: `page`, `neutral`, `done`, `forbidden`).
 */
fun Application.configureOptOut(
  config: AppConfig,
  recipients: RecipientRepository,
  outbox: OutboxRepository,
  registry: MeterRegistry,
) {
  val publicHost = URI(config.publicBaseUrl).host.lowercase()
  fun counted(outcome: String) = Counter.builder("optout").tag("outcome", outcome).register(registry).increment()

  routing {
    route("/optout/{token}") {
      install(TokenRouteErrors) { template = "/optout/{token}" }
      install(UploadHeaders)
      get {
        val ui = call.uiLang()
        val token = call.parameters["token"]?.takeIf { TOKEN_FORMAT.matches(it) }
        if (token == null || !recipients.hasUploadToken(token)) {
          counted("neutral")
          return@get call.respondHtml { neutralUploadPage(ui) }
        }
        counted("page")
        call.respondHtml { optOutPage(ui, token) }
      }
      rateLimit(OptOutRateLimit) {
        post {
          val ui = call.uiLang()
          if (!sameOrigin(call.request.headers[HttpHeaders.Origin], call.request.headers[HttpHeaders.Referrer], publicHost) &&
            !(config.listUnsubscribeEnabled && isOneClick(call))
          ) {
            counted("forbidden")
            return@post call.respondHtml(HttpStatusCode.Forbidden) { forbiddenPage(ui) }
          }
          val token = call.parameters["token"]?.takeIf { TOKEN_FORMAT.matches(it) }
          if (token == null) {
            counted("neutral")
            return@post call.respondHtml { neutralUploadPage(ui) }
          }
          // One conditional UPDATE; then the queued mails (the claim re-checks it, Maintenance repeats it).
          recipients.optOut(token)
          outbox.skipStopped()
          counted("done")
          call.respondHtml { optedOutPage(ui) }
        }
      }
    }
  }
}

/** Whether the body (read up to [MAX_OPT_OUT_BODY]) is the RFC 8058 one-click request. */
private suspend fun isOneClick(call: ApplicationCall): Boolean {
  val declared = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
  if (declared != null && declared > MAX_OPT_OUT_BODY) return false
  val body = call.receiveChannel().readRemaining(MAX_OPT_OUT_BODY + 1).readByteArray()
  if (body.size > MAX_OPT_OUT_BODY) return false
  val contentType = call.request.headers[HttpHeaders.ContentType] ?: return false
  val type = runCatching { ContentType.parse(contentType) }.getOrNull() ?: return false
  val value = when {
    type.match(ContentType.Application.FormUrlEncoded) -> parseQueryString(body.decodeToString())["List-Unsubscribe"]
    type.match(ContentType.MultiPart.FormData) -> parseUpload(body, contentType, MAX_OPT_OUT_BODY)?.values?.get("List-Unsubscribe")
    else -> null
  }
  return value == "One-Click"
}

private fun HTML.optOutPage(ui: UiLang, token: String) =
  page(ui.t(de = "Keine weiteren Mails", en = "No further e-mails"), ui) {
    section(classes = "vg-narrow") {
      h1(classes = "h3 mb-3") { +ui.t(de = "Keine weiteren Mails", en = "No further e-mails") }
      p(classes = "text-body-secondary") {
        +ui.t(
          de = "Mit einem Klick tragen wir Ihren Betrieb aus: Sie erhalten dann keine Mails mehr, die über plant-plate.org gesendet werden.",
          en = "One click and we take your business off our list: you will then receive no further e-mails sent through plant-plate.org.",
        )
      }
      form(action = ui.href("/optout/$token"), method = FormMethod.post, encType = FormEncType.applicationXWwwFormUrlEncoded, classes = "vg-form card card-body p-4 mb-4") {
        button(type = ButtonType.submit, classes = "btn btn-primary btn-lg w-100") {
          +ui.t(de = "Keine weiteren Mails", en = "No further e-mails")
        }
      }
    }
  }

private fun HTML.optedOutPage(ui: UiLang) = statusPage(
  ui, Status.Ok,
  title = ui.t(de = "Ausgetragen", en = "Unsubscribed"),
  message = ui.t(
    de = "Sie erhalten keine weiteren Mails über plant-plate.org.",
    en = "You will receive no further e-mails through plant-plate.org.",
  ),
)
