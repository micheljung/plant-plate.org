package com.plantplate.plugins

import com.plantplate.config.AppConfig
import com.plantplate.outreach.RecipientRepository
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.CancellationException

private val pixelFile = Regex("^([0-9a-f]{32})\\.gif$")

/** A 1x1 transparent GIF (43 bytes). */
internal val TRANSPARENT_GIF = intArrayOf(
  0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 0x01, 0x00, 0x01, 0x00, 0x80, 0x00, 0x00,
  0x00, 0x00, 0x00, 0xff, 0xff, 0xff,
  0x21, 0xf9, 0x04, 0x01, 0x00, 0x00, 0x00, 0x00,
  0x2c, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00,
  0x02, 0x02, 0x44, 0x01, 0x00, 0x3b,
).map { it.toByte() }.toByteArray()

/**
 * `GET /o/<pixel_token>.gif`, the read-receipt pixel. Always registered (an older mail may still
 * load it) and always answers with the same GIF, whatever the token, the switch or the database
 * state. Only with `READ_RECEIPT_ENABLED=true` does a first load of a well-formed token set
 * `opened_at`; nothing else (no IP, no user agent, no count) is stored, logged or put in metrics.
 * The token is the recipient's: every restaurant mail to it carries the same one, so `opened_at` is
 * the first open of any of them.
 */
fun Application.configureReadReceipt(config: AppConfig, repo: RecipientRepository) {
  routing {
    get("/o/{file}") {
      val token = pixelFile.matchEntire(call.parameters["file"] ?: "")?.groupValues?.get(1)
      if (config.readReceiptEnabled && token != null) {
        try {
          repo.markOpened(token)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          // Any storage error (busy, closed, I/O) must not reach the StatusPages error page: the
          // mail client always gets the GIF, and nothing about the request is logged.
        }
      }
      call.response.header(HttpHeaders.CacheControl, "no-store")
      call.response.header("Referrer-Policy", "no-referrer")
      call.respondBytes(TRANSPARENT_GIF, ContentType.Image.GIF)
    }
  }
}
