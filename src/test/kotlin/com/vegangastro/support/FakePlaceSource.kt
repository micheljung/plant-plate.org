package com.vegangastro.support

import com.vegangastro.discovery.Country
import com.vegangastro.discovery.OsmPlace
import com.vegangastro.discovery.PlaceSource
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

/**
 * In-memory [PlaceSource]. Each [find] consumes the next scripted step; with an empty script it
 * returns [places]. A step may suspend or throw.
 */
class FakePlaceSource : PlaceSource {
  data class Search(val country: Country, val city: String, val region: String?)

  val searches = CopyOnWriteArrayList<Search>()

  @Volatile var places: List<OsmPlace> = emptyList()

  private val script = ConcurrentLinkedQueue<suspend (Search) -> List<OsmPlace>>()

  fun then(step: suspend (Search) -> List<OsmPlace>): FakePlaceSource = apply { script += step }

  override suspend fun find(country: Country, city: String, region: String?): List<OsmPlace> {
    val search = Search(country, city, region)
    searches += search
    return script.poll()?.invoke(search) ?: places
  }
}
