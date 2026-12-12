package com.plantplate.discovery

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Longest URL that is stored (a business website or a submitted menu URL). */
const val MAX_STORED_URL_LENGTH = 500

/**
 * Rule W: [raw], trimmed, if it is at most [MAX_STORED_URL_LENGTH] characters and parses as an http
 * or https URL; null otherwise. Nothing else is claimed about the value: it is only ever shown as a
 * link after this check.
 */
fun storableUrl(raw: String?): String? {
  val value = raw?.trim() ?: return null
  if (value.length > MAX_STORED_URL_LENGTH) return null
  return value.takeIf { it.toHttpUrlOrNull()?.scheme in setOf("http", "https") }
}
