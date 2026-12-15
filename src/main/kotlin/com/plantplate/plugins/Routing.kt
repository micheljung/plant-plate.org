package com.plantplate.plugins

import io.ktor.server.application.*
import io.ktor.server.http.content.*
import io.ktor.server.request.*
import io.ktor.server.routing.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Every public response: no framing, no `<base>`, forms only to this origin, no MIME sniffing.
 * `/admin` is skipped: its own, stricter headers (see `configureAdmin`) must not be doubled.
 */
private fun publicCsp(connectSrc: String) =
  "frame-ancestors 'none'; base-uri 'none'; form-action 'self'; script-src 'self'; connect-src $connectSrc; object-src 'none'"

private val DEFAULT_CSP = publicCsp("'self'")

private class SecurityHeadersConfig {
  var tilesBaseUrl: String? = null
}

/** With a tile host configured, only the landing page `/` may connect to its origin (the hero map). */
private val SecurityHeaders = createApplicationPlugin("SecurityHeaders", ::SecurityHeadersConfig) {
  val mapCsp = pluginConfig.tilesBaseUrl?.let { base ->
    val origin = base.toHttpUrl().newBuilder().encodedPath("/").build().toString().trimEnd('/')
    publicCsp("'self' $origin")
  }
  onCall { call ->
    val path = call.request.path()
    if (path != "/admin" && !path.startsWith("/admin/")) {
      call.response.headers.append("Content-Security-Policy", if (path == "/" && mapCsp != null) mapCsp else DEFAULT_CSP)
      call.response.headers.append("X-Content-Type-Options", "nosniff")
    }
  }
}

/**
 * Versioned URLs of the files under `/static`: `/static/<path>?v=<first 10 hex digits of the file's
 * SHA-256>`. A deploy that changes a file changes its URL, so a cache in front of the app (Cloudflare
 * keeps `/static` for hours) never pairs new HTML with an old stylesheet or script. The static route
 * ignores the query. Hashes are computed once per file; a missing file keeps its plain path.
 */
internal object StaticAssets {
  private val urls = ConcurrentHashMap<String, String>()

  /** The versioned URL of [path] (relative to `/static`, e.g. `css/app.css`). */
  fun url(path: String): String = urls.computeIfAbsent(path) {
    val bytes = StaticAssets::class.java.classLoader.getResourceAsStream("static/$path")?.use { it.readBytes() }
      ?: return@computeIfAbsent "/static/$path"
    val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }.take(10)
    "/static/$path?v=$hash"
  }
}

fun Application.configureRouting(tilesBaseUrl: String? = null) {
  install(SecurityHeaders) { this.tilesBaseUrl = tilesBaseUrl }

  routing {
    staticResources("/static", "static")
  }
}
