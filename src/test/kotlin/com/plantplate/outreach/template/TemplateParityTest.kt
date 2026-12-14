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

  private fun plain(t: OutreachTemplate) = TemplateRenderer.render(t, values).text

  private val values = mapOf(
    Placeholder.WEBSITE_URL to "https://w.test",
    Placeholder.DIRECTORY_URL to "https://d.test",
    Placeholder.UPLOAD_URL to "https://u.test/t",
    Placeholder.SENDER_NAME to "S",
    Placeholder.INITIATIVE_NAME to "I",
    Placeholder.REQUEST_COUNT to "3 Anfragen",
    Placeholder.REPLY_NOTE to "R",
    Placeholder.DAILY_LIMIT to " (L)",
  )

  /** Every German/English pair: the restaurant, confirm and notify mails. */
  private val pairs = listOf(
    GermanTemplate to EnglishTemplate,
    GermanConfirmTemplate to EnglishConfirmTemplate,
    GermanNotifyTemplate to EnglishNotifyTemplate,
  )

  @Test
  fun sameBlockCountAndKinds() {
    for ((de, en) in pairs) {
      assertEquals(de.paragraphs.size, en.paragraphs.size, de.subject)
      assertEquals(kinds(de), kinds(en), de.subject)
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
  fun neitherUsesRestaurantName() {
    for (t in listOf(GermanTemplate, EnglishTemplate)) {
      assertFalse("{{Restaurantname}}" in tokens(t), t.language)
      assertEquals(
        setOf(
          "{{Website-URL}}", "{{Verzeichnis-URL}}", "{{Upload-URL}}", "{{Absendername}}", "{{Initiativenname}}",
          "{{Anfragen}}", "{{Antwort-Hinweis}}", "{{Tageslimit}}",
        ),
        tokens(t),
      )
    }
  }

  @Test
  fun bothStateTheSamePromises() {
    val de = plain(GermanTemplate).replace("\n", " ")
    assertTrue("Wir verkaufen nichts." in de)
    assertTrue("weil ein Gast über plant-plate.org nach pflanzlichen Gerichten bei Ihnen gefragt hat – inzwischen 3 Anfragen." in de, de)
    assertTrue("Für jede weitere Anfrage erhalten Sie eine solche Nachricht (L), bis Sie über Ihren Link unten geantwortet haben; danach schreiben wir Ihnen nicht mehr." in de, de)
    assertFalse("einzige Anfrage" in de || "nicht erneut" in de, "no single-mail promise")

    val en = plain(EnglishTemplate).replace("\n", " ")
    assertTrue("We are not selling anything." in en, "non-commercial")
    assertTrue("no company, no product and no invoice" in en, "non-commercial")
    assertTrue("because a guest asked about plant-based dishes at your place through plant-plate.org – 3 Anfragen so far." in en, en)
    assertTrue("You will receive a message like this for every further request (L) until you have replied through your link below; after that we will not write to you again." in en, en)
    assertFalse("our only request to you" in en, "no single-mail promise")
  }

  @Test
  fun theRestaurantPhrasesExistInBothLanguages() {
    assertEquals("1 Anfrage" to "3 Anfragen", RestaurantPhrases.requestCount("de", 1) to RestaurantPhrases.requestCount("de", 3))
    assertEquals("1 request" to "3 requests", RestaurantPhrases.requestCount("en", 1) to RestaurantPhrases.requestCount("en", 3))
    assertEquals("1 request", RestaurantPhrases.requestCount("en", 0), "a mail is itself sent for a request")
    assertEquals(" (höchstens 10 pro Tag)" to " (at most 10 a day)", RestaurantPhrases.dailyLimit("de", 10) to RestaurantPhrases.dailyLimit("en", 10))
    assertEquals("" to "", RestaurantPhrases.dailyLimit("de", 0) to RestaurantPhrases.dailyLimit("en", 0))
    for (language in listOf("de", "en")) {
      val withReply = RestaurantPhrases.replyNote(language, toGuest = true)
      val without = RestaurantPhrases.replyNote(language, toGuest = false)
      assertTrue(withReply != without && withReply.endsWith(".") && without.endsWith("."), language)
      assertFalse("@" in withReply + without, language)
    }
  }

  @Test
  fun languagesAndSubjects() {
    assertEquals("de", GermanTemplate.language)
    assertEquals("en", EnglishTemplate.language)
    assertEquals("Eine Idee für Ihre Speisekarte", GermanTemplate.subject)
    assertEquals("An idea for your menu", EnglishTemplate.subject)
  }
}
