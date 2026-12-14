package com.plantplate.plugins

import com.plantplate.discovery.storableUrl
import com.plantplate.i18n.UiLang
import com.plantplate.i18n.uiLang
import com.plantplate.outreach.Listing
import com.plantplate.outreach.RecipientRepository
import io.ktor.server.application.*
import io.ktor.server.html.*
import io.ktor.server.routing.*
import kotlinx.html.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Highest `?page=` served; anything else (missing, negative, not a number, larger) is page 0. */
private const val MAX_PAGE = 1000

/** The `rel` of every outgoing business link: no ranking signal, no opener, no referrer. */
private const val OUTGOING_REL = "nofollow noopener noreferrer"

/**
 * The two public lists, always registered, [RecipientRepository.PAGE_SIZE] rows per `?page=n`:
 * - `GET /catalogue`: approved, named, not delisted businesses with an optional menu link;
 * - `GET /no-reaction`: named, not delisted businesses mailed at least
 *   [RecipientRepository.NO_REACTION_DAYS] days ago without any submission, under a neutral heading.
 *
 * Rows show only name, city and the website host (linked to the stored URL after rule W again), and on
 * `/no-reaction` the live public request count ([Listing.requests]); no date, address or token. Both pages carry a removal-request line to `/impressum`. Nothing is logged.
 */
fun Application.configureListings(repo: RecipientRepository) {
  routing {
    get("/catalogue") {
      val ui = call.uiLang()
      val page = pageOf(call.request.queryParameters["page"])
      val rows = repo.catalogue(page)
      val total = repo.countCatalogue()
      call.respondHtml { cataloguePage(ui, page, rows, total) }
    }
    get("/no-reaction") {
      val ui = call.uiLang()
      val page = pageOf(call.request.queryParameters["page"])
      val rows = repo.noReaction(page)
      val total = repo.countNoReaction()
      call.respondHtml { noReactionPage(ui, page, rows, total) }
    }
  }
}

private fun pageOf(raw: String?): Int = raw?.toIntOrNull()?.takeIf { it in 0..MAX_PAGE } ?: 0

private fun HTML.cataloguePage(ui: UiLang, page: Int, rows: List<Listing>, total: Long) {
  val title = ui.t(de = "Verzeichnis pflanzlicher Angebote", en = "Directory of plant-based options")
  page(title, ui) {
    section(classes = "vg-narrow") {
      h1(classes = "h3 mb-3") { +title }
      p(classes = "text-body-secondary") {
        +ui.t(
          de = "Diese Betriebe haben bestätigt, dass sie klar gekennzeichnete pflanzliche Gerichte anbieten.",
          en = "These businesses have confirmed that they offer clearly labelled plant-based dishes.",
        )
      }
      listing(ui, rows, withMenu = true)
      pager(ui, "/catalogue", page, total)
      removalLine(ui)
    }
  }
}

private fun HTML.noReactionPage(ui: UiLang, page: Int, rows: List<Listing>, total: Long) {
  val title = ui.t(de = "Keine Rückmeldung erhalten", en = "No reply received")
  page(title, ui) {
    section(classes = "vg-narrow") {
      h1(classes = "h3 mb-3") { +title }
      p(classes = "text-body-secondary") {
        +ui.t(
          de = "Diese Betriebe haben wir vor mindestens 30 Tagen angeschrieben und bisher keine Antwort erhalten.",
          en = "We wrote to these businesses at least 30 days ago and have not heard back yet.",
        )
      }
      listing(ui, rows, withMenu = false)
      pager(ui, "/no-reaction", page, total)
      removalLine(ui)
    }
  }
}

private fun FlowContent.listing(ui: UiLang, rows: List<Listing>, withMenu: Boolean) {
  if (rows.isEmpty()) {
    p(classes = "card card-body vg-empty text-center text-body-secondary") { +ui.t(de = "Noch keine Einträge.", en = "No entries yet.") }
    return
  }
  ul(classes = "list-group vg-listing mb-4") {
    for (row in rows) {
      li(classes = "list-group-item") {
        div(classes = "fw-semibold") { +row.name }
        row.city?.let { div(classes = "small text-body-secondary") { +it } }
        row.requests?.let { div(classes = "small") { +requestCountText(ui, it) } }
        val links = listOfNotNull(
          storableUrl(row.website)?.let { url -> url to (url.toHttpUrlOrNull()?.host ?: url) },
          if (withMenu) storableUrl(row.menuUrl)?.let { url -> url to ui.t(de = "Speisekarte", en = "Menu") } else null,
        )
        if (links.isNotEmpty()) {
          div(classes = "small") {
            links.forEachIndexed { index, (url, text) ->
              if (index > 0) +" · "
              a(href = url) {
                rel = OUTGOING_REL
                +text
              }
            }
          }
        }
      }
    }
  }
}

/** Previous/next links within the list, only where such a page has rows. */
private fun FlowContent.pager(ui: UiLang, path: String, page: Int, total: Long) {
  val hasPrevious = page > 0
  val hasNext = (page + 1).toLong() * RecipientRepository.PAGE_SIZE < total && page < MAX_PAGE
  if (!hasPrevious && !hasNext) return
  nav(classes = "d-flex gap-2 mb-4") {
    attributes["aria-label"] = ui.t(de = "Seiten", en = "Pages")
    if (hasPrevious) {
      a(href = ui.href("$path?page=${page - 1}"), classes = "btn btn-outline-secondary") { +ui.t(de = "Vorherige Seite", en = "Previous page") }
    }
    if (hasNext) {
      a(href = ui.href("$path?page=${page + 1}"), classes = "btn btn-outline-secondary") { +ui.t(de = "Nächste Seite", en = "Next page") }
    }
  }
}

private fun FlowContent.removalLine(ui: UiLang) {
  p(classes = "vg-note") {
    id = "removal"
    +ui.t(
      de = "Möchte ein Betrieb hier nicht aufgeführt werden? Bitte melden Sie sich über das ",
      en = "Would a business rather not be listed here? Please get in touch via the ",
    )
    a(href = ui.href("/impressum")) { +ui.t(de = "Impressum", en = "legal notice") }
    +ui.t(de = " melden.", en = ".")
  }
}
