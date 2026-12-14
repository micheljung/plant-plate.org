package com.plantplate.outreach.template

import com.plantplate.outreach.template.Inline.LineBreak
import com.plantplate.outreach.template.Inline.Link
import com.plantplate.outreach.template.Inline.Text

/**
 * The confirm mail to a visitor (authoritative German). It names no restaurant and sells nothing:
 * the link only confirms the visitor's own request; without a click nothing happens.
 */
val GermanConfirmTemplate = OutreachTemplate(
  language = "de",
  subject = "Bitte bestätige deine Anfrage",
  paragraphs = listOf(
    Paragraph(Text("Hallo,")),
    Paragraph(
      Text(
        "du hast über {{Initiativenname}} angefragt, dass wir ein Lokal in deinem Namen nach " +
          "pflanzlichen Gerichten fragen. Bitte bestätige deine Anfrage über diesen Link:",
      ),
    ),
    Paragraph(Link("{{Bestätigungs-URL}}", "→ {{Bestätigungs-URL}}", bold = true)),
    Paragraph(
      Text(
        "Der Link ist {{Gültigkeit}} Stunden gültig. Wenn du nichts angefragt hast, ignoriere diese " +
          "Mail einfach: Ohne Bestätigung geschieht nichts, und die Anfrage wird danach gelöscht.",
      ),
    ),
    Paragraph(
      Text("Herzliche Grüsse"),
      LineBreak,
      Text("{{Initiativenname}}"),
    ),
  ),
)

/** Faithful English translation of [GermanConfirmTemplate]. */
val EnglishConfirmTemplate = OutreachTemplate(
  language = "en",
  subject = "Please confirm your request",
  paragraphs = listOf(
    Paragraph(Text("Hello,")),
    Paragraph(
      Text(
        "you asked via {{Initiativenname}} that we ask a place to eat about plant-based dishes on " +
          "your behalf. Please confirm your request with this link:",
      ),
    ),
    Paragraph(Link("{{Bestätigungs-URL}}", "→ {{Bestätigungs-URL}}", bold = true)),
    Paragraph(
      Text(
        "The link is valid for {{Gültigkeit}} hours. If you did not ask for anything, simply ignore " +
          "this e-mail: without a confirmation nothing happens, and the request is deleted afterwards.",
      ),
    ),
    Paragraph(
      Text("Kind regards"),
      LineBreak,
      Text("{{Initiativenname}}"),
    ),
  ),
)
