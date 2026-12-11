package com.vegangastro.discovery

import com.vegangastro.support.MutableClock
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GlobalBudgetTest {
  private val clock = MutableClock(Instant.parse("2026-12-08T10:00:00Z"))

  @Test
  fun theBudgetIsSpentWithinTheHourAndRefilledInTheNext() {
    val budget = GlobalBudget(3, clock)
    repeat(3) { assertTrue(budget.tryCharge(), "charge ${it + 1}") }
    assertFalse(budget.tryCharge())
    assertEquals(0, budget.remaining())
    clock.advance(Duration.ofMinutes(59))
    assertFalse(budget.tryCharge(), "same clock hour")
    clock.advance(Duration.ofMinutes(1))
    assertEquals(3, budget.remaining())
    assertTrue(budget.tryCharge())
    assertEquals(2, budget.remaining())
  }

  @Test
  fun aFixedWindowAllowsTwiceTheBudgetAcrossAnHourBoundary() {
    val budget = GlobalBudget(2, clock)
    clock.now = Instant.parse("2026-12-08T10:59:59Z")
    repeat(2) { assertTrue(budget.tryCharge()) }
    assertFalse(budget.tryCharge())
    clock.now = Instant.parse("2026-12-08T11:00:00Z")
    repeat(2) { assertTrue(budget.tryCharge()) }
    assertFalse(budget.tryCharge())
  }

  @Test
  fun aZeroBudgetNeverCharges() {
    val budget = GlobalBudget(0, clock)
    assertFalse(budget.tryCharge())
    assertEquals(0, budget.remaining())
  }
}
