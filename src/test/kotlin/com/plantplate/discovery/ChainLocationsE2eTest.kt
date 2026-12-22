package com.plantplate.discovery

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * AC6f: the plan's HTML fixtures through [ScraperParsing.findHits] and [LocationMatcher.choose], each run
 * with the pick of the Bern branch and of the Zuerich branch. The expected values are the plan's hand
 * computation; a branch's address is never returned for the other branch's pick.
 */
class ChainLocationsE2eTest {
  private val web = "https://x.ch/"
  private val a = "filiale.a@x.ch"
  private val b = "filiale.b@x.ch"

  private val bern = OsmPlace("node/1", "Kette", web, null, street = "Marktgasse 3", place = "Bern", postcode = "3011")
  private val zurich = OsmPlace("node/2", "Kette", web, null, street = "Limmatquai 2", place = "Zürich", postcode = "8001")

  private fun hits(html: String) = ScraperParsing.findHits(html, emptySet())

  private fun pick(html: String, place: OsmPlace, complete: Boolean = false, site: String = web) =
    LocationMatcher.choose(hits(html), complete, place, site)

  /** Asserts the result for the Bern pick and the Zuerich pick. */
  private fun check(html: String, bernWants: String?, zurichWants: String?, complete: Boolean = false) {
    assertEquals(bernWants, pick(html, bern, complete), "Bern pick")
    assertEquals(zurichWants, pick(html, zurich, complete), "Zuerich pick")
  }

  private val bernAddress = "Marktgasse 3, 3011 Bern"
  private val zurichAddress = "Limmatquai 2, 8001 Zürich"

  @Test
  fun fixture1AddressBeforeEmailInParagraphs() =
    check("<p>$bernAddress $a</p><p>$zurichAddress $b</p>", a, b)

  @Test
  fun fixture2EmailBeforeAddressInParagraphs() =
    check("<p>$a $bernAddress</p><p>$b $zurichAddress</p>", a, b)

  @Test
  fun fixture3AddressBeforeEmailInOneBlockOnlyTheOpenEndResolves() =
    check("<p>$bernAddress<br>$a<br>$zurichAddress<br>$b</p>", null, b)

  @Test
  fun fixture4EmailBeforeAddressInOneBlockOnlyTheOpenEndResolves() =
    check("<p>$a<br>$bernAddress<br>$b<br>$zurichAddress</p>", a, null)

  @Test
  fun fixture5TableRowPerBranch() = check(
    "<table><tr><td>Marktgasse 3</td><td>3011 Bern</td><td><a href=\"mailto:$a\">E-Mail</a></td></tr>" +
      "<tr><td>Limmatquai 2</td><td>8001 Zürich</td><td><a href=\"mailto:$b\">E-Mail</a></td></tr></table>",
    a, b,
  )

  @Test
  fun fixture6BranchesSeparatedByDoubleBreak() =
    check("<div>$bernAddress<br>$a<br><br>$zurichAddress<br>$b</div>", a, b)

  @Test
  fun fixture7EntitiesAreDecodedBeforeMatching() {
    val html = "<p>Marktgasse&nbsp;3, 3011 Bern $a</p><p>Limmatquai 2, 8001 Z&uuml;rich Z&#252;rich filiale.b&#64;x.ch</p>"
    val found = hits(html)
    assertTrue(found.single { it.address == b }.context.contains("Zürich"))
    assertTrue(found.single { it.address == a }.context.contains("Marktgasse 3"))
    check(html, a, b)
  }

  @Test
  fun fixture8MailtoOnlyAnchorsSpanTheLinkText() {
    val html = "<p>$bernAddress <a href=\"mailto:$a\">E-Mail</a></p><p>$zurichAddress <a href=\"mailto:$b\">E-Mail</a></p>"
    assertFalse(hits(html).any { it.context.contains("E-Mail") })
    check(html, a, b)
    assertEquals(1, hits("<p>$bernAddress <a href=\"mailto:$a\">$a</a></p>").count { it.address == a })
  }

  @Test
  fun fixture9MarkupHeavyBlocksAreMeasuredInStrippedText() {
    val heavy = "<span class=\"${"cls-".repeat(40)}\" style=\"color:red\">"
    fun branch(text: String, address: String) = "<p>${heavy.repeat(4)}$text</span></span></span></span> $address</p>"
    check(branch(bernAddress, a) + branch(zurichAddress, b), a, b)
  }

  @Test
  fun fixture10EscapedAngleBracketsAreTextNotTags() =
    check("<p>$bernAddress &lt;$a&gt;</p><p>$zurichAddress &#60;$b&#62;</p>", a, b)

  @Test
  fun fixture11ForeignDomainNeighbour() {
    val foreign = "filiale.b@franchise-gmbh.ch"
    val html = "<p>$bernAddress $a · $zurichAddress $foreign</p>"
    check(html, null, null, complete = false)
    check(html, a, null, complete = true)
  }

  @Test
  fun fixture12NeighbourBranchWithoutAnAddress() {
    check("<p>$bernAddress $a<br>$zurichAddress</p>", null, null)
    check("<p>$zurichAddress $a<br>$bernAddress</p>", null, null)
    check("<p>$zurichAddress<br>$bernAddress $a</p>", a, null)
    check("<p>$a $bernAddress<br>$zurichAddress</p>", a, null)
  }

  /**
   * A tag occurrence (mailto or attribute) and the same address as text right after it are one
   * occurrence: its context keeps both branches, so the two-sided veto holds and neither pick resolves.
   */
  @Test
  fun fixture14ARepeatedAdjacentOccurrenceKeepsBothSidesOfItsContext() {
    val svg = "<svg>" + "<path d=\"M0 0h1v1z\"/>".repeat(20) + "</svg>"
    val filler = "<span class=\"${"x".repeat(320)}\"></span>"
    for (middle in listOf(
      "<a href=\"mailto:$a\">$svg$a</a>",
      "<a href=\"mailto:$a\">$filler$a</a>",
      "<span data-email=\"$a\"></span>$a",
      "<abbr title=\"$a\">$a</abbr>",
    )) {
      val html = "<p>$bernAddress<br>$middle<br>$zurichAddress</p>"
      assertEquals(1, hits(html).size, middle)
      assertEquals(null, pick(html, bern), "Bern pick: $middle")
      assertEquals(null, pick(html, zurich), "Zuerich pick: $middle")
    }
  }

  @Test
  fun fixture13PerLineMarkupIsAnAcceptedLimitation() = check(
    "<p>Marktgasse 3</p><p>3011 Bern</p><p>$a</p><p>Limmatquai 2</p><p>8001 Zürich</p><p>$b</p>",
    null, null,
  )
}
