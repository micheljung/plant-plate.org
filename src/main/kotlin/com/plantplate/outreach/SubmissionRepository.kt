package com.plantplate.outreach

import com.plantplate.db.Database
import java.time.Clock

/** A recipient whose upload token may still submit; [name] is shown so the owner recognises it. [toString] holds no field. */
data class Uploadable(val recipientId: Long, val name: String) {
  override fun toString(): String = "Uploadable(recipientId=$recipientId)"
}

/** A pending submission with its business fields and the send date, for the admin review. [toString] holds no field. */
data class PendingSubmission(
  val id: Long,
  val name: String?,
  val city: String?,
  val website: String?,
  val menuUrl: String?,
  val note: String?,
  val sentAt: Long?,
) {
  override fun toString(): String = "PendingSubmission(id=$id)"
}

/**
 * A business's answer to its mail. Every method is a single autocommit statement: the insert selects
 * the recipient by token and the uploadable condition in one `INSERT ... SELECT ... ON CONFLICT DO
 * NOTHING`, and a decision is a conditional `UPDATE` from `pending` only.
 */
class SubmissionRepository(private val db: Database, private val clock: Clock) {
  private val queries = db.submissionQueries

  /** Read-only: the recipient behind [token] if it is named, its mail may have been delivered and it has no submission yet. */
  suspend fun findUploadable(token: String): Uploadable? =
    db.io { queries.findUploadable(token).executeAsOneOrNull()?.let { Uploadable(it.id, it.business_name) } }

  /** Read-only: whether the recipient behind [token] has a submission (of any status). */
  suspend fun hasSubmission(token: String): Boolean = db.io { queries.hasSubmission(token).executeAsOne() }

  /** Inserts one pending submission; false for an unknown or non-uploadable token and for a resubmit. */
  suspend fun submit(token: String, menuUrl: String?, note: String?): Boolean = db.io {
    queries.insertSubmission(menuUrl = menuUrl, note = note, now = clock.millis(), token = token).value == 1L
  }

  /** Pending submissions, oldest first, at most [limit]. */
  suspend fun listPending(limit: Int): List<PendingSubmission> = db.io {
    queries.listPending(limit.toLong()).executeAsList().map {
      PendingSubmission(it.id, it.business_name, it.business_city, it.business_website, it.menu_url, it.note, it.sent_at)
    }
  }

  /** `pending` -> `approved`; false if unknown or already decided. */
  suspend fun approve(id: Long): Boolean = decide(id, "approved")

  /** `pending` -> `rejected`; false if unknown or already decided. */
  suspend fun reject(id: Long): Boolean = decide(id, "rejected")

  private suspend fun decide(id: Long, status: String): Boolean =
    db.io { queries.decide(status = status, now = clock.millis(), id = id).value == 1L }
}
