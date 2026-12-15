package com.plantplate.support

/** The CSP of every public response (`plugins/Routing.kt`), shared by the tests that pin it. */
internal const val PUBLIC_CSP =
  "frame-ancestors 'none'; base-uri 'none'; form-action 'self'; script-src 'self'; connect-src 'self'; object-src 'none'"

/** The landing page's CSP with a tile host: `connect-src` also allows [origin] (scheme and host, no path). */
internal fun mapCsp(origin: String): String = PUBLIC_CSP.replace("connect-src 'self'", "connect-src 'self' $origin")

/** The one script tag of the site, exactly as kotlinx.html renders it on the landing form. */
internal val SUGGEST_SCRIPT_TAG = """<script src="${com.plantplate.plugins.StaticAssets.url("js/suggest.js")}" defer="defer"></script>"""

/** The hero map's script tags (only on `/` with `TILES_BASE_URL`), in load order, after [SUGGEST_SCRIPT_TAG]. */
internal val MAP_SCRIPT_TAGS = listOf("vendor/maplibre-gl-csp.js", "vendor/pmtiles.js", "js/map.js").map {
  """<script src="${com.plantplate.plugins.StaticAssets.url(it)}" defer="defer"></script>"""
}
