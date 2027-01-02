package com.plantplate.mail

import com.plantplate.config.SmtpConfig
import com.plantplate.config.SmtpSecurity
import jakarta.mail.AuthenticationFailedException
import jakarta.mail.Message
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Properties

/**
 * Sends over SMTP (Angus Mail). Failures are thrown as [MailerException] only:
 * MIME build -> [FailureKind.Internal] (before any connection); connect, TLS or auth ->
 * [FailureKind.TransportUnavailable]; `sendMessage` -> [SmtpFailureClassifier]. Closing the
 * transport (QUIT) happens outside the classification, so a failing QUIT never turns an accepted
 * mail into a failure.
 */
class JakartaMailer(private val smtp: SmtpConfig, private val senderName: String) : Mailer {
  private val session: Session = Session.getInstance(
    Properties().apply {
      val protocol = if (smtp.security == SmtpSecurity.SSL) "smtps" else "smtp"
      put("mail.transport.protocol", protocol)
      put("mail.$protocol.host", smtp.host)
      put("mail.$protocol.port", smtp.port.toString())
      put("mail.$protocol.auth", (smtp.user != null).toString())
      put("mail.$protocol.connectiontimeout", "10000")
      put("mail.$protocol.timeout", "10000")
      put("mail.$protocol.writetimeout", "10000")
      put("mail.$protocol.sendpartial", "false")
      if (smtp.security != SmtpSecurity.NONE) put("mail.$protocol.ssl.checkserveridentity", "true")
      if (smtp.security == SmtpSecurity.STARTTLS) {
        put("mail.smtp.starttls.enable", "true")
        put("mail.smtp.starttls.required", "true")
      }
    },
  )

  override suspend fun send(message: OutgoingMail) = withContext(Dispatchers.IO) {
    val msg = try {
      buildMime(message).also { it.saveChanges() }
    } catch (e: Exception) {
      throw MailerException(FailureKind.Internal, null, null, null)
    }
    val transport = try {
      session.transport
    } catch (e: Exception) {
      throw MailerException(FailureKind.TransportUnavailable, "CONNECT", null, null)
    }
    try {
      transport.connect(smtp.user, smtp.password)
    } catch (e: Exception) {
      val command = if (e is AuthenticationFailedException) "AUTH" else "CONNECT"
      throw MailerException(FailureKind.TransportUnavailable, command, null, null)
    }
    try {
      try {
        transport.sendMessage(msg, msg.allRecipients)
      } catch (e: Exception) {
        throw SmtpFailureClassifier.classify(e)
      }
    } finally {
      runCatching { transport.close() }
    }
  }

  private fun buildMime(mail: OutgoingMail) = MimeMessage(session).apply {
    setFrom(InternetAddress(smtp.from, senderName, "UTF-8"))
    setRecipients(Message.RecipientType.TO, InternetAddress.parse(mail.to, true))
    mail.replyTo?.let { replyTo = InternetAddress.parse(it, true) }
    mail.listUnsubscribe?.let {
      setHeader("List-Unsubscribe", "<$it>")
      setHeader("List-Unsubscribe-Post", "List-Unsubscribe=One-Click")
    }
    setSubject(mail.subject, "UTF-8")
    setContent(
      MimeMultipart("alternative").apply {
        addBodyPart(MimeBodyPart().apply { setText(mail.textBody, "UTF-8") })
        addBodyPart(MimeBodyPart().apply { setText(mail.htmlBody, "UTF-8", "html") })
      },
    )
  }
}
