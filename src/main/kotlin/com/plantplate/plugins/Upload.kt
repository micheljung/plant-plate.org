package com.plantplate.plugins

import com.plantplate.config.AppConfig
import com.plantplate.discovery.MAX_STORED_URL_LENGTH
import com.plantplate.discovery.storableUrl
import com.plantplate.i18n.UiLang
import com.plantplate.i18n.uiLang
import com.plantplate.outreach.MenuPhoto
import com.plantplate.outreach.OutboxRepository
import com.plantplate.outreach.SubmissionRepository
import com.plantplate.outreach.Uploadable
import io.ktor.http.*
import io.ktor.http.cio.CIOMultipartDataBase
import io.ktor.http.content.*
import com.plantplate.db.DatabaseClosedException
import com.plantplate.outreach.DatabaseBusyException
import io.ktor.server.application.*
import io.ktor.server.application.hooks.*
import org.slf4j.LoggerFactory
import io.ktor.server.html.*
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.request.*
import io.ktor.server.routing.*
import io.ktor.utils.io.*
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.html.*
import kotlinx.io.readByteArray
import java.net.URI

/** Longest note a business may leave, after trimming and stripping control characters. */
const val MAX_NOTE_LENGTH = 500

/** How long an upload waits for one of the `UPLOAD_CONCURRENCY` slots before it is answered 503. */
private val SLOT_WAIT = 2.seconds

/** The `newUploadToken` format: 16 random bytes, base64url without padding. */
internal val TOKEN_FORMAT = Regex("^[A-Za-z0-9_-]{22}$")

/**
 * Both upload responses: never cached, and `Referrer-Policy: same-origin` so the token in the path
 * reaches no other origin. Not `no-referrer`: with `no-referrer` browsers send `Origin: null` on form
 * POSTs, which [sameOrigin] refuses (the same reason as the admin headers in `AdminAuth.kt`). Set
 * before the rate limit, so a 429 page carries them too.
 */
internal val UploadHeaders = createRouteScopedPlugin("UploadHeaders") {
  onCall { call ->
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    call.response.headers.append("Referrer-Policy", "same-origin")
  }
}

private val tokenRouteLog = LoggerFactory.getLogger("com.plantplate.plugins.TokenRoutes")

/** [TokenRouteErrors]: the route template that is logged instead of the request path. */
internal class TokenRouteErrorsConfig {
  var template: String = ""
}

/**
 * For the routes whose path carries a token (`/upload/{token}`, `/optout/{token}`): an unhandled throwable
 * is answered here (503 for a closed or busy database, else 500, the "temporarily unavailable" page) and
 * logged with its class name and the route template only. Without it Ktor would log the request path,
 * token included, and the exception message.
 */
internal val TokenRouteErrors = createRouteScopedPlugin("TokenRouteErrors", ::TokenRouteErrorsConfig) {
  val template = pluginConfig.template
  on(CallFailed) { call, cause ->
    if (cause is CancellationException) return@on
    tokenRouteLog.error("unhandled {} on {}", cause.javaClass.name, template)
    if (call.response.isSent) return@on
    val status = if (cause is DatabaseClosedException || cause is DatabaseBusyException) HttpStatusCode.ServiceUnavailable else HttpStatusCode.InternalServerError
    val ui = call.uiLang()
    call.respondHtml(status) { statusPage(ui, unavailableView(ui)) }
  }
}

/**
 * The page behind a mail's `{{Upload-URL}}` (`/upload/<token>`): the business confirms that it
 * offers clearly labelled plant-based dishes and shows it with a menu link (rule W) or a photo of the
 * menu (JPEG or PNG, [MenuPhoto]), plus an optional short note; an admin then approves or rejects the
 * submission. Only a named recipient whose mail may have been delivered and whose answer is not
 * approved gets the form ([SubmissionRepository.findUploadable]); every other token (malformed,
 * unknown, nameless, not sent, approved) gets one neutral page. `GET` never writes; it tells a pending
 * answer (a new upload replaces it) and a rejected one (not accepted yet) apart.
 *
 * `POST` checks, in order: the per-IP [UploadRateLimit], same origin, the token (a read-only lookup,
 * before any byte of the body is read; the neutral page otherwise), a `Content-Length` above
 * `UPLOAD_MAX_BYTES` (413), then takes one of `UPLOAD_CONCURRENCY` process-wide slots (503 after
 * [SLOT_WAIT]; so at most that many bodies sit in memory), reads the body into memory up to
 * `UPLOAD_MAX_BYTES` also without a `Content-Length` (413 beyond) within `UPLOAD_READ_TIMEOUT_SECONDS`
 * (408 for a slower body), and holds the slot until its response, parses the multipart body from memory, then the honeypot, the fields
 * (400 with the form again), the photo (400 when it cannot be read, 503 when no decode slot frees up
 * in time, nothing stored), and stores one pending submission, replacing a pending or rejected one.
 * A submission stops no mail by itself; only for a restaurant that may have read the old mail text
 * (`old_promise_at`) does it, so its queued mails are skipped at once.
 *
 * Metrics carry the outcome only (`upload_total{outcome}`); nothing about the token, the business, the
 * photo or the submitted values is logged.
 */
fun Application.configureUpload(
  config: AppConfig,
  submissions: SubmissionRepository,
  outbox: OutboxRepository,
  registry: MeterRegistry,
) {
  val publicHost = URI(config.publicBaseUrl).host.lowercase()
  val maxBytes = config.uploadMaxBytes
  val slots = Semaphore(config.uploadConcurrency)
  fun counted(outcome: String) = Counter.builder("upload").tag("outcome", outcome).register(registry).increment()

  routing {
    route("/upload/{token}") {
      install(TokenRouteErrors) { template = "/upload/{token}" }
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
        call.respondHtml { uploadFormPage(ui, token, uploadable, UploadForm()) }
      }
      rateLimit(UploadRateLimit) {
        post {
          val ui = call.uiLang()
          // 1. Origin/Referer (`Origin: null` included).
          if (!sameOrigin(call.request.headers[HttpHeaders.Origin], call.request.headers[HttpHeaders.Referrer], publicHost)) {
            counted("forbidden")
            return@post call.respondHtml(HttpStatusCode.Forbidden) { forbiddenPage(ui) }
          }
          // 2. The token, before the body is read: any token without a form gets the neutral page.
          val token = call.parameters["token"]?.takeIf { TOKEN_FORMAT.matches(it) }
          val uploadable = token?.let { submissions.findUploadable(it) }
          if (token == null || uploadable == null) {
            counted("neutral")
            return@post call.respondHtml { neutralUploadPage(ui) }
          }
          // 3. The size: a declared one first, then the bytes actually read (chunked bodies too).
          val declared = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
          if (declared != null && declared > maxBytes) {
            counted("too_large")
            return@post call.respondHtml(HttpStatusCode.PayloadTooLarge) { tooLargePage(ui) }
          }
          if (withTimeoutOrNull(SLOT_WAIT) { slots.acquire() } == null) {
            counted("busy")
            return@post call.respondHtml(HttpStatusCode.ServiceUnavailable) { statusPage(ui, unavailableView(ui)) }
          }
          // The slot is held until the response: at most UPLOAD_CONCURRENCY bodies (and their photos) in memory.
          try {
            val body = withTimeoutOrNull(config.uploadReadTimeout.toMillis()) { call.receiveChannel().readRemaining(maxBytes + 1).readByteArray() }
            if (body == null) {
              counted("timeout")
              return@post call.respondHtml(HttpStatusCode.RequestTimeout) { slowUploadPage(ui) }
            }
            if (body.size > maxBytes) {
              counted("too_large")
              return@post call.respondHtml(HttpStatusCode.PayloadTooLarge) { tooLargePage(ui) }
            }
            val fields = parseUpload(body, call.request.headers[HttpHeaders.ContentType], maxBytes)
            // 4. Honeypot, first among the form checks: a bot gets the thanks page and nothing happens.
            if (fields != null && !fields.values["website"].isNullOrEmpty()) return@post call.respondHtml { uploadThanksPage(ui) }
            // 5. The fields: on any error the form again, the entered values kept (never the photo).
            val form = UploadForm(
              confirmed = !fields?.values["offer_confirmed"].isNullOrEmpty(),
              menuUrl = fields?.values["menu_url"]?.trim().orEmpty(),
              note = cleanNote(fields?.values["note"]),
            )
            val photo = fields?.photo?.takeIf { it.isNotEmpty() }
            val menuUrl = form.menuUrl.takeIf { it.isNotEmpty() }?.let { storableUrl(it) }
            val valid = fields != null && form.confirmed && (form.menuUrl.isEmpty() || menuUrl != null) &&
              form.note.length <= MAX_NOTE_LENGTH && (menuUrl != null || photo != null)
            if (!valid) {
              counted("invalid")
              return@post call.respondHtml(HttpStatusCode.BadRequest) {
                uploadFormPage(ui, token, uploadable, form.copy(error = UploadError.Fields))
              }
            }
            // 6. The photo: re-encoded without metadata under the global decode limit.
            val stored = photo?.let {
              when (val result = MenuPhoto.process(it)) {
                is MenuPhoto.Result.Ok -> result.jpeg
                MenuPhoto.Result.Invalid -> {
                  counted("photo_invalid")
                  return@post call.respondHtml(HttpStatusCode.BadRequest) {
                    uploadFormPage(ui, token, uploadable, form.copy(error = UploadError.Photo))
                  }
                }
                MenuPhoto.Result.Busy -> {
                  counted("busy")
                  return@post call.respondHtml(HttpStatusCode.ServiceUnavailable) { statusPage(ui, unavailableView(ui)) }
                }
              }
            }
            // 7. One statement; false when an approval came first.
            if (!submissions.submit(token, menuUrl, form.note.takeIf { it.isNotEmpty() }, stored)) {
              counted("neutral")
              return@post call.respondHtml { neutralUploadPage(ui) }
            }
            counted(if (uploadable.status == null) "submitted" else "resubmitted")
            // Stops the queued mails of a restaurant the submission stops (mail_stopped: the old promise);
            // the claim re-checks it, Maintenance repeats this after a crash.
            outbox.skipStopped()
            call.respondHtml { uploadThanksPage(ui) }
          } finally {
            slots.release()
          }
        }
      }
    }
  }
}

/** The text fields (first value per name) and the `photo` file of an upload. [toString] holds no value. */
internal class UploadFields(val values: Map<String, String>, val photo: ByteArray?) {
  override fun toString(): String = "UploadFields"
}

/**
 * Parses a `multipart/form-data` body already read into memory (at most [maxBytes]); null when it is not
 * one or is malformed. The CIO parser runs in its own coroutine scope: a failure of its producer
 * coroutine then surfaces here as an exception instead of failing the call (Ktor's `receiveMultipart`
 * runs it as a child of the call).
 */
@OptIn(InternalAPI::class)
internal suspend fun parseUpload(body: ByteArray, contentType: String?, maxBytes: Long): UploadFields? {
  if (contentType == null || runCatching { ContentType.parse(contentType) }.getOrNull()?.match(ContentType.MultiPart.FormData) != true) return null
  return try {
    coroutineScope {
      val values = mutableMapOf<String, String>()
      var photo: ByteArray? = null
      val parts = CIOMultipartDataBase(coroutineContext + Dispatchers.Unconfined, ByteReadChannel(body), contentType, body.size.toLong(), maxBytes)
      parts.forEachPart { part ->
        try {
          val name = part.name
          when {
            name == null -> Unit
            part is PartData.FormItem -> values.putIfAbsent(name, part.value)
            part is PartData.FileItem && name == "photo" && photo == null -> photo = part.provider().readRemaining().readByteArray()
          }
        } finally {
          part.release()
        }
      }
      UploadFields(values, photo)
    }
  } catch (e: CancellationException) {
    throw e
  } catch (e: Exception) {
    null
  }
}

private enum class UploadError { Fields, Photo }

/** The form's values as entered (the note already cleaned), re-shown after an invalid POST; a photo is never re-shown. */
private data class UploadForm(
  val confirmed: Boolean = false,
  val menuUrl: String = "",
  val note: String = "",
  val error: UploadError? = null,
) {
  override fun toString(): String = "UploadForm"
}

/** Line breaks kept as `\n`, every other control character removed, then trimmed. */
private fun cleanNote(raw: String?): String =
  raw.orEmpty().replace("\r\n", "\n").filter { it == '\n' || !it.isISOControl() }.trim()

private fun HTML.uploadFormPage(ui: UiLang, token: String, uploadable: Uploadable, form: UploadForm) =
  page(ui.t(de = "Pflanzliche Angebote zeigen", en = "Show your plant-based options"), ui) {
    section(classes = "vg-narrow") {
      h1(classes = "h3 mb-3") { +uploadable.name }
      p(classes = "text-body-secondary") {
        +ui.t(
          de = "Bietet Ihr Betrieb ein klar gekennzeichnetes pflanzliches Gericht an? Zeigen Sie es uns mit einem Link " +
            "zur Speisekarte oder einem Foto der Karte. Nach unserer Prüfung erscheint Ihr Betrieb im öffentlichen Verzeichnis.",
          en = "Does your business offer a clearly labelled plant-based dish? Show it to us with a link to your menu " +
            "or a photo of the menu. Once we have reviewed it, your business will appear in the public directory.",
        )
      }
      when (uploadable.status) {
        "pending" -> div(classes = "alert alert-info") {
          +ui.t(
            de = "Ihre letzte Einreichung wird noch geprüft. Eine neue Einreichung ersetzt sie.",
            en = "Your last submission is still under review. A new upload replaces it.",
          )
        }
        "rejected" -> div(classes = "alert alert-warning") {
          +ui.t(
            de = "Ihre letzte Einreichung konnten wir noch nicht annehmen. Sie können hier eine neue einreichen.",
            en = "We could not accept your last submission yet. You can send a new one here.",
          )
        }
      }
      form(action = ui.href("/upload/$token"), method = FormMethod.post, encType = FormEncType.multipartFormData, classes = "vg-form card card-body p-4 mb-4") {
        when (form.error) {
          UploadError.Fields -> div(classes = "alert alert-danger") {
            role = "alert"
            +ui.t(
              de = "Bitte kreuzen Sie das Kästchen an und geben Sie einen Link zur Speisekarte oder ein Foto der Karte an. " +
                "Ein Link muss mit http:// oder https:// beginnen (bis $MAX_STORED_URL_LENGTH Zeichen), die Notiz darf " +
                "höchstens $MAX_NOTE_LENGTH Zeichen lang sein.",
              en = "Please tick the box and add a link to your menu or a photo of the menu. " +
                "A link must start with http:// or https:// (up to $MAX_STORED_URL_LENGTH characters), and the note may " +
                "be at most $MAX_NOTE_LENGTH characters long.",
            )
          }
          UploadError.Photo -> div(classes = "alert alert-danger") {
            role = "alert"
            +ui.t(
              de = "Wir konnten das Foto nicht lesen. Bitte laden Sie ein JPEG oder PNG bis 5 MB und höchstens 24 Megapixel " +
                "hoch, oder geben Sie stattdessen einen Link zur Speisekarte an.",
              en = "We could not read the photo. Please upload a JPEG or PNG of up to 5 MB and at most 24 megapixels, " +
                "or add a link to your menu instead.",
            )
          }
          null -> Unit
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
        p(classes = "small text-body-secondary mb-2") {
          +ui.t(de = "Ein Link oder ein Foto genügt.", en = "A link or a photo is enough.")
        }
        div(classes = "mb-3") {
          label(classes = "form-label") {
            htmlFor = "menu_url"
            +ui.t(de = "Link zur Speisekarte", en = "Link to your menu")
          }
          input(InputType.url, name = "menu_url", classes = "form-control") {
            id = "menu_url"
            maxLength = MAX_STORED_URL_LENGTH.toString()
            autoComplete = "off"
            if (form.menuUrl.isNotEmpty()) value = form.menuUrl
          }
        }
        div(classes = "mb-3") {
          label(classes = "form-label") {
            htmlFor = "photo"
            +ui.t(de = "Foto der Speisekarte (JPEG oder PNG, bis 5 MB)", en = "Photo of the menu (JPEG or PNG, up to 5 MB)")
          }
          input(InputType.file, name = "photo", classes = "form-control") {
            id = "photo"
            accept = "image/jpeg,image/png"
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
        button(type = ButtonType.submit, classes = "btn btn-primary btn-lg w-100") { +ui.t(de = "Senden", en = "Send") }
      }
    }
  }

/** The same page for every token without a form: it tells nothing about the token. */
internal fun HTML.neutralUploadPage(ui: UiLang) = statusPage(
  ui, Status.Warn,
  title = ui.t(de = "Link nicht verfügbar", en = "Link not available"),
  message = ui.t(
    de = "Über diesen Link ist keine Bestätigung möglich. Er ist ungültig oder wird nicht mehr benötigt.",
    en = "No confirmation is possible through this link. It is either invalid or no longer needed.",
  ),
)

private fun HTML.tooLargePage(ui: UiLang) = statusPage(
  ui, Status.Warn,
  title = ui.t(de = "Datei zu gross", en = "File too large"),
  message = ui.t(
    de = "Das Foto darf höchstens 5 MB gross sein. Bitte verkleinern Sie es oder geben Sie einen Link zur Speisekarte an.",
    en = "The photo may be at most 5 MB. Please make it smaller or add a link to your menu instead.",
  ),
)

private fun HTML.slowUploadPage(ui: UiLang) = statusPage(
  ui, Status.Warn,
  title = ui.t(de = "Zeitüberschreitung", en = "Upload too slow"),
  message = ui.t(
    de = "Das Hochladen hat zu lange gedauert. Bitte versuchen Sie es noch einmal oder geben Sie einen Link zur Speisekarte an.",
    en = "The upload took too long. Please try again, or add a link to your menu instead.",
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
