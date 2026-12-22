package com.plantplate.discovery

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * [SafeHttp] against a loopback [MockWebServer]. Tests that need the server use the test seams
 * (policy allowing only 127.0.0.1, the server's port); the IP-literal and interceptor tests use the
 * real [AddressPolicy]. No test resolves a name through real DNS.
 */
class SafeHttpTest {
  private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
  private val server = MockWebServer().also { it.start(loopback, 0) }
  private val resolved = CopyOnWriteArrayList<String>()

  @AfterTest
  fun tearDown() {
    server.close()
  }

  /** The server's URL with the 127.0.0.1 literal (MockWebServer names it `localhost`). */
  private fun url(path: String) = server.url(path).newBuilder().host("127.0.0.1").build()

  /** Allows only the loopback server; any name "resolves" to 127.0.0.1 and is recorded. */
  private fun loopbackHttp() = SafeHttp("test-agent", { it == loopback }, setOf(server.port), { resolved += it; listOf(loopback) })

  /** The real policy and ports; every name "resolves" to the metadata address, like a hostile DNS. */
  private fun realPolicyHttp(ports: Set<Int> = setOf(80, 443)) =
    SafeHttp("test-agent", AddressPolicy::isAllowed, ports, { resolved += it; listOf(InetAddress.getByAddress(byteArrayOf(-87, -2, -87, -2))) })

  private fun html(body: String) = MockResponse.Builder().addHeader("Content-Type", "text/html; charset=utf-8").body(body).build()

  private fun redirect(location: String) = MockResponse.Builder().code(302).addHeader("Location", location).build()

  @Test
  fun fetchesHtmlWithTheUserAgent() = runBlocking {
    server.enqueue(html("<html lang=\"de\">hallo</html>"))
    val page = loopbackHttp().getHtml(url("/"))
    assertEquals("<html lang=\"de\">hallo</html>", page.body)
    assertEquals("test-agent", server.takeRequest().headers["User-Agent"])
  }

  @Test
  fun userAgentNamesTheSite() {
    val agent = SafeHttp.userAgent("https://plant-plate.test")
    assertTrue(agent.startsWith("plant-plate-outreach/") && agent.endsWith(" (+https://plant-plate.test)"), agent)
  }

  @Test
  fun clientsAreConfiguredWithoutProxyRetriesOrRedirectsAndWithTimeouts() {
    val http = SafeHttp("test-agent")
    for (client in listOf(http.client, http.overpassClient)) {
      assertEquals(Proxy.NO_PROXY, client.proxy)
      assertEquals(false, client.followRedirects)
      assertEquals(false, client.followSslRedirects)
      assertEquals(false, client.retryOnConnectionFailure)
      assertEquals(5_000, client.connectTimeoutMillis)
      assertTrue(client.networkInterceptors.isNotEmpty())
    }
    assertEquals(10_000, http.client.readTimeoutMillis)
    assertEquals(20_000, http.client.callTimeoutMillis)
    assertEquals(90_000, http.overpassClient.readTimeoutMillis)
    assertEquals(90_000, http.overpassClient.callTimeoutMillis)
    assertTrue(http.client.dispatcher === http.overpassClient.dispatcher, "cancelAll() covers both clients")
  }

  @Test
  fun photonHasItsOwnDispatcherAndTheSameGuards() {
    val http = SafeHttp("test-agent")
    val photon = http.photonClient
    assertTrue(photon.dispatcher !== http.client.dispatcher, "not queued behind scrapes or Overpass")
    assertTrue(photon.dispatcher === http.photonDispatcher)
    assertEquals(8, photon.dispatcher.maxRequests)
    assertEquals(8, photon.dispatcher.maxRequestsPerHost)
    assertEquals(Proxy.NO_PROXY, photon.proxy)
    assertEquals(false, photon.followRedirects)
    assertEquals(false, photon.followSslRedirects)
    assertEquals(false, photon.retryOnConnectionFailure)
    assertEquals(5_000, photon.connectTimeoutMillis)
    assertEquals(5_000, photon.callTimeoutMillis)
    assertTrue(photon.dns === http.client.dns, "the vetted Dns")
    assertEquals(http.client.networkInterceptors, photon.networkInterceptors)
    assertTrue(photon.connectionPool === http.client.connectionPool)
  }

  @Test
  fun cancelAllAlsoEndsAPhotonCall() = runBlocking<Unit> {
    server.enqueue(MockResponse.Builder().headersDelay(30, TimeUnit.SECONDS).build())
    val http = loopbackHttp()
    val request = Request.Builder().url(url("/api")).build()
    val call = async(Dispatchers.Default) { runCatching { http.execute(http.photonClient, request) { it.code } } }
    server.takeRequest(5, TimeUnit.SECONDS)
    http.cancelAll()
    val result = withTimeout(4_000) { call.await() }
    assertTrue(result.exceptionOrNull() is IOException, result.toString())
  }

  @Test
  fun shutdownAlsoStopsThePhotonExecutor() = runBlocking {
    server.enqueue(MockResponse.Builder().body("{}").build())
    val http = loopbackHttp()
    assertEquals(200, http.execute(http.photonClient, Request.Builder().url(url("/api")).build()) { it.code })
    http.shutdown()
    val executor = http.photonDispatcher.executorService
    assertTrue(executor.isShutdown)
    assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "no Photon dispatcher thread left")
    val after = runCatching { http.execute(http.photonClient, Request.Builder().url(url("/api")).build()) { it.code } }
    assertTrue(after.exceptionOrNull() is IOException, after.toString())
  }

  @Test
  fun nonHtmlIsRejected() = runBlocking<Unit> {
    server.enqueue(MockResponse.Builder().addHeader("Content-Type", "application/json").body("{}").build())
    assertFailsWith<UnacceptableResponseException> { loopbackHttp().getHtml(url("/")) }
    server.enqueue(MockResponse.Builder().body("no type").build())
    assertFailsWith<UnacceptableResponseException> { loopbackHttp().getHtml(url("/")) }
  }

  @Test
  fun xhtmlIsAccepted() = runBlocking {
    server.enqueue(MockResponse.Builder().addHeader("Content-Type", "application/xhtml+xml").body("<html/>").build())
    assertEquals("<html/>", loopbackHttp().getHtml(url("/")).body)
  }

  @Test
  fun bodyIsCutAtOneMebibyte() = runBlocking {
    server.enqueue(html("a".repeat(2 shl 20)))
    assertEquals(1 shl 20, loopbackHttp().getHtml(url("/")).body.length)
  }

  @Test
  fun redirectsAreFollowedAndRechecked() = runBlocking {
    server.enqueue(redirect("/next"))
    server.enqueue(html("done"))
    val page = loopbackHttp().getHtml(url("/"))
    assertEquals("done", page.body)
    assertEquals("/next", page.url.encodedPath)
  }

  @Test
  fun unacceptableResponsesCarryAReasonAndTheStatus() = runBlocking<Unit> {
    server.enqueue(MockResponse.Builder().addHeader("Content-Type", "application/pdf").body("x").build())
    val notHtml = assertFailsWith<UnacceptableResponseException> { loopbackHttp().getHtml(url("/")) }
    assertEquals(UnacceptableResponseException.Reason.NOT_HTML, notHtml.reason)
    assertEquals(200, notHtml.status)
    assertEquals("not HTML", notHtml.message)

    server.enqueue(MockResponse.Builder().code(404).build())
    val missing = assertFailsWith<UnacceptableResponseException> { loopbackHttp().getHtml(url("/")) }
    assertEquals(UnacceptableResponseException.Reason.HTTP_STATUS, missing.reason)
    assertEquals(404, missing.status)
    assertEquals("HTTP 404", missing.message)

    server.enqueue(MockResponse.Builder().code(302).build())
    val noLocation = assertFailsWith<UnacceptableResponseException> { loopbackHttp().getHtml(url("/")) }
    assertEquals(UnacceptableResponseException.Reason.REDIRECT, noLocation.reason)
    assertEquals(null, noLocation.status)
    assertEquals("redirect without a valid location", noLocation.message)

    repeat(4) { server.enqueue(redirect("/r$it")) }
    val tooMany = assertFailsWith<UnacceptableResponseException> { loopbackHttp().getHtml(url("/")) }
    assertEquals(UnacceptableResponseException.Reason.REDIRECT, tooMany.reason)
    assertEquals(null, tooMany.status)
    assertEquals("too many redirects", tooMany.message)
  }

  @Test
  fun atMostThreeRedirectsAreFollowed() = runBlocking<Unit> {
    repeat(4) { server.enqueue(redirect("/r$it")) }
    assertFailsWith<UnacceptableResponseException> { loopbackHttp().getHtml(url("/")) }
    assertEquals(4, server.requestCount)
  }

  @Test
  fun redirectToABlockedAddressIsRefused() = runBlocking<Unit> {
    server.enqueue(redirect("http://169.254.169.254/latest/meta-data/"))
    assertFailsWith<BlockedRequestException> { loopbackHttp().getHtml(url("/")) }
    server.enqueue(redirect("http://[::1]:${server.port}/"))
    assertFailsWith<BlockedRequestException> { loopbackHttp().getHtml(url("/")) }
    assertEquals(2, server.requestCount)
  }

  @Test
  fun redirectToAnotherPortOrSchemeIsRefused() = runBlocking<Unit> {
    server.enqueue(redirect("http://127.0.0.1:1/"))
    assertFailsWith<BlockedRequestException> { loopbackHttp().getHtml(url("/")) }
    server.enqueue(redirect("file:///etc/passwd"))
    assertFailsWith<UnacceptableResponseException> { loopbackHttp().getHtml(url("/")) }
    assertEquals(2, server.requestCount)
  }

  @Test
  fun ipLiteralHostsAreBlockedByTheRealPolicy() = runBlocking {
    val urls = listOf(
      "http://169.254.169.254/", "http://10.0.0.1/", "http://[::1]/", "http://127.0.0.1/",
      "http://[::ffff:127.0.0.1]/", "http://[64:ff9b::a9fe:a9fe]/",
      // Other IPv4 spellings: rejected by HttpUrl, or treated as names and refused by the Dns.
      "http://2852039166/", "http://0xa9fea9fe/", "http://0251.0376.0251.0376/",
    )
    val http = realPolicyHttp()
    for (raw in urls) {
      val url = raw.toHttpUrlOrNull() ?: continue // rejected by HttpUrl parsing
      val e = assertFailsWith<IOException>(raw) { http.getHtml(url) }
      assertTrue(e is BlockedRequestException, "$raw: ${e.javaClass.name}")
    }
  }

  @Test
  fun theNetworkInterceptorAloneBlocksALoopbackLiteral() = runBlocking<Unit> {
    // The server's own port is allowed and the pre-flight check is bypassed by calling the clients directly.
    val http = realPolicyHttp(ports = setOf(server.port))
    for (client in listOf(http.client, http.overpassClient)) {
      val request = Request.Builder().url(url("/")).build()
      assertFailsWith<BlockedRequestException> { http.execute(client, request) { it.code } }
    }
    assertEquals(emptyList(), resolved, "the literal never went through the Dns")
    assertEquals(0, server.requestCount)
  }

  @Test
  fun aProxySelectorIsIgnoredAndTheTargetIsResolvedByTheVettedDns() = runBlocking {
    val proxy = MockWebServer().also { it.start(loopback, 0) }
    val previous = ProxySelector.getDefault()
    ProxySelector.setDefault(
      object : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> = listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress(loopback, proxy.port)))
        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {}
      },
    )
    try {
      System.setProperty("http.proxyHost", "127.0.0.1")
      System.setProperty("http.proxyPort", proxy.port.toString())
      server.enqueue(html("direct"))
      val page = loopbackHttp().getHtml("http://target.test:${server.port}/".toHttpUrl())
      assertEquals("direct", page.body)
      assertEquals(listOf("target.test"), resolved)
      assertEquals(0, proxy.requestCount)
      assertEquals(1, server.requestCount)
    } finally {
      System.clearProperty("http.proxyHost")
      System.clearProperty("http.proxyPort")
      ProxySelector.setDefault(previous)
      proxy.close()
    }
  }

  @Test
  fun cancelAllEndsACallBlockedOnASilentServer() = runBlocking<Unit> {
    server.enqueue(MockResponse.Builder().headersDelay(30, TimeUnit.SECONDS).build())
    val http = loopbackHttp()
    val call = async(Dispatchers.Default) { runCatching { http.getHtml(url("/")) } }
    server.takeRequest(5, TimeUnit.SECONDS)
    val started = System.nanoTime()
    http.cancelAll()
    val result = withTimeout(9_000) { call.await() }
    assertTrue(result.exceptionOrNull() is IOException, result.toString())
    assertTrue(System.nanoTime() - started < 8_000_000_000, "before the 10 s read timeout")
  }

  @Test
  fun cancellingTheCoroutineCancelsTheCall() = runBlocking {
    server.enqueue(MockResponse.Builder().headersDelay(30, TimeUnit.SECONDS).build())
    val http = loopbackHttp()
    val call = async(Dispatchers.Default) { http.getHtml(url("/")) }
    server.takeRequest(5, TimeUnit.SECONDS)
    val started = System.nanoTime()
    call.cancel()
    call.join()
    assertTrue(call.isCancelled)
    assertTrue(System.nanoTime() - started < 8_000_000_000, "before the 10 s read timeout")
    // OkHttp's dispatcher has no running call left.
    withTimeout(3_000) { while (http.client.dispatcher.runningCallsCount() > 0) kotlinx.coroutines.delay(20) }
  }

  @Test
  fun shutdownReleasesThreadsAndConnectionsAndIsIdempotent() = runBlocking {
    server.enqueue(html("ok"))
    val http = loopbackHttp()
    http.getHtml(url("/"))
    http.cancelAll()
    http.shutdown()
    http.shutdown()
    val executor = http.client.dispatcher.executorService
    assertTrue(executor.isShutdown)
    assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "no dispatcher thread left")
    assertEquals(0, http.client.connectionPool.connectionCount())
    val after = runCatching { http.getHtml(url("/")) }
    assertTrue(after.exceptionOrNull() is IOException, after.toString())
  }
}
