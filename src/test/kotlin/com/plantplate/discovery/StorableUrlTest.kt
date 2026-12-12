package com.plantplate.discovery

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Rule W: a stored website or menu URL is a trimmed http(s) URL of at most 500 characters. */
class StorableUrlTest {
  @Test
  fun httpAndHttpsUrlsAreKeptTrimmed() {
    assertEquals("https://hiltl.ch/", storableUrl("https://hiltl.ch/"))
    assertEquals("http://hiltl.ch/menu?x=1", storableUrl("  http://hiltl.ch/menu?x=1 \n"))
    assertEquals("HTTPS://Hiltl.ch", storableUrl("HTTPS://Hiltl.ch"))
  }

  @Test
  fun anythingElseIsNull() {
    for (raw in listOf(null, "", "   ", "javascript:alert(1)", "ftp://hiltl.ch/", "garbage", "hiltl.ch", "mailto:info@hiltl.ch", "data:text/html,x", "//hiltl.ch/")) {
      assertNull(storableUrl(raw), raw.toString())
    }
  }

  @Test
  fun atMost500Characters() {
    val base = "https://hiltl.ch/"
    val max = base + "a".repeat(MAX_STORED_URL_LENGTH - base.length)
    assertEquals(max, storableUrl(max))
    assertEquals(max, storableUrl(" $max "), "the length counts after trimming")
    assertNull(storableUrl(max + "a"))
  }
}
