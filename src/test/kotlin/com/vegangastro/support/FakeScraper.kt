package com.vegangastro.support

import com.vegangastro.discovery.ScrapeResult
import com.vegangastro.discovery.Scraper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * In-memory [Scraper]: returns [results] by URL (empty result for an unknown URL), or runs
 * [behaviour] if set, which may suspend forever or throw.
 */
class FakeScraper : Scraper {
  val calls = CopyOnWriteArrayList<String>()
  val results = ConcurrentHashMap<String, ScrapeResult>()

  @Volatile var behaviour: (suspend (String) -> ScrapeResult)? = null

  override suspend fun scrape(url: String): ScrapeResult {
    calls += url
    return behaviour?.invoke(url) ?: results[url] ?: ScrapeResult(null, null)
  }
}
