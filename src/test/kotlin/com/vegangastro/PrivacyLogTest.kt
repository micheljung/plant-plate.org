package com.vegangastro

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.IThrowableProxy
import ch.qos.logback.core.read.ListAppender
import com.vegangastro.mail.FailureKind
import com.vegangastro.outreach.OutreachWorker
import com.vegangastro.outreach.template.Placeholder
import com.vegangastro.outreach.template.TemplateRenderer
import com.vegangastro.support.QUEUED_TEXT
import com.vegangastro.support.TestModule
import com.vegangastro.support.install
import com.vegangastro.support.submit
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.slf4j.LoggerFactory
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * X1: neither the submitter's IP, nor a recipient address, nor an upload or pixel token appears in
 * any log event, including exception messages, causes and suppressed exceptions. Runs with
 * `READ_RECEIPT_ENABLED=true`, so pixel loads are recorded.
 */
class PrivacyLogTest {
  private val ip = "203.0.113.77"
  private val t = TestModule("TRUST_FORWARDED_HEADERS" to "true", "RATE_LIMIT_PER_HOUR" to "50", "READ_RECEIPT_ENABLED" to "true")
  private val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
  private val logs = ListAppender<ILoggingEvent>().also {
    it.start()
    root.addAppender(it)
  }

  @AfterTest
  fun tearDown() {
    root.detachAppender(logs)
    t.close()
  }

  /** A plain exception whose message, cause and suppressed exception all carry the recipient. */
  private fun leakyException(to: String): RuntimeException =
    RuntimeException("550 rejected <$to>", IOException("connection to $to lost", IllegalStateException("for $to"))).apply {
      addSuppressed(IllegalArgumentException("suppressed $to"))
    }

  @Test
  fun noIpAddressOrTokenInAnyLogEvent() = testApplication {
    install(t)
    // One distinct domain per row, so the policy streak spans enough domains to trip the breaker.
    val addresses = listOf("alpha", "beta", "gamma", "delta", "epsilon", "zeta", "eta", "theta").map { "info@$it-restaurant.ch" }
    for (a in addresses) {
      val response = submit(a, headers = mapOf("X-Forwarded-For" to ip))
      assertTrue(QUEUED_TEXT in response.bodyAsText())
    }
    val tokens = addresses.map { assertNotNull(t.repo.findByAddress(it)).upload_token }
    val pixelTokens = addresses.map { assertNotNull(assertNotNull(t.repo.findByAddress(it)).pixel_token) }

    // Row order is (next_attempt_at, id): the first render fails, the others are sent in order.
    var renders = 0
    val worker = OutreachWorker(t.repo, t.mailer, t.config, t.clock, SimpleMeterRegistry()) { template, values ->
      if (renders++ == 0) throw IllegalStateException("cannot render ${values[Placeholder.UPLOAD_URL]} for ${addresses[0]}")
      TemplateRenderer.render(template, values)
    }
    t.mailer
      .thenSucceed()
      .then { throw leakyException(it.to) } // AfterDataOrUnknown (non-MailerException): streak 1
      .thenFail(FailureKind.AfterDataOrUnknown, ".", 451, null) // streak 2
      .thenFail(FailureKind.Internal) // not counted
      .thenFail(FailureKind.PermanentBeforeData, "RCPT TO", 550, "5.7.1") // streak 3
      .thenFail(FailureKind.PermanentBeforeData, "RCPT TO", 550, "5.7.1") // streak 4
      .thenFail(FailureKind.PermanentBeforeData, "RCPT TO", 550, "5.7.1") // streak 5: trip
    worker.processDue()

    assertEquals(7, t.mailer.attempts.size)
    assertEquals(1, t.mailer.sent.size)
    assertTrue(logs.list.any { "policy rejections across domains" in it.formattedMessage }, "breaker tripped")
    assertTrue(logs.list.any { "render failed" in it.formattedMessage }, "render failure logged")

    for (pixel in pixelTokens + "0".repeat(32)) {
      assertEquals(HttpStatusCode.OK, client.get("/o/$pixel.gif") { header("X-Forwarded-For", ip) }.status)
    }
    assertNotNull(assertNotNull(t.repo.findByAddress(addresses[1])).opened_at)

    val secrets = listOf(ip) + addresses + tokens + pixelTokens
    assertTrue(logs.list.isNotEmpty())
    for (event in logs.list) {
      val texts = buildList {
        add(event.formattedMessage ?: "")
        add(event.message ?: "")
        event.argumentArray?.forEach { add(it?.toString() ?: "") }
        event.mdcPropertyMap.forEach { (k, v) -> add("$k=$v") }
        event.throwableProxy?.let { addThrowable(it, this) }
      }
      for (secret in secrets) {
        for (text in texts) assertTrue(secret !in text, "log event leaks a secret: ${event.loggerName} ${event.level}")
      }
    }
  }

  @Test
  fun rootAndKtorLoggersAreAtInfo() {
    assertEquals(Level.INFO, root.level)
    assertEquals(Level.INFO, (LoggerFactory.getLogger("io.ktor") as Logger).level)
  }

  private fun addThrowable(proxy: IThrowableProxy, out: MutableList<String>, seen: MutableSet<IThrowableProxy> = mutableSetOf()) {
    if (!seen.add(proxy)) return
    out += proxy.className
    out += proxy.message ?: ""
    proxy.cause?.let { addThrowable(it, out, seen) }
    proxy.suppressed?.forEach { addThrowable(it, out, seen) }
  }
}
