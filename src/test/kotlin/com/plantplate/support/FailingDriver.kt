package com.plantplate.support

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Delegates to [delegate] with injected failures.
 * - [failAt] null: every query (`executeQuery`) throws; updates pass.
 * - [failAt] = k: after [arm], `execute` and `executeQuery` calls are counted together and only the
 *   k-th throws; every call before [arm] and every other call passes.
 */
class FailingDriver(private val delegate: SqlDriver, private val failAt: Int? = null) : SqlDriver by delegate {
  private val armed = AtomicBoolean(false)
  private val calls = AtomicInteger(0)

  /** Whether the armed k-th call has thrown. */
  val fired: Boolean get() = failAt != null && calls.get() >= failAt

  fun arm() {
    calls.set(0)
    armed.set(true)
  }

  private fun maybeFail() {
    if (failAt != null && armed.get() && calls.incrementAndGet() == failAt) throw SQLException("injected failure")
  }

  override fun execute(
    identifier: Int?,
    sql: String,
    parameters: Int,
    binders: (SqlPreparedStatement.() -> Unit)?,
  ): QueryResult<Long> {
    maybeFail()
    return delegate.execute(identifier, sql, parameters, binders)
  }

  override fun <R> executeQuery(
    identifier: Int?,
    sql: String,
    mapper: (SqlCursor) -> QueryResult<R>,
    parameters: Int,
    binders: (SqlPreparedStatement.() -> Unit)?,
  ): QueryResult<R> {
    if (failAt == null) throw SQLException("query failed")
    maybeFail()
    return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
  }
}
