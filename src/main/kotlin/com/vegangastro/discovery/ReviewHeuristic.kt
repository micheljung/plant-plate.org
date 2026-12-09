package com.vegangastro.discovery

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Which candidates look safe to approve in bulk, and which mail language they get. */
object ReviewHeuristic {
  private val safeLocalParts = setOf("info", "kontakt", "restaurant")

  /** The address is on the website's own domain and has a generic local part. */
  fun looksSafe(address: String?, website: String?): Boolean {
    if (address == null) return false
    val host = website?.toHttpUrlOrNull()?.host?.removePrefix("www.") ?: return false
    return address.substringAfter('@') == host && address.substringBefore('@') in safeLocalParts
  }

  /** German for a declared `de*` page, English for any other declared language, else the country's default. */
  fun language(htmlLang: String?, country: Country): String = when {
    htmlLang == null -> country.defaultLanguage
    htmlLang.lowercase().startsWith("de") -> "de"
    else -> "en"
  }
}
