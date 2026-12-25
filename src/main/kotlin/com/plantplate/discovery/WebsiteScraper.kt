package com.plantplate.discovery

import com.plantplate.outreach.AddressCheck
import com.plantplate.outreach.EmailAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.slf4j.LoggerFactory
import java.net.URLDecoder
import java.util.TreeMap
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * One occurrence of an e-mail address on a page. Context convention: [context] excludes the address
 * text itself (`before + " " + after`, both trimmed windows of the page's stripped text); [at] is
 * `before.length`, the index of the separating space where the address stood. Left of the occurrence
 * is `context[0, at)`, right is `context[at, end)`; `at = 0` puts the whole context on the right.
 * [toString] is opaque so neither address nor context reaches a log.
 */
data class AddressHit(val address: String, val context: String, val at: Int = 0) {
  override fun toString(): String = "AddressHit"
}

/**
 * What a website reveals: a normalised e-mail address ([address]), the declared `<html lang>`, every
 * occurrence found ([hits]) and whether the whole site was read ([complete]). [toString] prints only
 * [complete] and the number of hits, never an address.
 */
data class ScrapeResult(
  /**
   * The first page's choice by [ScraperParsing.findAddress]; informational: the lookup and the admin
   * discovery choose from [hits] ([LocationMatcher]); `replayResolution` reads it as the old choice.
   */
  val address: String?,
  val htmlLang: String?,
  val hits: List<AddressHit> = listOfNotNull(address).map { AddressHit(it, "") },
  val complete: Boolean = true,
  /** A page ran out of the budget (the scrape is then incomplete); an incomplete scrape without it had a failed page. */
  val timedOut: Boolean = false,
  /** A read page has a contact form ([ScraperParsing.hasContactForm]); only picks a metric label. */
  val formSeen: Boolean = false,
) {
  override fun toString(): String = "ScrapeResult(complete=$complete, hits=${hits.size})"
}

interface Scraper {
  /**
   * Never throws for an unreachable or odd site (empty result instead); rethrows cancellation.
   * [budget] bounds the whole scrape where the implementation honours it.
   */
  suspend fun scrape(url: String, budget: Duration? = null): ScrapeResult
}

/** Wired when no outbound client exists (tests), and as the admin scraper without OIDC; nothing may call it. */
object DisabledScraper : Scraper {
  override suspend fun scrape(url: String, budget: Duration?): ScrapeResult = throw IllegalStateException("discovery is disabled")
}

/**
 * Reads a website's home page and up to two same-host pages ([ScraperParsing.contactLinks]). All requests go
 * through [SafeHttp]. Logs carry only the host and the exception class, never an address or page
 * content; with [logHost] false (the visitor name lookup) only the exception class.
 *
 * Every page is read (the visitor lookup and the admin discovery alike), each in its own `try`: a
 * failing page keeps the hits already collected and marks the result incomplete, except a definitive
 * absence (HTTP 404/410 or a non-HTML 2xx), which counts as fetched. A home page with a definitive
 * absence is a dead site: no hits, complete. A [budget] bounds the whole scrape; an exhausted one stops
 * with the hits so far.
 */
class HttpWebsiteScraper(
  private val http: SafeHttp,
  private val extraJunkDomains: Set<String>,
  val logHost: Boolean = true,
) : Scraper {
  override suspend fun scrape(url: String, budget: Duration?): ScrapeResult {
    val start = url.toHttpUrlOrNull() ?: return ScrapeResult(null, null)
    return scrapeAll(start, budget)
  }

  private sealed interface Fetch {
    class Page(val page: FetchedPage) : Fetch
    data object Absent : Fetch
    data object Failed : Fetch
    data object OutOfTime : Fetch
  }

  private suspend fun fetch(url: HttpUrl, mark: TimeSource.Monotonic.ValueTimeMark, budget: Duration?): Fetch =
    try {
      val page = if (budget == null) {
        http.getHtml(url)
      } else {
        withTimeoutOrNull((budget - mark.elapsedNow()).coerceAtLeast(Duration.ZERO)) { http.getHtml(url) }
      }
      if (page == null) {
        currentCoroutineContext().ensureActive()
        Fetch.OutOfTime
      } else {
        Fetch.Page(page)
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      currentCoroutineContext().ensureActive()
      logFailure(url, e)
      val absent = e is UnacceptableResponseException &&
        (e.reason == UnacceptableResponseException.Reason.NOT_HTML ||
          (e.reason == UnacceptableResponseException.Reason.HTTP_STATUS && (e.status == 404 || e.status == 410)))
      if (absent) Fetch.Absent else Fetch.Failed
    }

  private suspend fun scrapeAll(start: HttpUrl, budget: Duration?): ScrapeResult {
    val mark = TimeSource.Monotonic.markNow()
    val home = when (val r = fetch(start, mark, budget)) {
      is Fetch.Page -> r.page
      Fetch.Absent -> return ScrapeResult(null, null, hits = emptyList(), complete = true)
      Fetch.OutOfTime -> return ScrapeResult(null, null, hits = emptyList(), complete = false, timedOut = true)
      Fetch.Failed -> return ScrapeResult(null, null, hits = emptyList(), complete = false)
    }
    val host = home.url.host
    val homeBody = home.body.take(PARSE_MAX)
    val hits = ScraperParsing.findHits(homeBody, extraJunkDomains).toMutableList()
    var address = ScraperParsing.findAddress(homeBody, host, extraJunkDomains)
    var formSeen = ScraperParsing.hasContactForm(homeBody)
    var complete = true
    var timedOut = false
    for (link in ScraperParsing.contactLinks(homeBody, home.url)) {
      when (val r = fetch(link, mark, budget)) {
        is Fetch.Page -> {
          val body = r.page.body.take(PARSE_MAX)
          hits += ScraperParsing.findHits(body, extraJunkDomains)
          if (address == null) address = ScraperParsing.findAddress(body, host, extraJunkDomains)
          formSeen = formSeen || ScraperParsing.hasContactForm(body)
        }
        Fetch.Absent -> Unit
        Fetch.Failed -> complete = false
        Fetch.OutOfTime -> {
          complete = false
          timedOut = true
          break
        }
      }
    }
    return ScrapeResult(address, ScraperParsing.htmlLang(homeBody), hits, complete, timedOut, formSeen)
  }

  private fun logFailure(url: HttpUrl, e: Exception) {
    if (logHost) log.info("scrape of {} failed ({})", url.host, e.javaClass.simpleName) else log.info("scrape failed ({})", e.javaClass.simpleName)
  }

  companion object {
    private val log = LoggerFactory.getLogger(HttpWebsiteScraper::class.java)

    /** A scrape parses at most this many characters of each page (the parsers are linear, this bounds the CPU). */
    internal const val PARSE_MAX = 256_000
  }
}

/** Pure HTML parsing for [HttpWebsiteScraper]; regexes are bounded so a 1 MiB page stays cheap. */
object ScraperParsing {
  private val options = setOf(RegexOption.IGNORE_CASE)
  private val emailRegex = Regex("""[a-zA-Z][a-zA-Z\d_.+-]{0,63}@[a-zA-Z][a-zA-Z\d_.-]{0,252}\.[a-zA-Z]{2,24}""", options)
  private val mailtoRegex = Regex("""href\s*=\s*["']mailto:([^"'?\s]{1,254})""", options)
  private val langRegex = Regex("""<html\b[^>]{0,500}?\blang\s*=\s*["']?([a-zA-Z]{2,3}(?:-[a-zA-Z0-9]{1,8})*)""", options)
  private val anchorOpenRegex = Regex("""<a\b[^<>]{0,1000}>""", options)
  private val hrefRegex = Regex("""\bhref\s*=\s*["']([^"'\s]{1,500})["']""", options)
  private const val LINK_TEXT_MAX = 300
  private val contactWords = Regex("""contact|kontakt""", options)
  private val impressumWords = Regex("""impressum|imprint""", options)
  private val fallbackWords = Regex("""privacy|datenschutz|about|[uü]e?ber[-_ ]uns""", options)
  private val footerRegex = Regex("""<footer\b""", options)

  /** Error-reporting and asset hosts that leak into page source. */
  private val noiseDomains = setOf("sentry-next.wixpress.com", "sentry-viewer.wixpress.com", "sentry.wixpress.com", "sentry.io", "wixpress.com")
  private val fileSuffixes = listOf(".png", ".jpg", ".jpeg", ".gif", ".svg", ".webp", ".css", ".js")

  fun htmlLang(html: String): String? = langRegex.find(html)?.groupValues?.get(1)?.lowercase()

  private val formRegex = Regex("""<form\b""", options)
  private val textareaRegex = Regex("""<textarea\b""", options)

  private val hiddenOpenRegex = Regex("""<!--|<(script|style)\b""", options)

  /**
   * A heuristic for a contact form: a `<form` and a `<textarea` on the page (a search or newsletter form
   * has no text area), outside comments and `<script>`/`<style>` elements (an unclosed one stays page text).
   */
  fun hasContactForm(html: String): Boolean {
    val visible = buildString(html.length) {
      var pos = 0
      while (true) {
        val open = hiddenOpenRegex.find(html, pos) ?: break
        val element = open.groups[1]?.value
        val close = html.indexOf(if (element == null) "-->" else "</$element", open.range.last + 1, ignoreCase = true)
        if (close < 0) break
        append(html, pos, open.range.first).append(' ')
        pos = close
      }
      append(html, pos, html.length)
    }
    return formRegex.containsMatchIn(visible) && textareaRegex.containsMatchIn(visible)
  }

  /**
   * One `<a …>` tag: its range, its own text ([tag]) and, when `</a>` follows within [LINK_TEXT_MAX]
   * characters, the link text's end ([textEnd]) and the end after `</a>` ([end]); else both -1.
   */
  private class Anchor(val start: Int, val tagEnd: Int, val tag: String, val textEnd: Int, val end: Int)

  /** The first `<a …>` tag of [s] at or after [from]; linear: a tag never spans `<` or `>`, the link text is bounded. */
  private fun nextAnchor(s: String, from: Int): Anchor? {
    val m = anchorOpenRegex.find(s, from) ?: return null
    val tagEnd = m.range.last + 1
    val window = s.substring(tagEnd, minOf(s.length, tagEnd + LINK_TEXT_MAX + 4))
    val close = window.indexOf("</a>", ignoreCase = true)
    val textEnd = if (close in 0..LINK_TEXT_MAX) tagEnd + close else -1
    return Anchor(m.range.first, tagEnd, m.value, textEnd, if (textEnd < 0) -1 else textEnd + 4)
  }

  private fun decodeMailto(tag: String): String? =
    mailtoRegex.find(tag)?.let { runCatching { URLDecoder.decode(it.groupValues[1], Charsets.UTF_8) }.getOrNull() }

  /**
   * The best address on the page: on the site's own domain before others, `info@` first within each
   * group. Every hit is normalised through [EmailAddress.normalize] (junk domains dropped).
   */
  fun findAddress(html: String, host: String, extraJunkDomains: Set<String>): String? {
    val addresses = candidates(html, extraJunkDomains)
    val siteDomain = host.lowercase().removePrefix("www.")
    val own = addresses.filter { it.substringAfter('@') == siteDomain }
    return pick(own) ?: pick(addresses)
  }

  /** The distinct normalised, non-junk addresses of the raw HTML in find order: what [findAddress] picks from. */
  internal fun candidates(html: String, extraJunkDomains: Set<String>): List<String> {
    val mailtos = mailtoRegex.findAll(html).mapNotNull { runCatching { URLDecoder.decode(it.groupValues[1], Charsets.UTF_8) }.getOrNull() }
    val texts = emailRegex.findAll(html).map { it.value }
    return (mailtos + texts).mapNotNull { clean(it, extraJunkDomains) }.distinct().toList()
  }

  private fun clean(raw: String, extraJunkDomains: Set<String>): String? {
    if (fileSuffixes.any { raw.lowercase().endsWith(it) }) return null
    val address = (EmailAddress.normalize(raw, extraJunkDomains) as? AddressCheck.Valid)?.address ?: return null
    return address.takeIf { a -> noiseDomains.none { a.endsWith("@$it") || a.endsWith(".$it") } }
  }

  // --- findHits: occurrences of addresses with their page context -------------------------------------

  private const val BLOCK = '\uE000'
  private const val OCC_OPEN = '\uE001'
  private const val MARK_END = '\uE002'
  private const val ANCHOR_END = '\uE003'
  private const val DIGIT_BASE = 0xE010

  private const val BEFORE_MAX = 300
  private const val AFTER_NEAR_MAX = 300
  private const val AFTER_FAR_MAX = 150
  private const val PER_ADDRESS_MAX = 5
  private const val PER_PAGE_MAX = 50

  private val forgeableChars = Regex("""[\uE000-\uF8FF\u0000-\u0008\u000B\u000C\u000E-\u001F]""")
  private val blockRegex = Regex("""</(?:p|li|div|tr|table|h[1-6])\s{0,50}>|<h[1-6]\b[^<>]{0,500}>|<br\s{0,50}/?>(?:\s{0,50}<br\s{0,50}/?>)+""", options)
  private val brRegex = Regex("""<br\s{0,50}/?>""", options)
  private val entityRegex = Regex("""&(#[xX][0-9a-fA-F]{1,8}|#[0-9]{1,8}|[a-zA-Z][a-zA-Z0-9]{1,9});""")
  private val rawElementRegex = Regex("""<(script|style|svg)\b[^<>]*>""", options)
  private val tagRegex = Regex("""<[a-zA-Z/!?][^<>]*>""")
  private val angleRegex = Regex("""&(?:(lt|#0*60|#[xX]0*3[cC])|(gt|#0*62|#[xX]0*3[eE]));""")
  private val ampRegex = Regex("""&(?:amp|#0*38|#[xX]0*26);""")
  private val whitespaceRegex = Regex("""[\s\u00A0]+""")

  private val latin1Names = (
    "nbsp iexcl cent pound curren yen brvbar sect uml copy ordf laquo not shy reg macr deg plusmn sup2 sup3 acute micro para " +
      "middot cedil sup1 ordm raquo frac14 frac12 frac34 iquest Agrave Aacute Acirc Atilde Auml Aring AElig Ccedil Egrave " +
      "Eacute Ecirc Euml Igrave Iacute Icirc Iuml ETH Ntilde Ograve Oacute Ocirc Otilde Ouml times Oslash Ugrave Uacute " +
      "Ucirc Uuml Yacute THORN szlig agrave aacute acirc atilde auml aring aelig ccedil egrave eacute ecirc euml igrave " +
      "iacute icirc iuml eth ntilde ograve oacute ocirc otilde ouml divide oslash ugrave uacute ucirc uuml yacute thorn yuml"
    ).split(' ')

  private val namedEntities: Map<String, String> =
    latin1Names.withIndex().associate { (i, name) -> name to (if (i == 0) " " else (0xA0 + i).toChar().toString()) } +
      mapOf("quot" to "\"", "apos" to "'", "commat" to "@")

  // Cloudflare e-mail protection: the hex value is a key byte, then each address byte XOR the key.
  private val cfAttrRegex = Regex("""(data-cfemail\s{0,20}=\s{0,20}["'])((?:[0-9a-fA-F]{2}){2,200})(?=["'])""", options)
  private val cfHrefRegex = Regex("""(href\s{0,20}=\s{0,20}["'])(?:https?://[^"'\s/<>]{1,253})?/cdn-cgi/l/email-protection#((?:[0-9a-fA-F]{2}){2,200})(?=["'])""", options)
  private val cfDecodedChars = Regex("""[a-zA-Z\d_.+@-]{1,200}""")

  // `name (at) domain [dot] ch`: the bracketed word only between address characters.
  private val obfuscatedAtRegex = Regex("""(?<=[a-zA-Z\d_.+-])\s{0,3}[(\[]\s{0,3}at\s{0,3}[)\]]\s{0,3}(?=[a-zA-Z])""", options)
  private val obfuscatedDotRegex = Regex("""(?<=[a-zA-Z\d])\s{0,3}[(\[]\s{0,3}dot\s{0,3}[)\]]\s{0,3}(?=[a-zA-Z\d])""", options)

  private fun decodeCfemail(hex: String): String? {
    val bytes = hex.chunked(2).map { it.toInt(16) }
    val decoded = String(ByteArray(bytes.size - 1) { (bytes[it + 1] xor bytes[0]).toByte() }, Charsets.UTF_8)
    return decoded.takeIf { cfDecodedChars.matches(it) }
  }

  /** Cloudflare-protected addresses decoded locally: `data-cfemail` values become the address, protection links `mailto:` links. */
  private fun decodeCloudflare(html: String): String {
    if (!html.contains("cfemail", ignoreCase = true) && !html.contains("/cdn-cgi/l/email-protection", ignoreCase = true)) return html
    val attrs = cfAttrRegex.replace(html) { m -> decodeCfemail(m.groupValues[2])?.let { m.groupValues[1] + it } ?: m.value }
    return cfHrefRegex.replace(attrs) { m -> decodeCfemail(m.groupValues[2])?.let { m.groupValues[1] + "mailto:" + it } ?: m.value }
  }

  /** Pronouns that precede a bracketed "at" in prose ("Besuchen Sie uns (at) …"), never a local part here. */
  private val proseWords = setOf("uns", "us", "wir", "me", "mich", "mir", "ich", "you", "sie", "ihr", "dich", "dir", "euch", "him", "her", "them")
  private const val LOCAL_SCAN_MAX = 64

  /**
   * `(at)`/`[at]` and `(dot)`/`[dot]` between address characters become `@` and `.` (after entities, so
   * `&#40;at&#41;` too), in page text only (never inside a tag), and `(at)` only after a plausible local part.
   */
  private fun deobfuscate(text: String): String {
    if (!text.contains("at", ignoreCase = true)) return text
    return buildString(text.length) {
      var pos = 0
      for (tag in tagRegex.findAll(text)) {
        append(deobfuscateText(text.substring(pos, tag.range.first))).append(tag.value)
        pos = tag.range.last + 1
      }
      append(deobfuscateText(text.substring(pos)))
    }
  }

  private fun deobfuscateText(text: String): String {
    val at = obfuscatedAtRegex.replace(text) { m -> if (plausibleLocal(text, m.range.first)) "@" else m.value }
    return obfuscatedDotRegex.replace(at, ".")
  }

  /** The address characters right before [end] (at most [LOCAL_SCAN_MAX] read) are a generic local part, or 3+ chars and no prose word. */
  private fun plausibleLocal(text: String, end: Int): Boolean {
    var start = end
    while (start > 0 && end - start < LOCAL_SCAN_MAX && text[start - 1].let { it.isLetterOrDigit() && it.code < 128 || it in "_.+-" }) start--
    val local = text.substring(start, end).lowercase()
    return local in LocationMatcher.GENERIC || (local.length >= 3 && local !in proseWords)
  }

  internal val latin1EntityCount: Int get() = latin1Names.size

  /** Decodes numeric and Latin-1 named entities, never `&lt;`, `&gt;`, `&amp;` or their numeric forms (code points 60, 62, 38). */
  private fun decodeEntities(text: String): String = entityRegex.replace(text) { m ->
    val body = m.groupValues[1]
    if (body[0] != '#') return@replace namedEntities[body] ?: m.value
    val code = (if (body[1] == 'x' || body[1] == 'X') body.substring(2).toLongOrNull(16) else body.substring(1).toLongOrNull()) ?: return@replace m.value
    when {
      code == 60L || code == 62L || code == 38L -> m.value
      code > 0x10FFFF || code in 0xD800..0xDFFF || code in 0xE000..0xF8FF || (code < 0x20 && code != 9L && code != 10L && code != 13L) -> " "
      else -> String(Character.toChars(code.toInt()))
    }
  }

  private fun digits(index: Int): String = index.toString().map { (DIGIT_BASE + (it - '0')).toChar() }.joinToString("")

  private class Occurrence(val start: Int, val end: Int, val raw: String)

  /**
   * Every occurrence of an address on a page with the stripped text around it: at most 5 per address and
   * 50 per page, in page order, junk (invalid, noise domain, file suffix) dropped. Own and foreign
   * addresses alike (the host is not known here). Blocks (`</p>`, `</li>`, `</div>`, `</tr>`, `</table>`,
   * headings, two or more `<br>`) bound the windows, and so does every neighbouring occurrence, junk
   * ones included; see [AddressHit] for the context convention. `<script>`, `<style>` and `<svg>`
   * elements are no page text (their addresses are zero-width occurrences). A run of occurrences of one
   * address with only blank text between them in one block (an attribute or `mailto:` tag and the same
   * address as text right after it) is one occurrence, so its context keeps both sides.
   *
   * Every step is linear in the page length (no regex backtracks across a tag or an unbounded span).
   *
   * On the pinned fixtures the addresses of [findHits] include every address of [candidates]
   * (entity-encoded ones on top). This is pinned by fixtures, not guaranteed for every page (the
   * 5-per-address and 50-per-page caps, and inputs the fixtures do not cover, can differ).
   */
  fun findHits(html: String, extraJunkDomains: Set<String>): List<AddressHit> {
    val markers = ArrayList<String>()
    fun marker(raw: String): String {
      markers += raw
      return OCC_OPEN + digits(markers.size - 1) + MARK_END
    }
    fun key(raw: String) = clean(raw, extraJunkDomains) ?: raw.lowercase()

    /** One zero-width occurrence marker per distinct address in [text] (a mailto and a text match of one address are one). */
    fun markersIn(text: String): String {
      if ('@' !in text && !text.contains("mailto:", ignoreCase = true)) return ""
      val found = LinkedHashMap<String, String>()
      for (r in mailtoRegex.findAll(text)) {
        val raw = runCatching { URLDecoder.decode(r.groupValues[1], Charsets.UTF_8) }.getOrNull() ?: continue
        found.putIfAbsent(key(raw), raw)
      }
      for (r in emailRegex.findAll(text)) found.putIfAbsent(key(r.value), r.value)
      return found.values.joinToString("") { marker(it) }
    }

    // 1. forged marker characters and C0 controls; Cloudflare-protected addresses decoded; script, style
    //    and svg elements become one space (their addresses stay, as zero-width occurrences); blocks on the raw HTML
    val raw = decodeCloudflare(forgeableChars.replace(html, " "))
    var s = buildString(raw.length) {
      var pos = 0
      while (true) {
        val open = rawElementRegex.find(raw, pos) ?: break
        val close = raw.indexOf("</" + open.groupValues[1], open.range.last + 1, ignoreCase = true)
        if (close < 0) break
        val gt = raw.indexOf('>', close)
        val end = if (gt < 0) raw.length else gt + 1
        append(raw, pos, open.range.first).append(' ').append(markersIn(raw.substring(open.range.first, end))).append(' ')
        pos = end
      }
      append(raw, pos, raw.length)
    }
    s = blockRegex.replace(s, " $BLOCK ")
    s = brRegex.replace(s, "\n")
    // 2. entities, part 1; then the `(at)`/`[dot]` obfuscations
    s = deobfuscate(decodeEntities(s))
    // 3. mailto anchors whose link text is at most 300 chars: the link text between two markers
    val decoded = s
    s = buildString(decoded.length) {
      var pos = 0
      while (true) {
        val a = nextAnchor(decoded, pos) ?: break
        val address = if (a.end < 0) null else decodeMailto(a.tag)
        if (address == null) {
          append(decoded, pos, a.tagEnd)
          pos = a.tagEnd
          continue
        }
        append(decoded, pos, a.start).append(' ').append(marker(address)).append(decoded, a.tagEnd, a.textEnd)
        append(ANCHOR_END).append(digits(markers.size - 1)).append(MARK_END).append(' ')
        pos = a.end
      }
      append(decoded, pos, decoded.length)
    }
    // 4. tags: addresses in their own text, then the tag is one space
    s = tagRegex.replace(s) { m -> markersIn(m.value) + " " }
    s = angleRegex.replace(s) { if (it.groups[1] != null) "<" else ">" }
    s = ampRegex.replace(s, "&")
    s = whitespaceRegex.replace(s, " ")

    // 5. final scan: markers out, block bounds and offsets recorded in the clean text
    val sb = StringBuilder(s.length)
    val bounds = ArrayList<Int>()
    val startOf = IntArray(markers.size) { -1 }
    val endOf = IntArray(markers.size) { -1 }
    var i = 0
    while (i < s.length) {
      val c = s[i]
      if (c == BLOCK) {
        bounds += sb.length
        i++
      } else if (c == OCC_OPEN || c == ANCHOR_END) {
        var j = i + 1
        var index = 0
        while (j < s.length && s[j].code in DIGIT_BASE..DIGIT_BASE + 9) {
          index = index * 10 + (s[j].code - DIGIT_BASE)
          j++
        }
        if (index < markers.size) (if (c == OCC_OPEN) startOf else endOf)[index] = sb.length
        i = j + 1
      } else {
        sb.append(c)
        i++
      }
    }
    val text = sb.toString()

    val occurrences = ArrayList<Occurrence>()
    val anchorSpans = TreeMap<Int, Int>()
    for (k in markers.indices) {
      if (startOf[k] < 0) continue
      val end = if (endOf[k] >= startOf[k]) endOf[k] else startOf[k]
      occurrences += Occurrence(startOf[k], end, markers[k])
      if (end > startOf[k]) anchorSpans[startOf[k]] = k
    }
    for (m in emailRegex.findAll(text)) {
      val span = anchorSpans.floorEntry(m.range.first)
      if (span != null && m.range.last + 1 <= endOf[span.value] && key(m.value) == key(markers[span.value])) continue
      occurrences += Occurrence(m.range.first, m.range.last + 1, m.value)
    }
    occurrences.sortWith(compareBy<Occurrence> { it.start }.thenBy { it.end })
    // One occurrence per run of the same address with only blank text between and no block bound in the
    // gap (a tag marker and the text right after it), so the run's context is never split in two halves.
    val merged = ArrayList<Occurrence>(occurrences.size)
    for (occ in occurrences) {
      val last = merged.lastOrNull()
      val adjacent = last != null && key(last.raw) == key(occ.raw) &&
        (occ.start <= last.end || (text.substring(last.end, occ.start).isBlank() && firstBoundAtOrAfter(bounds, last.end).let { it == null || it > occ.start }))
      if (adjacent) merged[merged.size - 1] = Occurrence(last!!.start, maxOf(last.end, occ.end), last.raw) else merged += occ
    }

    // 6. windows and 7. caps
    val hits = ArrayList<AddressHit>()
    val perAddress = HashMap<String, Int>()
    var previousEnd = 0
    for ((n, occ) in merged.withIndex()) {
      val pEnd = minOf(previousEnd, occ.start)
      previousEnd = maxOf(previousEnd, occ.end)
      val address = clean(occ.raw, extraJunkDomains) ?: continue
      if (hits.size >= PER_PAGE_MAX) break
      if ((perAddress[address] ?: 0) >= PER_ADDRESS_MAX) continue
      val blockStart = lastBoundAtOrBefore(bounds, occ.start) ?: 0
      val nextBound = firstBoundAtOrAfter(bounds, occ.end)
      val next = merged.getOrNull(n + 1)
      val sameBlock = next != null && (nextBound == null || next.start < nextBound)
      val before = text.substring(maxOf(blockStart, pEnd, occ.start - BEFORE_MAX), occ.start).trim()
      var limit = minOf(nextBound ?: text.length, occ.end + (if (sameBlock) AFTER_NEAR_MAX else AFTER_FAR_MAX))
      if (sameBlock) limit = minOf(limit, maxOf(occ.end, next!!.start))
      val after = text.substring(occ.end, maxOf(occ.end, limit)).trim()
      perAddress[address] = (perAddress[address] ?: 0) + 1
      hits += AddressHit(address, "$before $after", before.length)
    }
    return hits
  }

  /** The first of the ascending [bounds] that is `>= x`, or null. */
  private fun firstBoundAtOrAfter(bounds: List<Int>, x: Int): Int? {
    val i = bounds.binarySearch(x)
    return if (i >= 0) x else bounds.getOrNull(-i - 1)
  }

  /** The last of the ascending [bounds] that is `<= x`, or null. */
  private fun lastBoundAtOrBefore(bounds: List<Int>, x: Int): Int? {
    val i = bounds.binarySearch(x)
    return if (i >= 0) x else bounds.getOrNull(-i - 2)
  }

  private fun pick(addresses: List<String>): String? = addresses.firstOrNull { it.startsWith("info@") } ?: addresses.firstOrNull()

  /**
   * At most two same-host http(s) links: the first whose text or href says contact, the first that says
   * impressum; a missing one is filled by a privacy or about link, then by a link after the last `<footer`.
   */
  fun contactLinks(html: String, base: HttpUrl): List<HttpUrl> {
    class Link(val url: HttpUrl, val text: String, val start: Int)
    val links = ArrayList<Link>()
    var pos = 0
    while (true) {
      val a = nextAnchor(html, pos) ?: break
      pos = a.tagEnd
      if (a.end < 0) continue
      val href = hrefRegex.find(a.tag)?.groupValues?.get(1) ?: continue
      pos = a.end
      val url = base.resolve(href) ?: continue
      if (url.host != base.host || (url.scheme != "http" && url.scheme != "https")) continue
      // Cloudflare's interstitials (e-mail protection, challenges) are no page to read.
      if (url.encodedPath.startsWith("/cdn-cgi/")) continue
      links += Link(url.newBuilder().fragment(null).build(), href + " " + html.substring(a.tagEnd, a.textEnd), a.start)
    }
    val contact = links.firstOrNull { contactWords.containsMatchIn(it.text) }?.url
    val impressum = links.firstOrNull { impressumWords.containsMatchIn(it.text) }?.url
    val named = listOfNotNull(contact, impressum).distinct().filter { it != base }
    if (named.size >= 2) return named
    val footer = footerRegex.findAll(html).lastOrNull()?.range?.first ?: html.length
    val fallback = links.filter { fallbackWords.containsMatchIn(it.text) } + links.filter { it.start > footer }
    return (named + fallback.map { it.url }).distinct().filter { it != base }.take(2)
  }
}
