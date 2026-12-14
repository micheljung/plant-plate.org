package com.plantplate.db

import app.cash.sqldelight.db.QueryResult
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** `secure_delete` comes from the driver Properties, so every per-statement connection has it. */
class SecureDeleteTest {
  private val dir = Files.createTempDirectory("plant-plate-secure-delete").toFile()
  private val db = Database.open(dir.resolve("s.db").path)

  @AfterTest
  fun tearDown() {
    db.close()
    dir.deleteRecursively()
  }

  @Test
  fun secureDeleteIsOnForEveryConnection() {
    repeat(3) {
      val value = db.driver.executeQuery(
        null,
        "PRAGMA secure_delete",
        { c -> QueryResult.Value(if (c.next().value) c.getLong(0) else null) },
        0,
      ).value
      assertEquals(1L, value)
    }
  }
}
