// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.CommitPhase
import cn.vectory.shutterdown.core.ItemState
import cn.vectory.shutterdown.core.TargetSnapshot
import cn.vectory.shutterdown.core.UploadItem
import cn.vectory.shutterdown.core.UploadJobSummary
import cn.vectory.shutterdown.core.summarizeJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class TasksGroupsTest {
    private val target = TargetSnapshot("server", "share", "", 1)

    private fun item(state: ItemState, phase: CommitPhase = CommitPhase.NONE) = UploadItem(
        id = "item", photoId = "photo", photoRevision = 1, target = target,
        plannedName = "name.jpg", finalOutputName = "name.jpg", staged = null, state = state, phase = phase,
    )

    private fun job(
        id: String, label: String, vararg items: UploadItem,
        targetId: String? = label, targetPath: String = "", createdAt: Instant = Instant.EPOCH,
        targetName: String = "",
    ) = UploadJobSummary(
        jobId = id, targetLabel = label, counts = summarizeJob(items.toList()),
        createdAt = createdAt, targetId = targetId, targetPath = targetPath, targetName = targetName,
    )

    @Test fun compactGroupsKeepAttentionAndDistinctPathsVisible() {
        val a = job("a", "NAS", item(ItemState.QUEUED), targetPath = "photos")
        val b = job("b", "NAS", item(ItemState.CONFLICT_WAITING), targetPath = "photos")
        val group = tasksGroups(listOf(a, b)).single()
        assertEquals(1, group.attentionCount)
        assertFalse(group.showBatch(a, expanded = false))
        assertTrue(group.showBatch(b, expanded = false))
        assertTrue(group.showBatch(a, expanded = true))
        val interrupted = job("c", "NAS", item(ItemState.TRANSFERRING))
        assertTrue(group.showBatch(interrupted, expanded = false))
        assertFalse(group.showBatch(interrupted, expanded = false, inFlight = 1))
        assertTrue(group.showBatch(job("d", "NAS", item(ItemState.FAILED)), expanded = false))
        assertTrue(group.copy(pathsDiffer = true).showBatch(a, expanded = false))
        assertEquals(listOf("a", "b"), group.jobIds)
    }

    // 2026-11-05 分组口径：分组键是 targetId，不是 targetLabel——两台服务器同名目标（label 相同）
    // 不再合组；组标题仍取组内任务的 targetLabel。
    @Test fun `same label but different targetId never merges into one group`() {
        val groups = tasksGroups(listOf(
            job("j1", "NAS", item(ItemState.QUEUED), targetId = "t1"),
            job("j2", "NAS", item(ItemState.QUEUED), targetId = "t2"),
        ))
        assertEquals(listOf("NAS", "NAS"), groups.map { it.label })
        assertEquals(listOf(listOf("j1"), listOf("j2")), groups.map { it.jobIds })
    }

    // LazyColumn 以 group.key 作 key；同 label 多组（同名服务器/同服务器多目标）时 key 必须唯一，
    // 且组标题带序号区分；label 唯一时标题不变。legacy（null targetId）按 job 成组，key 同样唯一。
    @Test fun `same label groups get unique keys and distinct titles`() {
        val groups = tasksGroups(listOf(
            job("j1", "NAS", item(ItemState.QUEUED), targetId = "t1"),
            job("j2", "NAS", item(ItemState.QUEUED), targetId = "t2"),
            job("l1", "NAS", item(ItemState.QUEUED), targetId = null),
            job("l2", "NAS", item(ItemState.QUEUED), targetId = null),
            job("o", "Other", item(ItemState.QUEUED), targetId = "t3"),
        ))
        assertEquals(5, groups.size)
        assertEquals(5, groups.map { it.key }.toSet().size)
        assertEquals(setOf("t1", "t2", "job:l1", "job:l2", "t3"), groups.map { it.key }.toSet())
        val nasTitles = groups.filter { it.label == "NAS" }.map { it.title }
        assertEquals(4, nasTitles.toSet().size)
        assertEquals("Other", groups.single { it.label == "Other" }.title)
        // 同 targetId 的多个任务仍合为一组，key 即 targetId。
        val merged = tasksGroups(listOf(
            job("a", "NAS", item(ItemState.QUEUED), targetId = "t1"),
            job("b", "NAS", item(ItemState.QUEUED), targetId = "t1"),
        )).single()
        assertEquals("t1", merged.key)
        assertEquals("NAS", merged.title)
    }

    // legacy 行（v5→v6 迁移前无 targetId）：按 jobId 单独成组，绝不因缺失合错组。
    @Test fun `null targetId jobs group individually instead of merging`() {
        val groups = tasksGroups(listOf(
            job("legacy1", "NAS", item(ItemState.QUEUED), targetId = null),
            job("legacy2", "NAS", item(ItemState.QUEUED), targetId = null),
        ))
        assertEquals(2, groups.size)
        assertEquals(listOf(listOf("legacy1"), listOf("legacy2")), groups.map { it.jobIds })
    }

    // ---- 2026-11-05 任务页标题自解释：服务器名 / 目标路径，legacy 标「旧任务」----

    @Test fun `title is server name slash target path`() {
        val g = tasksGroups(listOf(job("j", "NAS", item(ItemState.QUEUED), targetId = "t1", targetPath = "photos / 2026/11"))).single()
        assertEquals("NAS", g.headline)
        assertEquals("photos / 2026/11", g.pathLine)
        assertEquals("NAS / photos / 2026/11", g.title)
        assertEquals("NAS / photos / 2026/11", groupTitle("NAS", "photos / 2026/11", legacy = false))
        // 路径读不到时退化为只有服务器名。
        assertEquals("NAS", groupTitle("NAS", "", legacy = false))
        assertEquals("", groupPathLine("", legacy = false))
    }

    @Test fun `same server with different target paths needs no ordinal`() {
        val groups = tasksGroups(listOf(
            job("a", "NAS", item(ItemState.QUEUED), targetId = "t1", targetPath = "photos / a"),
            job("b", "NAS", item(ItemState.QUEUED), targetId = "t2", targetPath = "photos / b"),
        ))
        assertEquals(listOf("NAS / photos / a", "NAS / photos / b"), groups.map { it.title })
        assertEquals(listOf(0, 0), groups.map { it.ordinal })
        assertEquals(listOf("NAS", "NAS"), groups.map { it.headline })
    }

    @Test fun `identical server and path groups still get ordinals`() {
        val groups = tasksGroups(listOf(
            job("a", "NAS", item(ItemState.QUEUED), targetId = "t1", targetPath = "photos"),
            job("b", "NAS", item(ItemState.QUEUED), targetId = "t2", targetPath = "photos"),
            job("c", "NAS", item(ItemState.QUEUED), targetId = "t3", targetPath = "other"),
        ))
        assertEquals(listOf("NAS（1） / photos", "NAS（2） / photos", "NAS / other"), groups.map { it.title })
        assertEquals(listOf("NAS（1）", "NAS（2）", "NAS"), groups.map { it.headline })
    }

    @Test fun `legacy group is labelled as old task`() {
        val g = tasksGroups(listOf(job("l", "NAS", item(ItemState.QUEUED), targetId = null, targetPath = "photos"))).single()
        assertTrue(g.legacy)
        assertEquals("NAS / photos · 旧任务", g.title)
        assertEquals("photos · 旧任务", g.pathLine)
        // 无路径的 legacy 组：路径行只有「旧任务」。
        val bare = tasksGroups(listOf(job("l", "NAS", item(ItemState.QUEUED), targetId = null))).single()
        assertEquals("NAS · 旧任务", bare.title)
        assertEquals("旧任务", bare.pathLine)
        assertEquals(false, tasksGroups(listOf(job("n", "NAS", item(ItemState.QUEUED)))).single().legacy)
    }

    @Test fun `legacy and normal group with same server and path stay distinct without ordinal`() {
        val groups = tasksGroups(listOf(
            job("n", "NAS", item(ItemState.QUEUED), targetId = "t1", targetPath = "photos"),
            job("l", "NAS", item(ItemState.QUEUED), targetId = null, targetPath = "photos"),
        ))
        assertEquals(setOf("NAS / photos", "NAS / photos · 旧任务"), groups.map { it.title }.toSet())
        assertEquals(listOf(0, 0), groups.map { it.ordinal })
    }

    // 目标编辑后（同 id 保留）旧批次冻结的仍是旧 share/dir：组路径行取最新值，批次行各自显示自己的路径；
    // 组内路径一致时不显示（避免冗余）。
    @Test fun `title and path come from newest job and batches show own path only when paths differ`() {
        val groups = tasksGroups(listOf(
            job("old", "Old name", item(ItemState.QUEUED), targetId = "t1", targetPath = "old / dir", createdAt = Instant.ofEpochSecond(10)),
            job("new", "New name", item(ItemState.QUEUED), targetId = "t1", targetPath = "new / dir", createdAt = Instant.ofEpochSecond(20)),
        ))
        val g = groups.single()
        assertEquals(listOf("new", "old"), g.jobIds)
        assertEquals("New name / new / dir", g.title)
        assertTrue(g.pathsDiffer)
        val byId = groups.single().jobIds
        val jobs = listOf(
            job("old", "Old name", item(ItemState.QUEUED), targetId = "t1", targetPath = "old / dir", createdAt = Instant.ofEpochSecond(10)),
            job("new", "New name", item(ItemState.QUEUED), targetId = "t1", targetPath = "new / dir", createdAt = Instant.ofEpochSecond(20)),
        )
        assertEquals(listOf("new", "old"), byId)
        assertEquals("new / dir", jobCardPathLine(g, jobs[1]))
        assertEquals("old / dir", jobCardPathLine(g, jobs[0]))
        // 旧批次路径读不到：不留空白冒认，明示未记录。
        val blank = job("b", "N", item(ItemState.QUEUED), targetId = "t1", targetPath = "")
        assertEquals("路径未记录", jobCardPathLine(g, blank))
    }

    @Test fun `batch path line is hidden when all jobs in the group share one path`() {
        val jobs = listOf(
            job("a", "NAS", item(ItemState.QUEUED), targetId = "t1", targetPath = "photos", createdAt = Instant.ofEpochSecond(10)),
            job("b", "NAS", item(ItemState.QUEUED), targetId = "t1", targetPath = "photos", createdAt = Instant.ofEpochSecond(20)),
        )
        val g = tasksGroups(jobs).single()
        assertEquals(false, g.pathsDiffer)
        assertNull(jobCardPathLine(g, jobs[0]))
        assertNull(jobCardPathLine(g, jobs[1]))
    }

    @Test fun `terminal jobs and empty jobs are hidden even when sharing a target`() {
        val groups = tasksGroups(listOf(
            job("done", "NAS", item(ItemState.SUCCEEDED), item(ItemState.SKIPPED)),
            job("empty", "other"),
            job("pending", "NAS", item(ItemState.QUEUED)),
        ))
        assertEquals(listOf("NAS"), groups.map { it.label })
        assertEquals(listOf("pending"), groups.single().jobIds)
        assertEquals(1, groups.single().pendingCount)
        assertTrue(tasksGroups(listOf(job("done", "NAS", item(ItemState.SUCCEEDED)))).isEmpty())
    }

    // ---- 2026-11-05 任务页标题「目标昵称 @ 服务器昵称」----

    @Test fun `headline is target name at server name and falls back to server name only`() {
        val g = tasksGroups(listOf(job("j", "NAS", item(ItemState.QUEUED), targetId = "t1", targetPath = "photos / a", targetName = "相册A"))).single()
        assertEquals("相册A @ NAS", g.headline)
        assertEquals("photos / a", g.pathLine) // 路径信息保留为小字副行
        assertEquals("相册A @ NAS / photos / a", g.title)
        // 目标昵称读不到：退化为只有服务器昵称（不拼占位）。
        val bare = tasksGroups(listOf(job("k", "NAS", item(ItemState.QUEUED), targetId = "t2"))).single()
        assertEquals("NAS", bare.headline)
        assertEquals("相册A @ NAS", groupHeadline("NAS", 0, "相册A"))
        assertEquals("相册A @ NAS（2）", groupHeadline("NAS", 2, "相册A"))
    }

    @Test fun `headline uses the newest job target name and legacy keeps old task tag`() {
        val g = tasksGroups(listOf(
            job("old", "NAS", item(ItemState.QUEUED), targetId = "t1", targetName = "旧名", createdAt = Instant.ofEpochSecond(10)),
            job("new", "NAS", item(ItemState.QUEUED), targetId = "t1", targetName = "新名", createdAt = Instant.ofEpochSecond(20)),
        )).single()
        assertEquals("新名 @ NAS", g.headline)
        val legacy = tasksGroups(listOf(job("l", "NAS", item(ItemState.QUEUED), targetId = null, targetPath = "photos", targetName = "相册A"))).single()
        assertEquals("相册A @ NAS", legacy.headline)
        assertEquals("photos · 旧任务", legacy.pathLine)
        assertEquals("相册A @ NAS / photos · 旧任务", legacy.title)
    }

    @Test fun `ordinals only apply when target name server and path are all identical`() {
        val groups = tasksGroups(listOf(
            job("a", "NAS", item(ItemState.QUEUED), targetId = "t1", targetPath = "photos", targetName = "同名"),
            job("b", "NAS", item(ItemState.QUEUED), targetId = "t2", targetPath = "photos", targetName = "同名"),
            job("c", "NAS", item(ItemState.QUEUED), targetId = "t3", targetPath = "photos", targetName = "另一个"),
        ))
        assertEquals(listOf("同名 @ NAS（1）", "同名 @ NAS（2）", "另一个 @ NAS"), groups.map { it.headline })
    }

    // ---- 2026-11-05 口径统一：组头 N 与批次卡 ----
    // 根因：旧 hasTaskCard = unresolved − failedSettled > 0，只剩已定论失败项（FAILED 且 phase≠RENAME_ISSUED）
    // 的任务不出批次卡，但其失败项计入组头 N（pendingCount = running + failedAutoRetryable）→ 组头有数、组内无批次。

    @Test fun `every job contributing to the header count has a batch card`() {
        val jobs = listOf(
            job("failedOnly", "NAS", item(ItemState.FAILED), item(ItemState.FAILED)),
            job("fresh", "NAS", item(ItemState.QUEUED), item(ItemState.SUCCEEDED)),
            job("mixed", "NAS", item(ItemState.FAILED), item(ItemState.QUEUED)),
        )
        val g = tasksGroups(jobs).single()
        assertEquals(2 + 1 + 2, g.pendingCount)
        assertEquals(g.jobIds.toSet(), g.cardJobIds.toSet())
        // 组头 N = 各批次「待上传 n 张」之和。
        val perBatch = jobs.sumOf { it.counts.running + it.counts.failedAutoRetryable }
        assertEquals(g.pendingCount, perBatch)
        // 仅失败项的单任务组：此前没有批次卡，现在有。
        val only = tasksGroups(listOf(job("f", "NAS", item(ItemState.FAILED)))).single()
        assertEquals(listOf("f"), only.cardJobIds)
        assertTrue(hasTaskCard(job("f", "NAS", item(ItemState.FAILED))))
        assertEquals(false, hasTaskCard(job("done", "NAS", item(ItemState.SUCCEEDED))))
    }

    @Test fun `any group with a positive header count shows at least one batch`() {
        val states = listOf(ItemState.QUEUED, ItemState.STAGED, ItemState.TRANSFERRING, ItemState.FAILED,
            ItemState.CONFLICT_WAITING, ItemState.RECONCILIATION_REQUIRED, ItemState.COMMITTED_TIME_UNKNOWN)
        for (s in states) for (phase in listOf(CommitPhase.NONE, CommitPhase.RENAME_ISSUED)) {
            val groups = tasksGroups(listOf(job("j", "NAS", item(s, phase))))
            for (g in groups) {
                if (g.pendingCount > 0) assertTrue("$s/$phase has count but no batch", g.cardJobIds.isNotEmpty())
            }
        }
    }

    @Test fun `failed only batch card reads as pending with retry hint`() {
        val c = summarizeJob(listOf(item(ItemState.FAILED), item(ItemState.FAILED)))
        assertEquals("待上传 2 张 · 远端已核实 0/2", jobCardTitle(c))
        assertEquals("t · 失败 2 张，点上传重试", jobCardSubtitle(c, "t"))
    }

    @Test fun `all unresolved states stay in the group and every one has a batch card`() {
        val states = listOf(ItemState.QUEUED, ItemState.STAGED, ItemState.TRANSFERRING,
            ItemState.FAILED, ItemState.CONFLICT_WAITING, ItemState.RECONCILIATION_REQUIRED,
            ItemState.COMMITTED_TIME_UNKNOWN)
        val jobs = states.map { job(it.name, "NAS", item(it)) } +
            job("rename", "NAS", item(ItemState.FAILED, CommitPhase.RENAME_ISSUED))
        val group = tasksGroups(jobs).single()
        // 目标组含全部未决任务（执行入口）；2026-11-05 口径统一：每个未决任务（含仅剩已定论失败项的
        // FAILED 任务）都有批次卡，组头 N 总有对应批次可见。
        assertEquals(jobs.map { it.jobId }.toSet(), group.jobIds.toSet())
        assertEquals(jobs.map { it.jobId }.toSet(), group.cardJobIds.toSet())
        // QUEUED/STAGED/TRANSFERRING 三项 + 失败 FAILED 两项（含 RENAME_ISSUED——2026-11-04 起
        // 全部 FAILED 可由「上传」入口恢复，计入待上传数与失败数）。
        assertEquals(5, group.pendingCount)
        assertEquals(3, group.runningCount) // 「上传」只直接推进 running 项；失败项走重试
        assertEquals(2, group.failedCount)
        assertTrue(group.needsYou)
    }

    // v0.1.5 复现：待上传 tab 里绑在 FAILED 项上的照片，旧实现 pendingCount=running=0，
    // 上区目标组显示「没有待上传的照片」且上传禁用；现在计入待上传数，数量与待上传 tab 一致。
    @Test fun `photos bound to failed items count as pending so the target never claims none`() {
        val jobs = listOf(
            job("failedOnly", "NAS", item(ItemState.FAILED), item(ItemState.FAILED)),
            job("fresh", "NAS", item(ItemState.QUEUED)),
        )
        val group = tasksGroups(jobs).single()
        assertEquals(3, group.pendingCount)
        assertEquals(listOf("failedOnly", "fresh"), group.cardJobIds.sorted()) // 失败任务也有批次卡（口径统一）
        // 仅有失败项的目标：组头（待上传 2 张——2026-11-04：副标题不显示失败信息，失败项计入 N），
        // 组内有对应批次卡（runningCount=0、failedCount>0，「上传」按钮按此判定仍可点）。
        val only = tasksGroups(listOf(job("failedOnly", "NAS", item(ItemState.FAILED), item(ItemState.FAILED)))).single()
        assertEquals(2, only.pendingCount)
        assertEquals(0, only.runningCount) // 无直接可推进项，但有失败项：上传按钮 enabled（失败项自动重试）
        assertEquals(2, only.failedCount)
        assertEquals("待上传 2 张", groupSubtitle(only))
        assertEquals("待上传 1 张", groupSubtitle(tasksGroups(listOf(job("q", "NAS", item(ItemState.QUEUED)))).single()))
        assertEquals(listOf("failedOnly"), only.cardJobIds)
        assertEquals(listOf("failedOnly"), only.jobIds)
    }

    // 2026-11-04：FAILED+RENAME_ISSUED 也由「上传」入口恢复（引擎 recoverAfterRenameIssued），
    // 计入待上传数与失败数；但仍是未决提交（failedSettled=0），任务卡留在上区、不进历史。
    @Test fun `rename issued failed alone keeps a card and counts as failed pending`() {
        val group = tasksGroups(listOf(job("r", "NAS", item(ItemState.FAILED, CommitPhase.RENAME_ISSUED)))).single()
        assertEquals(1, group.pendingCount)
        assertEquals(1, group.failedCount)
        assertEquals(0, group.runningCount)
        assertEquals(listOf("r"), group.cardJobIds)
        assertEquals("待上传 1 张", groupSubtitle(group))
    }

    @Test fun `job card title and subtitle are single line status plus hint`() {
        val running = summarizeJob(listOf(item(ItemState.SUCCEEDED), item(ItemState.QUEUED), item(ItemState.QUEUED)))
        // 2026-11-05 状态口径：QUEUED/STAGED = 待上传（不再冒称进行中）。
        assertEquals("待上传 2 张 · 远端已核实 1/3", jobCardTitle(running))
        assertEquals("11-04 09:30 · 点击查看详情", jobCardSubtitle(running, "11-04 09:30"))
        val needs = summarizeJob(listOf(item(ItemState.CONFLICT_WAITING), item(ItemState.SUCCEEDED)))
        assertEquals("待处理 1 张 · 远端已核实 1/2", jobCardTitle(needs))
        assertEquals("t · 同名冲突或待核对，点击处理", jobCardSubtitle(needs, "t"))
        val manual = summarizeJob(listOf(item(ItemState.COMMITTED_TIME_UNKNOWN)))
        assertEquals("远端已核实 1/1 · 需人工处理 1 张", jobCardTitle(manual))
        val mixedManual = summarizeJob(listOf(item(ItemState.SUCCEEDED), item(ItemState.QUEUED), item(ItemState.COMMITTED_TIME_UNKNOWN)))
        assertEquals("待上传 1 张 · 远端已核实 2/3 · 需人工处理 1 张", jobCardTitle(mixedManual))
        assertEquals("t · 含成功时间未知或待核对，点击查看", jobCardSubtitle(manual, "t"))
        val mixed = summarizeJob(listOf(item(ItemState.QUEUED), item(ItemState.FAILED)))
        assertEquals("t · 失败 1 张，点上传重试", jobCardSubtitle(mixed, "t"))
        assertEquals("上传中 1 张 · 待上传 1 张 · 远端已核实 0/2", jobCardTitle(mixed, inFlight = 1))
        assertEquals("t · 失败 1 张", jobCardSubtitle(mixed, "t", inFlight = 1))
        for (c in listOf(running, needs, manual, mixed)) {
            assertEquals(false, jobCardTitle(c).contains('\n'))
            assertEquals(false, jobCardSubtitle(c, "t").contains('\n'))
        }
    }

    // 2026-11-05：有冲突且有待上传的批次标题拼接「待处理 a 张 · 待上传 b 张」，不再被冲突盖掉待上传数；
    // 只剩冲突时保持原样。组头 N = 各批次 b 之和。
    @Test fun `conflict batch with pending items shows both counts and header sum matches`() {
        val mixed = summarizeJob(listOf(
            item(ItemState.CONFLICT_WAITING), item(ItemState.QUEUED), item(ItemState.FAILED), item(ItemState.SUCCEEDED),
        ))
        assertEquals("待处理 1 张 · 待上传 2 张 · 远端已核实 1/4", jobCardTitle(mixed))
        val onlyConflict = summarizeJob(listOf(item(ItemState.CONFLICT_WAITING), item(ItemState.RECONCILIATION_REQUIRED)))
        assertEquals("待处理 2 张 · 远端已核实 0/2", jobCardTitle(onlyConflict))
        // 冲突 + 已中断/上传中：三段都在。
        val all = summarizeJob(listOf(item(ItemState.CONFLICT_WAITING), item(ItemState.TRANSFERRING), item(ItemState.QUEUED)))
        assertEquals("待处理 1 张 · 已中断 · 待上传 2 张 · 远端已核实 0/3", jobCardTitle(all))
        assertEquals("待处理 1 张 · 上传中 1 张 · 待上传 1 张 · 远端已核实 0/3", jobCardTitle(all, inFlight = 1))
        assertEquals(false, jobCardTitle(mixed).contains('\n'))
        // 组头 N = 各批次「待上传 b 张」之和（含带冲突的批次）。
        val jobs = listOf(
            job("c", "NAS", item(ItemState.CONFLICT_WAITING), item(ItemState.QUEUED), item(ItemState.FAILED)),
            job("q", "NAS", item(ItemState.QUEUED)),
        )
        val g = tasksGroups(jobs).single()
        assertEquals(3, g.pendingCount)
        assertEquals("待上传 3 张", groupSubtitle(g))
        val perBatch = jobs.map { Regex("待上传 (\\d+) 张").find(jobCardTitle(it.counts))?.groupValues?.get(1)?.toInt() ?: 0 }
        assertEquals(g.pendingCount, perBatch.sum())
    }

    // 2026-11-05 状态口径：TRANSFERRING 遗留（无活跃运行）= 已中断，不冒认进行中/上传中。
    @Test fun `transferring leftover shows interrupted unless a run is active`() {
        val interrupted = summarizeJob(listOf(item(ItemState.TRANSFERRING), item(ItemState.QUEUED), item(ItemState.SUCCEEDED)))
        // 2026-11-05：「已中断/上传中」不再盖掉待上传数（已中断项仍计入待上传，与组头 N 同口径）。
        assertEquals("已中断 · 待上传 2 张 · 远端已核实 1/3", jobCardTitle(interrupted))
        assertEquals("t · 已中断 1 张，点上传继续", jobCardSubtitle(interrupted, "t"))
        assertEquals("上传中 1 张 · 待上传 1 张 · 远端已核实 1/3", jobCardTitle(interrupted, inFlight = 1))
        val onlyTransferring = summarizeJob(listOf(item(ItemState.TRANSFERRING)))
        assertEquals("上传中 1 张 · 远端已核实 0/1", jobCardTitle(onlyTransferring, inFlight = 1))
        assertEquals("已中断 · 待上传 1 张 · 远端已核实 0/1", jobCardTitle(onlyTransferring))
        // 组头进度汇总：上传中分列，平时维持待上传总数口径。
        val group = tasksGroups(listOf(job("x", "NAS", item(ItemState.TRANSFERRING), item(ItemState.QUEUED)))).single()
        assertEquals("待上传 2 张", groupSubtitle(group))
    }

    @Test fun `only the active target and batch count claimed photos as uploading`() {
        val a = job("job-a", "NAS", item(ItemState.TRANSFERRING), item(ItemState.TRANSFERRING), targetId = "A")
        val b = job("job-b", "NAS", item(ItemState.TRANSFERRING), targetId = "B")
        val run = UploadRunHost.UploadRunState(
            done = 0, total = 2,
            groups = mapOf("A" to UploadRunHost.GroupRun(2)),
            jobGroupKeys = mapOf(a.jobId to "A"),
        ).afterJobStarted(a.jobId).afterItemStarted(a.jobId, "claimed")!!
        val jobs = listOf(a, b)
        val groups = tasksGroups(jobs, run.activeGroupKey, run).associateBy { it.key }
        fun groupText(key: String): String {
            val group = groups.getValue(key)
            return groupSubtitle(group, groupProgressForRun(group, jobs, run))
        }
        fun batchText(job: UploadJobSummary) = jobCardTitle(job.counts, activeBatchItemCount(run, job.jobId))

        assertEquals("已处理 0/2 张 · 1 张处理中", groupText("A"))
        assertEquals("上传中 1 张 · 待上传 1 张 · 远端已核实 0/2", batchText(a))
        assertEquals("待上传 1 张", groupText("B"))
        assertEquals("已中断 · 待上传 1 张 · 远端已核实 0/1", batchText(b))
    }

    @Test fun `run progress shows settled and concurrent photo counts in group subtitle`() {
        val q = ItemState.QUEUED
        val ok = ItemState.SUCCEEDED
        val tr = ItemState.TRANSFERRING
        fun jobsOf(vararg s: ItemState) = listOf(job("x", "NAS", *s.map { item(it) }.toTypedArray()))
        /** 组头文案：handled = 宿主累计已处理张数，started = 已轮到的任务。 */
        fun text(jobs: List<UploadJobSummary>, baseline: Int, handled: Int, started: Set<String>, inFlight: Int = 0): String {
            val g = tasksGroups(jobs).single()
            return groupSubtitle(g, run = groupRunView(g, jobs, baseline, handled, started, inFlight))
        }
        val startJobs = jobsOf(q, q, q, q)
        val totals = computeRunGroupTotals(startJobs, listOf("x"))
        assertEquals(mapOf("NAS" to 4), totals)
        // 刚开跑：尚无已处理项、无 TRANSFERRING → 等待上传。
        assertEquals("共 4 张，等待上传", text(startJobs, totals.getValue("NAS"), 0, emptySet()))
        assertEquals("已处理 0/4 张 · 3 张处理中", text(jobsOf(tr, tr, tr, q), 4, 0, setOf("x"), inFlight = 3))
        assertEquals("已处理 2/4 张 · 1 张处理中", text(jobsOf(ok, ok, tr, q), 4, 2, setOf("x"), inFlight = 1))
        assertEquals("已处理 2/4 张", text(jobsOf(ok, ok, q, q), 4, 2, setOf("x")))
        // 非本场运行的组 / 未上传：保持原文案。
        val start = tasksGroups(startJobs).single()
        assertEquals("待上传 4 张", groupSubtitle(start))
        assertEquals("已处理 0/4 张 · 1 张处理中", text(jobsOf(tr, q, q, q), 2, 0, setOf("x"), inFlight = 1))
    }

    @Test fun `failure during run counts as handled and shows failed count`() {
        val jobs = listOf(job("x", "NAS", item(ItemState.FAILED), item(ItemState.TRANSFERRING), item(ItemState.QUEUED), item(ItemState.QUEUED)))
        val g = tasksGroups(jobs).single()
        val view = groupRunView(g, jobs, baseline = 4, handled = 1, startedJobIds = setOf("x"), inFlight = 1)
        assertEquals(4, view.total)
        assertEquals(1, view.failedThisRun)
        assertEquals(3, view.remaining)
        assertEquals("已处理 1/4 张 · 1 张处理中 · 失败 1 张", groupSubtitle(g, run = view))
        // 同组另一任务尚未轮到：其 FAILED 项是开跑前遗留（会被重试），不算本场失败，仍算未处理。
        val two = listOf(
            job("x", "NAS", item(ItemState.FAILED), item(ItemState.TRANSFERRING)),
            job("y", "NAS", item(ItemState.FAILED), item(ItemState.QUEUED)),
        )
        val g2 = tasksGroups(two).single()
        val v2 = groupRunView(g2, two, baseline = 4, handled = 1, startedJobIds = setOf("x"), inFlight = 1)
        assertEquals(1, v2.failedThisRun)
        assertEquals(3, v2.remaining)
        assertEquals("已处理 1/4 张 · 1 张处理中 · 失败 1 张", groupSubtitle(g2, run = v2))
    }

    // M2(b)：整组本场全部失败——不再显示「等待上传」，组头直接给「失败 x 张」。
    @Test fun `whole group failing during run shows failed instead of waiting`() {
        val jobs = listOf(job("x", "NAS", item(ItemState.FAILED), item(ItemState.FAILED)))
        val g = tasksGroups(jobs).single()
        assertEquals(2, g.pendingCount)
        val view = groupRunView(g, jobs, baseline = 2, handled = 2, startedJobIds = setOf("x"), inFlight = 0)
        assertEquals(0, view.remaining)
        assertEquals("共 2 张，失败 2 张", groupSubtitle(g, run = view))
        // 聚合运行里尚未轮到的失败组（开跑前遗留失败）仍是待处理：等待上传，不报失败。
        val waiting = groupRunView(g, jobs, baseline = 2, handled = 0, startedJobIds = emptySet(), inFlight = 0)
        assertEquals("共 2 张，等待上传", groupSubtitle(g, run = waiting))
    }

    @Test fun `appended items during run grow total and keep handled count`() {
        fun text(jobs: List<UploadJobSummary>, handled: Int): Pair<GroupRunView, String> {
            val g = tasksGroups(jobs).single()
            val v = groupRunView(g, jobs, baseline = 2, handled = handled, startedJobIds = setOf("x"), inFlight = 1)
            return v to groupSubtitle(g, run = v)
        }
        val before = text(listOf(job("x", "NAS", item(ItemState.SUCCEEDED), item(ItemState.TRANSFERRING))), handled = 1)
        assertEquals("已处理 1/2 张 · 1 张处理中", before.second)
        // 合单追加 2 张新 QUEUED：pending 3，N 增大到 4，k 仍为 2（旧实现 N=3、handled=0 → k 回到 1）。
        val after = text(listOf(job("x", "NAS", item(ItemState.SUCCEEDED), item(ItemState.TRANSFERRING), item(ItemState.QUEUED), item(ItemState.QUEUED))), handled = 1)
        assertEquals("已处理 1/4 张 · 1 张处理中", after.second)
        assertTrue(after.first.total > before.first.total)
        // 追加项另成新任务（未轮到）：同样计入 N。
        val newJob = text(listOf(
            job("x", "NAS", item(ItemState.SUCCEEDED), item(ItemState.TRANSFERRING)),
            job("n", "NAS", item(ItemState.QUEUED)),
        ), handled = 1)
        assertEquals("已处理 1/3 张 · 1 张处理中", newJob.second)
    }

    // 宿主：任务轮到前后的 FAILED 归属与「已处理」按组累计。
    @Test fun `run host accumulates handled per group and tracks started jobs`() {
        var s = UploadRunHost.UploadRunState(
            done = 0, total = 3,
            groups = mapOf("g1" to UploadRunHost.GroupRun(2), "g2" to UploadRunHost.GroupRun(1)),
            jobGroupKeys = mapOf("a" to "g1", "b" to "g2"),
        )
        assertEquals(emptySet<String>(), s.startedJobIds)
        assertNull(s.afterItemStarted("a", "p1"))
        s = s.afterJobStarted("a")
        s = s.afterItemStarted("a", "p1")!!.afterItemStarted("a", "p2")!!
        s = s.afterItemBoundary("a", "p2").afterItemBoundary("a", "p1")
        s = s.afterJobStarted("b").afterItemStarted("b", "p3")!!.afterItemBoundary("b", "p3")
        assertEquals(setOf("a", "b"), s.startedJobIds)
        assertEquals(2, s.groups.getValue("g1").handled)
        assertEquals(1, s.groups.getValue("g2").handled)
        assertEquals(2, s.groups.getValue("g1").baseline)
        assertEquals(3, s.done)
        assertTrue(s.activeItemIds.isEmpty())
    }

    @Test fun `active group stop remains available with only settled rows and wrong-job stop is ignored`() {
        val jobs = listOf(job("a", "NAS", item(ItemState.SUCCEEDED), targetId = "t1"))
        val run = UploadRunHost.UploadRunState(
            done = 0, total = 2, jobGroupKeys = mapOf("a" to "t1", "b" to "t2"),
        ).afterJobStarted("a").afterItemStarted("a", "p1")!!
        assertEquals(listOf("a"), tasksGroups(jobs, run.activeGroupKey, run).single().cardJobIds)
        assertEquals(run, stopRunInGroup(run, "t1"))
        assertNull(stopRunInGroup(run, "t2"))
        assertEquals(run, run.afterStopRequested(run.token, "b"))
        assertEquals(run, run.afterStopRequested(Any(), null))

        val jobStopped = run.afterStopRequested(run.token, "a")
        assertTrue(jobStopped.stoppingJob)
        assertFalse(jobStopped.stopping)
        assertNull(jobStopped.afterItemStarted("a", "p2"))
        val next = jobStopped.afterItemBoundary("a", "p1").afterJobStarted("b")
        assertNotNull(next.afterItemStarted("b", "p2"))

        val allStopped = run.afterStopRequested(run.token, null)
        assertTrue(stopRunInGroup(allStopped, "t1")!!.stopping)
        assertNull(allStopped.afterItemStarted("a", "p2"))
        assertEquals(1, allStopped.afterItemBoundary("a", "p1").done)
    }

    // 运行期间：只有本场参与的批次（已开始/排队）随活跃组显示；同目标下历史已结清批次不进入卡片，
    // 已结清批次标题为“已完成”而非“待人工处理”。
    @Test fun `active group only exposes run jobs and settled batches read as completed`() {
        val settled = job("old", "NAS", item(ItemState.SUCCEEDED), item(ItemState.SKIPPED), targetId = "t1")
        val queued = job("b", "NAS", item(ItemState.QUEUED), targetId = "t1")
        val other = job("c", "NAS2", item(ItemState.QUEUED), targetId = "t2")
        val run = UploadRunHost.UploadRunState(
            done = 0, total = 2, jobGroupKeys = mapOf("a" to "t1", "b" to "t1", "c" to "t2"),
        ).afterJobStarted("a").afterItemStarted("a", "p1")!!
        val active = tasksGroups(listOf(settled, queued, other), run.activeGroupKey, run).filter { it.key == "t1" }.single()
        assertEquals(listOf("b"), active.cardJobIds)   // "a" 已无未决项且不在 jobs 列表；old 不属于本场
        // done 只数 SUCCEEDED（SKIPPED 计入 skipped），所以 1 成功 + 1 跳过 = 远端已核实 1/2。
        assertEquals("已完成 · 远端已核实 1/2", jobCardTitle(settled.counts))
        // 仍有未决项（冲突待处理）的批次照旧带「待处理 n 张」，不会落到“已完成”。
        assertEquals("待处理 1 张 · 远端已核实 0/1", jobCardTitle(summarizeJob(listOf(item(ItemState.CONFLICT_WAITING)))))
        // 无 run 信息时（旧调用方式）同样不把历史已结清批次拉回卡片：活跃组只暴露有未决项的批次。
        assertEquals(listOf("b"), tasksGroups(listOf(settled, queued), "t1").single().cardJobIds)
    }

    @Test fun `run totals only count participating jobs and keyed by group key`() {
        val jobs = listOf(
            job("a", "NAS", item(ItemState.QUEUED), item(ItemState.FAILED), targetId = "t1"),
            job("b", "NAS", item(ItemState.QUEUED), targetId = "t1"),
            job("c", "NAS", item(ItemState.QUEUED), targetId = "t2"),
            job("legacy", "NAS", item(ItemState.QUEUED), targetId = null),
        )
        assertEquals(mapOf("t1" to 2, "job:legacy" to 1), computeRunGroupTotals(jobs, listOf("a", "legacy")))
    }

    // 运行期间仅保留需人工处理（冲突/待核对）批次的入口；纯待上传/失败批次的明细行隐藏。
    @Test fun `during a run only batches needing attention keep their row`() {
        assertEquals(false, needsAttentionDuringRun(summarizeJob(listOf(item(ItemState.QUEUED), item(ItemState.TRANSFERRING)))))
        assertEquals(false, needsAttentionDuringRun(summarizeJob(listOf(item(ItemState.FAILED), item(ItemState.SUCCEEDED)))))
        assertEquals(true, needsAttentionDuringRun(summarizeJob(listOf(item(ItemState.QUEUED), item(ItemState.CONFLICT_WAITING)))))
        assertEquals(true, needsAttentionDuringRun(summarizeJob(listOf(item(ItemState.RECONCILIATION_REQUIRED)))))
        assertEquals(true, needsAttentionDuringRun(summarizeJob(listOf(item(ItemState.COMMITTED_TIME_UNKNOWN)))))
    }

    @Test fun `mixed job retained and needs you group sorts first`() {
        val groups = tasksGroups(listOf(
            job("queued", "A", item(ItemState.QUEUED)),
            job("mixed", "B", item(ItemState.SUCCEEDED), item(ItemState.CONFLICT_WAITING)),
        ))
        assertEquals(listOf("B", "A"), groups.map { it.label })
        assertEquals(0, groups.first().pendingCount)
        assertEquals(listOf("mixed"), groups.first().jobIds)
    }

    // ---- 2026-11-04 "失败后直接重新上传"：触发上传前的自动重试筛选与结算 ----

    @Test fun `all failed items are auto retryable`() {
        fun itemWithId(id: String, state: ItemState, phase: CommitPhase = CommitPhase.NONE) =
            item(state, phase).copy(id = id)
        val items = listOf(
            itemWithId("settled-1", ItemState.FAILED),
            itemWithId("settled-2", ItemState.FAILED, CommitPhase.COMMITTED), // FAILED+COMMITTED 一并放开（不可达形态，撞名只转冲突）
            itemWithId("rename-issued", ItemState.FAILED, CommitPhase.RENAME_ISSUED), // 2026-11-04：走 recoverAfterRenameIssued 安全恢复
            itemWithId("queued", ItemState.QUEUED),
            itemWithId("conflict", ItemState.CONFLICT_WAITING),
            itemWithId("reconcile", ItemState.RECONCILIATION_REQUIRED),
            itemWithId("done", ItemState.SUCCEEDED),
        )
        assertEquals(listOf("settled-1", "settled-2", "rename-issued"), retryableItemIds(items))
    }

    // queue.retry 对不可重试项静默跳过（批量返回值不区分单项）——唯一诚实观测是重读状态：
    // 仍处于可重试失败态的项计为跳过，且跳过只计入反馈、不阻断其余项。
    @Test fun `retry outcome counts skipped items without blocking the rest`() {
        assertEquals(2 to 1, retryOutcome(listOf("a", "b", "c"), stillFailed = setOf("c")))
        assertEquals(0 to 0, retryOutcome(emptyList(), stillFailed = setOf("x")))
        assertEquals(0 to 2, retryOutcome(listOf("a", "b"), stillFailed = setOf("a", "b")))
        assertEquals(2 to 0, retryOutcome(listOf("a", "b"), stillFailed = emptySet()))
    }

    // SingleWriterUploadQueue.retry 在同一把 pump 锁内同步 advanceItem，目标组只剩失败项且
    // 全部重试仍失败时，runJob 因无 startable 项 Rejected("该目标没有待上传的照片")——反馈文案
    // 绝不能被它盖住。以下用例钉住 retryRunFeedback 的如实反馈。
    @Test fun `feedback stays honest when every retry failed and nothing ran`() {
        // ran=0、重试全部仍失败：含「重试后仍失败」，绝不含「没有待上传」。
        val t = retryRunFeedback(ran = 0, retried = 0, stillFailed = 2, rejected = "该目标没有待上传的照片")
        assertEquals("2 张重试后仍失败（原因见任务详情）", t)
    }

    @Test fun `feedback says retried not zero tasks when every retry succeeded`() {
        // ran=0、重试全部成功：含「已重试」，不出现「0 个任务」。
        val t = retryRunFeedback(ran = 0, retried = 2, stillFailed = 0, rejected = "该目标没有待上传的照片")
        assertEquals("已重试 2 张失败项", t)
    }

    @Test fun `feedback mixes started retried and still failed`() {
        val t = retryRunFeedback(ran = 1, retried = 2, stillFailed = 1, rejected = null)
        assertEquals("已开始上传：1 个任务，已重试 2 张失败项，1 张重试后仍失败（原因见任务详情）", t)
        // 无重试、只有推进：维持原有 message 文案。
        assertEquals("已开始上传：3 个任务", retryRunFeedback(ran = 3, retried = 0, stillFailed = 0, rejected = null))
    }

    @Test fun `feedback null without retries or progress keeps original fail path`() {
        // retryIds 空、ran=0：返回 null，调用方维持原 fail（rejected 文案兜底）。
        assertNull(retryRunFeedback(ran = 0, retried = 0, stillFailed = 0, rejected = "该目标没有待上传的照片"))
        assertNull(retryRunFeedback(ran = 0, retried = 0, stillFailed = 0, rejected = null))
    }

    // ---- 「全部上传」聚合（2026-11-05）----

    private fun uploadAllIds(jobs: List<UploadJobSummary>) = tasksUploadAllJobIds(tasksGroups(jobs), jobs)

    @Test fun `upload all aggregates every uploadable group in display order`() {
        val jobs = listOf(
            job("plain", "NAS2", item(ItemState.FAILED), targetId = "t2", createdAt = Instant.ofEpochSecond(4)),
            job("old", "NAS1", item(ItemState.QUEUED), targetId = "t1", createdAt = Instant.EPOCH),
            job("conflict", "NAS1", item(ItemState.CONFLICT_WAITING), targetId = "t1", createdAt = Instant.ofEpochSecond(3)),
            job("new", "NAS1", item(ItemState.STAGED), targetId = "t1", createdAt = Instant.ofEpochSecond(2)),
        )
        val groups = tasksGroups(jobs)
        assertEquals(listOf("t1", "t2"), groups.map { it.key })
        assertEquals(listOf("conflict", "new", "old"), groups.first().cardJobIds)
        assertEquals(listOf("new", "old", "plain"), tasksUploadAllJobIds(groups, jobs))
    }

    @Test fun `upload all skips groups and jobs that cannot advance`() {
        val jobs = listOf(
            job("conflict", "NAS", item(ItemState.CONFLICT_WAITING), targetId = "t1"),
            job("ok", "NAS", item(ItemState.QUEUED), targetId = "t2"),
            job("done", "NAS", item(ItemState.SUCCEEDED), targetId = "t3"),
        )
        assertEquals(listOf("ok"), uploadAllIds(jobs))
        // 同组内混有冲突任务：冲突任务不进聚合（与 runAllPending 的 pendingUploadJobIds 同源）。
        val mixed = listOf(
            job("c", "NAS", item(ItemState.CONFLICT_WAITING), targetId = "t1"),
            job("q", "NAS", item(ItemState.QUEUED), targetId = "t1"),
        )
        assertEquals(listOf("q"), uploadAllIds(mixed))
    }

    @Test fun `upload all is empty without uploadable groups and button disabled`() {
        assertTrue(uploadAllIds(emptyList()).isEmpty())
        assertTrue(uploadAllIds(listOf(job("c", "NAS", item(ItemState.CONFLICT_WAITING)))).isEmpty())
        assertEquals(false, tasksUploadAllEnabled(emptyList(), busy = false))
    }

    @Test fun `loading jobs keep upload all disabled until eligible jobs are available`() {
        assertFalse(tasksUploadAllEnabled(tasksUploadAllJobIds(null), busy = false))
        assertFalse(tasksUploadAllEnabled(tasksUploadAllJobIds(emptyList()), busy = false))
        val loaded = listOf(job("queued", "NAS", item(ItemState.QUEUED)))
        assertTrue(tasksUploadAllEnabled(tasksUploadAllJobIds(loaded), busy = false))
    }

    @Test fun `upload all enabled follows busy like group upload button`() {
        assertEquals(true, tasksUploadAllEnabled(listOf("a"), busy = false))
        assertEquals(false, tasksUploadAllEnabled(listOf("a"), busy = true))
    }

    // 后台上传运行不置 busy：运行中「全部上传」同样禁用（否则点了只得到错误 Notice）。
    @Test fun `upload all disabled while a background upload is running`() {
        assertEquals(false, tasksUploadAllEnabled(listOf("a"), busy = false, uploading = true))
        assertEquals(true, tasksUploadAllEnabled(listOf("a"), busy = false, uploading = false))
    }

    @Test fun `group isUploadable matches runningCount or failedCount`() {
        val q = tasksGroups(listOf(job("q", "NAS", item(ItemState.QUEUED)))).single()
        val f = tasksGroups(listOf(job("f", "NAS", item(ItemState.FAILED)))).single()
        assertTrue(q.isUploadable())
        assertTrue(f.isUploadable())
        assertEquals(false, q.copy(runningCount = 0, failedCount = 0).isUploadable())
    }
}
