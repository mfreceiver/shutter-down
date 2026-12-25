// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

/**
 * Error presentation per §5. Known AssetInspection codes get specific copy;
 * free-form `reason` text from VaultRepository is NEVER shown to users (it is English, unstable, and may
 * echo internals). `diagnosticCode` is a redacted code for a collapsible "诊断信息" section, never inline.
 */
enum class OperationContext { IMPORT, EDIT, SOURCE_DELETE, UPLOAD, CLEANUP }

enum class UserMessageSeverity { NEUTRAL, ERROR }

data class UserMessage(
    val title: String,
    val body: String,
    /** What survived this refusal/failure, e.g. "未导入，相册原片未改动". Null for Success. */
    val preserved: String?,
    val severity: UserMessageSeverity,
    val retryable: Boolean,
    val diagnosticCode: String? = null,
)

fun VaultResult<*>.toUserMessage(context: OperationContext): UserMessage = ErrorPresenter.toUserMessage(this, context)

object ErrorPresenter {
    fun toUserMessage(result: VaultResult<*>, context: OperationContext): UserMessage = when (result) {
        is VaultResult.Success -> success(context)
        is VaultResult.Unsupported -> byInspectionCodeOr(context, result.reason) { genericUnsupported(context, result.reason) }
        is VaultResult.NeedsValidation -> byInspectionCodeOr(context, result.reason) { genericNeedsValidation(context, result.reason) }
        is VaultResult.Rejected -> byInspectionCodeOr(context, result.reason) { genericRejected(context, result.reason) }
        is VaultResult.Failure -> failure(context, result)
    }

    private fun success(context: OperationContext): UserMessage = UserMessage(
        title = when (context) {
            OperationContext.IMPORT -> "已导入"
            OperationContext.EDIT -> "已保存"
            OperationContext.SOURCE_DELETE -> "已记录"
            OperationContext.UPLOAD -> "已开始"
            OperationContext.CLEANUP -> "清理检查完成"
        },
        body = when (context) {
            OperationContext.IMPORT -> "照片已导入本机。"
            OperationContext.EDIT -> ""
            // G2 light semantics: never claim the system deletion itself succeeded.
            OperationContext.SOURCE_DELETE -> "删除请求结果已记录；结果以逐张状态为准。"
            OperationContext.UPLOAD -> "上传任务已创建。"
            // Amended invariant 5: cleanup flips the logical state of confirmed-uploaded entries.
            OperationContext.CLEANUP -> "已确认上传成功的项进入清理。"
        },
        preserved = null,
        severity = UserMessageSeverity.NEUTRAL,
        retryable = false,
    )

    /** Preservation statement by context; every refusal/failure ends with what was kept. */
    private fun preservation(context: OperationContext): String = when (context) {
        OperationContext.IMPORT -> "未导入，相册原片未改动"
        OperationContext.EDIT -> "原图未修改，本地副本保留"
        // After a system callback, a failed completeSourceDelete cannot promise the
        // original is untouched; only the private copy is guaranteed kept.
        OperationContext.SOURCE_DELETE -> "私有副本保留；无法确认相册原片是否已删除"
        OperationContext.UPLOAD -> "本机照片与上传记录保留"
        OperationContext.CLEANUP -> "未物理删除任何文件；上传成功时间未知的项不进入清理"
    }

    /** Known 6-code mapping (§5.1). Falls back when reason is not a stable code. */
    private fun byInspectionCodeOr(
        context: OperationContext,
        reason: String,
        fallback: () -> UserMessage,
    ): UserMessage {
        val code = AssetInspectionReason.entries.firstOrNull { it.name == reason } ?: return fallback()
        val preserved = preservation(context)
        fun cannotTitle(context: OperationContext): String = when (context) {
            OperationContext.IMPORT -> "无法导入"
            OperationContext.EDIT -> "无法完成操作"
            OperationContext.SOURCE_DELETE -> "无法发起删除"
            OperationContext.UPLOAD -> "无法上传"
            OperationContext.CLEANUP -> "无法清理"
        }
        fun message(importBody: String, editBody: String, severity: UserMessageSeverity,
                    uploadBody: String = "当前无法处理此照片，未上传。") = UserMessage(
            title = when {
                // The upload-side direction gate is not a failure of the photo: it is vaulted and actionable.
                context == OperationContext.UPLOAD && code == AssetInspectionReason.IMAGE_ORIENTATION_UNPROVEN -> "方向待确认"
                else -> cannotTitle(context)
            },
            body = when (context) {
                OperationContext.IMPORT -> importBody
                OperationContext.EDIT -> editBody
                OperationContext.SOURCE_DELETE -> "当前无法发起删除，请稍后重试。"
                OperationContext.UPLOAD -> uploadBody
                OperationContext.CLEANUP -> "当前无法处理此照片，未进入清理。"
            },
            preserved = preserved,
            severity = severity,
            retryable = false,
            diagnosticCode = code.name,
        )
        return when (code) {
            AssetInspectionReason.IMAGE_FORMAT_UNSUPPORTED -> message(
                "暂不支持此图片格式。", "此格式暂不支持编辑。", UserMessageSeverity.NEUTRAL)
            AssetInspectionReason.IMAGE_INSPECTION_RESOURCE_LIMIT -> message(
                "图片过大，超出本机可安全处理的范围。", "图片过大，暂不能在本机编辑。", UserMessageSeverity.NEUTRAL)
            AssetInspectionReason.IMAGE_ORIENTATION_UNPROVEN -> message(
                "方向待确认，已收纳。", "无法确认方向，已停止。", UserMessageSeverity.NEUTRAL,
                // Orientation is not an upload gate; do not tell the user to
                // confirm direction "before uploading".
                uploadBody = "该照片方向待确认，未上传。可在编辑中调整方向。")
            AssetInspectionReason.IMAGE_METADATA_UNPROVEN -> message(
                "无法可靠读取图片信息（如拍摄时间、尺寸），已停止导入。", "无法可靠读取图片信息，已停止保存。", UserMessageSeverity.NEUTRAL)
            AssetInspectionReason.IMAGE_DECODE_UNPROVEN -> message(
                "无法确认能完整解码此图片，已停止导入。", "无法确认完整解码，未保存。", UserMessageSeverity.NEUTRAL)
            AssetInspectionReason.IMAGE_DATA_INVALID -> message(
                "文件已损坏或不是有效图片。", "处理结果无效，未保存。", UserMessageSeverity.ERROR)
        }
    }

    private fun genericUnsupported(context: OperationContext, reason: String) = UserMessage(
        title = when (context) {
            OperationContext.IMPORT -> "无法导入"
            OperationContext.EDIT -> "无法完成操作"
            OperationContext.SOURCE_DELETE -> "无法发起删除"
            OperationContext.UPLOAD -> "无法上传"
            OperationContext.CLEANUP -> "无法清理"
        },
        body = "此照片或设备不支持该操作。",
        preserved = preservation(context),
        severity = UserMessageSeverity.NEUTRAL,
        retryable = false,
        diagnosticCode = reason.take(64),
    )

    private fun genericNeedsValidation(context: OperationContext, reason: String) = UserMessage(
        title = when (context) {
            OperationContext.IMPORT -> "无法导入"
            OperationContext.EDIT -> "无法完成操作"
            OperationContext.SOURCE_DELETE -> "无法发起删除"
            OperationContext.UPLOAD -> "无法上传"
            OperationContext.CLEANUP -> "无法清理"
        },
        body = "当前无法执行此操作。",
        preserved = preservation(context),
        severity = UserMessageSeverity.NEUTRAL,
        retryable = false,
        diagnosticCode = reason.take(64),
    )

    private fun genericRejected(context: OperationContext, reason: String) = UserMessage(
        title = "已拒绝",
        body = "状态已变化或受保护。",
        preserved = preservation(context),
        severity = UserMessageSeverity.ERROR,
        retryable = true,
        diagnosticCode = reason.take(64),
    )

    private fun failure(context: OperationContext, result: VaultResult.Failure): UserMessage {
        val body = when (result.code) {
            "IMAGE_IO_OR_CODEC_FAILURE" -> "读取或解码失败，可重试。"
            "BIOMETRIC_PROMPT_START_FAILED" -> "无法启动解锁，请重试。"
            "SQLiteFullException", "IOException" -> "存储空间不足或写入失败，原图与旧处理版保留。"
            else -> "操作失败（诊断码 ${result.code.take(64)}）。"
        }
        return UserMessage(
            title = when (context) {
                OperationContext.IMPORT -> "导入失败"
                OperationContext.EDIT -> "操作失败"
                OperationContext.SOURCE_DELETE -> "删除流程失败"
                OperationContext.UPLOAD -> "上传失败"
                OperationContext.CLEANUP -> "清理检查失败"
            },
            body = body,
            preserved = if (result.code == "SQLiteFullException" || result.code == "IOException") null else preservation(context),
            severity = UserMessageSeverity.ERROR,
            retryable = true,
            diagnosticCode = result.code.take(64),
        )
    }
}
