// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.VaultResult
import cn.vectory.shutterdown.storage.VaultRepository
import org.junit.Assert.assertEquals
import org.junit.Test

class DeletePhotoDispositionTest {
    @Test fun `successful deletion closes detail`() {
        assertEquals(DeletePhotoDisposition.Deleted, deletePhotoDisposition(VaultResult.Success(Unit)))
    }

    @Test fun `pending cleanup closes detail with pending message`() {
        assertEquals(DeletePhotoDisposition.CleanupPending, deletePhotoDisposition(VaultResult.Failure("CLEANUP_PENDING")))
    }

    // 2026-11-04 术语统一：照片已逻辑删除，清理细节（是否延迟到下次启动）不向用户展示，统一为「已删除」。
    @Test fun `retry reports plain deleted regardless of cleanup detail`() {
        fun report(considered: Int, cleaned: Int) = VaultResult.Success(
            VaultRepository.CleanupSweepReport(considered, cleaned, considered - cleaned, emptyList()))
        assertEquals("已删除", deleteCleanupRetryMessage(report(1, 1)))
        assertEquals("已删除", deleteCleanupRetryMessage(report(0, 0)))
        assertEquals("已删除", deleteCleanupRetryMessage(report(1, 0)))
        assertEquals("已删除", deleteCleanupRetryMessage(VaultResult.Failure("IO")))
    }

    @Test fun `rejection preserves the repository reason`() {
        val reason = "照片仍有未完成的上传任务，暂时不能删除"
        assertEquals(DeletePhotoDisposition.Rejected(reason), deletePhotoDisposition(VaultResult.Rejected(reason)))
    }

    @Test fun `other failures remain errors`() {
        assertEquals(DeletePhotoDisposition.Failed, deletePhotoDisposition(VaultResult.Failure("IO_ERROR")))
    }
}
