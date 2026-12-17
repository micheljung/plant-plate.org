package com.plantplate.plugins

import com.plantplate.discovery.storableUrl
import com.plantplate.i18n.UiLang
import com.plantplate.i18n.uiLang
import com.plantplate.outreach.Listing
import com.plantplate.outreach.OsmListingRepository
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
 * - `GET /catalogue`: approved, named, not delisted businesses with an optional menu link (`?page=n`), then, if
 *   there are any, a separate section of OSM-imported places ([OsmListingRepository]) in two groups by neutral
 *   label (`only`, `yes`), paged by `?osm=n` independently; both parameters stay in every pager link;
 * - `GET /no-reaction`: named, not delisted businesses mailed at least
 *   [RecipientRepository.NO_REACTION_DAYS] days ago without any submission, under a neutral heading.
 *
 * Rows show only name, city and the website host (linked to the stored URL after rule W again), and on
 * `/no-reaction` the live public request count ([Listing.requests]); no date, address or token. Both pages carry a removal-request line to `/impressum`. Nothing is logged.
 */
fun Application.configureListings(repo: RecipientRepository, osm: OsmListingRepository) {
  routing {
    get("/catalogue") {
      val ui = call.uiLang()
      val page = pageOf(call.request.queryParameters["page"])
      val osmPage = pageOf(call.request.queryParameters["osm"])
      val rows = repo.catalogue(page)
      val total = repo.countCatalogue()
      val groups = OSM_LABELS.map { label ->
        OsmGroup(label, osm.list(label, osmPage).map { Listing(it.name, it.city, it.website) }, osm.count(label))
      }
      call.respondHtml { cataloguePage(ui, page, rows, total, osmPage, groups) }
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

/** The imported labels in display order; `only` is shown first. */
private val OSM_LABELS = listOf("only", "yes")

/** One label group of the OSM section: this page's [rows] and the group's [total]. */
private class OsmGroup(val label: String, val rows: List<Listing>, val total: Long)

private fun pageOf(raw: String?): Int = raw?.toIntOrNull()?.takeIf { it in 0..MAX_PAGE } ?: 0

private fun HTML.cataloguePage(ui: UiLang, page: Int, rows: List<Listing>, total: Long, osmPage: Int, groups: List<OsmGroup>) {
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
      pager(ui, "/catalogue", "page", page, total, "osm" to osmPage)
      osmSection(ui, page, osmPage, groups)
      removalLine(ui)
    }
  }
}

private fun osmLabelText(ui: UiLang, label: String): String = when (label) {
  "only" -> ui.t(de = "Rein pflanzlich", en = "Purely plant-based")
  else -> ui.t(de = "Bietet pflanzliche Optionen", en = "Offers plant-based options")
}

/** The OSM-imported places, only when there are any: a source note and one list per label, paged by `?osm=n`. */
private fun FlowContent.osmSection(ui: UiLang, page: Int, osmPage: Int, groups: List<OsmGroup>) {
  if (groups.all { it.total == 0L }) return
  section {
    id = "osm-listings"
    h2(classes = "h4 mt-4 mb-2") { +ui.t(de = "Aus OpenStreetMap", en = "From OpenStreetMap") }
    p(classes = "text-body-secondary") {
      +ui.t(
        de = "Diese Orte sind in OpenStreetMap von der Community entsprechend gekennzeichnet und von den Betrieben nicht bestätigt. Daten ",
        en = "These places are tagged accordingly in OpenStreetMap by its community and have not been confirmed by the businesses. Data ",
      )
      a(href = "https://www.openstreetmap.org/copyright") {
        rel = OUTGOING_REL
        +ui.t(de = "© OpenStreetMap-Mitwirkende (ODbL)", en = "© OpenStreetMap contributors (ODbL)")
      }
      +"."
    }
    for (group in groups) {
      if (group.total == 0L) continue
      h3(classes = "h5 mt-3") {
        id = "osm-${group.label}"
        +osmLabelText(ui, group.label)
      }
      listing(ui, group.rows, withMenu = false)
    }
    val total = groups.maxOf { it.total }
    pager(ui, "/catalogue", "osm", osmPage, total, "page" to page)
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
      pager(ui, "/no-reaction", "page", page, total)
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

/**
 * Previous/next links within the list, only where such a page has rows. [param] is the list's page
 * parameter; [other] is another list's parameter, kept in the links while it is not on its first page.
 */
private fun FlowContent.pager(ui: UiLang, path: String, param: String, page: Int, total: Long, other: Pair<String, Int>? = null) {
  fun href(n: Int): String {
    val extra = other?.takeIf { it.second > 0 }?.let { "&${it.first}=${it.second}" }.orEmpty()
    return ui.href("$path?$param=$n$extra")
  }
  val hasPrevious = page > 0
  val hasNext = (page + 1).toLong() * RecipientRepository.PAGE_SIZE < total && page < MAX_PAGE
  if (!hasPrevious && !hasNext) return
  nav(classes = "d-flex gap-2 mb-4") {
    attributes["aria-label"] = ui.t(de = "Seiten", en = "Pages")
    if (hasPrevious) {
      a(href = href(page - 1), classes = "btn btn-outline-secondary") { +ui.t(de = "Vorherige Seite", en = "Previous page") }
    }
    if (hasNext) {
      a(href = href(page + 1), classes = "btn btn-outline-secondary") { +ui.t(de = "Nächste Seite", en = "Next page") }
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
