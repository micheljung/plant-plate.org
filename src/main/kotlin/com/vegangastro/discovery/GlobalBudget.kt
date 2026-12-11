package com.vegangastro.discovery

import java.time.Clock

/**
 * The process-wide hourly budget of visitor Overpass requests (`LOOKUP_GLOBAL_PER_HOUR`), charged by
 * [OverpassPlaceSource.findByName] inside the Overpass lock, right before a request. A fixed window
 * per clock hour: across an hour boundary up to `2 x perHour` charges can succeed within minutes
 * (accepted; Overpass fair use is counted per day). With [perHour] 0 nothing is ever charged.
 */
class GlobalBudget(private val perHour: Int, private val clock: Clock) {
  private var window = -1L
  private var used = 0

  @Synchronized
  fun tryCharge(): Boolean {
    roll()
    if (used >= perHour) return false
    used++
    return true
  }

  /** Units left in the current window. */
  @Synchronized
  fun remaining(): Int {
    roll()
    return perHour - used
  }

  private fun roll() {
    val now = clock.millis() / HOUR_MILLIS
    if (now != window) {
      window = now
      used = 0
    }
  }

  override fun toString(): String = "GlobalBudget(perHour=$perHour)"

  private companion object {
    const val HOUR_MILLIS = 3_600_000L
  }
}
