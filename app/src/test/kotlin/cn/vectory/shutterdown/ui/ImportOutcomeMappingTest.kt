// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.Asset
import cn.vectory.shutterdown.core.Fingerprint
import cn.vectory.shutterdown.core.ImportRowStage
import cn.vectory.shutterdown.core.LibraryState
import cn.vectory.shutterdown.core.Photo
import cn.vectory.shutterdown.core.SourceDeleteState
import cn.vectory.shutterdown.core.SourceEvidence
import cn.vectory.shutterdown.core.VaultResult
import cn.vectory.shutterdown.core.importRowFor
import cn.vectory.shutterdown.storage.BatchImportOutcome
import java.io.File
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM test for the G1 wiring: storage BatchImportOutcome -> core BatchOutcome -> ImportRow, including the
 * ErrorPresenter IMPORT-context message and the fixed preservation statement on failures.
 */
class ImportOutcomeMappingTest {

    private fun photo(id: String): Photo {
        val asset = Asset(id, File("/tmp/$id"), "image/jpeg", 4, 3, 1, Fingerprint("sha-$id", 1))
        return Photo(id, 0, asset, null, "$id.jpg", "identity-$id", null, false, null,
            LibraryState.ACTIVE, SourceEvidence.UNVERIFIED, SourceDeleteState.NOT_ELIGIBLE, Instant.EPOCH, null)
    }

    // 2026-11-04：缺 EXIF 拍摄时间以导入时刻兜底，导入行不再携带“待补录”状态。
    @Test fun `imported outcome maps without a backfill-pending state`() {
        val outcome = BatchImportOutcome.Imported("identity-a", "a.jpg", photo("a"))
        val row = importRowFor(0, "a.jpg", "identity-a", outcome.toBatchOutcome(), preExisting = emptySet())
        assertEquals(ImportRowStage.IMPORTED, row.stage)
        assertEquals("a", row.photoId)
    }

    @Test fun `failed outcome maps through ErrorPresenter import context`() {
        val outcome = BatchImportOutcome.Failed("identity-b", "b.jpg", VaultResult.Failure("IMAGE_IO_OR_CODEC_FAILURE"))
        val mapped = outcome.toBatchOutcome()
        val row = importRowFor(1, "b.jpg", "identity-b", mapped, preExisting = emptySet())
        assertEquals(ImportRowStage.FAILED, row.stage)
        assertEquals("导入失败", row.message?.title)
        assertEquals("读取或解码失败，可重试。", row.message?.body)
        assertEquals("IMAGE_IO_OR_CODEC_FAILURE", row.message?.diagnosticCode)
        assertEquals("未导入，相册原片未改动", row.failurePreservedNote)
        assertTrue(row.message!!.retryable)
    }

    @Test fun `pre-existing identity downgrades imported to reused`() {
        val outcome = BatchImportOutcome.Imported("identity-c", "c.jpg", photo("c"))
        val row = importRowFor(2, "c.jpg", "identity-c", outcome.toBatchOutcome(), preExisting = setOf("identity-c"))
        assertEquals(ImportRowStage.REUSED, row.stage)
    }
}
