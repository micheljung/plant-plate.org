package com.vegangastro.tools

import java.io.File
import java.sql.DriverManager
import kotlin.system.exitProcess

/** Read-only dump of the recipient table: `./gradlew inspectDb --args=data/vegan-gastro.db`. */
fun main(args: Array<String>) {
  val path = args.firstOrNull()
  if (path == null || !File(path).isFile) {
    System.err.println("usage: inspectDb --args=<path to existing SQLite file>")
    exitProcess(2)
  }
  DriverManager.getConnection("jdbc:sqlite:file:$path?mode=ro").use { connection ->
    connection.createStatement().use { statement ->
      statement.executeQuery(
        "SELECT address, status, COALESCE(failure_kind, '-'), attempts FROM recipient ORDER BY id",
      ).use { rows ->
        println("address\tstatus\tfailure_kind\tattempts")
        while (rows.next()) {
          println("${rows.getString(1)}\t${rows.getString(2)}\t${rows.getString(3)}\t${rows.getInt(4)}")
        }
      }
    }
  }
}
