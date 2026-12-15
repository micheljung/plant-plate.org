package com.plantplate.tools

import com.plantplate.discovery.storableUrl
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintStream

/**
 * Turns `osmium export` output into the point features of the map's `places` layer:
 * `osmium export --add-unique-id=type_id -f geojsonseq in.osm.pbf | ./gradlew -q placesGeoJson > places.geojsonl`.
 * Reads line-delimited GeoJSON features from stdin (an RS character (0x1e) before a feature, as osmium's
 * geojsonseq writes it, is tolerated) and writes one single-line point feature per accepted object.
 *
 * `--add-unique-id=type_id` makes osmium add a top-level feature `id` such as `n123`, `w45` (a way exported as
 * a LineString) or `a12` (an area, exported as a Polygon or MultiPolygon). An area id `a<k>` has k = way id * 2
 * for an area from a way and k = relation id * 2 + 1 for one from a relation, so `a12` is `way/6` and `a13` is
 * `relation/6`. That becomes `osm_ref` (`node/123`, `way/45`, `relation/6`, the form of `/map/counts.json`).
 * A closed way can arrive twice (as `w6` and as `a12`); the stream keeps the first line per `osm_ref`.
 *
 * The output properties are an allowlist: `osm_ref`, `name`, `street` (street, a space, house number;
 * either part may be missing), `city`, `website` (rule W, see `storableUrl`). Every other tag, notably
 * any e-mail or phone tag, is dropped here and never copied. Only amenity restaurant, cafe and
 * fast_food with a non-blank name are kept. A name containing `@` drops the whole feature (it may be an
 * address); a website with userinfo (user or password) is emptied.
 *
 * Ways and relations become one point: the centre of the bounding box of all their coordinates. This is
 * an approximation (for a concave or L-shaped building the point may lie outside it), good enough for a pin.
 */
fun main() {
  val reader = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
  val out = PrintStream(System.out, false, Charsets.UTF_8)
  var read = 0L
  var written = 0L
  placeLines(reader.lineSequence().onEach { read++ }).forEach {
    out.println(it)
    written++
  }
  out.flush()
  System.err.println("placesGeoJson: read $read lines, wrote $written places")
}

private val ID = Regex("^([nwra])(\\d+)$")
private val AMENITIES = setOf("restaurant", "cafe", "fast_food")

/** The accepted places of a stream of input lines, the first line per `osm_ref` only. */
fun placeLines(lines: Sequence<String>): Sequence<String> {
  val seen = HashSet<String>()
  return lines.mapNotNull { placeFeature(it) }.filter { feature ->
    seen.add(Json.parseToJsonElement(feature).jsonObject["properties"]!!.jsonObject["osm_ref"]!!.jsonPrimitive.content)
  }
}

/** One output line for one input line, or null when the line is not an accepted place. */
fun placeFeature(line: String): String? {
  val text = line.trim { it <= ' ' }
  if (text.isEmpty()) return null
  val feature = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
  val properties = feature["properties"] as? JsonObject ?: return null
  fun tag(key: String): String? = (properties[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull?.trim()?.ifEmpty { null }

  if (tag("amenity") !in AMENITIES) return null
  val name = tag("name")?.takeIf { '@' !in it } ?: return null
  val ref = osmRef((feature["id"] as? JsonPrimitive)?.contentOrNull ?: tag("@id")) ?: return null
  val (lon, lat) = centre(feature["geometry"]) ?: return null
  val street = listOfNotNull(tag("addr:street"), tag("addr:housenumber")).joinToString(" ")
  val website = storableUrl(tag("website") ?: tag("contact:website"))?.takeUnless { hasUserInfo(it) } ?: ""
  return buildJsonObject {
    put("type", "Feature")
    put("geometry", buildJsonObject {
      put("type", "Point")
      put("coordinates", buildJsonArray {
        add(JsonPrimitive(lon))
        add(JsonPrimitive(lat))
      })
    })
    put("properties", buildJsonObject {
      put("osm_ref", ref)
      put("name", name)
      put("street", street)
      put("city", tag("addr:city") ?: "")
      put("website", website)
    })
  }.toString()
}

private fun hasUserInfo(url: String): Boolean {
  val parsed = url.toHttpUrlOrNull() ?: return true
  return parsed.username.isNotEmpty() || parsed.password.isNotEmpty()
}

private fun osmRef(id: String?): String? {
  val match = id?.let { ID.matchEntire(it) } ?: return null
  val number = match.groupValues[2].toLongOrNull() ?: return null
  return when (match.groupValues[1]) {
    "n" -> "node/$number"
    "w" -> "way/$number"
    "a" -> if (number % 2 == 0L) "way/${number / 2}" else "relation/${(number - 1) / 2}"
    else -> "relation/$number"
  }
}

/** The point itself, else the centre of the bounding box of every coordinate pair; null without one. */
private fun centre(geometry: JsonElement?): Pair<Double, Double>? {
  val geo = geometry as? JsonObject ?: return null
  val coordinates = geo["coordinates"] ?: return null
  var minLon = Double.POSITIVE_INFINITY
  var maxLon = Double.NEGATIVE_INFINITY
  var minLat = Double.POSITIVE_INFINITY
  var maxLat = Double.NEGATIVE_INFINITY
  var any = false
  fun walk(e: JsonElement) {
    val array = e as? JsonArray ?: return
    val first = array.firstOrNull() as? JsonPrimitive
    if (first != null) {
      val lon = first.contentOrNull?.toDoubleOrNull()
      val lat = (array.getOrNull(1) as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
      if (lon != null && lat != null) {
        any = true
        minLon = minOf(minLon, lon); maxLon = maxOf(maxLon, lon)
        minLat = minOf(minLat, lat); maxLat = maxOf(maxLat, lat)
      }
    } else {
      array.forEach(::walk)
    }
  }
  walk(coordinates)
  if (!any) return null
  return (minLon + maxLon) / 2 to (minLat + maxLat) / 2
}
