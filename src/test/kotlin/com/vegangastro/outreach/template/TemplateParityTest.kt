package com.vegangastro.outreach.template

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

  private fun plain(t: OutreachTemplate) = TemplateRenderer.render(t, values).text

  private val values = mapOf(
    Placeholder.WEBSITE_URL to "https://w.test",
    Placeholder.DIRECTORY_URL to "https://d.test",
    Placeholder.UPLOAD_URL to "https://u.test/t",
    Placeholder.SENDER_NAME to "S",
    Placeholder.INITIATIVE_NAME to "I",
  )

  @Test
  fun sameBlockCountAndKinds() {
    assertEquals(GermanTemplate.paragraphs.size, EnglishTemplate.paragraphs.size)
    assertEquals(kinds(GermanTemplate), kinds(EnglishTemplate))
  }

  @Test
  fun sameLinkTargetsAndTokens() {
    assertEquals(linkTargets(GermanTemplate), linkTargets(EnglishTemplate))
    assertEquals(tokens(GermanTemplate), tokens(EnglishTemplate))
  }

  @Test
  fun neitherUsesRestaurantName() {
    for (t in listOf(GermanTemplate, EnglishTemplate)) {
      assertFalse("{{Restaurantname}}" in tokens(t), t.language)
      assertEquals(
        setOf("{{Website-URL}}", "{{Verzeichnis-URL}}", "{{Upload-URL}}", "{{Absendername}}", "{{Initiativenname}}"),
        tokens(t),
      )
    }
  }

  @Test
  fun bothStateTheSamePromises() {
    val de = plain(GermanTemplate)
    assertTrue("Wir verkaufen nichts." in de)
    assertTrue("Diese Mail ist unsere einzige Anfrage an Sie" in de)
    assertTrue("wir melden uns nicht erneut" in de)

    val en = plain(EnglishTemplate)
    assertTrue("We are not selling anything." in en, "non-commercial")
    assertTrue("no company, no product and no invoice" in en, "non-commercial")
    assertTrue("This e-mail is our only request to you" in en, "one-time")
    assertTrue("we will not contact you again" in en, "no follow-up")
  }

  @Test
  fun languagesAndSubjects() {
    assertEquals("de", GermanTemplate.language)
    assertEquals("en", EnglishTemplate.language)
    assertEquals("Eine Idee für Ihre Speisekarte", GermanTemplate.subject)
    assertEquals("An idea for your menu", EnglishTemplate.subject)
  }
}
