package com.plantplate.support

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A single-connection SMTP server on an ephemeral 127.0.0.1 port. Each received command verb
 * (`EHLO`, `MAIL`, `RCPT`, `DATA`, `.` for the end of the message, `QUIT`, ...) is passed to
 * [script]; `null` means the default happy-path reply. The message lines between `DATA` and `.`
 * are kept in [data].
 */
class ScriptedSmtpStub(private val script: (verb: String) -> Action? = { null }) : AutoCloseable {
  sealed interface Action
  data class Reply(val text: String) : Action
  data class ReplyThenClose(val text: String) : Action
  data object Close : Action

  private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply { soTimeout = 10_000 }
  val port: Int = server.localPort
  val received: MutableList<String> = Collections.synchronizedList(mutableListOf())
  val data: MutableList<String> = Collections.synchronizedList(mutableListOf())
  private val worker = thread(name = "smtp-stub-$port", isDaemon = true) { runCatching { serve() } }

  private fun default(verb: String): Action = when (verb) {
    "EHLO" -> Reply("250-stub.test\r\n250-AUTH PLAIN\r\n250 8BITMIME")
    "DATA" -> Reply("354 go ahead")
    "QUIT" -> ReplyThenClose("221 2.0.0 bye")
    "AUTH" -> Reply("235 2.7.0 ok")
    else -> Reply("250 2.0.0 ok")
  }

  private fun serve() {
    server.accept().use { socket ->
      socket.soTimeout = 10_000
      val input = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
      val out = socket.getOutputStream()
      fun send(text: String) {
        out.write("$text\r\n".toByteArray(Charsets.UTF_8))
        out.flush()
      }
      send("220 stub.test ESMTP")
      var inData = false
      while (true) {
        val line = input.readLine() ?: return
        val verb = if (inData) {
          if (line != ".") {
            data += line
            continue
          }
          inData = false
          "."
        } else {
          line.substringBefore(' ').substringBefore(':').uppercase()
        }
        received += verb
        val action = script(verb) ?: default(verb)
        if (verb == "DATA" && action is Reply && action.text.startsWith("354")) inData = true
        when (action) {
          is Reply -> send(action.text)
          is ReplyThenClose -> return send(action.text)
          Close -> return
        }
      }
    }
  }

  override fun close() {
    server.close()
    worker.join(TimeUnit.SECONDS.toMillis(15))
  }

  companion object {
    /** A port with nothing listening (bound once, then released). */
    fun closedPort(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
  }
}
