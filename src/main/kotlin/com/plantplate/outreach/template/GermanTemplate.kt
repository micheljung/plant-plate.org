package com.plantplate.outreach.template

import com.plantplate.outreach.template.Inline.LineBreak
import com.plantplate.outreach.template.Inline.Link
import com.plantplate.outreach.template.Inline.Text

/**
 * The authoritative German restaurant mail for a guest's request: a short note in the guest's voice
 * (disclosed in the footer), name-free. `{{Anzahl-Satz}}` is empty below two requests (its paragraph is
 * then dropped); the upload paragraph goes only to a named recipient.
 */
val GermanTemplate = OutreachTemplate(
  language = "de",
  subject = "Ein pflanzliches Gericht für meinen Besuch?",
  paragraphs = listOf(
    Paragraph(Text("Guten Tag")),
    Paragraph(
      Text(
        "ich würde gern bei Ihnen essen, esse aber pflanzlich. Hätten Sie ein Gericht ohne tierische Produkte, " +
          "das auf der Karte so gekennzeichnet ist?",
      ),
    ),
    Paragraph(Text("{{Anzahl-Satz}}")),
    Paragraph(
      Text(
        "Falls ja (oder sobald es so weit ist), zeigen Sie es hier mit einem Link oder Foto der Karte. " +
          "Dann empfehlen wir Sie in unserem Verzeichnis:",
      ),
      LineBreak,
      Link("{{Upload-URL}}", "{{Upload-URL}}"),
      requiresUpload = true,
    ),
    Paragraph(Text("Ein einziges Gericht reicht. Ich freue mich darauf.")),
    Paragraph(Text("Freundliche Grüsse"), LineBreak, Text("ein Gast")),
    Paragraph(Text("P.S. Ideen und kostenlose Symbole für die Karte: "), Link("{{Website-URL}}", "{{Website-URL}}")),
    Paragraph(
      Text("--"),
      LineBreak,
      Text("Im Auftrag eines Gastes über plant-plate.org gesendet. Keine weiteren Mails: "),
      Link("{{Abmelde-URL}}", "{{Abmelde-URL}}"),
    ),
  ),
)

/**
 * The German restaurant mail without a guest behind it (an admin approval, a nameless legacy request):
 * the guest structure in a "wir Gäste" voice, no count line, a footer without "im Auftrag eines Gastes".
 */
val GermanAdminTemplate = OutreachTemplate(
  language = "de",
  subject = "Ein pflanzliches Gericht auf Ihrer Karte?",
  paragraphs = listOf(
    Paragraph(Text("Guten Tag")),
    Paragraph(
      Text(
        "wir Gäste würden gern bei Ihnen essen, essen aber pflanzlich. Hätten Sie ein Gericht ohne tierische " +
          "Produkte, das auf der Karte so gekennzeichnet ist?",
      ),
    ),
    Paragraph(
      Text(
        "Falls ja (oder sobald es so weit ist), zeigen Sie es hier mit einem Link oder Foto der Karte. " +
          "Dann empfehlen wir Sie in unserem Verzeichnis:",
      ),
      LineBreak,
      Link("{{Upload-URL}}", "{{Upload-URL}}"),
      requiresUpload = true,
    ),
    Paragraph(Text("Ein einziges Gericht reicht. Wir freuen uns darauf.")),
    Paragraph(Text("Freundliche Grüsse"), LineBreak, Text("das Team von plant-plate.org")),
    Paragraph(Text("P.S. Ideen und kostenlose Symbole für die Karte: "), Link("{{Website-URL}}", "{{Website-URL}}")),
    Paragraph(
      Text("--"),
      LineBreak,
      Text("Über plant-plate.org gesendet. Keine weiteren Mails: "),
      Link("{{Abmelde-URL}}", "{{Abmelde-URL}}"),
    ),
  ),
)
