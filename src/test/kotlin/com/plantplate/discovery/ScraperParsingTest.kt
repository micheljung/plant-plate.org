package com.plantplate.discovery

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

  // --- findHits ---------------------------------------------------------------------------------------

  private fun hits(html: String) = ScraperParsing.findHits(html, emptySet())

  private fun List<AddressHit>.of(address: String) = filter { it.address == address }

  private fun AddressHit.left() = context.substring(0, at)

  private fun AddressHit.right() = context.substring(at).trim()

  @Test
  fun everyOccurrenceIsAHitWithAContextThatExcludesTheAddress() {
    val found = hits("<p>Marktgasse 3, 3011 Bern filiale.a@x.ch</p>")
    assertEquals(1, found.size)
    assertEquals("filiale.a@x.ch", found[0].address)
    assertEquals("Marktgasse 3, 3011 Bern ", found[0].context)
    assertEquals("Marktgasse 3, 3011 Bern".length, found[0].at)
    assertEquals("AddressHit", found[0].toString())
  }

  @Test
  fun windowsNeverCrossBlocksOrNeighbouringOccurrences() {
    val html = "<p>Marktgasse 3, 3011 Bern filiale.a@x.ch</p><p>Limmatquai 2, 8001 Zürich filiale.b@x.ch</p>"
    val found = hits(html)
    assertEquals("Marktgasse 3, 3011 Bern", found.of("filiale.a@x.ch").single().left())
    assertEquals("", found.of("filiale.a@x.ch").single().right())
    assertEquals("Limmatquai 2, 8001 Zürich", found.of("filiale.b@x.ch").single().left())
    // email first
    val first = hits("<p>filiale.a@x.ch Marktgasse 3, 3011 Bern</p><p>filiale.b@x.ch Limmatquai 2, 8001 Zürich</p>")
    assertEquals(" Marktgasse 3, 3011 Bern", first.of("filiale.a@x.ch").single().context)
    assertEquals(0, first.of("filiale.a@x.ch").single().at)
  }

  @Test
  fun aJunkOccurrenceBetweenTwoBranchesCutsTheWindowsAndIsNotEmitted() {
    val found = hits("<p>Marktgasse 3 filiale.a@x.ch Basel x@sentry.io Limmatquai 2 filiale.b@x.ch</p>")
    assertEquals(listOf("filiale.a@x.ch", "filiale.b@x.ch"), found.map { it.address })
    assertEquals("Basel", found[0].right())
    assertEquals("Limmatquai 2", found[1].left())
  }

  @Test
  fun oneBrIsALineTwoBrsAreABlock() {
    val single = hits("<p>Marktgasse 3, 3011 Bern<br>filiale.a@x.ch<br>Limmatquai 2, 8001 Zürich<br>filiale.b@x.ch</p>")
    assertEquals("Marktgasse 3, 3011 Bern", single.of("filiale.a@x.ch").single().left())
    assertEquals("Limmatquai 2, 8001 Zürich", single.of("filiale.a@x.ch").single().right())
    assertEquals("Limmatquai 2, 8001 Zürich", single.of("filiale.b@x.ch").single().left())
    assertEquals("", single.of("filiale.b@x.ch").single().right())
    val double = hits("<div>Marktgasse 3, 3011 Bern filiale.a@x.ch<br> <br>Limmatquai 2, 8001 Zürich filiale.b@x.ch</div>")
    assertEquals("", double.of("filiale.a@x.ch").single().right())
    assertEquals("Limmatquai 2, 8001 Zürich", double.of("filiale.b@x.ch").single().left())
  }

  @Test
  fun tablesHeadingsAndListsAreBlocks() {
    val table = hits("<table><tr><td>Marktgasse 3</td><td>3011 Bern</td><td><a href=\"mailto:filiale.a@x.ch\">Mail</a></td></tr><tr><td>Limmatquai 2</td><td>8001 Zürich</td><td>filiale.b@x.ch</td></tr></table>")
    assertEquals("Marktgasse 3 3011 Bern", table.of("filiale.a@x.ch").single().left())
    assertEquals("Limmatquai 2 8001 Zürich", table.of("filiale.b@x.ch").single().left())
    val list = hits("<h2>Bern filiale.a@x.ch</h2>Zürich filiale.b@x.ch<h3>Basel filiale.d@x.ch</h3><ul><li>Basel filiale.c@x.ch</li></ul>")
    assertEquals("Bern", list.of("filiale.a@x.ch").single().left())
    assertEquals("Zürich", list.of("filiale.b@x.ch").single().left())
    assertEquals("Basel", list.of("filiale.c@x.ch").single().left())
    assertEquals("Basel", list.of("filiale.d@x.ch").single().left())
    assertEquals("", list.of("filiale.b@x.ch").single().right())
  }

  @Test
  fun anAddressFirstFixtureInOneBlockHasTheHandComputedContexts() {
    // AC6f #4: email-before-address, single br.
    val found = hits("<p>filiale.a@x.ch<br>Marktgasse 3, 3011 Bern<br>filiale.b@x.ch<br>Limmatquai 2, 8001 Zürich</p>")
    val a = found.of("filiale.a@x.ch").single()
    assertEquals("", a.left())
    assertEquals("Marktgasse 3, 3011 Bern", a.right())
    val b = found.of("filiale.b@x.ch").single()
    assertEquals("Marktgasse 3, 3011 Bern", b.left())
    assertEquals("Limmatquai 2, 8001 Zürich", b.right())
  }

  @Test
  fun aForeignNeighbourCutsTheWindowAndIsAHit() {
    val found = hits("<p>Marktgasse 3, 3011 Bern filiale.a@x.ch · Limmatquai 2, 8001 Zürich filiale.b@franchise-gmbh.ch</p>")
    val a = found.of("filiale.a@x.ch").single()
    assertEquals("Marktgasse 3, 3011 Bern", a.left())
    assertEquals("· Limmatquai 2, 8001 Zürich", a.right())
    val b = found.of("filiale.b@franchise-gmbh.ch").single()
    assertEquals("· Limmatquai 2, 8001 Zürich", b.left())
    assertEquals("", b.right())
  }

  @Test
  fun neighbourBranchWithoutAnAddressForms() {
    val f1 = hits("<p>Marktgasse 3, 3011 Bern filiale.a@x.ch<br>Limmatquai 2, 8001 Zürich</p>").single()
    assertEquals("Marktgasse 3, 3011 Bern", f1.left())
    assertEquals("Limmatquai 2, 8001 Zürich", f1.right())
    val mirror = hits("<p>Limmatquai 2, 8001 Zürich filiale.a@x.ch<br>Marktgasse 3, 3011 Bern</p>").single()
    assertEquals("Limmatquai 2, 8001 Zürich", mirror.left())
    assertEquals("Marktgasse 3, 3011 Bern", mirror.right())
    val f2 = hits("<p>Limmatquai 2, 8001 Zürich<br>Marktgasse 3, 3011 Bern filiale.a@x.ch</p>").single()
    assertEquals("Limmatquai 2, 8001 Zürich Marktgasse 3, 3011 Bern", f2.left())
    assertEquals("", f2.right())
    val f3 = hits("<p>filiale.a@x.ch Marktgasse 3, 3011 Bern<br>Limmatquai 2, 8001 Zürich</p>").single()
    assertEquals("", f3.left())
    assertEquals("Marktgasse 3, 3011 Bern Limmatquai 2, 8001 Zürich", f3.right())
  }

  @Test
  fun perLineMarkupLeavesEveryContextEmptyAcceptedLimitation() {
    val found = hits("<p>Marktgasse 3</p><p>3011 Bern</p><p>filiale.a@x.ch</p><p>Limmatquai 2</p><p>8001 Zürich</p><p>filiale.b@x.ch</p>")
    assertEquals(listOf(" ", " "), found.map { it.context })
  }

  @Test
  fun entitiesAreDecodedBeforeTheWindowsAreMeasured() {
    for (zurich in listOf("Z&uuml;rich", "Z&#252;rich", "Z&#xFC;rich")) {
      val found = hits("<p>Marktgasse&nbsp;3, 3011 Bern filiale.a@x.ch</p><p>Limmatquai 2, 8001 $zurich filiale.b&#64;x.ch</p>")
      assertTrue("Marktgasse 3" in found.of("filiale.a@x.ch").single().context)
      assertTrue("Zürich" in found.of("filiale.b@x.ch").single().context)
    }
    assertEquals(96, ScraperParsing.latin1EntityCount)
  }

  @Test
  fun escapedAngleBracketsAreTextNeverTags() {
    for (wrapped in listOf("&lt;filiale.a@x.ch&gt;", "&#60;filiale.a@x.ch&#62;", "&#x3c;filiale.a@x.ch&#x3E;", "&#0060;filiale.a@x.ch&#00062;")) {
      val found = hits("<p>Marktgasse 3 $wrapped Bern</p>")
      assertEquals(listOf("filiale.a@x.ch"), found.map { it.address }, wrapped)
      assertEquals("Marktgasse 3 <", found[0].left(), wrapped)
      assertEquals("> Bern", found[0].right(), wrapped)
    }
    // &amp; is decoded last: "&amp;lt;" is the literal text "&lt;".
    val literal = hits("<p>&amp;lt;b&amp;gt; filiale.a@x.ch</p>").single()
    assertEquals("&lt;b&gt;", literal.left())
  }

  @Test
  fun forgedMarkersCannotMoveOrCreateOccurrences() {
    val forged = hits("<p>Marktgasse 3 &#xE001;0&#xE002; &#57345;&#xE003; filiale.a@x.ch \u0001 Bern</p>")
    assertEquals(1, forged.size)
    assertTrue(forged[0].context.none { it.code in 0xE000..0xF8FF || it.code < 0x20 })
    assertTrue(forged[0].left().startsWith("Marktgasse 3"))
  }

  @Test
  fun mailtoAnchorsSpanTheirLinkTextAndAreOneOccurrence() {
    val labelled = hits("""<p>Marktgasse 3, 3011 Bern <a href="mailto:filiale.a@x.ch">E-Mail</a> Zürich</p>""").single()
    assertEquals("Marktgasse 3, 3011 Bern", labelled.left())
    assertEquals("Zürich", labelled.right())
    assertFalse("E-Mail" in labelled.context)
    val same = hits("""<p>Bern <a href="mailto:filiale.a@x.ch">filiale.a@x.ch</a></p>""")
    assertEquals(1, same.size)
    val different = hits("""<p><a href="mailto:filiale.a@x.ch">oder filiale.b@x.ch</a></p>""")
    assertEquals(listOf("filiale.a@x.ch", "filiale.b@x.ch"), different.map { it.address })
  }

  @Test
  fun addressesInTagAttributesAreZeroWidthOccurrences() {
    val found = hits("""<p>Bern <meta name="c" content="filiale.a@x.ch"> Zürich <span data-email="filiale.b@x.ch" title="filiale.b@x.ch"></span></p>""")
    assertEquals(listOf("filiale.a@x.ch", "filiale.b@x.ch"), found.map { it.address })
    assertEquals("Bern", found[0].left())
    assertEquals("Zürich", found[0].right())
    val svg = "<svg>" + "<path d=\"M0 0h1v1z\"/>".repeat(20) + "</svg>"
    val longAnchor = hits("""<p>Bern <a href="mailto:filiale.c%40x.ch">$svg</a></p>""")
    assertEquals(listOf("filiale.c@x.ch"), longAnchor.map { it.address })
    assertEquals("Bern", longAnchor[0].left())
  }

  @Test
  fun aTagOccurrenceAndTheSameAddressRightAfterItAreOneHitWithBothSides() {
    val filler = "<span class=\"${"x".repeat(320)}\"></span>"
    for (middle in listOf(
      "<a href=\"mailto:filiale.a@x.ch\">${filler}filiale.a@x.ch</a>",
      "<span data-email=\"filiale.a@x.ch\"></span>filiale.a@x.ch",
      "<abbr title=\"filiale.a@x.ch\">filiale.a@x.ch</abbr>",
    )) {
      val hit = hits("<p>Marktgasse 3, 3011 Bern<br>$middle<br>Limmatquai 2, 8001 Zürich</p>").single()
      assertEquals("Marktgasse 3, 3011 Bern", hit.left(), middle)
      assertEquals("Limmatquai 2, 8001 Zürich", hit.right(), middle)
    }
    // other text between them, or a block bound, keeps two occurrences
    assertEquals(2, hits("<p>Bern <span title=\"filiale.a@x.ch\"></span> oder filiale.a@x.ch</p>").size)
    assertEquals(2, hits("<p><span title=\"filiale.a@x.ch\"></span></p><p>filiale.a@x.ch</p>").size)
  }

  @Test
  fun scriptStyleAndSvgAreNoPageTextButTheirAddressesStay() {
    val noise = hits("<p>Marktgasse 3, 3011 Bern <script>var z = \"8001 Zürich\";</script><style>.x{}</style><svg><text>8001 Zürich</text></svg> filiale.a@x.ch</p>").single()
    assertEquals("Marktgasse 3, 3011 Bern", noise.left())
    val inside = hits("<p>Bern <script>var mail = \"filiale.b@x.ch\";</script> Zürich</p>").single()
    assertEquals("filiale.b@x.ch", inside.address)
    assertEquals("Bern", inside.left())
    assertEquals("Zürich", inside.right())
    // an unclosed script stays page text
    assertEquals("filiale.c@x.ch", hits("<p><script>filiale.c@x.ch</p>").single().address)
  }

  @Test
  fun adversarialMegabytePagesParseInLinearTime() {
    val first = "<p>Marktgasse 3, 3011 Bern filiale.a@x.ch</p><a href=\"/kontakt\">Kontakt</a>"
    for (unit in listOf("<a href=\"mailto:x\" ", "<a href=\"", "<a ", "<script ", "<svg>", "<a href=\"mailto:x\">", "<p ", "<br ", "&#", "<a href=\"https://" + "a".repeat(250) + "\">")) {
      val html = first + unit.repeat(1_048_576 / unit.length + 1)
      val start = System.nanoTime()
      val found = hits(html)
      val address = ScraperParsing.findAddress(html, "x.ch", emptySet())
      val links = ScraperParsing.contactLinks(html, "https://x.ch/".toHttpUrl())
      val tookMs = (System.nanoTime() - start) / 1_000_000
      assertEquals("filiale.a@x.ch", found.first().address, unit)
      assertEquals("filiale.a@x.ch", address, unit)
      assertEquals(listOf("https://x.ch/kontakt".toHttpUrl()), links, unit)
      assertTrue(tookMs < 3_000, "$unit took $tookMs ms")
    }
  }

  /** Cloudflare's e-mail protection encoding: a key byte, then every UTF-8 byte XOR the key, as hex. */
  private fun cfEncode(address: String, key: Int = 0x5a): String =
    (listOf(key) + address.toByteArray().map { (it.toInt() and 0xff) xor key }).joinToString("") { "%02x".format(it) }

  @Test
  fun cloudflareDataCfemailIsDecodedIntoAHit() {
    val hex = cfEncode("filiale.a@x.ch")
    for (element in listOf(
      """<a href="/cdn-cgi/l/email-protection" class="__cf_email__" data-cfemail="$hex">[email&#160;protected]</a>""",
      """<span class="__cf_email__" data-cfemail='${hex.uppercase()}'>[email&#160;protected]</span>""",
    )) {
      val hit = hits("<p>Marktgasse 3, 3011 Bern $element Zürich</p>").single()
      assertEquals("filiale.a@x.ch", hit.address, element)
      assertEquals("Marktgasse 3, 3011 Bern", hit.left(), element)
      assertTrue(hit.right().endsWith("Zürich"), element)
    }
    // a value that does not decode to an address is no hit, and junk stays junk
    assertTrue(hits("""<p><span data-cfemail="5a3b">x</span> <span data-cfemail="zz">y</span></p>""").isEmpty())
    assertTrue(hits("""<p><span data-cfemail="${cfEncode("logo@2x.png")}">x</span> <span data-cfemail="${cfEncode("x@sentry.io")}">y</span></p>""").isEmpty())
  }

  @Test
  fun cloudflareEmailProtectionLinksAreMailtoAnchors() {
    val hex = cfEncode("filiale.a@x.ch", key = 0x13)
    for (href in listOf("/cdn-cgi/l/email-protection#$hex", "https://www.x.ch/cdn-cgi/l/email-protection#$hex")) {
      val hit = hits("""<p>Marktgasse 3, 3011 Bern <a href="$href">E-Mail</a> Zürich</p>""").single()
      assertEquals("filiale.a@x.ch", hit.address, href)
      assertEquals("Marktgasse 3, 3011 Bern", hit.left(), href)
      assertEquals("Zürich", hit.right(), href)
    }
  }

  @Test
  fun commonObfuscationsAndEntityFormsAreAddresses() {
    for (written in listOf(
      "filiale.a (at) x.ch",
      "filiale.a(at)x.ch",
      "filiale.a [at] x [dot] ch",
      "filiale.a[AT]x(dot)ch",
      "filiale.a&#64;x.ch",
      "filiale.a&#x40;x&#46;ch",
      "filiale.a&commat;x.ch",
      "filiale.a &#40;at&#41; x &#91;dot&#93; ch",
    )) {
      val hit = hits("<p>Marktgasse 3, 3011 Bern $written Zürich</p>").single()
      assertEquals("filiale.a@x.ch", hit.address, written)
      assertEquals("Marktgasse 3, 3011 Bern", hit.left(), written)
      assertEquals("Zürich", hit.right(), written)
    }
    // prose with a bracketed "at" is no address
    assertTrue(hits("<p>Treffpunkt (at) Bahnhof, 3011 Bern [at] noon</p>").isEmpty())
  }

  @Test
  fun anObfuscatedAtNeedsAPlausibleLocalPartAndPageText() {
    val krone = OsmPlace("node/1", "Krone", "https://krone.ch", null, street = "Marktgasse 3", place = "Bern")
    val prose = hits("<p>Besuchen Sie uns (at) krone.ch, Marktgasse 3, Bern</p>")
    assertTrue(prose.isEmpty())
    assertNull(LocationMatcher.choose(prose, true, krone, "https://krone.ch"))
    // never inside a tag or attribute
    assertTrue(hits("""<p><a href="/menu/foo(at)bar.html">Menu</a></p>""").isEmpty())
    // generic and plausible local parts still work
    for (written in listOf("info (at) krone.ch", "kontakt [at] krone [dot] ch")) {
      val chosen = LocationMatcher.choose(hits("<p>$written</p>"), true, krone, "https://krone.ch")
      assertEquals(written.substringBefore(' ') + "@krone.ch", chosen, written)
    }
  }

  @Test
  fun aContactFormInsideScriptStyleOrACommentIsNotSeen() {
    val form = """<form method="post"><textarea name="m"></textarea></form>"""
    assertTrue(ScraperParsing.hasContactForm("<p>$form</p>"))
    assertFalse(ScraperParsing.hasContactForm("<!-- $form -->"))
    assertFalse(ScraperParsing.hasContactForm("<script>var t = '$form';</script>"))
    assertFalse(ScraperParsing.hasContactForm("<style>/* $form */</style>"))
    assertFalse(ScraperParsing.hasContactForm("<form action=\"/s\"></form><!-- <textarea></textarea> -->"))
  }

  @Test
  fun aJsonLdEmailIsAHit() {
    val jsonLd = """<script type="application/ld+json">{"@type":"Restaurant","name":"Rössli","email":"mailto:filiale.a@x.ch"}</script>"""
    val hit = hits("<p>Marktgasse 3, 3011 Bern</p>$jsonLd").single()
    assertEquals("filiale.a@x.ch", hit.address)
    val plain = hits("""<script type="application/ld+json">{"email": "info@x.ch"}</script>""").single()
    assertEquals("info@x.ch", plain.address)
  }

  @Test
  fun adversarialMegabytePagesOfTheNewFormsParseInLinearTime() {
    val first = "<p>Marktgasse 3, 3011 Bern filiale.a@x.ch</p>"
    for (unit in listOf("data-cfemail=\"", "data-cfemail=\"5a", "<a href=\"/cdn-cgi/l/email-protection#", "href=\"https://", "a (at", "a [at] ", "x [dot", "( at ) ")) {
      val html = first + unit.repeat(1_048_576 / unit.length + 1)
      val start = System.nanoTime()
      val found = hits(html)
      val tookMs = (System.nanoTime() - start) / 1_000_000
      assertEquals("filiale.a@x.ch", found.first().address, unit)
      assertTrue(tookMs < 3_000, "$unit took $tookMs ms")
    }
  }

  @Test
  fun hitsAreCappedAndMarkupHeavyBlocksAreMeasuredInStrippedText() {
    val sameAddress = (1..8).joinToString("") { "<p>Bern $it filiale.a@x.ch</p>" }
    assertEquals(5, hits(sameAddress).size)
    assertEquals("Bern 1", hits(sameAddress).first().left())
    val many = (1..60).joinToString("") { "<p>filiale.n$it@x.ch</p>" }
    assertEquals(50, hits(many).size)
    val markup = "<span class=\"a-very-long-class-name-for-style\" style=\"color:red;font-size:12px\">".repeat(8)
    val heavy = hits("<p>${markup}Marktgasse 3, 3011 Bern</span></span> filiale.a@x.ch</p>").single()
    assertEquals("Marktgasse 3, 3011 Bern", heavy.left())
  }

  @Test
  fun beforeWindowIsBoundedAndAfterWindowDependsOnANeighbour() {
    val long = "x ".repeat(400)
    val alone = hits("<p>${long}filiale.a@x.ch $long</p>").single()
    assertTrue(alone.left().length <= 300)
    assertTrue(alone.right().length <= 150)
    val two = hits("<p>filiale.a@x.ch $long filiale.b@x.ch</p>")
    assertTrue(two[0].right().length in 200..300)
  }

  @Test
  fun aMegabytePageStaysCheap() {
    val html = "<p>Marktgasse 3, 3011 Bern <a href=\"mailto:filiale.a@x.ch\">Mail</a> x@y</p>\n".repeat(16_000)
    assertTrue(html.length > 1_000_000)
    val start = System.nanoTime()
    val found = hits(html)
    assertEquals(5, found.size)
    assertTrue((System.nanoTime() - start) / 1_000_000 < 5_000)
    val tags = "<a href=\"x\" ".repeat(90_000)
    assertTrue(hits(tags).isEmpty())
  }

  @Test
  fun findHitsFindsEveryCandidateOfFindAddress() {
    val svg = "<svg>" + "<path d=\"M0 0h1v1z\"/>".repeat(20) + "</svg>"
    val fixtures = listOf(
      "<p>Marktgasse 3, 3011 Bern filiale.a@x.ch</p><p>Limmatquai 2, 8001 Zürich filiale.b@x.ch</p>",
      "<p>Marktgasse 3, 3011 Bern<br>filiale.a@x.ch<br>Limmatquai 2, 8001 Zürich<br>filiale.b@x.ch</p>",
      "<table><tr><td><a href=\"mailto:filiale.a@x.ch\">E-Mail</a></td></tr></table>",
      """<a href="mailto:filiale.a@x.ch">$svg</a>""",
      """<meta name="contact" content="filiale.a@x.ch">""",
      """<div data-email="filiale.a@x.ch" value="filiale.b@x.ch" title="info@x.ch"></div>""",
      """<a href="mailto:filiale.a%40x.ch?subject=Hi">Mail</a>""",
      "<p>&lt;filiale.a@x.ch&gt; x@sentry.io logo@2x.png</p>",
      """<script>var m = "filiale.a@x.ch";</script><style>a[href="mailto:filiale.b@x.ch"]{}</style><svg><text>info@x.ch</text></svg>""",
    )
    for (html in fixtures) {
      val found = hits(html).map { it.address }.toSet()
      val candidates = ScraperParsing.candidates(html, emptySet())
      assertTrue(found.containsAll(candidates), "$html: $candidates not in $found")
    }
  }
}
