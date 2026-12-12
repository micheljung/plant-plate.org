package com.plantplate.discovery

/** The mail language recommended for a found place; the visitor may change it. */
object MailLanguage {
  private val germanPostcode = Regex("""\d{5}""")

  /**
   * `de` on a German signal (a 5-digit postcode, `addr:country=DE`, or a search in DE), else the
   * scraped page's declared language (`de*` is `de`, anything else `en`), else null (no signal).
   */
  fun recommend(searched: Country?, place: OsmPlace, htmlLang: String?): String? = when {
    searched == Country.DE -> "de"
    place.postcode?.let { germanPostcode.matches(it) } == true -> "de"
    place.country.equals("DE", ignoreCase = true) -> "de"
    htmlLang != null -> htmlLanguage(htmlLang)
    else -> null
  }
}
