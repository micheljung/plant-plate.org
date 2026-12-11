package com.vegangastro.discovery

import java.util.regex.Pattern
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Regex semantics modelled on Overpass: `,i` is [Pattern.CASE_INSENSITIVE] (ASCII only, no
 * UNICODE_CASE) and `~` is unanchored, so [java.util.regex.Matcher.find], never `matches()`.
 */
class OverpassNameRegexTest {
  private fun finds(query: String, osmName: String): Boolean =
    Pattern.compile(overpassNameRegex(query), Pattern.CASE_INSENSITIVE).matcher(osmName).find()

  @Test
  fun thePatternNeverContainsABackslash() {
    for (query in listOf("Café (Bar) 3+1.", "L'Osteria", "A & B, C/D - E", "Straße", "Ørsted", "Hiltl")) {
      assertFalse('\\' in overpassNameRegex(query), query)
    }
  }

  @Test
  fun metacharactersAreLiteral() {
    assertTrue(finds("Café (Bar) 3+1.", "Café (Bar) 3+1."))
    assertTrue(finds("Café (Bar) 3+1.", "cafe (bar) 3+1."))
    assertFalse(finds("Café (Bar) 3+1.", "CafeXBar) 3x1"))
    assertFalse(finds("Bar.", "Barx"))
    assertTrue(finds("A & B, C/D - E", "Restaurant A & B, C/D - E"))
  }

  @Test
  fun apostrophesMatchStraightAndTypographic() {
    assertTrue(finds("L'Osteria", "L'Osteria Zürich"))
    assertTrue(finds("L'Osteria", "L’Osteria Zürich"))
    assertTrue(finds("L’Osteria", "L'Osteria"))
    assertTrue(finds("L’Osteria", "L’Osteria"))
  }

  @Test
  fun accentsAndCaseAreFolded() {
    assertTrue(finds("Cafe", "Café Central"))
    assertTrue(finds("Cafe", "CAFÉ CENTRAL"))
    assertTrue(finds("Café", "Cafe Central"))
    assertFalse(finds("Zurich", "Zürcher Stube"))
    assertTrue(finds("Zuri", "Züri-Bar"))
    assertTrue(finds("ørsted", "ØRSTED"))
  }

  @Test
  fun sharpSAndSsFindEachOther() {
    assertTrue(finds("Strasse", "Straße 12"))
    assertTrue(finds("Straße", "Strasse 12"))
    assertTrue(finds("STRASSE", "straße"))
  }

  @Test
  fun quotesAndBackslashesAreRejectedByTheAllowList() {
    for (bad in listOf("Bar\"", "Bar\\", "", " ", "a".repeat(101), "Bar;", "Bar[1]", "Bar*", "Bar|x", "Bar\nx")) {
      assertNull(RestaurantName.normalize(bad), bad)
      assertFailsWith<IllegalArgumentException>(bad) { overpassNameRegex(bad) }
    }
  }

  @Test
  fun restaurantNamesAreMappedNormalisedAndTrimmed() {
    assertEquals("L'Osteria", RestaurantName.normalize("  L’Osteria "))
    assertEquals("A-B", RestaurantName.normalize("A–B"))
    assertEquals("Café", RestaurantName.normalize("Café"))
    assertEquals("a".repeat(100), RestaurantName.normalize("a".repeat(100)))
    assertEquals("Tibits 2", RestaurantName.normalize("Tibits 2"))
    assertNull(RestaurantName.normalize(null))
  }
}
