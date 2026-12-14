package com.plantplate.outreach

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

/** Plan AC12: the canonical address table. */
class VisitorEmailTest {
  private fun valid(raw: String): VisitorAddressCheck.Valid = assertIs<VisitorAddressCheck.Valid>(VisitorEmail.check(raw), raw)

  private fun canonical(raw: String) = valid(raw).canonical

  private fun reason(raw: String?) = assertIs<VisitorAddressCheck.Invalid>(VisitorEmail.check(raw), "$raw").reason

  @Test
  fun gmailDotsTagsAndGooglemailShareOneCanonicalForm() {
    assertEquals("abc@gmail.com", canonical("a.b.c@gmail.com"))
    assertEquals("abc@gmail.com", canonical("abc@googlemail.com"))
    assertEquals("abc@gmail.com", canonical("ABC+x@GoogleMail.com"))
    assertEquals("abc@gmail.com", canonical("abc@gmail.com"))
  }

  @Test
  fun tagIsStrippedBeforeGmailDots() {
    assertEquals("a@gmail.com", canonical("a.+x@gmail.com"))
  }

  @Test
  fun deliveryGoesToTheLowercasedOriginalWithItsTag() {
    val checked = valid("abc+x@googlemail.com")
    assertEquals("abc+x@googlemail.com", checked.deliver)
    assertEquals("abc@gmail.com", checked.canonical)
    assertEquals("abc+news@posteo.de", valid("  ABC+News@Posteo.DE ").deliver)
  }

  @Test
  fun otherDomainsKeepTheirDotsAndLoseOnlyTheTag() {
    assertEquals("a.b@posteo.de", canonical("a.b@posteo.de"))
    assertEquals("a.b@posteo.de", canonical("A.B+shop@posteo.de"))
  }

  @Test
  fun idnDomainIsPunycode() {
    assertEquals("info@xn--zrich-kva.ch", canonical("info@zürich.ch"))
  }

  @Test
  fun junkDomainIsRejectedAfterLowercasing() {
    assertEquals(InvalidAddress.JunkDomain, reason("Upper@Example.org"))
    assertEquals(InvalidAddress.JunkDomain, reason("visitor+x@mail.example.com"))
    assertEquals(InvalidAddress.JunkDomain, assertIs<VisitorAddressCheck.Invalid>(VisitorEmail.check("a@spam.ch", setOf("spam.ch"))).reason)
  }

  @Test
  fun malformedAddressesAreRejected() {
    assertEquals(InvalidAddress.Syntax, reason("a..b@x.ch"))
    assertEquals(InvalidAddress.Syntax, reason("a@x+y.ch"))
    assertEquals(InvalidAddress.Syntax, reason("+x@gmail.com"))
    assertEquals(InvalidAddress.Syntax, reason("a@b@x.ch"))
    assertEquals(InvalidAddress.Syntax, reason("a@x"))
    assertEquals(InvalidAddress.Syntax, reason(".a@x.ch"))
    assertEquals(InvalidAddress.Missing, reason(null))
    assertEquals(InvalidAddress.Missing, reason("  "))
  }

  @Test
  fun nonAsciiLocalPartIsRejected() {
    assertEquals(InvalidAddress.NonAsciiLocalPart, reason("jürg@x.ch"))
  }

  @Test
  fun overLongIsRejected() {
    assertEquals(InvalidAddress.TooLong, reason("a".repeat(250) + "@x.ch"))
  }

  @Test
  fun restaurantAddressesStillRejectPlusTags() {
    assertEquals(AddressCheck.Invalid(InvalidAddress.PlusTag), EmailAddress.normalize("abc+x@restaurant.ch"))
  }

  @Test
  fun toStringPrintsNoAddress() {
    assertFalse("@" in valid("zq9visitor+tag@zq9sentinel.ch").toString())
  }
}
