package com.vegangastro.support

import com.vegangastro.mail.FailureKind
import com.vegangastro.mail.Mailer
import com.vegangastro.mail.MailerException
import com.vegangastro.mail.OutgoingMail
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

/**
 * In-memory [Mailer]. Each [send] consumes the next scripted step (in order); with an empty script
 * a send succeeds. A step may suspend, mutate state or throw; returning normally means accepted.
 */
class FakeMailer : Mailer {
  /** Every message handed to [send], in order, whatever its outcome. */
  val attempts = CopyOnWriteArrayList<OutgoingMail>()

  /** Messages whose send returned normally. */
  val sent = CopyOnWriteArrayList<OutgoingMail>()

  private val script = ConcurrentLinkedQueue<suspend (OutgoingMail) -> Unit>()

  fun then(step: suspend (OutgoingMail) -> Unit): FakeMailer = apply { script += step }

  fun thenThrow(e: Throwable): FakeMailer = then { throw e }

  fun thenFail(kind: FailureKind, command: String? = null, code: Int? = null, enhanced: String? = null): FakeMailer =
    thenThrow(MailerException(kind, command, code, enhanced))

  fun thenSucceed(): FakeMailer = then { }

  override suspend fun send(message: OutgoingMail) {
    attempts += message
    script.poll()?.invoke(message)
    sent += message
  }
}
