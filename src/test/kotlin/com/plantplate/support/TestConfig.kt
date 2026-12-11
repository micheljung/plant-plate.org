package com.plantplate.support

import com.plantplate.config.AppConfig

/** A valid [AppConfig] built through [AppConfig.fromEnv]; [overrides] replace or add variables. */
fun testConfig(vararg overrides: Pair<String, String>): AppConfig =
  AppConfig.fromEnv(
    mapOf(
      "PUBLIC_BASE_URL" to "https://plant-plate.test",
      "DIRECTORY_URL" to "https://plant-plate.test/verzeichnis",
      "UPLOAD_BASE_URL" to "https://plant-plate.test/upload",
      "SENDER_NAME" to "Anna",
      "INITIATIVE_NAME" to "plant-plate.test",
      "SENDING_ENABLED" to "true",
      "SMTP_HOST" to "localhost",
      "SMTP_FROM" to "outreach@plant-plate.test",
    ) + overrides,
  )
