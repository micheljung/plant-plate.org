package com.plantplate.plugins

import com.plantplate.i18n.UiLang
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.html.*
import io.ktor.server.response.*
import kotlinx.html.*
import kotlinx.html.stream.createHTML

/** Request and response header of the in-place pick flow; a rendering switch only, not a CSRF defence. */
internal const val FRAGMENT_HEADER = "X-VG-Fragment"

/** The request asks for an HTML fragment instead of a full page (`X-VG-Fragment: 1`, sent by `suggest.js`). */
internal fun ApplicationCall.wantsFragment(): Boolean = request.headers[FRAGMENT_HEADER] == "1"

/**
 * In fragment mode only a same-origin fetch may ask: `Sec-Fetch-Site` absent or `same-origin`
 * (as `POST /suggest`). Full-page requests are not affected.
 */
internal fun ApplicationCall.fragmentSiteAllowed(): Boolean {
  if (!wantsFragment()) return true
  val fetchSite = request.headers["Sec-Fetch-Site"]
  return fetchSite == null || fetchSite == "same-origin"
}

/**
 * Responds [full] as a page, or with `X-VG-Fragment: 1` the [fragment] inside `div.vg-pick-step`
 * (no shell, no script), with `X-VG-Fragment: 1` and `Cache-Control: no-store` on the response.
 * Every response appends `Vary: X-VG-Fragment`, keeping a `Vary: Accept-Language` added by `uiLang()`.
 * The fragment is built with kotlinx.html text and attribute setters only (escaped), never `unsafe`.
 */
internal suspend fun ApplicationCall.respondView(
  status: HttpStatusCode = HttpStatusCode.OK,
  full: HTML.() -> Unit,
  fragment: FlowContent.() -> Unit,
) {
  response.headers.append(HttpHeaders.Vary, FRAGMENT_HEADER)
  if (!wantsFragment()) return respondHtml(status, full)
  response.headers.append(FRAGMENT_HEADER, "1")
  // The handlers set no-store themselves; the StatusPages handlers (429 before the handler) do not.
  if (response.headers[HttpHeaders.CacheControl] == null) response.headers.append(HttpHeaders.CacheControl, "no-store")
  val html = createHTML().div(classes = "vg-pick-step") { fragment() }
  respondText(html, ContentType.Text.Html.withCharset(Charsets.UTF_8), status)
}

/** A [StatusView] as a full page (with Back) or as a fragment (with the retry button). */
internal suspend fun ApplicationCall.respondStatus(status: HttpStatusCode = HttpStatusCode.OK, ui: UiLang, view: StatusView) =
  respondView(status, full = { statusPage(ui, view) }, fragment = { statusBody(ui, view, back = false) })

/**
 * Restores the search form in the pick flow (`suggest.js` handles the click); a fragment's way back.
 * Not [primary] where the fragment has its own main action (the language buttons).
 */
internal fun FlowContent.retryButton(ui: UiLang, primary: Boolean = true) {
  p {
    button(type = ButtonType.button, classes = if (primary) "btn btn-primary" else "btn btn-outline-secondary") {
      attributes["data-vg-retry"] = ""
      +ui.t(de = "Neue Suche", en = "New search")
    }
  }
}
