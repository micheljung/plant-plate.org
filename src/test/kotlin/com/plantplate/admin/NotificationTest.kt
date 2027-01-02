package com.plantplate.admin

import com.plantplate.support.PROOF_PHOTO
import com.plantplate.outreach.Business
import com.plantplate.outreach.OutreachWorker
import com.plantplate.support.CookieJar
import com.plantplate.support.TestModule
import com.plantplate.support.confirmAndComplete
import com.plantplate.support.csrfOf
import com.plantplate.support.getWith
import com.plantplate.support.install
import com.plantplate.support.intake
import com.plantplate.support.postWith
import io.ktor.client.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** AC7: approving a submission notifies each consenting visitor once; delisting skips it at once. */
class NotificationTest {
  private val adminEnv = arrayOf(
    "OIDC_ISSUER" to "https://id.plant-plate.test",
    "OIDC_CLIENT_ID" to "plant-plate",
    "OIDC_CLIENT_SECRET" to "secret",
    "OIDC_ADMIN_GROUP" to "vegan-admins",
    "VISITOR_MAIL_ENABLED" to "true",
  )

  private class Admin(val t: TestModule, val client: HttpClient, val jar: CookieJar, val csrf: String) {
    suspend fun post(path: String, vararg fields: Pair<String, String>): HttpResponse = client.postWith(jar, path, csrf, fields = fields.toList())
  }

  private fun withAdmin(block: suspend Admin.() -> Unit) {
    TestModule(*adminEnv).use { t ->
      testApplication {
        install(t)
        val client = createClient { followRedirects = false }
        val jar = CookieJar()
        client.getWith(jar, "/admin/login")
        client.getWith(jar, "/admin/callback?code=the-code&state=${t.oidc.begun.last().state}")
        val csrf = csrfOf(client.getWith(jar, "/admin").bodyAsText())
        Admin(t, client, jar, csrf).block()
      }
    }
  }

  private fun Admin.worker() = OutreachWorker(t.outbox, t.mailer, t.config, t.clock, SimpleMeterRegistry())

  private fun Admin.notifyStatuses(recipientId: Long): List<String> = DriverManager.getConnection("jdbc:sqlite:${t.path}").use { c ->
    c.createStatement().use { s ->
      s.executeQuery("SELECT status FROM outbox WHERE kind = 'notify' AND recipient_id = $recipientId ORDER BY id").use {
        buildList { while (it.next()) add(it.getString(1)) }
      }
    }
  }

  /**
   * Visitors [consenting] (notify consent) and one without consent confirm [restaurant]; its first
   * restaurant mail is sent and it submits. Returns the recipient id and the request ids of the consenting visitors.
   */
  private suspend fun Admin.listedSoon(restaurant: String, name: String, vararg consenting: String): Pair<Long, List<Long>> {
    val requests = t.requests
    val ids = mutableListOf<Long>()
    for (visitor in consenting.toList() + "silent@mailbox.ch") {
      val token = assertNotNull(requests.intake(visitor, restaurant, business = Business("node/1", name, null, null), notify = visitor != "silent@mailbox.ch"))
      val confirmation = requests.confirmAndComplete(token)
      if (visitor != "silent@mailbox.ch") ids += assertNotNull(confirmation.requestId)
    }
    val recipient = assertNotNull(t.repo.findByAddress(restaurant))
    // Sends the confirm mails and the first restaurant mail (the others wait for the throttle).
    worker().processDue()
    assertTrue(t.submissions.submit(recipient.upload_token, null, null, photo = PROOF_PHOTO))
    return recipient.id to ids
  }

  @Test
  fun approvingNotifiesEachConsentingVisitorOnceAndTheAddressIsThenDeleted() = withAdmin {
    val (recipientId, ids) = listedSoon("info@a.ch", "First Place", "v@mailbox.ch", "w@mailbox.ch")
    t.mailer.sent.clear()
    val submission = t.submissions.listPending(10).single().id
    assertEquals(HttpStatusCode.SeeOther, post("/admin/submissions/$submission/approve", "revision" to "0").status)
    assertEquals(listOf("queued", "queued"), notifyStatuses(recipientId), "one per consenting request")
    assertEquals(HttpStatusCode.Conflict, post("/admin/submissions/$submission/approve", "revision" to "0").status)
    assertEquals(0, t.requests.enqueueNotifications(), "idempotent across approvals and reconciles")

    worker().processDue()
    assertEquals(setOf("v@mailbox.ch", "w@mailbox.ch"), t.mailer.sent.map { it.to }.toSet())
    assertTrue(t.mailer.sent.all { it.subject == "First Place is now in the directory" })
    t.requests.wipeDone()
    for (id in ids) assertNull(assertNotNull(t.requests.find(id)).emailEnc)
    assertEquals(listOf("sent", "sent"), notifyStatuses(recipientId))
  }

  @Test
  fun delistingSkipsAQueuedNotifyMailAtOnce() = withAdmin {
    val (recipientId, ids) = listedSoon("info@b.ch", "Second Place", "v@mailbox.ch")
    t.mailer.sent.clear()
    assertEquals(HttpStatusCode.SeeOther, post("/admin/submissions/${t.submissions.listPending(10).single().id}/approve", "revision" to "0").status)
    assertEquals(listOf("queued"), notifyStatuses(recipientId))

    assertEquals(HttpStatusCode.SeeOther, post("/admin/listings/$recipientId/delist").status)
    assertEquals(listOf("skipped"), notifyStatuses(recipientId), "no maintenance run needed")
    t.requests.wipeDone()
    assertNull(assertNotNull(t.requests.find(ids.single())).emailEnc)
    worker().processDue()
    assertTrue(t.mailer.sent.none { it.to == "v@mailbox.ch" })
  }
}
