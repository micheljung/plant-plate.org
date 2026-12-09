package com.vegangastro.discovery

/**
 * Countries discovery can search. [cityAdminLevel] is the Overpass `admin_level` filter that pins a
 * city name to a municipality: CH municipalities are level 8 (so `Bern` never matches the canton);
 * in DE, city-states are level 4 and kreisfreie Städte level 6. [regionAdminLevel] is the canton or
 * German state of the optional Region input.
 */
enum class Country(val iso: String, val defaultLanguage: String, val cityAdminLevel: String, val regionAdminLevel: String) {
  CH("CH", "de", """["admin_level"="8"]""", """["admin_level"="4"]"""),
  DE("DE", "de", """["admin_level"~"^(4|6|8)$"]""", """["admin_level"="4"]"""),
  ;

  companion object {
    fun fromIso(code: String?): Country? = entries.firstOrNull { it.iso == code }
  }
}
