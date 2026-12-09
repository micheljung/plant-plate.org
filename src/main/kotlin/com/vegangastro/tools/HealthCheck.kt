package com.vegangastro.tools

import java.net.HttpURLConnection
import java.net.URI
import kotlin.system.exitProcess

/** Container HEALTHCHECK: exits 0 if `GET /health` on `$PORT` (default 8080) answers 200, otherwise 1. */
fun main() {
  val port = System.getenv("PORT")?.trim()?.takeIf { it.isNotEmpty() } ?: "8080"
  val ok = try {
    val connection = URI("http://127.0.0.1:$port/health").toURL().openConnection() as HttpURLConnection
    connection.connectTimeout = 3_000
    connection.readTimeout = 3_000
    connection.responseCode == 200
  } catch (e: Exception) {
    false
  }
  exitProcess(if (ok) 0 else 1)
}
