package com.plantplate.discovery

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Which candidates look safe to approve in bulk, and which mail language they get. */
object ReviewHeuristic {
  /**
   * Deliberately not [LocationMatcher.GENERIC]: that list picks among a site's own addresses (rule (c));
   * this one only flags an already chosen address for bulk approval, a narrower set plus `restaurant`.
   */
  private val safeLocalParts = setOf("info", "kontakt", "restaurant")

  /**
   * The address is on the website's own domain and has a generic local part. A foreign hint (see
   * [DiscoveryWorker.foreignHint]) is never on the own domain, so it never looks safe.
   */
  fun looksSafe(address: String?, website: String?): Boolean {
    if (address == null) return false
    val host = website?.toHttpUrlOrNull()?.host?.removePrefix("www.") ?: return false
    return address.substringAfter('@') == host && address.substringBefore('@') in safeLocalParts
  }

  /** German for a declared `de*` page, English for any other declared language, else the country's default. */
  fun language(htmlLang: String?, country: Country): String =
    if (htmlLang == null) country.defaultLanguage else htmlLanguage(htmlLang)
}

/** `de` for a declared `de*` page, `en` for any other declared language. */
internal fun htmlLanguage(htmlLang: String): String = if (htmlLang.lowercase().startsWith("de")) "de" else "en"
