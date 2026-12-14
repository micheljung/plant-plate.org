package com.plantplate.plugins

import com.plantplate.db.Database
import com.plantplate.module
import com.plantplate.support.FailingDriver
import com.plantplate.support.TestModule
import com.plantplate.support.install
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** AC 15 (automated part). */
class HealthTest {
  private val t = TestModule()

  @AfterTest
  fun tearDown() = t.close()

  @Test
  fun healthy() = testApplication {
    install(t)
    val response = client.get("/health")
    assertEquals(HttpStatusCode.OK, response.status)
    assertEquals("ok", response.bodyAsText())
  }

  @Test
  fun unhealthyAfterDatabaseClose() = testApplication {
    install(t)
    assertEquals(HttpStatusCode.OK, client.get("/health").status)
    t.db.close()
    assertEquals(HttpStatusCode.ServiceUnavailable, client.get("/health").status)
  }

  @Test
  fun unhealthyWhenQueriesFail() = testApplication {
    val failing = Database(FailingDriver(t.db.driver))
    application {
      // failInterrupted is an update (execute) and the startup maintenance logs its failure, so the module starts; every query then throws.
      module(t.config, t.mailer, failing, t.clock, startWorker = false, safeHttp = null)
    }
    assertEquals(HttpStatusCode.ServiceUnavailable, client.get("/health").status)
  }

  @Test
  fun closedDatabaseGivesThe503Page() = testApplication {
    install(t)
    startApplication()
    t.db.close()
    val response = client.get("/")
    assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
    assertEquals(true, "Temporarily unavailable" in response.bodyAsText(), "503 page")
  }
}
