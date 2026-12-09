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
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

/** Tests never reach the network: fakes in TestModule, and no client at all without admin. */
class NoNetworkTest {
  @Test
  fun testModuleWiresFakes() {
    TestModule().use { t ->
      assertIs<FakePlaceSource>(t.placeSource)
      assertIs<FakeScraper>(t.scraper)
      assertIs<FakeOidcClient>(t.oidc)
      assertNull(t.config.admin)
    }
  }

  @Test
  fun withoutAdminNoClientIsBuiltAndDiscoveryIsDisabled() {
    val config = testConfig()
    assertNull(config.admin)
    val safeHttp = defaultSafeHttp(config)
    assertNull(safeHttp)
    assertSame(DisabledPlaceSource, defaultPlaceSource(config, safeHttp))
    assertSame(DisabledScraper, defaultScraper(config, safeHttp))
    assertNull(defaultOidcClient(config))
    runBlocking {
      assertFailsWith<IllegalStateException> { DisabledPlaceSource.find(Country.CH, "Bern", null) }
      assertFailsWith<IllegalStateException> { DisabledScraper.scrape("https://roessli.ch") }
    }
  }

  @Test
  fun withAdminTheRealClientsAreWired() {
    val config = testConfig(
      "OIDC_ISSUER" to "https://id.vegan-gastro.test",
      "OIDC_CLIENT_ID" to "vegan-gastro",
      "OIDC_CLIENT_SECRET" to "secret",
      "OIDC_ADMIN_GROUP" to "vegan-admins",
    )
    val safeHttp = assertNotNull(defaultSafeHttp(config))
    assertIs<OverpassPlaceSource>(defaultPlaceSource(config, safeHttp))
    assertIs<HttpWebsiteScraper>(defaultScraper(config, safeHttp))
    assertIs<NimbusOidcClient>(defaultOidcClient(config))
  }
}
