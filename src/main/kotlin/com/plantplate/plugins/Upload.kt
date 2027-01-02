package com.plantplate.plugins

import com.plantplate.config.AppConfig
import com.plantplate.discovery.MAX_STORED_URL_LENGTH
import com.plantplate.discovery.storableUrl
import com.plantplate.i18n.UiLang
import com.plantplate.i18n.uiLang
import com.plantplate.outreach.OutboxRepository
import com.plantplate.outreach.SubmissionRepository
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.html.*
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.request.*
import io.ktor.server.routing.*
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.html.*
import java.net.URI

/** Longest note a business may leave, after trimming and stripping control characters. */
const val MAX_NOTE_LENGTH = 500

/** The `newUploadToken` format: 16 random bytes, base64url without padding. */
private val TOKEN_FORMAT = Regex("^[A-Za-z0-9_-]{22}$")

/**
 * Both upload responses: never cached, and `Referrer-Policy: same-origin` so the token in the path
 * reaches no other origin. Not `no-referrer`: with `no-referrer` browsers send `Origin: null` on form
 * POSTs, which [sameOrigin] refuses (the same reason as the admin headers in `AdminAuth.kt`). Set
 * before the rate limit, so a 429 page carries them too.
 */
private val UploadHeaders = createRouteScopedPlugin("UploadHeaders") {
  onCall { call ->
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    call.response.headers.append("Referrer-Policy", "same-origin")
  }
}

/**
 * The page behind a mail's `{{Upload-URL}}` (`/upload/<token>`): the business confirms that it
 * offers clearly labelled plant-based options, optionally with a menu URL (rule W) and a short note; an
 * admin then approves or rejects the submission. Only a named recipient whose mail may have been
 * delivered and whose answer is not approved gets the form ([SubmissionRepository.findUploadable]);
 * every other token (malformed, unknown, nameless, not sent, approved) gets one neutral page. `GET`
 * never writes. `POST` checks, in order: the per-IP [UploadRateLimit], same origin, the honeypot,
 * the token, the fields (400 with the form again), then stores one pending submission, replacing a
 * pending or rejected one. A submission stops no mail by itself; only for a restaurant that may have
 * read the old mail text (`old_promise_at`) does it, so its queued mails are skipped at once.
 *
 * Metrics carry the outcome only (`upload_total{outcome}`); nothing about the token, the business or
 * the submitted values is logged.
 */
fun Application.configureUpload(
  config: AppConfig,
  submissions: SubmissionRepository,
  outbox: OutboxRepository,
  registry: MeterRegistry,
) {
  val publicHost = URI(config.publicBaseUrl).host.lowercase()
  fun counted(outcome: String) = Counter.builder("upload").tag("outcome", outcome).register(registry).increment()

  routing {
    route("/upload/{token}") {
      install(UploadHeaders)
      get {
        val ui = call.uiLang()
        val token = call.parameters["token"]?.takeIf { TOKEN_FORMAT.matches(it) }
        val uploadable = token?.let { submissions.findUploadable(it) }
        if (token == null || uploadable == null) {
          counted("neutral")
          return@get call.respondHtml { neutralUploadPage(ui) }
        }
        counted("form")
        call.respondHtml { uploadFormPage(ui, token, uploadable.name, UploadForm()) }
      }
      rateLimit(UploadRateLimit) {
        post {
          val ui = call.uiLang()
          // 1. Origin/Referer (`Origin: null` included).
          if (!sameOrigin(call.request.headers[HttpHeaders.Origin], call.request.headers[HttpHeaders.Referrer], publicHost)) {
            counted("forbidden")
            return@post call.respondHtml(HttpStatusCode.Forbidden) { forbiddenPage(ui) }
          }
          val params = call.receiveParameters()
          // 2. Honeypot, first among the form checks: a bot gets the thanks page and nothing happens.
          if (!params["website"].isNullOrEmpty()) return@post call.respondHtml { uploadThanksPage(ui) }
          // 3. The token: any token without a form gets the neutral page.
          val token = call.parameters["token"]?.takeIf { TOKEN_FORMAT.matches(it) }
          val uploadable = token?.let { submissions.findUploadable(it) }
          if (token == null || uploadable == null) {
            counted("neutral")
            return@post call.respondHtml { neutralUploadPage(ui) }
          }
          // 4. The fields: on any error the form again, the entered values kept.
          val form = UploadForm(
            confirmed = !params["offer_confirmed"].isNullOrEmpty(),
            menuUrl = params["menu_url"]?.trim().orEmpty(),
            note = cleanNote(params["note"]),
          )
          val menuUrl = form.menuUrl.takeIf { it.isNotEmpty() }?.let { storableUrl(it) }
          val valid = form.confirmed && (form.menuUrl.isEmpty() || menuUrl != null) && form.note.length <= MAX_NOTE_LENGTH
          if (!valid) {
            counted("invalid")
            return@post call.respondHtml(HttpStatusCode.BadRequest) {
              uploadFormPage(ui, token, uploadable.name, form.copy(invalid = true))
            }
          }
          // 5. One statement; false when an approval came first.
          if (!submissions.submit(token, menuUrl, form.note.takeIf { it.isNotEmpty() })) {
            counted("neutral")
            return@post call.respondHtml { neutralUploadPage(ui) }
          }
          counted("submitted")
          // Stops the queued mails of a restaurant the submission stops (mail_stopped: the old promise);
          // the claim re-checks it, Maintenance repeats this after a crash.
          outbox.skipStopped()
          call.respondHtml { uploadThanksPage(ui) }
        }
      }
    }
  }
}

/** The form's values as entered (the note already cleaned), re-shown after an invalid POST. */
private data class UploadForm(
  val confirmed: Boolean = false,
  val menuUrl: String = "",
  val note: String = "",
  val invalid: Boolean = false,
) {
  override fun toString(): String = "UploadForm"
}

/** Line breaks kept as `\n`, every other control character removed, then trimmed. */
private fun cleanNote(raw: String?): String =
  raw.orEmpty().replace("\r\n", "\n").filter { it == '\n' || !it.isISOControl() }.trim()

private fun HTML.uploadFormPage(ui: UiLang, token: String, name: String, form: UploadForm) =
  page(ui.t(de = "Pflanzliche Angebote bestätigen", en = "Confirm plant-based options"), ui) {
    section(classes = "vg-narrow") {
      h1(classes = "h3 mb-3") { +name }
      p(classes = "text-body-secondary") {
        +ui.t(
          de = "Bietet Ihr Betrieb klar gekennzeichnete pflanzliche Gerichte an? Dann können Sie das hier bestätigen. " +
            "Nach unserer Prüfung erscheint Ihr Betrieb im öffentlichen Verzeichnis.",
          en = "Does your business offer clearly labelled plant-based dishes? Then you can confirm it here. " +
            "Once we have reviewed it, your business will appear in the public directory.",
        )
      }
      form(action = ui.href("/upload/$token"), method = FormMethod.post, encType = FormEncType.applicationXWwwFormUrlEncoded, classes = "vg-form card card-body p-4 mb-4") {
        if (form.invalid) {
          div(classes = "alert alert-danger") {
            role = "alert"
            +ui.t(
              de = "Bitte kreuzen Sie das Kästchen an. Ein Link zur Speisekarte muss mit http:// oder https:// beginnen " +
                "(bis $MAX_STORED_URL_LENGTH Zeichen), die Notiz darf höchstens $MAX_NOTE_LENGTH Zeichen lang sein.",
              en = "Please tick the box. A menu link must start with http:// or https:// " +
                "(up to $MAX_STORED_URL_LENGTH characters), and the note may be at most $MAX_NOTE_LENGTH characters long.",
            )
          }
        }
        div(classes = "form-check mb-3") {
          checkBoxInput(name = "offer_confirmed", classes = "form-check-input") {
            id = "offer_confirmed"
            value = "yes"
            required = true
            checked = form.confirmed
          }
          label(classes = "form-check-label") {
            htmlFor = "offer_confirmed"
            +ui.t(
              de = "Wir bieten klar gekennzeichnete pflanzliche Gerichte an.",
              en = "We offer clearly labelled plant-based dishes.",
            )
          }
        }
        div(classes = "mb-3") {
          label(classes = "form-label") {
            htmlFor = "menu_url"
            +ui.t(de = "Link zur Speisekarte (optional)", en = "Link to your menu (optional)")
          }
          input(InputType.url, name = "menu_url", classes = "form-control") {
            id = "menu_url"
            maxLength = MAX_STORED_URL_LENGTH.toString()
            autoComplete = "off"
            if (form.menuUrl.isNotEmpty()) value = form.menuUrl
          }
        }
        div(classes = "mb-4") {
          label(classes = "form-label") {
            htmlFor = "note"
            +ui.t(de = "Kurze Notiz (optional)", en = "Short note (optional)")
          }
          textArea(rows = "4", classes = "form-control") {
            id = "note"
            this.name = "note"
            maxLength = MAX_NOTE_LENGTH.toString()
            +form.note
          }
        }
        honeypot(ui)
        button(type = ButtonType.submit, classes = "btn btn-primary btn-lg w-100") { +ui.t(de = "Bestätigen", en = "Confirm") }
      }
    }
  }

/** The same page for every token without a form: it tells nothing about the token. */
private fun HTML.neutralUploadPage(ui: UiLang) = statusPage(
  ui, Status.Warn,
  title = ui.t(de = "Link nicht verfügbar", en = "Link not available"),
  message = ui.t(
    de = "Über diesen Link ist keine Bestätigung möglich. Er ist ungültig oder wird nicht mehr benötigt.",
    en = "No confirmation is possible through this link. It is either invalid or no longer needed.",
  ),
)

private fun HTML.uploadThanksPage(ui: UiLang) = statusPage(
  ui, Status.Ok,
  title = ui.t(de = "Danke", en = "Thank you"),
  heading = ui.t(de = "Danke!", en = "Thank you!"),
  message = ui.t(
    de = "Ihre Angaben sind eingegangen. Wir prüfen sie, bevor etwas veröffentlicht wird.",
    en = "We have received your details. We will review them before anything is published.",
  ),
)
