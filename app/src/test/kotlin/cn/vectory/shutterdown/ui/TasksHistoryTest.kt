// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.CommitPhase
import cn.vectory.shutterdown.core.ItemState
import cn.vectory.shutterdown.core.TargetSnapshot
import cn.vectory.shutterdown.core.UploadHistoryEntry
import cn.vectory.shutterdown.core.UploadItem
import cn.vectory.shutterdown.core.UploadJobSummary
import cn.vectory.shutterdown.core.summarizeJob
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

class TasksHistoryTest {
    private val target = TargetSnapshot("server", "share", "", 1)

    private fun item(state: ItemState, phase: CommitPhase = CommitPhase.NONE) = UploadItem(
        id = "item", photoId = "photo", photoRevision = 1, target = target,
        plannedName = "name.jpg", finalOutputName = "name.jpg", staged = null, state = state, phase = phase,
    )

    private fun job(id: String, vararg items: UploadItem) = UploadJobSummary(
        jobId = id, targetLabel = "NAS", counts = summarizeJob(items.toList()), createdAt = Instant.EPOCH,
    )

    private fun entry(id: String, succeeded: Int, total: Int) =
        UploadHistoryEntry(id, "NAS", Instant.EPOCH, Instant.EPOCH, succeeded, total)

    private fun failedEntry(id: String, succeeded: Int, failed: Int, total: Int) =
        UploadHistoryEntry(id, "NAS", Instant.EPOCH, Instant.EPOCH, succeeded, total, failed)

    @Test fun `history waits until both queries load before showing rows or empty state`() {
        val history = listOf(entry("done", 1, 1))
        assertEquals(TasksSectionState(false, null), tasksSectionState(null, null))
        assertEquals(TasksSectionState(false, null), tasksSectionState(null, history))
        assertEquals(TasksSectionState(true, null), tasksSectionState(emptyList(), null))
        assertEquals(TasksSectionState(true, emptyList()), tasksSectionState(emptyList(), emptyList()))
        assertEquals(TasksSectionState(true, history), tasksSectionState(emptyList(), history))
    }

    @Test fun `history excludes a job with pending items when queries resolve`() {
        val jobs = listOf(job("pending", item(ItemState.QUEUED)))
        val history = listOf(entry("pending", 1, 2), entry("done", 1, 1))
        assertEquals(TasksSectionState(true, history.drop(1)), tasksSectionState(jobs, history))
        assertEquals(TasksSectionState(true, emptyList()), tasksSectionState(jobs, history.take(1)))
    }

    @Test fun `history card is a single line title plus a single line subtitle`() {
        assertEquals("NAS · 3 张", historyTitle(entry("a", 3, 3)))
        assertEquals("01-01 08:00 · 全部成功", historySubtitle(entry("a", 3, 3), "01-01 08:00"))
        assertEquals("01-01 08:00 · 部分成功(2/3)", historySubtitle(entry("b", 2, 3), "01-01 08:00"))
        assertEquals("11-04 09:30 · 失败", historySubtitle(failedEntry("c", 0, 2, 2), "11-04 09:30"))
        assertEquals("NAS · 3 张", historyTitle(failedEntry("d", 1, 1, 3)))
        for (e in listOf(entry("a", 3, 3), failedEntry("e", 0, 1, 1))) {
            assertEquals(false, historyTitle(e).contains('\n'))
            assertEquals(false, historySubtitle(e, "t").contains('\n'))
        }
    }

    @Test fun `history result keys off failure and success counts`() {
        assertEquals("失败", historyResult(failedEntry("a", 0, 1, 1)))
        assertEquals("全部成功", historyResult(entry("b", 1, 1)))
        assertEquals("部分成功(1/2)", historyResult(failedEntry("c", 1, 1, 2)))
        assertEquals(2, historyCount(failedEntry("d", 1, 1, 1))) // total never under succeeded + failed
        // 分母同 historyCount：total 小于 succeeded+failed 时不出现 "部分成功(1/1)" 之类自相矛盾。
        assertEquals("部分成功(1/2)", historyResult(failedEntry("e", 1, 1, 1)))
    }

    @Test fun `FAILED with RENAME_ISSUED is unsettled so the job stays out of history`() {
        val history = listOf(failedEntry("pending", 1, 0, 2), failedEntry("plain", 0, 1, 1))
        val jobs = listOf(
            job("pending", item(ItemState.SUCCEEDED), item(ItemState.FAILED, CommitPhase.RENAME_ISSUED)),
            job("plain", item(ItemState.FAILED)),
        )
        // 2026-11-05 口径统一：仅 FAILED（非 RENAME_ISSUED）的任务同样有批次卡，也不进历史。
        assertEquals(emptyList<String>(), visibleHistory(history, jobs).map { it.jobId })
        // 仅有一项 FAILED+RENAME_ISSUED 同样隐藏。
        assertEquals(emptyList<String>(), visibleHistory(
            listOf(failedEntry("only", 0, 0, 1)), listOf(job("only", item(ItemState.FAILED, CommitPhase.RENAME_ISSUED))),
        ).map { it.jobId })
    }

    // 2026-11-05：visibleHistory 与上区共用 hasTaskCard 单一口径——凡有批次卡（含 failed-only）的
    // 任务只在上区显示，不再同时出现在历史区；无未决项的任务（已结清/已被清除出队列）才进历史。
    @Test fun `every job with a batch card stays out of history including failure-only jobs`() {
        val history = listOf(
            failedEntry("blocked", 1, 0, 2), failedEntry("failedOnly", 0, 1, 1), entry("settled", 2, 2), entry("gone", 1, 1),
        )
        val jobs = listOf(
            job("blocked", item(ItemState.SUCCEEDED), item(ItemState.QUEUED)),
            job("failedOnly", item(ItemState.FAILED)),
            job("settled", item(ItemState.SUCCEEDED), item(ItemState.SKIPPED)),
        )
        assertEquals(listOf("settled", "gone"), visibleHistory(history, jobs).map { it.jobId })
        // 单一口径：历史区与批次卡互斥。
        val shown = visibleHistory(history, jobs).map { it.jobId }.toSet()
        for (j in jobs) assertEquals(j.jobId, !hasTaskCard(j), j.jobId in shown)
    }
}
