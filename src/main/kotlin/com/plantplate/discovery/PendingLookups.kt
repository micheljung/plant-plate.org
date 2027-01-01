package com.plantplate.discovery

import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * One found match waiting for its request: the address and the business it belongs to ([osmId] like
 * `node/1`, [city] possibly null, [website] already reduced by rule W, [storableUrl]), plus [street]
 * and [websiteHost], only to show the place again with the request form after an invalid post, and the
 * mail [languageHint] a basket request uses for this place.
 * [toString] holds no field, so an entry can never reach a log.
 */
class PendingMatch(
  val address: String,
  val osmId: String,
  val name: String,
  val city: String?,
  val website: String?,
  val street: String? = null,
  val websiteHost: String? = null,
  val languageHint: String? = null,
) {
  override fun toString(): String = "PendingMatch"
}

/** The matches one lookup found, in match order; [toString] holds no address or business field. */
class PendingLookup(val matches: List<PendingMatch>, val expiresAt: Instant) {
  override fun toString(): String = "PendingLookup(matches=${matches.size})"
}

/**
 * The volatile lookup-to-request handoff: a random 128-bit id (22 base64url characters) per lookup
 * with matches, kept for [ttl], spent by the first [take]. Nothing is persisted; a restart drops
 * every entry. No capacity check: each [put] follows a charged Overpass request, so live entries are
 * bounded by the global budget (at most `2 x LOOKUP_GLOBAL_PER_HOUR` within one TTL). Expired
 * entries are swept on every [put]. [toString] holds neither ids nor addresses nor business fields.
 */
class PendingLookups(
  private val clock: Clock,
  private val ttl: Duration = TTL,
  private val random: SecureRandom = SecureRandom(),
) {
  private val entries = ConcurrentHashMap<String, PendingLookup>()

  val size: Int get() = entries.size

  /** Stores the lookup's [matches] and returns its new id. */
  fun put(matches: List<PendingMatch>): String {
    val now = clock.instant()
    entries.values.removeIf { !now.isBefore(it.expiresAt) }
    val entry = PendingLookup(matches.toList(), now.plus(ttl))
    while (true) {
      val id = newId()
      if (entries.putIfAbsent(id, entry) == null) return id
    }
  }

  /**
   * Removes and returns the entry for [id] if it exists and has not expired; null otherwise. A
   * malformed id is rejected before the map is touched. The entry is spent whatever the caller does next.
   */
  fun take(id: String?): PendingLookup? {
    if (id == null || !idFormat.matches(id)) return null
    val entry = entries.remove(id) ?: return null
    return entry.takeIf { clock.instant().isBefore(it.expiresAt) }
  }

  /** The live entry for [id] without spending it (an invalid request post shows the form again); null like [take]. */
  fun peek(id: String?): PendingLookup? {
    if (id == null || !idFormat.matches(id)) return null
    return entries[id]?.takeIf { clock.instant().isBefore(it.expiresAt) }
  }

  private fun newId(): String {
    val bytes = ByteArray(16)
    random.nextBytes(bytes)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
  }

  override fun toString(): String = "PendingLookups(size=$size)"

  companion object {
    val TTL: Duration = Duration.ofMinutes(15)
    private val idFormat = Regex("^[A-Za-z0-9_-]{22}$")
  }
}
