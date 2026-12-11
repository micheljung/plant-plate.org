package com.plantplate.discovery

import com.plantplate.i18n.Lang
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.io.IOException

/**
 * Name suggestions from Photon (OSM autocomplete), called by our server only, never by the browser.
 * One GET per call on [SafeHttp.photonClient]: `q`, `limit` ([PHOTON_LIMIT], so rows survive the
 * filters below), `lang` (`de`/`en`), `osm_tag` repeated for restaurant, cafe and fast_food (Photon
 * OR-s repeated include filters), and `countrycode` repeated for CH and DE: checked live on
 * photon.komoot.io (2026-12-11), repeated `countrycode` returns rows of both countries, so no `bbox`
 * is needed. Rows outside CH/DE are still dropped here.
 *
 * No redirect is followed (a 3xx means misconfiguration); only 2xx `application/json` bodies up to
 * [maxBytes] are read. Every failure is a [DiscoveryException] with fixed text: never the query, the
 * URL or the body.
 */
class PhotonSuggestionSource internal constructor(
  private val http: SafeHttp,
  private val url: String,
  private val maxBytes: Long,
) : SuggestionSource {
  constructor(http: SafeHttp, url: String) : this(http, url, MAX_RESPONSE_BYTES)

  override suspend fun suggest(query: String, lang: Lang, limit: Int): List<Suggestion> {
    val target = url.toHttpUrl().newBuilder()
      .addQueryParameter("q", query)
      .addQueryParameter("limit", PHOTON_LIMIT.toString())
      .addQueryParameter("lang", lang.code)
      .apply { for (tag in OSM_TAGS) addQueryParameter("osm_tag", tag) }
      .apply { for (country in Country.entries) addQueryParameter("countrycode", country.iso) }
      .build()
    val request = Request.Builder().url(target).header("Accept", "application/json").build()
    val body = try {
      http.checkTarget(target)
      http.execute(http.photonClient, request) { response ->
        if (!response.isSuccessful) throw DiscoveryException("photon HTTP ${response.code}")
        val type = response.body.contentType()
        if ("${type?.type}/${type?.subtype}".lowercase() != "application/json") throw DiscoveryException("photon not JSON")
        val source = response.body.source()
        if (source.request(maxBytes + 1)) throw DiscoveryException("photon response too large")
        source.buffer.readUtf8()
      }
    } catch (e: IOException) {
      throw DiscoveryException("photon unreachable (${e.javaClass.simpleName})")
    }
    val rows = try {
      parse(body)
    } catch (e: Exception) {
      throw DiscoveryException("photon response unreadable")
    }
    return rows
      .distinctBy { it.ref }
      .distinctBy { Triple(it.name, it.street, it.city) }
      .take(limit)
  }

  private fun parse(body: String): List<Suggestion> =
    Json.parseToJsonElement(body).jsonObject["features"]?.jsonArray.orEmpty().mapNotNull { feature ->
      val properties = feature.jsonObject["properties"] as? JsonObject ?: return@mapNotNull null
      fun text(name: String) = (properties[name] as? JsonPrimitive)?.contentOrNull
        ?.filterNot { it.isISOControl() }?.trim()?.take(MAX_TEXT_LENGTH)?.takeIf { it.isNotEmpty() }
      val country = Country.fromIso(text("countrycode")?.uppercase()) ?: return@mapNotNull null
      val ref = OsmRef.parse("${text("osm_type")}${text("osm_id")}") ?: return@mapNotNull null
      val name = text("name") ?: return@mapNotNull null
      val street = text("street")?.let { street -> text("housenumber")?.let { "$street $it" } ?: street }
      Suggestion(ref, name, street, text("city"), country)
    }

  companion object {
    const val MAX_RESPONSE_BYTES = 256L shl 10

    /** Rows asked of Photon: more than shown, so enough survive the country filter and the dedupe. */
    const val PHOTON_LIMIT = 15
    private const val MAX_TEXT_LENGTH = 200
    private val OSM_TAGS = listOf("amenity:restaurant", "amenity:cafe", "amenity:fast_food")
  }
}
