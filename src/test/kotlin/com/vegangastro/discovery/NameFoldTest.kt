package com.vegangastro.discovery

import java.util.regex.Pattern
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NameFoldTest {
  @Test
  fun sharpSAndSsFoldAlike() {
    assertEquals(foldName("Strasse"), foldName("Straße"))
    assertEquals("strasse", foldName("STRASSE"))
  }

  @Test
  fun curlyApostrophesFoldToTheStraightOne() {
    assertEquals(foldName("L'Osteria"), foldName("L’Osteria"))
    assertEquals(foldName("L'Osteria"), foldName("L‘Osteria"))
    assertEquals(foldName("L'Osteria"), foldName("LʼOsteria"))
  }

  @Test
  fun accentsAreStripped() {
    assertEquals("cafe", foldName("Café"))
    assertEquals("cafe", foldName("Café"), "a decomposed accent too")
    assertEquals("zurich", foldName("Zürich"))
    assertEquals("garcon", foldName("Garçon"))
  }

  @Test
  fun enAndEmDashesFoldToAHyphen() {
    assertEquals("a-b-c", foldName("A–B—C"))
  }

  /** Overpass `~` with `,i`: unanchored, ASCII case folding only. */
  private fun regexFinds(query: String, osmName: String): Boolean =
    Pattern.compile(overpassNameRegex(query), Pattern.CASE_INSENSITIVE).matcher(osmName).find()

  private fun kotlinFilterKeeps(query: String, osmName: String): Boolean = foldName(osmName).contains(foldName(query))

  @Test
  fun aQuerySurvivesBothStagesWhateverTheSharpSSpelling() {
    for ((query, osmName) in listOf("Strasse" to "Gasthaus Straße", "Straße" to "Gasthaus Strasse")) {
      assertTrue(regexFinds(query, osmName), "$query in Overpass")
      assertTrue(kotlinFilterKeeps(query, osmName), "$query in Kotlin")
    }
  }
}
