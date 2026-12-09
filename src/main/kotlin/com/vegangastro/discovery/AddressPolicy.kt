package com.vegangastro.discovery

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Which addresses outbound discovery requests may connect to: an allow-list, deny by default.
 * IPv4 is allowed outside the special-purpose ranges below; IPv6 only as global unicast `2000::/3`,
 * minus `2001::/23` (IETF special, includes Teredo `2001::/32`, whose client IPv4 is obfuscated) and
 * the documentation range. IPv4 embedded in IPv4-mapped, NAT64 `64:ff9b::/96` and 6to4 `2002::/16`
 * addresses is unwrapped and must pass the IPv4 rule.
 */
object AddressPolicy {
  private class Cidr(val network: Int, val prefix: Int) {
    fun contains(address: Int): Boolean = prefix == 0 || (address xor network) ushr (32 - prefix) == 0
  }

  private val blockedV4 = listOf(
    "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16", "172.16.0.0/12",
    "192.0.0.0/24", "192.0.2.0/24", "192.168.0.0/16", "198.18.0.0/15", "198.51.100.0/24",
    "203.0.113.0/24", "224.0.0.0/4", "240.0.0.0/4",
  ).map { cidr ->
    val (ip, prefix) = cidr.split('/')
    Cidr(toInt(ip.split('.').map { it.toInt().toByte() }.toByteArray(), 0), prefix.toInt())
  }

  fun isAllowed(address: InetAddress): Boolean = when (address) {
    is Inet4Address -> isAllowedV4(address.address, 0)
    is Inet6Address -> isAllowedV6(address.address)
    else -> false
  }

  private fun isAllowedV4(bytes: ByteArray, offset: Int): Boolean {
    val value = toInt(bytes, offset)
    return blockedV4.none { it.contains(value) }
  }

  private fun isAllowedV6(b: ByteArray): Boolean {
    fun u(i: Int) = b[i].toInt() and 0xff
    val zeroPrefix = (0 until 10).all { u(it) == 0 }
    // ::ffff:0:0/96, IPv4-mapped (Java usually turns these into Inet4Address already).
    if (zeroPrefix && u(10) == 0xff && u(11) == 0xff) return isAllowedV4(b, 12)
    // 64:ff9b::/96, NAT64: outside 2000::/3, but v6-only hosts reach v4 sites that way.
    if (u(0) == 0x00 && u(1) == 0x64 && u(2) == 0xff && u(3) == 0x9b && (4 until 12).all { u(it) == 0 }) return isAllowedV4(b, 12)
    if (u(0) and 0xe0 != 0x20) return false
    if (u(0) == 0x20 && u(1) == 0x01 && u(2) and 0xfe == 0) return false
    if (u(0) == 0x20 && u(1) == 0x01 && u(2) == 0x0d && u(3) == 0xb8) return false
    if (u(0) == 0x20 && u(1) == 0x02) return isAllowedV4(b, 2)
    return true
  }

  private fun toInt(bytes: ByteArray, offset: Int): Int =
    (0 until 4).fold(0) { acc, i -> (acc shl 8) or (bytes[offset + i].toInt() and 0xff) }

  /**
   * True for a host of only digits and dots that is not a strict dotted quad (`2852039166`,
   * `0251.0376.0251.0376`, `1.2.3`). OkHttp treats such hosts as IP literals and lets Java parse them
   * without asking `Dns`, so they must be refused before any call.
   */
  fun isAmbiguousNumericHost(host: String): Boolean =
    host.isNotEmpty() && host.all { it in '0'..'9' || it == '.' } && literalAddress(host) == null

  /**
   * The IP address of a URL host if it is an IP literal, without any DNS lookup; null otherwise.
   * IPv6 hosts are recognised by a `:` (OkHttp's `HttpUrl.host` drops the brackets), IPv4 only as a
   * strict dotted quad. Other names go through the vetted `Dns`, except [isAmbiguousNumericHost] ones.
   */
  fun literalAddress(host: String): InetAddress? {
    if (':' in host) return InetAddress.getByName(host.removePrefix("[").removeSuffix("]"))
    val parts = host.split('.')
    if (parts.size != 4) return null
    val bytes = ByteArray(4)
    for ((i, part) in parts.withIndex()) {
      if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
      val value = part.toInt()
      if (value > 255 || (part.length > 1 && part[0] == '0')) return null
      bytes[i] = value.toByte()
    }
    return InetAddress.getByAddress(bytes)
  }
}
