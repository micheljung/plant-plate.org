package com.vegangastro.support

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class MutableClock(@Volatile var now: Instant) : Clock() {
  fun advance(by: Duration) {
    now = now.plus(by)
  }

  override fun instant(): Instant = now

  override fun getZone(): ZoneId = ZoneOffset.UTC

  override fun withZone(zone: ZoneId): Clock = throw UnsupportedOperationException()
}
