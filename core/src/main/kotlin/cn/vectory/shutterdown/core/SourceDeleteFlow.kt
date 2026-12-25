// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

/**
 * S5 source-delete pure UI logic (§S5)。2026-11-04：
 * 应用只负责把系统删除授权请求发出去——发出后本应用任务即完成，lease 只保护 prepare→launch
 * 窗口，不跟踪系统结果，没有"重新检测 / 放弃"出口（旧 light-G2 出口与结果文案已随死代码移除）。
 *
 * All functions are pure; the ViewModel/screens map them onto Compose state.
 *
 * 2026-11-03：删除原片直通——只有结构性不可删（非 MediaStore 条目等系统 API
 * 根本删不到）与真实并发保护（正在处理 / 删除请求在途 / 已移动 / 上传完成保留态 / 无来源标识）
 * 会挡删除；用户选中的原片全部直接发起系统删除请求，不做删除前字节比对，也不向用户展示任何
 * 核实类提示。
 */

/** Why one photo cannot enter a source-delete request right now (Review 的不可删原因). */
enum class SourceDeleteIneligibleReason {
    /**
     * The identity is not a MediaStore image item (e.g. a picker/document URI): the system delete
     * request API cannot address it, so this is a platform limit, not a policy of ours.
     */
    SOURCE_NOT_MEDIASTORE,
    /** Another open private journal (upload/cleanup/…) still needs this photo. */
    PROTECTED_IN_FLIGHT,
    /** A SOURCE_DELETE_UI request is already in flight for this photo. */
    DELETE_IN_FLIGHT,
    /** The source was already confirmed removed; a second delete request is pointless. */
    ALREADY_MOVED,
    /** Uploaded-and-retained photos are read-only until handled. */
    ARCHIVED,
    /** Logically deleted photos are hidden from the active view. */
    LOGICALLY_DELETED,
    /** No persisted source identity; nothing the system could delete. */
    NO_SOURCE_IDENTITY,
}

fun SourceDeleteIneligibleReason.userText(): String = when (this) {
    SourceDeleteIneligibleReason.SOURCE_NOT_MEDIASTORE -> "来源不是相册条目，系统删除不到它"
    SourceDeleteIneligibleReason.PROTECTED_IN_FLIGHT -> "照片正在处理中"
    SourceDeleteIneligibleReason.DELETE_IN_FLIGHT -> "删除请求正在发起"
    SourceDeleteIneligibleReason.ALREADY_MOVED -> "已删除"
    SourceDeleteIneligibleReason.ARCHIVED -> "此照片当前不可删除原片"
    SourceDeleteIneligibleReason.LOGICALLY_DELETED -> "此照片已从整理页移除"
    SourceDeleteIneligibleReason.NO_SOURCE_IDENTITY -> "没有可定位的相册来源"
}

/** One Review row: eligible (reason == null) or ineligible with a stable reason. */
data class SourceDeleteReviewRow(
    val photoId: String,
    val originalName: String,
    val sourceIdentity: String,
    val reason: SourceDeleteIneligibleReason?,
)

data class SourceDeleteReview(
    val eligible: List<SourceDeleteReviewRow>,
    val ineligible: List<SourceDeleteReviewRow>,
)

/**
 * Pure shape check for `content://media/<volume>/images/media/<id>`; the delete-request API only
 * accepts these. Mirrors the platform's own canonical check without depending on android.net.Uri.
 */
object SourceIdentityRules {
    fun isMediaStoreImage(uri: String): Boolean {
        if (!uri.startsWith("content://")) return false
        if ('?' in uri || '#' in uri) return false
        val rest = uri.removePrefix("content://")
        val segments = rest.split('/')
        if (segments.size != 5) return false
        val authority = segments[0]
        val volume = segments[1]
        val id = segments[4]
        return authority == "media" &&
            volume.matches(Regex("""^[A-Za-z0-9_-]+$""")) &&
            segments[2] == "images" && segments[3] == "media" &&
            id.matches(Regex("""^\d+$""")) && id.toLongOrNull()?.let { it > 0 } == true
    }
}

object SourceDeleteFlow {
    /** Review 警示卡（2026-11-03 直通语义）：只说明范围与不可恢复，无任何核实类措辞。 */
    fun reviewWarning(count: Int): String =
        "将从相册删除 $count 张原片，此操作不可恢复。应用内私有副本不随这次删除。系统会弹出确认窗口，由你最终决定。"

    /**
     * Splits photos into eligible/ineligible Review rows. Eligibility mirrors the repository's
     * prepareSourceDelete preconditions plus the design rules: a persisted MediaStore identity,
     * ACTIVE library state, no other lease, no delete request in flight, and not already MOVED.
     * DENIED / UNAVAILABLE rows may re-request. 导入证据不参与判断（直通语义）。
     */
    fun reviewEligibility(photos: List<Photo>, protectedIds: Set<String>): SourceDeleteReview {
        val eligible = ArrayList<SourceDeleteReviewRow>()
        val ineligible = ArrayList<SourceDeleteReviewRow>()
        photos.forEach { photo ->
            val row = SourceDeleteReviewRow(
                photo.id, photo.originalName, photo.sourceIdentity,
                reason = ineligibilityOf(photo, protectedIds),
            )
            if (row.reason == null) eligible += row else ineligible += row
        }
        return SourceDeleteReview(eligible, ineligible)
    }

    fun ineligibilityOf(photo: Photo, protectedIds: Set<String>): SourceDeleteIneligibleReason? = when {
        photo.sourceIdentity.isBlank() -> SourceDeleteIneligibleReason.NO_SOURCE_IDENTITY
        !SourceIdentityRules.isMediaStoreImage(photo.sourceIdentity) -> SourceDeleteIneligibleReason.SOURCE_NOT_MEDIASTORE
        photo.deletedAt != null -> SourceDeleteIneligibleReason.LOGICALLY_DELETED
        photo.libraryState != LibraryState.ACTIVE -> SourceDeleteIneligibleReason.ARCHIVED
        photo.sourceDeleteState == SourceDeleteState.MOVED -> SourceDeleteIneligibleReason.ALREADY_MOVED
        photo.sourceDeleteState == SourceDeleteState.PENDING_REQUEST || photo.activeLease == LeaseKind.SOURCE_DELETE_UI ->
            SourceDeleteIneligibleReason.DELETE_IN_FLIGHT
        photo.id in protectedIds || photo.activeLease != null -> SourceDeleteIneligibleReason.PROTECTED_IN_FLIGHT
        else -> null
    }

}
