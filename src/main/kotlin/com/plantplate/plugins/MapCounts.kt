package com.plantplate.plugins

import com.plantplate.config.AppConfig
import com.plantplate.outreach.RecipientRepository
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Clock
import java.time.Duration

private val SNAPSHOT_TTL = Duration.ofHours(1)

/** The form [RecipientRepository.mapCounts] stores and the points layer's `osm_ref` uses: `node/1`, `way/1`, `relation/1`. */
private val OSM_REF_FORM = Regex("^(node|way|relation)/[1-9][0-9]{0,11}$")

/** The JSON body, rebuilt at most once per [SNAPSHOT_TTL] of [clock]; concurrent callers wait for the one rebuild. */
internal class MapCountsSnapshot(private val clock: Clock, private val load: suspend () -> String) {
  private val lock = Mutex()
  private var body: String? = null
  private var builtAt = 0L

  suspend fun get(): String = lock.withLock {
    val now = clock.millis()
    body?.takeIf { now - builtAt in 0 until SNAPSHOT_TTL.toMillis() } ?: load().also {
      body = it
      builtAt = now
    }
  }
}

/**
 * `GET /map/counts.json`, only with `TILES_BASE_URL` (else no route, 404): the public request count and
 * catalogue status of the businesses on the hero map, as `{ "<osm_ref>": { "n": 3, "listed": false } }`.
 *
 * The key is the stored OSM ref exactly as `node/123`, `way/45` or `relation/6` (lower-case type, slash,
 * decimal id), the form the points layer's `osm_ref` property must use too. Only named, not delisted
 * businesses with `n > 0` (the pick result's count) or a catalogue entry appear; nothing else is
 * published. The body is an in-memory snapshot of at most one hour; the response is public and
 * cacheable for an hour. Refs and counts are never logged or put in metrics.
 */
fun Application.configureMapCounts(config: AppConfig, repo: RecipientRepository, clock: Clock) {
  if (config.tilesBaseUrl == null) return
  val snapshot = MapCountsSnapshot(clock) {
    val entries = repo.mapCounts().filter { OSM_REF_FORM.matches(it.osmRef) }
      .groupBy { it.osmRef }
      .mapValues { (_, rows) ->
        JsonObject(mapOf("n" to JsonPrimitive(rows.sumOf { it.n }), "listed" to JsonPrimitive(rows.any { it.listed })))
      }
    JsonObject(entries).toString()
  }
  routing {
    get("/map/counts.json") {
      call.response.headers.append(HttpHeaders.CacheControl, "public, max-age=3600")
      call.respondText(snapshot.get(), ContentType.Application.Json)
    }
  }
}
