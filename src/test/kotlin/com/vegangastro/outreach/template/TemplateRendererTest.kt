package com.vegangastro.outreach.template

import com.vegangastro.i18n.Lang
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
    Placeholder.WEBSITE_URL to "https://vegan-gastro.test",
    Placeholder.DIRECTORY_URL to "https://vegan-gastro.test/verzeichnis",
    Placeholder.UPLOAD_URL to "https://vegan-gastro.test/upload/abc123",
    Placeholder.SENDER_NAME to "Anna <Muster> & Co",
    Placeholder.INITIATIVE_NAME to "Vegan Gastro",
  )

  @Test
  fun rendersBothLanguagesWithoutTokens() {
    for (template in listOf(GermanTemplate, EnglishTemplate)) {
      val mail = TemplateRenderer.render(template, values)
      for (part in listOf(mail.subject, mail.text, mail.html)) assertFalse("{{" in part, template.language)
      assertTrue("https://vegan-gastro.test/upload/abc123" in mail.text)
      assertTrue("""href="https://vegan-gastro.test/upload/abc123"""" in mail.html)
      assertTrue("""href="https://vegan-gastro.test/verzeichnis"""" in mail.html)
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
    assertTrue("Anna <Muster> & Co\nim Namen der Initiative Vegan Gastro\nhttps://vegan-gastro.test" in mail.text)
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
    val mail = TemplateRenderer.render(GermanTemplate, values + (Placeholder.PIXEL_URL to "https://vegan-gastro.test/o/abc.gif"))
    assertEquals(1, Regex("<img").findAll(mail.html).count())
    assertTrue("""<img alt="" src="https://vegan-gastro.test/o/abc.gif" width="1" height="1">""" in mail.html, mail.html)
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
  fun previewShowsRawTokensInLabelledBox() {
    val page = createHTML().html { body { preview(GermanTemplate, Lang.EN) } }
    assertTrue("<h2>Preview</h2>" in page && "Subject: " in page, "labels in the UI language")
    assertTrue("lang=\"de\"" in page, "the mail text keeps its own language")
    assertTrue("<h2>Vorschau</h2>" in createHTML().html { body { preview(GermanTemplate, Lang.DE) } })
    assertTrue("{{Upload-URL}}" in page)
    assertTrue("{{Website-URL}}" in page)
    assertTrue("Eine Idee für Ihre Speisekarte" in page)
    assertFalse("href=\"{{" in page, "preview must not render dead token links")
  }
}
