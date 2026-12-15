package com.plantplate.plugins

import com.plantplate.i18n.Lang
import com.plantplate.i18n.UiLang
import kotlinx.html.*

/**
 * The shared shell of every HTML page: head with the self-hosted stylesheets, the navbar, the page
 * content and the legal footer, all in the one language of [ui] (`<html lang>` too).
 *
 * The navbar starts with the brand (`a.vg-brand`: the logo `static/img/logo.svg`, "plant-plate" and
 * `span.vg-brand-tld` ".org"); public pages then carry the main nav (`ul.vg-mainnav` inside the one
 * `<nav>`: how it works, numbers, directory, for businesses), then the language switcher (links from
 * [UiLang.switchHref], no cookie, no script). Brand, main nav and footer links carry an explicitly
 * chosen language on ([UiLang.href]). With [refreshSeconds] the browser reloads the page by itself
 * (plain meta refresh, no script). [navEnd] fills the right end of the navbar after the switcher.
 *
 * [admin] drops the main nav and `css/fonts.css` (the admin CSP blocks fonts); admin pages never
 * pass it themselves but render through [adminPage]. [wide] renders `main` without `.container`, for
 * pages whose sections bring their own containers. [stylesheets] adds further `/static` stylesheets
 * (paths relative to `/static`) between Bootstrap and `css/app.css`, so the app's rules win; only the landing page with the hero map passes one.
 *
 * Shell text appears on every page, and several tests assert that certain strings never appear on a
 * page (the tips path, parts of submitted addresses, script and CSS imports, a word public copy avoids; see
 * `LayoutTest`): no links or text beyond the brand, the main nav, the switcher, the nav slot and the
 * legal footer.
 */
internal fun HTML.page(
  title: String,
  ui: UiLang,
  refreshSeconds: Int? = null,
  navEnd: (FlowContent.() -> Unit)? = null,
  admin: Boolean = false,
  wide: Boolean = false,
  stylesheets: List<String> = emptyList(),
  content: FlowContent.() -> Unit,
) {
  lang = ui.lang.code
  head {
    meta(charset = "utf-8")
    meta(name = "viewport", content = "width=device-width, initial-scale=1")
    meta(name = "theme-color", content = "#F5F3EC")
    refreshSeconds?.let { meta { httpEquiv = "refresh"; this.content = it.toString() } }
    title { +title }
    link(rel = "stylesheet", href = StaticAssets.url("css/bootstrap.min.css"))
    for (path in stylesheets) link(rel = "stylesheet", href = StaticAssets.url(path))
    link(rel = "stylesheet", href = StaticAssets.url("css/app.css"))
    if (!admin) link(rel = "stylesheet", href = StaticAssets.url("css/fonts.css"))
  }
  body {
    a(href = "#main", classes = "vg-skip") { +ui.t(de = "Zum Inhalt springen", en = "Skip to content") }
    nav(classes = "navbar vg-nav") {
      attributes["aria-label"] = ui.t(de = "Hauptnavigation", en = "Main navigation")
      div(classes = "container") {
        a(href = ui.href("/"), classes = "navbar-brand vg-brand") {
          img(src = StaticAssets.url("img/logo.svg"), alt = "") {
            width = "34"
            height = "34"
          }
          +"plant-plate"
          span(classes = "vg-brand-tld") { +".org" }
        }
        if (!admin) mainNav(ui)
        languageSwitch(ui)
        navEnd?.invoke(this)
      }
    }
    main(classes = if (wide) "pb-5" else "container pb-5") {
      id = "main"
      attributes["tabindex"] = "-1"
      content()
    }
    footer {
      div(classes = "container vg-footer") {
        span { +ui.t(de = "© plant-plate.org · nicht-kommerzielle Initiative", en = "© plant-plate.org · non-commercial initiative") }
        span(classes = "vg-footer-links") {
          a(href = ui.href("/impressum")) { +ui.t(de = "Impressum", en = "Legal notice") }
          a(href = ui.href("/privacy")) { +ui.t(de = "Datenschutz", en = "Privacy") }
        }
      }
    }
  }
}

/** An admin page: [page] with `admin = true`, so no admin page can link the fonts or the public nav. */
internal fun HTML.adminPage(
  title: String,
  ui: UiLang,
  refreshSeconds: Int? = null,
  navEnd: (FlowContent.() -> Unit)? = null,
  content: FlowContent.() -> Unit,
) = page(title, ui, refreshSeconds, navEnd, admin = true, content = content)

/** The public main nav: anchors on the landing page and the directory. */
private fun FlowContent.mainNav(ui: UiLang) {
  ul(classes = "vg-mainnav") {
    li { a(href = ui.href("/") + "#how") { +ui.t(de = "So funktioniert's", en = "How it works") } }
    li { a(href = ui.href("/") + "#numbers") { +ui.t(de = "Zahlen", en = "Numbers") } }
    li { a(href = ui.href("/catalogue")) { +ui.t(de = "Verzeichnis", en = "Directory") } }
    li { a(href = ui.href("/") + "#businesses") { +ui.t(de = "Für Betriebe", en = "For businesses") } }
  }
}

/** DE | EN, the current language marked active; each link is labelled in its own language. */
private fun FlowContent.languageSwitch(ui: UiLang) {
  div(classes = "btn-group btn-group-sm ms-auto") {
    role = "group"
    attributes["aria-label"] = ui.t(de = "Sprache", en = "Language")
    for (lang in Lang.entries) {
      val current = lang == ui.lang
      a(href = ui.switchHref(lang), classes = if (current) "btn btn-secondary active" else "btn btn-outline-secondary") {
        attributes["hreflang"] = lang.code
        attributes["lang"] = lang.code
        if (current) attributes["aria-current"] = "true"
        +lang.code.uppercase()
      }
    }
  }
}
