package com.plantplate.discovery

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.io.IOException
import java.text.Normalizer
import java.time.Duration

/** City and region names as typed by the admin. */
object PlaceName {
  private val allowed = Regex("""^[\p{L} .'/()-]{1,80}$""")

  /** NFC-normalised and trimmed, or null if the name has characters outside the allow-list. */
  fun normalize(raw: String?): String? {
    val name = Normalizer.normalize(raw?.trim().orEmpty(), Normalizer.Form.NFC)
    return name.takeIf { allowed.matches(it) }
  }
}

/** Restaurant names as typed by a visitor for the name lookup. */
object RestaurantName {
  private val allowed = Regex("""^[\p{L}\p{N} &'.,/()+-]{1,100}$""")

  /**
   * Curly apostrophes and dashes mapped to `'` and `-`, NFC-normalised and trimmed, or null if the
   * name is empty, longer than 100 characters or has characters outside the allow-list.
   */
  fun normalize(raw: String?): String? {
    val name = Normalizer.normalize(mapPunctuation(raw.orEmpty()), Normalizer.Form.NFC).trim()
    return name.takeIf { allowed.matches(it) }
  }
}

/** The country and city area statements (`.c`, optional `.r`, `.a`) shared by both queries. */
private fun StringBuilder.appendAreas(country: Country, cityName: String, regionName: String?) {
  append("area[\"ISO3166-1\"=\"${country.iso}\"][\"admin_level\"=\"2\"]->.c;\n")
  if (regionName != null) {
    val boundary = "area[\"boundary\"=\"administrative\"]${country.regionAdminLevel}"
    append("($boundary[\"name\"=\"${qlEscape(regionName)}\"];$boundary[\"name:de\"=\"${qlEscape(regionName)}\"];)->.r;\n")
  }
  append("area[\"boundary\"=\"administrative\"]${country.cityAdminLevel}[\"name\"=\"${qlEscape(cityName)}\"]->.a;\n")
}

private val addressTags = listOf("website", "contact:website", "email", "contact:email")

/**
 * Overpass QL for the visitor name lookup: places in [city] whose `name` contains [name] (see
 * [overpassNameRegex]), with a website or e-mail tag, at most 50 elements. No region: an ambiguous
 * city name matches every municipality of that name in the country.
 */
fun overpassNameQuery(country: Country, city: String, name: String): String {
  val cityName = requireNotNull(PlaceName.normalize(city)) { "invalid city" }
  val regex = overpassNameRegex(name)
  return buildString {
    append("[out:json][timeout:20];\n")
    appendAreas(country, cityName, null)
    append("(\n")
    for (tag in addressTags) {
      append("  nwr[\"amenity\"~\"^(restaurant|cafe|fast_food)$\"][\"$tag\"][\"name\"~\"${qlEscape(regex)}\",i](area.a)(area.c);\n")
    }
    append(");\n")
    append("out tags center 50;\n")
  }
}

/**
 * Overpass QL for one picked object [ref]: returned only if it is a restaurant, café or fast-food
 * place with a website or e-mail tag inside CH or DE, so a posted arbitrary id yields nothing. The id
 * is a number, so nothing needs escaping.
 */
fun overpassIdQuery(ref: OsmRef): String = buildString {
  append("[out:json][timeout:10];\n")
  append("(")
  for (country in Country.entries) append("area[\"ISO3166-1\"=\"${country.iso}\"][\"admin_level\"=\"2\"];")
  append(")->.c;\n")
  append("(\n")
  for (tag in addressTags) {
    append("  ${ref.type.overpass}(${ref.id})[\"amenity\"~\"^(restaurant|cafe|fast_food)$\"][\"$tag\"](area.c);\n")
  }
  append(");\n")
  append("out tags center 1;\n")
}

/**
 * Overpass QL for restaurants, cafés and fast-food places in a city. Areas are selected by tag only
 * (the `(area.x)` filter does not apply to `area` statements) and intersected on the element query.
 * A region (canton or German state) is matched by `name` or `name:de`, because many Swiss cantons
 * carry a bilingual `name` such as `Bern/Berne`.
 */
fun overpassQuery(country: Country, city: String, region: String?): String {
  val cityName = requireNotNull(PlaceName.normalize(city)) { "invalid city" }
  val regionName = region?.let { requireNotNull(PlaceName.normalize(it)) { "invalid region" } }
  val filters = if (regionName == null) "(area.a)(area.c)" else "(area.a)(area.r)(area.c)"
  return buildString {
    append("[out:json][timeout:60];\n")
    appendAreas(country, cityName, regionName)
    append("(\n")
    for (tag in addressTags) {
      append("  nwr[\"amenity\"~\"^(restaurant|cafe|fast_food)$\"][\"$tag\"]$filters;\n")
    }
    append(");\n")
    append("out tags center;\n")
  }
}

/** QL string escaping; the name allow-lists already exclude both characters. */
private fun qlEscape(value: String): String = value.replace("\\", "\\\\").replace("\"", "\\\"")

/**
 * Queries Overpass through [SafeHttp]'s Overpass client: JSON only, 90 s, [maxBytes] body cap, one
 * query at a time, no automatic retry. Every failure becomes a readable [DiscoveryException].
 */
class OverpassPlaceSource internal constructor(
  private val http: SafeHttp,
  private val url: String,
  private val apiKey: String?,
  private val maxBytes: Long,
) : PlaceSource {
  constructor(http: SafeHttp, url: String, apiKey: String? = null) : this(http, url, apiKey, MAX_RESPONSE_BYTES)

  private val mutex = Mutex()

  override suspend fun find(country: Country, city: String, region: String?): List<OsmPlace> {
    val query = try {
      overpassQuery(country, city, region)
    } catch (e: IllegalArgumentException) {
      throw DiscoveryException("City or region contains characters that are not allowed")
    }
    return parse(mutex.withLock { post(query) })
  }

  /**
   * Waits at most [lockWait] for the lock an admin job may hold ([OverpassLockBusy] otherwise, with
   * nothing charged), then calls [charge] inside the lock, right before the request:
   * false throws [GlobalBudgetExhausted] and sends nothing.
   */
  override suspend fun findByName(country: Country, city: String, name: String, lockWait: Duration, charge: () -> Boolean): List<OsmPlace> {
    val query = try {
      overpassNameQuery(country, city, name)
    } catch (e: IllegalArgumentException) {
      throw DiscoveryException("Name or city contains characters that are not allowed")
    }
    return parse(chargedPost(query, lockWait, charge))
  }

  /** Like [findByName]: the same lock wait, the charge inside the lock. */
  override suspend fun findById(ref: OsmRef, lockWait: Duration, charge: () -> Boolean): OsmPlace? =
    parse(chargedPost(overpassIdQuery(ref), lockWait, charge)).firstOrNull()

  /**
   * Waits at most [lockWait] for the lock ([OverpassLockBusy] otherwise, nothing charged), then
   * [charge] inside the lock right before the request (false: [GlobalBudgetExhausted], nothing sent).
   */
  private suspend fun chargedPost(query: String, lockWait: Duration, charge: () -> Boolean): String {
    withTimeoutOrNull(lockWait.toMillis()) { mutex.lock() } ?: throw OverpassLockBusy()
    try {
      if (!charge()) throw GlobalBudgetExhausted()
      return post(query)
    } finally {
      mutex.unlock()
    }
  }

  /** One Overpass request; the caller holds [mutex]. */
  private suspend fun post(query: String): String {
    val target = url.toHttpUrl()
    val request = Request.Builder()
      .url(target)
      .header("Accept", "application/json")
      .apply { if (apiKey != null) header("X-API-Key", apiKey) }
      .post(FormBody.Builder().add("data", query).build())
      .build()
    return try {
      http.checkTarget(target)
      http.execute(http.overpassClient, request) { response ->
        when {
          response.code == 429 -> throw DiscoveryException("Overpass is busy (HTTP 429); try again later")
          response.code == 504 -> throw DiscoveryException("Overpass timed out (HTTP 504); narrow the search")
          !response.isSuccessful -> throw DiscoveryException("Overpass returned HTTP ${response.code}")
        }
        val type = response.body.contentType()
        if ("${type?.type}/${type?.subtype}".lowercase() != "application/json") {
          throw DiscoveryException("Overpass returned an unexpected content type")
        }
        val source = response.body.source()
        if (source.request(maxBytes + 1)) throw DiscoveryException("Result too large; narrow the search")
        source.buffer.readUtf8()
      }
    } catch (e: IOException) {
      throw DiscoveryException("Overpass is unreachable (${e.javaClass.simpleName})")
    }
  }

  private fun parse(body: String): List<OsmPlace> {
    val root = try {
      Json.parseToJsonElement(body).jsonObject
    } catch (e: Exception) {
      throw DiscoveryException("Could not read the Overpass response")
    }
    // Overpass reports a query timeout or memory limit as a 200 with a runtime-error remark.
    val remark = (root["remark"] as? JsonPrimitive)?.contentOrNull
    if (remark != null && "error" in remark) throw DiscoveryException("Overpass could not finish the query; narrow the search")
    return try {
      root["elements"]?.jsonArray.orEmpty().mapNotNull { element ->
        val obj = element.jsonObject
        val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val tags = obj["tags"] as? JsonObject ?: JsonObject(emptyMap())
        fun tag(name: String) = (tags[name] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        OsmPlace(
          osmId = "$type/$id",
          name = tag("name"),
          website = tag("website") ?: tag("contact:website"),
          email = tag("email") ?: tag("contact:email"),
          street = tag("addr:street")?.let { street -> tag("addr:housenumber")?.let { "$street $it" } ?: street },
          place = tag("addr:city"),
          postcode = tag("addr:postcode"),
          country = tag("addr:country"),
        )
      }
    } catch (e: IllegalArgumentException) {
      throw DiscoveryException("Could not read the Overpass response")
    }
  }

  companion object {
    const val MAX_RESPONSE_BYTES = 16L shl 20
  }
}
