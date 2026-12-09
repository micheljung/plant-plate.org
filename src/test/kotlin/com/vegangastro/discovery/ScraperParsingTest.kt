package com.vegangastro.discovery

import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScraperParsingTest {
  private val base = "https://www.roessli.ch/".toHttpUrl()

  private fun address(html: String, host: String = "www.roessli.ch", junk: Set<String> = emptySet()) =
    ScraperParsing.findAddress(html, host, junk)

  @Test
  fun wixAndSentryNoiseIsIgnored() {
    val html = """
      <script>{"dsn":"https://abc123@sentry.wixpress.com/1","x":"605a7baede844d278b89dc95ae0a9123@sentry-next.wixpress.com"}</script>
      <script>Sentry.init({dsn:"https://f00@o1.ingest.sentry.io/2"})</script>
      <p>Schreiben Sie uns: reservation@roessli.ch</p>
    """
    assertEquals("reservation@roessli.ch", address(html))
  }

  @Test
  fun infoIsPreferredAndTheSitesOwnDomainComesFirst() {
    assertEquals("info@roessli.ch", address("kueche@roessli.ch, info@roessli.ch"))
    assertEquals("kueche@roessli.ch", address("info@gastro-portal.ch kueche@roessli.ch"))
    assertEquals("info@gastro-portal.ch", address("team@other.ch info@gastro-portal.ch"))
  }

  @Test
  fun mailtoLinksAreReadAndDecoded() {
    assertEquals("info@roessli.ch", address("""<a href="mailto:info%40roessli.ch?subject=Hallo">Mail</a>"""))
    assertEquals("info@roessli.ch", address("""<a href='mailto:Info@Roessli.ch'>Mail</a>"""))
  }

  @Test
  fun invalidJunkAndAssetLikeHitsAreDropped() {
    assertNull(address("logo@retina.png icon@2x.svg info@example.com no-address-here"))
    assertNull(address("info@spam.ch", junk = setOf("spam.ch")))
    assertNull(address("info+tag@roessli.ch"))
  }

  @Test
  fun htmlLangIsRead() {
    assertEquals("de-ch", ScraperParsing.htmlLang("""<!doctype html><html class="no-js" lang="de-CH"><head>"""))
    assertEquals("fr", ScraperParsing.htmlLang("<HTML LANG=fr>"))
    assertNull(ScraperParsing.htmlLang("<html><body lang=\"de\">"))
  }

  @Test
  fun contactAndImpressumLinksStayOnTheSameHost() {
    val html = """
      <nav><a href="/menu">Menü</a><a class="x" href="/kontakt#form"><span>Kontakt</span></a>
      <a href="https://www.roessli.ch/impressum">Impressum</a>
      <a href="https://evil.test/contact">Contact</a><a href="javascript:alert(1)">Kontakt</a></nav>
    """
    assertEquals(
      listOf("https://www.roessli.ch/kontakt".toHttpUrl(), "https://www.roessli.ch/impressum".toHttpUrl()),
      ScraperParsing.contactLinks(html, base),
    )
  }

  @Test
  fun aLinkIsFoundByItsHrefToo() {
    assertEquals(listOf("https://www.roessli.ch/contact-us".toHttpUrl()), ScraperParsing.contactLinks("""<a href="contact-us"><img src="x.png"></a>""", base))
    assertTrue(ScraperParsing.contactLinks("""<a href="https://evil.test/kontakt">Kontakt</a>""", base).isEmpty())
  }

  @Test
  fun reviewHeuristicMatchesTheDraft() {
    assertTrue(ReviewHeuristic.looksSafe("info@roessli.ch", "https://www.roessli.ch/"))
    assertTrue(ReviewHeuristic.looksSafe("kontakt@roessli.ch", "http://roessli.ch"))
    assertTrue(ReviewHeuristic.looksSafe("restaurant@roessli.ch", "https://roessli.ch/de"))
    assertFalse(ReviewHeuristic.looksSafe("anna@roessli.ch", "https://roessli.ch"))
    assertFalse(ReviewHeuristic.looksSafe("info@gmail.com", "https://roessli.ch"))
    assertFalse(ReviewHeuristic.looksSafe(null, "https://roessli.ch"))
    assertFalse(ReviewHeuristic.looksSafe("info@roessli.ch", null))
  }

  @Test
  fun languageRule() {
    assertEquals("de", ReviewHeuristic.language("de-ch", Country.CH))
    assertEquals("de", ReviewHeuristic.language("DE", Country.DE))
    assertEquals("en", ReviewHeuristic.language("fr", Country.CH))
    assertEquals("en", ReviewHeuristic.language("it-ch", Country.CH))
    assertEquals("en", ReviewHeuristic.language("en", Country.DE))
    assertEquals("de", ReviewHeuristic.language(null, Country.CH))
    assertEquals("de", ReviewHeuristic.language(null, Country.DE))
  }
}
