// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exhaustive per §5: 6 AssetInspection codes × import/edit contexts,
 * 5 VaultResult variant fallbacks. Asserts user-visible text never leaks the free-form reason,
 * sensitive material, or any suggestion to clear app data.
 */
class ErrorPresenterTest {

    private val sensitiveReason = "secret-token file:///storage/emulated/0/DCIM/host.example.com/path pwd=hunter2"
    private val contexts = OperationContext.entries.toList()

    private fun visible(m: UserMessage): String = m.title + "\n" + m.body + "\n" + (m.preserved ?: "")

    private fun assertClean(m: UserMessage, vararg leaks: String) {
        val text = visible(m)
        leaks.forEach { leak -> assertFalse("leaked [$leak] in [$text]", leak in text) }
        assertFalse("must not suggest clearing data", "清除数据" in text)
        assertFalse("must not suggest uninstalling", "卸载" in text)
        assertFalse("must not leak URI", "://" in text)
        assertFalse("must not leak path", "/" in text.replace("：", ":"))
    }

    // ---- 6 AssetInspection codes × 2 contexts ----------------------------------------------

    @Test
    fun formatUnsupportedPerContext() = checkCode(AssetInspectionReason.IMAGE_FORMAT_UNSUPPORTED)

    @Test
    fun resourceLimitPerContext() = checkCode(AssetInspectionReason.IMAGE_INSPECTION_RESOURCE_LIMIT)

    @Test
    fun orientationUnprovenPerContext() = checkCode(AssetInspectionReason.IMAGE_ORIENTATION_UNPROVEN)

    @Test
    fun metadataUnprovenPerContext() = checkCode(AssetInspectionReason.IMAGE_METADATA_UNPROVEN)

    @Test
    fun decodeUnprovenPerContext() = checkCode(AssetInspectionReason.IMAGE_DECODE_UNPROVEN)

    @Test
    fun dataInvalidPerContext() = checkCode(AssetInspectionReason.IMAGE_DATA_INVALID)

    private fun checkCode(code: AssetInspectionReason) {
        contexts.forEach { context ->
            val result = AssetInspectionException(code).asVaultResult()
            val message = result.toUserMessage(context)
            assertClean(message, code.name, sensitiveReason)
            assertTrue("context-specific body expected for $code/$context: ${message.body}", message.body.length > 6)
            assertEquals(code.name, message.diagnosticCode)
            assertEquals(
                if (code == AssetInspectionReason.IMAGE_DATA_INVALID) UserMessageSeverity.ERROR else UserMessageSeverity.NEUTRAL,
                message.severity,
            )
            assertFalse(message.retryable)
            // Preservation wording differs by context and is always present for refusals.
            assertTrue(message.preserved != null)
            val expectedPreserved = when (context) {
                OperationContext.IMPORT -> "未导入，相册原片未改动"
                OperationContext.EDIT -> "原图未修改，本地副本保留"
                OperationContext.SOURCE_DELETE -> "私有副本保留；无法确认相册原片是否已删除"
                OperationContext.UPLOAD -> "本机照片与上传记录保留"
                OperationContext.CLEANUP -> "未物理删除任何文件；上传成功时间未知的项不进入清理"
            }
            assertTrue(
                "preserved must match context for $code/$context: ${message.preserved}",
                message.preserved == expectedPreserved,
            )
        }
    }

    @Test
    fun inspectionFallbackCopyIsNeutralForUploadAndCleanup() {
        val result = AssetInspectionException(AssetInspectionReason.IMAGE_FORMAT_UNSUPPORTED).asVaultResult()
        assertEquals("当前无法处理此照片，未上传。", result.toUserMessage(OperationContext.UPLOAD).body)
        assertEquals("当前无法处理此照片，未进入清理。", result.toUserMessage(OperationContext.CLEANUP).body)
    }

    // ---- 5 VaultResult variant fallbacks ----------------------------------------------------

    @Test
    fun successIsNeutralWithoutPreservation() {
        contexts.forEach { context ->
            val m = VaultResult.Success(Unit).toUserMessage(context)
            assertEquals(UserMessageSeverity.NEUTRAL, m.severity)
            assertEquals(null, m.preserved)
            assertClean(m)
        }
    }

    @Test
    fun unsupportedFallbackIsNeutralNonRetryable() {
        contexts.forEach { context ->
            val m = VaultResult.Unsupported(sensitiveReason).toUserMessage(context)
            assertClean(m, sensitiveReason)
            assertEquals(UserMessageSeverity.NEUTRAL, m.severity)
            assertFalse(m.retryable)
            assertTrue(m.body.contains("不支持"))
            assertEquals(sensitiveReason.take(64), m.diagnosticCode)
        }
    }

    @Test
    fun needsValidationFallbackIsNeutralStop() {
        contexts.forEach { context ->
            val m = VaultResult.NeedsValidation(sensitiveReason).toUserMessage(context)
            assertClean(m, sensitiveReason)
            assertEquals(UserMessageSeverity.NEUTRAL, m.severity)
            assertEquals("当前无法执行此操作。", m.body)
        }
    }

    @Test
    fun rejectedFallbackIsErrorRetryable() {
        contexts.forEach { context ->
            val m = VaultResult.Rejected(sensitiveReason).toUserMessage(context)
            assertClean(m, sensitiveReason)
            assertEquals(UserMessageSeverity.ERROR, m.severity)
            assertTrue(m.retryable)
        }
    }

    @Test
    fun failureKnownCodesHaveSpecificCopy() {
        contexts.forEach { context ->
            val ioCodec = VaultResult.Failure("IMAGE_IO_OR_CODEC_FAILURE").toUserMessage(context)
            assertTrue(ioCodec.body.contains("解码"))
            val biometric = VaultResult.Failure("BIOMETRIC_PROMPT_START_FAILED").toUserMessage(context)
            assertTrue(biometric.body.contains("解锁"))
            val full = VaultResult.Failure("SQLiteFullException").toUserMessage(context)
            assertTrue(full.body.contains("存储空间"))
            assertClean(ioCodec); assertClean(biometric); assertClean(full)
        }
    }

    @Test
    fun failureUnknownCodeShowsRedactedDiagnosticOnlyInBodyTail() {
        contexts.forEach { context ->
            val m = VaultResult.Failure("SomeWeirdCode").toUserMessage(context)
            assertEquals(UserMessageSeverity.ERROR, m.severity)
            assertTrue(m.retryable)
            assertTrue("redacted diagnostic expected: ${m.body}", m.body.contains("SomeWeirdCode"))
            assertClean(m)
        }
    }
}
