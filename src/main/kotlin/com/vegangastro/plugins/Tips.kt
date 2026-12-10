package com.vegangastro.plugins

import io.ktor.server.application.*
import io.ktor.server.html.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.html.*

/**
 * `/tips/de` and `/tips/en`: the pages `{{Website-URL}}` links to when `WEBSITE_URL` is unset.
 * The final copy is supplied by the site owner; until then a marked placeholder.
 */
fun Application.configureTips() {
  routing {
    get("/tips") { call.respondRedirect("/tips/de") }
    get("/tips/de") { call.respondHtml { germanTipsPage() } }
    get("/tips/en") { call.respondHtml { englishTipsPage() } }
  }
}

private fun HTML.germanTipsPage() = page("Ideen für eine pflanzliche Speisekarte", "de") {
  h1 { +"Ideen für eine pflanzliche Speisekarte" }
  p(classes = "vg-placeholder alert alert-warning") {
    strong { +"PLATZHALTER / PLACEHOLDER: " }
    +"Die endgültigen Tipps folgen."
  }
  ul(classes = "list-group mb-3") {
    li(classes = "list-group-item") { +"Ein bestehendes Gericht pflanzlich anbieten, zum Beispiel mit Hülsenfrüchten statt Fleisch." }
    li(classes = "list-group-item") { +"Pflanzliche Gerichte auf der Karte gut sichtbar kennzeichnen." }
    li(classes = "list-group-item") { +"Pflanzliche Milch für Kaffee bereithalten." }
  }
  p { a(href = "/tips/en", classes = "btn btn-outline-secondary btn-sm") { +"English" } }
}

private fun HTML.englishTipsPage() = page("Ideas for a plant-based menu", "en") {
  h1 { +"Ideas for a plant-based menu" }
  p(classes = "vg-placeholder alert alert-warning") {
    strong { +"PLATZHALTER / PLACEHOLDER: " }
    +"The final tips will follow."
  }
  ul(classes = "list-group mb-3") {
    li(classes = "list-group-item") { +"Offer an existing dish in a plant-based version, for example with pulses instead of meat." }
    li(classes = "list-group-item") { +"Mark plant-based dishes clearly on the menu." }
    li(classes = "list-group-item") { +"Keep a plant-based milk for coffee." }
  }
  p { a(href = "/tips/de", classes = "btn btn-outline-secondary btn-sm") { +"Deutsch" } }
}
