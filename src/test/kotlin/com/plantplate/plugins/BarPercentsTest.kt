package com.plantplate.plugins

import kotlin.test.Test
import kotlin.test.assertEquals

/** The bar's percentages: largest remainder, a visible sliver for every non-zero count, 100 in total. */
class BarPercentsTest {
  @Test
  fun allZeroIsAnEmptyTrack() = assertEquals(listOf(0, 0, 0), barPercents(0, 0, 0))

  @Test
  fun exactSharesStayExact() {
    assertEquals(listOf(25, 50, 25), barPercents(1, 2, 1))
    assertEquals(listOf(100, 0, 0), barPercents(7, 0, 0))
    assertEquals(listOf(0, 0, 100), barPercents(0, 0, 3))
  }

  @Test
  fun largestRemainderTakesTheLeftoverPoints() {
    // 33.33 each: one point left, the tie goes to the first segment.
    assertEquals(listOf(34, 33, 33), barPercents(1, 1, 1))
    // 16.67 / 33.33 / 50: the largest remainder (0.67) wins.
    assertEquals(listOf(17, 33, 50), barPercents(1, 2, 3))
    // 14.29 / 28.57 / 57.14: remainders 0.29, 0.57, 0.14.
    assertEquals(listOf(14, 29, 57), barPercents(1, 2, 4))
  }

  @Test
  fun aNonZeroCountIsNeverHidden() {
    // 0.1 % rounds to 0; it gets 1, taken from the largest segment.
    assertEquals(listOf(1, 99, 0), barPercents(1, 999, 0))
    assertEquals(listOf(1, 1, 98), barPercents(1, 1, 998))
  }

  @Test
  fun alwaysSumsToHundred() {
    for (a in 0L..12) for (b in 0L..12) for (c in 0L..12) {
      if (a + b + c == 0L) continue
      val p = barPercents(a, b, c)
      assertEquals(100, p.sum(), "$a $b $c")
      for ((count, percent) in listOf(a, b, c).zip(p)) assertEquals(count > 0, percent > 0, "$a $b $c: $p")
    }
    assertEquals(100, barPercents(1_000_000_000, 3, 7).sum())
  }
}
