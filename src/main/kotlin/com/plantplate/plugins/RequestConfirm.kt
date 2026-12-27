package com.plantplate.plugins

import com.plantplate.config.AppConfig
import com.plantplate.i18n.UiLang
import com.plantplate.i18n.uiLang
import com.plantplate.outreach.ConfirmResult
import com.plantplate.outreach.RequestRepository
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.html.*
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.routing.*
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.html.*
import java.net.URI

/** The confirm token format: 16 random bytes, base64url without padding. */
private val CONFIRM_TOKEN_FORMAT = Regex("^[A-Za-z0-9_-]{22}$")

/**
 * Both confirm responses: never cached, and `Referrer-Policy: same-origin` so the token in the path
 * reaches no other origin (not `no-referrer`, which makes browsers send `Origin: null` on the POST;
 * see `Upload.kt`). Set before the rate limit, so a 429 page carries them too.
 */
private val ConfirmHeaders = createRouteScopedPlugin("ConfirmHeaders") {
  onCall { call ->
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    call.response.headers.append("Referrer-Policy", "same-origin")
  }
}

/**
 * The link of the visitor's confirm mail, `/request/confirm/<token>`. `GET` never writes (mail link
 * scanners fetch it): it shows the restaurant's name and a button that POSTs to the same URL; an
 * unknown, malformed, expired or purged token gets one neutral page. No response body carries the token. `POST` (under
 * [ConfirmRequestRateLimit], same origin) confirms through [RequestRepository.confirm] and then, for a
 * request confirmed now or before, always runs the idempotent follow-ups
 * ([RequestRepository.completeConfirmed]: recipient, link, restaurant mail), so a repeat POST finishes
 * a flow a crash interrupted and shows the same thanks page with the live count. The daily cap
 * answers 503 and leaves the token valid until its TTL; a duplicate of the same visitor's earlier
 * confirm answers a neutral page. With `VISITOR_MAIL_ENABLED` off, GET and POST answer 503 "paused"
 * and change nothing. No cookie; metrics carry the outcome only (`request_confirm_total{outcome}`).
 */
fun Application.configureRequestConfirm(config: AppConfig, requests: RequestRepository, registry: MeterRegistry) {
  val publicHost = URI(config.publicBaseUrl).host.lowercase()
  fun counted(outcome: String) = Counter.builder("request.confirm").tag("outcome", outcome).register(registry).increment()

  routing {
    route("/request/confirm/{token}") {
      install(ConfirmHeaders)
      get {
        val ui = call.uiLang()
        if (!config.visitorMailEnabled) {
          return@get call.respondHtml(HttpStatusCode.ServiceUnavailable) { statusPage(ui, requestsPausedView(ui)) }
        }
        val token = call.parameters["token"]?.takeIf { CONFIRM_TOKEN_FORMAT.matches(it) }
        val page = token?.let { requests.confirmPage(it) }
          ?: return@get call.respondHtml(HttpStatusCode.NotFound) { statusPage(ui, linkInvalidView(ui)) }
        val count = requests.find(page.requestId)?.let { requests.countRequestsByAddress(it.restaurantAddress) } ?: 0
        call.respondHtml { confirmPage(ui, page.businessName, count) }
      }
      rateLimit(ConfirmRequestRateLimit) {
        post {
          val ui = call.uiLang()
          if (!config.visitorMailEnabled) {
            counted("paused")
            return@post call.respondHtml(HttpStatusCode.ServiceUnavailable) { statusPage(ui, requestsPausedView(ui)) }
          }
          if (!sameOrigin(call.request.headers[HttpHeaders.Origin], call.request.headers[HttpHeaders.Referrer], publicHost)) {
            counted("forbidden")
            return@post call.respondHtml(HttpStatusCode.Forbidden) { forbiddenPage(ui) }
          }
          val token = call.parameters["token"]?.takeIf { CONFIRM_TOKEN_FORMAT.matches(it) }
          if (token == null) {
            counted("expired")
            return@post call.respondHtml(HttpStatusCode.NotFound) { statusPage(ui, linkInvalidView(ui)) }
          }
          val confirmation = requests.confirm(token)
          when (confirmation.result) {
            ConfirmResult.Confirmed, ConfirmResult.AlreadyConfirmed -> {
              val id = checkNotNull(confirmation.requestId)
              requests.completeConfirmed(id)
              counted(if (confirmation.result == ConfirmResult.Confirmed) "confirmed" else "repeat")
              val count = requests.find(id)?.let { requests.countRequestsByAddress(it.restaurantAddress) } ?: 0
              call.respondHtml { statusPage(ui, confirmedView(ui, count)) }
            }
            ConfirmResult.Duplicate -> {
              counted("duplicate")
              call.respondHtml { statusPage(ui, alreadyRecordedView(ui)) }
            }
            ConfirmResult.Expired -> {
              counted("expired")
              call.respondHtml(HttpStatusCode.NotFound) { statusPage(ui, linkInvalidView(ui)) }
            }
            ConfirmResult.CapReached -> {
              counted("queue_full")
              call.respondHtml(HttpStatusCode.ServiceUnavailable) { statusPage(ui, queueFullView(ui)) }
            }
          }
        }
      }
    }
  }
}

/** The confirm link's page: the place, its count and the one button that confirms (a POST to the same URL). */
private fun HTML.confirmPage(ui: UiLang, name: String?, count: Long) =
  page(ui.t(de = "Anfrage bestätigen", en = "Confirm your request"), ui) {
    section(classes = "vg-narrow") {
      div(classes = "card vg-match card-body p-4 mb-3") {
        h1(classes = "h3 mb-2") { +ui.t(de = "Anfrage bestätigen", en = "Confirm your request") }
        name?.let { p(classes = "fw-semibold mb-0") { +it } }
        p(classes = "text-body-secondary mt-3") {
          id = "vg-request-count"
          +requestCountText(ui, count)
        }
        p {
          +ui.t(
            de = "Mit deiner Bestätigung zählt deine Anfrage, und wir leiten sie an den Betrieb weiter.",
            en = "With your confirmation your request counts, and we pass it on to the business.",
          )
        }
        // No action: the form posts to this very URL (with its `?lang=`), so the token is never echoed.
        form(method = FormMethod.post, encType = FormEncType.applicationXWwwFormUrlEncoded) {
          button(type = ButtonType.submit, classes = "btn btn-primary btn-lg w-100") { +ui.t(de = "Jetzt bestätigen", en = "Confirm now") }
        }
      }
    }
  }

/** The thanks page after a confirm (also a repeat), with the live [count]. */
private fun confirmedView(ui: UiLang, count: Long) = StatusView(
  Status.Ok,
  title = ui.t(de = "Danke", en = "Thank you"),
  heading = ui.t(de = "Danke, deine Anfrage ist bestätigt!", en = "Thank you, your request is confirmed!"),
  message = requestCountText(ui, count) + " " + ui.t(
    de = "Wir leiten deine Anfrage an den Betrieb weiter.",
    en = "We pass your request on to the business.",
  ),
  backLabel = another(ui),
)

/** The same visitor confirmed this place before: the request stays as it was. */
private fun alreadyRecordedView(ui: UiLang) = StatusView(
  Status.Ok,
  title = ui.t(de = "Bereits bestätigt", en = "Already confirmed"),
  message = ui.t(
    de = "Deine Anfrage für diesen Betrieb ist bereits erfasst. Danke!",
    en = "Your request for this business is already recorded. Thank you!",
  ),
  backLabel = another(ui),
)

/** Unknown, malformed, expired or purged token: one neutral page. */
private fun linkInvalidView(ui: UiLang) = StatusView(
  Status.Warn,
  title = ui.t(de = "Link ungültig", en = "Link not valid"),
  message = ui.t(
    de = "Dieser Bestätigungslink ist ungültig oder abgelaufen. Du kannst die Anfrage auf der Startseite erneut stellen.",
    en = "This confirmation link is not valid or has expired. You can ask again on the home page.",
  ),
)
