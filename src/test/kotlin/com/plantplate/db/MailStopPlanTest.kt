package com.plantplate.db

import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The stop rule's lookups use indexes: every query that uses the `mail_stopped` view, read verbatim
 * from its `.sq` file, is planned by SQLite with `m.recipient_id = <outer>` pushed into each branch of
 * the view, so the check is a search of the `submission(recipient_id)` unique index and the recipient
 * primary key, never a scan of `submission` or `recipient`.
 */
class MailStopPlanTest {
  private val dir = Files.createTempDirectory("plant-plate-plan").toFile()
  private val path = dir.resolve("test.db").path

  @AfterTest
  fun tearDown() {
    dir.deleteRecursively()
  }

  private val sqDir = File("src/main/sqldelight/com/plantplate/db")

  /** The statement labelled [label] in [file]: from the line after `label:` to the first `;`, comments removed. */
  private fun statement(file: String, label: String): String {
    val lines = sqDir.resolve(file).readLines()
    val start = lines.indexOfFirst { it.trim() == "$label:" }
    check(start >= 0) { "$label not in $file" }
    val body = lines.drop(start + 1).map { it.substringBefore("--") }.joinToString("\n")
    return body.substringBefore(";")
  }

  private val queries = mapOf(
    "enqueueRestaurantMail" to statement("Outbox.sq", "enqueueRestaurantMail"),
    "selectDueRestaurant" to statement("Outbox.sq", "selectDueRestaurant"),
    "claim" to statement("Outbox.sq", "claim"),
    "skipStopped" to statement("Outbox.sq", "skipStopped"),
    "selectUnenqueued" to statement("Request.sq", "selectUnenqueued"),
    "wipeDone" to statement("Request.sq", "wipeDone"),
  )

  @Test
  fun everyStopRuleQuerySearchesTheRecipientIdUniqueIndex() {
    Database.open(path).close()
    DriverManager.getConnection("jdbc:sqlite:$path").use { c ->
      for ((name, sql) in queries) {
        assertTrue("mail_stopped" in sql, name)
        val plan = c.prepareStatement("EXPLAIN QUERY PLAN $sql").use { s ->
          for (i in 1..s.parameterMetaData.parameterCount) s.setNull(i, java.sql.Types.NULL)
          s.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(4)) } }
        }
        assertTrue(plan.any { Regex("""SEARCH \w+ USING (COVERING )?INDEX sqlite_autoindex_submission_1 \(recipient_id=\?\)""").matches(it) }, "$name: $plan")
        assertTrue(plan.any { Regex("""SEARCH (recipient|r) USING INTEGER PRIMARY KEY \(rowid=\?\)""").matches(it) }, "$name: $plan")
        assertTrue(plan.none { Regex("""SCAN (submission|recipient|sub|s|r|m)\b.*""").matches(it) }, "$name: $plan")
      }
    }
  }
}
