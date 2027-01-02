package com.plantplate.outreach.template

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TemplateParityTest {
  private fun kinds(t: OutreachTemplate) = t.paragraphs.map { p ->
    p.parts.map { part -> if (part is Inline.Link) "Link(bold=${part.bold})" else part::class.simpleName }
  }

  private fun linkTargets(t: OutreachTemplate) =
    t.paragraphs.flatMap { it.parts }.filterIsInstance<Inline.Link>().map { it.href }

  private fun tokens(t: OutreachTemplate): Set<String> {
    val all = (listOf(t.subject) + t.paragraphs.flatMap { it.parts }.flatMap {
      when (it) {
        is Inline.Text -> listOf(it.text)
        is Inline.Bold -> listOf(it.text)
        is Inline.Link -> listOf(it.href, it.text)
        Inline.LineBreak -> emptyList()
      }
    }).joinToString("\n")
    return Regex("""\{\{[^}]*}}""").findAll(all).map { it.value }.toSet()
  }

  /** Every German/English pair: the restaurant mails (guest and admin), confirm and notify mails. */
  private val pairs = listOf(
    GermanTemplate to EnglishTemplate,
    GermanAdminTemplate to EnglishAdminTemplate,
    GermanConfirmTemplate to EnglishConfirmTemplate,
    GermanNotifyTemplate to EnglishNotifyTemplate,
  )

  private fun uploadFlags(t: OutreachTemplate) = t.paragraphs.map { it.requiresUpload }

  @Test
  fun sameBlockCountAndKinds() {
    for ((de, en) in pairs) {
      assertEquals(de.paragraphs.size, en.paragraphs.size, de.subject)
      assertEquals(kinds(de), kinds(en), de.subject)
      assertEquals(uploadFlags(de), uploadFlags(en), de.subject)
    }
  }

  @Test
  fun sameLinkTargetsAndTokens() {
    for ((de, en) in pairs) {
      assertEquals(linkTargets(de), linkTargets(en), de.subject)
      assertEquals(tokens(de), tokens(en), de.subject)
      assertEquals("de" to "en", de.language to en.language)
    }
  }

  @Test
  fun visitorMailsUseOnlyTheirOwnTokens() {
    for (t in listOf(GermanConfirmTemplate, EnglishConfirmTemplate)) {
      assertEquals(setOf("{{Bestätigungs-URL}}", "{{Gültigkeit}}", "{{Initiativenname}}"), tokens(t), "no restaurant name in a confirm mail")
    }
    for (t in listOf(GermanNotifyTemplate, EnglishNotifyTemplate)) {
      assertEquals(setOf("{{Restaurantname}}", "{{Verzeichnis-URL}}", "{{Initiativenname}}"), tokens(t))
    }
    val values = mapOf(
      Placeholder.CONFIRM_URL to "https://c.test/t",
      Placeholder.CONFIRM_HOURS to "24",
      Placeholder.RESTAURANT_NAME to "R",
      Placeholder.DIRECTORY_URL to "https://d.test",
      Placeholder.INITIATIVE_NAME to "I",
    )
    for (t in listOf(GermanConfirmTemplate, EnglishConfirmTemplate, GermanNotifyTemplate, EnglishNotifyTemplate)) {
      val mail = TemplateRenderer.render(t, values)
      assertFalse("vegan" in (mail.subject + mail.text).lowercase(), t.subject)
    }
  }

  @Test
  fun restaurantMailsUseOnlyTheirTokensAndNoRestaurantName() {
    for (t in listOf(GermanTemplate, EnglishTemplate)) {
      assertEquals(setOf("{{Website-URL}}", "{{Upload-URL}}", "{{Abmelde-URL}}", "{{Anzahl-Satz}}"), tokens(t), t.subject)
    }
    for (t in listOf(GermanAdminTemplate, EnglishAdminTemplate)) {
      assertEquals(setOf("{{Website-URL}}", "{{Upload-URL}}", "{{Abmelde-URL}}"), tokens(t), "no count line: ${t.subject}")
    }
    // Only the paragraph with the upload link is marked, in every variant.
    for (t in listOf(GermanTemplate, EnglishTemplate, GermanAdminTemplate, EnglishAdminTemplate)) {
      val marked = t.paragraphs.filter { it.requiresUpload }
      assertEquals(1, marked.size)
      assertTrue(marked.single().parts.any { it is Inline.Link && it.href == "{{Upload-URL}}" })
      assertTrue(t.paragraphs.filterNot { it.requiresUpload }.none { p -> p.parts.any { it is Inline.Link && it.href == "{{Upload-URL}}" } })
    }
  }

  @Test
  fun theCountLineExistsInBothLanguagesFromTwoOn() {
    for (count in listOf(0L, 1L)) assertEquals("" to "", RestaurantPhrases.countLine("de", count) to RestaurantPhrases.countLine("en", count))
    assertEquals("Ich bin nicht allein: 2 Gäste haben schon gefragt.", RestaurantPhrases.countLine("de", 2))
    assertEquals("I'm not alone: 7 guests have already asked.", RestaurantPhrases.countLine("en", 7))
  }

  @Test
  fun languagesAndSubjects() {
    assertEquals(listOf("de", "en", "de", "en"), listOf(GermanTemplate, EnglishTemplate, GermanAdminTemplate, EnglishAdminTemplate).map { it.language })
    assertEquals("Ein pflanzliches Gericht für meinen Besuch?", GermanTemplate.subject)
    assertEquals("A plant-based dish for my visit?", EnglishTemplate.subject)
    assertEquals("Ein pflanzliches Gericht auf Ihrer Karte?", GermanAdminTemplate.subject)
    assertEquals("A plant-based dish on your menu?", EnglishAdminTemplate.subject)
  }
}
