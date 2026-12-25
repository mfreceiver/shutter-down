// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

/**
 * Pure UI-agnostic logic for the M1 import flow (S3/S3a/S4): source-browser
 * bucket grouping and dedupe badges, plus import-session row/summary/retry planning. No Android types here;
 * the platform query port (MediaStoreImageBrowser) maps its rows into [SourceCandidateRow], and the app maps
 * storage BatchImportOutcome into rows via [importRowFor].
 */

/** Library access as seen by the source browser: full grant, Android 14 partial selection, or denied. */
enum class SourceAccess { FULL, PARTIAL, DENIED }

/** One browsable source image. [sourceIdentity] is the canonical MediaStore URI string. */
data class SourceCandidateRow(
    val mediaId: Long,
    val bucketId: Long,
    val bucketName: String,
    val displayName: String,
    val sourceIdentity: String,
    val dateTakenMs: Long?,
)

data class SourceBucket(val bucketId: Long, val bucketName: String, val items: List<SourceCandidateRow>)

/**
 * Groups source rows by album (bucket). Buckets order by newest item first (nulls counted as oldest);
 * within a bucket items keep newest-first. A blank bucket display name becomes “未命名相册”.
 */
fun groupSourceByBucket(items: List<SourceCandidateRow>): List<SourceBucket> =
    items.groupBy { it.bucketId }.map { (bucketId, group) ->
        SourceBucket(
            bucketId = bucketId,
            bucketName = group.first().bucketName.ifBlank { "未命名相册" },
            items = group.sortedByDescending { it.dateTakenMs ?: 0L },
        )
    }.sortedByDescending { bucket -> bucket.items.maxOf { it.dateTakenMs ?: 0L } }

/**
 * v0.1.4 album order for the import source picker: the bucket named “Up” first, “Camera” second, the rest keep
 * their incoming order (stable). Names are compared with trim + ignore-case equality only (no fuzzy/path match).
 * If several buckets share a priority name they stay together in their incoming order. No match → unchanged.
 */
fun prioritizeBuckets(buckets: List<SourceBucket>): List<SourceBucket> {
    fun rank(bucket: SourceBucket): Int = when (bucket.bucketName.trim().lowercase()) {
        "up" -> 0
        "camera" -> 1
        else -> 2
    }
    return buckets.sortedBy(::rank) // sortedBy is stable
}

/**
 * Source identities already in the vault. Browsing-stage dedupe can only match identity (not bytes);
 * such items still import fine and come back as reused rows.
 */
fun alreadyImportedSourceIdentities(photos: List<Photo>): Set<String> =
    photos.mapTo(mutableSetOf()) { it.sourceIdentity }

enum class ImportRowStage { WAITING, IMPORTED, REUSED, FAILED }

/** One import-session row. Failure rows carry the ErrorPresenter message; `preserved` is fixed copy. */
data class ImportRow(
    val index: Int,
    val displayName: String,
    val sourceIdentity: String,
    val stage: ImportRowStage,
    val message: UserMessage? = null,
    val photoId: String? = null,
    // 2026-11-04：缺 EXIF 拍摄时间以导入时刻兜底，“待补录”状态（needsTime）移除。
) {
    /** The fixed preservation statement shown on every failure row (S4: “未导入，相册原片未改动”). */
    val failurePreservedNote: String? get() = if (stage == ImportRowStage.FAILED) "未导入，相册原片未改动" else null
}

data class ImportSummary(
    val imported: Int,
    val reused: Int,
    val failed: Int,
    val waiting: Int,
) {
    val total: Int get() = imported + reused + failed + waiting
    /** Completed items; the progress numerator while RUNNING (G8). */
    val done: Int get() = imported + reused + failed
}

fun summarizeImportRows(rows: List<ImportRow>): ImportSummary = ImportSummary(
    imported = rows.count { it.stage == ImportRowStage.IMPORTED },
    reused = rows.count { it.stage == ImportRowStage.REUSED },
    failed = rows.count { it.stage == ImportRowStage.FAILED },
    waiting = rows.count { it.stage == ImportRowStage.WAITING },
)

/** Indexes of rows eligible for the retry CTA; retry re-imports exactly this subset via the same batch API. */
fun failedRowIndexes(rows: List<ImportRow>): List<Int> =
    rows.filter { it.stage == ImportRowStage.FAILED }.map { it.index }

/** Builds a row from a per-item outcome; [preExisting] identities mark “已在保管库中” as REUSED. */
fun importRowFor(
    index: Int,
    displayName: String,
    sourceIdentity: String,
    outcome: BatchOutcome,
    preExisting: Set<String>,
): ImportRow = when (outcome) {
    is BatchOutcome.Imported -> ImportRow(
        index = index,
        displayName = displayName,
        sourceIdentity = sourceIdentity,
        stage = if (sourceIdentity in preExisting) ImportRowStage.REUSED else ImportRowStage.IMPORTED,
        photoId = outcome.photoId,
    )
    is BatchOutcome.Failed -> ImportRow(
        index = index,
        displayName = displayName,
        sourceIdentity = sourceIdentity,
        stage = ImportRowStage.FAILED,
        message = outcome.message,
    )
}

/**
 * UI-neutral per-item outcome the app maps storage results onto: a success (capture time always
 * present since the 2026-11-04 import-moment fallback) or a failure already rendered through
 * ErrorPresenter for the IMPORT
 * context. Storage's BatchImportOutcome carries a raw VaultResult; ErrorPresenter lives in core, so the
 * mapping can stay JVM-testable without the Room-backed module.
 */
sealed interface BatchOutcome {
    data class Imported(val photoId: String) : BatchOutcome
    data class Failed(val message: UserMessage) : BatchOutcome
}
