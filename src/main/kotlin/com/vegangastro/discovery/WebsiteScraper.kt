package com.vegangastro.discovery

import com.vegangastro.outreach.AddressCheck
import com.vegangastro.outreach.EmailAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.slf4j.LoggerFactory
import java.net.URLDecoder

/** What a website reveals: a normalised e-mail address and the declared `<html lang>`. */
data class ScrapeResult(val address: String?, val htmlLang: String?)

interface Scraper {
  /** Never throws for an unreachable or odd site (empty result instead); rethrows cancellation. */
  suspend fun scrape(url: String): ScrapeResult
}

/** Wired when no outbound client exists (tests), and as the admin scraper without OIDC; nothing may call it. */
object DisabledScraper : Scraper {
  override suspend fun scrape(url: String): ScrapeResult = throw IllegalStateException("discovery is disabled")
}

/**
 * Reads a website's home page and, if it shows no address, up to two same-host contact or
 * impressum pages. All requests go through [SafeHttp]. Logs carry only the host and the exception
 * class, never an address or page content; with [logHost] false (the visitor name lookup) only the
 * exception class.
 */
class HttpWebsiteScraper(
  private val http: SafeHttp,
  private val extraJunkDomains: Set<String>,
  val logHost: Boolean = true,
) : Scraper {
  override suspend fun scrape(url: String): ScrapeResult {
    val start = url.toHttpUrlOrNull() ?: return ScrapeResult(null, null)
    var lang: String? = null
    return try {
      val home = http.getHtml(start)
      lang = ScraperParsing.htmlLang(home.body)
      var address = ScraperParsing.findAddress(home.body, home.url.host, extraJunkDomains)
      for (link in ScraperParsing.contactLinks(home.body, home.url)) {
        if (address != null) break
        val page = http.getHtml(link)
        address = ScraperParsing.findAddress(page.body, home.url.host, extraJunkDomains)
      }
      ScrapeResult(address, lang)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      // OkHttp's "Canceled" IOException from a shutdown's cancelAll() must not become an empty result.
      currentCoroutineContext().ensureActive()
      if (logHost) log.info("scrape of {} failed ({})", start.host, e.javaClass.simpleName) else log.info("scrape failed ({})", e.javaClass.simpleName)
      ScrapeResult(null, lang)
    }
  }

  companion object {
    private val log = LoggerFactory.getLogger(HttpWebsiteScraper::class.java)
  }
}

/** Pure HTML parsing for [HttpWebsiteScraper]; regexes are bounded so a 1 MiB page stays cheap. */
object ScraperParsing {
  private val options = setOf(RegexOption.IGNORE_CASE)
  private val emailRegex = Regex("""[a-zA-Z][a-zA-Z\d_.+-]{0,63}@[a-zA-Z][a-zA-Z\d_.-]{0,252}\.[a-zA-Z]{2,24}""", options)
  private val mailtoRegex = Regex("""href\s*=\s*["']mailto:([^"'?\s]{1,254})""", options)
  private val langRegex = Regex("""<html\b[^>]{0,500}?\blang\s*=\s*["']?([a-zA-Z]{2,3}(?:-[a-zA-Z0-9]{1,8})*)""", options)
  private val linkRegex = Regex("""<a\b[^>]{0,500}?\bhref\s*=\s*["']([^"'\s]{1,500})["'][^>]{0,500}>(.{0,300}?)</a>""", options + RegexOption.DOT_MATCHES_ALL)
  private val contactWords = Regex("""contact|kontakt""", options)
  private val impressumWords = Regex("""impressum|imprint""", options)

  /** Error-reporting and asset hosts that leak into page source. */
  private val noiseDomains = setOf("sentry-next.wixpress.com", "sentry-viewer.wixpress.com", "sentry.wixpress.com", "sentry.io", "wixpress.com")
  private val fileSuffixes = listOf(".png", ".jpg", ".jpeg", ".gif", ".svg", ".webp", ".css", ".js")

  fun htmlLang(html: String): String? = langRegex.find(html)?.groupValues?.get(1)?.lowercase()

  /**
   * The best address on the page: on the site's own domain before others, `info@` first within each
   * group. Every hit is normalised through [EmailAddress.normalize] (junk domains dropped).
   */
  fun findAddress(html: String, host: String, extraJunkDomains: Set<String>): String? {
    val mailtos = mailtoRegex.findAll(html).mapNotNull { runCatching { URLDecoder.decode(it.groupValues[1], Charsets.UTF_8) }.getOrNull() }
    val texts = emailRegex.findAll(html).map { it.value }
    val addresses = (mailtos + texts)
      .filter { raw -> fileSuffixes.none { raw.lowercase().endsWith(it) } }
      .mapNotNull { (EmailAddress.normalize(it, extraJunkDomains) as? AddressCheck.Valid)?.address }
      .filter { address -> noiseDomains.none { address.endsWith("@$it") || address.endsWith(".$it") } }
      .distinct()
      .toList()
    val siteDomain = host.lowercase().removePrefix("www.")
    val own = addresses.filter { it.substringAfter('@') == siteDomain }
    return pick(own) ?: pick(addresses)
  }

  private fun pick(addresses: List<String>): String? = addresses.firstOrNull { it.startsWith("info@") } ?: addresses.firstOrNull()

  /** Same-host http(s) links whose text or href says contact, then impressum; at most one of each. */
  fun contactLinks(html: String, base: HttpUrl): List<HttpUrl> {
    val links = linkRegex.findAll(html).mapNotNull { match ->
      val url = base.resolve(match.groupValues[1]) ?: return@mapNotNull null
      if (url.host != base.host || (url.scheme != "http" && url.scheme != "https")) return@mapNotNull null
      url.newBuilder().fragment(null).build() to (match.groupValues[1] + " " + match.groupValues[2])
    }.toList()
    val contact = links.firstOrNull { contactWords.containsMatchIn(it.second) }?.first
    val impressum = links.firstOrNull { impressumWords.containsMatchIn(it.second) }?.first
    return listOfNotNull(contact, impressum).distinct().filter { it != base }
  }
}
