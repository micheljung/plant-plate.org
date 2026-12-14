package com.plantplate.outreach.template

import com.plantplate.outreach.template.Inline.Bold
import com.plantplate.outreach.template.Inline.LineBreak
import com.plantplate.outreach.template.Inline.Link
import com.plantplate.outreach.template.Inline.Text

/** The authoritative German outreach e-mail (name-free copy, plan D1). */
val GermanTemplate = OutreachTemplate(
  language = "de",
  subject = "Eine Idee für Ihre Speisekarte",
  paragraphs = listOf(
    Paragraph(Text("Guten Tag,")),
    Paragraph(
      Text(
        "wir sind eine kleine Gruppe von Freiwilligen und schreiben Ihnen aus einem " +
          "einfachen Grund: Wir möchten, dass pflanzliche Gerichte überall ein Stück " +
          "selbstverständlicher werden – und Gastronomien wie Ihre spielen dabei die Hauptrolle.",
      ),
    ),
    Paragraph(
      Text("Vorab, damit es keine Missverständnisse gibt: "),
      Bold("Wir verkaufen nichts."),
      Text(
        " Hinter dieser Nachricht steht kein Unternehmen, kein Produkt und keine Rechnung – " +
          "nur ein ehrenamtliches Projekt. Wir schreiben Ihnen, weil ein Gast über plant-plate.org " +
          "nach pflanzlichen Gerichten bei Ihnen gefragt hat – inzwischen {{Anfragen}}. Für jede " +
          "weitere Anfrage erhalten Sie eine solche Nachricht{{Tageslimit}}, bis Sie über Ihren Link " +
          "unten geantwortet haben; danach schreiben wir Ihnen nicht mehr. {{Antwort-Hinweis}}",
      ),
    ),
    Paragraph(
      Text("Immer mehr Gäste suchen gezielt nach pflanzlichen Gerichten – aus ganz unterschiedlichen Gründen: "),
      Bold(
        "der Umwelt zuliebe, wegen einer Laktose- oder anderen Unverträglichkeit " +
          "gegenüber tierischen Produkten, aus gesundheitlichen Überlegungen oder einfach " +
          "aus Neugier.",
      ),
      Text(" Das ist längst keine kleine Randgruppe mehr."),
    ),
    Paragraph(
      Text("Und oft gibt genau diese Person den Ausschlag: Eine Gruppe von vier bis sechs Personen sucht ein Lokal, und "),
      Bold("wer weitgehend auf tierische Produkte verzichtet, entscheidet mit, wohin alle gehen."),
      Text(
        " Fehlt ein passendes Gericht, zieht die ganze Runde weiter – schade um einen Tisch, " +
          "der eigentlich zu Ihnen gehört hätte.",
      ),
    ),
    Paragraph(
      Text("Das Schöne daran: Es braucht keine neue Küche und keine zweite Speisekarte. Oft genügt "),
      Bold("ein einziges, gut gemachtes pflanzliches Gericht"),
      Text("."),
    ),
    Paragraph(
      Bold("Ein Punkt ist dabei entscheidend:"),
      Text(" Es reicht nicht, ein solches Gericht anzubieten – es muss auf der Karte "),
      Bold("klar gekennzeichnet"),
      Text(
        " sein. Ohne deutliche Markierung wird es von genau den Gästen übersehen, für die es " +
          "gedacht ist. Erst die sichtbare Kennzeichnung macht daraus einen Grund, bei Ihnen zu " +
          "reservieren.",
      ),
    ),
    Paragraph(
      Text("Damit das mühelos gelingt, stellen wir Ihnen "),
      Bold("kostenlose, einheitliche Symbole"),
      Text(
        " zum Kennzeichnen pflanzlicher und vegetarischer Gerichte bereit – frei zum " +
          "Herunterladen und Verwenden. Zusammen mit einfachen, risikoarmen Ideen für den " +
          "ersten Schritt finden Sie alles hier:",
      ),
    ),
    Paragraph(Link("{{Website-URL}}", "→ {{Website-URL}}", bold = true)),
    Paragraph(Text("Kostenlos, ohne Anmeldung. Ob Sie etwas davon übernehmen, entscheiden natürlich ganz allein Sie.")),
    Paragraph(
      Text("Und noch etwas: Wir führen ein öffentliches Verzeichnis von Restaurants, die pflanzliche Gerichte "),
      Bold("klar gekennzeichnet"),
      Text(" anbieten – als Orientierung für Gäste, die gezielt danach suchen: "),
      Link("{{Verzeichnis-URL}}", "{{Verzeichnis-URL}}"),
      Text(
        ". Wenn Sie dort erscheinen möchten, bestätigen Sie es einfach über Ihren persönlichen " +
          "Link, der nur für Ihr Haus gültig ist – gern mit einem Link zu Ihrer gekennzeichneten " +
          "Speisekarte oder einer kurzen Notiz:",
      ),
    ),
    Paragraph(Link("{{Upload-URL}}", "→ {{Upload-URL}}", bold = true)),
    Paragraph(
      Text("Herzliche Grüsse"),
      LineBreak,
      Text("{{Absendername}}"),
      LineBreak,
      Text("im Namen der Initiative {{Initiativenname}}"),
      LineBreak,
      Link("{{Website-URL}}", "{{Website-URL}}"),
    ),
  ),
)
