package com.plantplate.db

import app.cash.sqldelight.db.QueryResult
import com.plantplate.support.FailingDriver
import java.nio.file.Files
import java.sql.SQLException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FailingDriverTest {
  private val dir = Files.createTempDirectory("plant-plate-failing").toFile()
  private val db = Database.open(dir.resolve("f.db").path)

  @AfterTest
  fun tearDown() {
    db.close()
    dir.deleteRecursively()
  }

  private fun FailingDriver.update() = execute(null, "CREATE TABLE IF NOT EXISTS t (x INTEGER)", 0)

  private fun FailingDriver.query() =
    executeQuery(null, "SELECT 1", { c -> QueryResult.Value(c.next().value) }, 0)

  @Test
  fun withoutFailAtEveryQueryThrowsAndUpdatesPass() {
    val driver = FailingDriver(db.driver)
    driver.arm()
    driver.update()
    assertFailsWith<SQLException> { driver.query() }
    assertFailsWith<SQLException> { driver.query() }
  }

  @Test
  fun onlyTheKthArmedCallThrowsCountingBothKinds() {
    for (k in 1..4) {
      val driver = FailingDriver(db.driver, failAt = k)
      // Calls before arm() are neither counted nor failed.
      repeat(5) { driver.update(); driver.query() }
      driver.arm()
      val outcomes = listOf<() -> Unit>({ driver.update() }, { driver.query() }, { driver.update() }, { driver.query() }, { driver.query() })
        .map { call -> runCatching { call() }.isFailure }
      assertEquals(List(5) { it == k - 1 }, outcomes, "k=$k")
      assertTrue(driver.fired)
    }
  }

  @Test
  fun notFiredBeforeTheKthCall() {
    val driver = FailingDriver(db.driver, failAt = 3)
    driver.arm()
    driver.query()
    driver.update()
    assertFalse(driver.fired)
  }
}
