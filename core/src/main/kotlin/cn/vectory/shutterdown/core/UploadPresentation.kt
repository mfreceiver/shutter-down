// SPDX-License-Identifier: GPL-3.0-only
// M2 upload presentation: ItemState/CommitPhase → user text, failure table, sectioning, summaries. Pure JVM logic.
package cn.vectory.shutterdown.core

/** S10 upload failure codes (§S10) plus TARGET_CHANGED for the frozen-endpoint
 *  guard (server configVersion moved past the job's frozen value). */
enum class UploadFailureCode { AUTH, SHARE_OR_PATH, QUOTA, NETWORK, READBACK_MISMATCH, PREFLIGHT_CHANGED, STAGED_CHANGED, CAPABILITY, TARGET_CHANGED, REMOTE_BUSY, UNKNOWN }

/** Plain copy for a failure code; every message states what was preserved and whether retry is safe. */
data class UploadFailureText(val title: String, val body: String, val preserved: String, val retryable: Boolean)

fun uploadFailureText(code: UploadFailureCode, diagnostic: String? = null): UploadFailureText = when (code) {
    // 2026-11-05：三要素结构（阶段+状态码+建议动作）；core 层无 NTSTATUS，状态码段省略，
    // STATUS 细节在 platform/app 层的逐层文案中保留。
    UploadFailureCode.AUTH -> UploadFailureText("认证失败", "认证失败（会话建立）：请检查用户名或密码是否与 NAS 一致。上传使用已保存密码，请到「服务器」设置中保存正确密码。", "", true)
    UploadFailureCode.SHARE_OR_PATH -> UploadFailureText("共享或目录不可用", "共享或目录不可写或不存在。请检查 NAS 上的共享名与目录。", "", true)
    UploadFailureCode.QUOTA -> UploadFailureText("空间不足", "NAS 空间或配额不足。", "", true)
    UploadFailureCode.REMOTE_BUSY -> UploadFailureText("远端文件被占用", "NAS 报告文件被占用（共享冲突）。请稍后重试。", "", true)
    UploadFailureCode.NETWORK -> UploadFailureText("网络中断", "网络中断，可重试。", "", true)
    UploadFailureCode.READBACK_MISMATCH -> UploadFailureText("上传文件校验失败", "上传文件校验失败，请重试。", "远端未留下已完成文件", true)
    UploadFailureCode.PREFLIGHT_CHANGED -> UploadFailureText("照片已修改", "照片在排队期间被修改，请撤回后重新发送。", "", false)
    UploadFailureCode.STAGED_CHANGED -> UploadFailureText("上传文件已失效", "上传文件已失效，请撤回后重新发送。", "", true)
    UploadFailureCode.CAPABILITY -> UploadFailureText("NAS 不支持安全提交", "此 NAS 不支持安全提交。", "", false)
    UploadFailureCode.TARGET_CHANGED -> UploadFailureText("服务器配置已变更", "服务器配置已变更，请撤回后重新发送。", "", false)
    UploadFailureCode.UNKNOWN -> UploadFailureText("上传失败", diagnostic?.let { "上传失败（诊断码 $it）。" } ?: "上传失败。", "", true)
}

/** Classify a FAILED item from the reference committer's note conventions and Fake fault exception names.
 * 2026-11-05：只依据受控段（前缀 "io:"/"pump error:" 与异常类名/受控短语）——
 * failureNote 以 " | " 分隔类名段与自由文本 message，这里只取分隔符前的部分；无分隔符的
 * 受控 note（"read-back mismatch" 等）整条即受控段。自由文本 message 不再参与子串匹配。 */
fun classifyUploadFailure(item: UploadItem): UploadFailureCode {
    val note = item.note ?: return UploadFailureCode.UNKNOWN
    val controlled = note.substringBefore(" | ")
    return when {
        "adapter lacks" in controlled -> UploadFailureCode.CAPABILITY
        "服务器配置已变更" in controlled -> UploadFailureCode.TARGET_CHANGED
        "photo revision/lease changed" in controlled -> UploadFailureCode.PREFLIGHT_CHANGED
        "staged JPEG missing/changed" in controlled -> UploadFailureCode.STAGED_CHANGED
        "read-back mismatch" in controlled -> UploadFailureCode.READBACK_MISMATCH
        "io:" in controlled -> when {
            // 2026-11-03：解密/认证边界的漂移拒绝（TargetDriftIOException）不是网络
            // 故障——与 guardEndpointFrozen 同判 TARGET_CHANGED，避免误导为"网络中断，可重试"。
            "TargetDrift" in controlled -> UploadFailureCode.TARGET_CHANGED
            "AuthFault" in controlled -> UploadFailureCode.AUTH
            "ShareOrPathFault" in controlled -> UploadFailureCode.SHARE_OR_PATH
            "PartAbsent" in controlled -> UploadFailureCode.SHARE_OR_PATH
            "QuotaFault" in controlled -> UploadFailureCode.QUOTA
            // 2026-12-01：STATUS_SHARING_VIOLATION 是远端文件占用，不是网络中断。
            "SharingConflict" in controlled -> UploadFailureCode.REMOTE_BUSY
            else -> UploadFailureCode.NETWORK
        }
        else -> UploadFailureCode.UNKNOWN
    }
}

/** Row status for the upload detail. A verified upload says nothing about local file removal. */
enum class UploadItemStatus {
    QUEUED, PREPARED, TRANSFERRING, VERIFYING, INTERRUPTED, VERIFIED, VERIFIED_TIME_UNKNOWN,
    CONFLICT, RECONCILE, FAILED, SKIPPED,
}

fun presentItem(item: UploadItem, uploading: Boolean = false, verifying: Boolean = false): UploadItemStatus =
    when (item.state) {
        ItemState.QUEUED -> UploadItemStatus.QUEUED
        ItemState.STAGED -> UploadItemStatus.PREPARED
        ItemState.TRANSFERRING -> when {
            verifying -> UploadItemStatus.VERIFYING
            uploading -> UploadItemStatus.TRANSFERRING
            else -> UploadItemStatus.INTERRUPTED
        }
        ItemState.SUCCEEDED -> UploadItemStatus.VERIFIED
        ItemState.COMMITTED_TIME_UNKNOWN -> UploadItemStatus.VERIFIED_TIME_UNKNOWN
        ItemState.CONFLICT_WAITING -> UploadItemStatus.CONFLICT
        ItemState.RECONCILIATION_REQUIRED -> UploadItemStatus.RECONCILE
        ItemState.FAILED -> UploadItemStatus.FAILED
        ItemState.SKIPPED -> UploadItemStatus.SKIPPED
    }

data class UploadVerificationSummary(val verified: Int, val localCopiesForManualHandling: Int)

/** S10 detail sections in display order: needs-you first, terminal sections last. */
enum class UploadSection { NEEDS_YOU, RUNNING, FAILED, DONE, SKIPPED }

fun uploadSectionOf(item: UploadItem): UploadSection = when (item.state) {
    ItemState.CONFLICT_WAITING, ItemState.RECONCILIATION_REQUIRED -> UploadSection.NEEDS_YOU
    ItemState.QUEUED, ItemState.STAGED, ItemState.TRANSFERRING -> UploadSection.RUNNING
    ItemState.FAILED -> UploadSection.FAILED
    ItemState.SUCCEEDED, ItemState.COMMITTED_TIME_UNKNOWN -> UploadSection.DONE
    ItemState.SKIPPED -> UploadSection.SKIPPED
}

/** 2026-11-05（同目标合单）：项是否"未结"——与 [UploadJobCounts.unresolved] 同一口径（phase 为
 *  RENAME_ISSUED 未决提交，或状态在下列未终态集合）。任务只要有任一未结项就算"未完成"，新选
 *  照片可追加进该任务（见 [UploadQueuePort.createJob] 的合并语义与 [UploadQueueStore.appendToJobTxn]）。 */
fun itemUnresolved(item: UploadItem): Boolean =
    item.phase == CommitPhase.RENAME_ISSUED || item.state in UNRESOLVED_ITEM_STATES

private val UNRESOLVED_ITEM_STATES = setOf(
    ItemState.QUEUED, ItemState.STAGED, ItemState.TRANSFERRING, ItemState.FAILED,
    ItemState.CONFLICT_WAITING, ItemState.RECONCILIATION_REQUIRED, ItemState.COMMITTED_TIME_UNKNOWN,
)

/** Non-empty sections only, in display order: needs-you first, terminal sections last. */
fun uploadSections(items: List<UploadItem>): Map<UploadSection, List<UploadItem>> =
    UploadSection.entries.associateWith { section -> items.filter { uploadSectionOf(it) == section } }
        .filterValues { it.isNotEmpty() }

/** Header counts for S10 / the tasks list. */
fun summarizeJob(items: List<UploadItem>): UploadJobCounts =
    items.groupBy { uploadSectionOf(it) }.let { sections ->
        UploadJobCounts(
            total = items.size,
            needsYou = sections[UploadSection.NEEDS_YOU]?.size ?: 0,
            running = sections[UploadSection.RUNNING]?.size ?: 0,
            failed = sections[UploadSection.FAILED]?.size ?: 0,
            done = items.count { it.state == ItemState.SUCCEEDED },
            verifiedTimeUnknown = items.count { it.state == ItemState.COMMITTED_TIME_UNKNOWN },
            skipped = sections[UploadSection.SKIPPED]?.size ?: 0,
            unresolved = items.count { it.phase == CommitPhase.RENAME_ISSUED || it.state in setOf(
                ItemState.QUEUED, ItemState.STAGED, ItemState.TRANSFERRING, ItemState.FAILED,
                ItemState.CONFLICT_WAITING, ItemState.RECONCILIATION_REQUIRED, ItemState.COMMITTED_TIME_UNKNOWN,
            ) },
            // 2026-11-03：与 runJob 同源的可推进计数（待用户项不推进；FAILED 由
            // UI「上传」入口自动重试，见 failedAutoRetryable，不在此计数）。
            startable = items.count { it.state in setOf(ItemState.QUEUED, ItemState.STAGED, ItemState.TRANSFERRING) },
            transferring = items.count { it.state == ItemState.TRANSFERRING },
            // 已定论失败（FAILED 且 phase≠RENAME_ISSUED）——历史区/上区卡片门控口径：仅剩此类
            // 失败项的任务才进历史；FAILED+RENAME_ISSUED 提交结果未决，重试成功走完成路径、
            // 转待核对回到上区，均不进历史。
            failedSettled = items.count { it.state == ItemState.FAILED && it.phase != CommitPhase.RENAME_ISSUED },
            // 2026-11-04：「上传」入口自动重试的失败口径 = 全部 FAILED（含 RENAME_ISSUED
            // 未决提交——走引擎 recoverAfterRenameIssued 安全恢复，证明不了归属转 RECONCILIATION_REQUIRED
            // 人工核对，不冒认不覆盖；COMMITTED 形态不可达，一并放开）。
            failedAutoRetryable = items.count { it.state == ItemState.FAILED },
        )
    }
