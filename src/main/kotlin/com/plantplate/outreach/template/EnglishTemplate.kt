package com.plantplate.outreach.template

import com.plantplate.outreach.template.Inline.Bold
import com.plantplate.outreach.template.Inline.LineBreak
import com.plantplate.outreach.template.Inline.Link
import com.plantplate.outreach.template.Inline.Text

/**
 * Faithful English translation of [GermanTemplate]: same paragraphs, same part kinds, same links
 * and the same promises (nothing for sale, a single request, no follow-up).
 */
val EnglishTemplate = OutreachTemplate(
  language = "en",
  subject = "An idea for your menu",
  paragraphs = listOf(
    Paragraph(Text("Hello,")),
    Paragraph(
      Text(
        "We are a small group of volunteers and are writing to you for a simple reason: we " +
          "would like plant-based dishes to become a little more commonplace everywhere – and " +
          "restaurants like yours play the leading role in that.",
      ),
    ),
    Paragraph(
      Text("First, to avoid any misunderstanding: "),
      Bold("We are not selling anything."),
      Text(
        " There is no company, no product and no invoice behind this message – just a " +
          "volunteer project. We are writing to you because a guest asked about plant-based dishes " +
          "at your place through plant-plate.org – {{Anfragen}} so far. You will receive a message " +
          "like this for every further request{{Tageslimit}} until you have replied through your link " +
          "below; after that we will not write to you again. {{Antwort-Hinweis}}",
      ),
    ),
    Paragraph(
      Text("More and more guests are specifically looking for plant-based dishes – for very different reasons: "),
      Bold(
        "for the sake of the environment, because of a lactose or other intolerance to " +
          "animal products, for health reasons or simply out of curiosity.",
      ),
      Text(" This has long ceased to be a small fringe group."),
    ),
    Paragraph(
      Text("And it is often exactly this person who tips the balance: a group of four to six people is looking for a place to eat, and "),
      Bold("whoever largely avoids animal products has a say in where everyone goes."),
      Text(
        " If there is no suitable dish, the whole group moves on – a pity for a table that " +
          "really should have been yours.",
      ),
    ),
    Paragraph(
      Text("The good news: it takes no new kitchen and no second menu. Often all it takes is "),
      Bold("a single, well-made plant-based dish"),
      Text("."),
    ),
    Paragraph(
      Bold("One point is crucial:"),
      Text(" it is not enough to offer such a dish – it has to be "),
      Bold("clearly labelled"),
      Text(
        " on the menu. Without a clear marking it is overlooked by exactly the guests it is " +
          "meant for. Only visible labelling turns it into a reason to book a table with you.",
      ),
    ),
    Paragraph(
      Text("To make this effortless, we provide "),
      Bold("free, uniform symbols"),
      Text(
        " for labelling plant-based and vegetarian dishes – free to download and use. " +
          "Together with simple, low-risk ideas for a first step, you will find everything here:",
      ),
    ),
    Paragraph(Link("{{Website-URL}}", "→ {{Website-URL}}", bold = true)),
    Paragraph(Text("Free of charge, no sign-up required. Whether you adopt any of it is, of course, entirely up to you.")),
    Paragraph(
      Text("One more thing: we maintain a public directory of restaurants that "),
      Bold("clearly label"),
      Text(" their plant-based dishes – as a guide for guests who are specifically looking for them: "),
      Link("{{Verzeichnis-URL}}", "{{Verzeichnis-URL}}"),
      Text(
        ". If you would like to be listed there, simply confirm it via your personal link, which " +
          "is valid only for your restaurant – ideally with a link to your labelled menu or a short note:",
      ),
    ),
    Paragraph(Link("{{Upload-URL}}", "→ {{Upload-URL}}", bold = true)),
    Paragraph(
      Text("Kind regards"),
      LineBreak,
      Text("{{Absendername}}"),
      LineBreak,
      Text("on behalf of the {{Initiativenname}} initiative"),
      LineBreak,
      Link("{{Website-URL}}", "{{Website-URL}}"),
    ),
  ),
)
