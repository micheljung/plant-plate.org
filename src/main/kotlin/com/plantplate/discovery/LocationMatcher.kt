package com.plantplate.discovery

import java.text.Normalizer

/** How well an address's page context fits the picked place. */
enum class Tier { NONE, CITY, STREET }

/**
 * Chooses the address of a scraped website for a picked place, in this order (the OSM tag, rule (d),
 * is [NameLookup]'s and comes before):
 * - (a) exactly one distinct own address, the scrape [complete][ScrapeResult.complete], and no foreign
 *   address in a higher [Tier] than it: that address;
 * - (b) the highest non-empty tier over own and foreign addresses holds exactly one address and it is
 *   own: that address (a foreign address there makes the result ambiguous);
 * - (c) the first own generic address by [GENERIC];
 * - else null (never guess).
 *
 * Contexts follow the [AddressHit] convention (left of [AddressHit.at] / right of it). Pure; logs nothing.
 */
object LocationMatcher {
  /** Rule (c), in priority order (local parts). */
  val GENERIC = listOf("info", "kontakt", "contact", "hello", "hallo", "mail", "office", "post")

  fun choose(hits: List<AddressHit>, complete: Boolean, place: OsmPlace, website: String): String? {
    val byAddress = hits.groupBy { it.address }
    val own = byAddress.keys.filter { NameLookup.ownDomain(it, website) }
    val pick = Pick.of(place)
    val tiers = byAddress.mapValues { (address, its) -> tier(address, its, pick) }

    if (complete && own.size == 1) {
      val only = own.single()
      val tier = tiers.getValue(only)
      if (tiers.none { (address, t) -> address != only && t > tier }) return only
    }
    val best = tiers.values.maxOrNull()
    if (best != null && best > Tier.NONE) {
      val top = tiers.filterValues { it == best }.keys
      if (top.size == 1 && top.single() in own) return top.single()
    }
    return GENERIC.firstNotNullOfOrNull { generic -> own.firstOrNull { it.substringBefore('@').lowercase() == generic } }
  }

  /** The tier of [address] for [place]: the max over its contexts in [hits], plus the local-part signal. */
  internal fun tierOf(address: String, hits: List<AddressHit>, place: OsmPlace): Tier =
    tier(address, hits.filter { it.address == address }, Pick.of(place))

  /** The postcode tokens of [text] read as one right side (`at = 0`), for [place]'s street exclusion. */
  internal fun postcodeTokens(text: String, place: OsmPlace): List<String> {
    val tokens = tokens(text)
    val pick = Pick.of(place)
    return tokens.indices.filter { isPostcode(tokens, it, pick) }.map { tokens[it].a }
  }

  private fun tier(address: String, hits: List<AddressHit>, pick: Pick): Tier {
    val fromContexts = hits.maxOfOrNull { contextTier(it, pick) } ?: Tier.NONE
    val local = tokens(address.substringBefore('@'))
    val city = pick.city
    val localIsCity = city != null && local.size == city.size && (matches(local, 0, city, Tok::a) || matches(local, 0, city, Tok::b))
    return if (localIsCity && fromContexts < Tier.CITY) Tier.CITY else fromContexts
  }

  private fun contextTier(hit: AddressHit, pick: Pick): Tier {
    val at = hit.at.coerceIn(0, hit.context.length)
    val left = tokens(hit.context.substring(0, at))
    val right = tokens(hit.context.substring(at))

    // Postcode vetoes: the nearest token on each side that has one must pass for the pick.
    val nearestLeft = left.indices.lastOrNull { isPostcode(left, it, pick) }
    val nearestRight = right.indices.firstOrNull { isPostcode(right, it, pick) }
    if (nearestLeft != null && !passes(left, nearestLeft, pick)) return Tier.NONE
    if (nearestRight != null && !passes(right, nearestRight, pick)) return Tier.NONE

    val sides = listOf(left, right)
    val hasCity = sides.any { side ->
      (pick.city != null && occurrences(side, pick.city).isNotEmpty()) ||
        (pick.postcode != null && side.indices.any { isPostcode(side, it, pick) && side[it].a == pick.postcode })
    }
    val name = pick.streetName
    if (name != null) {
      // Each occurrence of the street name with the number token that follows it, if any.
      val carried = sides.flatMap { side ->
        occurrences(side, name).map { end -> side.getOrNull(end)?.a?.takeIf { it.firstOrNull()?.isDigit() == true } }
      }
      if (carried.isNotEmpty()) {
        val number = pick.number
        val clauseI = number != null && sides.any { side -> occurrences(side, name + number).isNotEmpty() }
        val houseNumberVeto = number != null && carried.any { it != null && it != number.first().a }
        val clauseII = hasCity && (number == null || carried.any { it == null }) && !houseNumberVeto
        if (clauseI || clauseII) return Tier.STREET
      }
    }
    return if (hasCity) Tier.CITY else Tier.NONE
  }

  /** A token passes when it is the pick's postcode or the pick's city stands right before or after it. */
  private fun passes(side: List<Tok>, i: Int, pick: Pick): Boolean {
    if (pick.postcode != null && side[i].a == pick.postcode) return true
    val city = pick.city ?: return false
    val before = i - city.size
    return (before >= 0 && (matches(side, before, city, Tok::a) || matches(side, before, city, Tok::b))) ||
      matches(side, i + 1, city, Tok::a) || matches(side, i + 1, city, Tok::b)
  }

  /**
   * CH `[1-9]\d{3}` or DE `\d{5}`, followed on the same side by a word starting with a letter, and not
   * the token right after an occurrence of the pick's street name (a house number).
   */
  private fun isPostcode(side: List<Tok>, i: Int, pick: Pick): Boolean {
    if (!POSTCODE.matches(side[i].a)) return false
    val next = side.getOrNull(i + 1) ?: return false
    if (next.a.firstOrNull()?.isLetter() != true) return false
    val name = pick.streetName ?: return true
    val start = i - name.size
    return !(start >= 0 && (matches(side, start, name, Tok::a) || matches(side, start, name, Tok::b)))
  }

  /** End indices (exclusive) of every whole-word occurrence of [phrase] in [side], in fold A or fold B. */
  private fun occurrences(side: List<Tok>, phrase: List<Tok>): List<Int> =
    (0..side.size - phrase.size).filter { matches(side, it, phrase, Tok::a) || matches(side, it, phrase, Tok::b) }
      .map { it + phrase.size }

  private fun matches(side: List<Tok>, start: Int, phrase: List<Tok>, fold: (Tok) -> String): Boolean {
    if (phrase.isEmpty() || start < 0 || start + phrase.size > side.size) return false
    return phrase.indices.all { fold(side[start + it]) == fold(phrase[it]) }
  }

  /** One normalised word in fold A (`ü→ue, ö→oe, ä→ae`, then diacritics stripped) and fold B (stripped only). */
  private data class Tok(val a: String, val b: String)

  /**
   * Lowercase, `ß→ss`, `str.` at a word end → `strasse` (also as a suffix), then every run of
   * characters that are neither letters nor digits is a word boundary.
   */
  private fun tokens(text: String): List<Tok> {
    val lowered = Normalizer.normalize(text, Normalizer.Form.NFC).lowercase().replace("ß", "ss")
    return STR_ABBREVIATION.replace(lowered, "strasse").split(BOUNDARY).filter { it.isNotEmpty() }.map { word ->
      Tok(strip(word.replace("ü", "ue").replace("ö", "oe").replace("ä", "ae")), strip(word))
    }
  }

  private fun strip(word: String): String = MARKS.replace(Normalizer.normalize(word, Normalizer.Form.NFD), "")

  /** The pick's fields, normalised: city words, street name words, house number words, postcode. */
  private class Pick(val city: List<Tok>?, val streetName: List<Tok>?, val number: List<Tok>?, val postcode: String?) {
    companion object {
      fun of(place: OsmPlace): Pick {
        val words = place.street?.let { Normalizer.normalize(it, Normalizer.Form.NFC).trim().split(WHITESPACE) }.orEmpty()
        val numbered = words.size > 1 && words.last().first().isDigit()
        val name = tokens((if (numbered) words.dropLast(1) else words).joinToString(" ")).ifEmpty { null }
        val number = if (numbered) tokens(words.last()).ifEmpty { null } else null
        return Pick(
          city = place.place?.let(::tokens)?.ifEmpty { null },
          streetName = name,
          number = number.takeIf { name != null },
          postcode = place.postcode?.trim()?.ifEmpty { null },
        )
      }
    }
  }

  private val POSTCODE = Regex("""[1-9]\d{3}|\d{5}""")
  private val STR_ABBREVIATION = Regex("""str\.(?![\p{L}\p{N}])""")
  private val BOUNDARY = Regex("""[^\p{L}\p{N}\p{M}]+""")
  private val MARKS = Regex("""\p{M}+""")
  private val WHITESPACE = Regex("""\s+""")
}
