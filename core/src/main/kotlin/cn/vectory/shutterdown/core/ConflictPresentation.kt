// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

/**
 * S11/S12 冲突与归属核对的纯展示逻辑。
 *
 * 决策枚举见 [ConflictDecision]：本轮允许的动作是 Rename（CRC32 改名，唯一例外路径，见
 * 不变量 3）、Replace（GUARDED_REPLACE 逐张确认，绝不批量）、Skip、Later；S12 归属核对
 * 只允许 Recheck（重查）与 Abandon（跳过，保持未上传），不提供人工认领。
 */
object ConflictPresentation {

    /** S11 单项选项可用性。 */
    data class OptionState(val enabled: Boolean, val disabledReason: String? = null)

    data class ConflictOptions(
        val rename: OptionState,
        val replace: OptionState,
    )

    fun conflictOptions(
        item: UploadItem,
        capabilities: Set<RemoteCapability>,
    ): ConflictOptions {
        val renameDisabled =
            if (item.crcRenamed) "改名后的名字也已存在，请选择替换或跳过" else null
        val replaceDisabled =
            if (RemoteCapability.GUARDED_REPLACE !in capabilities) {
                "此 NAS 不支持替换，请改名或跳过"
            } else null
        return ConflictOptions(
            rename = OptionState(renameDisabled == null, renameDisabled),
            replace = OptionState(replaceDisabled == null, replaceDisabled),
        )
    }

    /** 改名候选名：`<计划名去 .jpg>-CRC32.jpg`（不变量 3 唯一例外路径）。 */
    fun crcRenameCandidate(item: UploadItem): String? {
        val staged = item.staged ?: return null
        if (item.crcRenamed) return null
        return UploadCommitter.crcName(item.plannedName, staged.crc32)
    }

    /** S11 替换确认文案；sizeBytes/lastWrite 为远端快照信息，缺失时省略括注。替换前会重新校验
     *  远端内容自本次确认以来未变（决策窗口指纹 + 覆盖句柄上的身份核对），变了则回到冲突确认。
     *  知情告知（2026-11-03 残留窗口取舍）：校验以最后检查时刻为准——确认之后、替换执行
     *  之前若他人又修改了远端文件，该未确认的修改将被覆盖（毫秒级~网络级窗口，已作为设计前提
     *  接受，不在协议层闭合）。 */
    fun replaceConfirmText(
        remoteName: String,
        sizeBytes: Long?,
        lastWriteText: String?,
    ): String {
        val detail =
            buildList {
                sizeBytes?.let { add("${it} 字节") }
                lastWriteText?.let { add("修改于 $it") }
            }.joinToString("，")
        val paren = if (detail.isEmpty()) "" else "（$detail）"
        return "用本次照片替换 NAS 上的 $remoteName$paren？将覆盖远端同名文件（已校验内容未变）；旧文件将被覆盖，无法恢复。" +
            "覆盖以最后检查时刻为准，期间若他人修改远端文件，将覆盖该修改。"
    }

    /** S11 批量计划：仅"全部改名/全部跳过"，替换绝不批量。 */
    data class BatchPlan(
        val renameIds: List<String>,
        val skipIds: List<String>,
        val confirmText: String,
    )

    fun batchPlan(items: List<UploadItem>): BatchPlan {
        val conflicts = items.filter { it.state == ItemState.CONFLICT_WAITING }
        val renamable = conflicts.filter { !it.crcRenamed }.map { it.id }
        val skippable = conflicts.map { it.id }
        return BatchPlan(
            renameIds = renamable,
            skipIds = skippable,
            confirmText = "将改名 ${renamable.size} 项、跳过 ${skippable.size} 项（替换需逐张确认）",
        )
    }

    /** S12 固定文案：内容相同不等于归属相同。 */
    fun reconcileExplanation(remoteName: String): String =
        "无法确认 NAS 上 $remoteName 的上传结果。请重新检查或跳过。"

    /** S12 核对证据（哈希/长度/计划名等）。 */
    data class ReconcileEvidence(
        val plannedName: String,
        val finalName: String,
        val sha256Prefix: String?,
        val lengthBytes: Long?,
        val partFileId: String?,
        val note: String?,
    )

    fun reconcileEvidence(item: UploadItem): ReconcileEvidence =
        ReconcileEvidence(
            plannedName = item.plannedName,
            finalName = item.finalOutputName,
            sha256Prefix = item.staged?.fingerprint?.sha256?.take(8),
            lengthBytes = item.staged?.fingerprint?.length,
            partFileId = item.partFileId,
            note = item.note,
        )
}
