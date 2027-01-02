package com.plantplate.outreach

import com.plantplate.db.Database
import java.time.Clock
import java.time.Duration

/**
 * A recipient whose upload token may still submit; [name] is shown so the owner recognises it, [status]
 * and [revision] are those of its current answer (null: none yet; `pending` or `rejected`, never
 * `approved`). [toString] holds no field.
 */
data class Uploadable(val recipientId: Long, val name: String, val status: String? = null, val revision: Long? = null) {
  override fun toString(): String = "Uploadable(recipientId=$recipientId)"
}

/**
 * A pending submission with its business fields and the send date, for the admin review; [hasPhoto]
 * tells whether a photo is stored (the photo itself is read only by [SubmissionRepository.pendingPhoto]),
 * [revision] is what a decision must name. [toString] holds no field.
 */
data class PendingSubmission(
  val id: Long,
  val name: String?,
  val city: String?,
  val website: String?,
  val menuUrl: String?,
  val note: String?,
  val sentAt: Long?,
  val hasPhoto: Boolean = false,
  val revision: Long = 0,
) {
  /** A menu URL or a photo is still there: only then can it be approved (an expired photo leaves none). */
  val hasProof: Boolean get() = menuUrl != null || hasPhoto

  override fun toString(): String = "PendingSubmission(id=$id)"
}

/**
 * A business's answer to its mail: one row per recipient, replaced by each new upload while it is
 * pending or rejected (revision + 1), final once approved. Every method is a single autocommit
 * statement: the upsert selects the recipient by token and the uploadable condition in one
 * `INSERT ... SELECT ... ON CONFLICT DO UPDATE ... WHERE`, a decision is a conditional `UPDATE` from
 * `pending` in the named revision that also deletes the photo, and [expirePhotos] deletes the photos of
 * submissions pending longer than [photoRetention].
 */
class SubmissionRepository(
  private val db: Database,
  private val clock: Clock,
  private val photoRetention: Duration = Duration.ofDays(30),
) {
  private val queries = db.submissionQueries

  /** Read-only: the recipient behind [token] if it is named, its mail may have been delivered and its answer is not approved. */
  suspend fun findUploadable(token: String): Uploadable? =
    db.io { queries.findUploadable(token).executeAsOneOrNull()?.let { Uploadable(it.id, it.business_name, it.status, it.revision) } }

  /**
   * Stores one pending submission, or replaces the pending or rejected one (revision + 1); false for
   * an unknown or non-uploadable token and for an approved answer. [photo] is the re-encoded JPEG.
   */
  suspend fun submit(token: String, menuUrl: String?, note: String?, photo: ByteArray? = null): Boolean = db.io {
    queries.upsertSubmission(menuUrl = menuUrl, note = note, photo = photo, now = clock.millis(), token = token).value == 1L
  }

  /** Pending submissions, oldest first, at most [limit]. */
  suspend fun listPending(limit: Int): List<PendingSubmission> = db.io {
    queries.listPending(limit.toLong()).executeAsList().map {
      PendingSubmission(
        it.id, it.business_name, it.business_city, it.business_website, it.menu_url, it.note, it.sent_at, it.has_photo, it.revision,
      )
    }
  }

  /** The stored photo of the pending submission [id] (of [revision] when given); null once decided or expired. */
  suspend fun pendingPhoto(id: Long, revision: Long? = null): ByteArray? =
    db.io { queries.pendingPhoto(id, revision).executeAsOneOrNull() }

  /**
   * `pending` -> `approved` in [revision]; false if unknown, already decided, replaced meanwhile or
   * without a proof left (no menu URL, photo expired).
   */
  suspend fun approve(id: Long, revision: Long): Boolean = decide(id, "approved", revision)

  /** `pending` -> `rejected` in [revision]; false if unknown, already decided or replaced meanwhile. */
  suspend fun reject(id: Long, revision: Long): Boolean = decide(id, "rejected", revision)

  /** Deletes the photos of submissions pending since before `PHOTO_RETENTION_DAYS`; returns their number. */
  suspend fun expirePhotos(): Long =
    db.io { queries.expirePhotos(cutoff = clock.millis() - photoRetention.toMillis()).value }

  /** Age in seconds of the oldest pending submission, 0 when none, on the calling thread; `submission.oldest_pending_seconds`. */
  fun oldestPendingSecondsNow(): Long {
    val oldest = queries.oldestPendingCreatedAt().executeAsOne().oldest ?: return 0
    return ((clock.millis() - oldest) / 1000).coerceAtLeast(0)
  }

  private suspend fun decide(id: Long, status: String, revision: Long): Boolean =
    db.io { queries.decide(status = status, now = clock.millis(), id = id, revision = revision).value == 1L }
}
