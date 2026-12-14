package com.plantplate.outreach.template

/**
 * An outreach e-mail as data, so one source feeds the text part, the HTML part and the landing
 * page preview. Strings may contain `{{Token}}` placeholders (see [Placeholder]).
 */
data class OutreachTemplate(
  val language: String,
  val subject: String,
  val paragraphs: List<Paragraph>,
)

data class Paragraph(val parts: List<Inline>) {
  constructor(vararg parts: Inline) : this(parts.toList())
}

sealed interface Inline {
  data class Text(val text: String) : Inline
  data class Bold(val text: String) : Inline
  data class Link(val href: String, val text: String, val bold: Boolean = false) : Inline
  data object LineBreak : Inline
}

/** Placeholder names, written as `{{name}}` in templates; values are substituted at send time. */
object Placeholder {
  const val WEBSITE_URL = "Website-URL"
  const val DIRECTORY_URL = "Verzeichnis-URL"
  const val UPLOAD_URL = "Upload-URL"
  const val SENDER_NAME = "Absendername"
  const val INITIATIVE_NAME = "Initiativenname"

  /**
   * Restaurant mail: why we write, as a sentence ([RestaurantPhrases.reason]): a guest's request with the
   * public request count, or (admin and nameless legacy rows) our own initiative.
   */
  const val REASON = "Anlass"

  /** Restaurant mail: where a reply goes (the guest with consent (a), else only us). */
  const val REPLY_NOTE = "Antwort-Hinweis"

  /** Restaurant mail: the per-restaurant daily limit as a phrase, empty with `RESTAURANT_DAILY_CAP=0`. */
  const val DAILY_LIMIT = "Tageslimit"

  /** Confirm mail: the visitor's confirmation link. */
  const val CONFIRM_URL = "Bestätigungs-URL"

  /** Confirm mail: how many hours the link stays valid (`CONFIRM_TTL_HOURS`). */
  const val CONFIRM_HOURS = "Gültigkeit"

  /** Notify mail only: the restaurant's name as plain text (the restaurant mail stays name-free). */
  const val RESTAURANT_NAME = "Restaurantname"

  /** Not used in template text: when present, [TemplateRenderer] appends a 1x1 image to the HTML part only. */
  const val PIXEL_URL = "Pixel-URL"
}

/**
 * The code-provided phrases of the restaurant mail, per mail language (`de`, else English): the reason
 * ([Placeholder.REASON]), the reply note ([Placeholder.REPLY_NOTE]) and the daily limit
 * ([Placeholder.DAILY_LIMIT]).
 */
object RestaurantPhrases {
  /** "1 Anfrage" / "3 Anfragen", "1 request" / "3 requests". */
  fun requestCount(language: String, count: Long): String = if (language == "de") {
    if (count == 1L) "1 Anfrage" else "$count Anfragen"
  } else {
    if (count == 1L) "1 request" else "$count requests"
  }

  /**
   * Why we write. [guestRequested] (the mail's own request is a visitor's): a guest asked, with the
   * public request [count], at least 1 (the mail is itself sent for that request). Otherwise (admin
   * approval, nameless legacy row): our own initiative, plus the visitor request count only when above 0.
   */
  fun reason(language: String, guestRequested: Boolean, count: Long): String = when {
    guestRequested && language == "de" ->
      "Wir schreiben Ihnen, weil ein Gast über plant-plate.org nach pflanzlichen Gerichten bei Ihnen " +
        "gefragt hat – inzwischen ${requestCount(language, count.coerceAtLeast(1))}."
    guestRequested ->
      "We are writing to you because a guest asked about plant-based dishes at your place through " +
        "plant-plate.org – ${requestCount(language, count.coerceAtLeast(1))} so far."
    language == "de" -> "Wir schreiben Ihnen aus eigener Initiative." + if (count > 0) {
      " Über plant-plate.org wurde inzwischen auch nach pflanzlichen Gerichten bei Ihnen gefragt: " +
        "${requestCount(language, count)}."
    } else {
      ""
    }
    else -> "We are writing to you on our own initiative." + if (count > 0) {
      " Plant-based dishes at your place have also been asked about through plant-plate.org: " +
        "${requestCount(language, count)} so far."
    } else {
      ""
    }
  }

  /**
   * Where a reply goes: to the guest when the mail carries their address as Reply-To ([toGuest]), else
   * only to us; [guestRequested] false (no guest behind this mail) says so without mentioning a guest.
   */
  fun replyNote(language: String, toGuest: Boolean, guestRequested: Boolean = true): String = when {
    language == "de" && toGuest -> "Wenn Sie auf diese Mail antworten, erreicht Ihre Antwort direkt den Gast, der gefragt hat."
    language == "de" && guestRequested -> "Der Gast hat seine Adresse nicht freigegeben; eine Antwort auf diese Mail erreicht nur uns."
    language == "de" -> "Eine Antwort auf diese Mail erreicht nur uns."
    toGuest -> "If you reply to this e-mail, your answer goes directly to the guest who asked."
    guestRequested -> "The guest did not share their address; a reply to this e-mail reaches only us."
    else -> "A reply to this e-mail reaches only us."
  }

  /** " (höchstens 10 pro Tag)" / " (at most 10 a day)"; empty for [cap] 0 (no per-restaurant cap). */
  fun dailyLimit(language: String, cap: Int): String = when {
    cap <= 0 -> ""
    language == "de" -> " (höchstens $cap pro Tag)"
    else -> " (at most $cap a day)"
  }
}
