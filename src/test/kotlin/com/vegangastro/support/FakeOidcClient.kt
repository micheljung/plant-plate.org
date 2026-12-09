package com.vegangastro.support

import com.vegangastro.admin.IdClaims
import com.vegangastro.admin.LoginStart
import com.vegangastro.admin.OidcClient
import com.vegangastro.admin.OidcException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * In-memory [OidcClient]: [begin] hands out fresh secrets, [complete] accepts only the verifier and
 * nonce of a login it began (like a provider would) and returns [subject] with [groups]. [beginFailure]
 * and [failure] are thrown by [begin] and [complete] if set.
 */
class FakeOidcClient : OidcClient {
  @Volatile var subject = "admin-subject-1"

  @Volatile var groups: List<String> = listOf("vegan-admins")

  @Volatile var beginFailure: Exception? = null

  @Volatile var failure: Exception? = null

  val begun = CopyOnWriteArrayList<LoginStart>()

  /** Each [complete] call as (code, verifier, nonce). */
  val completed = CopyOnWriteArrayList<Triple<String, String, String>>()

  override suspend fun begin(): LoginStart {
    beginFailure?.let { throw it }
    val state = UUID.randomUUID().toString()
    return LoginStart("https://id.vegan-gastro.test/authorize?state=$state", state, UUID.randomUUID().toString(), UUID.randomUUID().toString())
      .also { begun += it }
  }

  override suspend fun complete(code: String, verifier: String, nonce: String): IdClaims {
    completed += Triple(code, verifier, nonce)
    failure?.let { throw it }
    if (begun.none { it.verifier == verifier && it.nonce == nonce }) throw OidcException("invalid ID token")
    return IdClaims(subject, groups)
  }
}
