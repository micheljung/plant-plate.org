package com.plantplate.discovery

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MailLanguageTest {
  private fun place(postcode: String? = null, country: String? = null) =
    OsmPlace("node/1", "Hiltl", null, null, postcode = postcode, country = country)

  @Test
  fun fiveDigitPostcodeIsGerman() = assertEquals("de", MailLanguage.recommend(null, place(postcode = "10115"), null))

  @Test
  fun fourDigitPostcodeIsNoSignal() = assertNull(MailLanguage.recommend(Country.CH, place(postcode = "8001"), null))

  @Test
  fun addrCountryDeIsGermanIgnoringCase() {
    assertEquals("de", MailLanguage.recommend(null, place(country = "DE"), null))
    assertEquals("de", MailLanguage.recommend(null, place(country = "de"), null))
  }

  @Test
  fun searchedDeIsGerman() = assertEquals("de", MailLanguage.recommend(Country.DE, place(), "fr"))

  @Test
  fun chWithoutHtmlLangIsNull() = assertNull(MailLanguage.recommend(Country.CH, place(postcode = "8001"), null))

  @Test
  fun chWithFrenchHtmlLangIsNoSignal() = assertNull(MailLanguage.recommend(Country.CH, place(postcode = "1201"), "fr"))

  @Test
  fun chWithEnglishHtmlLangIsEnglish() = assertEquals("en", MailLanguage.recommend(Country.CH, place(), "en-US"))

  @Test
  fun chWithGermanHtmlLangIsGerman() = assertEquals("de", MailLanguage.recommend(Country.CH, place(), "de-ch"))

  @Test
  fun noDataIsNull() = assertNull(MailLanguage.recommend(null, place(), null))
}
