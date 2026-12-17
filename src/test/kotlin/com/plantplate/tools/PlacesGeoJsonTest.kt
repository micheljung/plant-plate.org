package com.plantplate.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlacesGeoJsonTest {
  private fun feature(id: String, tags: Map<String, String>, geometry: String = """{"type":"Point","coordinates":[8.5,47.4]}"""): String {
    val props = tags.entries.joinToString(",") { "\"${it.key}\":\"${it.value}\"" }
    return """{"type":"Feature","id":"$id","properties":{$props},"geometry":$geometry}"""
  }

  private val base = mapOf("amenity" to "restaurant", "name" to "Chez Zq")

  private fun props(line: String?): JsonObject = Json.parseToJsonElement(line!!).jsonObject["properties"]!!.jsonObject

  private val fixture = listOf(
    feature("n1", base + mapOf("email" to "a@zq9.ch", "contact:email" to "b@zq9.ch", "phone" to "+41 44 1", "contact:phone" to "1",
      "addr:street" to "Bahnhofstr.", "addr:housenumber" to "3", "addr:city" to "Zürich", "website" to " https://zq9.ch/x ")),
    feature("n2", base + mapOf("website" to "ftp://zq9.ch/x")),
    feature("n3", base + mapOf("website" to "https://zq9.ch/" + "a".repeat(600))),
    feature("n4", mapOf("amenity" to "restaurant")),
    feature("n5", base + mapOf("addr:housenumber" to "7")),
    feature("w45", base + mapOf("contact:website" to "http://zq9.ch"),
      """{"type":"Polygon","coordinates":[[[8.0,47.0],[9.0,47.0],[9.0,48.0],[8.0,48.0],[8.0,47.0]]]}"""),
    feature("a13", base, """{"type":"MultiPolygon","coordinates":[[[[10.0,50.0],[12.0,50.0],[12.0,52.0],[10.0,50.0]]]]}"""),
    feature("n7", mapOf("amenity" to "bar", "name" to "Bar")),
    feature("x8", base),
    feature("a12", base, """{"type":"Polygon","coordinates":[[[10.0,50.0],[12.0,50.0],[12.0,52.0],[10.0,50.0]]]}"""),
    feature("n9", base + mapOf("website" to "https://user:pw@zq9.ch/")),
    feature("n10", base + mapOf("website" to "https://user@zq9.ch/")),
    feature("n11", base + mapOf("name" to "Mail me a@b.ch")),
  )
  private val output = fixture.mapNotNull { placeFeature(it) }

  @Test
  fun keepsOnlyAllowlistedPropertiesAndNoAtSign() {
    assertEquals(9, output.size)
    for (line in output) {
      assertEquals(setOf("osm_ref", "name", "street", "city", "website"), props(line).keys)
      assertFalse('@' in line, line)
    }
  }

  @Test
  fun buildsRefStreetCityAndWebsite() {
    val p = props(output[0])
    assertEquals("node/1", p["osm_ref"]!!.jsonPrimitive.content)
    assertEquals("Bahnhofstr. 3", p["street"]!!.jsonPrimitive.content)
    assertEquals("Zürich", p["city"]!!.jsonPrimitive.content)
    assertEquals("https://zq9.ch/x", p["website"]!!.jsonPrimitive.content)
    assertEquals("7", props(output[3])["street"]!!.jsonPrimitive.content)
  }

  @Test
  fun appliesRuleWToWebsites() {
    assertEquals("", props(output[1])["website"]!!.jsonPrimitive.content)
    assertEquals("", props(output[2])["website"]!!.jsonPrimitive.content)
    assertEquals("http://zq9.ch", props(output[4])["website"]!!.jsonPrimitive.content)
  }

  @Test
  fun dropsUnnamedOtherAmenityAndUnknownIds() {
    assertNull(placeFeature(fixture[3]))
    assertNull(placeFeature(fixture[7]))
    assertNull(placeFeature(fixture[8]))
    assertNull(placeFeature(""))
    assertNull(placeFeature("not json"))
  }

  @Test
  fun waysAndRelationsBecomeOneBboxCentrePoint() {
    fun point(line: String) = Json.parseToJsonElement(line).jsonObject["geometry"]!!.jsonObject.let {
      assertEquals("Point", it["type"]!!.jsonPrimitive.content)
      it["coordinates"]!!.jsonArray.map { c -> c.jsonPrimitive.content.toDouble() }
    }
    assertEquals(listOf(8.5, 47.5), point(output[4]))
    assertEquals("way/45", props(output[4])["osm_ref"]!!.jsonPrimitive.content)
    assertEquals(listOf(11.0, 51.0), point(output[5]))
    assertEquals("relation/6", props(output[5])["osm_ref"]!!.jsonPrimitive.content)
    assertEquals("way/6", props(output[6])["osm_ref"]!!.jsonPrimitive.content)
  }

  @Test
  fun dropsWebsiteWithUserInfoAndNameWithAtSign() {
    assertEquals("", props(output[7])["website"]!!.jsonPrimitive.content)
    assertEquals("", props(output[8])["website"]!!.jsonPrimitive.content)
    assertNull(placeFeature(fixture[12]))
  }

  @Test
  fun closedWayArrivingAsLineStringAndAreaIsKeptOnce() {
    val lines = listOf(
      feature("w6", base, """{"type":"LineString","coordinates":[[10.0,50.0],[12.0,50.0],[12.0,52.0],[10.0,50.0]]}"""),
      feature("a12", base, """{"type":"Polygon","coordinates":[[[10.0,50.0],[12.0,50.0],[12.0,52.0],[10.0,50.0]]]}"""),
    )
    val result = placeLines(lines.asSequence()).toList()
    assertEquals(1, result.size)
    assertEquals("way/6", props(result.single())["osm_ref"]!!.jsonPrimitive.content)
  }

  @Test
  fun toleratesRecordSeparator() {
    assertTrue(placeFeature("\u001e" + fixture[0]) != null)
  }

  @Test
  fun realOsmiumOutputOfTheSwitzerlandExtract() {
    val text = javaClass.getResource("/osmium-places.geojsonseq")!!.readText()
    assertTrue(text.startsWith("\u001e"), "osmium writes an RS before every feature")
    val result = placeLines(text.lineSequence()).map { Json.parseToJsonElement(it).jsonObject }.toList()
    // the node, the closed way (w23764472 as LineString and a47528944 as area: kept once) and the relation area a3360091
    assertEquals(
      listOf("node/33064271", "way/23764472", "relation/1680045"),
      result.map { it["properties"]!!.jsonObject["osm_ref"]!!.jsonPrimitive.content },
    )
    for (feature in result) {
      assertEquals(setOf("osm_ref", "name", "street", "city", "website"), feature["properties"]!!.jsonObject.keys)
      assertEquals("Point", feature["geometry"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    }
    assertFalse("zq9" in result.joinToString(), "the e-mail tags of the node are not copied")
    assertEquals("Ziegelhüttenweg 3", result[1]["properties"]!!.jsonObject["street"]!!.jsonPrimitive.content)
  }
}
