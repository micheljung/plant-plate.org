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

  private val values = mapOf(
    Placeholder.WEBSITE_URL to "https://w.test",
    Placeholder.DIRECTORY_URL to "https://d.test",
    Placeholder.UPLOAD_URL to "https://u.test/t",
    Placeholder.SENDER_NAME to "S",
    Placeholder.INITIATIVE_NAME to "I",
    Placeholder.REASON to "A.",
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
          "{{Anlass}}", "{{Antwort-Hinweis}}", "{{Tageslimit}}",
        ),
        tokens(t),
      )
    }
  }

  /** The restaurant mail of [template] with the real phrases for a guest's request or our own initiative. */
  private fun restaurantMail(template: OutreachTemplate, guestRequested: Boolean, count: Long) =
    TemplateRenderer.render(
      template,
      values + mapOf(
        Placeholder.REASON to RestaurantPhrases.reason(template.language, guestRequested, count),
        Placeholder.REPLY_NOTE to RestaurantPhrases.replyNote(template.language, toGuest = false, guestRequested),
      ),
    ).text.replace("\n", " ")

  @Test
  fun bothStateTheSamePromises() {
    for (guestRequested in listOf(true, false)) {
      val de = restaurantMail(GermanTemplate, guestRequested, 3)
      assertTrue("Wir verkaufen nichts." in de)
      assertTrue("Für jede weitere Anfrage erhalten Sie eine solche Nachricht (L), bis Sie über Ihren Link unten geantwortet haben; danach schreiben wir Ihnen nicht mehr." in de, de)
      assertFalse("einzige Anfrage" in de || "nicht erneut" in de, "no single-mail promise")

      val en = restaurantMail(EnglishTemplate, guestRequested, 3)
      assertTrue("We are not selling anything." in en, "non-commercial")
      assertTrue("no company, no product and no invoice" in en, "non-commercial")
      assertTrue("You will receive a message like this for every further request (L) until you have replied through your link below; after that we will not write to you again." in en, en)
      assertFalse("our only request to you" in en, "no single-mail promise")
    }
  }

  @Test
  fun aGuestsRequestSaysAGuestAsked() {
    val de = restaurantMail(GermanTemplate, guestRequested = true, count = 3)
    assertTrue("nur ein ehrenamtliches Projekt. Wir schreiben Ihnen, weil ein Gast über plant-plate.org nach pflanzlichen Gerichten bei Ihnen gefragt hat – inzwischen 3 Anfragen. Für jede" in de, de)
    assertTrue("Der Gast hat seine Adresse nicht freigegeben; eine Antwort auf diese Mail erreicht nur uns." in de, de)
    val en = restaurantMail(EnglishTemplate, guestRequested = true, count = 3)
    assertTrue("just a volunteer project. We are writing to you because a guest asked about plant-based dishes at your place through plant-plate.org – 3 requests so far. You will" in en, en)
    assertTrue("The guest did not share their address; a reply to this e-mail reaches only us." in en, en)
  }

  @Test
  fun anAdminRequestMentionsNoGuest() {
    val guest = Regex("""\b(ein|der|den) Gast\b|\b(a|the) guest\b""", RegexOption.IGNORE_CASE)
    val de0 = restaurantMail(GermanTemplate, guestRequested = false, count = 0)
    assertTrue("nur ein ehrenamtliches Projekt. Wir schreiben Ihnen aus eigener Initiative. Für jede" in de0, de0)
    assertTrue("Eine Antwort auf diese Mail erreicht nur uns." in de0, de0)
    assertFalse(guest.containsMatchIn(de0) || "Anfragen." in de0 || "Anfrage." in de0, de0)
    val en0 = restaurantMail(EnglishTemplate, guestRequested = false, count = 0)
    assertTrue("just a volunteer project. We are writing to you on our own initiative. You will" in en0, en0)
    assertTrue("A reply to this e-mail reaches only us." in en0, en0)
    assertFalse(guest.containsMatchIn(en0) || "so far" in en0, en0)
    // With visitor requests on record, the neutral sentence may add their count, still without "the guest".
    val de = restaurantMail(GermanTemplate, guestRequested = false, count = 2)
    assertTrue("Wir schreiben Ihnen aus eigener Initiative. Über plant-plate.org wurde inzwischen auch nach pflanzlichen Gerichten bei Ihnen gefragt: 2 Anfragen." in de, de)
    assertFalse(guest.containsMatchIn(de), de)
    val en = restaurantMail(EnglishTemplate, guestRequested = false, count = 1)
    assertTrue("We are writing to you on our own initiative. Plant-based dishes at your place have also been asked about through plant-plate.org: 1 request so far." in en, en)
    assertFalse(guest.containsMatchIn(en), en)
  }

  @Test
  fun theRestaurantPhrasesExistInBothLanguages() {
    assertEquals("1 Anfrage" to "3 Anfragen", RestaurantPhrases.requestCount("de", 1) to RestaurantPhrases.requestCount("de", 3))
    assertEquals("1 request" to "3 requests", RestaurantPhrases.requestCount("en", 1) to RestaurantPhrases.requestCount("en", 3))
    assertTrue("1 request so far." in RestaurantPhrases.reason("en", guestRequested = true, count = 0), "a guest's mail is itself sent for a request")
    assertTrue("inzwischen 1 Anfrage." in RestaurantPhrases.reason("de", guestRequested = true, count = 0), "a guest's mail is itself sent for a request")
    assertEquals(" (höchstens 10 pro Tag)" to " (at most 10 a day)", RestaurantPhrases.dailyLimit("de", 10) to RestaurantPhrases.dailyLimit("en", 10))
    assertEquals("" to "", RestaurantPhrases.dailyLimit("de", 0) to RestaurantPhrases.dailyLimit("en", 0))
    for (language in listOf("de", "en")) {
      val notes = listOf(
        RestaurantPhrases.replyNote(language, toGuest = true),
        RestaurantPhrases.replyNote(language, toGuest = false),
        RestaurantPhrases.replyNote(language, toGuest = false, guestRequested = false),
      )
      assertEquals(3, notes.toSet().size, language)
      assertTrue(notes.all { it.endsWith(".") && "@" !in it }, language)
      for (guestRequested in listOf(true, false)) {
        for (count in listOf(0L, 1L, 4L)) {
          val reason = RestaurantPhrases.reason(language, guestRequested, count)
          assertTrue(reason.endsWith(".") && "{{" !in reason && "@" !in reason, reason)
        }
      }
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
