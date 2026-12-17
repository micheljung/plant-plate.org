package com.plantplate.discovery

import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * The places `POST /details` fetched, kept for [ttl] so the follow-up lookup of the same pick spends no
 * second Overpass request. Public OSM data only, in memory, at most [capacity] entries (the oldest is
 * dropped first). An entry holds the place's e-mail tag; it is never rendered, stored or logged.
 * [toString] holds no entry.
 */
class PlaceDetailsCache(
  private val clock: Clock,
  private val ttl: Duration = TTL,
  private val capacity: Int = CAPACITY,
) {
  private class Entry(val place: OsmPlace, val expiresAt: Instant)

  // Insertion order is the drop order; every access is under the lock.
  private val entries = LinkedHashMap<OsmRef, Entry>()

  val size: Int get() = synchronized(entries) { entries.size }

  fun put(ref: OsmRef, place: OsmPlace) = synchronized(entries) {
    val now = clock.instant()
    entries.values.removeIf { !now.isBefore(it.expiresAt) }
    entries.remove(ref)
    while (entries.size >= capacity) entries.remove(entries.keys.first())
    entries[ref] = Entry(place, now.plus(ttl))
  }

  /** The fresh place for [ref], else null. */
  fun get(ref: OsmRef): OsmPlace? = synchronized(entries) {
    val entry = entries[ref] ?: return null
    if (!clock.instant().isBefore(entry.expiresAt)) {
      entries.remove(ref)
      return null
    }
    entry.place
  }

  override fun toString(): String = "PlaceDetailsCache(size=$size)"

  companion object {
    val TTL: Duration = Duration.ofMinutes(15)
    const val CAPACITY = 2000
  }
}
