package com.plantplate.config

import com.plantplate.defaultMailer
import com.plantplate.mail.DisabledMailer
import com.plantplate.mail.JakartaMailer
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AppConfigTest {
  private val validEnv = mapOf(
    "PUBLIC_BASE_URL" to "https://plant-plate.org",
    "SENDER_NAME" to "Michel",
    "INITIATIVE_NAME" to "plant-plate.org",
  )

  private val requiredNames = validEnv.keys
  private val urlNames = listOf("PUBLIC_BASE_URL", "WEBSITE_URL")

  private fun problemsOf(env: Map<String, String>): List<String> =
    assertFailsWith<ConfigException> { AppConfig.fromEnv(env) }.problems

  @Test
  fun validEnvUsesDefaults() {
    val config = AppConfig.fromEnv(validEnv)
    assertEquals(8080, config.port)
    assertEquals("./data/plant-plate.db", config.dbPath)
    assertFalse(config.sendingEnabled)
    assertEquals(SmtpSecurity.STARTTLS, config.smtp.security)
    assertEquals(587, config.smtp.port)
    assertEquals(5, config.rateLimitPerHour)
    assertEquals(100, config.dailyQueueCap)
    assertEquals(50, config.dailySendCap)
    assertEquals(5, config.maxAttempts)
    assertEquals(Duration.ofSeconds(300), config.retryBase)
    assertEquals(Duration.ofSeconds(21600), config.retryMax)
    assertEquals(Duration.ofSeconds(60), config.transportPause)
    assertEquals(5, config.breakerThreshold)
    assertEquals(Duration.ofSeconds(3600), config.breakerPause)
    assertEquals(Duration.ofSeconds(86400), config.breakerMaxPause)
    assertEquals(Duration.ofSeconds(15), config.workerPoll)
    assertEquals(Duration.ofSeconds(40), config.shutdownWait)
    assertFalse(config.trustForwardedHeaders)
    assertEquals(1, config.trustedProxyCount)
    assertEquals(emptySet(), config.extraJunkDomains)
    assertFalse(config.readReceiptEnabled)
    assertNull(config.admin)
    assertEquals(0, config.adminQueueReserve)
    assertEquals("https://api.overpass.ch/v1/interpreter", config.overpassUrl)
    assertNull(config.overpassApiKey)
    assertEquals(300, config.discoveryMaxPlaces)
    assertEquals(10, config.lookupRateLimitPerHour)
    assertEquals(30, config.lookupNetRateLimitPerHour)
    assertEquals(120, config.lookupGlobalPerHour)
    assertEquals(Duration.ofSeconds(25), config.lookupTimeout)
    assertEquals(Duration.ofSeconds(2), config.lookupLockWait)
    assertEquals("https://photon.komoot.io/api", config.photonUrl)
    assertEquals(120, config.suggestRateLimitPerHour)
    assertEquals(360, config.suggestNetRateLimitPerHour)
    assertEquals(1800, config.suggestGlobalPerHour)
    assertEquals(Duration.ofSeconds(3), config.suggestTimeout)
    assertEquals(6, config.suggestMaxRows)
    assertEquals(Duration.ofSeconds(60), config.restaurantMinInterval)
    assertEquals(10, config.restaurantDailyCap)
    assertEquals(Duration.ofSeconds(300), config.maintenanceInterval)
  }

  @Test
  fun restaurantThrottleCapAndMaintenanceSettingsAreReadAndValidated() {
    val config = AppConfig.fromEnv(
      validEnv + mapOf(
        "RESTAURANT_MIN_INTERVAL_SECONDS" to "90",
        "RESTAURANT_DAILY_CAP" to "0",
        "MAINTENANCE_INTERVAL_SECONDS" to "30",
      ),
    )
    assertEquals(Duration.ofSeconds(90), config.restaurantMinInterval)
    assertEquals(0, config.restaurantDailyCap, "0 = no cap")
    assertEquals(Duration.ofSeconds(30), config.maintenanceInterval)
    for (bad in listOf("59", "0", "-1", "x")) {
      assertEquals(listOf("RESTAURANT_MIN_INTERVAL_SECONDS must be an integer >= 60"), problemsOf(validEnv + ("RESTAURANT_MIN_INTERVAL_SECONDS" to bad)), bad)
    }
    for (bad in listOf("-1", "x")) {
      assertEquals(listOf("RESTAURANT_DAILY_CAP must be an integer >= 0"), problemsOf(validEnv + ("RESTAURANT_DAILY_CAP" to bad)), bad)
    }
    assertEquals(listOf("MAINTENANCE_INTERVAL_SECONDS must be an integer >= 1"), problemsOf(validEnv + ("MAINTENANCE_INTERVAL_SECONDS" to "0")))
  }

  @Test
  fun suggestSettingsAreReadAndValidated() {
    val config = AppConfig.fromEnv(
      validEnv + mapOf(
        "PHOTON_URL" to "https://photon.example.org/api/",
        "SUGGEST_RATE_LIMIT_PER_HOUR" to "7",
        "SUGGEST_NET_RATE_LIMIT_PER_HOUR" to "21",
        "SUGGEST_GLOBAL_PER_HOUR" to "99",
        "SUGGEST_TIMEOUT_SECONDS" to "4",
        "SUGGEST_MAX_ROWS" to "8",
      ),
    )
    assertEquals("https://photon.example.org/api", config.photonUrl)
    assertEquals(7, config.suggestRateLimitPerHour)
    assertEquals(21, config.suggestNetRateLimitPerHour)
    assertEquals(99, config.suggestGlobalPerHour)
    assertEquals(Duration.ofSeconds(4), config.suggestTimeout)
    assertEquals(8, config.suggestMaxRows)
    for (name in listOf("SUGGEST_RATE_LIMIT_PER_HOUR", "SUGGEST_NET_RATE_LIMIT_PER_HOUR", "SUGGEST_TIMEOUT_SECONDS", "SUGGEST_MAX_ROWS")) {
      for (bad in listOf("0", "-1", "x")) {
        assertEquals(listOf("$name must be an integer >= 1"), problemsOf(validEnv + (name to bad)), "$name=$bad")
      }
    }
    assertEquals(0, AppConfig.fromEnv(validEnv + ("SUGGEST_GLOBAL_PER_HOUR" to "0")).suggestGlobalPerHour)
    for (bad in listOf("-1", "x")) {
      assertEquals(listOf("SUGGEST_GLOBAL_PER_HOUR must be an integer >= 0"), problemsOf(validEnv + ("SUGGEST_GLOBAL_PER_HOUR" to bad)), bad)
    }
  }

  @Test
  fun tilesBaseUrlIsOptionalHttpsWithoutCredentialsQueryOrFragment() {
    assertEquals(null, AppConfig.fromEnv(validEnv).tilesBaseUrl)
    assertEquals(
      "https://tiles.example.org/plant-plate",
      AppConfig.fromEnv(validEnv + ("TILES_BASE_URL" to "https://tiles.example.org/plant-plate/")).tilesBaseUrl,
    )
    for (bad in listOf(
      "http://tiles.example.org",
      "https://user@tiles.example.org",
      "https://user:secret@tiles.example.org/x",
      "https://tiles.example.org/x?key=1",
      "https://tiles.example.org/x#f",
      "https://tiles.example.org:8443",
      "not a url",
    )) {
      assertEquals(
        listOf("TILES_BASE_URL must be an https:// URL on port 443 without user, password, query or fragment"),
        problemsOf(validEnv + ("TILES_BASE_URL" to bad)),
        bad,
      )
    }
  }

  @Test
  fun photonUrlFollowsTheOverpassRules() {
    for (bad in listOf(
      "http://photon.example.org/api",
      "https://localhost/api",
      "https://photon.localhost/api",
      "https://127.0.0.1/api",
      "https://10.0.0.5/api",
      "https://[::1]/api",
      "https://2130706433/api",
      "https://photon.example.org:8443/api",
      "https://user@photon.example.org/api",
      "https://user:secret@photon.example.org/api",
      "https://:secret@photon.example.org/api",
      "not a url",
    )) {
      assertEquals(
        listOf(
          "PHOTON_URL must be a public https:// URL on port 443 or 80 " +
            "(no localhost, private or numeric-only address, no user or password); a private Photon instance is not supported",
        ),
        problemsOf(validEnv + ("PHOTON_URL" to bad)),
        bad,
      )
    }
  }

  @Test
  fun bothBudgetsAcceptZero() {
    for ((suggest, lookup) in listOf("1" to "1", "0" to "1", "1" to "0", "0" to "0")) {
      val config = AppConfig.fromEnv(validEnv + mapOf("SUGGEST_GLOBAL_PER_HOUR" to suggest, "LOOKUP_GLOBAL_PER_HOUR" to lookup))
      assertEquals(suggest.toInt() to lookup.toInt(), config.suggestGlobalPerHour to config.lookupGlobalPerHour, "$suggest/$lookup")
    }
  }

  private val oidcEnv = mapOf(
    "OIDC_ISSUER" to "https://id.plant-plate.org",
    "OIDC_CLIENT_ID" to "plant-plate",
    "OIDC_CLIENT_SECRET" to "oidc-s3cr3t",
    "OIDC_ADMIN_GROUP" to "vegan-admins",
  )

  @Test
  fun allFourOidcVariablesEnableAdmin() {
    assertEquals(
      AdminConfig("https://id.plant-plate.org", "plant-plate", "oidc-s3cr3t", "vegan-admins"),
      AppConfig.fromEnv(validEnv + oidcEnv).admin,
    )
  }

  @Test
  fun privateIssuerIsAnExplicitOptIn() {
    assertEquals(false, AppConfig.fromEnv(validEnv + oidcEnv).admin!!.allowPrivateIssuer)
    assertEquals(true, AppConfig.fromEnv(validEnv + oidcEnv + ("OIDC_ALLOW_PRIVATE_ISSUER" to "true")).admin!!.allowPrivateIssuer)
    assertEquals(
      listOf("OIDC_ALLOW_PRIVATE_ISSUER must be true or false"),
      problemsOf(validEnv + oidcEnv + ("OIDC_ALLOW_PRIVATE_ISSUER" to "yes")),
    )
  }

  @Test
  fun aPartialOidcSetIsRejectedNamingTheMissingOnes() {
    val problems = problemsOf(validEnv + oidcEnv - "OIDC_CLIENT_SECRET" - "OIDC_ADMIN_GROUP")
    assertEquals(1, problems.size)
    assertTrue(problems[0].contains("missing: OIDC_CLIENT_SECRET, OIDC_ADMIN_GROUP"), problems[0])
  }

  @Test
  fun oidcIssuerMustBeHttps() {
    assertEquals(
      listOf("OIDC_ISSUER must be an https:// URL (http:// is allowed only for localhost)"),
      problemsOf(validEnv + oidcEnv + ("OIDC_ISSUER" to "http://id.plant-plate.org")),
    )
  }

  @Test
  fun toStringMasksTheOidcClientSecret() {
    val text = AppConfig.fromEnv(validEnv + oidcEnv).toString()
    assertFalse(text.contains("oidc-s3cr3t"))
    assertTrue(text.contains("clientSecret=***"))
  }

  @Test
  fun adminQueueReserveMustBeANonNegativeIntegerWhetherOrNotAdminIsSet() {
    for (env in listOf(validEnv, validEnv + oidcEnv)) {
      assertEquals(listOf("ADMIN_QUEUE_RESERVE must be an integer >= 0"), problemsOf(env + ("ADMIN_QUEUE_RESERVE" to "-1")))
      assertEquals(listOf("ADMIN_QUEUE_RESERVE must be an integer >= 0"), problemsOf(env + ("ADMIN_QUEUE_RESERVE" to "x")))
    }
  }

  @Test
  fun reserveBelowTheQueueCapIsCheckedOnlyWithAdminSet() {
    // Admin unset: the reserve is unused and never blocks boot, even above a small cap.
    assertEquals(2, AppConfig.fromEnv(validEnv + ("DAILY_QUEUE_CAP" to "2")).dailyQueueCap)
    assertEquals(5, AppConfig.fromEnv(validEnv + mapOf("DAILY_QUEUE_CAP" to "2", "ADMIN_QUEUE_RESERVE" to "5")).adminQueueReserve)
    // Admin set: the reserve must stay below the cap.
    assertEquals(
      listOf("ADMIN_QUEUE_RESERVE (2) must be below DAILY_QUEUE_CAP (2); lower it"),
      problemsOf(validEnv + oidcEnv + mapOf("DAILY_QUEUE_CAP" to "2", "ADMIN_QUEUE_RESERVE" to "2")),
    )
    assertEquals(1, AppConfig.fromEnv(validEnv + oidcEnv + mapOf("DAILY_QUEUE_CAP" to "2", "ADMIN_QUEUE_RESERVE" to "1")).adminQueueReserve)
    assertEquals(0, AppConfig.fromEnv(validEnv + oidcEnv + ("DAILY_QUEUE_CAP" to "1")).adminQueueReserve)
  }

  @Test
  fun mailRedirectToIsOptionalNormalisedAndNeverEchoed() {
    assertNull(AppConfig.fromEnv(validEnv).mailRedirectTo)
    val config = AppConfig.fromEnv(validEnv + ("MAIL_REDIRECT_TO" to " Ops+Test@Example.CH "))
    assertEquals("ops+test@example.ch", config.mailRedirectTo?.value, "plus tag kept, lowercased")
    assertFalse(config.toString().contains("ops+test"), "a logged config never carries it")
    val message = "MAIL_REDIRECT_TO must be a valid e-mail address (no reserved or junk domain)"
    for (bad in listOf("zq9a@@b.ch", "zq9x", "zq9me@example.com", "zq9me@sink.test")) {
      val problems = problemsOf(validEnv + ("MAIL_REDIRECT_TO" to bad))
      assertEquals(listOf(message), problems, bad)
      assertTrue(problems.none { "zq9" in it }, "value not echoed: $bad")
    }
    val junk = validEnv + mapOf("EXTRA_JUNK_DOMAINS" to "zq9junk.ch", "MAIL_REDIRECT_TO" to "ops@zq9junk.ch")
    val exception = assertFailsWith<ConfigException> { AppConfig.fromEnv(junk) }
    assertEquals(listOf(message), exception.problems)
    assertFalse("ops@" in exception.message.orEmpty())
  }

  @Test
  fun overpassApiKeyIsOptionalHeaderSafeAndNeverPrinted() {
    val config = AppConfig.fromEnv(validEnv + ("OVERPASS_API_KEY" to " abc123 "))
    assertEquals("abc123", config.overpassApiKey?.value)
    assertFalse(config.toString().contains("abc123"))
    val problems = problemsOf(validEnv + ("OVERPASS_API_KEY" to "ab c\u0001"))
    assertEquals(listOf("OVERPASS_API_KEY must not contain spaces or control characters"), problems)
  }

  @Test
  fun discoverySettingsAreValidated() {
    val config = AppConfig.fromEnv(validEnv + mapOf("OVERPASS_URL" to "https://overpass.example.org/api/interpreter/", "DISCOVERY_MAX_PLACES" to "50"))
    assertEquals("https://overpass.example.org/api/interpreter", config.overpassUrl)
    assertEquals(50, config.discoveryMaxPlaces)
    assertEquals("https://overpass.example.org:80/api", AppConfig.fromEnv(validEnv + ("OVERPASS_URL" to "https://overpass.example.org:80/api")).overpassUrl)
    assertEquals("https://[2a01:4f8::1]/api", AppConfig.fromEnv(validEnv + ("OVERPASS_URL" to "https://[2a01:4f8::1]/api")).overpassUrl)
    assertEquals("https://8.8.8.8/api", AppConfig.fromEnv(validEnv + ("OVERPASS_URL" to "https://8.8.8.8/api")).overpassUrl)
    // Everything SafeHttp would refuse at the first search fails at start instead.
    for (bad in listOf(
      "http://overpass.example.org",
      "http://localhost:12345/api",
      "ftp://overpass.example.org",
      "https://overpass.example.org:8443/api",
      "https://localhost/api",
      "https://LOCALHOST/api",
      "https://overpass.localhost/api",
      "https://127.0.0.1/api",
      "https://10.0.0.5/api",
      "https://192.168.1.10/api",
      "https://[::1]/api",
      "https://[fd00::1]/api",
      "https://2130706433/api",
      "not a url",
    )) {
      assertEquals(
        listOf(
          "OVERPASS_URL must be a public https:// URL on port 443 or 80 " +
            "(no localhost, private or numeric-only address, no user or password); a private Overpass instance is not supported",
        ),
        problemsOf(validEnv + ("OVERPASS_URL" to bad)),
        bad,
      )
    }
    assertEquals(listOf("DISCOVERY_MAX_PLACES must be an integer >= 1"), problemsOf(validEnv + ("DISCOVERY_MAX_PLACES" to "0")))
  }

  @Test
  fun lookupLimitsAreReadAndValidated() {
    val config = AppConfig.fromEnv(
      validEnv + mapOf(
        "LOOKUP_RATE_LIMIT_PER_HOUR" to "3",
        "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "7",
        "LOOKUP_GLOBAL_PER_HOUR" to "40",
        "LOOKUP_TIMEOUT_SECONDS" to "12",
        "LOOKUP_LOCK_WAIT_SECONDS" to "5",
      ),
    )
    assertEquals(3, config.lookupRateLimitPerHour)
    assertEquals(7, config.lookupNetRateLimitPerHour)
    assertEquals(40, config.lookupGlobalPerHour)
    assertEquals(Duration.ofSeconds(12), config.lookupTimeout)
    assertEquals(Duration.ofSeconds(5), config.lookupLockWait)
    for (name in listOf("LOOKUP_RATE_LIMIT_PER_HOUR", "LOOKUP_NET_RATE_LIMIT_PER_HOUR", "LOOKUP_TIMEOUT_SECONDS")) {
      for (bad in listOf("0", "-1", "x")) {
        assertEquals(listOf("$name must be an integer >= 1"), problemsOf(validEnv + (name to bad)), "$name=$bad")
      }
    }
    for (bad in listOf("0", "-1", "x")) {
      assertEquals(
        listOf("LOOKUP_LOCK_WAIT_SECONDS must be an integer >= 1"),
        problemsOf(validEnv + ("LOOKUP_LOCK_WAIT_SECONDS" to bad)),
        bad,
      )
    }
  }

  @Test
  fun aGlobalLookupBudgetOfZeroPausesAndANegativeOneIsRejected() {
    assertEquals(0, AppConfig.fromEnv(validEnv + ("LOOKUP_GLOBAL_PER_HOUR" to "0")).lookupGlobalPerHour)
    for (bad in listOf("-1", "x")) {
      assertEquals(listOf("LOOKUP_GLOBAL_PER_HOUR must be an integer >= 0"), problemsOf(validEnv + ("LOOKUP_GLOBAL_PER_HOUR" to bad)), bad)
    }
  }

  @Test
  fun theLookupLockWaitMustBeBelowTheTimeout() {
    for ((wait, timeout) in listOf("25" to "25", "30" to "25", "3" to "2")) {
      assertEquals(
        listOf("LOOKUP_LOCK_WAIT_SECONDS must be less than LOOKUP_TIMEOUT_SECONDS"),
        problemsOf(validEnv + mapOf("LOOKUP_LOCK_WAIT_SECONDS" to wait, "LOOKUP_TIMEOUT_SECONDS" to timeout)),
        "$wait/$timeout",
      )
    }
    assertEquals(Duration.ofSeconds(1), AppConfig.fromEnv(validEnv + mapOf("LOOKUP_LOCK_WAIT_SECONDS" to "1", "LOOKUP_TIMEOUT_SECONDS" to "2")).lookupLockWait)
  }

  @Test
  fun thereIsNoNameLookupFlag() {
    assertTrue(AppConfig::class.java.declaredFields.none { it.name.contains("Enabled") && it.name.contains("ookup") })
  }

  @Test
  fun readReceiptIsEnabledOnlyExplicitly() {
    assertTrue(AppConfig.fromEnv(validEnv + ("READ_RECEIPT_ENABLED" to "true")).readReceiptEnabled)
    assertFalse(AppConfig.fromEnv(validEnv + ("READ_RECEIPT_ENABLED" to "false")).readReceiptEnabled)
    assertEquals(
      listOf("READ_RECEIPT_ENABLED must be true or false"),
      problemsOf(validEnv + ("READ_RECEIPT_ENABLED" to "on")),
    )
  }

  @Test
  fun missingRequiredValuesAreAllReportedInOneException() {
    val problems = problemsOf(emptyMap())
    for (name in requiredNames) {
      assertTrue(problems.any { it.startsWith("$name ") }, "expected a problem for $name in $problems")
    }
    assertTrue(problems.none { it.startsWith("WEBSITE_URL") }, "WEBSITE_URL is optional: $problems")
  }

  @Test
  fun blankRequiredValuesCountAsMissing() {
    for (name in requiredNames) {
      val problems = problemsOf(validEnv + (name to "   "))
      assertEquals(listOf("$name is required"), problems)
    }
  }

  @Test
  fun nonHttpsUrlsAreRejected() {
    for (name in urlNames) {
      for (bad in listOf("http://plant-plate.org", "ftp://plant-plate.org", "plant-plate.org", "https://")) {
        val problems = problemsOf(validEnv + (name to bad))
        assertEquals(1, problems.size, "$name=$bad gave $problems")
        assertTrue(problems.single().startsWith("$name must be an https:// URL"))
      }
    }
  }

  @Test
  fun retiredUrlVariablesAreIgnored() {
    // DIRECTORY_URL and UPLOAD_BASE_URL are retired: both mail links derive from PUBLIC_BASE_URL.
    // A leftover value, valid or not, neither fails the start nor changes anything.
    for (value in listOf("https://old.example.org/upload", "not a url")) {
      val config = AppConfig.fromEnv(validEnv + ("DIRECTORY_URL" to value) + ("UPLOAD_BASE_URL" to value))
      assertEquals(AppConfig.fromEnv(validEnv), config)
    }
  }

  @Test
  fun websiteUrlIsOptionalAndUsedVerbatimWhenSet() {
    assertNull(AppConfig.fromEnv(validEnv).websiteUrl)
    assertNull(AppConfig.fromEnv(validEnv + ("WEBSITE_URL" to "  ")).websiteUrl)
    assertEquals(
      "https://plant-plate.org/ideen",
      AppConfig.fromEnv(validEnv + ("WEBSITE_URL" to "https://plant-plate.org/ideen/")).websiteUrl,
    )
  }

  @Test
  fun httpLocalhostUrlsAreAccepted() {
    val env = validEnv + urlNames.associateWith { "http://localhost:8080/x" }
    val config = AppConfig.fromEnv(env)
    assertEquals("http://localhost:8080/x", config.publicBaseUrl)
  }

  @Test
  fun trustedProxyCountBelowOneIsRejected() {
    for (bad in listOf("0", "-1", "abc")) {
      assertEquals(
        listOf("TRUSTED_PROXY_COUNT must be an integer >= 1"),
        problemsOf(validEnv + ("TRUSTED_PROXY_COUNT" to bad)),
      )
    }
    assertEquals(2, AppConfig.fromEnv(validEnv + ("TRUSTED_PROXY_COUNT" to "2")).trustedProxyCount)
  }

  @Test
  fun smtpSecurityNoneIsRejectedForNonLocalHost() {
    val problems = problemsOf(validEnv + mapOf("SMTP_SECURITY" to "none", "SMTP_HOST" to "smtp.example.net"))
    assertEquals(listOf("SMTP_SECURITY=none is allowed only for a localhost SMTP_HOST"), problems)
  }

  @Test
  fun smtpSecurityNoneIsAcceptedForLocalhost() {
    val config = AppConfig.fromEnv(validEnv + mapOf("SMTP_SECURITY" to "none", "SMTP_HOST" to "localhost"))
    assertEquals(SmtpSecurity.NONE, config.smtp.security)
  }

  @Test
  fun unknownSmtpSecurityIsRejected() {
    assertEquals(
      listOf("SMTP_SECURITY must be starttls, ssl or none"),
      problemsOf(validEnv + ("SMTP_SECURITY" to "tls")),
    )
  }

  @Test
  fun everyProblemKindIsListedTogether() {
    val env = mapOf(
      "PUBLIC_BASE_URL" to "http://plant-plate.org",
      "TRUSTED_PROXY_COUNT" to "0",
      "SMTP_SECURITY" to "none",
      "SMTP_HOST" to "smtp.example.net",
    )
    val e = assertFailsWith<ConfigException> { AppConfig.fromEnv(env) }
    val expected = listOf(
      "PUBLIC_BASE_URL must be an https:// URL",
      "SENDER_NAME is required",
      "INITIATIVE_NAME is required",
      "TRUSTED_PROXY_COUNT must be an integer >= 1",
      "SMTP_SECURITY=none is allowed only for a localhost SMTP_HOST",
    )
    for (fragment in expected) {
      assertTrue(e.message!!.contains(fragment), "missing '$fragment' in ${e.message}")
    }
    assertEquals(expected.size, e.problems.size)
  }

  @Test
  fun smtpUserRequiresPassword() {
    assertEquals(
      listOf("SMTP_PASSWORD is required when SMTP_USER is set"),
      problemsOf(validEnv + ("SMTP_USER" to "mailer")),
    )
    AppConfig.fromEnv(validEnv + mapOf("SMTP_USER" to "mailer", "SMTP_PASSWORD" to "pw"))
  }

  private val whenEitherFlag = "is required when VISITOR_MAIL_ENABLED or SENDING_ENABLED is true"
  private val keys = mapOf(
    "VISITOR_DATA_KEY" to "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
    "VISITOR_HASH_KEY" to "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=",
  )
  private val smtp = mapOf("SMTP_HOST" to "smtp.example.net", "SMTP_FROM" to "hi@plant-plate.org")

  @Test
  fun sendingEnabledRequiresSmtpHostAndFrom() {
    val problems = problemsOf(validEnv + ("SENDING_ENABLED" to "true"))
    assertEquals(
      listOf("SMTP_HOST", "SMTP_FROM", "VISITOR_DATA_KEY", "VISITOR_HASH_KEY").map { "$it $whenEitherFlag" },
      problems,
    )
  }

  @Test
  fun visitorMailEnabledRequiresSmtpAndBothKeys() {
    assertEquals(
      listOf("SMTP_HOST", "SMTP_FROM", "VISITOR_DATA_KEY", "VISITOR_HASH_KEY").map { "$it $whenEitherFlag" },
      problemsOf(validEnv + ("VISITOR_MAIL_ENABLED" to "true")),
    )
    assertEquals(
      listOf("VISITOR_HASH_KEY $whenEitherFlag"),
      problemsOf(validEnv + smtp + mapOf("VISITOR_MAIL_ENABLED" to "true", "VISITOR_DATA_KEY" to keys.getValue("VISITOR_DATA_KEY"))),
    )
    val config = AppConfig.fromEnv(validEnv + smtp + keys + ("VISITOR_MAIL_ENABLED" to "true"))
    assertTrue(config.visitorMailEnabled)
    assertFalse(config.sendingEnabled)
    assertIs<JakartaMailer>(defaultMailer(config), "SMTP is built for visitor mail alone")
  }

  @Test
  fun keysAreOptionalWithBothFlagsOff() {
    val config = AppConfig.fromEnv(validEnv)
    assertFalse(config.visitorMailEnabled)
    assertNull(config.visitorDataKey)
    assertNull(config.visitorHashKey)
    assertEquals(Duration.ofHours(24), config.confirmTtl)
    assertEquals(200, config.visitorMailDailyCap)
    assertEquals(3, config.maxUnconfirmedPerAddress)
    assertEquals(Duration.ofDays(365), config.notifyRetention)
  }

  @Test
  fun shortEqualAndBadBase64KeysAreReportedWithoutTheirValue() {
    val short = "AAAAAAAAAAAAAAAAAAAAAA==" // 16 bytes
    val bad = "not base64!"
    val problems = problemsOf(validEnv + mapOf("VISITOR_DATA_KEY" to short, "VISITOR_HASH_KEY" to bad))
    assertEquals(
      listOf("VISITOR_DATA_KEY must be base64 of exactly 32 bytes", "VISITOR_HASH_KEY must be base64 of exactly 32 bytes"),
      problems,
    )
    val same = keys.getValue("VISITOR_DATA_KEY")
    assertEquals(
      listOf("VISITOR_DATA_KEY and VISITOR_HASH_KEY must differ"),
      problemsOf(validEnv + mapOf("VISITOR_DATA_KEY" to same, "VISITOR_HASH_KEY" to same)),
    )
    // Two spellings of the same 32 bytes (padding omitted, unused trailing bits set) are the same key.
    val zeros = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
    for (respelled in listOf(zeros.trimEnd('='), "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAB=")) {
      assertEquals(
        listOf("VISITOR_DATA_KEY and VISITOR_HASH_KEY must differ"),
        problemsOf(validEnv + mapOf("VISITOR_DATA_KEY" to zeros, "VISITOR_HASH_KEY" to respelled)),
        "a respelled key",
      )
    }
    val e = assertFailsWith<ConfigException> { AppConfig.fromEnv(validEnv + mapOf("VISITOR_DATA_KEY" to short)) }
    assertFalse(short in e.message!!, "a key value is never echoed")
    assertFalse(same in AppConfig.fromEnv(validEnv + keys).toString(), "keys print as ***")
  }

  @Test
  fun visitorLimitsAreConfigurable() {
    val config = AppConfig.fromEnv(
      validEnv + mapOf(
        "CONFIRM_TTL_HOURS" to "48",
        "VISITOR_MAIL_DAILY_CAP" to "20",
        "MAX_UNCONFIRMED_PER_ADDRESS" to "1",
        "NOTIFY_RETENTION_DAYS" to "30",
      ),
    )
    assertEquals(Duration.ofHours(48), config.confirmTtl)
    assertEquals(20, config.visitorMailDailyCap)
    assertEquals(1, config.maxUnconfirmedPerAddress)
    assertEquals(Duration.ofDays(30), config.notifyRetention)
    assertEquals(listOf("VISITOR_MAIL_DAILY_CAP must be an integer >= 1"), problemsOf(validEnv + ("VISITOR_MAIL_DAILY_CAP" to "0")))
  }

  @Test
  fun sendingIsDisabledUnlessExplicitlyEnabled() {
    assertSame(DisabledMailer, defaultMailer(AppConfig.fromEnv(validEnv)))
    assertSame(DisabledMailer, defaultMailer(AppConfig.fromEnv(validEnv + ("SENDING_ENABLED" to "false"))))
    val enabled = AppConfig.fromEnv(validEnv + smtp + keys + ("SENDING_ENABLED" to "true"))
    assertTrue(enabled.sendingEnabled)
    assertIs<JakartaMailer>(defaultMailer(enabled))
  }

  @Test
  fun invalidBooleanIsRejected() {
    assertEquals(listOf("SENDING_ENABLED must be true or false"), problemsOf(validEnv + ("SENDING_ENABLED" to "yes")))
  }

  @Test
  fun toStringMasksPassword() {
    val config = AppConfig.fromEnv(validEnv + mapOf("SMTP_USER" to "mailer", "SMTP_PASSWORD" to "s3cr3t-pw"))
    val text = config.toString()
    assertFalse(text.contains("s3cr3t-pw"))
    assertTrue(text.contains("password=***"))
  }
}
