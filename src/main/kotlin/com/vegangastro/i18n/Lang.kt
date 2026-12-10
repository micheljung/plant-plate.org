package com.vegangastro.i18n

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.util.*

/**
 * The UI languages. Every UI string is written next to its use as `ui.t(de = "…", en = "…")`, so
 * adding a language means a new entry here and a new parameter on [t]: the compiler then lists
 * every string that still needs a translation.
 */
enum class Lang(val code: String) {
  DE("de"),
  EN("en");

  /** This language's version of one UI string. */
  fun t(de: String, en: String): String = when (this) {
    DE -> de
    EN -> en
  }

  companion object {
    /** Used when neither `?lang` nor `Accept-Language` names a supported language. */
    val DEFAULT = EN

    fun fromCode(code: String?): Lang? = entries.firstOrNull { it.code == code }

    /**
     * The supported language the `Accept-Language` header prefers most: entries ordered by q-value
     * (default 1, stable for ties), matched on the primary subtag (`de-CH` is `de`); `q=0`,
     * malformed q-values, `*` and unsupported languages are skipped. Null when nothing matches.
     */
    fun fromAcceptLanguage(header: String?): Lang? {
      if (header.isNullOrBlank()) return null
      return header.split(',')
        .mapNotNull { entry ->
          val parts = entry.split(';').map { it.trim() }
          val lang = fromCode(parts[0].substringBefore('-').lowercase()) ?: return@mapNotNull null
          val qParam = parts.drop(1).firstOrNull { it.startsWith("q=", ignoreCase = true) }
          val q = if (qParam == null) 1.0 else qParam.substring(2).trim().toDoubleOrNull()?.takeIf { it in 0.0..1.0 } ?: 0.0
          if (q > 0.0) lang to q else null
        }
        .sortedByDescending { it.second }
        .firstOrNull()?.first
    }
  }
}

/**
 * The UI language of one request. [explicit] is true when it was chosen with `?lang=` (or by the
 * page itself, like the tips pages): then [href] carries it on to internal links, form actions and
 * redirects; otherwise links stay clean and the next request resolves it again from the header.
 * [switchHref] is where the nav's language switcher links for each language.
 */
class UiLang(
  val lang: Lang,
  val explicit: Boolean,
  val switchHref: (Lang) -> String = { "?lang=${it.code}" },
) {
  fun t(de: String, en: String): String = lang.t(de, en)

  /** [path] with `lang=` appended when the language was chosen explicitly. */
  fun href(path: String): String =
    if (!explicit) path else path + (if ('?' in path) "&" else "?") + "lang=" + lang.code
}

private val UiLangKey = AttributeKey<UiLang>("UiLang")

/**
 * The request's UI language, resolved once per call: a supported `?lang=` query parameter, else
 * the `Accept-Language` header, else [Lang.DEFAULT]. When the header was consulted the response
 * gets `Vary: Accept-Language`, so resolve it before responding.
 *
 * The switcher links to the same page with `?lang=xx` for a GET without other query parameters;
 * any other request (a POST result, the OIDC callback) switches on the area's start page.
 */
fun ApplicationCall.uiLang(): UiLang = attributes.computeIfAbsent(UiLangKey) {
  val query = request.queryParameters
  val chosen = Lang.fromCode(query["lang"])
  if (chosen == null) response.headers.append(HttpHeaders.Vary, HttpHeaders.AcceptLanguage)
  val lang = chosen ?: Lang.fromAcceptLanguage(request.headers[HttpHeaders.AcceptLanguage]) ?: Lang.DEFAULT
  val samePage = request.httpMethod == HttpMethod.Get && query.names().all { it == "lang" }
  val path = request.path()
  val base = when {
    samePage -> ""
    path == "/admin" || path.startsWith("/admin/") -> "/admin"
    else -> "/"
  }
  UiLang(lang, explicit = chosen != null) { "$base?lang=${it.code}" }
}
