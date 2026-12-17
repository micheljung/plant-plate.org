package com.plantplate.discovery

import com.plantplate.i18n.Lang

/**
 * One OSM object, as `N123`, `W123` or `R123` ([code]). [toString] prints only the type name, so an
 * accidental log line or exception message never carries the id.
 */
data class OsmRef(val type: Type, val id: Long) {
  enum class Type(val overpass: String) { N("node"), W("way"), R("relation") }

  val code: String get() = "${type.name}$id"

  override fun toString(): String = "OsmRef"

  companion object {
    private val pattern = Regex("^[NWR][1-9][0-9]{0,11}$")

    /** Strict: an upper-case type letter and a positive id of at most 12 digits, else null. */
    fun parse(raw: String?): OsmRef? {
      if (raw == null || !pattern.matches(raw)) return null
      return OsmRef(Type.valueOf(raw.substring(0, 1)), raw.substring(1).toLong())
    }
  }
}

/**
 * One dropdown row: [street] includes the house number when known; [lat] and [lon] are Photon's point
 * (WGS84, 5 decimals) or null when it gave no valid one. Never stored. [toString] prints
 * only the type name, so a name, street or coordinate never reaches a log line by accident.
 */
data class Suggestion(
  val ref: OsmRef,
  val name: String,
  val street: String?,
  val city: String?,
  val country: Country,
  val lat: Double? = null,
  val lon: Double? = null,
) {
  override fun toString(): String = "Suggestion"
}

interface SuggestionSource {
  /**
   * Restaurants, cafés and fast-food places in CH and DE matching the typed [query], at most [limit],
   * with names in [lang] where the source has them. Every failure is a [DiscoveryException].
   */
  suspend fun suggest(query: String, lang: Lang, limit: Int): List<Suggestion>
}

/** Wired when no outbound client exists (tests): nothing may call it. */
object DisabledSuggestionSource : SuggestionSource {
  override suspend fun suggest(query: String, lang: Lang, limit: Int): List<Suggestion> =
    throw IllegalStateException("suggestions are disabled")
}
