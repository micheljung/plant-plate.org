package com.plantplate.mail

import kotlin.test.Test
import kotlin.test.assertFalse

class OutgoingMailTest {
  @Test
  fun toStringPrintsNoAddress() {
    val mail = OutgoingMail("zq9info@restaurant.ch", "Subject", "Text", "<p>Text</p>", replyTo = "zq9visitor+tag@zq9sentinel.ch")
    val printed = mail.toString() + OutgoingMail("zq9info@restaurant.ch", "S", "T", "H").toString()
    for (needle in listOf("zq9info", "restaurant.ch", "zq9visitor", "zq9sentinel", "@")) {
      assertFalse(needle in printed, "toString contains $needle: $printed")
    }
  }
}
