package com.plantplate.plugins

import com.plantplate.i18n.UiLang
import kotlinx.html.*

/**
 * The request basket on the landing page: hidden until `suggest.js` finds places in the browser's
 * localStorage. The script fills the list and posts one `lookup` id per place to `/request`; every
 * visible string is rendered here (`data-vg-msg-*`).
 */
internal fun FlowContent.requestBasket(ui: UiLang) {
  div(classes = "vg-basket") {
    id = "vg-basket"
    hidden = true
    attributes["data-vg-max"] = BASKET_MAX.toString()
    attributes["data-vg-msg-added"] = ui.t(de = "Auf deiner Liste ({n} von $BASKET_MAX).", en = "On your list ({n} of $BASKET_MAX).")
    attributes["data-vg-msg-full"] = ui.t(
      de = "Deine Liste ist voll ($BASKET_MAX Betriebe). Sende sie zuerst oder entferne einen Eintrag.",
      en = "Your list is full ($BASKET_MAX places). Send it first or remove an entry.",
    )
    attributes["data-vg-msg-remove"] = ui.t(de = "Entfernen", en = "Remove")
    attributes["data-vg-msg-sending"] = ui.t(de = "Wird gesendet …", en = "Sending …")
    attributes["data-vg-msg-failed"] = ui.t(
      de = "Das Senden ist fehlgeschlagen. Deine Liste bleibt erhalten, bitte versuche es erneut.",
      en = "Sending failed. Your list is kept, please try again.",
    )
    attributes["data-vg-msg-stale"] = ui.t(
      de = "Diesen Eintrag konnten wir nicht erneuern: {name}. Entferne ihn oder versuche es später erneut.",
      en = "We could not refresh this entry: {name}. Remove it or try again later.",
    )
    attributes["data-vg-msg-language"] = ui.t(
      de = "Bitte wähle die Sprache, um die Liste zu senden.",
      en = "Please choose a language to send the list.",
    )
    div(classes = "container") {
      div(classes = "vg-narrow") {
        div(classes = "vg-form card card-body p-4") {
          attributes["data-vg-basket-card"] = ""
          h2(classes = "h4 mb-3") {
            attributes["tabindex"] = "-1"
            +ui.t(de = "Deine Liste", en = "Your list")
          }
          ul(classes = "vg-basket-items") {}
          button(type = ButtonType.button, classes = "btn btn-link p-0 align-self-start mb-3") {
            attributes["data-vg-basket-empty"] = ""
            +ui.t(de = "Liste leeren", en = "Empty list")
          }
          p(classes = "small text-body-secondary") {
            +ui.t(
              de = "Die Liste wird nur in deinem Browser gespeichert, bis du sie sendest oder leerst. ",
              en = "The list is kept in your browser only, until you send or empty it. ",
            )
            a(href = ui.href("/privacy")) { +ui.t(de = "Datenschutz", en = "Privacy") }
          }
          basketForm(ui)
          p(classes = "fw-semibold mb-0") {
            attributes["data-vg-basket-status"] = ""
            attributes["role"] = "status"
          }
        }
        div(classes = "vg-form card card-body p-4 vg-pick-step") {
          attributes["data-vg-basket-result"] = ""
          hidden = true
        }
      }
    }
  }
}

private fun FlowContent.basketForm(ui: UiLang) {
  form(action = ui.href("/request"), method = FormMethod.post, encType = FormEncType.applicationXWwwFormUrlEncoded) {
    div(classes = "mb-3") {
      label(classes = "form-label") {
        htmlFor = "vg-basket-email"
        +ui.t(de = "Deine E-Mail-Adresse", en = "Your e-mail address")
      }
      // The script sets type and name: the landing page itself carries no e-mail or language field.
      input(classes = "form-control") {
        id = "vg-basket-email"
        required = true
        maxLength = "254"
        autoComplete = "email"
        attributes["aria-describedby"] = "vg-basket-email-help"
      }
      div(classes = "form-text") {
        id = "vg-basket-email-help"
        +ui.t(
          de = "Du erhältst einen einzigen Bestätigungslink für die ganze Liste. Erst deine Bestätigung zählt; vorher schreiben wir keinem Betrieb.",
          en = "You get one confirmation link for the whole list. Only your confirmation counts; until then we don't write to any business.",
        )
      }
    }
    consent(
      "reply",
      ui.t(
        de = "Die Betriebe dürfen mir direkt antworten: Meine Adresse steht als Antwortadresse in ihrer Nachricht.",
        en = "The businesses may reply to me directly: my address is the reply-to address of their message.",
      ),
      inputId = "vg-basket-reply",
    )
    consent(
      "notify",
      ui.t(
        de = "Benachrichtige mich je Betrieb einmal, sobald er im Verzeichnis steht.",
        en = "Notify me once per business when it is in the directory.",
      ),
      inputId = "vg-basket-notify",
    )
    div {
      attributes["data-vg-basket-send"] = ""
      button(type = ButtonType.submit, classes = "btn btn-primary btn-lg w-100 mb-3") {
        +ui.t(de = "Bestätigungslink senden", en = "Send the confirmation link")
      }
    }
    div {
      attributes["data-vg-basket-languages"] = ""
      hidden = true
      p(classes = "mb-2") {
        +ui.t(
          de = "Bei mindestens einem Betrieb konnten wir die Sprache nicht sicher erkennen. In welcher Sprache sollen wir dort schreiben?",
          en = "For at least one place we could not reliably tell the language. Which language should we write in there?",
        )
      }
      div(classes = "d-flex flex-wrap gap-2 mb-3") {
        for (code in requestLanguages.sortedBy { it != ui.lang.code }) {
          button(type = ButtonType.submit, classes = "btn btn-primary btn-lg flex-fill") {
            value = code
            attributes["lang"] = code
            +endonym(code)
          }
        }
      }
    }
  }
}
