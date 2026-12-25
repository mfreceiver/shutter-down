// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class ConflictPresentationTest {

    private val fp = Fingerprint("a".repeat(64), 1234L)
    private val staged = StagedJpeg("up-1.jpg", fp, "deadbeef")
    private val target = TargetSnapshot("srv", "photos", "shutter", 1)

    private fun item(state: ItemState, crcRenamed: Boolean = false, finalName: String = "2026-01-01 000000-1.jpg") =
        UploadItem(
            id = "ui-1", photoId = "p1", photoRevision = 1, target = target,
            plannedName = "2026-01-01 000000-1.jpg", finalOutputName = finalName, staged = staged,
            state = state, phase = CommitPhase.PART_VERIFIED, crcRenamed = crcRenamed,
        )

    @Test fun `rename disabled once CRC name already used`() {
        val caps = REQUIRED_CAPABILITIES + RemoteCapability.GUARDED_REPLACE
        val ui = ConflictPresentation.conflictOptions(item(ItemState.CONFLICT_WAITING, crcRenamed = true), caps)
        assertFalse(ui.rename.enabled)
        assertEquals("改名后的名字也已存在，请选择替换或跳过", ui.rename.disabledReason)
        assertTrue(ui.replace.enabled)
    }

    @Test fun `replace disabled without GUARDED_REPLACE capability`() {
        val ui = ConflictPresentation.conflictOptions(item(ItemState.CONFLICT_WAITING), REQUIRED_CAPABILITIES)
        assertFalse(ui.replace.enabled)
        assertEquals("此 NAS 不支持替换，请改名或跳过", ui.replace.disabledReason)
        assertTrue(ui.rename.enabled)
        val guarded = ConflictPresentation.conflictOptions(
            item(ItemState.CONFLICT_WAITING),
            REQUIRED_CAPABILITIES + RemoteCapability.GUARDED_REPLACE,
        )
        assertTrue(guarded.replace.enabled)
    }

    @Test fun `crc rename candidate derived from planned name and staged crc32`() {
        assertEquals(
            "2026-01-01 000000-1-deadbeef.jpg",
            ConflictPresentation.crcRenameCandidate(item(ItemState.CONFLICT_WAITING)),
        )
        assertNull(ConflictPresentation.crcRenameCandidate(item(ItemState.CONFLICT_WAITING, crcRenamed = true)))
    }

    @Test fun `replace confirm text includes remote details and residual-window disclosure`() {
        assertEquals(
            "用本次照片替换 NAS 上的 a.jpg（1024 字节，修改于 2026-10-31 20:00）？将覆盖远端同名文件（已校验内容未变）；旧文件将被覆盖，无法恢复。" +
                "覆盖以最后检查时刻为准，期间若他人修改远端文件，将覆盖该修改。",
            ConflictPresentation.replaceConfirmText("a.jpg", 1024L, "2026-10-31 20:00"),
        )
        assertEquals(
            "用本次照片替换 NAS 上的 a.jpg？将覆盖远端同名文件（已校验内容未变）；旧文件将被覆盖，无法恢复。" +
                "覆盖以最后检查时刻为准，期间若他人修改远端文件，将覆盖该修改。",
            ConflictPresentation.replaceConfirmText("a.jpg", null, null),
        )
    }

    @Test fun `batch plan only offers rename and skip, never replace`() {
        val items = listOf(
            item(ItemState.CONFLICT_WAITING).let { it.copy(id = "a") },
            item(ItemState.CONFLICT_WAITING, crcRenamed = true).let { it.copy(id = "b") },
            item(ItemState.SUCCEEDED).let { it.copy(id = "c") },
        )
        val plan = ConflictPresentation.batchPlan(items)
        assertEquals(listOf("a"), plan.renameIds)
        assertEquals(listOf("a", "b"), plan.skipIds)
        assertTrue("replace must not be batched", "替换" in plan.confirmText)
    }

    @Test fun `reconcile explanation names the remote file without claiming ownership`() {
        val text = ConflictPresentation.reconcileExplanation("x.jpg")
        assertTrue("x.jpg" in text && "无法确认" in text)
    }

    @Test fun `reconcile evidence carries hash length and names`() {
        val ev = ConflictPresentation.reconcileEvidence(
            item(ItemState.RECONCILIATION_REQUIRED).copy(partFileId = "fid-9", note = "cannot prove"),
        )
        assertEquals("2026-01-01 000000-1.jpg", ev.plannedName)
        assertEquals("2026-01-01 000000-1.jpg", ev.finalName)
        assertEquals("a".repeat(8), ev.sha256Prefix)
        assertEquals(1234L, ev.lengthBytes)
        assertEquals("fid-9", ev.partFileId)
        assertEquals("cannot prove", ev.note)
    }
}
