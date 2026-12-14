package com.plantplate.outreach.template

import com.plantplate.outreach.template.Inline.LineBreak
import com.plantplate.outreach.template.Inline.Link
import com.plantplate.outreach.template.Inline.Text

/**
 * The one notify mail to a visitor who asked to hear when the restaurant is listed (authoritative
 * German). `{{Restaurantname}}` is plain text, sanitised and capped by the worker.
 */
val GermanNotifyTemplate = OutreachTemplate(
  language = "de",
  subject = "{{Restaurantname}} steht jetzt im Verzeichnis",
  paragraphs = listOf(
    Paragraph(Text("Hallo,")),
    Paragraph(
      Text(
        "du wolltest benachrichtigt werden: {{Restaurantname}} hat bestätigt, pflanzliche Gerichte " +
          "klar gekennzeichnet anzubieten, und steht jetzt in unserem öffentlichen Verzeichnis:",
      ),
    ),
    Paragraph(Link("{{Verzeichnis-URL}}", "→ {{Verzeichnis-URL}}", bold = true)),
    Paragraph(
      Text(
        "Danke für deine Anfrage! Mit dieser Nachricht löschen wir deine E-Mail-Adresse; wir " +
          "schreiben dir dazu nicht wieder.",
      ),
    ),
    Paragraph(
      Text("Herzliche Grüsse"),
      LineBreak,
      Text("{{Initiativenname}}"),
    ),
  ),
)

/** Faithful English translation of [GermanNotifyTemplate]. */
val EnglishNotifyTemplate = OutreachTemplate(
  language = "en",
  subject = "{{Restaurantname}} is now in the directory",
  paragraphs = listOf(
    Paragraph(Text("Hello,")),
    Paragraph(
      Text(
        "you asked to be notified: {{Restaurantname}} has confirmed that it offers clearly labelled " +
          "plant-based dishes and is now in our public directory:",
      ),
    ),
    Paragraph(Link("{{Verzeichnis-URL}}", "→ {{Verzeichnis-URL}}", bold = true)),
    Paragraph(
      Text(
        "Thank you for your request! With this message we delete your e-mail address; we will not " +
          "write to you about it again.",
      ),
    ),
    Paragraph(
      Text("Kind regards"),
      LineBreak,
      Text("{{Initiativenname}}"),
    ),
  ),
)
