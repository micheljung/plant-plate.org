package com.plantplate.support

import com.plantplate.config.AppConfig

/** Fixed, distinct visitor keys (base64 of 32 bytes) for tests; never used outside tests. */
const val TEST_VISITOR_DATA_KEY = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
const val TEST_VISITOR_HASH_KEY = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE="

/**
 * A valid [AppConfig] built through [AppConfig.fromEnv] (restaurant sending and visitor mail on,
 * fixed visitor keys); [overrides] replace or add variables.
 */
fun testConfig(vararg overrides: Pair<String, String>): AppConfig =
  AppConfig.fromEnv(
    mapOf(
      "PUBLIC_BASE_URL" to "https://plant-plate.test",
      "SENDER_NAME" to "Anna",
      "INITIATIVE_NAME" to "plant-plate.test",
      "SENDING_ENABLED" to "true",
      "VISITOR_MAIL_ENABLED" to "true",
      "SMTP_HOST" to "localhost",
      "SMTP_FROM" to "outreach@plant-plate.test",
      "VISITOR_DATA_KEY" to TEST_VISITOR_DATA_KEY,
      "VISITOR_HASH_KEY" to TEST_VISITOR_HASH_KEY,
    ) + overrides,
  )
