package com.plantplate.discovery

import com.plantplate.support.MutableClock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PendingLookupsTest {
  private val clock = MutableClock(Instant.parse("2026-12-08T10:00:00Z"))
  private val pending = PendingLookups(clock)
  private val addresses = listOf(
    PendingMatch("zq7kontakt@foo.ch", "node/1", "Zq7Name", "Zq7stadt", "https://zq7.ch/"),
    PendingMatch("info@bar.ch", "way/2", "Bar", null, null),
  )

  @Test
  fun idsAre22Base64UrlCharactersAndUnique() {
    val ids = (1..200).map { pending.put("de", addresses) }
    assertTrue(ids.all { Regex("^[A-Za-z0-9_-]{22}$").matches(it) }, ids.first())
    assertEquals(200, ids.toSet().size)
    assertEquals(200, pending.size)
  }

  @Test
  fun takeReturnsTheEntryOnceOnly() {
    val id = pending.put("en", addresses)
    val entry = assertNotNull(pending.take(id))
    assertEquals("en", entry.language)
    assertEquals(addresses, entry.matches)
    assertNull(pending.take(id), "spent")
    assertEquals(0, pending.size)
  }

  @Test
  fun anEntryExpiresAfterFifteenMinutes() {
    assertEquals(Duration.ofMinutes(15), PendingLookups.TTL)
    val fresh = pending.put("de", addresses)
    val stale = pending.put("de", addresses)
    clock.advance(Duration.ofMinutes(14).plusSeconds(59))
    assertNotNull(pending.take(fresh))
    clock.advance(Duration.ofSeconds(1))
    assertNull(pending.take(stale))
    assertEquals(0, pending.size, "an expired entry is spent by take as well")
  }

  @Test
  fun expiredEntriesAreSweptOnInsert() {
    repeat(3) { pending.put("de", addresses) }
    clock.advance(Duration.ofMinutes(15))
    pending.put("de", addresses)
    assertEquals(1, pending.size)
  }

  @Test
  fun malformedIdsAreRejected() {
    val id = pending.put("de", addresses)
    for (bad in listOf(null, "", id.dropLast(1), id + "A", id.replaceRange(0, 1, "+"), id.replaceRange(0, 1, "="), " $id", "../${id.drop(3)}")) {
      assertNull(pending.take(bad), bad.toString())
    }
    assertNotNull(pending.take(id), "untouched by the malformed attempts")
  }

  @Test
  fun concurrentTakesYieldOneWinner() {
    val pool = Executors.newFixedThreadPool(8)
    try {
      repeat(20) {
        val id = pending.put("de", addresses)
        val start = CountDownLatch(1)
        val takes = (1..8).map { pool.submit<PendingLookup?> { start.await(); pending.take(id) } }
        start.countDown()
        assertEquals(1, takes.count { it.get(10, TimeUnit.SECONDS) != null })
      }
    } finally {
      pool.shutdownNow()
    }
  }

  @Test
  fun toStringHoldsNoAddressOrId() {
    val id = pending.put("de", addresses)
    val entry = assertNotNull(pending.take(pending.put("de", addresses)))
    for (text in listOf(pending.toString(), entry.toString()) + entry.matches.map { it.toString() }) {
      assertFalse(id in text, text)
      for (field in listOf("zq7kontakt", "@", "node/1", "way/2", "Zq7Name", "Zq7stadt", "zq7.ch")) assertFalse(field in text, text)
    }
  }
}
