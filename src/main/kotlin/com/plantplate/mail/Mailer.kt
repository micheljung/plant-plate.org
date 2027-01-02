package com.plantplate.mail

/**
 * One message to send. [replyTo] (a visitor's address, only with their consent) sets the Reply-To
 * header when not null. [listUnsubscribe] (a restaurant mail's opt-out URL, only with
 * `LIST_UNSUBSCRIBE_ENABLED` and never under `MAIL_REDIRECT_TO`) sets `List-Unsubscribe` and the RFC 8058
 * `List-Unsubscribe-Post` header. [toString] prints neither [to], [replyTo] nor [listUnsubscribe]:
 * addresses and tokens are never logged.
 */
data class OutgoingMail(
  val to: String,
  val subject: String,
  val textBody: String,
  val htmlBody: String,
  val replyTo: String? = null,
  val listUnsubscribe: String? = null,
) {
  override fun toString(): String =
    "OutgoingMail(replyTo=${if (replyTo == null) "none" else "set"}, listUnsubscribe=${if (listUnsubscribe == null) "none" else "set"})"
}

interface Mailer {
  /** Returns normally only when the server accepted the message; otherwise throws [MailerException]. */
  suspend fun send(message: OutgoingMail)
}

/** How a failed send affects the recipient row (plan D6). */
enum class FailureKind {
  /** Render or MIME build error before any connection: `failed/internal`, requeueable. */
  Internal,

  /** Connect, TLS, auth, `MAIL FROM` or 421 before DATA: pause, no attempt consumed. */
  TransportUnavailable,

  /** 4xx on `RCPT TO`: retry with backoff. */
  TransientBeforeData,

  /** 5xx on `RCPT TO`: `failed/pre_data_permanent`. */
  PermanentBeforeData,

  /** At or after DATA, connection loss after connect, or unclassifiable: `failed/post_data`. */
  AfterDataOrUnknown,
}

/**
 * A classified send failure. It deliberately carries no message text, no cause and no suppressed
 * exceptions: server replies and nested exceptions can contain the recipient address. [command] is
 * only the SMTP verb (e.g. `RCPT TO`, never the address), [enhanced] only the parsed status code.
 */
class MailerException(
  val kind: FailureKind,
  val command: String?,
  val code: Int?,
  val enhanced: String?,
) : Exception(null, null, false, false) {
  override fun toString(): String =
    "MailerException(kind=$kind, command=$command, code=$code, enhanced=$enhanced)"
}

/**
 * Used when `SENDING_ENABLED` is not `true`; the worker never hands it a message. If it ever does,
 * the failure is reported as [FailureKind.TransportUnavailable] so no address is consumed.
 */
object DisabledMailer : Mailer {
  override suspend fun send(message: OutgoingMail) {
    throw MailerException(FailureKind.TransportUnavailable, null, null, null)
  }
}
