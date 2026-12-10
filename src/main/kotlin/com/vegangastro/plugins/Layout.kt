package com.vegangastro.plugins

import kotlinx.html.*

/**
 * The shared shell of every HTML page: head with the self-hosted stylesheets, the navbar, the page
 * content in a container and the legal footer. With [refreshSeconds] the browser reloads the page
 * by itself (plain meta refresh, no script). [navEnd] fills the right end of the navbar (the admin
 * pages pass `adminNav`).
 *
 * Shell text appears on every page, and several tests assert that certain strings never appear on a
 * page (the tips path, parts of submitted addresses, script and CSS imports; see `LayoutTest`): no
 * links or text beyond the brand, the nav slot and the legal footer.
 */
internal fun HTML.page(
  title: String,
  language: String = "de",
  refreshSeconds: Int? = null,
  navEnd: (FlowContent.() -> Unit)? = null,
  content: FlowContent.() -> Unit,
) {
  lang = language
  head {
    meta(charset = "utf-8")
    meta(name = "viewport", content = "width=device-width, initial-scale=1")
    refreshSeconds?.let { meta { httpEquiv = "refresh"; this.content = it.toString() } }
    title { +title }
    link(rel = "stylesheet", href = "/static/css/bootstrap.min.css")
    link(rel = "stylesheet", href = "/static/css/app.css")
  }
  body {
    nav(classes = "navbar bg-body-tertiary border-bottom mb-4") {
      div(classes = "container") {
        a(href = "/", classes = "navbar-brand") { +"vegan-gastro.com" }
        navEnd?.invoke(this)
      }
    }
    main(classes = "container pb-5") { content() }
    footer {
      div(classes = "container py-3 border-top small text-body-secondary") {
        a(href = "/impressum") { +"Impressum" }
        +" · "
        a(href = "/privacy") { +"Datenschutz / Privacy" }
      }
    }
  }
}
