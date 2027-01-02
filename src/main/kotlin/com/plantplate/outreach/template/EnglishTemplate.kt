package com.plantplate.outreach.template

import com.plantplate.outreach.template.Inline.LineBreak
import com.plantplate.outreach.template.Inline.Link
import com.plantplate.outreach.template.Inline.Text

/** Faithful English translation of [GermanTemplate]: same paragraphs, same part kinds, same links. */
val EnglishTemplate = OutreachTemplate(
  language = "en",
  subject = "A plant-based dish for my visit?",
  paragraphs = listOf(
    Paragraph(Text("Hello")),
    Paragraph(
      Text(
        "I would like to eat at your place, but I eat plant-based. Would you have a dish without animal products " +
          "that is labelled as such on the menu?",
      ),
    ),
    Paragraph(Text("{{Anzahl-Satz}}")),
    Paragraph(
      Text(
        "If so (or as soon as that is the case), show it here with a link or a photo of the menu. " +
          "Then we will recommend you in our directory:",
      ),
      LineBreak,
      Link("{{Upload-URL}}", "{{Upload-URL}}"),
      requiresUpload = true,
    ),
    Paragraph(Text("A single dish is enough. I look forward to it.")),
    Paragraph(Text("Kind regards"), LineBreak, Text("a guest")),
    Paragraph(Text("P.S. Ideas and free symbols for the menu: "), Link("{{Website-URL}}", "{{Website-URL}}")),
    Paragraph(
      Text("--"),
      LineBreak,
      Text("Sent through plant-plate.org on behalf of a guest. No further e-mails: "),
      Link("{{Abmelde-URL}}", "{{Abmelde-URL}}"),
    ),
  ),
)

/** Faithful English translation of [GermanAdminTemplate]: same paragraphs, same part kinds, same links. */
val EnglishAdminTemplate = OutreachTemplate(
  language = "en",
  subject = "A plant-based dish on your menu?",
  paragraphs = listOf(
    Paragraph(Text("Hello")),
    Paragraph(
      Text(
        "We guests would like to eat at your place, but we eat plant-based. Would you have a dish without animal " +
          "products that is labelled as such on the menu?",
      ),
    ),
    Paragraph(
      Text(
        "If so (or as soon as that is the case), show it here with a link or a photo of the menu. " +
          "Then we will recommend you in our directory:",
      ),
      LineBreak,
      Link("{{Upload-URL}}", "{{Upload-URL}}"),
      requiresUpload = true,
    ),
    Paragraph(Text("A single dish is enough. We look forward to it.")),
    Paragraph(Text("Kind regards"), LineBreak, Text("the plant-plate.org team")),
    Paragraph(Text("P.S. Ideas and free symbols for the menu: "), Link("{{Website-URL}}", "{{Website-URL}}")),
    Paragraph(
      Text("--"),
      LineBreak,
      Text("Sent through plant-plate.org. No further e-mails: "),
      Link("{{Abmelde-URL}}", "{{Abmelde-URL}}"),
    ),
  ),
)
