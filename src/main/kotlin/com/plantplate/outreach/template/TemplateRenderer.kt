package com.plantplate.outreach.template

import com.plantplate.i18n.Lang
import kotlinx.html.FlowContent
import kotlinx.html.FlowOrPhrasingContent
import kotlinx.html.a
import kotlinx.html.body
import kotlinx.html.br
import kotlinx.html.div
import kotlinx.html.h2
import kotlinx.html.head
import kotlinx.html.html
import kotlinx.html.img
import kotlinx.html.meta
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.span
import kotlinx.html.stream.createHTML
import kotlinx.html.strong
import kotlinx.html.title

data class RenderedMail(val subject: String, val text: String, val html: String)

class UnresolvedPlaceholderException : IllegalStateException("unresolved {{…}} placeholder in rendered mail")

object TemplateRenderer {
  /**
   * Substitutes `{{name}}` with `values[name]` everywhere and renders subject, plain text and HTML
   * (escaped by kotlinx.html). A [Placeholder.PIXEL_URL] value adds a 1x1 image at the end of the
   * HTML body; the text part never carries it. Throws [UnresolvedPlaceholderException] if any `{{` remains.
   */
  fun render(template: OutreachTemplate, values: Map<String, String>): RenderedMail {
    fun sub(s: String) = values.entries.fold(s) { acc, (name, value) -> acc.replace("{{$name}}", value) }
    val subject = sub(template.subject)
    val paragraphs = template.paragraphs.map { p ->
      p.parts.map { part ->
        when (part) {
          is Inline.Text -> part.copy(text = sub(part.text))
          is Inline.Bold -> part.copy(text = sub(part.text))
          is Inline.Link -> part.copy(href = sub(part.href), text = sub(part.text))
          Inline.LineBreak -> part
        }
      }
    }
    val text = paragraphs.joinToString("\n\n") { parts ->
      parts.joinToString("") { part ->
        when (part) {
          is Inline.Text -> part.text
          is Inline.Bold -> part.text
          is Inline.Link -> if (part.href in part.text) part.text else "${part.text} (${part.href})"
          Inline.LineBreak -> "\n"
        }
      }
    } + "\n"
    val html = createHTML().html {
      head {
        meta(charset = "utf-8")
        title { +subject }
      }
      body {
        paragraphs.forEach { parts -> p { parts.forEach { inline(it, linkTargets = true) } } }
        values[Placeholder.PIXEL_URL]?.let { url ->
          img(src = url, alt = "") {
            width = "1"
            height = "1"
          }
        }
      }
    }
    if (listOf(subject, text, html).any { "{{" in it }) throw UnresolvedPlaceholderException()
    return RenderedMail(subject, text, html)
  }
}

/**
 * The landing-page preview: shows the template as a restaurant reads it, with fixed sample values
 * for every placeholder (never config values; the request count is an example) in a box whose labels
 * ("Preview", "Subject") are in the UI language [ui]; the mail text itself is marked with the
 * template's own `lang`. Links are rendered as plain text, not as dead anchors.
 */
fun FlowContent.preview(template: OutreachTemplate, ui: Lang) {
  val samples = previewSamples(template.language)
  fun sub(s: String) = samples.entries.fold(s) { acc, (name, value) -> acc.replace("{{$name}}", value) }
  section(classes = "mail-preview card card-body") {
    h2 { +ui.t(de = "Vorschau", en = "Preview") }
    p {
      strong { +ui.t(de = "Betreff: ", en = "Subject: ") }
      span {
        attributes["lang"] = template.language
        +sub(template.subject)
      }
    }
    div {
      attributes["lang"] = template.language
      template.paragraphs.forEach { paragraph ->
        p {
          paragraph.parts.forEach { part ->
            inline(
              when (part) {
                is Inline.Text -> part.copy(text = sub(part.text))
                is Inline.Bold -> part.copy(text = sub(part.text))
                is Inline.Link -> part.copy(href = sub(part.href), text = sub(part.text))
                Inline.LineBreak -> part
              },
              linkTargets = false,
            )
          }
        }
      }
    }
  }
}

private fun previewSamples(language: String): Map<String, String> {
  val de = language == "de"
  return mapOf(
    Placeholder.REASON to RestaurantPhrases.reason(language, guestRequested = true, count = 3),
    Placeholder.REPLY_NOTE to RestaurantPhrases.replyNote(language, toGuest = false),
    Placeholder.DAILY_LIMIT to RestaurantPhrases.dailyLimit(language, 10),
    Placeholder.WEBSITE_URL to "https://plant-plate.org/tips",
    Placeholder.DIRECTORY_URL to "https://plant-plate.org/catalogue",
    Placeholder.UPLOAD_URL to "https://plant-plate.org/upload/…",
    Placeholder.SENDER_NAME to if (de) "Jana Beispiel" else "Jane Example",
    Placeholder.INITIATIVE_NAME to "plant-plate.org",
  )
}

private fun FlowOrPhrasingContent.inline(part: Inline, linkTargets: Boolean) {
  when (part) {
    is Inline.Text -> +part.text
    is Inline.Bold -> strong { +part.text }
    is Inline.Link -> if (part.bold) strong { link(part, linkTargets) } else link(part, linkTargets)
    Inline.LineBreak -> br
  }
}

private fun FlowOrPhrasingContent.link(part: Inline.Link, linkTargets: Boolean) {
  if (linkTargets) a(href = part.href) { +part.text } else span(classes = "token") { +part.text }
}
