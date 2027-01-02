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
    Placeholder.WEBSITE_URL to "https://plant-plate.test/tips?a=1&b=<2>",
    Placeholder.UPLOAD_URL to "https://plant-plate.test/upload/abc123",
    Placeholder.UNSUBSCRIBE_URL to "https://plant-plate.test/optout/abc123",
    Placeholder.COUNT_LINE to "",
  )

  @Test
  fun rendersEveryVariantWithoutTokens() {
    for (template in listOf(GermanTemplate, EnglishTemplate, GermanAdminTemplate, EnglishAdminTemplate)) {
      val mail = TemplateRenderer.render(template, values)
      for (part in listOf(mail.subject, mail.text, mail.html)) assertFalse("{{" in part, template.language)
      assertTrue("https://plant-plate.test/upload/abc123" in mail.text)
      assertTrue("""href="https://plant-plate.test/upload/abc123"""" in mail.html)
      assertTrue("""href="https://plant-plate.test/optout/abc123"""" in mail.html)
    }
  }

  @Test
  fun germanSubjectAndGreeting() {
    val mail = TemplateRenderer.render(GermanTemplate, values)
    assertEquals("Ein pflanzliches Gericht für meinen Besuch?", mail.subject)
    assertTrue(mail.text.startsWith("Guten Tag\n\nich würde gern"))
    assertTrue("<p>Freundliche Grüsse<br>ein Gast</p>" in mail.html, mail.html)
  }

  @Test
  fun htmlEscapesValuesAndTextKeepsThem() {
    val mail = TemplateRenderer.render(GermanTemplate, values)
    assertTrue("https://plant-plate.test/tips?a=1&amp;b=&lt;2&gt;" in mail.html)
    assertFalse("<2>" in mail.html)
    assertTrue("für die Karte: https://plant-plate.test/tips?a=1&b=<2>" in mail.text)
  }

  @Test
  fun throwsWhenAValueIsMissing() {
    assertFailsWith<UnresolvedPlaceholderException> {
      TemplateRenderer.render(GermanTemplate, values - Placeholder.UNSUBSCRIBE_URL)
    }
    assertFailsWith<UnresolvedPlaceholderException> {
      TemplateRenderer.render(GermanTemplate, values - Placeholder.COUNT_LINE)
    }
  }

  @Test
  fun throwsWhenAValueIntroducesAToken() {
    assertFailsWith<UnresolvedPlaceholderException> {
      TemplateRenderer.render(EnglishTemplate, values + (Placeholder.COUNT_LINE to "{{Evil}}"))
    }
  }

  @Test
  fun throwsOnUnknownTokenInSubject() {
    val template = GermanTemplate.copy(subject = "Hallo {{Restaurantname}}")
    assertFailsWith<UnresolvedPlaceholderException> { TemplateRenderer.render(template, values) }
  }

  /** Without an upload link the upload paragraph is left out (in both parts), not rendered with a raw token. */
  @Test
  fun theUploadParagraphIsDroppedWithoutAnUploadLink() {
    for (template in listOf(GermanTemplate, GermanAdminTemplate)) {
      val full = TemplateRenderer.render(template, values)
      val nameless = TemplateRenderer.render(template, values - Placeholder.UPLOAD_URL)
      assertEquals(full.text.split("\n\n").size - 1, nameless.text.split("\n\n").size)
      assertFalse("Falls ja" in nameless.text || "Falls ja" in nameless.html)
      assertTrue("Ein einziges Gericht reicht." in nameless.text)
    }
  }

  @Test
  fun aBlankParagraphIsDropped() {
    val empty = TemplateRenderer.render(GermanTemplate, values)
    val counted = TemplateRenderer.render(GermanTemplate, values + (Placeholder.COUNT_LINE to "Ich bin nicht allein: 2 Gäste haben schon gefragt."))
    assertEquals(empty.text.split("\n\n").size + 1, counted.text.split("\n\n").size)
    assertFalse("<p></p>" in empty.html || "<p> </p>" in empty.html)
    assertFalse("\n\n\n" in empty.text)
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
    assertTrue("plant-plate.org/upload/" in page && "plant-plate.org/optout/" in page)
    assertTrue("Ein pflanzliches Gericht für meinen Besuch?" in page)
    assertTrue("Ich bin nicht allein: 3 Gäste haben schon gefragt." in page, "the sample count is 3")
    assertTrue("I&#39;m not alone: 3 guests have already asked." in createHTML().html { body { preview(EnglishTemplate, Lang.EN) } } ||
      "I'm not alone: 3 guests have already asked." in createHTML().html { body { preview(EnglishTemplate, Lang.EN) } })
    assertFalse("href=\"{{" in page, "preview must not render dead token links")
  }
}
