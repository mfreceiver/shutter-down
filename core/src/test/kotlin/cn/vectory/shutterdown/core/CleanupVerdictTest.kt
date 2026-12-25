// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Amended invariant 5 (2026-11-02): verified-uploaded (persisted receipt + known uploadedAt),
 *  unleased archived entries are immediately cleanable — no 72h wait. */
class CleanupVerdictTest {
    private val now: Instant = Instant.parse("2026-11-01T10:00:00Z")

    private fun entry(
        state: LibraryState = LibraryState.ARCHIVED,
        receipt: Boolean = true,
        from: Instant? = now.minusSeconds(3600),
        leased: Boolean = false,
    ) = ArchivedEntry("p1", state, receipt, from, leased)

    @Test fun `verified upload expires immediately`() {
        assertEquals(RetentionVerdict.Expired, retentionVerdict(entry(from = now.minusSeconds(3600)), now, null))
        assertEquals(RetentionVerdict.Expired, retentionVerdict(entry(from = now), now, null))
    }

    /** 2026-11-03 成功即清除：ORIGINAL 纳入清除步骤，顺序不变。 */
    @Test fun `physical steps include ORIGINAL and keep declared order`() {
        assertEquals(
            listOf(CleanupStep.THUMBNAIL, CleanupStep.CACHE, CleanupStep.PROCESSED, CleanupStep.ORIGINAL, CleanupStep.DB_ROWS),
            conservativePhysicalSteps(),
        )
    }

    /** The sweep drives cleanupOne with exactly those steps. */
    @Test fun `cleanupOne over conservative steps runs every step`() {
        val run = mutableListOf<CleanupStep>()
        val port = object : CleanupPort {
            override fun claim(photoId: String, now: Instant) = true
            override fun pendingSteps(photoId: String) = conservativePhysicalSteps().toSet()
            override fun run(photoId: String, step: CleanupStep) { run.add(step) }
            override fun markDone(photoId: String, step: CleanupStep) = Unit
            override fun recordFailure(photoId: String, step: CleanupStep, error: String) = Unit
        }
        assertTrue(cleanupOne(port, "p1", now))
        assertEquals(conservativePhysicalSteps(), run)
    }

    @Test fun `unknown committed time never enters cleanup`() {
        assertEquals(
            RetentionVerdict.Keep("CommittedTimeUnknown: manual cleanup only"),
            retentionVerdict(entry(from = null), now, null),
        )
    }

    @Test fun `no persisted receipt is kept`() {
        assertEquals(
            RetentionVerdict.Keep("no persisted receipt"),
            retentionVerdict(entry(receipt = false), now, null),
        )
    }

    @Test fun `leased entries are kept - in-flight journal or delete request wins`() {
        assertEquals(
            RetentionVerdict.Keep("leased (restore / edit / source-delete / upload)"),
            retentionVerdict(entry(leased = true), now, null),
        )
    }

    @Test fun `not archived is kept`() {
        assertEquals(
            RetentionVerdict.Keep("not archived"),
            retentionVerdict(entry(state = LibraryState.ACTIVE), now, null),
        )
    }

    @Test fun `clock suspect skips everything`() {
        val verdict = retentionVerdict(entry(), now, "wall clock moved backwards")
        assertTrue(verdict is RetentionVerdict.SkipClockSuspect)
        // Even a fully-expired, unleased, receipted entry is skipped when the clock is suspect.
        assertEquals(RetentionVerdict.Expired, retentionVerdict(entry(), now, null))
    }

    @Test fun `negative age is suspect, not expired`() {
        val verdict = retentionVerdict(entry(from = now.plusSeconds(3600)), now, null)
        assertTrue(verdict is RetentionVerdict.SkipClockSuspect)
    }

    @Test fun `cleanupVerdicts maps each entry by photoId`() {
        val expired = entry().let { it.copy(photoId = "a") }
        val unknown = entry(from = null).let { it.copy(photoId = "b") }
        val verdicts = cleanupVerdicts(listOf(expired, unknown), now, null)
        assertEquals(RetentionVerdict.Expired, verdicts["a"])
        assertEquals(RetentionVerdict.Keep("CommittedTimeUnknown: manual cleanup only"), verdicts["b"])
    }

    @Test fun `error presenter maps cleanup outcomes without suggesting data loss`() {
        val success = VaultResult.Success(CleanupReport(considered = 1, claimed = 1, kept = 0, skipped = 0))
            .toUserMessage(OperationContext.CLEANUP)
        assertEquals("清理检查完成", success.title)
        assertTrue(success.body.contains("进入清理"))
        val skipped = VaultResult.NeedsValidation("wall clock suspect")
            .toUserMessage(OperationContext.CLEANUP)
        assertEquals("无法清理", skipped.title)
        assertTrue(skipped.preserved!!.contains("未物理删除"))
    }
}
