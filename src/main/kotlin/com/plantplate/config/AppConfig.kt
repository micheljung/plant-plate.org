package com.plantplate.config

import com.plantplate.discovery.AddressPolicy
import com.plantplate.discovery.SafeHttp
import com.plantplate.outreach.AddressCheck
import com.plantplate.outreach.EmailAddress
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI
import java.time.Duration
import java.util.Base64

class ConfigException(val problems: List<String>) :
  RuntimeException("Invalid configuration:\n" + problems.joinToString("\n") { "  - $it" })

enum class SmtpSecurity { STARTTLS, SSL, NONE }

/** A credential that prints as `***`, so a logged [AppConfig] never carries it. */
class Secret(val value: String) {
  override fun toString(): String = "***"
}

data class SmtpConfig(
  val host: String,
  val port: Int,
  val user: String?,
  val password: String?,
  val from: String,
  val security: SmtpSecurity,
) {
  override fun toString(): String =
    "SmtpConfig(host=$host, port=$port, user=$user, password=${if (password == null) "null" else "***"}, " +
      "from=$from, security=$security)"
}

/**
 * Admin login through OIDC (Pocket ID): `OIDC_ISSUER`, `OIDC_CLIENT_ID`, `OIDC_CLIENT_SECRET` and
 * `OIDC_ADMIN_GROUP`, all four or none. Discovery runs only when this is set.
 * [allowPrivateIssuer] (`OIDC_ALLOW_PRIVATE_ISSUER`, default false) lets the server reach an issuer
 * on a private address or localhost; otherwise the issuer must resolve to a public address.
 */
data class AdminConfig(
  val issuer: String,
  val clientId: String,
  val clientSecret: String,
  val group: String,
  val allowPrivateIssuer: Boolean = false,
) {
  override fun toString(): String =
    "AdminConfig(issuer=$issuer, clientId=$clientId, clientSecret=***, group=$group, allowPrivateIssuer=$allowPrivateIssuer)"
}

data class AppConfig(
  val port: Int,
  val dbPath: String,
  val publicBaseUrl: String,
  /** `SENDING_ENABLED`: restaurant mails. */
  val sendingEnabled: Boolean,
  /** `VISITOR_MAIL_ENABLED`: visitor intake, confirm and notify mails. */
  val visitorMailEnabled: Boolean,
  /** `VISITOR_DATA_KEY`: AES-256 key for visitor addresses and confirm tokens; required when either flag is on. */
  val visitorDataKey: Secret?,
  /** `VISITOR_HASH_KEY`: HMAC key for `visitor_hash` and `rate_hash`; required when either flag is on. */
  val visitorHashKey: Secret?,
  /** `CONFIRM_TTL_HOURS`: how long a confirmation link stays valid; then the request is purged. */
  val confirmTtl: Duration,
  /** `VISITOR_MAIL_DAILY_CAP`: confirm and notify mails per UTC day, and visitor requests created per UTC day. */
  val visitorMailDailyCap: Int,
  /** `MAX_UNCONFIRMED_PER_ADDRESS`: unexpired unconfirmed requests per visitor address. */
  val maxUnconfirmedPerAddress: Int,
  /** `NOTIFY_RETENTION_DAYS`: the longest a consent-(b) address is kept waiting for a listing. */
  val notifyRetention: Duration,
  /** `PHOTO_RETENTION_DAYS`: the longest a menu photo of a still pending submission is kept. */
  val photoRetention: Duration,
  /** `UPLOAD_MAX_BYTES`: the largest upload request body (the whole multipart body, photo and fields). */
  val uploadMaxBytes: Long,
  /** `UPLOAD_CONCURRENCY`: upload POSTs whose body is read at a time, process-wide; a further one waits briefly, then 503. */
  val uploadConcurrency: Int,
  /** `UPLOAD_READ_TIMEOUT_SECONDS`: the longest an upload body may take to arrive (slow senders get 408). */
  val uploadReadTimeout: Duration,
  val smtp: SmtpConfig,
  val rateLimitPerHour: Int,
  val dailyQueueCap: Int,
  val dailySendCap: Int,
  val maxAttempts: Int,
  val retryBase: Duration,
  val retryMax: Duration,
  val transportPause: Duration,
  val breakerThreshold: Int,
  val breakerPause: Duration,
  val breakerMaxPause: Duration,
  val workerPoll: Duration,
  val shutdownWait: Duration,
  /** `RESTAURANT_MIN_INTERVAL_SECONDS` (at least 60): the shortest gap between two mails to one restaurant. */
  val restaurantMinInterval: Duration,
  /** `RESTAURANT_DAILY_CAP`: restaurant mails per restaurant per UTC day; 0 means no cap. */
  val restaurantDailyCap: Int,
  /** `MAINTENANCE_INTERVAL_SECONDS`: how often the reconciles run while the workers run. */
  val maintenanceInterval: Duration,
  /** `WEBSITE_URL`; null means each mail links the tips page in its own language. */
  val websiteUrl: String?,
  val senderName: String,
  val initiativeName: String,
  val extraJunkDomains: Set<String>,
  val trustForwardedHeaders: Boolean,
  val trustedProxyCount: Int,
  /** `READ_RECEIPT_ENABLED`: the HTML part carries a first-open pixel and `/o/<token>.gif` records it. */
  val readReceiptEnabled: Boolean,
  /**
   * `LIST_UNSUBSCRIBE_ENABLED`: restaurant mails carry `List-Unsubscribe` (the opt-out URL) and the RFC 8058
   * one-click header, and `POST /optout/{token}` accepts the one-click body from another origin. Off by
   * default; turn it on only once DKIM signing of the `SMTP_FROM` domain is verified.
   */
  val listUnsubscribeEnabled: Boolean,
  /** Null unless all four OIDC variables are set; admin routes and admin discovery exist only then. */
  val admin: AdminConfig?,
  /** `ADMIN_QUEUE_RESERVE`: admin approvals stop at `dailyQueueCap - adminQueueReserve` rows a day. */
  val adminQueueReserve: Int,
  val overpassUrl: String,
  /** `OVERPASS_API_KEY`: sent as `X-API-Key` to [overpassUrl] only; null sends none. */
  val overpassApiKey: Secret?,
  /** `DISCOVERY_MAX_PLACES`: upper bound of places one search job stores. */
  val discoveryMaxPlaces: Int,
  /** `LOOKUP_RATE_LIMIT_PER_HOUR`: name lookups per client IP per hour. */
  val lookupRateLimitPerHour: Int,
  /** `LOOKUP_NET_RATE_LIMIT_PER_HOUR`: name lookups per IPv4 /24 or IPv6 /48 per hour. */
  val lookupNetRateLimitPerHour: Int,
  /** `DETAILS_RATE_LIMIT_PER_HOUR`: pick details (`POST /details`) per client IP per hour. */
  val detailsRateLimitPerHour: Int,
  /** `DETAILS_NET_RATE_LIMIT_PER_HOUR`: pick details per IPv4 /24 or IPv6 /48 per hour. */
  val detailsNetRateLimitPerHour: Int,
  /** `LOOKUP_GLOBAL_PER_HOUR`: visitor Overpass requests per hour, process-wide; 0 pauses the lookup. */
  val lookupGlobalPerHour: Int,
  /** `LOOKUP_TIMEOUT_SECONDS`: time budget of one name lookup. */
  val lookupTimeout: Duration,
  /** `LOOKUP_LOCK_WAIT_SECONDS`: longest wait for the Overpass lock behind an admin job; below [lookupTimeout]. */
  val lookupLockWait: Duration,
  /** `PHOTON_URL`: the Photon instance the name suggestions query (server-side only). */
  val photonUrl: String,
  /** `TILES_BASE_URL`: https base of the map tile host the browser loads from (path allowed, no trailing slash); null disables the hero map. */
  val tilesBaseUrl: String?,
  /** `SUGGEST_RATE_LIMIT_PER_HOUR`: suggestion requests per client IP per hour. */
  val suggestRateLimitPerHour: Int,
  /** `SUGGEST_NET_RATE_LIMIT_PER_HOUR`: suggestion requests per IPv4 /24 or IPv6 /48 per hour. */
  val suggestNetRateLimitPerHour: Int,
  /** `SUGGEST_GLOBAL_PER_HOUR`: Photon requests per hour, process-wide; 0 blocks suggestions (`/suggest` answers 503). */
  val suggestGlobalPerHour: Int,
  /** `SUGGEST_TIMEOUT_SECONDS`: time budget of one suggestion request. */
  val suggestTimeout: Duration,
  /** `SUGGEST_MAX_ROWS`: suggestion rows returned to the browser. */
  val suggestMaxRows: Int,
  /**
   * `MAIL_REDIRECT_TO`: every outgoing mail goes to this one address instead (e2e tests); not a gate.
   * A [Secret] so a logged [AppConfig] never carries it.
   */
  val mailRedirectTo: Secret? = null,
) {
  companion object {
    private const val VISITOR_KEY_BYTES = 32
    private val localHosts = setOf("localhost", "127.0.0.1", "::1", "[::1]")

    /** `EXTRA_JUNK_DOMAINS`: comma-separated, trimmed, lowercased, empty entries dropped. */
    fun junkDomains(raw: String?): Set<String> =
      raw?.split(',')?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }?.toSet().orEmpty()

    fun fromEnv(env: Map<String, String> = System.getenv()): AppConfig {
      val problems = mutableListOf<String>()

      fun value(name: String): String? = env[name]?.trim()?.takeIf { it.isNotEmpty() }

      fun required(name: String): String =
        value(name) ?: "".also { problems += "$name is required" }

      fun int(name: String, default: Int): Int {
        val raw = value(name) ?: return default
        val parsed = raw.toIntOrNull()
        if (parsed == null || parsed < 1) {
          problems += "$name must be an integer >= 1"
          return default
        }
        return parsed
      }

      fun nonNegativeInt(name: String, default: Int): Int {
        val raw = value(name) ?: return default
        val parsed = raw.toIntOrNull()
        if (parsed == null || parsed < 0) {
          problems += "$name must be an integer >= 0"
          return default
        }
        return parsed
      }

      fun seconds(name: String, default: Long): Duration =
        Duration.ofSeconds(int(name, default.toInt()).toLong())

      fun bool(name: String, default: Boolean): Boolean =
        when (value(name)?.lowercase()) {
          null -> default
          "true" -> true
          "false" -> false
          else -> default.also { problems += "$name must be true or false" }
        }

      fun checkedUrl(name: String, raw: String): String {
        if (raw.isEmpty()) return raw
        val uri = runCatching { URI(raw) }.getOrNull()
        val host = uri?.host?.lowercase()
        val ok = when {
          host == null -> false
          uri.scheme == "https" -> true
          uri.scheme == "http" -> host in localHosts
          else -> false
        }
        if (!ok) problems += "$name must be an https:// URL (http:// is allowed only for localhost)"
        return raw.trimEnd('/')
      }

      fun url(name: String): String = checkedUrl(name, required(name))

      // The rule SafeHttp applies to every Overpass and Photon call, checked here so a bad value fails
      // at start instead of at the first request. A host name resolving to a private address is still
      // refused at runtime by SafeHttp's Dns: a private instance is not supported.
      fun publicEndpoint(name: String, service: String, raw: String): String {
        val url = raw.toHttpUrlOrNull()
        val host = url?.host?.lowercase()
        val literal = host?.let { AddressPolicy.literalAddress(it) }
        val ok = url != null && host != null &&
          url.scheme == "https" &&
          url.username.isEmpty() && url.password.isEmpty() &&
          url.port in SafeHttp.ALLOWED_PORTS &&
          host != "localhost" && !host.endsWith(".localhost") &&
          !AddressPolicy.isAmbiguousNumericHost(host) &&
          (literal == null || AddressPolicy.isAllowed(literal))
        if (!ok) {
          problems += "$name must be a public https:// URL on port 443 or 80 " +
            "(no localhost, private or numeric-only address, no user or password); a private $service instance is not supported"
        }
        return raw.trimEnd('/')
      }

      // Browser-side (the landing page's connect-src), so only the URL shape is checked: https on port 443,
      // no credentials, no query or fragment. A path is allowed.
      fun tilesUrl(name: String): String? {
        val raw = value(name) ?: return null
        val url = raw.toHttpUrlOrNull()
        val ok = url != null && url.scheme == "https" && url.port == 443 &&
          url.username.isEmpty() && url.password.isEmpty() &&
          url.query == null && url.fragment == null
        if (!ok) problems += "$name must be an https:// URL on port 443 without user, password, query or fragment"
        return raw.trimEnd('/')
      }

      fun optionalUrl(name: String): String? = value(name)?.let { checkedUrl(name, it) }

      // A visitor key is base64 of exactly 32 bytes; the value is never echoed.
      fun visitorKey(name: String): Secret? {
        val raw = value(name) ?: return null
        val bytes = runCatching { Base64.getDecoder().decode(raw) }.getOrNull()
        if (bytes == null || bytes.size != VISITOR_KEY_BYTES) problems += "$name must be base64 of exactly $VISITOR_KEY_BYTES bytes"
        return Secret(raw)
      }

      val sendingEnabled = bool("SENDING_ENABLED", false)
      val visitorMailEnabled = bool("VISITOR_MAIL_ENABLED", false)
      val smtpHost = value("SMTP_HOST") ?: ""
      val smtpFrom = value("SMTP_FROM") ?: ""
      val visitorDataKey = visitorKey("VISITOR_DATA_KEY")
      val visitorHashKey = visitorKey("VISITOR_HASH_KEY")
      // Either flag mails; restaurant mails may carry a Reply-To ciphertext from an earlier intake period.
      if (sendingEnabled || visitorMailEnabled) {
        if (smtpHost.isEmpty()) problems += "SMTP_HOST is required when VISITOR_MAIL_ENABLED or SENDING_ENABLED is true"
        if (smtpFrom.isEmpty()) problems += "SMTP_FROM is required when VISITOR_MAIL_ENABLED or SENDING_ENABLED is true"
        if (visitorDataKey == null) problems += "VISITOR_DATA_KEY is required when VISITOR_MAIL_ENABLED or SENDING_ENABLED is true"
        if (visitorHashKey == null) problems += "VISITOR_HASH_KEY is required when VISITOR_MAIL_ENABLED or SENDING_ENABLED is true"
      }
      // Compared as decoded bytes: two spellings of one key (padding omitted, unused bits set) are one key.
      fun keyBytes(key: Secret?): ByteArray? = key?.let { runCatching { Base64.getDecoder().decode(it.value) }.getOrNull() }
      val dataKeyBytes = keyBytes(visitorDataKey)
      if (dataKeyBytes != null && dataKeyBytes.contentEquals(keyBytes(visitorHashKey))) {
        problems += "VISITOR_DATA_KEY and VISITOR_HASH_KEY must differ"
      }
      val security = when (value("SMTP_SECURITY")?.lowercase()) {
        null, "starttls" -> SmtpSecurity.STARTTLS
        "ssl" -> SmtpSecurity.SSL
        "none" -> SmtpSecurity.NONE
        else -> SmtpSecurity.STARTTLS.also { problems += "SMTP_SECURITY must be starttls, ssl or none" }
      }
      if (security == SmtpSecurity.NONE && smtpHost.isNotEmpty() && smtpHost.lowercase() !in localHosts) {
        problems += "SMTP_SECURITY=none is allowed only for a localhost SMTP_HOST"
      }
      if (value("SMTP_USER") != null && value("SMTP_PASSWORD") == null) {
        problems += "SMTP_PASSWORD is required when SMTP_USER is set"
      }
      val oidcNames = listOf("OIDC_ISSUER", "OIDC_CLIENT_ID", "OIDC_CLIENT_SECRET", "OIDC_ADMIN_GROUP")
      val missingOidc = oidcNames.filter { value(it) == null }
      val admin = when (missingOidc.size) {
        oidcNames.size -> null
        0 -> AdminConfig(
          issuer = checkedUrl("OIDC_ISSUER", value("OIDC_ISSUER")!!),
          clientId = value("OIDC_CLIENT_ID")!!,
          clientSecret = value("OIDC_CLIENT_SECRET")!!,
          group = value("OIDC_ADMIN_GROUP")!!,
          allowPrivateIssuer = bool("OIDC_ALLOW_PRIVATE_ISSUER", false),
        )
        else -> null.also {
          problems += "${oidcNames.joinToString()} must be set together or not at all (missing: ${missingOidc.joinToString()})"
        }
      }
      val dailyQueueCap = int("DAILY_QUEUE_CAP", 100)
      val adminQueueReserve = nonNegativeInt("ADMIN_QUEUE_RESERVE", 0)
      // Checked only with admin configured: otherwise the reserve is unused and must not block boot.
      if (admin != null && adminQueueReserve >= dailyQueueCap) {
        problems += "ADMIN_QUEUE_RESERVE ($adminQueueReserve) must be below DAILY_QUEUE_CAP ($dailyQueueCap); lower it"
      }
      val restaurantMinInterval = Duration.ofSeconds(
        value("RESTAURANT_MIN_INTERVAL_SECONDS")?.let { raw ->
          raw.toLongOrNull()?.takeIf { it >= 60 } ?: 60L.also { problems += "RESTAURANT_MIN_INTERVAL_SECONDS must be an integer >= 60" }
        } ?: 60L,
      )
      val extraJunkDomains = junkDomains(value("EXTRA_JUNK_DOMAINS"))
      // Plus tags allowed, the junk filter applies; the value is never echoed.
      val mailRedirectTo = value("MAIL_REDIRECT_TO")?.let { raw ->
        when (val checked = EmailAddress.check(raw, extraJunkDomains, allowPlusTag = true)) {
          is AddressCheck.Valid -> Secret(checked.address)
          is AddressCheck.Invalid -> null.also {
            problems += "MAIL_REDIRECT_TO must be a valid e-mail address (no reserved or junk domain)"
          }
        }
      }
      val lookupTimeout = seconds("LOOKUP_TIMEOUT_SECONDS", 25)
      val lookupLockWait = seconds("LOOKUP_LOCK_WAIT_SECONDS", 2)
      if (lookupLockWait >= lookupTimeout) problems += "LOOKUP_LOCK_WAIT_SECONDS must be less than LOOKUP_TIMEOUT_SECONDS"
      val config = AppConfig(
        port = int("PORT", 8080),
        dbPath = value("DB_PATH") ?: "./data/plant-plate.db",
        publicBaseUrl = url("PUBLIC_BASE_URL"),
        sendingEnabled = sendingEnabled,
        visitorMailEnabled = visitorMailEnabled,
        visitorDataKey = visitorDataKey,
        visitorHashKey = visitorHashKey,
        confirmTtl = Duration.ofHours(int("CONFIRM_TTL_HOURS", 24).toLong()),
        visitorMailDailyCap = int("VISITOR_MAIL_DAILY_CAP", 200),
        maxUnconfirmedPerAddress = int("MAX_UNCONFIRMED_PER_ADDRESS", 3),
        notifyRetention = Duration.ofDays(int("NOTIFY_RETENTION_DAYS", 365).toLong()),
        photoRetention = Duration.ofDays(int("PHOTO_RETENTION_DAYS", 30).toLong()),
        uploadMaxBytes = int("UPLOAD_MAX_BYTES", 5 * 1024 * 1024 + 64 * 1024).toLong(),
        uploadConcurrency = int("UPLOAD_CONCURRENCY", 4),
        uploadReadTimeout = seconds("UPLOAD_READ_TIMEOUT_SECONDS", 30),
        smtp = SmtpConfig(
          host = smtpHost,
          port = int("SMTP_PORT", 587),
          user = value("SMTP_USER"),
          password = value("SMTP_PASSWORD"),
          from = smtpFrom,
          security = security,
        ),
        rateLimitPerHour = int("RATE_LIMIT_PER_HOUR", 5),
        dailyQueueCap = dailyQueueCap,
        dailySendCap = int("DAILY_SEND_CAP", 50),
        maxAttempts = int("MAX_ATTEMPTS", 5),
        retryBase = seconds("RETRY_BASE_SECONDS", 300),
        retryMax = seconds("RETRY_MAX_SECONDS", 21600),
        transportPause = seconds("TRANSPORT_PAUSE_SECONDS", 60),
        breakerThreshold = int("BREAKER_THRESHOLD", 5),
        breakerPause = seconds("BREAKER_PAUSE_SECONDS", 3600),
        breakerMaxPause = seconds("BREAKER_MAX_PAUSE_SECONDS", 86400),
        workerPoll = seconds("WORKER_POLL_SECONDS", 15),
        shutdownWait = seconds("SHUTDOWN_WAIT_SECONDS", 40),
        restaurantMinInterval = restaurantMinInterval,
        restaurantDailyCap = nonNegativeInt("RESTAURANT_DAILY_CAP", 10),
        maintenanceInterval = seconds("MAINTENANCE_INTERVAL_SECONDS", 300),
        websiteUrl = optionalUrl("WEBSITE_URL"),
        senderName = required("SENDER_NAME"),
        initiativeName = required("INITIATIVE_NAME"),
        extraJunkDomains = extraJunkDomains,
        trustForwardedHeaders = bool("TRUST_FORWARDED_HEADERS", false),
        trustedProxyCount = int("TRUSTED_PROXY_COUNT", 1),
        readReceiptEnabled = bool("READ_RECEIPT_ENABLED", false),
        listUnsubscribeEnabled = bool("LIST_UNSUBSCRIBE_ENABLED", false),
        admin = admin,
        adminQueueReserve = adminQueueReserve,
        overpassUrl = publicEndpoint("OVERPASS_URL", "Overpass", value("OVERPASS_URL") ?: "https://api.overpass.ch/v1/interpreter"),
        overpassApiKey = value("OVERPASS_API_KEY")?.let { key ->
          // A header value: no spaces or control characters. The value is never echoed.
          if (key.any { it.code <= 32 || it.code >= 127 }) problems += "OVERPASS_API_KEY must not contain spaces or control characters"
          Secret(key)
        },
        discoveryMaxPlaces = int("DISCOVERY_MAX_PLACES", 300),
        lookupRateLimitPerHour = int("LOOKUP_RATE_LIMIT_PER_HOUR", 10),
        lookupNetRateLimitPerHour = int("LOOKUP_NET_RATE_LIMIT_PER_HOUR", 30),
        detailsRateLimitPerHour = int("DETAILS_RATE_LIMIT_PER_HOUR", 30),
        detailsNetRateLimitPerHour = int("DETAILS_NET_RATE_LIMIT_PER_HOUR", 90),
        lookupGlobalPerHour = nonNegativeInt("LOOKUP_GLOBAL_PER_HOUR", 120),
        lookupTimeout = lookupTimeout,
        lookupLockWait = lookupLockWait,
        photonUrl = publicEndpoint("PHOTON_URL", "Photon", value("PHOTON_URL") ?: "https://photon.komoot.io/api/"),
        tilesBaseUrl = tilesUrl("TILES_BASE_URL"),
        suggestRateLimitPerHour = int("SUGGEST_RATE_LIMIT_PER_HOUR", 120),
        suggestNetRateLimitPerHour = int("SUGGEST_NET_RATE_LIMIT_PER_HOUR", 360),
        suggestGlobalPerHour = nonNegativeInt("SUGGEST_GLOBAL_PER_HOUR", 1800),
        suggestTimeout = seconds("SUGGEST_TIMEOUT_SECONDS", 3),
        suggestMaxRows = int("SUGGEST_MAX_ROWS", 6),
        mailRedirectTo = mailRedirectTo,
      )
      if (problems.isNotEmpty()) throw ConfigException(problems)
      return config
    }
  }
}
