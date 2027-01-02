package com.plantplate.outreach

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** [MenuPhoto.process]: at most two decodes at a time, and a caller that gets no slot in time is told so. */
class MenuPhotoConcurrencyTest {
  @Test
  fun atMostTwoDecodesRunAtATime() = runBlocking<Unit> {
    val inFlight = AtomicInteger()
    val peak = AtomicInteger()
    val work = { bytes: ByteArray ->
      peak.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
      Thread.sleep(50)
      inFlight.decrementAndGet()
      bytes
    }
    val results = (1..10).map { async(Dispatchers.Default) { MenuPhoto.process(byteArrayOf(1), 30.seconds, work) } }.awaitAll()
    assertTrue(results.all { it is MenuPhoto.Result.Ok })
    assertEquals(2, peak.get())
  }

  @Test
  fun aCallerWithoutASlotInTimeGetsBusyAndNothingRuns() = runBlocking<Unit> {
    val release = CountDownLatch(1)
    val started = CountDownLatch(2)
    val blocking = { bytes: ByteArray ->
      started.countDown()
      release.await(10, TimeUnit.SECONDS)
      bytes
    }
    val holders = (1..2).map { async(Dispatchers.Default) { MenuPhoto.process(byteArrayOf(1), 5.seconds, blocking) } }
    assertTrue(started.await(5, TimeUnit.SECONDS))
    val ran = AtomicInteger()
    val busy = MenuPhoto.process(byteArrayOf(1), 100.milliseconds) { ran.incrementAndGet(); it }
    assertEquals(MenuPhoto.Result.Busy, busy)
    assertEquals(0, ran.get())
    release.countDown()
    assertTrue(holders.awaitAll().all { it is MenuPhoto.Result.Ok })
    // The permits are back.
    assertTrue(MenuPhoto.process(byteArrayOf(1), 1.seconds) { it } is MenuPhoto.Result.Ok)
  }
}
