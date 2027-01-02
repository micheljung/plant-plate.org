package com.plantplate.mail

import com.plantplate.config.SmtpConfig
import com.plantplate.config.SmtpSecurity
import com.plantplate.support.ScriptedSmtpStub
import com.plantplate.support.ScriptedSmtpStub.Action
import com.plantplate.support.ScriptedSmtpStub.Close
import com.plantplate.support.ScriptedSmtpStub.Reply
import com.plantplate.support.ScriptedSmtpStub.ReplyThenClose
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** The real Angus client, through [JakartaMailer], against a scripted SMTP stub (plan Step 3 table). */
class SmtpStubIntegrationTest {
  private val mail = OutgoingMail("info@restaurant.ch", "Betreff", "Text", "<p>Text</p>")

  private fun mailer(port: Int, user: String? = null) = JakartaMailer(
    SmtpConfig("127.0.0.1", port, user, user?.let { "secret" }, "sender@plant-plate.test", SmtpSecurity.NONE),
    "Sender",
  )

  /** Runs one send against a stub; returns null on success, else the [MailerException]. */
  private fun run(user: String? = null, script: (String) -> Action?): Pair<MailerException?, List<String>> =
    ScriptedSmtpStub(script).use { stub ->
      val failure = attempt(stub.port, user)
      failure to stub.received.toList()
    }

  private fun attempt(port: Int, user: String? = null): MailerException? = runBlocking {
    withTimeout(30_000) {
      try {
        mailer(port, user).send(mail)
        null
      } catch (e: MailerException) {
        e
      }
    }
  }

  private fun expect(kind: FailureKind, code: Int?, enhanced: String?, result: Pair<MailerException?, List<String>>) {
    val e = assertNotNull(result.first, "expected $kind, got success (stub saw ${result.second})")
    assertEquals(kind, e.kind, "stub saw ${result.second}; got $e")
    assertEquals(code, e.code)
    assertEquals(enhanced, e.enhanced)
    assertNull(e.message)
    assertNull(e.cause)
  }

  @Test
  fun rcpt450IsTransient() =
    expect(FailureKind.TransientBeforeData, 450, "4.2.0", run { if (it == "RCPT") Reply("450 4.2.0 Greylisted") else null })

  @Test
  fun rcpt550UnknownUserIsPermanent() {
    val result = run { if (it == "RCPT") Reply("550 5.1.1 <info@restaurant.ch>: user unknown") else null }
    expect(FailureKind.PermanentBeforeData, 550, "5.1.1", result)
    assertEquals("RCPT TO", result.first!!.command)
    assertTrue("DATA" !in result.second)
  }

  @Test
  fun rcpt550PolicyIsPermanent() =
    expect(FailureKind.PermanentBeforeData, 550, "5.7.1", run { if (it == "RCPT") Reply("550 5.7.1 Rejected by policy") else null })

  @Test
  fun mailFrom451IsTransportUnavailable() {
    val result = run { if (it == "MAIL") Reply("451 4.3.0 Try later") else null }
    expect(FailureKind.TransportUnavailable, 451, "4.3.0", result)
    assertEquals("MAIL FROM", result.first!!.command)
    assertTrue("RCPT" !in result.second)
  }

  @Test
  fun mailFrom553IsTransportUnavailable() =
    expect(FailureKind.TransportUnavailable, 553, "5.1.8", run { if (it == "MAIL") Reply("553 5.1.8 Bad sender") else null })

  @Test
  fun rcpt421IsTransportUnavailable() =
    expect(FailureKind.TransportUnavailable, 421, "4.3.2", run { if (it == "RCPT") Reply("421 4.3.2 Shutting down") else null })

  @Test
  fun mailFrom421ThenSocketCloseIsTransportUnavailableOrAfterData() =
    acceptEither("421 on MAIL FROM, then socket close", run { if (it == "MAIL") ReplyThenClose("421 4.3.2 Bye") else null })

  @Test
  fun rcpt421ThenSocketCloseIsTransportUnavailableOrAfterData() =
    acceptEither("421 on RCPT, then socket close", run { if (it == "RCPT") ReplyThenClose("421 4.3.2 Bye") else null })

  /** Plan Step 3: `TransportUnavailable` expected, `AfterDataOrUnknown` accepted; the outcome is recorded. */
  private fun acceptEither(scenario: String, result: Pair<MailerException?, List<String>>) {
    val e = assertNotNull(result.first, "$scenario: expected a failure")
    println("SmtpStubIntegrationTest[$scenario] -> ${e.kind} (command=${e.command}, code=${e.code}, enhanced=${e.enhanced})")
    assertTrue(e.kind == FailureKind.TransportUnavailable || e.kind == FailureKind.AfterDataOrUnknown, "$scenario: $e")
  }

  @Test
  fun after451OnDotIsAfterData() {
    val result = run { if (it == ".") Reply("451 4.3.0 Local error") else null }
    expect(FailureKind.AfterDataOrUnknown, 451, "4.3.0", result)
    assertEquals(".", result.first!!.command)
  }

  @Test
  fun data554IsAfterData() =
    expect(FailureKind.AfterDataOrUnknown, 554, "5.5.1", run { if (it == "DATA") Reply("554 5.5.1 No valid recipients") else null })

  @Test
  fun connectionDropAfterDataContentIsAfterData() {
    val result = run { if (it == ".") Close else null }
    val e = assertNotNull(result.first)
    assertEquals(FailureKind.AfterDataOrUnknown, e.kind, "$e")
    assertTrue("." in result.second)
  }

  @Test
  fun connectionRefusedIsTransportUnavailable() {
    val e = assertNotNull(attempt(ScriptedSmtpStub.closedPort()))
    assertEquals(FailureKind.TransportUnavailable, e.kind)
    assertEquals("CONNECT", e.command)
  }

  @Test
  fun auth535IsTransportUnavailable() {
    val result = run(user = "user") { if (it == "AUTH") Reply("535 5.7.8 Authentication failed") else null }
    val e = assertNotNull(result.first)
    assertEquals(FailureKind.TransportUnavailable, e.kind)
    assertEquals("AUTH", e.command)
    assertTrue("MAIL" !in result.second)
  }

  @Test
  fun successThenConnectionDropOnQuitIsSuccess() {
    val (failure, received) = run { if (it == "QUIT") Close else null }
    if (failure != null) fail("expected success, got $failure")
    assertEquals(listOf("EHLO", "MAIL", "RCPT", "DATA", ".", "QUIT"), received)
  }

  @Test
  fun replyToIsOnTheWireOnlyWhenSet() {
    fun headers(message: OutgoingMail): List<String> = ScriptedSmtpStub().use { stub ->
      runBlocking { withTimeout(30_000) { mailer(stub.port).send(message) } }
      stub.data.takeWhile { it.isNotEmpty() }
    }
    val withReplyTo = headers(mail.copy(replyTo = "visitor+tag@visitor.ch"))
    assertEquals(listOf("Reply-To: visitor+tag@visitor.ch"), withReplyTo.filter { it.startsWith("Reply-To:", ignoreCase = true) })
    assertTrue(headers(mail).none { it.startsWith("Reply-To:", ignoreCase = true) })
  }

  @Test
  fun listUnsubscribeIsOnTheWireOnlyWhenSet() {
    fun headers(message: OutgoingMail): List<String> = ScriptedSmtpStub().use { stub ->
      runBlocking { withTimeout(30_000) { mailer(stub.port).send(message) } }
      stub.data.takeWhile { it.isNotEmpty() }
    }
    val set = headers(mail.copy(listUnsubscribe = "https://plant-plate.test/optout/AAAAAAAAAAAAAAAAAAAAAA"))
    assertEquals(listOf("List-Unsubscribe: <https://plant-plate.test/optout/AAAAAAAAAAAAAAAAAAAAAA>"), set.filter { it.startsWith("List-Unsubscribe:", ignoreCase = true) })
    assertEquals(listOf("List-Unsubscribe-Post: List-Unsubscribe=One-Click"), set.filter { it.startsWith("List-Unsubscribe-Post:", ignoreCase = true) })
    assertTrue(headers(mail).none { it.startsWith("List-Unsubscribe", ignoreCase = true) })
  }

  @Test
  fun plainSuccess() {
    val (failure, received) = run { null }
    assertNull(failure)
    assertEquals(listOf("EHLO", "MAIL", "RCPT", "DATA", ".", "QUIT"), received)
  }
}
