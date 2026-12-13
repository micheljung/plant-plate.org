package com.plantplate.plugins

import com.plantplate.i18n.Lang
import com.plantplate.i18n.UiLang
import io.ktor.server.application.*
import io.ktor.server.html.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.html.*

/**
 * `/tips/de` and `/tips/en`: the pages `{{Website-URL}}` links to when `WEBSITE_URL` is unset.
 * The English page carries the tips article; the German copy is supplied by the site owner and is
 * a marked placeholder until then.
 *
 * Each page has a fixed language, which also drives its shell: the switcher links to the other
 * tips page, and the brand and footer links carry the page's language on (`?lang=`).
 */
fun Application.configureTips() {
  routing {
    get("/tips") { call.respondRedirect("/tips/de") }
    get("/tips/de") { call.respondHtml { germanTipsPage() } }
    get("/tips/en") { call.respondHtml { englishTipsPage() } }
  }
}

private fun tipsUi(lang: Lang) = UiLang(lang, explicit = true) { "/tips/${it.code}" }

private fun HTML.germanTipsPage() = page("Ideen für eine pflanzliche Speisekarte", tipsUi(Lang.DE)) {
  div(classes = "vg-prose") { germanTips() }
}

private fun FlowContent.germanTips() {
  h1 { +"Ideen für eine pflanzliche Speisekarte" }
  p(classes = "vg-placeholder alert alert-warning") {
    strong { +"PLATZHALTER: " }
    +"Die endgültigen Tipps folgen."
  }
  ul(classes = "list-group mb-3") {
    li(classes = "list-group-item") { +"Ein bestehendes Gericht pflanzlich anbieten, zum Beispiel mit Hülsenfrüchten statt Fleisch." }
    li(classes = "list-group-item") { +"Pflanzliche Gerichte auf der Karte gut sichtbar kennzeichnen." }
    li(classes = "list-group-item") { +"Pflanzliche Milch für Kaffee bereithalten." }
  }
  p { otherTipsLink(Lang.EN, "English") }
}

private const val ENGLISH_TIPS_TITLE = "7 Essential Tips for Adding Plant-Based and Vegetarian Options to Your Menu"

/** The English article, ported as text from the earlier draft site (no fonts, images or links of its own). */
private fun HTML.englishTipsPage() = page(ENGLISH_TIPS_TITLE, tipsUi(Lang.EN)) {
  article(classes = "vg-prose mb-4") {
    h1(classes = "mb-4") { +ENGLISH_TIPS_TITLE }

    h2(classes = "h3 mt-4") { +"The Benefits of Adding Plant-Based Dishes to Your Menu" }
    p {
      +"It takes "
      strong { +"just one person" }
      +" seeking a plant-based meal in a family or group to "
      strong { +"influence the entire party's choice" }
      +(" of where to eat. With both plant-based eaters and everyone else fueling the demand for plant-based dishes, you can capture " +
        "these customers with even just a few plant-based menu items.")
    }
    p {
      +("Customers will perceive you as a more inclusive restaurant when you offer these options. You'll also appeal " +
        "to a broader market: plant-based eaters, vegetarians, flexitarians, as well as environmentally and health conscious consumers.")
    }
    p {
      +("And because the plant-based community is tight-knit and appreciative of restaurants that cater to them, they'll " +
        "likely tell their friends, which will lead to powerful, free word-of-mouth marketing for your restaurant.")
    }
    p {
      +("By clearly marking plant-based options on your menu, people won't have to take up your time asking questions, " +
        "and they don't have to go elsewhere.")
    }

    tip("#1: Make Sure Your Plant-Based Dishes Are Appealing") {
      p {
        +("Many restaurateurs say that they offer plant-based options. But upon arriving, customers find the options are " +
          "actually limited to a few bland side salads.")
      }
      p { +"Chances are, diners won't be rushing back for that, and restaurant owners can misinterpret the results as a lack of demand." }
      p {
        +("Take just a little more time to research and brainstorm what dishes you want to add to your menu. The options " +
          "at your disposal really are limitless – from plant-based macaroni and cheese and black bean veggie burgers, to plant-based " +
          "lentil soup and even delicious plant-based ice cream.")
      }
      p {
        +("A lack of variety is also a common mistake that many restaurateurs make. Include several types of dishes " +
          "across your starters, mains, and desserts.")
      }
    }
    tip("#2: Pick Menu Items to Fit Your Brand") {
      p {
        +("Any menu items you add need to match your brand and overall restaurant concept. Customers looking for plant-based " +
          "options will be looking for a similar, if not the same, experience as other diners. For example, if you run " +
          "a burger joint with unconventional combinations, it makes perfect sense to include a plant-based burger option with " +
          "similar toppings or creative twists as your meat options.")
      }
      p { +"To ensure the dishes you produce align with your brand, work closely with your chef while brainstorming." }
    }
    tip("#3: Update Your Online and Offline Menus") {
      p {
        +("Once you’ve chosen your menu items, don’t forget to update your menus – both online and offline – and your " +
          "menu management system with these new options. These updates ensure your customers actually know what’s on " +
          "the menu and that you capture the right sales data for your business.")
      }
    }
    tip("#4: Highlight Your New Menu Items") {
      p {
        +("While you’re updating your menu with the mouth-watering new additions, add a way to indicate which dishes " +
          "are plant-based. Whether you have plant-based dishes in their own section on the menu, or with a symbol next to them " +
          "indicating they’re plant-based, it will show your plant-based diners you’ve thought of them every step of the way!")
      }
    }
    tip("#5: Update Your Menu For Cross-Selling") {
      p {
        +("Have you noticed that certain items on a menu often work well together? And that grouping these items " +
          "together encourages diners to purchase these dishes?")
      }
      p { +"When adding your plant-based dishes to your menu, make sure you pair them with complementary dishes to boost profits." }
      p { +"For example, a Portobello burger pairs perfectly with a light earthy Pinot Noir." }
    }
    tip("#6: Train Your Staff") {
      p {
        +("Diners will likely have several questions about plant-based dishes, like what ingredients are used or protein " +
          "options available. Make sure you provide employees with proper menu training so they can answer these " +
          "questions without having to check with the kitchen.")
      }
      p {
        +("Some training ideas include having taste tests so that servers know exactly what the plant-based dishes taste " +
          "like, and even introducing quiz nights where you ask questions about the dishes and give employees rewards " +
          "for getting it right.")
      }
      p { +"This training will improve the servers’ menu knowledge, helping them cross and upsell." }
      p { +"And we all know what that means: an increase in the average restaurant check size at your restaurant." }
    }
    tip("#7: Spread the Word") {
      p {
        +("Finally, after putting in all the work – from selecting appealing items that match your brand to training " +
          "your employees – let your customers know about the changes.")
      }
      p { +"A great way to spread the word is through your restaurant’s social media. Release images of the new dishes on Instagram." }
    }
  }
  div(classes = "vg-prose") { p { otherTipsLink(Lang.DE, "Deutsch") } }
}

private fun FlowContent.tip(heading: String, body: FlowContent.() -> Unit) {
  section(classes = "mt-4") {
    h2(classes = "h4") { +heading }
    body()
  }
}

/** The link to the other tips page, labelled with that language's own name. */
private fun FlowContent.otherTipsLink(lang: Lang, name: String) {
  a(href = "/tips/${lang.code}", classes = "btn btn-outline-secondary btn-sm") {
    attributes["hreflang"] = lang.code
    attributes["lang"] = lang.code
    +name
  }
}
