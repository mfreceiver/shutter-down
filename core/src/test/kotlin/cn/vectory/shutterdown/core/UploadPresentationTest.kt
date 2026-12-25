// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UploadPresentationTest {

    private fun item(state: ItemState, phase: CommitPhase = CommitPhase.NONE, staged: StagedJpeg? = null, note: String? = null) =
        UploadItem(
            id = "ui-1", photoId = "p1", photoRevision = 1, target = TargetSnapshot("s1", "share", "dir", 1),
            plannedName = "2026-01-01 000000-1.jpg", finalOutputName = "2026-01-01 000000-1.jpg",
            staged = staged, state = state, phase = phase, attempt = 0, partFileId = null,
            crcRenamed = false, conflictSeen = null, replaceUnsupported = false, note = note,
        )

    @Test fun `all failure codes have user copy stating retryability`() {
        assertEquals(11, UploadFailureCode.entries.size)
        for (code in UploadFailureCode.entries) {
            val text = uploadFailureText(code)
            assertTrue("$code needs title", text.title.isNotBlank())
            assertTrue("$code needs body", text.body.isNotBlank())
        }
        // READBACK is the one failure that must state what the remote is left with.
        assertTrue(uploadFailureText(UploadFailureCode.READBACK_MISMATCH).preserved.isNotBlank())
        assertFalse(uploadFailureText(UploadFailureCode.PREFLIGHT_CHANGED).retryable)
        assertTrue(uploadFailureText(UploadFailureCode.NETWORK).retryable)
        assertFalse("TARGET_CHANGED needs a fresh job, not a silent retry", uploadFailureText(UploadFailureCode.TARGET_CHANGED).retryable)
        assertTrue("REMOTE_BUSY is a transient NAS sharing conflict", uploadFailureText(UploadFailureCode.REMOTE_BUSY).retryable)
        assertTrue("UNKNOWN carries diagnostic", uploadFailureText(UploadFailureCode.UNKNOWN, "io: X").body.contains("诊断码"))
    }

    @Test fun `notes classify to the documented nine codes`() {
        fun code(note: String?) = classifyUploadFailure(item(ItemState.FAILED, note = note))
        assertEquals(UploadFailureCode.CAPABILITY, code("adapter lacks [READ_BACK]"))
        assertEquals(UploadFailureCode.PREFLIGHT_CHANGED, code("photo revision/lease changed"))
        assertEquals(UploadFailureCode.STAGED_CHANGED, code("staged JPEG missing/changed; not regenerated silently"))
        assertEquals(UploadFailureCode.READBACK_MISMATCH, code("read-back mismatch"))
        assertEquals(UploadFailureCode.AUTH, code("io: RemoteAuthFaultIOException"))
        assertEquals(UploadFailureCode.SHARE_OR_PATH, code("io: RemoteShareOrPathFaultIOException"))
        assertEquals(UploadFailureCode.QUOTA, code("io: RemoteQuotaFaultIOException"))
        assertEquals(UploadFailureCode.NETWORK, code("io: SocketException"))
        assertEquals(UploadFailureCode.UNKNOWN, code(null))
        assertEquals(UploadFailureCode.UNKNOWN, code("mystery"))
    }

    @Test fun `detail status distinguishes verified uploads from uploads with unknown success time`() {
        assertEquals(UploadItemStatus.VERIFIED, presentItem(item(ItemState.SUCCEEDED, CommitPhase.COMMITTED)))
        assertEquals(UploadItemStatus.VERIFIED_TIME_UNKNOWN, presentItem(item(ItemState.COMMITTED_TIME_UNKNOWN, CommitPhase.COMMITTED)))
        assertEquals(UploadItemStatus.RECONCILE, presentItem(item(ItemState.RECONCILIATION_REQUIRED, CommitPhase.RENAME_ISSUED)))
        val transfer = item(ItemState.TRANSFERRING)
        assertEquals(UploadItemStatus.INTERRUPTED, presentItem(transfer))
        assertEquals(UploadItemStatus.TRANSFERRING, presentItem(transfer, uploading = true))
        assertEquals(UploadItemStatus.VERIFYING, presentItem(transfer, uploading = true, verifying = true))
    }

    @Test fun `unknown success time counts as verified and requires manual handling of the local copy`() {
        val unknown = item(ItemState.COMMITTED_TIME_UNKNOWN, CommitPhase.COMMITTED)
        assertEquals(UploadVerificationSummary(1, 1), summarizeJob(listOf(unknown)).verification)
        val items = listOf(
            unknown, item(ItemState.SUCCEEDED), item(ItemState.SKIPPED),
            item(ItemState.RECONCILIATION_REQUIRED, CommitPhase.RENAME_ISSUED), item(ItemState.FAILED),
        )
        assertEquals(UploadVerificationSummary(2, 1), summarizeJob(items).verification)
        assertEquals(0, summarizeJob(listOf(unknown)).startable)
        assertEquals(0, summarizeJob(listOf(unknown)).failedAutoRetryable)
    }

    @Test fun `sections and summary counts`() {
        val items = listOf(
            item(ItemState.CONFLICT_WAITING), item(ItemState.RECONCILIATION_REQUIRED),
            item(ItemState.QUEUED), item(ItemState.FAILED, note = "io: SocketException"),
            item(ItemState.SUCCEEDED), item(ItemState.COMMITTED_TIME_UNKNOWN), item(ItemState.SKIPPED),
        )
        val counts = summarizeJob(items)
        assertEquals(7, counts.total)
        assertEquals(2, counts.needsYou)
        assertEquals(1, counts.running)
        assertEquals(1, counts.failed)
        assertEquals(1, counts.done)
        assertEquals(1, counts.skipped)
        assertEquals(5, counts.unresolved)
        assertEquals(1, summarizeJob(listOf(item(ItemState.SKIPPED, CommitPhase.RENAME_ISSUED))).unresolved)
        // startable (2026-11-03): only the single QUEUED item here is runnable by runJob.
        assertEquals(1, counts.startable)
        // failedSettled: FAILED without a pending rename counts; FAILED+RENAME_ISSUED (outcome unknown) does not.
        assertEquals(1, counts.failedSettled)
        assertEquals(0, summarizeJob(listOf(item(ItemState.FAILED, CommitPhase.RENAME_ISSUED))).failedSettled)
        assertEquals(1, summarizeJob(listOf(item(ItemState.FAILED, CommitPhase.RENAME_ISSUED))).failed)
        assertTrue(counts.active)
        assertEquals(2, uploadSections(items).getValue(UploadSection.NEEDS_YOU).size)
    }

    // 2026-11-04：failedAutoRetryable（「上传」入口自动重试口径）= 全部 FAILED——含
    // FAILED+RENAME_ISSUED 未决提交（走引擎 recoverAfterRenameIssued 安全恢复）与 FAILED+COMMITTED
    // （不可达形态，一并放开）；与 failedSettled（历史门控口径）区分。
    @Test fun `failedAutoRetryable counts all failed items including rename issued`() {
        val items = listOf(
            item(ItemState.FAILED, note = "io: SocketException"),
            item(ItemState.FAILED, CommitPhase.RENAME_ISSUED),
            item(ItemState.FAILED, CommitPhase.COMMITTED),
            item(ItemState.QUEUED), item(ItemState.CONFLICT_WAITING),
            item(ItemState.RECONCILIATION_REQUIRED), item(ItemState.SUCCEEDED),
        )
        assertEquals(3, summarizeJob(items).failedAutoRetryable)
        assertEquals(1, summarizeJob(listOf(item(ItemState.FAILED, CommitPhase.RENAME_ISSUED))).failedAutoRetryable)
        assertEquals(0, summarizeJob(listOf(item(ItemState.CONFLICT_WAITING, CommitPhase.RENAME_ISSUED))).failedAutoRetryable)
    }

    // startable must mirror runJob's advanceable states (QUEUED/STAGED/TRANSFERRING) exactly —
    // the upload FAB eligibility uses it; unresolved deliberately keeps counting FAILED/
    // CONFLICT_WAITING/RECONCILIATION_REQUIRED/COMMITTED_TIME_UNKNOWN for presentation.
    @Test fun `startable counts only the states runJob can advance`() {
        val advanceable = listOf(item(ItemState.QUEUED), item(ItemState.STAGED), item(ItemState.TRANSFERRING))
        assertEquals(3, summarizeJob(advanceable).startable)
        val blocked = listOf(
            item(ItemState.FAILED, note = "io: SocketException"), item(ItemState.CONFLICT_WAITING),
            item(ItemState.RECONCILIATION_REQUIRED), item(ItemState.COMMITTED_TIME_UNKNOWN),
            item(ItemState.SUCCEEDED), item(ItemState.SKIPPED),
        )
        assertEquals(0, summarizeJob(blocked).startable)
        assertEquals("unresolved still reports the unresolved blocked ones", 4, summarizeJob(blocked).unresolved)
    }
}
