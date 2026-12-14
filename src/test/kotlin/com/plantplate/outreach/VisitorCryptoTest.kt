package com.plantplate.outreach

import com.plantplate.config.Secret
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VisitorCryptoTest {
  private fun key(fill: Int) = Secret(Base64.getEncoder().encodeToString(ByteArray(32) { (fill + it).toByte() }))

  private val crypto = VisitorCrypto(key(1), key(100))
  private val address = "zq9visitor+tag@zq9sentinel.ch"
  private val aad = "pp-email-v1\nabc"

  @Test
  fun roundTrip() {
    assertEquals(address, crypto.decrypt(crypto.encrypt(address, aad), aad))
    assertEquals("", crypto.decrypt(crypto.encrypt("", aad), aad))
  }

  @Test
  fun blobHoldsNoPlaintextAndStartsWithVersionOne() {
    val blob = crypto.encrypt(address, aad)
    assertFalse("zq9" in blob)
    val bytes = Base64.getDecoder().decode(blob)
    assertEquals(0x01, bytes[0].toInt())
    assertEquals(1 + 12 + address.length + 16, bytes.size)
  }

  @Test
  fun wrongAadFails() {
    val blob = crypto.encrypt(address, aad)
    assertFailsWith<VisitorCryptoException> { crypto.decrypt(blob, "pp-email-v1\nabd") }
    assertFailsWith<VisitorCryptoException> { crypto.decrypt(blob, "pp-confirm-v1\nabc") }
  }

  @Test
  fun tamperedBlobFails() {
    val bytes = Base64.getDecoder().decode(crypto.encrypt(address, aad))
    for (i in listOf(bytes.size - 1, 5, 20)) {
      val tampered = bytes.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }
      assertFailsWith<VisitorCryptoException> { crypto.decrypt(Base64.getEncoder().encodeToString(tampered), aad) }
    }
    val wrongVersion = bytes.copyOf().also { it[0] = 0x02 }
    assertFailsWith<VisitorCryptoException> { crypto.decrypt(Base64.getEncoder().encodeToString(wrongVersion), aad) }
    assertFailsWith<VisitorCryptoException> { crypto.decrypt("not base64!", aad) }
    assertFailsWith<VisitorCryptoException> { crypto.decrypt(Base64.getEncoder().encodeToString(bytes.copyOf(20)), aad) }
  }

  @Test
  fun otherDataKeyFails() {
    val blob = crypto.encrypt(address, aad)
    assertFailsWith<VisitorCryptoException> { VisitorCrypto(key(2), key(100)).decrypt(blob, aad) }
  }

  @Test
  fun noncesDiffer() {
    val blobs = (1..20).map { crypto.encrypt(address, aad) }
    assertEquals(20, blobs.toSet().size)
    assertEquals(20, blobs.map { Base64.getDecoder().decode(it).copyOfRange(1, 13).toList() }.toSet().size)
  }

  @Test
  fun hashesAreStableHexAndKeyDependent() {
    val h = crypto.visitorHash("abc@gmail.com", "info@restaurant.ch")
    assertEquals(h, VisitorCrypto(key(1), key(100)).visitorHash("abc@gmail.com", "info@restaurant.ch"))
    assertTrue(Regex("^[0-9a-f]{64}$").matches(h))
    assertEquals(crypto.rateHash("abc@gmail.com"), crypto.rateHash("abc@gmail.com"))
    val other = VisitorCrypto(key(1), key(101))
    assertNotEquals(h, other.visitorHash("abc@gmail.com", "info@restaurant.ch"))
    assertNotEquals(crypto.rateHash("abc@gmail.com"), other.rateHash("abc@gmail.com"))
    // The data key does not feed the hashes, so rotating it keeps dedupe intact.
    assertEquals(h, VisitorCrypto(key(2), key(100)).visitorHash("abc@gmail.com", "info@restaurant.ch"))
  }

  @Test
  fun visitorAndRateHashesDifferAndDependOnTheRestaurant() {
    assertNotEquals(crypto.rateHash("abc@gmail.com"), crypto.visitorHash("abc@gmail.com", ""))
    assertNotEquals(
      crypto.visitorHash("abc@gmail.com", "a@restaurant.ch"),
      crypto.visitorHash("abc@gmail.com", "b@restaurant.ch"),
    )
    assertNotEquals(crypto.visitorHash("abc@gmail.com", "x"), crypto.visitorHash("abd@gmail.com", "x"))
  }

  @Test
  fun badKeysAreRejectedWithoutEchoingThem() {
    val short = Secret(Base64.getEncoder().encodeToString(ByteArray(16)))
    for ((data, hash) in listOf(short to key(100), key(1) to Secret("zq9-not-base64!"), key(1) to key(1))) {
      val e = assertFailsWith<IllegalArgumentException> { VisitorCrypto(data, hash) }
      assertFalse("zq9" in e.message.orEmpty())
      assertNull(e.cause)
    }
  }

  @Test
  fun toStringAndExceptionsCarryNoField() {
    assertEquals("VisitorCrypto", crypto.toString())
    val e = assertFailsWith<VisitorCryptoException> { crypto.decrypt(crypto.encrypt(address, aad), "x") }
    assertNull(e.message)
    assertNull(e.cause)
    assertEquals(0, e.stackTrace.size)
    assertEquals("VisitorCryptoException", e.toString())
  }
}
