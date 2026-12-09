package com.vegangastro.discovery

/** A place from OSM. [website] and [email] come from the place's own tags. */
data class OsmPlace(val osmId: String, val name: String?, val website: String?, val email: String?)

/** A discovery failure whose [message] is safe and readable enough to show on the job page. */
class DiscoveryException(message: String) : RuntimeException(message)

interface PlaceSource {
  /** Restaurants, cafés and fast-food places with a website or e-mail tag in [city] (inside [region] if given). */
  suspend fun find(country: Country, city: String, region: String?): List<OsmPlace>
}

/** Wired when admin (OIDC) is not configured: discovery is off and nothing may call it. */
object DisabledPlaceSource : PlaceSource {
  override suspend fun find(country: Country, city: String, region: String?): List<OsmPlace> =
    throw IllegalStateException("discovery is disabled")
}
