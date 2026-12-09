package com.vegangastro.outreach

import kotlin.test.Test
import kotlin.test.assertEquals

class EmailAddressTest {
  private fun valid(address: String) = AddressCheck.Valid(address)
  private fun invalid(reason: InvalidAddress) = AddressCheck.Invalid(reason)

  @Test
  fun trimsAndLowercases() {
    assertEquals(valid("info@restaurant.ch"), EmailAddress.normalize(" Info@Restaurant.CH "))
  }

  @Test
  fun idnDomainIsStoredAsPunycode() {
    assertEquals(valid("info@xn--caf-zrich-d4a5s.ch"), EmailAddress.normalize("info@Café-Zürich.CH"))
  }

  @Test
  fun plusTagIsRejected() {
    assertEquals(invalid(InvalidAddress.PlusTag), EmailAddress.normalize("info+promo@restaurant.ch"))
  }

  @Test
  fun nonAsciiLocalPartIsRejected() {
    assertEquals(invalid(InvalidAddress.NonAsciiLocalPart), EmailAddress.normalize("jösé@r.ch"))
  }

  @Test
  fun missingOrBlankIsRejected() {
    assertEquals(invalid(InvalidAddress.Missing), EmailAddress.normalize(null))
    assertEquals(invalid(InvalidAddress.Missing), EmailAddress.normalize(""))
    assertEquals(invalid(InvalidAddress.Missing), EmailAddress.normalize("   "))
  }

  @Test
  fun malformedAddressesAreRejected() {
    for (raw in listOf(
      "a@", "@b.ch", "a b@c.de", "a@@b.ch", "a@b@c.ch", "plain", "a@localhostonly", "a@b..ch", "a@.b.ch",
      "a@b.ch.", ".a@b.ch", "a.@b.ch", "a..b@c.ch", "\"a b\"@c.de", "<a@b.ch>", "a@b_c.ch", "a@-b.ch", "a@b c.ch",
      "a@b.ch\r\nBcc: x@y.ch",
    )) {
      assertEquals(invalid(InvalidAddress.Syntax), EmailAddress.normalize(raw), raw)
    }
  }

  @Test
  fun overLongIsRejected() {
    val local = "a".repeat(64)
    val domain = (1..4).joinToString(".") { "b".repeat(60) } + ".ch" // 247 chars
    assertEquals(invalid(InvalidAddress.TooLong), EmailAddress.normalize("$local@$domain"))
    assertEquals(invalid(InvalidAddress.TooLong), EmailAddress.normalize("a".repeat(250) + "@b.ch"))
  }

  @Test
  fun junkDomainsAreRejectedIncludingSubdomainsAndExtras() {
    for (raw in listOf("info@example.com", "info@EXAMPLE.org", "info@mail.example.net", "a@foo.test", "a@x.invalid")) {
      assertEquals(invalid(InvalidAddress.JunkDomain), EmailAddress.normalize(raw), raw)
    }
    assertEquals(invalid(InvalidAddress.JunkDomain), EmailAddress.normalize("a@mailinator.com", setOf("mailinator.com")))
    assertEquals(valid("a@mailinator.com"), EmailAddress.normalize("a@mailinator.com"))
    assertEquals(valid("a@notexample.com"), EmailAddress.normalize("a@notexample.com"))
  }
}
