package com.vegangastro.discovery

import java.text.Normalizer
import java.util.Locale

private val combiningMarks = Regex("""\p{M}+""")

/** Curly apostrophes become `'`, en and em dashes `-`: what a phone keyboard types versus what OSM stores. */
internal fun mapPunctuation(s: String): String =
  s.replace('’', '\'').replace('‘', '\'').replace('ʼ', '\'').replace('–', '-').replace('—', '-')

/**
 * The one comparison form of a restaurant name, used both to build the Overpass regex
 * ([overpassNameRegex]) and to filter its answer in Kotlin, so the two stages agree on what a query
 * means: curly punctuation mapped, accents stripped (NFD without combining marks), `ß` as `ss`,
 * lower case. Transliterations (`ae` for `ä`) are not folded.
 */
fun foldName(s: String): String {
  val decomposed = Normalizer.normalize(mapPunctuation(s), Normalizer.Form.NFD).replace(combiningMarks, "")
  return decomposed.lowercase(Locale.ROOT).replace("ß", "ss")
}

/** The accented DE/FR/IT variants (both cases) that [foldName] reduces to each base letter. */
private val foldVariants: Map<Char, String> = mapOf(
  'a' to "àáâãäåÀÁÂÃÄÅ",
  'e' to "éèêëÉÈÊË",
  'i' to "ìíîïÌÍÎÏ",
  'o' to "òóôõöÒÓÔÕÖ",
  'u' to "ùúûüÙÚÛÜ",
  'c' to "çÇ",
  'n' to "ñÑ",
  'y' to "ýÿÝŸ",
)

/**
 * A POSIX ERE (Overpass `~` with `,i`) matching OSM names that contain [name]. Overpass compiles it
 * with glibc, where a backslash before an ordinary character can be special, so no backslash is ever
 * emitted: `. ( ) +` become bracket expressions. `,i` folds ASCII case only and the server may run in
 * a byte locale, so each foldable letter becomes a literal alternation of its accented variants in
 * both cases, `ss` becomes `(ss|ß)`, `'` becomes `('|’)`, and other non-ASCII letters list both cases.
 * Throws [IllegalArgumentException] unless [name] passes [RestaurantName].
 */
fun overpassNameRegex(name: String): String {
  val folded = foldName(requireNotNull(RestaurantName.normalize(name)) { "invalid name" })
  return buildString {
    var i = 0
    while (i < folded.length) {
      val c = folded[i]
      if (c == 's' && folded.getOrNull(i + 1) == 's') {
        append("(ss|ß)")
        i += 2
        continue
      }
      when {
        c == '.' || c == '(' || c == ')' || c == '+' -> append('[').append(c).append(']')
        c == '\'' -> append("('|’)")
        c in foldVariants -> append('(').append(c).append(foldVariants.getValue(c).toList().joinToString("") { "|$it" }).append(')')
        c.code >= 0x80 && c.uppercaseChar() != c -> append('(').append(c).append('|').append(c.uppercaseChar()).append(')')
        else -> append(c)
      }
      i++
    }
  }
}
