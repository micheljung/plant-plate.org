package com.plantplate

import com.plantplate.support.TestModule
import com.plantplate.support.install
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ApplicationTest {
  private val t = TestModule()

  @AfterTest
  fun tearDown() = t.close()

  @Test
  fun landingPageIsServed() = testApplication {
    install(t)
    val response = client.get("/")
    assertEquals(HttpStatusCode.OK, response.status)
    val body = response.bodyAsText()
    assertTrue("the plant-based food" in body && "<span class=\"vg-accent\">clearly labelled?</span>" in body, body)
  }
}
