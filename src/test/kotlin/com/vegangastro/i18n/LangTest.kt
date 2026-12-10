package com.vegangastro.i18n

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LangTest {
  @Test
  fun acceptLanguageMatchesThePrimarySubtagByQValue() {
    assertEquals(Lang.DE, Lang.fromAcceptLanguage("de-CH"))
    assertEquals(Lang.DE, Lang.fromAcceptLanguage("DE-ch,en;q=0.5"))
    assertEquals(Lang.EN, Lang.fromAcceptLanguage("en-GB"))
    // q-values decide, not the order; ties keep the header's order.
    assertEquals(Lang.DE, Lang.fromAcceptLanguage("en;q=0.4, de;q=0.8"))
    assertEquals(Lang.EN, Lang.fromAcceptLanguage("en, de"))
    assertEquals(Lang.DE, Lang.fromAcceptLanguage("de, en"))
    assertEquals(Lang.DE, Lang.fromAcceptLanguage("de;q=0.5, en;q=0.5"))
    assertEquals(Lang.EN, Lang.fromAcceptLanguage("en;q=0.5, de;q=0.5"))
    // Unsupported languages, `*`, q=0 and malformed q-values are skipped.
    assertEquals(Lang.DE, Lang.fromAcceptLanguage("fr-CH, fr;q=0.9, de;q=0.7, *;q=0.5"))
    assertEquals(Lang.EN, Lang.fromAcceptLanguage("de;q=0, en;q=0.1"))
    assertEquals(Lang.EN, Lang.fromAcceptLanguage("de;q=abc, en;q=0.2"))
    assertEquals(Lang.EN, Lang.fromAcceptLanguage("de;q=1.5, en;q=0.2"))
    for (header in listOf(null, "", " ", "fr", "*", "fr-CH, it;q=0.8", "deutsch", "de;q=0")) {
      assertNull(Lang.fromAcceptLanguage(header), header.toString())
    }
  }

  @Test
  fun codesAndDefault() {
    assertEquals(Lang.DE, Lang.fromCode("de"))
    assertEquals(Lang.EN, Lang.fromCode("en"))
    for (code in listOf(null, "", "DE", "fr", "de-CH")) assertNull(Lang.fromCode(code), code.toString())
    assertEquals(Lang.EN, Lang.DEFAULT)
  }

  @Test
  fun hrefCarriesOnlyAnExplicitChoice() {
    val explicit = UiLang(Lang.DE, explicit = true)
    assertEquals("/?lang=de", explicit.href("/"))
    assertEquals("/admin/jobs/1?lang=de", explicit.href("/admin/jobs/1"))
    assertEquals("/x?a=1&lang=de", explicit.href("/x?a=1"))
    val implicit = UiLang(Lang.DE, explicit = false)
    assertEquals("/admin/jobs/1", implicit.href("/admin/jobs/1"))
    assertEquals("?lang=en", implicit.switchHref(Lang.EN))
    assertEquals("Hallo", implicit.t(de = "Hallo", en = "Hello"))
  }
}
