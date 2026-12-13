package com.plantplate.support

import com.plantplate.discovery.Country
import com.plantplate.discovery.GlobalBudgetExhausted
import com.plantplate.discovery.OsmPlace
import com.plantplate.discovery.OsmRef
import com.plantplate.discovery.OverpassLockBusy
import com.plantplate.discovery.PlaceSource
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * In-memory [PlaceSource]. Each [find] (admin discovery) consumes the next scripted step; with an empty
 * script it returns [places]. A step may suspend or throw. [find] records its searches in [searches].
 * [findById] behaves like the real source around the lock and budget: with [lockHeld] it throws
 * [OverpassLockBusy] without calling `charge`; otherwise it calls `charge` and throws
 * [GlobalBudgetExhausted] on false. It answers from [byId] (null when absent), or runs
 * [byIdBehaviour] if set (may suspend or throw); [findByIdCalls] counts every call.
 */
class FakePlaceSource : PlaceSource {
  data class Search(val country: Country, val city: String, val region: String?)

  val searches = CopyOnWriteArrayList<Search>()

  @Volatile var places: List<OsmPlace> = emptyList()

  @Volatile var lockHeld: Boolean = false

  val findByIdCalls = AtomicInteger()
  val byId = java.util.concurrent.ConcurrentHashMap<OsmRef, OsmPlace>()

  @Volatile var byIdBehaviour: (suspend (OsmRef) -> OsmPlace?)? = null

  private val script = ConcurrentLinkedQueue<suspend (Search) -> List<OsmPlace>>()

  fun then(step: suspend (Search) -> List<OsmPlace>): FakePlaceSource = apply { script += step }

  override suspend fun find(country: Country, city: String, region: String?): List<OsmPlace> {
    val search = Search(country, city, region)
    searches += search
    return script.poll()?.invoke(search) ?: places
  }

  override suspend fun findById(ref: OsmRef, lockWait: Duration, charge: () -> Boolean): OsmPlace? {
    findByIdCalls.incrementAndGet()
    if (lockHeld) throw OverpassLockBusy()
    if (!charge()) throw GlobalBudgetExhausted()
    return byIdBehaviour?.invoke(ref) ?: byId[ref]
  }
}
