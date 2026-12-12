package com.plantplate.plugins

import com.plantplate.config.AppConfig
import com.plantplate.db.DatabaseClosedException
import com.plantplate.i18n.uiLang
import com.plantplate.outreach.DatabaseBusyException
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.*
import io.ktor.server.plugins.forwardedheaders.*
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.plugins.statuspages.*
import kotlin.time.Duration.Companion.hours

val SubmitRateLimit = RateLimitName("submit")
val LookupRateLimit = RateLimitName("lookup")
val LookupNetRateLimit = RateLimitName("lookup-net")
val SuggestRateLimit = RateLimitName("suggest")
val SuggestNetRateLimit = RateLimitName("suggest-net")
val UploadRateLimit = RateLimitName("upload")

/**
 * Per-client rate limits: [SubmitRateLimit] for `POST /confirm`, and for `POST /lookup`
 * [LookupRateLimit] per client ([clientKey]) outside [LookupNetRateLimit] per network ([networkKey]);
 * `POST /suggest` likewise with [SuggestRateLimit] outside [SuggestNetRateLimit]; [UploadRateLimit] for
 * `POST /upload/{token}`, per client with the confirm limit's number.
 * The client's address lives only in the limiters' in-memory buckets: never in the DB, logs or
 * metrics. Forwarded headers are trusted only with `TRUST_FORWARDED_HEADERS=true`, and then only
 * the entry added by the outermost of `TRUSTED_PROXY_COUNT` proxies is used.
 */
fun Application.configureRateLimiting(config: AppConfig) {
  if (config.trustForwardedHeaders) {
    install(XForwardedHeaders) { skipLastProxies(config.trustedProxyCount - 1) }
  }
  install(RateLimit) {
    register(SubmitRateLimit) {
      rateLimiter(limit = config.rateLimitPerHour, refillPeriod = 1.hours)
      requestKey { call -> clientKey(call.request.origin.remoteAddress) }
    }
    register(LookupRateLimit) {
      rateLimiter(limit = config.lookupRateLimitPerHour, refillPeriod = 1.hours)
      requestKey { call -> clientKey(call.request.origin.remoteAddress) }
    }
    register(LookupNetRateLimit) {
      rateLimiter(limit = config.lookupNetRateLimitPerHour, refillPeriod = 1.hours)
      requestKey { call -> networkKey(call.request.origin.remoteAddress) }
    }
    register(SuggestRateLimit) {
      rateLimiter(limit = config.suggestRateLimitPerHour, refillPeriod = 1.hours)
      requestKey { call -> clientKey(call.request.origin.remoteAddress) }
    }
    register(SuggestNetRateLimit) {
      rateLimiter(limit = config.suggestNetRateLimitPerHour, refillPeriod = 1.hours)
      requestKey { call -> networkKey(call.request.origin.remoteAddress) }
    }
    register(UploadRateLimit) {
      rateLimiter(limit = config.rateLimitPerHour, refillPeriod = 1.hours)
      requestKey { call -> clientKey(call.request.origin.remoteAddress) }
    }
  }
  // Every handler answers in both shapes ([respondStatus]): a pick-flow fetch gets a no-store fragment.
  install(StatusPages) {
    status(HttpStatusCode.TooManyRequests) { call, status ->
      val ui = call.uiLang()
      call.respondStatus(status, ui, tooManyRequestsView(ui))
    }
    exception<DatabaseClosedException> { call, _ ->
      val ui = call.uiLang()
      call.respondStatus(HttpStatusCode.ServiceUnavailable, ui, unavailableView(ui))
    }
    exception<DatabaseBusyException> { call, _ ->
      val ui = call.uiLang()
      call.respondStatus(HttpStatusCode.ServiceUnavailable, ui, unavailableView(ui))
    }
  }
}

/**
 * The rate-limit bucket for a remote address. Parses IP literals only, so no DNS lookup can
 * happen: brackets and a port are stripped, `::ffff:a.b.c.d` becomes `a.b.c.d` and IPv6 collapses
 * to its /64. Anything else (e.g. `localhost` from the test engine) is returned unchanged.
 */
fun clientKey(raw: String): String {
  val host = stripPort(raw.trim()) ?: return raw
  parseIpv4(host)?.let { return it.joinToString(".") }
  val v6 = parseIpv6(host) ?: return raw
  val mapped = (0 until 10).all { v6[it] == 0 } && v6[10] == 0xff && v6[11] == 0xff
  if (mapped) return (12 until 16).joinToString(".") { v6[it].toString() }
  val groups = (0 until 4).joinToString(":") { Integer.toHexString((v6[2 * it] shl 8) or v6[2 * it + 1]) }
  return "$groups::/64"
}

/**
 * The network bucket for a remote address, parsed like [clientKey]: an IPv4 address (also
 * IPv4-mapped IPv6) becomes its /24, IPv6 its /48. Anything else is returned unchanged.
 */
fun networkKey(raw: String): String {
  val host = stripPort(raw.trim()) ?: return raw
  parseIpv4(host)?.let { return "${it[0]}.${it[1]}.${it[2]}.0/24" }
  val v6 = parseIpv6(host) ?: return raw
  val mapped = (0 until 10).all { v6[it] == 0 } && v6[10] == 0xff && v6[11] == 0xff
  if (mapped) return "${v6[12]}.${v6[13]}.${v6[14]}.0/24"
  val groups = (0 until 3).joinToString(":") { Integer.toHexString((v6[2 * it] shl 8) or v6[2 * it + 1]) }
  return "$groups::/48"
}

/** `[v6]` or `[v6]:port` -> `v6`; `a.b.c.d:port` -> `a.b.c.d`; null when brackets are malformed. */
private fun stripPort(s: String): String? {
  if (s.startsWith("[")) {
    val end = s.indexOf(']')
    if (end < 0) return null
    val rest = s.substring(end + 1)
    if (rest.isNotEmpty() && !(rest.startsWith(":") && rest.length > 1 && rest.drop(1).all(Char::isDigit))) return null
    return s.substring(1, end)
  }
  if (s.count { it == ':' } == 1) {
    val port = s.substringAfter(':')
    if (port.isNotEmpty() && port.all(Char::isDigit)) return s.substringBefore(':')
  }
  return s
}

/** Dotted-quad IPv4 literal -> 4 octets, or null. */
private fun parseIpv4(s: String): IntArray? {
  val parts = s.split('.')
  if (parts.size != 4) return null
  return IntArray(4) { i ->
    val p = parts[i]
    if (p.isEmpty() || p.length > 3 || !p.all(Char::isDigit)) return null
    p.toInt().takeIf { it <= 255 } ?: return null
  }
}

/** IPv6 literal (optional `%zone`, optional trailing dotted quad, `::` compression) -> 16 octets, or null. */
private fun parseIpv6(input: String): IntArray? {
  val s = input.substringBefore('%')
  if (':' !in s) return null
  val halves = s.split("::")
  if (halves.size > 2) return null

  fun groups(part: String): List<Int>? {
    if (part.isEmpty()) return emptyList()
    val out = mutableListOf<Int>()
    val tokens = part.split(':')
    tokens.forEachIndexed { i, t ->
      if (i == tokens.lastIndex && '.' in t) {
        val v4 = parseIpv4(t) ?: return null
        out += (v4[0] shl 8) or v4[1]
        out += (v4[2] shl 8) or v4[3]
      } else {
        if (t.isEmpty() || t.length > 4 || !t.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
        out += t.toInt(16)
      }
    }
    return out
  }

  val head = groups(halves[0]) ?: return null
  val tail = if (halves.size == 2) groups(halves[1]) ?: return null else emptyList()
  // An embedded IPv4 is only allowed at the very end.
  if (halves.size == 2 && halves[0].contains('.')) return null
  val all = if (halves.size == 2) {
    if (head.size + tail.size > 7) return null
    head + List(8 - head.size - tail.size) { 0 } + tail
  } else {
    if (head.size != 8) return null
    head
  }
  return IntArray(16) { i -> if (i % 2 == 0) all[i / 2] shr 8 else all[i / 2] and 0xff }
}

/**
 * A per-client hourly budget charged by hand, for a step inside a route whose other paths must not
 * pay for it (a pick queued at once on `POST /lookup`, which `/confirm`'s [SubmitRateLimit] cannot
 * cover). Fixed one-hour windows per [clientKey]; the keys live only here, in memory, like the
 * limiters' buckets, and windows older than an hour are dropped on the way.
 */
internal class ClientBudget(private val limit: Int, private val clock: java.time.Clock) {
  private class Window(val start: Long, var used: Int)

  private val windows = java.util.concurrent.ConcurrentHashMap<String, Window>()

  /** Charges one unit for [remoteAddress]; false when its budget for the current hour is spent. */
  fun tryCharge(remoteAddress: String): Boolean {
    val now = clock.millis()
    windows.values.removeIf { now - it.start >= HOUR_MS }
    var allowed = false
    windows.compute(clientKey(remoteAddress)) { _, window ->
      val current = window?.takeIf { now - it.start < HOUR_MS } ?: Window(now, 0)
      allowed = current.used < limit
      if (allowed) current.used++
      current
    }
    return allowed
  }

  override fun toString(): String = "ClientBudget"

  private companion object {
    const val HOUR_MS = 3_600_000L
  }
}
