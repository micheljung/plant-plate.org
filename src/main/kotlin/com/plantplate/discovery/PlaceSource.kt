package com.plantplate.discovery

import java.time.Duration

/**
 * A place from OSM. [website] and [email] come from the place's own tags; [street] (`addr:street`
 * and `addr:housenumber`) and [place] (`addr:city`) are shown on lookup results only; [postcode] and [country] (`addr:postcode`, `addr:country`)
 * only feed the mail language recommendation.
 */
data class OsmPlace(
  val osmId: String,
  val name: String?,
  val website: String?,
  val email: String?,
  val street: String? = null,
  val place: String? = null,
  val postcode: String? = null,
  val country: String? = null,
)

/** A discovery failure whose [message] is safe and readable enough to show on the job page. */
class DiscoveryException(message: String) : RuntimeException(message)

/** The Overpass lock was not obtained within the visitor's lock wait (an admin job holds it). */
class OverpassLockBusy : RuntimeException("Overpass lock busy")

/** The global visitor Overpass budget refused the charge; no request was sent. */
class GlobalBudgetExhausted : RuntimeException("global lookup budget exhausted")

interface PlaceSource {
  /** Restaurants, cafés and fast-food places with a website or e-mail tag in [city] (inside [region] if given). */
  suspend fun find(country: Country, city: String, region: String?): List<OsmPlace>

  /**
   * The same kind of places in [city] whose name contains [name] (visitor lookup). Waits at most
   * [lockWait] for the Overpass lock, else throws [OverpassLockBusy] without calling [charge];
   * inside the lock [charge] runs right before the request, and false throws [GlobalBudgetExhausted].
   */
  suspend fun findByName(country: Country, city: String, name: String, lockWait: Duration, charge: () -> Boolean): List<OsmPlace>

  /**
   * The one object [ref] if it is a restaurant, café or fast-food place with a website or e-mail tag
   * in CH or DE, else null (a picked suggestion). Same lock and [charge] contract as [findByName].
   */
  suspend fun findById(ref: OsmRef, lockWait: Duration, charge: () -> Boolean): OsmPlace?
}

/** Wired when no outbound client exists (tests): nothing may call it. */
object DisabledPlaceSource : PlaceSource {
  override suspend fun find(country: Country, city: String, region: String?): List<OsmPlace> =
    throw IllegalStateException("discovery is disabled")

  override suspend fun findByName(country: Country, city: String, name: String, lockWait: Duration, charge: () -> Boolean): List<OsmPlace> =
    throw IllegalStateException("discovery is disabled")

  override suspend fun findById(ref: OsmRef, lockWait: Duration, charge: () -> Boolean): OsmPlace? =
    throw IllegalStateException("discovery is disabled")
}
