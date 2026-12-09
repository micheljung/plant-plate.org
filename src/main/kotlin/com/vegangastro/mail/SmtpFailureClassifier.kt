package com.vegangastro.mail

import jakarta.mail.MessagingException
import jakarta.mail.SendFailedException
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException
import org.eclipse.angus.mail.smtp.SMTPSendFailedException
import org.eclipse.angus.mail.smtp.SMTPSenderFailedException
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Classifies an exception thrown by `Transport.sendMessage` (after a successful connect) by SMTP
 * command, reply code and enhanced status code, never by the top-level exception type alone.
 *
 * Angus 2.0.5 reports `MAIL FROM` failures as [SMTPSendFailedException] (command `MAIL FROM:…`),
 * `RCPT TO` failures as a plain [SendFailedException] chaining [SMTPAddressFailedException]s, and
 * failures at `DATA` / after the final `.` as [SMTPSendFailedException] with command `DATA` / `.`.
 */
object SmtpFailureClassifier {
  private val enhancedCode = Regex("""\b([245])\.(\d{1,3})\.(\d{1,3})\b""")

  private class Element(val command: String, val code: Int, val enhanced: String?)

  fun classify(e: Throwable): MailerException {
    val elements = chain(e).mapNotNull(::element)

    fun Element.failure(kind: FailureKind) = MailerException(kind, command, code, enhanced)

    // Rules are first-match, in this order (plan Step 3 table).
    elements.firstOrNull { it.command == "DATA" || it.command == "." }
      ?.let { return it.failure(FailureKind.AfterDataOrUnknown) }
    elements.firstOrNull { it.command.startsWith("MAIL FROM") }
      ?.let { return it.failure(FailureKind.TransportUnavailable) }
    elements.firstOrNull { it.code == 421 }
      ?.let { return it.failure(FailureKind.TransportUnavailable) }
    if (e is SendFailedException && e.validSentAddresses.isNullOrEmpty()) {
      val rcpt = elements.firstOrNull { it.command.startsWith("RCPT TO") }
      if (rcpt != null && rcpt.code in 400..499) return rcpt.failure(FailureKind.TransientBeforeData)
      if (rcpt != null && rcpt.code in 500..599) return rcpt.failure(FailureKind.PermanentBeforeData)
    }
    return elements.firstOrNull()?.failure(FailureKind.AfterDataOrUnknown)
      ?: MailerException(FailureKind.AfterDataOrUnknown, null, null, null)
  }

  /** The exception, its `getNextException()` and `cause` links, depth first, each element once. */
  private fun chain(root: Throwable): List<Throwable> {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    val out = mutableListOf<Throwable>()
    val stack = ArrayDeque<Throwable>().apply { addLast(root) }
    while (stack.isNotEmpty()) {
      val t = stack.removeLast()
      if (!seen.add(t)) continue
      out += t
      t.cause?.let { stack.addLast(it) }
      (t as? MessagingException)?.nextException?.let { stack.addLast(it) }
    }
    return out
  }

  private fun element(t: Throwable): Element? {
    val (command, code) = when (t) {
      is SMTPSendFailedException -> t.command to t.returnCode
      is SMTPAddressFailedException -> t.command to t.returnCode
      is SMTPSenderFailedException -> t.command to t.returnCode
      else -> return null
    }
    if (command == null) return null
    return Element(verb(command), code, t.message?.let { enhancedCode.find(it)?.value })
  }

  /** `RCPT TO:<a@b.ch> NOTIFY=…` -> `RCPT TO`; the address never leaves this function. */
  private fun verb(command: String): String =
    command.substringBefore(':').trim().uppercase()
}
