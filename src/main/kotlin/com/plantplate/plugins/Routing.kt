package com.plantplate.plugins

import io.ktor.server.application.*
import io.ktor.server.http.content.*
import io.ktor.server.request.*
import io.ktor.server.routing.*

/**
 * Every public response: no framing, no `<base>`, forms only to this origin, no MIME sniffing.
 * `/admin` is skipped: its own, stricter headers (see `configureAdmin`) must not be doubled.
 */
private val PUBLIC_HEADERS = mapOf(
  "Content-Security-Policy" to "frame-ancestors 'none'; base-uri 'none'; form-action 'self'; script-src 'self'; connect-src 'self'; object-src 'none'",
  "X-Content-Type-Options" to "nosniff",
)

private val SecurityHeaders = createApplicationPlugin("SecurityHeaders") {
  onCall { call ->
    val path = call.request.path()
    if (path != "/admin" && !path.startsWith("/admin/")) {
      PUBLIC_HEADERS.forEach { (name, value) -> call.response.headers.append(name, value) }
    }
  }
}

fun Application.configureRouting() {
  install(SecurityHeaders)

  routing {
    staticResources("/static", "static")
  }
}
