package com.vegangastro

import com.vegangastro.admin.NimbusOidcClient
import com.vegangastro.discovery.Country
import com.vegangastro.discovery.DisabledPlaceSource
import com.vegangastro.discovery.DisabledScraper
import com.vegangastro.discovery.HttpWebsiteScraper
import com.vegangastro.discovery.OverpassPlaceSource
import com.vegangastro.support.FakeOidcClient
import com.vegangastro.support.FakePlaceSource
import com.vegangastro.support.FakeScraper
import com.vegangastro.support.TestModule
import com.vegangastro.support.testConfig
import kotlinx.coroutines.runBlocking
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Tests never reach the network: fakes and `safeHttp = null` in TestModule. */
class NoNetworkTest {
  private val oidc = arrayOf(
    "OIDC_ISSUER" to "https://id.vegan-gastro.test",
    "OIDC_CLIENT_ID" to "vegan-gastro",
    "OIDC_CLIENT_SECRET" to "secret",
    "OIDC_ADMIN_GROUP" to "vegan-admins",
  )

  @Test
  fun testModuleWiresFakes() {
    TestModule().use { t ->
      assertIs<FakePlaceSource>(t.placeSource)
      assertIs<FakeScraper>(t.scraper)
      assertSame(t.scraper, t.lookupScraper)
      assertIs<FakeOidcClient>(t.oidc)
      assertNull(t.config.admin)
    }
  }

  @Test
  fun withoutAdminOnlyTheLookupClientsAreBuilt() {
    val config = testConfig()
    assertNull(config.admin)
    val safeHttp = defaultSafeHttp(config)
    try {
      assertIs<OverpassPlaceSource>(defaultPlaceSource(config, safeHttp))
      val lookupScraper = assertIs<HttpWebsiteScraper>(defaultLookupScraper(config, safeHttp))
      assertFalse(lookupScraper.logHost)
      assertSame(DisabledScraper, defaultScraper(config, safeHttp))
      assertNull(defaultOidcClient(config))
    } finally {
      safeHttp.shutdown()
    }
  }

  @Test
  fun withoutAClientEverythingIsDisabled() {
    for (config in listOf(testConfig(), testConfig(*oidc))) {
      assertSame(DisabledPlaceSource, defaultPlaceSource(config, null))
      assertSame(DisabledScraper, defaultScraper(config, null))
      assertSame(DisabledScraper, defaultLookupScraper(config, null))
    }
    runBlocking {
      assertFailsWith<IllegalStateException> { DisabledPlaceSource.find(Country.CH, "Bern", null) }
      assertFailsWith<IllegalStateException> {
        DisabledPlaceSource.findByName(Country.CH, "Bern", "Hiltl", Duration.ofSeconds(1)) { true }
      }
      assertFailsWith<IllegalStateException> { DisabledScraper.scrape("https://roessli.ch") }
    }
  }

  @Test
  fun withAdminTheRealClientsAreWired() {
    val config = testConfig(*oidc)
    val safeHttp = defaultSafeHttp(config)
    try {
      assertIs<OverpassPlaceSource>(defaultPlaceSource(config, safeHttp))
      assertTrue(assertIs<HttpWebsiteScraper>(defaultScraper(config, safeHttp)).logHost)
      assertFalse(assertIs<HttpWebsiteScraper>(defaultLookupScraper(config, safeHttp)).logHost)
      assertIs<NimbusOidcClient>(defaultOidcClient(config))
    } finally {
      safeHttp.shutdown()
    }
  }
}
