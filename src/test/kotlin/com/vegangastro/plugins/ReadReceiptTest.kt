package com.vegangastro.plugins

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import com.vegangastro.db.Database
import com.vegangastro.db.Recipient
import com.vegangastro.module
import com.vegangastro.outreach.RecipientRepository
import com.vegangastro.outreach.SubmitResult
import com.vegangastro.support.TestModule
import com.vegangastro.support.install
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** AC 16-18: the first-open pixel, with `READ_RECEIPT_ENABLED=true` unless a test says otherwise. */
class ReadReceiptTest {
  private val modules = mutableListOf<TestModule>()

  @AfterTest
  fun tearDown() = modules.forEach { it.close() }

  private fun testModule(readReceipt: Boolean) =
    TestModule("READ_RECEIPT_ENABLED" to readReceipt.toString()).also { modules += it }

  /** Delegates to [delegate]; while [busy], every update fails with SQLITE_BUSY. */
  private class BusyDriver(private val delegate: SqlDriver) : SqlDriver by delegate {
    @Volatile var busy = false

    override fun execute(
      identifier: Int?,
      sql: String,
      parameters: Int,
      binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> =
      if (busy) throw SQLException("database is locked", null, 5) else delegate.execute(identifier, sql, parameters, binders)
  }

  /** Delegates to [delegate]; counts write statements and, while [broken], fails every statement. */
  private class CountingDriver(private val delegate: SqlDriver) : SqlDriver by delegate {
    val writes = AtomicInteger()

    @Volatile var broken = false

    override fun execute(
      identifier: Int?,
      sql: String,
      parameters: Int,
      binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> {
      if (broken) throw SQLException("disk I/O error", null, 10)
      writes.incrementAndGet()
      return delegate.execute(identifier, sql, parameters, binders)
    }

    override fun <R> executeQuery(
      identifier: Int?,
      sql: String,
      mapper: (SqlCursor) -> QueryResult<R>,
      parameters: Int,
      binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> {
      if (broken) throw SQLException("disk I/O error", null, 10)
      return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
    }
  }

  private suspend fun queued(repo: RecipientRepository, address: String = "info@restaurant.ch"): Recipient {
    assertEquals(SubmitResult.Queued, repo.submit(address, "de"))
    return assertNotNull(repo.findByAddress(address))
  }

  private suspend fun ApplicationTestBuilder.assertGif(path: String) {
    val response = client.get(path)
    assertEquals(HttpStatusCode.OK, response.status, path)
    assertEquals(ContentType.Image.GIF, response.contentType()?.withoutParameters(), path)
    assertEquals("no-store", response.headers[HttpHeaders.CacheControl], path)
    assertEquals("no-referrer", response.headers["Referrer-Policy"], path)
    assertNull(response.headers[HttpHeaders.SetCookie], path)
    assertContentEquals(TRANSPARENT_GIF, response.readRawBytes(), path)
  }

  @Test
  fun gifIsAOneByOneTransparentImage() {
    assertEquals(43, TRANSPARENT_GIF.size)
    assertEquals("GIF89a", String(TRANSPARENT_GIF, 0, 6, Charsets.US_ASCII))
  }

  @Test
  fun firstLoadSetsOpenedAtOnceAndChangesNothingElse() = testApplication {
    val t = testModule(readReceipt = true)
    install(t)
    val before = queued(t.repo)
    val token = assertNotNull(before.pixel_token)

    assertGif("/o/$token.gif")
    val opened = assertNotNull(t.repo.findByAddress(before.address))
    assertEquals(before.copy(opened_at = t.clock.millis()), opened)

    t.clock.advance(Duration.ofHours(1))
    assertGif("/o/$token.gif")
    assertEquals(opened, t.repo.findByAddress(before.address))
  }

  @Test
  fun unknownAndMalformedTokensGetTheSameGifAndChangeNoRow() = testApplication {
    val t = testModule(readReceipt = true)
    install(t)
    val before = queued(t.repo)
    val token = assertNotNull(before.pixel_token)
    for (path in listOf(
      "/o/${"0".repeat(32)}.gif",
      "/o/${token.uppercase()}.gif",
      "/o/$token.png",
      "/o/$token",
      "/o/${token}0.gif",
      "/o/x.gif",
    )) {
      assertGif(path)
    }
    assertEquals(before, t.repo.findByAddress(before.address))
  }

  @Test
  fun onlyAFirstLoadOfAKnownTokenWrites() = testApplication {
    val t = testModule(readReceipt = true)
    val token = assertNotNull(queued(t.repo).pixel_token)
    val driver = CountingDriver(t.db.driver)
    application { module(t.config, t.mailer, Database(driver), t.clock, startWorker = false, safeHttp = null) }
    startApplication()
    driver.writes.set(0)
    for (path in listOf("/o/${"0".repeat(32)}.gif", "/o/${"f".repeat(32)}.gif", "/o/x.gif", "/o/$token.png")) {
      assertGif(path)
    }
    assertEquals(0, driver.writes.get(), "unknown and malformed tokens do not write")
    assertGif("/o/$token.gif")
    assertEquals(1, driver.writes.get(), "the first load writes once")
    repeat(3) { assertGif("/o/$token.gif") }
    assertEquals(1, driver.writes.get(), "repeat loads do not write")
  }

  @Test
  fun anyStorageErrorStillGivesTheGif() = testApplication {
    val t = testModule(readReceipt = true)
    val token = assertNotNull(queued(t.repo).pixel_token)
    val driver = CountingDriver(t.db.driver)
    application { module(t.config, t.mailer, Database(driver), t.clock, startWorker = false, safeHttp = null) }
    startApplication()
    driver.broken = true
    assertGif("/o/$token.gif")
    driver.broken = false
    assertNull(assertNotNull(t.repo.findByAddress("info@restaurant.ch")).opened_at)
  }

  @Test
  fun switchOffStillAnswersWithTheGifButRecordsNothing() = testApplication {
    val t = testModule(readReceipt = false)
    install(t)
    val before = queued(t.repo)
    assertGif("/o/${before.pixel_token}.gif")
    val after = assertNotNull(t.repo.findByAddress(before.address))
    assertNull(after.opened_at)
    assertEquals(before, after)
  }

  @Test
  fun closedDatabaseStillGivesTheGif() = testApplication {
    val t = testModule(readReceipt = true)
    install(t)
    val token = assertNotNull(queued(t.repo).pixel_token)
    startApplication()
    t.db.close()
    assertGif("/o/$token.gif")
  }

  @Test
  fun busyDatabaseStillGivesTheGif() = testApplication {
    val t = testModule(readReceipt = true)
    val token = assertNotNull(queued(t.repo).pixel_token)
    val driver = BusyDriver(t.db.driver)
    application { module(t.config, t.mailer, Database(driver), t.clock, startWorker = false, safeHttp = null) }
    startApplication()
    driver.busy = true
    assertGif("/o/$token.gif")
    driver.busy = false
    assertNull(assertNotNull(t.repo.findByAddress("info@restaurant.ch")).opened_at)
  }
}
