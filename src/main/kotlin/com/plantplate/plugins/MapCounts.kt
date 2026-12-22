package com.plantplate.plugins

import com.plantplate.config.AppConfig
import com.plantplate.outreach.OsmListingRepository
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

  @Volatile
  private var invalidated = false

  /** The next [get] rebuilds (called after an import). */
  fun invalidate() {
    invalidated = true
  }

  suspend fun get(): String = lock.withLock {
    val now = clock.millis()
    val reuse = if (invalidated) null else body?.takeIf { now - builtAt in 0 until SNAPSHOT_TTL.toMillis() }
    reuse ?: run {
      invalidated = false
      load().also {
        body = it
        builtAt = now
      }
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
 * published. The refs of OSM-imported places (not stale, not delisted: the same predicate as
 * [OsmListingRepository.isImportedListedRef]) are published too, with `listed: true` and their request
 * count by ref (0 if none), so an imported place's ref is public here. The body is an in-memory
 * snapshot of at most one hour (rebuilt at once after an import through the returned function); the
 * response is public and cacheable for an hour. Refs and counts are never logged or put in metrics.
 *
 * Returns the function that invalidates the snapshot (a no-op without `TILES_BASE_URL`).
 */
fun Application.configureMapCounts(config: AppConfig, repo: RecipientRepository, osm: OsmListingRepository, clock: Clock): () -> Unit {
  if (config.tilesBaseUrl == null) return {}
  val snapshot = MapCountsSnapshot(clock) {
    val owner = repo.mapCounts().filter { OSM_REF_FORM.matches(it.osmRef) }
      .groupBy { it.osmRef }
      .mapValues { (_, rows) -> rows.sumOf { it.n } to rows.any { it.listed } }
    // The count by linked ref already covers the owner rows of the same ref, so an owner entry only gains listed.
    val byRef = osm.countRequestsByLinkedRef()
    val imported = osm.listedRefs().filter { OSM_REF_FORM.matches(it) }
      .associateWith { ref -> (owner[ref]?.first ?: byRef[ref] ?: 0L) to true }
    val entries = (owner + imported).mapValues { (_, v) ->
      JsonObject(mapOf("n" to JsonPrimitive(v.first), "listed" to JsonPrimitive(v.second)))
    }
    JsonObject(entries).toString()
  }
  routing {
    get("/map/counts.json") {
      call.response.headers.append(HttpHeaders.CacheControl, "public, max-age=3600")
      call.respondText(snapshot.get(), ContentType.Application.Json)
    }
  }
  return snapshot::invalidate
}
