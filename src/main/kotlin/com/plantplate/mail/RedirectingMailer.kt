package com.plantplate.mail

/**
 * `MAIL_REDIRECT_TO`: hands every message to [delegate] with [to] as its only recipient and the
 * original recipient prefixed to the subject; bodies and Reply-To are unchanged. Logs nothing; [toString] never prints the address.
 */
class RedirectingMailer(private val delegate: Mailer, private val to: String) : Mailer {
  override suspend fun send(message: OutgoingMail) = delegate.send(message.copy(to = to, subject = "[to: ${message.to}] ${message.subject}"))

  override fun toString(): String = "RedirectingMailer"
}
