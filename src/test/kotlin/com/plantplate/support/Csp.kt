package com.plantplate.support

/** The CSP of every public response (`plugins/Routing.kt`), shared by the tests that pin it. */
internal const val PUBLIC_CSP =
  "frame-ancestors 'none'; base-uri 'none'; form-action 'self'; script-src 'self'; connect-src 'self'; object-src 'none'"

/** The one script tag of the site, exactly as kotlinx.html renders it on the landing form. */
internal val SUGGEST_SCRIPT_TAG = """<script src="${com.plantplate.plugins.StaticAssets.url("js/suggest.js")}" defer="defer"></script>"""
