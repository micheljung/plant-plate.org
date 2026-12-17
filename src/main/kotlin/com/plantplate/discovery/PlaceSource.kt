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
  val lat: Double? = null,
  val lon: Double? = null,
)

/**
 * One place of the OSM import: [osmId] (`node/1`), tag values as read (not yet sanitised) and [label],
 * the `diet:vegan` value `yes` or `only`. No e-mail is ever read for the import.
 */
data class TaggedPlace(val osmId: String, val name: String?, val city: String?, val website: String?, val label: String) {
  override fun toString(): String = "TaggedPlace"
}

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
   * The one object [ref] if it is a restaurant, café or fast-food place with a website or e-mail tag
   * in CH or DE, else null (a picked suggestion). Waits at most [lockWait] for the Overpass lock, else
   * throws [OverpassLockBusy] without calling [charge]; inside the lock [charge] runs right before the
   * request, and false throws [GlobalBudgetExhausted].
   */
  suspend fun findById(ref: OsmRef, lockWait: Duration, charge: () -> Boolean): OsmPlace?

  /**
   * The one object [ref] if it is a restaurant, café or fast-food place in CH or DE, with or without any
   * contact tag (the pick details); [OsmPlace.lat] and [OsmPlace.lon] hold its point or centre. Same
   * [lockWait] and [charge] semantics as [findById].
   */
  suspend fun findDetails(ref: OsmRef, lockWait: Duration, charge: () -> Boolean): OsmPlace?

  /**
   * Every restaurant, café and fast-food place of [country] tagged `diet:vegan` `yes` or `only` (the OSM
   * import). Takes the shared Overpass lock for the one request, charges no visitor budget.
   */
  suspend fun findTagged(country: Country): List<TaggedPlace>
}

/** Wired when no outbound client exists (tests): nothing may call it. */
object DisabledPlaceSource : PlaceSource {
  override suspend fun find(country: Country, city: String, region: String?): List<OsmPlace> =
    throw IllegalStateException("discovery is disabled")

  override suspend fun findById(ref: OsmRef, lockWait: Duration, charge: () -> Boolean): OsmPlace? =
    throw IllegalStateException("discovery is disabled")

  override suspend fun findDetails(ref: OsmRef, lockWait: Duration, charge: () -> Boolean): OsmPlace? =
    throw IllegalStateException("discovery is disabled")

  override suspend fun findTagged(country: Country): List<TaggedPlace> =
    throw IllegalStateException("discovery is disabled")
}
