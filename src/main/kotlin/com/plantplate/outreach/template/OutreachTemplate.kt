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

  /** Restaurant mail: the restaurant's public request count as a phrase ("3 Anfragen" / "3 requests"). */
  const val REQUEST_COUNT = "Anfragen"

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
 * The code-provided phrases of the restaurant mail, per mail language (`de`, else English): the request
 * count ([Placeholder.REQUEST_COUNT]), the reply note ([Placeholder.REPLY_NOTE]) and the daily limit
 * ([Placeholder.DAILY_LIMIT]).
 */
object RestaurantPhrases {
  /** "1 Anfrage" / "3 Anfragen"; at least 1 (the mail is itself sent for a request). */
  fun requestCount(language: String, count: Long): String {
    val n = count.coerceAtLeast(1)
    return if (language == "de") {
      if (n == 1L) "1 Anfrage" else "$n Anfragen"
    } else {
      if (n == 1L) "1 request" else "$n requests"
    }
  }

  /** Where a reply goes: to the guest when the mail carries their address as Reply-To, else only to us. */
  fun replyNote(language: String, toGuest: Boolean): String = when {
    language == "de" && toGuest -> "Wenn Sie auf diese Mail antworten, erreicht Ihre Antwort direkt den Gast, der gefragt hat."
    language == "de" -> "Der Gast hat seine Adresse nicht freigegeben; eine Antwort auf diese Mail erreicht nur uns."
    toGuest -> "If you reply to this e-mail, your answer goes directly to the guest who asked."
    else -> "The guest did not share their address; a reply to this e-mail reaches only us."
  }

  /** " (höchstens 10 pro Tag)" / " (at most 10 a day)"; empty for [cap] 0 (no per-restaurant cap). */
  fun dailyLimit(language: String, cap: Int): String = when {
    cap <= 0 -> ""
    language == "de" -> " (höchstens $cap pro Tag)"
    else -> " (at most $cap a day)"
  }
}
