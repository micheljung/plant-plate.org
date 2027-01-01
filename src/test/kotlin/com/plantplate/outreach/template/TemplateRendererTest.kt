package com.plantplate.outreach.template

import com.plantplate.i18n.Lang
import kotlinx.html.body
import kotlinx.html.html
import kotlinx.html.stream.createHTML
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TemplateRendererTest {
  private val values = mapOf(
    Placeholder.WEBSITE_URL to "https://plant-plate.test",
    Placeholder.DIRECTORY_URL to "https://plant-plate.test/verzeichnis",
    Placeholder.UPLOAD_URL to "https://plant-plate.test/upload/abc123",
    Placeholder.SENDER_NAME to "Anna <Muster> & Co",
    Placeholder.INITIATIVE_NAME to "Plant Plate",
    Placeholder.REASON to "A.",
    Placeholder.REPLY_NOTE to "R",
    Placeholder.DAILY_LIMIT to " (L)",
  )

  @Test
  fun rendersBothLanguagesWithoutTokens() {
    for (template in listOf(GermanTemplate, EnglishTemplate)) {
      val mail = TemplateRenderer.render(template, values)
      for (part in listOf(mail.subject, mail.text, mail.html)) assertFalse("{{" in part, template.language)
      assertTrue("https://plant-plate.test/upload/abc123" in mail.text)
      assertTrue("""href="https://plant-plate.test/upload/abc123"""" in mail.html)
      assertTrue("""href="https://plant-plate.test/verzeichnis"""" in mail.html)
    }
  }

  @Test
  fun germanSubjectAndGreeting() {
    val mail = TemplateRenderer.render(GermanTemplate, values)
    assertEquals("Eine Idee für Ihre Speisekarte", mail.subject)
    assertTrue(mail.text.startsWith("Guten Tag,\n\nwir sind"))
    assertTrue("Wenn Sie dort erscheinen möchten" in mail.text)
    assertTrue("<strong>Wir verkaufen nichts.</strong>" in mail.html)
  }

  @Test
  fun htmlEscapesValuesAndTextKeepsThem() {
    val mail = TemplateRenderer.render(GermanTemplate, values)
    assertTrue("Anna &lt;Muster&gt; &amp; Co" in mail.html)
    assertFalse("<Muster>" in mail.html)
    assertTrue("Anna <Muster> & Co\nim Namen der Initiative Plant Plate\nhttps://plant-plate.test" in mail.text)
  }

  @Test
  fun throwsWhenAValueIsMissing() {
    assertFailsWith<UnresolvedPlaceholderException> {
      TemplateRenderer.render(GermanTemplate, values - Placeholder.UPLOAD_URL)
    }
  }

  @Test
  fun throwsWhenAValueIntroducesAToken() {
    assertFailsWith<UnresolvedPlaceholderException> {
      TemplateRenderer.render(EnglishTemplate, values + (Placeholder.SENDER_NAME to "{{Evil}}"))
    }
  }

  @Test
  fun throwsOnUnknownTokenInSubject() {
    val template = GermanTemplate.copy(subject = "Hallo {{Restaurantname}}")
    assertFailsWith<UnresolvedPlaceholderException> { TemplateRenderer.render(template, values) }
  }

  @Test
  fun pixelUrlAddsOneImageToTheHtmlPartOnly() {
    val mail = TemplateRenderer.render(GermanTemplate, values + (Placeholder.PIXEL_URL to "https://plant-plate.test/o/abc.gif"))
    assertEquals(1, Regex("<img").findAll(mail.html).count())
    assertTrue("""<img alt="" src="https://plant-plate.test/o/abc.gif" width="1" height="1">""" in mail.html, mail.html)
    assertTrue(mail.html.indexOf("<img") > mail.html.lastIndexOf("</p>"), "pixel after the last paragraph")
    assertFalse("/o/" in mail.text)
    assertEquals(TemplateRenderer.render(GermanTemplate, values).text, mail.text)
  }

  @Test
  fun theRestaurantPhrasesReadCorrectlyWithAndWithoutTheDailyLimit() {
    for ((template, cap, expected) in listOf(
      Triple(GermanTemplate, 10, "erhalten Sie eine solche Nachricht (höchstens 10 pro Tag), bis Sie"),
      Triple(GermanTemplate, 0, "erhalten Sie eine solche Nachricht, bis Sie"),
      Triple(EnglishTemplate, 10, "for every further request (at most 10 a day) until you"),
      Triple(EnglishTemplate, 0, "for every further request until you"),
    )) {
      for (guestRequested in listOf(true, false)) {
        val phrases = values + mapOf(
          Placeholder.REASON to RestaurantPhrases.reason(template.language, guestRequested, 2),
          Placeholder.DAILY_LIMIT to RestaurantPhrases.dailyLimit(template.language, cap),
          Placeholder.REPLY_NOTE to RestaurantPhrases.replyNote(template.language, toGuest = false, guestRequested),
        )
        val text = TemplateRenderer.render(template, phrases).text.replace("\n", " ")
        assertTrue(expected in text, "${template.language} cap $cap guest $guestRequested: $text")
        assertTrue(RestaurantPhrases.reason(template.language, guestRequested, 2) in text)
        assertTrue(RestaurantPhrases.requestCount(template.language, 2) in text)
        assertTrue(RestaurantPhrases.replyNote(template.language, toGuest = false, guestRequested) in text)
      }
    }
  }

  @Test
  fun noPixelUrlMeansNoImage() {
    for (template in listOf(GermanTemplate, EnglishTemplate)) {
      assertFalse("<img" in TemplateRenderer.render(template, values).html, template.language)
    }
  }

  @Test
  fun previewShowsSampleValuesInLabelledBox() {
    val page = createHTML().html { body { preview(GermanTemplate, Lang.EN) } }
    assertTrue("<h2>Preview</h2>" in page && "Subject: " in page, "labels in the UI language")
    assertTrue("lang=\"de\"" in page, "the mail text keeps its own language")
    assertTrue("<h2>Vorschau</h2>" in createHTML().html { body { preview(GermanTemplate, Lang.DE) } })
    assertFalse("{{" in page, "no raw token")
    assertTrue("plant-plate.org/upload/" in page && "plant-plate.org/catalogue" in page)
    assertTrue("Eine Idee für Ihre Speisekarte" in page)
    assertFalse("href=\"{{" in page, "preview must not render dead token links")
  }
}
