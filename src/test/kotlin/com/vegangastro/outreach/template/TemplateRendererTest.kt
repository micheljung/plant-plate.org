package com.vegangastro.outreach.template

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
  fun previewShowsRawTokensInLabelledBox() {
    val page = createHTML().html { body { preview(GermanTemplate) } }
    assertTrue("Vorschau / Preview" in page)
    assertTrue("{{Upload-URL}}" in page)
    assertTrue("{{Website-URL}}" in page)
    assertTrue("Eine Idee für Ihre Speisekarte" in page)
    assertFalse("href=\"{{" in page, "preview must not render dead token links")
  }
}
