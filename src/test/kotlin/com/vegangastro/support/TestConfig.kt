package com.vegangastro.support

import com.vegangastro.config.AppConfig

/** A valid [AppConfig] built through [AppConfig.fromEnv]; [overrides] replace or add variables. */
fun testConfig(vararg overrides: Pair<String, String>): AppConfig =
  AppConfig.fromEnv(
    mapOf(
      "PUBLIC_BASE_URL" to "https://vegan-gastro.test",
      "WEBSITE_URL" to "https://vegan-gastro.test/ideen",
      "DIRECTORY_URL" to "https://vegan-gastro.test/verzeichnis",
      "UPLOAD_BASE_URL" to "https://vegan-gastro.test/upload",
      "SENDER_NAME" to "Anna",
      "INITIATIVE_NAME" to "vegan-gastro.test",
      "SENDING_ENABLED" to "true",
      "SMTP_HOST" to "localhost",
      "SMTP_FROM" to "outreach@vegan-gastro.test",
    ) + overrides,
  )
