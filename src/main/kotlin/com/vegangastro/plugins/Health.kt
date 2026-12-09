package com.vegangastro.plugins

import com.vegangastro.outreach.RecipientRepository
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

/** `GET /health`: 200 `ok` while the recipient table can be read, otherwise 503. */
fun Application.configureHealth(repo: RecipientRepository) {
  routing {
    get("/health") {
      if (repo.isHealthy()) {
        call.respondText("ok")
      } else {
        call.respondText("unavailable", status = HttpStatusCode.ServiceUnavailable)
      }
    }
  }
}
