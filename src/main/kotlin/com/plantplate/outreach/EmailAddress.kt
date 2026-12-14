package com.plantplate.outreach

import jakarta.mail.internet.AddressException
import jakarta.mail.internet.InternetAddress
import java.net.IDN
import java.util.Locale

sealed interface AddressCheck {
  /** [address] is the normalised form: lowercase, IDN domain in punycode. */
  data class Valid(val address: String) : AddressCheck

  data class Invalid(val reason: InvalidAddress) : AddressCheck
}

enum class InvalidAddress { Missing, TooLong, Syntax, PlusTag, NonAsciiLocalPart, JunkDomain }

/** Address normalisation and validation for submissions (plan Step 5, D4). */
object EmailAddress {
  private const val MAX_LENGTH = 254

  /** Reserved names (RFC 2606, RFC 6761) that never reach a restaurant; subdomains match too. */
  val defaultJunkDomains: Set<String> =
    setOf("example.com", "example.org", "example.net", "example", "test", "invalid", "localhost")

  /** RFC 5322 dot-atom characters, without `+` (rejected separately as a plus tag). */
  private val dotAtom = Regex("""^[A-Za-z0-9!#$%&'*/=?^_`{|}~-]+(\.[A-Za-z0-9!#$%&'*/=?^_`{|}~-]+)*$""")

  /** [dotAtom] with `+`, for visitor addresses ([VisitorEmail]). */
  private val dotAtomWithPlus = Regex("""^[A-Za-z0-9!#$%&'*/=?^_`{|}~+-]+(\.[A-Za-z0-9!#$%&'*/=?^_`{|}~+-]+)*$""")

  fun normalize(raw: String?, extraJunkDomains: Set<String> = emptySet()): AddressCheck =
    check(raw, extraJunkDomains, allowPlusTag = false)

  /** [normalize] with the same syntax, IDN and junk rules; [allowPlusTag] only for visitor addresses. */
  internal fun check(raw: String?, extraJunkDomains: Set<String>, allowPlusTag: Boolean): AddressCheck {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return AddressCheck.Invalid(InvalidAddress.Missing)
    if (trimmed.length > MAX_LENGTH) return AddressCheck.Invalid(InvalidAddress.TooLong)
    if (trimmed.count { it == '@' } != 1) return AddressCheck.Invalid(InvalidAddress.Syntax)
    val local = trimmed.substringBefore('@')
    val rawDomain = trimmed.substringAfter('@')
    if (local.isEmpty() || rawDomain.isEmpty()) return AddressCheck.Invalid(InvalidAddress.Syntax)
    if (local.any { it.code > 0x7f }) return AddressCheck.Invalid(InvalidAddress.NonAsciiLocalPart)
    if (!allowPlusTag && '+' in local) return AddressCheck.Invalid(InvalidAddress.PlusTag)
    val syntax = if (allowPlusTag) dotAtomWithPlus else dotAtom
    if (!syntax.matches(local)) return AddressCheck.Invalid(InvalidAddress.Syntax)

    val domain = try {
      IDN.toASCII(rawDomain.lowercase(Locale.ROOT), IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT)
    } catch (e: IllegalArgumentException) {
      return AddressCheck.Invalid(InvalidAddress.Syntax)
    }
    if ('.' !in domain || domain.startsWith('.') || domain.endsWith('.') || ".." in domain) {
      return AddressCheck.Invalid(InvalidAddress.Syntax)
    }
    val address = "${local.lowercase(Locale.ROOT)}@$domain"
    if (address.length > MAX_LENGTH) return AddressCheck.Invalid(InvalidAddress.TooLong)
    val parsed = try {
      InternetAddress(address, true).also { it.validate() }
    } catch (e: AddressException) {
      return AddressCheck.Invalid(InvalidAddress.Syntax)
    }
    if (parsed.address != address) return AddressCheck.Invalid(InvalidAddress.Syntax)

    val junk = defaultJunkDomains + extraJunkDomains
    if (junk.any { domain == it || domain.endsWith(".$it") }) return AddressCheck.Invalid(InvalidAddress.JunkDomain)
    return AddressCheck.Valid(address)
  }
}
