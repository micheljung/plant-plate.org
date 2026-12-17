package com.plantplate.plugins

import com.plantplate.config.AppConfig
import com.plantplate.discovery.DiscoveryException
import com.plantplate.discovery.GlobalBudget
import com.plantplate.discovery.RestaurantName
import com.plantplate.discovery.SuggestionSource
import com.plantplate.i18n.uiLang
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.slf4j.LoggerFactory
import java.net.URI
import java.time.Clock

private val log = LoggerFactory.getLogger("com.plantplate.plugins.Suggest")

/** Shortest typed name (in code points) that is sent to the suggestion source. */
const val MIN_SUGGEST_QUERY = 3

private const val FALLBACK_JSON = """{"fallback":true}"""

/**
 * `POST /suggest` (form field `q`, never a query string, so typed names stay out of access logs):
 * the name suggestions for the landing form, from [source] (Photon), as
 * `{"items":[{"ref","name","street"?,"city"?,"country","lat"?,"lon"?}]}` (`lat`/`lon` JSON numbers, 5 decimals, only when Photon gave a valid point). Any refusal or failure answers JSON
 * `{"fallback":true}` with a non-200 status, on which the form announces that suggestions are
 * unavailable (there is no other search); the shared `StatusPages` handler answers a 429 in HTML,
 * which the script treats the same way. `SUGGEST_GLOBAL_PER_HOUR=0` or `LOOKUP_GLOBAL_PER_HOUR=0`
 * answers 503 (`paused`).
 *
 * The origin checks are best-effort (a client without `Origin`, `Referer` and `Sec-Fetch-Site` passes);
 * the binding limit is [budget] (`SUGGEST_GLOBAL_PER_HOUR`), which caps every request to Photon.
 * Nothing is stored; the metric `suggest_total{outcome}` carries outcome labels only and the log only
 * exception class names.
 */
fun Application.configureSuggest(
  config: AppConfig,
  source: SuggestionSource,
  clock: Clock,
  registry: MeterRegistry,
  budget: GlobalBudget = GlobalBudget(config.suggestGlobalPerHour, clock),
) {
  val publicHost = URI(config.publicBaseUrl).host.lowercase()
  fun counted(outcome: String) = Counter.builder("suggest").tag("outcome", outcome).register(registry).increment()

  routing {
    // Per-IP outermost, as for the lookup.
    rateLimit(SuggestRateLimit) {
      rateLimit(SuggestNetRateLimit) {
        post("/suggest") {
          val ui = call.uiLang()
          call.response.header(HttpHeaders.CacheControl, "no-store")
          suspend fun fallback(status: HttpStatusCode, outcome: String) {
            counted(outcome)
            call.respondText(FALLBACK_JSON, ContentType.Application.Json, status)
          }
          val fetchSite = call.request.headers["Sec-Fetch-Site"]
          if (!sameOrigin(call.request.headers[HttpHeaders.Origin], call.request.headers[HttpHeaders.Referrer], publicHost) ||
            (fetchSite != null && fetchSite != "same-origin")
          ) {
            return@post fallback(HttpStatusCode.Forbidden, "forbidden")
          }
          val query = RestaurantName.normalize(call.receiveParameters()["q"])
          if (query == null || query.codePointCount(0, query.length) < MIN_SUGGEST_QUERY) {
            return@post fallback(HttpStatusCode.BadRequest, "invalid")
          }
          // Either budget at 0 blocks suggestions: without the lookup budget a pick could never be resolved.
          if (config.suggestGlobalPerHour == 0 || config.lookupGlobalPerHour == 0) return@post fallback(HttpStatusCode.ServiceUnavailable, "paused")
          if (!budget.tryCharge()) return@post fallback(HttpStatusCode.ServiceUnavailable, "global_limited")
          val rows = try {
            withTimeoutOrNull(config.suggestTimeout.toMillis()) { source.suggest(query, ui.lang, config.suggestMaxRows) }
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            // DiscoveryException in practice; any other failure of the source also ends in the fallback, never a 500.
            log.warn("suggest unavailable ({})", e.javaClass.simpleName)
            return@post fallback(HttpStatusCode.ServiceUnavailable, "error")
          }
          if (rows == null) {
            log.warn("suggest unavailable (timeout)")
            return@post fallback(HttpStatusCode.ServiceUnavailable, "timeout")
          }
          counted(if (rows.isEmpty()) "empty" else "ok")
          val json = buildJsonObject {
            putJsonArray("items") {
              for (row in rows.take(config.suggestMaxRows)) {
                addJsonObject {
                  put("ref", row.ref.code)
                  put("name", row.name)
                  row.street?.let { put("street", it) }
                  row.city?.let { put("city", it) }
                  put("country", row.country.iso)
                  row.lat?.let { put("lat", it) }
                  row.lon?.let { put("lon", it) }
                }
              }
            }
          }
          call.respondText(json.toString(), ContentType.Application.Json)
        }
      }
    }
  }
}
