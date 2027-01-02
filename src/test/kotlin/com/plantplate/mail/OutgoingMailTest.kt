package com.plantplate.mail

import kotlin.test.Test
import kotlin.test.assertFalse

class OutgoingMailTest {
  @Test
  fun toStringPrintsNoAddressOrToken() {
    val mail = OutgoingMail(
      "zq9info@restaurant.ch", "Subject", "Text", "<p>Text</p>", replyTo = "zq9visitor+tag@zq9sentinel.ch",
      listUnsubscribe = "https://plant-plate.test/optout/Zq9TokenZq9TokenZq9Tok",
    )
    val printed = mail.toString() + OutgoingMail("zq9info@restaurant.ch", "S", "T", "H").toString()
    for (needle in listOf("zq9info", "restaurant.ch", "zq9visitor", "zq9sentinel", "@", "Zq9Token", "optout")) {
      assertFalse(needle in printed, "toString contains $needle: $printed")
    }
  }
}
