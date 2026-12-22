package com.plantplate.discovery

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [LocationMatcher], pure: hits are built by hand following the [AddressHit] context convention (the
 * context excludes the address; left of `at` / right of it; no `at` means the whole context is right).
 */
class LocationMatcherTest {
  private val web = "https://x.ch/"

  private fun pick(street: String? = null, city: String? = null, postcode: String? = null) =
    OsmPlace("node/1", "Kette", web, null, street = street, place = city, postcode = postcode)

  private val zurich = pick("Limmatquai 2", "Zürich", "8001")
  private val bern = pick("Marktgasse 3", "Bern", "3011")

  private fun hit(address: String, context: String = "", at: Int = 0) = AddressHit(address, context, at)

  private fun choose(place: OsmPlace, complete: Boolean, vararg hits: AddressHit) =
    LocationMatcher.choose(hits.toList(), complete, place, web)

  private fun tier(address: String, place: OsmPlace, vararg hits: AddressHit) =
    LocationMatcher.tierOf(address, hits.toList(), place)

  @Test
  fun ac1OneRawAddressOnACompleteScrapeWinsForAnyPlace() {
    for (place in listOf(zurich, bern, pick(city = "Basel"))) {
      assertEquals("a@x.ch", choose(place, true, hit("a@x.ch", "Marktgasse 3, 3011 Bern")))
      assertEquals("jobs@x.ch", choose(place, true, hit("jobs@x.ch")))
    }
  }

  @Test
  fun ac1bTwoNonGenericAddressesWithoutALocationMatchAreNotFound() {
    assertEquals(null, choose(zurich, true, hit("reservation@x.ch"), hit("presse@x.ch")))
  }

  @Test
  fun ac1cAnIncompleteScrapeBarsRuleAButNotALocationMatch() {
    val a = hit("a@x.ch", "Marktgasse 3, Bern")
    assertEquals(null, choose(pick("Limmatquai 2", "Zürich"), false, a))
    assertEquals("a@x.ch", choose(pick("Marktgasse 3", "Bern"), false, a))
    assertEquals(Tier.STREET, tier("a@x.ch", pick("Marktgasse 3", "Bern"), a))
  }

  @Test
  fun ac2TheStreetOfThePickChoosesItsBranch() {
    val a = hit("a@x.ch", "Bahnhofplatz 1, 3011 Bern")
    val b = hit("b@x.ch", "Limmatquai 2, Zürich")
    val limmatquai = pick("Limmatquai 2", "Zürich")
    assertEquals("b@x.ch", choose(limmatquai, false, a, b))
    assertEquals(Tier.STREET, tier("b@x.ch", limmatquai, a, b))
    assertEquals(null, choose(pick(city = "Basel"), false, a, b))
    assertEquals(null, choose(pick(city = "Basel"), true, a, b))
  }

  @Test
  fun ac2bAStreetNeedsItsNumberOrTheCity() {
    val place = pick("Bahnhofstrasse 9", "Zürich")
    val a = hit("a@x.ch", "Bahnhofstrasse 1, 3011 Bern")
    val b = hit("b@x.ch", "Limmatquai 2, Zürich")
    assertEquals("b@x.ch", choose(place, false, a, b))
    assertEquals(Tier.CITY, tier("b@x.ch", place, a, b))
    assertEquals(Tier.NONE, tier("a@x.ch", place, a, b))
  }

  @Test
  fun ac2bPrimeTheNearestPostcodeOfAnotherPlaceVetoesTheStreet() {
    val place = pick("Bahnhofstrasse 1", "Bern", "3011")
    val a = hit("a@x.ch", "Bahnhofstrasse 1, 8001 Zürich")
    val b = hit("b@x.ch", "Marktgasse 3, 3011 Bern")
    assertEquals(Tier.NONE, tier("a@x.ch", place, a, b))
    assertEquals(Tier.CITY, tier("b@x.ch", place, a, b))
    assertEquals("b@x.ch", choose(place, false, a, b))
    assertEquals("info@x.ch", choose(place, false, a, hit("info@x.ch")))
  }

  @Test
  fun ac2cTheCityTierBeatsAStreetOfAnotherCity() {
    val place = pick("Bahnhofstrasse 5", "Bern")
    val a = hit("a@x.ch", "Marktgasse 3, Bern")
    val b = hit("b@x.ch", "Bahnhofstrasse 1, Zürich")
    assertEquals("a@x.ch", choose(place, false, a, b))
    assertEquals(Tier.NONE, tier("b@x.ch", place, a, b))
  }

  @Test
  fun ac2dFieldsMatchWholeWordsOnly() {
    assertEquals(Tier.NONE, tier("a@x.ch", pick(city = "Bern"), hit("a@x.ch", "Bernstrasse 4, Thun")))
    assertEquals(Tier.NONE, tier("a@x.ch", pick("Marktgasse 3"), hit("a@x.ch", "Marktgasse 31")))
    assertEquals(Tier.STREET, tier("a@x.ch", pick("Marktgasse 3"), hit("a@x.ch", "Marktgasse 3")))
  }

  @Test
  fun ac2fTheHouseNumberVetoBitesWhenTheContextNamesTheStreetTwice() {
    val place = pick("Marktgasse 3", "Bern")
    val a = hit("a@x.ch", "Marktgasse 31, 3011 Bern · Café Marktgasse, Bern")
    val b = hit("b@x.ch", "Bahnhofplatz 1, Bern")
    assertEquals(Tier.CITY, tier("a@x.ch", place, a, b))
    assertEquals(null, choose(place, false, a, b))
  }

  @Test
  fun ac2gAPickWithoutANumberIsNeverVetoed() {
    val place = pick("Bahnhofstrasse", "Bern")
    val a = hit("a@x.ch", "Bahnhofstrasse 1, 3011 Bern")
    val b = hit("b@x.ch", "Bahnhofstrasse 4, Thun")
    val c = hit("c@x.ch", "Limmatquai 2, Zürich")
    assertEquals(Tier.STREET, tier("a@x.ch", place, a, b))
    assertEquals("a@x.ch", choose(place, false, a, b))
    assertEquals(null, choose(place, false, b, c))
  }

  @Test
  fun ac2hTheStreetWithoutANumberAndTheCityIsTheStreetTier() {
    val place = pick("Marktgasse 3", "Bern")
    val a = hit("a@x.ch", "Marktgasse, Bern")
    val b = hit("b@x.ch", "Limmatquai 2, Zürich")
    assertEquals(Tier.STREET, tier("a@x.ch", place, a, b))
    assertEquals("a@x.ch", choose(place, false, a, b))
  }

  @Test
  fun ac2eFoldsMatchUmlautsAndStreetAbbreviations() {
    val city = pick(city = "Zürich")
    for (context in listOf("Zürich", "Zurich", "Zuerich", "ZÜRICH")) {
      assertEquals(Tier.CITY, tier("a@x.ch", city, hit("a@x.ch", context)), context)
    }
    for (context in listOf("Seestraße 5", "Seestr. 5", "Seestrasse 5")) {
      assertEquals(Tier.STREET, tier("a@x.ch", pick("Seestrasse 5"), hit("a@x.ch", context)), context)
      assertEquals(Tier.STREET, tier("a@x.ch", pick("Seestraße 5"), hit("a@x.ch", context)), context)
    }
    assertEquals(Tier.STREET, tier("a@x.ch", pick("Bahnhofstr. 9"), hit("a@x.ch", "Bahnhofstrasse 9")))
  }

  @Test
  fun ac2eALocalPartEqualToTheFoldedCityIsTheCityTier() {
    val city = pick(city = "Zürich")
    assertEquals(Tier.CITY, tier("zuerich@x.ch", city, hit("zuerich@x.ch")))
    assertEquals(Tier.CITY, tier("zurich@x.ch", city, hit("zurich@x.ch")))
    assertEquals(Tier.NONE, tier("zuerich@x.ch", pick(city = "Bern"), hit("zuerich@x.ch")))
    // Outside the veto: another place's postcode does not undo the local-part signal.
    assertEquals(Tier.CITY, tier("zuerich@x.ch", city, hit("zuerich@x.ch", "3011 Bern")))
  }

  @Test
  fun ac2eThePicksPostcodeIsACitySignal() {
    val altstadt = hit("a@x.ch", "8001 Altstadt")
    assertEquals(Tier.CITY, tier("a@x.ch", pick(postcode = "8001"), altstadt))
    assertEquals(Tier.NONE, tier("a@x.ch", pick(postcode = "8004"), altstadt))
  }

  @Test
  fun ac2eAPostcodeTokenIsFourOrFiveDigitsFollowedByALetterWord() {
    val none = pick()
    assertEquals(emptyList(), LocationMatcher.postcodeTokens("0815 Bern", none))
    assertEquals(emptyList(), LocationMatcher.postcodeTokens("123456 Bern", none))
    assertEquals(listOf("8001"), LocationMatcher.postcodeTokens("8001 Altstadt", none))
    assertEquals(listOf("01067"), LocationMatcher.postcodeTokens("01067 Dresden", none))
    assertEquals(emptyList(), LocationMatcher.postcodeTokens("8001", none))
    assertEquals(emptyList(), LocationMatcher.postcodeTokens("Tel. 031 311 1234", none))
    assertEquals(emptyList(), LocationMatcher.postcodeTokens("1998-2024", none))
    // A house number only after the pick's own street name.
    assertEquals(emptyList(), LocationMatcher.postcodeTokens("Marktgasse 3011 Bern", pick("Marktgasse")))
    assertEquals(listOf("3011"), LocationMatcher.postcodeTokens("Marktgasse 3011 Bern", pick("Limmatquai")))
    // A phone number after the address does not veto it.
    assertEquals(Tier.STREET, tier("a@x.ch", zurich, hit("a@x.ch", "Limmatquai 2, Zürich Tel. 031 311 1234")))
  }

  @Test
  fun ac2iTheTierOfAnAddressIsTheMaxOverItsContexts() {
    val place = pick("Limmatquai 2", "Zürich")
    val hits = arrayOf(hit("a@x.ch", "Newsletter"), hit("a@x.ch", "Limmatquai 2, Zürich"), hit("b@x.ch", "Bahnhofplatz 1, Bern"))
    assertEquals(Tier.STREET, tier("a@x.ch", place, *hits))
    assertEquals("a@x.ch", choose(place, false, *hits))
  }

  @Test
  fun ac2jPostcodesOnBothSidesMustBothPass() {
    val shared = "Marktgasse 3, 3011 Bern · Limmatquai 2, 8001 Zürich"
    assertEquals(23, "Marktgasse 3, 3011 Bern".length)
    val between = hit("a@x.ch", shared, at = 23)
    assertEquals(Tier.NONE, tier("a@x.ch", zurich, between))
    assertEquals(Tier.NONE, tier("a@x.ch", bern, between))

    val leftOnly = hit("a@x.ch", "Marktgasse 3, 3011 Bern ", at = 23)
    assertEquals(Tier.STREET, tier("a@x.ch", bern, leftOnly))
    assertEquals(Tier.NONE, tier("a@x.ch", zurich, leftOnly))

    val adjacent = hit("a@x.ch", " 8001 Zürich", at = 0)
    assertEquals(Tier.CITY, tier("a@x.ch", pick("Limmatquai 2", "Zürich"), adjacent))

    val samePlace = hit("a@x.ch", "3011 Bern · Marktgasse 3, 3011 Bern", at = 9)
    assertEquals(Tier.STREET, tier("a@x.ch", bern, samePlace))
    assertEquals(Tier.NONE, tier("a@x.ch", zurich, samePlace))
  }

  @Test
  fun ac2jATokenEndingTheLeftSideHasNoFollowingWord() {
    // "1234" ends the left side: no token there, so "Limmatquai" on the right cannot make it one.
    val context = "Tel. 031 311 1234 Limmatquai 2, Zürich"
    assertEquals(Tier.STREET, tier("a@x.ch", zurich, hit("a@x.ch", context, at = 17)))
  }

  @Test
  fun ac2kAForeignAddressRanksButNeverWins() {
    val own = hit("a@x.ch", "Marktgasse 3, 3011 Bern")
    val foreign = hit("b@franchise-gmbh.ch", "Limmatquai 2, 8001 Zürich")
    for (complete in listOf(false, true)) {
      assertEquals(null, choose(zurich, complete, own, foreign), "complete=$complete")
      assertEquals("a@x.ch", choose(bern, complete, own, foreign), "complete=$complete")
    }
    assertEquals(null, choose(zurich, false, foreign))
    assertEquals(null, choose(zurich, true, foreign, hit("info@franchise-gmbh.ch")))
  }

  @Test
  fun ac3TwoBranchesInOneCityAreToldApartByTheStreetOnly() {
    val a = hit("a@x.ch", "Limmatquai 2, 8001 Zürich")
    val b = hit("b@x.ch", "Bahnhofstrasse 9, 8001 Zürich")
    assertEquals("a@x.ch", choose(zurich, false, a, b))
    assertEquals("b@x.ch", choose(pick("Bahnhofstrasse 9", "Zürich", "8001"), false, a, b))
    assertEquals(null, choose(pick("Seefeldstrasse 5", "Zürich", "8008"), false, a, b))
  }

  @Test
  fun ac4WithoutALocationMatchTheGenericAddressWins() {
    val a = hit("a@x.ch", "Marktgasse 3, Bern")
    val b = hit("b@x.ch", "Bahnhofplatz 1, Bern")
    assertEquals("info@x.ch", choose(zurich, false, a, b, hit("info@x.ch")))
    assertEquals("info@x.ch", choose(zurich, true, hit("post@x.ch"), a, hit("kontakt@x.ch"), b, hit("info@x.ch")))
    assertEquals("kontakt@x.ch", choose(zurich, true, hit("post@x.ch"), a, hit("kontakt@x.ch"), b))
  }

  @Test
  fun ac5WithoutALocationMatchOrAGenericAddressNothingIsFound() {
    assertEquals(null, choose(zurich, false, hit("a@x.ch", "Marktgasse 3, Bern"), hit("b@x.ch", "Bahnhofplatz 1, Bern")))
    assertEquals(null, choose(zurich, true, hit("a@x.ch", "Marktgasse 3, Bern"), hit("b@x.ch", "Bahnhofplatz 1, Bern")))
  }

  @Test
  fun ac5bAcceptedLimitationAFooterOnlyBranchWinsByRuleAForEveryPick() {
    assertEquals("filiale.a@x.ch", choose(zurich, true, hit("filiale.a@x.ch", "Marktgasse 3, 3011 Bern")))
  }

  /** The rev. 6 hand-computation table (AC6f #3, #4, #11, #12): the contexts findHits gives, built by hand. */
  @Test
  fun singleBlockListsResolveOnlyTheBranchAtTheOpenEnd() {
    val bernBlock = "Marktgasse 3, 3011 Bern"
    val zurichBlock = "Limmatquai 2, 8001 Zürich"
    fun sides(left: String, right: String) = "$left $right" to left.length
    fun at(address: String, left: String, right: String) = sides(left, right).let { (c, at) -> hit(address, c, at) }

    // #3 address first: filiale.a@ between both places, filiale.b@ at the open end.
    val three = arrayOf(at("filiale.a@x.ch", bernBlock, zurichBlock), at("filiale.b@x.ch", zurichBlock, ""))
    assertEquals(null, choose(bern, false, *three))
    assertEquals("filiale.b@x.ch", choose(zurich, false, *three))
    // #4 e-mail first.
    val four = arrayOf(at("filiale.a@x.ch", "", bernBlock), at("filiale.b@x.ch", bernBlock, zurichBlock))
    assertEquals("filiale.a@x.ch", choose(bern, false, *four))
    assertEquals(null, choose(zurich, false, *four))
    // #11 foreign neighbour.
    val eleven = arrayOf(at("filiale.a@x.ch", bernBlock, "· $zurichBlock"), at("filiale.b@franchise-gmbh.ch", "· $zurichBlock", ""))
    assertEquals("filiale.a@x.ch", choose(bern, true, *eleven))
    assertEquals(null, choose(bern, false, *eleven))
    assertEquals(null, choose(zurich, true, *eleven))
    assertEquals(null, choose(zurich, false, *eleven))
    // #12 neighbour without an address: forms 1, mirror, 2, 3.
    for ((left, right) in listOf(bernBlock to zurichBlock, zurichBlock to bernBlock)) {
      val form = at("filiale.a@x.ch", left, right)
      assertEquals(null, choose(bern, false, form))
      assertEquals(null, choose(zurich, false, form))
    }
    for (form in listOf(at("filiale.a@x.ch", "$zurichBlock $bernBlock", ""), at("filiale.a@x.ch", "", "$bernBlock $zurichBlock"))) {
      assertEquals("filiale.a@x.ch", choose(bern, false, form))
      assertEquals(null, choose(zurich, false, form))
    }
  }

  @Test
  fun ac7cAnIncompleteNonMatchingHitIsNotFound() {
    val partial = hit("filiale.a@x.ch", "Marktgasse 3, 3011 Bern ", at = 23)
    assertEquals(null, choose(pick(city = "Zürich"), false, partial))
  }
}
