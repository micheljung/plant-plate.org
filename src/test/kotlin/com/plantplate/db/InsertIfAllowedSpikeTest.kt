package com.plantplate.db

import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class InsertIfAllowedSpikeTest {
  private val dir = Files.createTempDirectory("plant-plate-spike").toFile()
  private val db = Database.open(dir.resolve("spike.db").path)

  @AfterTest
  fun tearDown() {
    db.close()
    dir.deleteRecursively()
  }

  private fun insert(address: String, token: String, now: Long = 1_000L, queueCap: Long = 10L): Long =
    db.queries.insertIfAllowed(
      address = address,
      language = "de",
      token = token,
      pixelToken = "p-$token",
      now = now,
      osmRef = null,
      businessName = null,
      businessCity = null,
      businessWebsite = null,
      dayStart = 0L,
      queueCap = queueCap,
    ).value

  @Test
  fun insertReturnsOneOnNewAddress() {
    assertEquals(1L, insert("info@restaurant.ch", "t1"))
  }

  @Test
  fun insertReturnsZeroOnConflict() {
    assertEquals(1L, insert("info@restaurant.ch", "t1"))
    assertEquals(0L, insert("info@restaurant.ch", "t2"))
  }

  @Test
  fun insertReturnsZeroWhenQueueCapReached() {
    assertEquals(1L, insert("a@restaurant.ch", "t1", queueCap = 2L))
    assertEquals(1L, insert("b@restaurant.ch", "t2", queueCap = 2L))
    assertEquals(0L, insert("c@restaurant.ch", "t3", queueCap = 2L))
  }
}
