package com.plantplate.db

import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The stop rule's lookups use indexes: SQLite pushes `m.recipient_id = <outer>` into every branch of the
 * `mail_stopped` view, so each correlated check is a few index searches, never a scan of `submission` or
 * `recipient`. The probes have the correlation shapes of the queries that use the view (Outbox.sq, Request.sq).
 */
class MailStopPlanTest {
  private val dir = Files.createTempDirectory("plant-plate-plan").toFile()
  private val path = dir.resolve("test.db").path

  @AfterTest
  fun tearDown() {
    dir.deleteRecursively()
  }

  private val stopped = "SELECT 1 FROM mail_stopped m WHERE m.recipient_id = "

  private val probes = mapOf(
    "claim" to "UPDATE outbox SET status = 'sending' WHERE id = 1 AND status = 'queued' AND NOT EXISTS ($stopped outbox.recipient_id)",
    "selectDueRestaurant" to "SELECT o.id FROM outbox o WHERE o.id = 1 AND NOT EXISTS ($stopped o.recipient_id)",
    "skipStopped" to "UPDATE outbox SET status = 'skipped' WHERE kind = 'restaurant' AND status = 'queued' AND EXISTS ($stopped outbox.recipient_id)",
    "enqueueRestaurantMail" to "SELECT q.id FROM request q WHERE q.id = 1 AND NOT EXISTS ($stopped q.recipient_id)",
    "wipeDone" to "UPDATE request SET email_enc = NULL WHERE id = 1 AND EXISTS ($stopped request.recipient_id)",
  )

  @Test
  fun everyStopCheckSearchesIndexesOnly() {
    Database.open(path).close()
    DriverManager.getConnection("jdbc:sqlite:$path").use { c ->
      for ((name, sql) in probes) {
        val plan = c.createStatement().use { s ->
          s.executeQuery("EXPLAIN QUERY PLAN $sql").use { rs -> buildList { while (rs.next()) add(rs.getString(4)) } }
        }
        assertTrue(plan.none { it.startsWith("SCAN") }, "$name: $plan")
        for (branch in listOf("SEARCH submission USING", "SEARCH s USING", "SEARCH r USING INTEGER PRIMARY KEY", "SEARCH recipient USING INTEGER PRIMARY KEY")) {
          assertTrue(plan.any { it.startsWith(branch) }, "$name: $branch in $plan")
        }
      }
    }
  }
}
