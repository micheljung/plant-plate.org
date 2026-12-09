package com.vegangastro.mail

import jakarta.mail.Address
import jakarta.mail.MessagingException
import jakarta.mail.SendFailedException
import jakarta.mail.internet.InternetAddress
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException
import org.eclipse.angus.mail.smtp.SMTPSendFailedException
import org.eclipse.angus.mail.smtp.SMTPSenderFailedException
import java.net.SocketException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** Exceptions built the way Angus 2.0.5's SMTPTransport builds them (see `mailFrom`, `rcptTo`, `issueSendCommand`). */
class SmtpClassificationTest {
  private val from = InternetAddress("sender@vegan-gastro.test")
  private val to = InternetAddress("info@restaurant.ch")
  private val none = emptyArray<Address>()

  /** `mailFrom()` -> `issueSendCommand` -> SMTPSendFailedException; for 5xx address codes a chained SMTPSenderFailedException. */
  private fun mailFrom(code: Int, reply: String): SMTPSendFailedException {
    val cmd = "MAIL FROM:<${from.address}>"
    val ex = SMTPSendFailedException(cmd, code, reply, null, null, arrayOf(to), null)
    if (code in setOf(550, 553, 503, 551, 501)) ex.setNextException(SMTPSenderFailedException(from, cmd, code, reply))
    return ex
  }

  /** `rcptTo()` with sendpartial=false: a plain SendFailedException("Invalid Addresses") chaining SMTPAddressFailedException. */
  private fun rcpt(code: Int, reply: String, validSent: Array<Address>? = null): SendFailedException {
    val sfex = SMTPAddressFailedException(to, "RCPT TO:<${to.address}>", code, reply)
    val invalid: Array<Address> = if (code >= 500) arrayOf(to) else none
    val validUnsent: Array<Address> = if (code >= 500) none else arrayOf(to)
    return SendFailedException("Invalid Addresses", sfex, validSent, validUnsent, invalid)
  }

  /** `data()` / `finishData()` -> `issueSendCommand("DATA" | ".")`. */
  private fun afterData(cmd: String, code: Int, reply: String, nested: Exception? = null) =
    SMTPSendFailedException(cmd, code, reply, nested, null, arrayOf(to), null)

  private fun assertKind(kind: FailureKind, command: String?, code: Int?, enhanced: String?, e: Throwable) {
    val result = SmtpFailureClassifier.classify(e)
    assertEquals(kind, result.kind, "$result")
    assertEquals(command, result.command)
    assertEquals(code, result.code)
    assertEquals(enhanced, result.enhanced)
    assertNull(result.message)
    assertNull(result.cause)
    assertFalse(to.address in result.toString(), "$result must not contain the recipient")
  }

  @Test
  fun mailFromTransientIsTransportUnavailable() =
    assertKind(FailureKind.TransportUnavailable, "MAIL FROM", 451, "4.3.0", mailFrom(451, "451 4.3.0 Try again later\n"))

  @Test
  fun mailFromPermanentWithSenderFailedIsTransportUnavailable() =
    assertKind(FailureKind.TransportUnavailable, "MAIL FROM", 553, "5.7.1", mailFrom(553, "553 5.7.1 Sender rejected\n"))

  @Test
  fun mailFrom421IsTransportUnavailable() =
    assertKind(FailureKind.TransportUnavailable, "MAIL FROM", 421, "4.7.0", mailFrom(421, "421 4.7.0 Closing\n"))

  @Test
  fun rcpt4xxIsTransient() =
    assertKind(FailureKind.TransientBeforeData, "RCPT TO", 450, "4.2.0", rcpt(450, "450 4.2.0 Greylisted\n"))

  @Test
  fun rcpt452WithoutEnhancedCodeIsTransient() =
    assertKind(FailureKind.TransientBeforeData, "RCPT TO", 452, null, rcpt(452, "452 Mailbox full\n"))

  @Test
  fun rcpt5xxUnknownUserIsPermanent() =
    assertKind(FailureKind.PermanentBeforeData, "RCPT TO", 550, "5.1.1", rcpt(550, "550 5.1.1 <info@restaurant.ch> unknown\n"))

  @Test
  fun rcpt5xxPolicyIsPermanent() =
    assertKind(FailureKind.PermanentBeforeData, "RCPT TO", 554, "5.7.1", rcpt(554, "554 5.7.1 Relay denied\n"))

  @Test
  fun rcpt421IsTransportUnavailable() =
    assertKind(FailureKind.TransportUnavailable, "RCPT TO", 421, "4.3.2", rcpt(421, "421 4.3.2 Shutting down\n"))

  @Test
  fun rcptWithValidSentAddressesIsAfterData() =
    assertKind(FailureKind.AfterDataOrUnknown, "RCPT TO", 550, "5.1.1", rcpt(550, "550 5.1.1 unknown\n", validSent = arrayOf(to)))

  @Test
  fun enhancedCodeIsParsedOutOfReplyText() {
    val result = SmtpFailureClassifier.classify(rcpt(550, "550 5.1.1 The email account that you tried to reach does not exist\n"))
    assertEquals("5.1.1", result.enhanced)
  }

  @Test
  fun rcptElementUnderNonSendFailedTopLevelIsAfterData() {
    val wrapped = MessagingException("wrapped", SMTPAddressFailedException(to, "RCPT TO:<${to.address}>", 550, "550 5.1.1 x\n"))
    assertKind(FailureKind.AfterDataOrUnknown, "RCPT TO", 550, "5.1.1", wrapped)
  }

  @Test
  fun data5xxIsAfterData() =
    assertKind(FailureKind.AfterDataOrUnknown, "DATA", 554, "5.5.1", afterData("DATA", 554, "554 5.5.1 No valid recipients\n"))

  @Test
  fun dot4xxIsAfterData() =
    assertKind(FailureKind.AfterDataOrUnknown, ".", 451, "4.3.0", afterData(".", 451, "451 4.3.0 Local error\n"))

  @Test
  fun dot421IsAfterDataNotTransport() =
    assertKind(FailureKind.AfterDataOrUnknown, ".", 421, "4.4.2", afterData(".", 421, "421 4.4.2 Timeout\n"))

  @Test
  fun dotWithNestedRcptFailureIsAfterData() {
    // sendPartiallyFailed: SMTPSendFailedException(".") with the RCPT failure chain nested.
    val nested = SMTPAddressFailedException(to, "RCPT TO:<${to.address}>", 450, "450 4.2.0 x\n")
    assertKind(FailureKind.AfterDataOrUnknown, ".", 250, "2.0.0", afterData(".", 250, "250 2.0.0 queued\n", nested))
  }

  @Test
  fun dotEofIsAfterData() =
    assertKind(FailureKind.AfterDataOrUnknown, ".", -1, null, afterData(".", -1, "[EOF]"))

  @Test
  fun ioFailureAfterConnectIsAfterData() =
    assertKind(
      FailureKind.AfterDataOrUnknown, null, null, null,
      MessagingException("Can't send command to SMTP host", SocketException("Broken pipe")),
    )

  @Test
  fun mailFromFoundThroughWrappingException() {
    val wrapped = MessagingException("outer", mailFrom(451, "451 4.3.0 later\n"))
    assertKind(FailureKind.TransportUnavailable, "MAIL FROM", 451, "4.3.0", wrapped)
  }

  @Test
  fun cyclicChainTerminates() {
    val a = MessagingException("a")
    val b = MessagingException("b")
    a.setNextException(b)
    b.setNextException(a)
    assertKind(FailureKind.AfterDataOrUnknown, null, null, null, a)
  }

  @Test
  fun unrelatedExceptionIsAfterData() =
    assertKind(FailureKind.AfterDataOrUnknown, null, null, null, IllegalStateException("info@restaurant.ch"))
}
