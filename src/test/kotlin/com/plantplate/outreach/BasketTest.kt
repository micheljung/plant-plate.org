package com.plantplate.outreach

import app.cash.sqldelight.db.QueryResult
import com.plantplate.config.Secret
import com.plantplate.db.Database
import com.plantplate.support.FailingDriver
import com.plantplate.support.MutableClock
import com.plantplate.support.TEST_VISITOR_DATA_KEY
import com.plantplate.support.TEST_VISITOR_HASH_KEY
import com.plantplate.support.confirmAndComplete
import com.plantplate.support.intake
import com.plantplate.support.visitor
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Several restaurants behind one confirm link: intake, caps, confirm, repairs and wipes. */
class BasketTest {
  private val dir = Files.createTempDirectory("plant-plate-basket").toFile()
  private val path = dir.resolve("test.db").path
  private val clock = MutableClock(Instant.parse("2026-12-08T10:00:00Z"))
  private val toClose = mutableListOf<Database>()

  @AfterTest
  fun tearDown() {
    toClose.forEach { it.close() }
    dir.deleteRecursively()
  }

  private fun open(): Database = Database.open(path).also { toClose += it }

  private fun repo(db: Database, cap: Int = 100, mailCap: Int = 200, maxUnconfirmed: Int = 3) = RequestRepository(
    db, clock, VisitorCrypto(Secret(TEST_VISITOR_DATA_KEY), Secret(TEST_VISITOR_HASH_KEY)),
    dailyQueueCap = cap, visitorMailDailyCap = mailCap, maxUnconfirmedPerAddress = maxUnconfirmed,
  )

  private fun outbox(db: Database) = OutboxRepository(db, clock, Duration.ofSeconds(60), 10)

  private fun item(n: Int, reply: Boolean = false, notify: Boolean = false) =
    BasketItem("info@r$n.ch", "de", Business("node/$n", "Place $n", "Bern", null), reply, notify)

  private fun count(db: Database, sql: String): Long =
    db.driver.executeQuery(null, sql, { c -> QueryResult.Value(if (c.next().value) c.getLong(0)!! else 0L) }, 0).value

  private fun confirmed(db: Database) = count(db, "SELECT count(*) FROM request WHERE confirmed_at IS NOT NULL")

  private fun restaurantMails(db: Database) = count(db, "SELECT count(*) FROM outbox WHERE kind = 'restaurant' AND status = 'queued'")

  private fun emails(db: Database) = count(db, "SELECT count(*) FROM request WHERE email_enc IS NOT NULL")

  /** The intake as `POST /request` runs it: the rows, then the lead's confirm mail. */
  private suspend fun RequestRepository.basket(vararg items: BasketItem, email: String = "v@mailbox.ch"): IntakeResult.Created {
    val created = createBasket(visitor(email), items.toList(), "en") as IntakeResult.Created
    enqueueConfirmMail(created.requestId)
    return created
  }

  private suspend fun markConfirmMailSent(db: Database, requestId: Long) {
    val mail = outbox(db).mailsOfRequest(requestId).single { it.kind == "confirm" }
    assertTrue(outbox(db).claim(mail.id) && outbox(db).markSent(mail.id))
  }

  @Test
  fun aBasketIsOneConfirmMailOneRateSlotAndOneTokenOverItsRows() = runBlocking<Unit> {
    val db = open()
    val created = repo(db).basket(item(1), item(2), item(3))
    assertEquals(3L, count(db, "SELECT count(*) FROM request"))
    assertEquals(1L, count(db, "SELECT count(*) FROM outbox WHERE kind = 'confirm'"))
    assertEquals(1L, count(db, "SELECT count(*) FROM request WHERE rate_hash IS NOT NULL"))
    assertEquals(1L, count(db, "SELECT count(*) FROM request WHERE confirm_hash IS NOT NULL AND confirm_token_enc IS NOT NULL"))
    val hash = RequestRepository.confirmHash(created.token)
    assertEquals(3L, count(db, "SELECT count(*) FROM request WHERE basket_hash = '$hash' AND email_enc IS NOT NULL"))
    assertEquals(1L, count(db, "SELECT count(DISTINCT expires_at) FROM request"))
    assertEquals(3L, count(db, "SELECT count(DISTINCT visitor_hash) FROM request"))
  }

  @Test
  fun aBasketOfOneWritesASingleRequest() = runBlocking<Unit> {
    val db = open()
    repo(db).basket(item(1), item(1))
    assertEquals(1L, count(db, "SELECT count(*) FROM request"))
    assertEquals(0L, count(db, "SELECT count(*) FROM request WHERE basket_hash IS NOT NULL"))
  }

  @Test
  fun aBasketTakesOneUnconfirmedSlotAndOneDailyMail() = runBlocking<Unit> {
    val db = open()
    val requests = repo(db, mailCap = 2, maxUnconfirmed = 2)
    requests.basket(item(1), item(2), item(3))
    requests.basket(item(4), item(5))
    assertEquals(
      IntakeResult.CapReached,
      requests.createBasket(visitor("w@mailbox.ch"), listOf(item(6), item(7)), "en"),
    )
    assertEquals(IntakeResult.Refused, repo(db, maxUnconfirmed = 2).createBasket(visitor("v@mailbox.ch"), listOf(item(8), item(9)), "en"))
    assertEquals(5L, count(db, "SELECT count(*) FROM request"))
  }

  @Test
  fun anAlreadyConfirmedRestaurantIsLeftOutAlsoAsTheLead() = runBlocking<Unit> {
    val db = open()
    val requests = repo(db)
    requests.confirmAndComplete(assertNotNull(requests.intake("v@mailbox.ch", "info@r1.ch")))
    val created = requests.basket(item(1), item(2), item(1), item(3))
    assertEquals("info@r2.ch", requests.find(created.requestId)!!.restaurantAddress)
    assertEquals(listOf("info@r2.ch", "info@r3.ch"), requests.confirmPage(created.token).map { it.restaurantAddress })

    requests.confirmAndComplete(created.token)
    assertEquals(IntakeResult.Refused, requests.createBasket(visitor("v@mailbox.ch"), listOf(item(1), item(2)), "en"))
  }

  @Test
  fun oneConfirmConfirmsEveryRowAndQueuesOneMailEach() = runBlocking<Unit> {
    val db = open()
    val requests = repo(db)
    val token = requests.basket(item(1), item(2), item(3), item(4)).token
    val first = requests.confirmAndCompleteAll(token)
    assertEquals(ConfirmResult.Confirmed, first.result)
    assertEquals(4, first.total)
    assertEquals(4, first.confirmedIds.size)
    assertEquals(4L, restaurantMails(db))
    assertEquals(0L, count(db, "SELECT count(*) FROM request WHERE rate_hash IS NOT NULL"))

    val repeat = requests.confirmAndCompleteAll(token)
    assertEquals(ConfirmResult.AlreadyConfirmed, repeat.result)
    assertEquals(first.confirmedIds, repeat.confirmedIds)
    assertEquals(4L, restaurantMails(db))
  }

  @Test
  fun theDailyCapStopsPartwayAndALaterConfirmFinishes() = runBlocking<Unit> {
    clock.advance(Duration.ofHours(8))
    val db = open()
    val requests = repo(db, cap = 2)
    val token = requests.basket(item(1), item(2), item(3)).token
    val first = requests.confirmAndCompleteAll(token)
    assertEquals(ConfirmResult.Confirmed, first.result)
    assertTrue(first.capped)
    assertEquals(2, first.confirmedIds.size)

    val again = requests.confirmAndCompleteAll(token)
    assertEquals(ConfirmResult.CapReached, again.result)
    assertEquals(2, again.confirmedIds.size)

    clock.advance(Duration.ofHours(7))
    val later = requests.confirmAndCompleteAll(token)
    assertEquals(ConfirmResult.Confirmed, later.result)
    assertEquals(false, later.capped)
    assertEquals(3, later.confirmedIds.size)
    assertEquals(3L, restaurantMails(db))
  }

  @Test
  fun aMemberConfirmedElsewhereDoesNotStopTheOthers() = runBlocking<Unit> {
    val db = open()
    val requests = repo(db)
    val token = requests.basket(item(1), item(2), item(3)).token
    requests.confirmAndComplete(assertNotNull(requests.intake("v@mailbox.ch", "info@r2.ch")))
    val confirmation = requests.confirmAndCompleteAll(token)
    assertEquals(ConfirmResult.Confirmed, confirmation.result)
    assertEquals(2, confirmation.confirmedIds.size)
    assertEquals(3, confirmation.total)
    assertEquals(3L, restaurantMails(db))
  }

  @Test
  fun aCrashBetweenTheMemberInsertsIsRepairedForTheRowsThatExist() = runBlocking<Unit> {
    // Lead insert, first member, then the second member throws.
    val failing = FailingDriver(Database.open(path).driver, failAt = 3)
    val broken = Database(failing)
    try {
      failing.arm()
      assertFailsWith<SQLException> { repo(broken).createBasket(visitor("v@mailbox.ch"), listOf(item(1), item(2), item(3)), "en") }
    } finally {
      broken.close()
    }
    val db = open()
    val requests = repo(db)
    Maintenance(requests, outbox(db), SimpleMeterRegistry(), SubmissionRepository(db, clock)).runOnce(startup = true)
    assertEquals(1L, count(db, "SELECT count(*) FROM outbox WHERE kind = 'confirm'"))
    val hash = db.driver.executeQuery(null, "SELECT confirm_hash FROM request WHERE confirm_hash IS NOT NULL", { c ->
      c.next()
      QueryResult.Value(c.getString(0)!!)
    }, 0).value
    assertEquals(2L, count(db, "SELECT count(*) FROM request WHERE basket_hash = '$hash'"))
  }

  @Test
  fun aCrashDuringConfirmIsFinishedByARepeatOrByMaintenance() = runBlocking<Unit> {
    val seed = open()
    val token = repo(seed).basket(item(1), item(2), item(3)).token
    // Confirm the lead, selectBasket, then the confirm of the first member throws.
    val failing = FailingDriver(Database.open(path).driver, failAt = 3)
    val broken = Database(failing)
    try {
      failing.arm()
      assertFailsWith<SQLException> { repo(broken).confirm(token) }
    } finally {
      broken.close()
    }
    val requests = repo(seed)
    assertEquals(1L, confirmed(seed))
    Maintenance(requests, outbox(seed), SimpleMeterRegistry(), SubmissionRepository(seed, clock)).runOnce(startup = true)
    assertEquals(1L, restaurantMails(seed))

    val repeat = requests.confirmAndCompleteAll(token)
    assertEquals(3, repeat.confirmedIds.size)
    assertEquals(3L, restaurantMails(seed))
  }

  @Test
  fun theSentConfirmMailWipesEveryMembersAddressWithoutAConsent() = runBlocking<Unit> {
    val db = open()
    val requests = repo(db)
    val created = requests.basket(item(1), item(2), item(3, notify = true))
    requests.wipeDone()
    assertEquals(3L, emails(db))
    markConfirmMailSent(db, created.requestId)
    requests.wipeDone()
    assertEquals(1L, emails(db), "only the notify consent still needs its address")
  }

  @Test
  fun aPurgedLeadDoesNotKeepAMembersAddressAlive() = runBlocking<Unit> {
    val db = open()
    val requests = repo(db)
    val created = requests.basket(item(1), item(2))
    // The lead is refused as a duplicate, so only the member is confirmed; the lead is purged later.
    requests.confirmAndComplete(assertNotNull(requests.intake("v@mailbox.ch", "info@r1.ch")))
    requests.confirmAndCompleteAll(created.token)
    clock.advance(Duration.ofHours(25))
    requests.purgeExpired()
    assertNull(requests.find(created.requestId))
    requests.wipeDone()
    assertEquals(0L, count(db, "SELECT count(*) FROM request WHERE basket_hash IS NOT NULL AND email_enc IS NOT NULL"))
  }

  @Test
  fun purgeExpiredRemovesTheMembersWithTheLead() = runBlocking<Unit> {
    val db = open()
    val requests = repo(db)
    requests.basket(item(1), item(2), item(3))
    clock.advance(Duration.ofHours(24))
    assertEquals(3L, requests.purgeExpired())
    assertEquals(0L, count(db, "SELECT count(*) FROM outbox"))
  }

  private suspend fun RequestRepository.confirmAndCompleteAll(token: String): Confirmation =
    confirm(token).also { c -> c.confirmedIds.forEach { completeConfirmed(it) } }
}
