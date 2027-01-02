package com.plantplate.outreach

import com.plantplate.support.PROOF_PHOTO
import com.plantplate.support.approve
import app.cash.sqldelight.db.QueryResult
import com.plantplate.mail.OutgoingMail
import com.plantplate.support.TestModule
import com.plantplate.support.confirmAndComplete
import com.plantplate.support.intake
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `MAIL_REDIRECT_TO`: every mail goes to the one address; everything else is as without it. */
class MailRedirectTest {
  private val redirect = "ops+e2e@mailbox.ch"
  private val visitor = "v@mailbox.ch"
  private val restaurant = "info@a.ch"

  /** What one run of the whole flow leaves behind. */
  private data class Run(
    val mails: List<OutgoingMail>,
    val outbox: List<List<Any?>>,
    val sendCap: Long,
    val uploadable: Boolean,
  )

  /**
   * A visitor with consent (a) = [reply] and (b) confirms [restaurant]; the worker sends the confirm
   * mail, then the restaurant mail; the restaurant submits, an admin approves and the notify mail goes.
   */
  private fun flow(reply: Boolean, vararg overrides: Pair<String, String>): Run = TestModule(*overrides).use { t ->
    runBlocking {
      val token = assertNotNull(t.requests.intake(visitor, restaurant, reply = reply, notify = true))
      t.worker().processDue()
      t.requests.confirmAndComplete(token)
      t.worker().processDue()
      val recipient = assertNotNull(t.repo.findByAddress(restaurant))
      val uploadable = t.submissions.findUploadable(recipient.upload_token) != null
      assertTrue(t.submissions.submit(recipient.upload_token, null, null, photo = PROOF_PHOTO))
      assertTrue(t.submissions.approve(t.submissions.listPending(10).single()))
      assertEquals(1L, t.requests.enqueueNotifications())
      t.worker().processDue()
      Run(t.mailer.sent.toList(), outboxRows(t), t.outbox.countSendCapSince(0, MailKind.entries.toSet()), uploadable)
    }
  }

  private fun outboxRows(t: TestModule): List<List<Any?>> = t.db.driver.executeQuery(
    identifier = null,
    sql = "SELECT kind, status, failure_kind, attempts, next_attempt_at, created_at, updated_at, last_attempt_at, sent_at " +
      "FROM outbox ORDER BY id",
    mapper = { c ->
      QueryResult.Value(
        buildList {
          while (c.next().value) {
            add(listOf(c.getString(0), c.getString(1), c.getString(2), c.getLong(3), c.getLong(4), c.getLong(5), c.getLong(6), c.getLong(7), c.getLong(8)))
          }
        },
      )
    },
    parameters = 0,
  ).value

  /**
   * The confirm and upload tokens are random per run, and the opt-out link is a dead one under the
   * redirect; everything else in a body must match.
   */
  private fun OutgoingMail.comparable(): OutgoingMail {
    fun strip(s: String) = s.replace(Regex("""/(request/confirm|upload|optout)/[A-Za-z0-9_-]+"""), "/$1/TOKEN")
    return copy(to = "", subject = subject.removePrefix("[to: $visitor] ").removePrefix("[to: $restaurant] "), textBody = strip(textBody), htmlBody = strip(htmlBody))
  }

  @Test
  fun everyKindGoesOnlyToTheRedirectAddress() {
    val run = flow(reply = true, "MAIL_REDIRECT_TO" to "Ops+E2E@Mailbox.CH")
    assertEquals(3, run.mails.size, "confirm, restaurant, notify")
    assertEquals(listOf(redirect, redirect, redirect), run.mails.map { it.to })
  }

  @Test
  fun theOutboxEndsExactlyAsWithoutTheRedirect() {
    val plain = flow(reply = true)
    val redirected = flow(reply = true, "MAIL_REDIRECT_TO" to redirect)
    assertEquals(listOf(visitor, restaurant, visitor), plain.mails.map { it.to })
    assertEquals(listOf("confirm", "restaurant", "notify"), redirected.outbox.map { it[0] })
    assertTrue(redirected.outbox.all { it[1] == "sent" }, redirected.outbox.toString())
    assertEquals(plain.outbox, redirected.outbox)
    assertEquals(plain.sendCap, redirected.sendCap)
    assertTrue(plain.uploadable)
    assertEquals(plain.uploadable, redirected.uploadable)
  }

  @Test
  fun bodiesAndReplyToAreUnchangedWithAndWithoutConsent() {
    for (reply in listOf(true, false)) {
      val plain = flow(reply)
      val redirected = flow(reply, "MAIL_REDIRECT_TO" to redirect)
      assertEquals(plain.mails.map { it.comparable() }, redirected.mails.map { it.comparable() }, "reply=$reply")
      assertEquals(plain.mails.map { it.replyTo }, redirected.mails.map { it.replyTo }, "reply=$reply")
      val restaurantMail = redirected.mails[1]
      if (reply) assertEquals(visitor, restaurantMail.replyTo) else assertNull(restaurantMail.replyTo)
    }
  }

  /** A redirected restaurant mail's opt-out link is dead, so a test recipient cannot opt out the real restaurant. */
  @Test
  fun theOptOutLinkIsDeadUnderTheRedirect() {
    val redirected = flow(reply = false, "MAIL_REDIRECT_TO" to redirect).mails[1]
    for (body in listOf(redirected.textBody, redirected.htmlBody)) {
      assertTrue("https://plant-plate.test/optout/redirect-test" in body, body)
      assertFalse(Regex("""/optout/[A-Za-z0-9_-]{22}\b""").containsMatchIn(body), "no real token in the opt-out link")
    }
    val plain = flow(reply = false).mails[1]
    assertTrue(Regex("""https://plant-plate\.test/optout/[A-Za-z0-9_-]{22}""").containsMatchIn(plain.textBody))
  }

  @Test
  fun theSubjectNamesTheOriginalRecipient() {
    val plain = flow(reply = true)
    val redirected = flow(reply = true, "MAIL_REDIRECT_TO" to redirect)
    assertEquals(plain.mails.map { "[to: ${it.to}] ${it.subject}" }, redirected.mails.map { it.subject })
  }

  /** `LIST_UNSUBSCRIBE_ENABLED`: the restaurant mail carries its opt-out URL as header, but never under the redirect. */
  @Test
  fun theListUnsubscribeHeaderIsNeverSetUnderTheRedirect() {
    val plain = flow(reply = false, "LIST_UNSUBSCRIBE_ENABLED" to "true")
    val restaurantMail = plain.mails[1]
    assertTrue(assertNotNull(restaurantMail.listUnsubscribe).matches(Regex("""https://plant-plate\.test/optout/[A-Za-z0-9_-]{22}""")))
    assertNull(plain.mails[0].listUnsubscribe, "never on a visitor mail")
    assertNull(plain.mails[2].listUnsubscribe)
    val redirected = flow(reply = false, "LIST_UNSUBSCRIBE_ENABLED" to "true", "MAIL_REDIRECT_TO" to redirect)
    assertTrue(redirected.mails.all { it.listUnsubscribe == null })
    assertNull(flow(reply = false).mails[1].listUnsubscribe, "off by default")
  }

  @Test
  fun sendingDisabledStillBlocksRestaurantMail() = TestModule("MAIL_REDIRECT_TO" to redirect, "SENDING_ENABLED" to "false").use { t ->
    runBlocking {
      val token = assertNotNull(t.requests.intake(visitor, restaurant))
      t.worker().processDue()
      t.requests.confirmAndComplete(token)
      t.worker().processDue()
      assertEquals(listOf(redirect), t.mailer.attempts.map { it.to }, "only the confirm mail")
      val mail = t.outbox.restaurantMails(assertNotNull(t.repo.findByAddress(restaurant)).id).single()
      assertEquals("queued", mail.status)
      assertEquals(0L, mail.attempts)
    }
  }
}
