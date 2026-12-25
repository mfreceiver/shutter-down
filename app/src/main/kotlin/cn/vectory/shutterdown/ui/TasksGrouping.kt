// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.automirrored.filled.List
import cn.vectory.shutterdown.core.UploadHistoryEntry
import cn.vectory.shutterdown.core.UploadJobCounts
import cn.vectory.shutterdown.core.UploadJobSummary

/**
 * 上传页分组（纯函数，可单测）：按上传目标分组；每组给目标名、该目标下待上传的照片数与执行入口（jobIds）。
 *
 * v0.1.5：
 * - 4.4 根因：旧 pendingCount 只数 counts.running（QUEUED/STAGED/TRANSFERRING），而待上传 tab 的照片集合
 *   （pendingSendPhotoIds）含绑在 FAILED 项上的照片——曾上传失败的照片在 tab 里仍是待上传，这里却算 0，
 *   于是显示「没有待上传的照片」。现在 pendingCount = running + failedAutoRetryable（全部 FAILED 项，
 *   含 RENAME_ISSUED 未决提交——也可由「上传」入口恢复），与待上传 tab 对齐。2026-11-04 起
 *   "失败后直接重新上传，上传失败不要阻碍未来的上传"：「上传」按钮在组内只剩失败项时也可点
 *   （runningCount>0 || failedCount>0），失败项由 runJobIds 先经 queue.retry 重新入队再推进（RENAME_ISSUED
 *   行由引擎 recoverAfterRenameIssued 安全恢复，证明不了归属转待核对）；2026-11-04：上传入口
 *   不显示失败信息，组头副标题只报待上传总数（含失败项，走 pendingCount 口径）。
 * - 4.1（2026-11-05 修订）：原「纯失败任务无批次卡」会让组头有 N 张待上传却看不到对应批次。现在组内
 *   每个未决任务（unresolved>0，含只剩已定论失败项的任务）都有批次卡（[hasTaskCard]），批次卡的
 *   「待上传 n 张」同口径（running + failedAutoRetryable；有冲突的批次也会拼上，见 [jobCardTitle]），
 *   组头 N = 各批次 n 之和。凡有批次卡的任务不进历史区（[visibleHistory] 同口径），失败任务只在上区。
 * needsYou>0 的组排在最前。[cardJobIds] = 上区要显示卡片的任务（⊆ [jobIds]）。
 */
data class TasksTargetGroup(
    val label: String,
    val pendingCount: Int,
    val jobIds: List<String>,
    val needsYou: Boolean,
    val cardJobIds: List<String> = jobIds,
    /** 可由 runJob 直接推进的张数（QUEUED/STAGED/TRANSFERRING）；失败项走 queue.retry 重新入队。 */
    val runningCount: Int = pendingCount,
    /** 失败、仍在待上传 tab 的张数（含在 pendingCount 内，2026-11-04 含 RENAME_ISSUED 未决提交——
     *  点上传走引擎安全恢复）；>0 时「上传」也可点（点后自动重试）。 */
    val failedCount: Int = 0,
    /** 2026-11-05：LazyColumn 稳定 key，与 [tasksGroups] 分组口径一致（targetId ?: "job:$jobId"）。
     *  label 只是服务器昵称，同名/同服务器多目标会重复，不能当 key（重复 key 会抛 IllegalArgumentException）。 */
    val key: String = label,
    /** 冻结快照里的「共享 / 文件夹」展示路径（UploadJobSummary.targetPath）；空 = 读不到/根目录无共享名。 */
    val targetPath: String = "",
    /** legacy 组（任务无 targetId，v5→v6 迁移前创建）：按 job 单独成组，标题标「旧任务」。 */
    val legacy: Boolean = false,
    /** 同（服务器名, 路径, legacy）出现多组时的序号（从 1 起；0 = 不需要区分）。 */
    val ordinal: Int = 0,
    /** 组内各任务冻结的 targetPath 不一致（目标被编辑后旧批次仍指向旧 share/dir）：组路径行取最新值，
     *  批次行各自显示自己的路径，避免组卡写新路径却把旧批次传到旧路径（见 [jobCardPathLine]）。 */
    val pathsDiffer: Boolean = false,
    /** 目标（Target）昵称（UploadJobSummary.targetName，取最新任务）；空 = 读不到，标题退化为只有服务器名。 */
    val targetName: String = "",
    val attentionCount: Int = 0,
) {
    /** 组卡第一行：「目标昵称 @ 服务器昵称」（目标昵称读不到则只有服务器昵称；同名多组追加序号）。 */
    val headline: String get() = groupHeadline(label, ordinal, targetName)
    /** 组卡第二行：目标路径（legacy 追加「旧任务」）；无内容为空串。 */
    val pathLine: String get() = groupPathLine(targetPath, legacy)
    /** 自解释的单行标题「目标昵称 @ 服务器昵称 / 目标路径」（legacy 末尾「· 旧任务」），用于无障碍描述与测试。 */
    val title: String get() = groupTitle(label, targetPath, legacy, ordinal, targetName)
}

/** 组卡标题：「目标昵称 @ 服务器昵称」（2026-11-05）；目标昵称为空只显示服务器昵称；
 *  同名多组时在末尾追加序号「A @ NAS（2）」。 */
internal fun groupHeadline(label: String, ordinal: Int = 0, targetName: String = ""): String {
    val base = if (targetName.isBlank()) label else "$targetName @ $label"
    return if (ordinal > 0) "$base（$ordinal）" else base
}

/** 目标路径行：普通组 = 路径；legacy 组 = 「路径 · 旧任务」（路径空则只有「旧任务」）。 */
internal fun groupPathLine(targetPath: String, legacy: Boolean): String = when {
    !legacy -> targetPath
    targetPath.isBlank() -> LEGACY_GROUP_TAG
    else -> "$targetPath · $LEGACY_GROUP_TAG"
}

/** 自解释标题：「服务器名 / 共享 / 文件夹」；legacy 末尾追加「· 旧任务」。 */
internal fun groupTitle(label: String, targetPath: String, legacy: Boolean, ordinal: Int = 0, targetName: String = ""): String {
    val head = groupHeadline(label, ordinal, targetName)
    val base = if (targetPath.isBlank()) head else "$head / $targetPath"
    return if (legacy) "$base · $LEGACY_GROUP_TAG" else base
}

internal const val LEGACY_GROUP_TAG = "旧任务"

/** 批次行的目标路径提示：仅当组内各任务冻结路径不一致时返回该批自己的路径（路径读不到 → 「路径未记录」），
 *  一致时返回 null（避免与组卡路径行冗余）。 */
internal fun jobCardPathLine(group: TasksTargetGroup, job: UploadJobSummary): String? =
    if (!group.pathsDiffer) null else job.targetPath.ifBlank { "路径未记录" }

/** 任务是否在组内显示批次卡：任一未决项（unresolved>0，含已定论失败项）。
 *  2026-11-05 口径统一：组头「待上传 N 张」= Σ(running + failedAutoRetryable)，两者都是 unresolved 的子集，
 *  所以凡对 N 有贡献的任务必有批次卡。旧口径 `unresolved - failedSettled > 0` 会让「只剩已定论失败项」的
 *  任务计入 N 却没有批次卡（组头有数、组内无批次）。失败项由目标组/批次的「上传」入口自动重试（runJobIds）。 */
internal fun hasTaskCard(job: UploadJobSummary): Boolean = job.counts.unresolved > 0

/** 参与本场运行的组显示进度，其余组只显示待上传总数。 */
internal fun groupSubtitle(group: TasksTargetGroup, run: GroupRunView? = null): String = when {
    run != null -> groupRunProgress(run)
    group.pendingCount <= 0 -> "暂无待上传，下方任务需处理"
    else -> "待上传 ${group.pendingCount} 张"
}

/** 目标组稳定键（[tasksGroups] 分组口径）：targetId（任务创建时冻结）；legacy 行读不到时按 jobId 单独成组。 */
internal fun tasksGroupKey(job: UploadJobSummary): String = job.targetId ?: "job:${job.jobId}"

/** 本场运行各目标组的开跑基线张数（key = [tasksGroupKey]）：只统计参与运行的任务（[jobIds]），
 *  张数口径同组头 N（running + failedAutoRetryable）；为 0 的组不入表。 */
internal fun computeRunGroupTotals(jobs: List<UploadJobSummary>, jobIds: Collection<String>): Map<String, Int> {
    val ids = jobIds.toSet()
    return jobs.filter { it.jobId in ids }
        .groupBy(::tasksGroupKey)
        .mapValues { (_, js) -> js.sumOf { it.counts.running + it.counts.failedAutoRetryable } }
        .filterValues { it > 0 }
}

/** Group progress combines the host's settled/claimed counts with the persisted pending counts. */
internal data class GroupRunView(
    val total: Int,
    val handled: Int,
    val remaining: Int,
    val failedThisRun: Int,
    val inFlight: Int,
)

internal fun groupRunView(
    group: TasksTargetGroup,
    jobs: List<UploadJobSummary>,
    baseline: Int,
    handled: Int,
    startedJobIds: Set<String>,
    inFlight: Int,
): GroupRunView {
    val members = jobs.filter { it.jobId in group.jobIds }
    val failedThisRun = members.filter { it.jobId in startedJobIds }.sumOf { it.counts.failedAutoRetryable }
    val unstartedFailed = members.filter { it.jobId !in startedJobIds }.sumOf { it.counts.failedAutoRetryable }
    val remaining = members.sumOf { it.counts.running } + unstartedFailed
    return GroupRunView(maxOf(baseline, handled + remaining, handled + inFlight), handled, remaining, failedThisRun, inFlight)
}

internal fun groupRunProgress(view: GroupRunView): String {
    val n = view.total
    val failedSuffix = if (view.failedThisRun > 0) " · 失败 ${view.failedThisRun} 张" else ""
    return when {
        view.inFlight > 0 -> "已处理 ${view.handled}/$n 张 · ${view.inFlight} 张处理中$failedSuffix"
        view.remaining == 0 && view.failedThisRun > 0 -> "共 $n 张，失败 ${view.failedThisRun} 张"
        view.handled > 0 -> "已处理 ${view.handled}/$n 张$failedSuffix"
        else -> "共 $n 张，等待上传$failedSuffix"
    }
}

internal fun TasksTargetGroup.showBatch(job: UploadJobSummary, expanded: Boolean, inFlight: Int = 0): Boolean =
    expanded || pathsDiffer || needsAttentionDuringRun(job.counts) ||
        job.counts.failedAutoRetryable > 0 || (job.counts.transferring > 0 && inFlight == 0)

internal fun needsAttentionDuringRun(counts: UploadJobCounts): Boolean =
    counts.needsYou > 0 || counts.unresolved - counts.running - counts.failedAutoRetryable > 0

internal fun stopRunInGroup(run: UploadRunHost.UploadRunState?, groupKey: String): UploadRunHost.UploadRunState? =
    run?.takeIf { it.activeGroupKey == groupKey }

internal fun activeBatchItemCount(run: UploadRunHost.UploadRunState?, jobId: String): Int =
    run?.takeIf { it.activeJobId == jobId }?.activeItemIds?.size ?: 0

internal fun groupProgressForRun(
    group: TasksTargetGroup,
    members: List<UploadJobSummary>,
    run: UploadRunHost.UploadRunState?,
): GroupRunView? {
    val progress = run?.groups?.get(group.key) ?: return null
    val activeJob = run.activeJobId?.takeIf { it in group.jobIds }
    return groupRunView(group, members, progress.baseline, progress.handled, run.startedJobIds,
        inFlight = activeJob?.let { activeBatchItemCount(run, it) } ?: 0)
}

/**
 * 本场参与指定目标组的任务 ID（已开始或已排队）。用于运行期间展开组头时只放行本场批次，
 * 不拉入该目标下历史已结清的旧批次——否则已完成/已跳过的旧批次会被误标为“待人工处理”。
 */
internal fun activeRunJobIds(run: UploadRunHost.UploadRunState?, groupKey: String?): Set<String> {
    if (run == null || groupKey == null) return emptySet()
    return run.jobGroupKeys.filterValues { it == groupKey }.keys
}

internal fun tasksGroups(
    jobs: List<UploadJobSummary>,
    activeGroupKey: String? = null,
    run: UploadRunHost.UploadRunState? = null,
): List<TasksTargetGroup> {
    // 2026-11-05 分组口径修复：按 targetId（任务创建时冻结）分组，不再按 targetLabel（label 只是
    // 服务器昵称——两台服务器同名、或同一服务器多个目标时会错误合组）。targetId 读不到（legacy 行）
    // 时按 jobId 单独成组，绝不因缺失合错组；label 仍作组标题展示。
    // 2026-11-28：活跃组放行范围收窄为本场参与的 job（见 [activeRunJobIds]），不再拉入历史已结清批次。
    val runJobs = if (activeGroupKey != null) activeRunJobIds(run, activeGroupKey) else emptySet()
    val groups = jobs.filter { it.counts.unresolved > 0 || tasksGroupKey(it) == activeGroupKey && it.jobId in runJobs }
        .groupBy(::tasksGroupKey)
        .map { (groupKey, groupJobs) ->
            val sorted = groupJobs.sortedByDescending { it.createdAt.toEpochMilli() }
            // 标题取最新任务的冻结快照：服务器名 + 「共享 / 文件夹」，同一服务器多目标靠路径区分。
            val newest = sorted.first()
            TasksTargetGroup(
                label = newest.targetLabel,
                key = groupKey,
                targetPath = newest.targetPath,
                targetName = newest.targetName,
                pathsDiffer = groupJobs.mapTo(HashSet()) { it.targetPath }.size > 1,
                legacy = newest.targetId == null,
                pendingCount = groupJobs.sumOf { it.counts.running + it.counts.failedAutoRetryable },
                jobIds = sorted.map { it.jobId },
                attentionCount = groupJobs.sumOf { it.counts.needsYou },
                needsYou = groupJobs.any { it.counts.needsYou > 0 },
                cardJobIds = sorted.filter { hasTaskCard(it) || groupKey == activeGroupKey && it.jobId in runJobs }.map { it.jobId },
                runningCount = groupJobs.sumOf { it.counts.running },
                failedCount = groupJobs.sumOf { it.counts.failedAutoRetryable },
            )
        }
        .sortedByDescending { it.needsYou }
        .disambiguateTitles()
    return groups
}

/** 目标组是否可上传：与组头「上传」按钮同口径（有可推进项或失败项；失败项点上传先自动重试）。 */
internal fun TasksTargetGroup.isUploadable(): Boolean = runningCount > 0 || failedCount > 0

/**
 * 「全部上传」要发起的 jobId（纯函数）：页面上所有可上传分组按显示顺序展开，再与 [pendingUploadJobIds]
 * （runAllPending 同源判定：startable>0 或 failedAutoRetryable>0）取交集——组内仅含冲突/待核对等
 * 不可推进的任务不进聚合。无可上传分组 → 空（按钮禁用）。
 */
internal fun tasksUploadAllJobIds(groups: List<TasksTargetGroup>, jobs: List<UploadJobSummary>): List<String> {
    val startable = pendingUploadJobIds(jobs).toSet()
    return groups.filter { it.isUploadable() }.flatMap { it.jobIds }.filter { it in startable }.distinct()
}

internal fun tasksUploadAllJobIds(jobs: List<UploadJobSummary>?): List<String> =
    if (jobs.isNullOrEmpty()) emptyList() else tasksUploadAllJobIds(tasksGroups(jobs), jobs)

/** 「全部上传」按钮是否可点：有可聚合的任务、不忙（与组头「上传」按钮同口径：!uploadUi.busy），
 *  且没有后台上传在运行（后台运行不置 busy，此时再点只会得到错误 Notice）。 */
internal fun tasksUploadAllEnabled(uploadAllJobIds: List<String>, busy: Boolean, uploading: Boolean = false): Boolean =
    uploadAllJobIds.isNotEmpty() && !busy && !uploading

/** 完整标题（服务器名 + 路径 + legacy）相同的多组追加序号（"NAS（1）""NAS（2）"，按当前列表顺序）；
 *  标题已唯一的组不变——同一服务器多目标靠路径区分，不再无谓加序号。 */
internal fun List<TasksTargetGroup>.disambiguateTitles(): List<TasksTargetGroup> {
    fun identity(g: TasksTargetGroup) = listOf(g.targetName, g.label, g.targetPath, g.legacy)
    val duplicated = groupingBy(::identity).eachCount().filterValues { it > 1 }.keys
    if (duplicated.isEmpty()) return this
    val seen = HashMap<List<Any>, Int>()
    return map { g ->
        val id = identity(g)
        if (id !in duplicated) g else g.copy(ordinal = seen.merge(id, 1, Int::plus)!!)
    }
}

/** 上区任务卡主标题显示状态与远端核实进度：
 *  待处理 a 张 · 上传中/已中断 · 待上传 b 张；三者都没有时为「待人工处理」。
 *  2026-11-05：有冲突且仍有待上传时拼「待处理 a 张 · 待上传 b 张」，只剩冲突时
 *  不变（「待处理 a 张」）。b = running + failedAutoRetryable，与组头 N 同口径，组头 N = 各批次 b 之和
 *  [inFlight] 取自本批运行已领取的项。没有领取项时，持久化的 TRANSFERRING 表示中断遗留。 */
internal fun jobCardTitle(counts: UploadJobCounts, inFlight: Int = 0): String {
    val pending = counts.running + counts.failedAutoRetryable
    val verification = counts.verification
    return buildList {
        if (counts.needsYou > 0) add("待处理 ${counts.needsYou} 张")
        if (inFlight > 0) {
            add("上传中 $inFlight 张")
            if (pending > inFlight) add("待上传 ${pending - inFlight} 张")
        } else {
            if (counts.transferring > 0) add("已中断")
            if (pending > 0) add("待上传 $pending 张")
        }
        // 2026-11-28：运行组展开后的历史已结清批次不应落到「待人工处理」——无未决项即“已完成”。
        if (isEmpty() && verification.localCopiesForManualHandling == 0) {
            add(if (counts.unresolved == 0) "已完成" else "待人工处理")
        }
        add("远端已核实 ${verification.verified}/${counts.total}")
        if (verification.localCopiesForManualHandling > 0) add("需人工处理 ${verification.localCopiesForManualHandling} 张")
    }.joinToString(" · ")
}

/** 上区任务卡副标题（单行，界面里超长省略）：时间 + 一句话提示（下一步 / 失败数）。 */
internal fun jobCardSubtitle(counts: UploadJobCounts, timeText: String, inFlight: Int = 0): String {
    val manual = counts.unresolved - counts.running - counts.failed
    val hint = when {
        counts.needsYou > 0 -> "同名冲突或待核对，点击处理"
        counts.transferring > 0 && inFlight == 0 -> "已中断 ${counts.transferring} 张，点上传继续"
        counts.failedAutoRetryable > 0 && inFlight == 0 -> "失败 ${counts.failedAutoRetryable} 张，点上传重试"
        counts.failedAutoRetryable > 0 -> "失败 ${counts.failedAutoRetryable} 张"
        manual > 0 -> "含成功时间未知或待核对，点击查看"
        else -> "点击查看详情"
    }
    return "$timeText · $hint"
}

internal data class TasksSectionState(val jobsLoaded: Boolean, val history: List<UploadHistoryEntry>?)

internal fun tasksSectionState(
    jobsOrNull: List<UploadJobSummary>?,
    historyOrNull: List<UploadHistoryEntry>?,
): TasksSectionState = TasksSectionState(
    jobsLoaded = jobsOrNull != null,
    // Wait for jobs before exposing history, so live jobs never flash as archived.
    history = if (jobsOrNull != null && historyOrNull != null) visibleHistory(historyOrNull, jobsOrNull) else null,
)

/** 凡有批次卡的任务（[hasTaskCard]，即任一未决项：待上传/进行中/失败/待人工/提交结果未决）都不进历史区——
 *  它们留在上区处理（含仅剩已定论失败项的任务：2026-11-05 口径统一，失败批次卡「点上传重试」，不再同时
 *  出现在历史区）。与上区共用 [hasTaskCard] 单一口径，一个任务只会出现在其中一区。 */
internal fun visibleHistory(history: List<UploadHistoryEntry>, jobs: List<UploadJobSummary>): List<UploadHistoryEntry> {
    val blocked = jobs.filter(::hasTaskCard).mapTo(HashSet()) { it.jobId }
    return history.filter { it.jobId !in blocked }
}
