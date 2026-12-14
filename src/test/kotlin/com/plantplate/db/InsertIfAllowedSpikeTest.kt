package com.plantplate.db

import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class InsertIfAllowedSpikeTest {
  private val dir = Files.createTempDirectory("plant-plate-spike").toFile()
  private val db = Database.open(dir.resolve("spike.db").path)

  @AfterTest
  fun tearDown() {
    db.close()
    dir.deleteRecursively()
  }

  /** The new row's id (RETURNING), or null on a conflict or at the cap. */
  private fun insert(address: String, token: String, now: Long = 1_000L, queueCap: Long = 10L): Long? =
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
    ).executeAsOneOrNull()

  @Test
  fun insertReturnsTheIdOfANewAddress() {
    assertNotNull(insert("info@restaurant.ch", "t1"))
  }

  @Test
  fun insertReturnsNoRowOnConflict() {
    assertNotNull(insert("info@restaurant.ch", "t1"))
    assertNull(insert("info@restaurant.ch", "t2"))
  }

  @Test
  fun insertReturnsNoRowWhenQueueCapReached() {
    assertNotNull(insert("a@restaurant.ch", "t1", queueCap = 2L))
    assertNotNull(insert("b@restaurant.ch", "t2", queueCap = 2L))
    assertNull(insert("c@restaurant.ch", "t3", queueCap = 2L))
  }
}
