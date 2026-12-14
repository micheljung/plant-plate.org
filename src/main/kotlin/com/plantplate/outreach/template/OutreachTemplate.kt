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

  /** Confirm mail: the visitor's confirmation link. */
  const val CONFIRM_URL = "Bestätigungs-URL"

  /** Confirm mail: how many hours the link stays valid (`CONFIRM_TTL_HOURS`). */
  const val CONFIRM_HOURS = "Gültigkeit"

  /** Notify mail only: the restaurant's name as plain text (the restaurant mail stays name-free). */
  const val RESTAURANT_NAME = "Restaurantname"

  /** Not used in template text: when present, [TemplateRenderer] appends a 1x1 image to the HTML part only. */
  const val PIXEL_URL = "Pixel-URL"
}
