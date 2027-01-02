package com.plantplate.outreach.template

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The restaurant mail's copy: the approved German baseline verbatim, its faithful English translation,
 * the draft "wir Gäste" variant (awaiting sign-off) without a guest behind it, the count line only from two requests, the upload
 * paragraph only for a named recipient, and none of the old promises.
 */
class TemplateCopyTest {
  private val upload = "https://u.test/upload/t"
  private val optout = "https://u.test/optout/t"

  private fun values(count: Long = 0, language: String = "de", named: Boolean = true) = mapOf(
    Placeholder.WEBSITE_URL to "https://w.test/tips",
    Placeholder.UNSUBSCRIBE_URL to optout,
    Placeholder.COUNT_LINE to RestaurantPhrases.countLine(language, count),
  ) + if (named) mapOf(Placeholder.UPLOAD_URL to upload) else emptyMap()

  private fun text(template: OutreachTemplate, count: Long = 0, named: Boolean = true) =
    TemplateRenderer.render(template, values(count, template.language, named))

  @Test
  fun theGermanGuestMailIsTheBaselineVerbatim() {
    val mail = text(GermanTemplate)
    assertEquals("Ein pflanzliches Gericht für meinen Besuch?", mail.subject)
    assertEquals(
      """
      Guten Tag

      ich würde gern bei Ihnen essen, esse aber pflanzlich. Hätten Sie ein Gericht ohne tierische Produkte, das auf der Karte so gekennzeichnet ist?

      Falls ja (oder sobald es so weit ist), zeigen Sie es hier mit einem Link oder Foto der Karte. Dann empfehlen wir Sie in unserem Verzeichnis:
      $upload

      Ein einziges Gericht reicht. Ich freue mich darauf.

      Freundliche Grüsse
      ein Gast

      P.S. Ideen und kostenlose Symbole für die Karte: https://w.test/tips

      --
      Im Auftrag eines Gastes über plant-plate.org gesendet. Keine weiteren Mails: $optout

      """.trimIndent(),
      mail.text,
    )
  }

  @Test
  fun theGermanAdminMailIsTheDraftVariantVerbatim() {
    val mail = text(GermanAdminTemplate)
    assertEquals("Ein pflanzliches Gericht auf Ihrer Karte?", mail.subject)
    assertEquals(
      """
      Guten Tag

      wir Gäste würden gern bei Ihnen essen, essen aber pflanzlich. Hätten Sie ein Gericht ohne tierische Produkte, das auf der Karte so gekennzeichnet ist?

      Falls ja (oder sobald es so weit ist), zeigen Sie es hier mit einem Link oder Foto der Karte. Dann empfehlen wir Sie in unserem Verzeichnis:
      $upload

      Ein einziges Gericht reicht. Wir freuen uns darauf.

      Freundliche Grüsse
      das Team von plant-plate.org

      P.S. Ideen und kostenlose Symbole für die Karte: https://w.test/tips

      --
      Über plant-plate.org gesendet. Keine weiteren Mails: $optout

      """.trimIndent(),
      mail.text,
    )
  }

  @Test
  fun theCountLineAppearsOnlyFromTwoRequestsAfterTheFirstParagraph() {
    for ((template, line) in listOf(GermanTemplate to "Ich bin nicht allein: %d Gäste haben schon gefragt.", EnglishTemplate to "I'm not alone: %d guests have already asked.")) {
      for (count in listOf(0L, 1L, 2L, 7L)) {
        val mail = text(template, count)
        val expected = line.format(count)
        for (body in listOf(mail.text, mail.html)) {
          assertFalse("{{" in body)
          assertEquals(count >= 2, expected in body, "${template.language} $count")
        }
        val paragraphs = mail.text.trimEnd().split("\n\n")
        if (count >= 2) assertEquals(expected, paragraphs[2], "right after the first paragraph") else assertEquals(7, paragraphs.size, "no empty paragraph")
        assertEquals(mail.html.split("<p>").size - 1, paragraphs.size, "the HTML part drops it too")
      }
    }
  }

  /** The guest voice never reaches a restaurant mail without a guest behind it (case-insensitive substrings). */
  @Test
  fun theAdminVariantNeverClaimsAGuest() {
    val banned = mapOf(
      "de" to listOf("ein gast", "eines gastes", "im auftrag", "ich würde", "ich bin nicht allein", "ich freue mich", "ich esse"),
      "en" to listOf("a guest", "on behalf of", "i would", "i'm not alone", "i am not alone", "i look forward", "i eat"),
    )
    for (template in listOf(GermanAdminTemplate, EnglishAdminTemplate)) {
      for (named in listOf(true, false)) {
        // Even a count would never be shown: the worker passes none for an admin mail.
        val mail = text(template, count = 5, named = named)
        for (body in listOf(mail.subject, mail.text, mail.html)) {
          for (phrase in banned.getValue(template.language)) assertFalse(phrase in body.lowercase(), "${template.language} named=$named: $phrase")
        }
        assertFalse("nicht allein" in mail.text || "not alone" in mail.text)
      }
    }
  }

  /** A nameless recipient's upload link would not work: no upload paragraph, no directory promise. */
  @Test
  fun aNamelessRecipientGetsNoUploadParagraph() {
    for (template in listOf(GermanTemplate, EnglishTemplate, GermanAdminTemplate, EnglishAdminTemplate)) {
      val mail = text(template, count = 3, named = false)
      for (body in listOf(mail.text, mail.html)) {
        for (phrase in listOf("/upload/", "verzeichnis", "directory")) assertFalse(phrase in body.lowercase(), "${template.language}: $phrase")
        assertFalse("{{" in body)
        assertTrue(optout in body, "the opt-out link stays")
      }
      val named = text(template, count = 3)
      assertTrue(upload in named.text && upload in named.html)
    }
  }

  /** None of the old text's promises or phrases survive, and the copy never says "vegan". */
  @Test
  fun noOldPromiseAndNoVegan() {
    for (template in listOf(GermanTemplate, EnglishTemplate, GermanAdminTemplate, EnglishAdminTemplate)) {
      val mail = text(template, count = 3)
      val all = (mail.subject + "\n" + mail.text + "\n" + mail.html).lowercase()
      for (phrase in listOf("vegan", "wir verkaufen nichts", "we are not selling", "bis sie über ihren link", "until you have replied", "höchstens", "at most", "pro tag", "a day")) {
        assertFalse(phrase in all, "${template.language}: $phrase")
      }
      // The photo is now real proof, so the mail may ask for it.
      assertTrue("foto" in all || "photo" in all)
    }
  }
}
