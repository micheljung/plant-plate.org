package com.plantplate.admin

import com.plantplate.config.AppConfig
import com.plantplate.i18n.UiLang
import com.plantplate.i18n.uiLang
import com.plantplate.plugins.adminPage
import com.plantplate.plugins.sameOrigin
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.html.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sessions.*
import io.ktor.util.*
import kotlinx.html.*
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.util.Base64

private val authLog = LoggerFactory.getLogger("com.plantplate.admin.AdminAuth")

/** The logged-in admin: OIDC subject, the per-session CSRF token and the end of the session (epoch seconds). */
class AdminSession(val subject: String, val csrf: String, val expiresAt: Long)

/** A login in progress between `/admin/login` and `/admin/callback` (epoch seconds). */
class LoginState(val state: String, val nonce: String, val verifier: String, val expiresAt: Long)

const val ADMIN_COOKIE = "vg_admin"
const val LOGIN_COOKIE = "vg_admin_login"
val ADMIN_SESSION_TTL: Duration = Duration.ofHours(8)
val LOGIN_TTL: Duration = Duration.ofMinutes(10)

/**
 * Every admin response: no script source at all, only own styles and own or `data:` images (the
 * inline icons in Bootstrap's CSS), no framing, no caching. `Referrer-Policy: same-origin` rather than `no-referrer`: with `no-referrer` browsers
 * send `Origin: null` on form POSTs, which [sameOrigin] refuses.
 */
private val ADMIN_HEADERS = mapOf(
  "Content-Security-Policy" to
    "default-src 'none'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; form-action 'self'; frame-ancestors 'none'; base-uri 'none'",
  HttpHeaders.CacheControl to "no-store",
  "Referrer-Policy" to "same-origin",
  "X-Content-Type-Options" to "nosniff",
)

private val AdminSessionKey = AttributeKey<AdminSession>("AdminSession")
private val AdminFormKey = AttributeKey<Parameters>("AdminForm")

/** The session of a call inside [adminArea]; the guard has already checked it. */
val ApplicationCall.adminSession: AdminSession get() = attributes[AdminSessionKey]

/**
 * The form of a POST inside [adminArea], already received by the guard (which checked its CSRF
 * token). Handlers read this instead of `receiveParameters()`, which would find the body consumed.
 */
val ApplicationCall.adminForm: Parameters get() = attributes[AdminFormKey]

/**
 * Admin login through OIDC (Pocket ID) under `/admin`. Without [AppConfig.admin] (or without an
 * [oidcClient]) no route is registered, so every `/admin` path is a 404, and the session plugin is
 * not installed, so no cookie is ever set. Otherwise:
 * - `GET /admin/login` stores state, nonce and PKCE verifier in the `vg_admin_login` cookie (10 min)
 *   and redirects to the provider;
 * - `GET /admin/callback` checks the state (constant time), redeems the code, requires the
 *   configured group in the ID token's `groups` claim and sets the `vg_admin` cookie (8 h);
 * - everything in [adminArea] needs a valid session (otherwise a redirect to the login), and every
 *   POST there the same-origin check and the session's CSRF token.
 * Both cookies are encrypted and signed with keys drawn at start (a restart logs admins out),
 * `Path=/admin`, `HttpOnly`, `SameSite=Lax`, and `Secure` when `PUBLIC_BASE_URL` is https (also
 * behind a TLS-terminating proxy, whatever the forwarded headers say). Codes, tokens, claims and
 * cookie values are never logged.
 */
fun Application.configureAdmin(config: AppConfig, oidcClient: OidcClient?, clock: Clock, pages: Route.() -> Unit) {
  val admin = config.admin ?: return
  val oidc = oidcClient ?: return
  val publicHost = URI(config.publicBaseUrl).host.lowercase()
  val secure = config.publicBaseUrl.startsWith("https://")
  val random = SecureRandom()
  val transformer = SessionTransportTransformerEncrypt(randomBytes(random, 32), randomBytes(random, 32))

  fun CookieConfiguration.adminCookie(ttl: Duration) {
    path = "/admin"
    httpOnly = true
    this.secure = secure
    sameSite = SameSite.Lax
    maxAgeInSeconds = ttl.seconds
  }

  val headers = createRouteScopedPlugin("AdminHeaders") {
    onCall { call -> ADMIN_HEADERS.forEach { (name, value) -> call.response.headers.append(name, value) } }
  }
  val guard = createRouteScopedPlugin("AdminGuard") {
    onCall { call ->
      val session = call.sessions.get<AdminSession>()
      if (session == null || session.expiresAt <= clock.instant().epochSecond) {
        if (session != null) call.sessions.clear<AdminSession>()
        call.respondRedirect(call.uiLang().href("/admin/login"))
        return@onCall
      }
      if (call.request.httpMethod == HttpMethod.Post) {
        val origin = call.request.headers[HttpHeaders.Origin]
        val referer = call.request.headers[HttpHeaders.Referrer]
        val form = if (sameOrigin(origin, referer, publicHost)) runCatching { call.receiveParameters() }.getOrNull() else null
        val token = form?.get("csrf")
        if (form == null || token == null || !constantTimeEquals(token, session.csrf)) {
          authLog.warn("admin POST refused: origin or CSRF token check failed")
          val ui = call.uiLang()
          call.respondHtml(HttpStatusCode.Forbidden) { adminForbiddenPage(ui) }
          return@onCall
        }
        call.attributes.put(AdminFormKey, form)
      }
      call.attributes.put(AdminSessionKey, session)
    }
  }

  routing {
    route("/admin") {
      install(headers)
      install(Sessions) {
        cookie<LoginState>(LOGIN_COOKIE) {
          serializer = fieldSerializer(
            listOf("state", "nonce", "verifier", "exp"),
            { listOf(it.state, it.nonce, it.verifier, it.expiresAt.toString()) },
            { LoginState(it[0], it[1], it[2], it[3].toLong()) },
          )
          transform(transformer)
          cookie.adminCookie(LOGIN_TTL)
        }
        cookie<AdminSession>(ADMIN_COOKIE) {
          serializer = fieldSerializer(
            listOf("sub", "csrf", "exp"),
            { listOf(it.subject, it.csrf, it.expiresAt.toString()) },
            { AdminSession(it[0], it[1], it[2].toLong()) },
          )
          transform(transformer)
          cookie.adminCookie(ADMIN_SESSION_TTL)
        }
      }

      get("/login") {
        val ui = call.uiLang()
        val start = try {
          oidc.begin()
        } catch (e: OidcException) {
          authLog.warn("admin login could not start: {}", e.message)
          return@get call.respondHtml(HttpStatusCode.BadGateway) { providerUnavailablePage(ui) }
        } catch (e: IOException) {
          authLog.warn("admin login could not start: {}", e.javaClass.simpleName)
          return@get call.respondHtml(HttpStatusCode.BadGateway) { providerUnavailablePage(ui) }
        }
        val expiresAt = clock.instant().plus(LOGIN_TTL).epochSecond
        call.sessions.set(LoginState(start.state, start.nonce, start.verifier, expiresAt))
        call.respondRedirect(start.url)
      }

      get("/callback") {
        val ui = call.uiLang()
        // The login state is single use, whatever the outcome.
        val login = call.sessions.get<LoginState>()
        call.sessions.clear<LoginState>()
        val params = call.request.queryParameters
        val state = params["state"]
        if (login == null || login.expiresAt <= clock.instant().epochSecond || state == null || !constantTimeEquals(state, login.state)) {
          authLog.warn("admin login refused: missing, expired or mismatched state")
          return@get call.respondHtml(HttpStatusCode.BadRequest) { loginFailedPage(ui) }
        }
        if (params["error"] != null) {
          authLog.info("admin login cancelled at the provider")
          return@get call.respondHtml(HttpStatusCode.Forbidden) { loginFailedPage(ui) }
        }
        val code = params["code"] ?: return@get call.respondHtml(HttpStatusCode.BadRequest) { loginFailedPage(ui) }
        val claims = try {
          oidc.complete(code, login.verifier, login.nonce)
        } catch (e: OidcException) {
          authLog.warn("admin login refused: {}", e.message)
          return@get call.respondHtml(HttpStatusCode.Forbidden) { loginFailedPage(ui) }
        } catch (e: IOException) {
          authLog.warn("admin login failed: {}", e.javaClass.simpleName)
          return@get call.respondHtml(HttpStatusCode.BadGateway) { providerUnavailablePage(ui) }
        }
        if (admin.group !in claims.groups) {
          authLog.info("admin login refused: not in the admin group")
          return@get call.respondHtml(HttpStatusCode.Forbidden) { notInGroupPage(ui) }
        }
        val csrf = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(random, 32))
        call.sessions.set(AdminSession(claims.subject, csrf, clock.instant().plus(ADMIN_SESSION_TTL).epochSecond))
        authLog.info("admin logged in")
        call.respondRedirect("/admin")
      }

      adminArea(guard) {
        pages()
        post("/logout") {
          call.sessions.clear<AdminSession>()
          val ui = call.uiLang()
          call.respondHtml { loggedOutPage(ui) }
        }
      }
    }
  }
}

/** A transparent child route: everything built in [build] passes [guard] first. */
private fun Route.adminArea(guard: RouteScopedPlugin<Unit>, build: Route.() -> Unit): Route =
  createChild(AdminAreaSelector).apply {
    install(guard)
    build()
  }

private object AdminAreaSelector : RouteSelector() {
  override suspend fun evaluate(context: RoutingResolveContext, segmentIndex: Int): RouteSelectorEvaluation =
    RouteSelectorEvaluation.Transparent

  override fun toString(): String = "(admin area)"
}

/** A session as URL-encoded named fields; the transformer encrypts and signs the result. */
private fun <T> fieldSerializer(names: List<String>, write: (T) -> List<String>, read: (List<String>) -> T) =
  object : SessionSerializer<T> {
    override fun serialize(session: T): String =
      Parameters.build { names.zip(write(session)).forEach { (name, value) -> append(name, value) } }.formUrlEncode()

    override fun deserialize(text: String): T {
      val fields = parseQueryString(text)
      return read(names.map { fields[it] ?: throw IllegalArgumentException("incomplete session") })
    }
  }

private fun randomBytes(random: SecureRandom, size: Int): ByteArray = ByteArray(size).also(random::nextBytes)

private fun constantTimeEquals(a: String, b: String): Boolean =
  MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

/** A POST form for an [adminArea] route, carrying the session's CSRF token. */
fun FlowContent.adminPostForm(action: String, session: AdminSession, content: FORM.() -> Unit) {
  form(action = action, method = FormMethod.post, encType = FormEncType.applicationXWwwFormUrlEncoded) {
    hiddenInput(name = "csrf") { value = session.csrf }
    content()
  }
}

/**
 * The admin end of the navbar (`adminPage(title, ui, navEnd = { adminNav(session, ui) })`): the dashboard link
 * and the logout button after the language switcher, then a full-width small row with who is logged
 * in, so the nav stays compact on narrow screens.
 */
fun FlowContent.adminNav(session: AdminSession, ui: UiLang) {
  div(classes = "d-flex align-items-center gap-2 ms-3") {
    a(href = ui.href("/admin")) { +"Admin" }
    adminPostForm(ui.href("/admin/logout"), session) {
      button(type = ButtonType.submit, classes = "btn btn-outline-secondary btn-sm") { +ui.t(de = "Abmelden", en = "Log out") }
    }
  }
  div(classes = "w-100 text-end small text-body-secondary text-break") {
    +ui.t(de = "Angemeldet als ", en = "Logged in as ")
    code { +session.subject }
  }
}

private fun HTML.loggedOutPage(ui: UiLang) = adminPage(ui.t(de = "Abgemeldet", en = "Logged out"), ui) {
  h1 { +ui.t(de = "Abgemeldet", en = "Logged out") }
  p { a(href = ui.href("/admin/login"), classes = "btn btn-primary") { +ui.t(de = "Wieder anmelden", en = "Log in again") } }
}

private fun HTML.loginFailedPage(ui: UiLang) = adminPage(ui.t(de = "Anmeldung fehlgeschlagen", en = "Login failed"), ui) {
  h1 { +ui.t(de = "Anmeldung fehlgeschlagen", en = "Login failed") }
  p { a(href = ui.href("/admin/login"), classes = "btn btn-primary") { +ui.t(de = "Erneut versuchen", en = "Try again") } }
}

private fun HTML.notInGroupPage(ui: UiLang) = adminPage(ui.t(de = "Kein Zugriff", en = "No access"), ui) {
  h1 { +ui.t(de = "Kein Zugriff", en = "No access") }
  p(classes = "alert alert-danger") {
    +ui.t(de = "Dieses Konto gehört nicht zur Admin-Gruppe.", en = "This account is not in the admin group.")
  }
}

private fun HTML.providerUnavailablePage(ui: UiLang) =
  adminPage(ui.t(de = "Anmeldedienst nicht erreichbar", en = "Login provider unavailable"), ui) {
    h1 { +ui.t(de = "Anmeldedienst nicht erreichbar", en = "Login provider unavailable") }
    p(classes = "alert alert-warning") { +ui.t(de = "Bitte später erneut versuchen.", en = "Please try again later.") }
  }

private fun HTML.adminForbiddenPage(ui: UiLang) = adminPage(ui.t(de = "Nicht erlaubt", en = "Forbidden"), ui) {
  h1 { +ui.t(de = "Nicht erlaubt", en = "Forbidden") }
  p {
    a(href = ui.href("/admin"), classes = "btn btn-outline-secondary") {
      +ui.t(de = "Zurück zum Admin-Bereich", en = "Back to the admin area")
    }
  }
}
