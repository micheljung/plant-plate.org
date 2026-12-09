package com.vegangastro.support

import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*

/**
 * The cookies a browser keeps for `/admin`, by name, with their raw (encrypted) values. Kept by
 * hand rather than through the client's cookie plugin, which would not send `Secure` cookies to the
 * test engine's http URL, and so tests can tamper with values.
 */
class CookieJar {
  val cookies = linkedMapOf<String, String>()

  fun take(response: HttpResponse) {
    for (header in response.headers.getAll(HttpHeaders.SetCookie).orEmpty()) {
      val (name, value) = header.substringBefore(';').split('=', limit = 2)
      if ("Max-Age=0" in header || value.isEmpty()) cookies.remove(name) else cookies[name] = value
    }
  }

  fun header(): String = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
}

suspend fun HttpClient.getWith(jar: CookieJar, path: String): HttpResponse =
  get(path) { if (jar.cookies.isNotEmpty()) header(HttpHeaders.Cookie, jar.header()) }.also(jar::take)

/** A form POST with the jar's cookies, an optional `csrf` field, further [fields] and an `Origin` header (null: none). */
suspend fun HttpClient.postWith(
  jar: CookieJar,
  path: String,
  csrf: String?,
  origin: String? = "https://vegan-gastro.test",
  fields: List<Pair<String, String>> = emptyList(),
): HttpResponse =
  submitForm(
    path,
    parameters {
      csrf?.let { append("csrf", it) }
      fields.forEach { (name, value) -> append(name, value) }
    },
  ) {
    if (jar.cookies.isNotEmpty()) header(HttpHeaders.Cookie, jar.header())
    origin?.let { header(HttpHeaders.Origin, it) }
  }.also(jar::take)

/** The CSRF token of the first admin form in [body]. */
fun csrfOf(body: String): String = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(body)!!.groupValues[1]
