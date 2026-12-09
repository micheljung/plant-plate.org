package com.vegangastro.plugins

import io.ktor.server.application.*
import io.ktor.server.html.*
import io.ktor.server.routing.*
import kotlinx.html.*

/** Impressum and privacy routes. The legal text is supplied by the site owner; until then a marked placeholder. */
fun Application.configureLegal() {
  routing {
    get("/impressum") { call.respondHtml { legalPage("Impressum") } }
    get("/privacy") { call.respondHtml { legalPage("Datenschutz / Privacy") } }
  }
}

private fun HTML.legalPage(title: String) = page(title) {
  h1 { +title }
  p(classes = "placeholder") {
    strong { +"PLATZHALTER / PLACEHOLDER: " }
    +"Der rechtliche Text folgt. / The legal text will follow."
  }
}
