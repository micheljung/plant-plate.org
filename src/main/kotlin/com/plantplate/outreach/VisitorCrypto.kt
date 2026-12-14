package com.plantplate.outreach

import com.plantplate.config.AppConfig
import com.plantplate.config.Secret
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * A failed decrypt (wrong key, wrong AAD, tampered or malformed blob). It carries no message, no
 * cause and no stack-trace details that could hold a ciphertext or an address.
 */
class VisitorCryptoException : Exception(null, null, false, false) {
  override fun toString(): String = "VisitorCryptoException"
}

/**
 * Visitor data at rest (plan D3a), JDK crypto only. [dataKey] encrypts with AES-256-GCM (12-byte
 * random nonce, 128-bit tag); a blob is base64 of version `0x01`, nonce and ciphertext with tag, and
 * the version byte is authenticated with the caller's AAD, which binds a blob to its row and use.
 * [hashKey] keys HMAC-SHA256 with a distinct domain prefix per hash, so `visitor_hash` and
 * `rate_hash` never coincide and rotating [dataKey] leaves the hashes intact.
 * Both keys are base64 of exactly 32 bytes and must differ. [toString] prints no field.
 */
class VisitorCrypto(dataKey: Secret, hashKey: Secret) {
  private val aesKey = SecretKeySpec(decodeKey(dataKey), "AES")
  private val macKey = SecretKeySpec(decodeKey(hashKey), MAC)

  init {
    require(!aesKey.encoded.contentEquals(macKey.encoded)) { "visitor data and hash keys must differ" }
  }

  fun encrypt(plain: String, aad: String): String {
    val nonce = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(TAG_BITS, nonce))
    cipher.updateAAD(byteArrayOf(VERSION) + aad.toByteArray(Charsets.UTF_8))
    val sealed = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
    return Base64.getEncoder().encodeToString(byteArrayOf(VERSION) + nonce + sealed)
  }

  /** Throws [VisitorCryptoException] on any failure; never returns a partial or unauthenticated value. */
  fun decrypt(blob: String, aad: String): String {
    try {
      val bytes = Base64.getDecoder().decode(blob)
      if (bytes.size < 1 + NONCE_BYTES + TAG_BITS / 8 || bytes[0] != VERSION) throw VisitorCryptoException()
      val cipher = Cipher.getInstance(TRANSFORMATION)
      cipher.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(TAG_BITS, bytes, 1, NONCE_BYTES))
      cipher.updateAAD(byteArrayOf(VERSION) + aad.toByteArray(Charsets.UTF_8))
      val plain = cipher.doFinal(bytes, 1 + NONCE_BYTES, bytes.size - 1 - NONCE_BYTES)
      return String(plain, Charsets.UTF_8)
    } catch (e: IllegalArgumentException) {
      throw VisitorCryptoException()
    } catch (e: GeneralSecurityException) {
      throw VisitorCryptoException()
    }
  }

  /** Dedupe and count key of one visitor and one restaurant: [canonical] from [VisitorEmail]. */
  fun visitorHash(canonical: String, restaurantAddress: String): String =
    hmac("pp-visitor-v1\n$canonical\n$restaurantAddress")

  /** Per-address limit on unconfirmed requests: [canonical] from [VisitorEmail]. */
  fun rateHash(canonical: String): String = hmac("pp-rate-v1\n$canonical")

  private fun hmac(input: String): String {
    val mac = Mac.getInstance(MAC)
    mac.init(macKey)
    return mac.doFinal(input.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
  }

  override fun toString(): String = "VisitorCrypto"

  private companion object {
    const val TRANSFORMATION = "AES/GCM/NoPadding"
    const val MAC = "HmacSHA256"
    const val VERSION: Byte = 0x01
    const val NONCE_BYTES = 12
    const val TAG_BITS = 128
    const val KEY_BYTES = 32
    val random = SecureRandom()

    fun decodeKey(key: Secret): ByteArray {
      val bytes = try {
        Base64.getDecoder().decode(key.value.trim())
      } catch (e: IllegalArgumentException) {
        throw IllegalArgumentException("visitor key is not valid base64")
      }
      require(bytes.size == KEY_BYTES) { "visitor key must be $KEY_BYTES bytes" }
      return bytes
    }
  }
}

/** The visitor crypto of [AppConfig]; null unless both keys are set (`fromEnv` has checked their format). */
fun AppConfig.visitorCrypto(): VisitorCrypto? {
  val data = visitorDataKey ?: return null
  val hash = visitorHashKey ?: return null
  return VisitorCrypto(data, hash)
}
