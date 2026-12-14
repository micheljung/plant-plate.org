package com.plantplate.outreach.template

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The mail asks the business to confirm through its personal link, ideally with a menu link or a
 * short note: the upload page takes no files, so neither language may promise a photo upload.
 */
class TemplateCopyTest {
  private val values = mapOf(
    Placeholder.WEBSITE_URL to "https://w.test",
    Placeholder.DIRECTORY_URL to "https://d.test/catalogue",
    Placeholder.UPLOAD_URL to "https://u.test/t",
    Placeholder.SENDER_NAME to "S",
    Placeholder.INITIATIVE_NAME to "I",
    Placeholder.REQUEST_COUNT to "3 Anfragen",
    Placeholder.REPLY_NOTE to "R",
    Placeholder.DAILY_LIMIT to " (L)",
  )

  @Test
  fun noLanguagePromisesAPhotoUpload() {
    for (template in listOf(GermanTemplate, EnglishTemplate)) {
      val mail = TemplateRenderer.render(template, values)
      for ((part, body) in listOf("text" to mail.text, "html" to mail.html)) {
        for (word in listOf("Foto", "photo", "hochladen", "upload a")) {
          assertFalse(body.contains(word, ignoreCase = true), "${template.language} $part contains '$word'")
        }
      }
    }
  }

  @Test
  fun bothAskForConfirmationWithAMenuLinkOrNote() {
    val de = TemplateRenderer.render(GermanTemplate, values).text
    for (phrase in listOf("bestätigen Sie es einfach über Ihren persönlichen", "Link zu Ihrer gekennzeichneten", "kurzen Notiz")) {
      assertTrue(phrase in de.replace("\n", " "), "de lacks '$phrase'")
    }
    val en = TemplateRenderer.render(EnglishTemplate, values).text
    for (phrase in listOf("simply confirm it via your personal link", "link to your labelled menu", "short note")) {
      assertTrue(phrase in en.replace("\n", " "), "en lacks '$phrase'")
    }
  }
}
