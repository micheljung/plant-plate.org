package com.vegangastro.discovery

import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** The addresses one lookup found, in match order; [toString] holds no address. */
class PendingLookup(val language: String, val addresses: List<String>, val expiresAt: Instant) {
  override fun toString(): String = "PendingLookup(language=$language, matches=${addresses.size})"
}

/**
 * The volatile lookup-to-confirm handoff: a random 128-bit id (22 base64url characters) per lookup
 * with matches, kept for [ttl], spent by the first [take]. Nothing is persisted; a restart drops
 * every entry. No capacity check: each [put] follows a charged Overpass request, so live entries are
 * bounded by the global budget (at most `2 x LOOKUP_GLOBAL_PER_HOUR` within one TTL). Expired
 * entries are swept on every [put]. [toString] holds neither ids nor addresses.
 */
class PendingLookups(
  private val clock: Clock,
  private val ttl: Duration = TTL,
  private val random: SecureRandom = SecureRandom(),
) {
  private val entries = ConcurrentHashMap<String, PendingLookup>()

  val size: Int get() = entries.size

  /** Stores the lookup's [addresses] and returns its new id. */
  fun put(language: String, addresses: List<String>): String {
    val now = clock.instant()
    entries.values.removeIf { !now.isBefore(it.expiresAt) }
    val entry = PendingLookup(language, addresses.toList(), now.plus(ttl))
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
