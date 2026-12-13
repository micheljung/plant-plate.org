package com.plantplate

import com.plantplate.admin.NimbusOidcClient
import com.plantplate.discovery.Country
import com.plantplate.discovery.DisabledPlaceSource
import com.plantplate.discovery.OsmRef
import com.plantplate.discovery.DisabledScraper
import com.plantplate.discovery.HttpWebsiteScraper
import com.plantplate.discovery.OverpassPlaceSource
import com.plantplate.support.FakeOidcClient
import com.plantplate.support.FakePlaceSource
import com.plantplate.support.FakeScraper
import com.plantplate.support.TestModule
import com.plantplate.support.testConfig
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
    "OIDC_ISSUER" to "https://id.plant-plate.test",
    "OIDC_CLIENT_ID" to "plant-plate",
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
        DisabledPlaceSource.findById(OsmRef.parse("N1")!!, Duration.ofSeconds(1)) { true }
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
