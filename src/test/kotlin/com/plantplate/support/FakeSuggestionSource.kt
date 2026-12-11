package com.plantplate.support

import com.plantplate.discovery.Suggestion
import com.plantplate.discovery.SuggestionSource
import com.plantplate.i18n.Lang
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * In-memory [SuggestionSource]. Each call consumes the next scripted step ([then]); with an empty
 * script it returns [items]. A step may suspend (e.g. `awaitCancellation()`) or throw. [calls] counts
 * every call; [queries] records the query, language and limit of each.
 */
class FakeSuggestionSource : SuggestionSource {
  data class Query(val query: String, val lang: Lang, val limit: Int)

  val calls = AtomicInteger()
  val queries = CopyOnWriteArrayList<Query>()

  @Volatile var items: List<Suggestion> = emptyList()

  private val script = ConcurrentLinkedQueue<suspend (Query) -> List<Suggestion>>()

  fun then(step: suspend (Query) -> List<Suggestion>): FakeSuggestionSource = apply { script += step }

  override suspend fun suggest(query: String, lang: Lang, limit: Int): List<Suggestion> {
    calls.incrementAndGet()
    val q = Query(query, lang, limit)
    queries += q
    return script.poll()?.invoke(q) ?: items
  }
}
