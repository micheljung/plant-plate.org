package com.plantplate.discovery

/**
 * The mail language detected for a found place: used as is when present (the request form carries it);
 * without one the visitor is asked.
 */
object MailLanguage {
  private val germanPostcode = Regex("""\d{5}""")

  /**
   * `de` on a German signal (a 5-digit postcode, `addr:country=DE`, or a search in DE), else the
   * scraped page's declared language if it is a supported one (`de*` or `en*`), else null: a page in
   * French or Italian is no signal, so the visitor chooses.
   */
  fun recommend(searched: Country?, place: OsmPlace, htmlLang: String?): String? = when {
    searched == Country.DE -> "de"
    place.postcode?.let { germanPostcode.matches(it) } == true -> "de"
    place.country.equals("DE", ignoreCase = true) -> "de"
    htmlLang != null -> htmlLang.trim().lowercase().take(2).takeIf { it == "de" || it == "en" }
    else -> null
  }
}
