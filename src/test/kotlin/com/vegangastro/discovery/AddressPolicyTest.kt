package com.vegangastro.discovery

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Every address is built from bytes or a literal, so no test triggers a DNS lookup. */
class AddressPolicyTest {
  private fun v4(text: String): InetAddress = InetAddress.getByAddress(text.split('.').map { it.toInt().toByte() }.toByteArray())

  /** A 16-byte IPv6 address from its full hex form, kept as [Inet6Address]. */
  private fun v6(hex: String): Inet6Address {
    val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    return Inet6Address.getByAddress(null, bytes, null as java.net.NetworkInterface?)
  }

  private fun allowed(address: InetAddress) = AddressPolicy.isAllowed(address)

  @Test
  fun everyBlockedIpv4RangeIsRejected() {
    val blocked = listOf(
      "0.0.0.0", "0.255.255.255", "10.0.0.1", "10.255.255.255", "100.64.0.1", "100.127.255.255", "127.0.0.1",
      "127.255.255.254", "169.254.169.254", "172.16.0.1", "172.31.255.255", "192.0.0.8", "192.0.2.1",
      "192.168.0.1", "192.168.255.255", "198.18.0.1", "198.19.255.255", "198.51.100.1", "203.0.113.5",
      "224.0.0.1", "239.255.255.255", "240.0.0.1", "255.255.255.255",
    )
    for (ip in blocked) assertFalse(allowed(v4(ip)), ip)
  }

  @Test
  fun globalIpv4NeighboursOfTheBlockedRangesAreAllowed() {
    for (ip in listOf("8.8.8.8", "1.1.1.1", "100.63.255.255", "100.128.0.0", "172.15.255.255", "172.32.0.0", "198.17.255.255", "198.20.0.0", "223.255.255.255")) {
      assertTrue(allowed(v4(ip)), ip)
    }
  }

  @Test
  fun nonGlobalIpv6IsRejected() {
    val blocked = mapOf(
      "::" to "00000000000000000000000000000000",
      "::1" to "00000000000000000000000000000001",
      "fc00::1" to "fc000000000000000000000000000001",
      "fe80::1" to "fe800000000000000000000000000001",
      "ff02::1" to "ff020000000000000000000000000001",
      "2001:db8::1" to "20010db8000000000000000000000001",
      "Teredo 2001:0:4136:e378:8000:63bf:3fff:fdd2" to "200100004136e378800063bf3ffffdd2",
      "2001:1ff::1" to "200101ff000000000000000000000001",
      "IPv4-compatible ::8.8.8.8" to "00000000000000000000000008080808",
      "64:ff9b:1::808:808" to "0064ff9b000100000000000008080808",
    )
    for ((name, hex) in blocked) assertFalse(allowed(v6(hex)), name)
  }

  @Test
  fun globalUnicastIpv6IsAllowed() {
    assertTrue(allowed(v6("2a001450000000000000000000000001")), "2a00:1450::1")
    assertTrue(allowed(v6("20014860000000000000000000008888")), "2001:4860::8888")
  }

  @Test
  fun ipv4MappedAddressesAreCheckedAsIpv4() {
    val loopback = "00000000000000000000ffff7f000001"
    val private = "00000000000000000000ffff0a000001"
    // As Inet6Address (built explicitly) and as the Inet4Address Java makes of the same 16 bytes.
    assertFalse(allowed(v6(loopback)))
    assertFalse(allowed(v6(private)))
    val converted = InetAddress.getByAddress(loopback.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
    assertIs<Inet4Address>(converted)
    assertFalse(allowed(converted))
    assertTrue(allowed(v6("00000000000000000000ffff08080808")), "::ffff:8.8.8.8")
  }

  @Test
  fun nat64EmbedsIpv4() {
    assertFalse(allowed(v6("0064ff9b00000000000000007f000001")), "64:ff9b::7f00:1")
    assertFalse(allowed(v6("0064ff9b00000000000000000a000001")), "64:ff9b::a00:1")
    assertTrue(allowed(v6("0064ff9b000000000000000008080808")), "64:ff9b::808:808")
  }

  @Test
  fun sixToFourEmbedsIpv4() {
    assertFalse(allowed(v6("20027f00000100000000000000000000")), "2002:7f00:1::")
    assertFalse(allowed(v6("2002c0a8000100000000000000000000")), "2002:c0a8:1::")
    assertTrue(allowed(v6("20020808080800000000000000000000")), "2002:808:808::")
  }

  @Test
  fun literalHostsAreParsedWithoutDns() {
    assertEquals(v4("169.254.169.254"), AddressPolicy.literalAddress("169.254.169.254"))
    assertEquals(InetAddress.getByName("::1"), AddressPolicy.literalAddress("::1"))
    assertEquals(InetAddress.getByName("::1"), AddressPolicy.literalAddress("[::1]"))
    // Anything but a strict dotted quad is a host name, left to the vetted Dns.
    for (host in listOf("example.ch", "2852039166", "0xa9fea9fe", "0251.0376.0251.0376", "1.2.3", "1.2.3.4.5", "256.1.1.1", "01.2.3.4")) {
      assertNull(AddressPolicy.literalAddress(host), host)
    }
    // OkHttp would parse the digit-and-dot ones as literals without Dns: they are refused outright.
    for (host in listOf("2852039166", "0251.0376.0251.0376", "1.2.3", "1.2.3.4.5", "256.1.1.1", "01.2.3.4")) {
      assertTrue(AddressPolicy.isAmbiguousNumericHost(host), host)
    }
    for (host in listOf("example.ch", "0xa9fea9fe", "8.8.8.8", "::1", "1e100.net")) {
      assertFalse(AddressPolicy.isAmbiguousNumericHost(host), host)
    }
  }
}
