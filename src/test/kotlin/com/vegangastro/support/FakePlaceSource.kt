package com.vegangastro.support

import com.vegangastro.discovery.Country
import com.vegangastro.discovery.GlobalBudgetExhausted
import com.vegangastro.discovery.OsmPlace
import com.vegangastro.discovery.OverpassLockBusy
import com.vegangastro.discovery.PlaceSource
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * In-memory [PlaceSource]. Each [find] or [findByName] consumes the next scripted step; with an empty
 * script it returns [places]. A step may suspend or throw. [findByName] behaves like the real source
 * around the lock and budget: with [lockHeld] it throws [OverpassLockBusy] without calling `charge`;
 * otherwise it calls `charge` and throws [GlobalBudgetExhausted] on false. [searches] records only
 * the searches that would have reached Overpass; [findByNameCalls] counts every call.
 */
class FakePlaceSource : PlaceSource {
  data class Search(val country: Country, val city: String, val region: String?, val name: String? = null)

  val searches = CopyOnWriteArrayList<Search>()
  val findByNameCalls = AtomicInteger()

  @Volatile var places: List<OsmPlace> = emptyList()

  @Volatile var lockHeld: Boolean = false

  private val script = ConcurrentLinkedQueue<suspend (Search) -> List<OsmPlace>>()

  fun then(step: suspend (Search) -> List<OsmPlace>): FakePlaceSource = apply { script += step }

  override suspend fun find(country: Country, city: String, region: String?): List<OsmPlace> {
    val search = Search(country, city, region)
    searches += search
    return script.poll()?.invoke(search) ?: places
  }

  override suspend fun findByName(country: Country, city: String, name: String, lockWait: Duration, charge: () -> Boolean): List<OsmPlace> {
    findByNameCalls.incrementAndGet()
    if (lockHeld) throw OverpassLockBusy()
    if (!charge()) throw GlobalBudgetExhausted()
    val search = Search(country, city, null, name)
    searches += search
    return script.poll()?.invoke(search) ?: places
  }
}
