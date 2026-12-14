package com.plantplate.outreach

sealed interface VisitorAddressCheck {
  /**
   * [deliver] is the address mail goes to: the lowercased original, plus tag kept, IDN domain in
   * punycode. [canonical] is the form for the duplicate check, `rate_hash` and `visitor_hash`.
   * [toString] prints neither: both are visitor addresses and are never logged.
   */
  class Valid(val deliver: String, val canonical: String) : VisitorAddressCheck {
    override fun equals(other: Any?): Boolean =
      other is Valid && other.deliver == deliver && other.canonical == canonical

    override fun hashCode(): Int = 31 * deliver.hashCode() + canonical.hashCode()

    override fun toString(): String = "Valid"
  }

  data class Invalid(val reason: InvalidAddress) : VisitorAddressCheck
}

/**
 * A visitor's own e-mail address (plan Section 1, user decision 3). Same syntax, IDN and junk rules
 * as [EmailAddress], except that plus tags are accepted (restaurant addresses keep rejecting them).
 */
object VisitorEmail {
  private val gmailDomains = setOf("gmail.com", "googlemail.com")

  /**
   * Pure. The canonical form strips the `+tag` from the local part; for `gmail.com` and
   * `googlemail.com` it also strips the dots of the local part and maps the domain to `gmail.com`.
   * Other domains keep their dots. A local part that is empty after stripping is rejected.
   */
  fun check(raw: String?, extraJunkDomains: Set<String> = emptySet()): VisitorAddressCheck =
    when (val checked = EmailAddress.check(raw, extraJunkDomains, allowPlusTag = true)) {
      is AddressCheck.Invalid -> VisitorAddressCheck.Invalid(checked.reason)
      is AddressCheck.Valid -> {
        val deliver = checked.address
        val domain = deliver.substringAfterLast('@')
        var local = deliver.substringBeforeLast('@').substringBefore('+')
        val canonicalDomain = if (domain in gmailDomains) {
          local = local.replace(".", "")
          "gmail.com"
        } else {
          domain
        }
        if (local.isEmpty()) {
          VisitorAddressCheck.Invalid(InvalidAddress.Syntax)
        } else {
          VisitorAddressCheck.Valid(deliver, "$local@$canonicalDomain")
        }
      }
    }
}
