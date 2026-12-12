package com.plantplate.plugins

import com.plantplate.i18n.Lang
import com.plantplate.i18n.UiLang
import kotlinx.html.*

/**
 * The shared shell of every HTML page: head with the self-hosted stylesheets, the navbar, the page
 * content in a container and the legal footer, all in the one language of [ui] (`<html lang>` too).
 * The navbar ends with the language switcher (links from [UiLang.switchHref], no cookie, no script);
 * brand and footer links carry an explicitly chosen language on ([UiLang.href]). With
 * [refreshSeconds] the browser reloads the page by itself (plain meta refresh, no script). [navEnd]
 * fills the right end of the navbar after the switcher (the admin pages pass `adminNav`).
 *
 * Shell text appears on every page, and several tests assert that certain strings never appear on a
 * page (the tips path, parts of submitted addresses, script and CSS imports; see `LayoutTest`): no
 * links or text beyond the brand, the switcher, the nav slot and the legal footer.
 */
internal fun HTML.page(
  title: String,
  ui: UiLang,
  refreshSeconds: Int? = null,
  navEnd: (FlowContent.() -> Unit)? = null,
  content: FlowContent.() -> Unit,
) {
  lang = ui.lang.code
  head {
    meta(charset = "utf-8")
    meta(name = "viewport", content = "width=device-width, initial-scale=1")
    meta(name = "theme-color", content = "#0f7a55")
    refreshSeconds?.let { meta { httpEquiv = "refresh"; this.content = it.toString() } }
    title { +title }
    link(rel = "stylesheet", href = StaticAssets.url("css/bootstrap.min.css"))
    link(rel = "stylesheet", href = StaticAssets.url("css/app.css"))
  }
  body {
    a(href = "#main", classes = "vg-skip") { +ui.t(de = "Zum Inhalt springen", en = "Skip to content") }
    nav(classes = "navbar vg-nav mb-4") {
      div(classes = "container") {
        a(href = ui.href("/"), classes = "navbar-brand") { +"plant-plate.org" }
        languageSwitch(ui)
        navEnd?.invoke(this)
      }
    }
    main(classes = "container pb-5") {
      id = "main"
      attributes["tabindex"] = "-1"
      content()
    }
    footer {
      div(classes = "container py-3 small text-body-secondary") {
        a(href = ui.href("/impressum")) { +ui.t(de = "Impressum", en = "Legal notice") }
        +" · "
        a(href = ui.href("/privacy")) { +ui.t(de = "Datenschutz", en = "Privacy") }
      }
    }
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
