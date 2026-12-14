package com.plantplate.tools

import java.io.File
import java.sql.DriverManager
import kotlin.system.exitProcess

/**
 * Read-only dump of the outbox: `./gradlew inspectDb --args=data/plant-plate.db`. One line per mail:
 * id, kind, the recipient domain of a restaurant mail (never a full address, never a visitor field),
 * status, failure_kind and attempts.
 */
fun main(args: Array<String>) {
  val path = args.firstOrNull()
  if (path == null || !File(path).isFile) {
    System.err.println("usage: inspectDb --args=<path to existing SQLite file>")
    exitProcess(2)
  }
  DriverManager.getConnection("jdbc:sqlite:file:$path?mode=ro").use { connection ->
    connection.createStatement().use { statement ->
      statement.executeQuery(
        """
        SELECT o.id, o.kind, CASE WHEN o.kind = 'restaurant' THEN r.address END, o.status,
          COALESCE(o.failure_kind, '-'), o.attempts
        FROM outbox o LEFT JOIN recipient r ON r.id = o.recipient_id
        ORDER BY o.id
        """.trimIndent(),
      ).use { rows ->
        println("id\tkind\tdomain\tstatus\tfailure_kind\tattempts")
        while (rows.next()) {
          val domain = rows.getString(3)?.substringAfterLast('@') ?: "-"
          println("${rows.getLong(1)}\t${rows.getString(2)}\t$domain\t${rows.getString(4)}\t${rows.getString(5)}\t${rows.getInt(6)}")
        }
      }
    }
  }
}
