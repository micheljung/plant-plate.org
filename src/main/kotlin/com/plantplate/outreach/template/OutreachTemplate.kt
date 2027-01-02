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

/**
 * One paragraph. [requiresUpload]: it carries the upload link, so [TemplateRenderer] drops it when the
 * values have no [Placeholder.UPLOAD_URL] (a nameless recipient, whose upload link would not work).
 */
data class Paragraph(val parts: List<Inline>, val requiresUpload: Boolean = false) {
  constructor(vararg parts: Inline, requiresUpload: Boolean = false) : this(parts.toList(), requiresUpload)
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

  /** Restaurant mail: the upload link; passed only for a named recipient (else its paragraph is dropped). */
  const val UPLOAD_URL = "Upload-URL"
  const val INITIATIVE_NAME = "Initiativenname"

  /** Restaurant mail: the opt-out link (`/optout/<token>`; a dead link under `MAIL_REDIRECT_TO`). */
  const val UNSUBSCRIBE_URL = "Abmelde-URL"

  /** Restaurant mail (guest variant): how many guests have asked ([RestaurantPhrases.countLine]); empty below 2. */
  const val COUNT_LINE = "Anzahl-Satz"

  /** Confirm mail: the visitor's confirmation link. */
  const val CONFIRM_URL = "Bestätigungs-URL"

  /** Confirm mail: how many hours the link stays valid (`CONFIRM_TTL_HOURS`). */
  const val CONFIRM_HOURS = "Gültigkeit"

  /** Notify mail only: the restaurant's name as plain text (the restaurant mail stays name-free). */
  const val RESTAURANT_NAME = "Restaurantname"

  /** Not used in template text: when present, [TemplateRenderer] appends a 1x1 image to the HTML part only. */
  const val PIXEL_URL = "Pixel-URL"
}

/** The code-provided phrase of the restaurant mail, per mail language (`de`, else English): the count line. */
object RestaurantPhrases {
  /**
   * The guest mail's count line ([Placeholder.COUNT_LINE]) for the restaurant's public request [count]
   * (which includes the mail's own guest): only from 2 on, else empty (the renderer then drops its paragraph).
   */
  fun countLine(language: String, count: Long): String = when {
    count < 2 -> ""
    language == "de" -> "Ich bin nicht allein: $count Gäste haben schon gefragt."
    else -> "I'm not alone: $count guests have already asked."
  }
}
