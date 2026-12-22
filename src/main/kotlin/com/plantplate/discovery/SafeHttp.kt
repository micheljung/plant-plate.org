package com.plantplate.discovery

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.time.Duration
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A request refused by the SSRF guard. An [IOException], so OkHttp reports it as a call failure. */
class BlockedRequestException(message: String) : IOException(message)

/** A response refused by its status, content type or size. */
class UnacceptableResponseException(message: String, val reason: Reason, val status: Int?) : IOException(message) {
  enum class Reason { HTTP_STATUS, NOT_HTML, REDIRECT }
}

/** A fetched HTML page; [url] is the final URL after redirects. */
class FetchedPage(val url: HttpUrl, val body: String)

/**
 * The only outbound HTTP client of the app (discovery, and the OIDC issuer through [forIssuer]).
 * Guards against SSRF in layers:
 * - `Proxy.NO_PROXY`: with a proxy, [Dns] would resolve the proxy host instead of the target;
 * - a [Dns] that keeps only addresses passing [AddressPolicy], so the socket connects only to vetted
 *   addresses (this also closes DNS rebinding);
 * - [checkTarget] before every request and redirect: http/https, ports 80/443, and the policy for
 *   IP-literal hosts, which OkHttp connects to without asking [Dns] (numeric hosts other than a
 *   strict dotted quad are refused outright);
 * - a network interceptor re-checking the connected address. It runs after the TCP connect (and the
 *   TLS ClientHello), so it only withholds the request bytes: defence in depth, not the primary guard.
 * Redirects are followed manually (at most [MAX_REDIRECTS]), connection failures are not retried.
 * Nothing is logged here (no logging interceptor).
 *
 * The internal constructor is a test seam (loopback MockWebServer); production code uses the public one.
 */
class SafeHttp internal constructor(
  userAgent: String,
  private val policy: (InetAddress) -> Boolean,
  private val allowedPorts: Set<Int>,
  resolve: (String) -> List<InetAddress>,
) {
  constructor(userAgent: String) : this(userAgent, AddressPolicy::isAllowed, ALLOWED_PORTS, { InetAddress.getAllByName(it).toList() })

  internal val client: OkHttpClient = OkHttpClient.Builder()
    .proxy(Proxy.NO_PROXY)
    .dns(
      object : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
          resolve(hostname).filter(policy).ifEmpty { throw BlockedRequestException("no allowed address") }
      },
    )
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .connectTimeout(Duration.ofSeconds(5))
    .readTimeout(Duration.ofSeconds(10))
    .callTimeout(Duration.ofSeconds(20))
    .addInterceptor { chain -> chain.proceed(chain.request().newBuilder().header("User-Agent", userAgent).build()) }
    .addNetworkInterceptor { chain ->
      val socket = chain.connection()?.route()?.socketAddress
      val address = socket?.address
      if (address == null || !policy(address) || socket.port !in allowedPorts) {
        throw BlockedRequestException("connected to a blocked address")
      }
      chain.proceed(chain.request())
    }
    .build()

  /** Overpass: same guards, dispatcher and pool, longer timeouts for slow queries. */
  internal val overpassClient: OkHttpClient = client.newBuilder()
    .readTimeout(Duration.ofSeconds(90))
    .callTimeout(Duration.ofSeconds(90))
    .build()

  /**
   * Photon's own dispatcher: suggestions are latency-sensitive and must not queue behind scrapes or
   * Overpass on the shared one; at most [PHOTON_MAX_REQUESTS] calls run, more wait in its queue.
   */
  internal val photonDispatcher = Dispatcher().apply {
    maxRequests = PHOTON_MAX_REQUESTS
    maxRequestsPerHost = PHOTON_MAX_REQUESTS
  }

  /** Photon: same guards and connection pool, its own dispatcher, a short call timeout. */
  internal val photonClient: OkHttpClient = client.newBuilder()
    .dispatcher(photonDispatcher)
    .callTimeout(Duration.ofSeconds(5))
    .build()

  /** Throws [BlockedRequestException] unless [url] may be requested. */
  fun checkTarget(url: HttpUrl) {
    if (url.scheme != "http" && url.scheme != "https") throw BlockedRequestException("scheme not allowed")
    if (url.port !in allowedPorts) throw BlockedRequestException("port not allowed")
    if (AddressPolicy.isAmbiguousNumericHost(url.host)) throw BlockedRequestException("numeric host not allowed")
    val literal = AddressPolicy.literalAddress(url.host)
    if (literal != null && !policy(literal)) throw BlockedRequestException("address not allowed")
  }

  /**
   * GETs an HTML page, following at most [MAX_REDIRECTS] redirects, each re-checked. Only
   * `text/html` and `application/xhtml+xml` are accepted; the body is cut at [MAX_HTML_BYTES].
   */
  suspend fun getHtml(start: HttpUrl): FetchedPage {
    var url = start
    repeat(MAX_REDIRECTS + 1) {
      checkTarget(url)
      val request = Request.Builder().url(url).header("Accept", "text/html,application/xhtml+xml").build()
      var location: HttpUrl? = null
      val page = execute(client, request) { response ->
        if (response.isRedirect) {
          location = response.header("Location")?.let { url.resolve(it) }
            ?: throw UnacceptableResponseException("redirect without a valid location", UnacceptableResponseException.Reason.REDIRECT, null)
          return@execute null
        }
        if (!response.isSuccessful) throw UnacceptableResponseException("HTTP ${response.code}", UnacceptableResponseException.Reason.HTTP_STATUS, response.code)
        val type = response.body.contentType()
        val mediaType = "${type?.type}/${type?.subtype}".lowercase()
        if (mediaType != "text/html" && mediaType != "application/xhtml+xml") throw UnacceptableResponseException("not HTML", UnacceptableResponseException.Reason.NOT_HTML, response.code)
        val source = response.body.source()
        source.request(MAX_HTML_BYTES)
        val bytes = minOf(source.buffer.size, MAX_HTML_BYTES)
        FetchedPage(url, source.buffer.readString(bytes, type?.charset() ?: Charsets.UTF_8))
      }
      if (page != null) return page
      url = location!!
    }
    throw UnacceptableResponseException("too many redirects", UnacceptableResponseException.Reason.REDIRECT, null)
  }

  /**
   * Runs [request] on [client] and hands the response to [handle] on OkHttp's thread. Cancelling the
   * coroutine cancels the call and so its socket.
   */
  internal suspend fun <T> execute(client: OkHttpClient, request: Request, handle: (Response) -> T): T {
    val call = client.newCall(request)
    return suspendCancellableCoroutine { continuation ->
      continuation.invokeOnCancellation { call.cancel() }
      call.enqueue(
        object : Callback {
          override fun onFailure(call: Call, e: IOException) {
            continuation.resumeWithException(e)
          }

          override fun onResponse(call: Call, response: Response) {
            val result = runCatching { response.use(handle) }
            result.fold({ continuation.resume(it) }, { continuation.resumeWithException(it) })
          }
        },
      )
    }
  }

  /** Shutdown backstop: cancels every live call of all clients (the shared dispatcher and Photon's). */
  fun cancelAll() {
    client.dispatcher.cancelAll()
    photonDispatcher.cancelAll()
  }

  /**
   * Stop: releases the threads of both dispatchers and the pooled connections all clients share.
   * Idempotent; a call made afterwards fails instead of starting a thread.
   */
  fun shutdown() {
    client.dispatcher.executorService.shutdown()
    photonDispatcher.executorService.shutdown()
    client.connectionPool.evictAll()
  }

  companion object {
    const val MAX_REDIRECTS = 3
    const val PHOTON_MAX_REQUESTS = 8

    /** Ports of the public client (scraping and Overpass); `OVERPASS_URL` is validated against them. */
    val ALLOWED_PORTS = setOf(80, 443)
    const val MAX_HTML_BYTES = 1L shl 20

    /**
     * The client for the OIDC issuer: the same guards, limited to the issuer's port. With
     * [privateNetwork] (`OIDC_ALLOW_PRIVATE_ISSUER=true`) any address is allowed, for a Pocket ID on
     * a private network or localhost; the scraper's [AddressPolicy] is not touched by this.
     */
    fun forIssuer(userAgent: String, issuer: HttpUrl, privateNetwork: Boolean): SafeHttp =
      SafeHttp(
        userAgent,
        if (privateNetwork) { _ -> true } else AddressPolicy::isAllowed,
        setOf(issuer.port),
        { InetAddress.getAllByName(it).toList() },
      )

    fun userAgent(publicBaseUrl: String): String {
      val version = SafeHttp::class.java.`package`?.implementationVersion ?: "dev"
      return "plant-plate-outreach/$version (+$publicBaseUrl)"
    }
  }
}
