// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.time.Clock
import java.util.UUID

/** A lightweight adapter that can be recreated without losing remote state between operations. */
interface StatelessRemoteTarget : RemoteTargetPort

/**
 * The app owns one queue instance per process. The pump excludes other execution entry points
 * for the whole run, including worker settlement between jobs. Within that gate each item has one claimant,
 * so only its worker can advance its lease, journal and remote commit. Enqueue may append new
 * IDs transactionally and cannot advance an existing item.
 */
class SingleWriterUploadQueue(
    private val store: UploadQueueStore,
    /** Fake debug remote or the real SMB adapter, chosen by the app layer from the frozen target snapshot. */
    private val remoteFactory: (TargetSnapshot) -> RemoteTargetPort,
    /** Renders the upload JPEG (q80, no EXIF) using the revision frozen when the item was created. */
    private val renderUploadJpeg: suspend (photoId: String, expectedRevision: Long) -> VaultResult<ByteArray>,
    private val gestures: GestureValidator,
    private val clock: Clock,
    private val maxConcurrentItems: Int = 3,
    maxConcurrentEncodes: Int = 1,
    private val tryStartJob: (jobId: String) -> Boolean = { true },
    private val onJobFinished: (jobId: String) -> Unit = {},
    /** Called at claim time. The host atomically checks stop and registers the in-flight item. */
    private val tryStartItem: (jobId: String, itemId: String) -> Boolean = { _, _ -> true },
    private val onItemBoundary: (jobId: String, itemId: String) -> Unit = { _, _ -> },
    /** Presentation metadata only. The provider must not acquire or initialize a remote adapter. */
    private val remotePresentation: (TargetSnapshot) -> UploadRemotePresentation = { UploadRemotePresentation() },
) : UploadQueuePort {

    init { require(maxConcurrentItems in 1..3) }

    private val pump = Mutex()
    private val encodePermits = Semaphore(maxConcurrentEncodes)
    private val claimLock = Any()
    private val activeClaims = mutableSetOf<String>()
    private val progressFlow = MutableStateFlow<Map<String, TransferProgress>>(emptyMap())
    override val transferProgress: Flow<Map<String, TransferProgress>> = progressFlow.asStateFlow()

    private val queries = UploadQueueQueries(store, remotePresentation)
    private val destinations = UploadQueueDestinations(store, remoteFactory, MAX_LEGACY_REMOTES, PREVIEW_MAX_BYTES)
    private val itemRunner = UploadQueueItemRunner(
        store,
        destinations,
        renderUploadJpeg = { photoId, revision ->
            encodePermits.withPermit { renderUploadJpeg(photoId, revision) }
        },
        gestures = gestures,
        clock = clock,
        reportProgress = { progress -> progressFlow.update { it + (progress.itemId to progress) } },
        clearProgress = ::clearProgress,
    )

    private fun clearProgress(itemId: String) {
        progressFlow.update { it - itemId }
    }

    override val jobs: Flow<List<UploadJobSummary>> =
        store.jobUpdates().onStart { emit(Unit) }.map { store.jobIds().mapNotNull(queries::summaryOf) }

    override fun job(jobId: String): Flow<UploadJobDetail?> =
        store.jobUpdates().onStart { emit(Unit) }.map { queries.detailOf(jobId) }

    override fun remotePreview(itemId: String, identity: RemoteIdentity): Flow<RemotePreviewState> =
        destinations.remotePreview(itemId, identity)

    override suspend fun createJob(photoIds: List<String>, targetId: String, gesture: UnlockedUserGesture): VaultResult<String> {
        if (photoIds.isEmpty()) return VaultResult.Rejected("empty selection")
        if (!gestures.isCurrent(gesture)) return VaultResult.Rejected("requires current authorization")
        val snapshot = store.targetSnapshot(targetId) ?: return VaultResult.Rejected("unknown target")
        val candidates = store.validateCandidates(photoIds) ?: return VaultResult.Rejected("a selected photo is missing, leased, unnamed, or no longer active")
        // Direction note (2026-11): an unproven orientation (0, pending confirmation)
        // no longer blocks upload — the photo was sorted by the user in the 整理 tab and the renderer
        // already renders 0 as NORMAL(1). The editor's confirmation remains an optional tool.
        // 2026-11-05（同目标合单）：同一 targetId 已有未完成任务（存在未结项，口径见
        // [itemUnresolved]）时，新选照片**追加为该任务的新 UploadItem**（沿用该任务创建时冻结的目标
        // 快照，不新建 job、不改既有冻结项），而不是再建一个任务；无未完成任务才走下方新建路径。
        // 追加项与新建项走完全相同的 validateCandidates 冻结/校验路径，且在存储事务内原子落库。
        val openJobId = store.openJobIdForTarget(targetId)
        if (openJobId != null) {
            // 沿用既有 job 的冻结快照：追加项与该任务既有项共享同一目的地身份（configVersion/endpoint）。
            // 目标被编辑过（既有快照 ≠ 当前快照）时不合入——新选择按现行规则去"当前"目录，新建任务。
            val frozen = store.itemsOf(openJobId).firstOrNull()?.target
            if (frozen != null && frozen == snapshot) {
                val appended = candidates.map { queuedItem(it, frozen) }
                try {
                    if (store.appendToJobTxn(openJobId, targetId, appended)) {
                        OpDebugLog.info(OpDebugCategory.UPLOAD, "追加 ${appended.size} 张到既有任务 job=$openJobId")
                        return VaultResult.Success(openJobId)
                    }
                } catch (e: IllegalArgumentException) {
                    return VaultResult.Rejected("照片状态已变化，请重新选择")
                } catch (e: IllegalStateException) {
                    return VaultResult.Rejected("照片状态已变化，请重新选择")
                }
                // append 落入事务时发现任务已全部结清（竞态）：回退走下方新建路径。
            }
        }
        val jobId = "job-" + UUID.randomUUID()
        val items = candidates.map { queuedItem(it, snapshot) }
        // The storage-layer transaction re-verifies the target/server identity at enqueue; an
        // interleaved delete or edit surfaces here as a rejection (no job created), never a crash.
        try {
            store.createJobTxn(jobId, targetId, snapshot, clock.instant(), items)
        } catch (e: IllegalArgumentException) {
            return VaultResult.Rejected("目标已删除或配置已变更，请重新选择目标")
        } catch (e: IllegalStateException) {
            return VaultResult.Rejected("目标已删除或配置已变更，请重新选择目标")
        }
        // 三段流程：发送（整理/预分发）只定义目的地并冻结照片集合，不自动开泵——
        // 上传由用户在上传页按目标触发（runJob）。
        OpDebugLog.info(OpDebugCategory.UPLOAD, "创建上传任务 job=$jobId 张数=${items.size}")
        return VaultResult.Success(jobId)
    }

    /** 新入队项的统一构建（2026-11-05 同目标合单抽出）：新建与追加共用同一冻结字段集。 */
    private fun queuedItem(candidate: UploadCandidate, snapshot: TargetSnapshot) = UploadItem(
        id = "ui-" + UUID.randomUUID(), photoId = candidate.photoId, photoRevision = candidate.revision, target = snapshot,
        plannedName = candidate.plannedName, finalOutputName = candidate.plannedName, staged = null, state = ItemState.QUEUED,
        phase = CommitPhase.NONE, attempt = 0, partFileId = null, crcRenamed = false, conflictSeen = null,
        replaceUnsupported = false, note = null,
    )

    override suspend fun retry(itemIds: List<String>): VaultResult<Unit> = pump.withLock {
        val items = itemIds.distinct().mapNotNull { store.itemsOrNull(it) }
        val failed = items.filter { it.state == ItemState.FAILED }
        if (failed.isEmpty() && itemIds.isNotEmpty()) return@withLock VaultResult.Rejected("no retryable items")
        for (item in failed) itemRunner.advanceItem(item, retryFailed = true)
        VaultResult.Success(Unit)
    }

    override suspend fun decide(itemId: String, decision: ConflictDecision, gesture: UnlockedUserGesture): VaultResult<UploadItem> = pump.withLock {
        val observed = store.itemsOrNull(itemId) ?: return@withLock VaultResult.Rejected("unknown item")
        if (observed.state != ItemState.CONFLICT_WAITING || !gestures.isCurrent(gesture))
            return@withLock VaultResult.Success(observed)
        val item = store.claimUpload(observed) ?: return@withLock VaultResult.Rejected("upload item changed")
        destinations.guardEndpointFrozen(item)?.let {
            clearProgress(it.id)
            return@withLock VaultResult.Success(it)
        }
        val destination = item.attemptTarget ?: return@withLock VaultResult.Success(
            itemRunner.requireLocationReview(item).also(store::releaseUploadLease),
        )
        val after = itemRunner.decide(item, destination, decision, gesture)
        // 冲突决定只推进本任务内其余项（用户正在执行这个发送）。
        store.jobIds().firstOrNull { jobId -> store.itemsOf(jobId).any { it.id == after.id } }
            ?.let { jobId -> store.itemsOf(jobId).forEach { entry -> if (entry.id != after.id) itemRunner.advanceItem(entry) } }
        itemRunner.cleanupAfterSettlement(after)
        VaultResult.Success(after)
    }

    override suspend fun recheck(itemId: String): VaultResult<UploadItem> = pump.withLock {
        itemRunner.recheck(itemId)
    }

    override suspend fun abandonReconcile(itemId: String, gesture: UnlockedUserGesture): VaultResult<UploadItem> = pump.withLock {
        itemRunner.abandonReconcile(itemId, gesture)
    }

    /** Startup recovery: receipt→archive back-fill, then recover ONLY items that were mid-execution when
     *  the process died (TRANSFERRING — the committer's phase recovery decides what they do next).
     *  QUEUED/STAGED items are NOT auto-pumped（上传由用户在上传页按目标触发，见 [runJob]）；
     *  CONFLICT_WAITING/RECONCILIATION_REQUIRED await the user; FAILED stays failed (retry as usual).
     *  Never blindly cancels a TRANSFERRING item. Callers must invoke this from an IO dispatcher: the
     *  store seam is synchronous (the Room-backed implementation asserts off-main). */
    override suspend fun resumeAll(): VaultResult<Unit> = pump.withLock {
        store.sweepUnarchivedReceipts()
        var recovering = 0
        var skipped = 0
        for (jobId in store.jobIds()) {
            for (item in store.itemsOf(jobId)) {
                // Back-filled known-time receipts may have become DELETE_QUEUED after the app's
                // one startup sweep; clean those photos now rather than waiting for another launch.
                // 真的删除了才记逐项日志（见 [UploadQueueItemRunner.cleanupAfterSettlement]）；无事可做的已完成项只汇总计数。
                if (item.state == ItemState.SUCCEEDED) {
                    if (!itemRunner.cleanupAfterSettlement(item)) skipped++
                } else if (item.state == ItemState.TRANSFERRING || (item.stagePending && item.state == ItemState.QUEUED) ||
                    (item.phase == CommitPhase.RENAME_ISSUED && item.state == ItemState.FAILED &&
                        (item.staged == null || !store.stagedIntact(item.staged)))) {
                    recovering++
                    try {
                        itemRunner.advanceItem(item, retryFailed = true)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (e: Exception) {
                        OpDebugLog.record(OpDebugCategory.UPLOAD, "上传项未能领取 item=${item.id}", e)
                    }
                }
            }
        }
        if (skipped > 0) OpDebugLog.info(OpDebugCategory.CLEANUP, "启动恢复：跳过 $skipped 个已完成项（无需清理）")
        OpDebugLog.info(OpDebugCategory.UPLOAD, "启动恢复完成 中断项=$recovering")
        VaultResult.Success(Unit)
    }

    data class JobRunOutcome(
        val result: VaultResult<Unit>,
        val retriedIds: Set<String>,
        val retryStates: Map<String, ItemState>,
    )

    override suspend fun runJob(jobId: String): VaultResult<Unit> =
        runJobs(listOf(jobId), retryFailures = false).singleOrNull()?.result ?: VaultResult.Rejected("upload stopped")

    /** Jobs run in input order. Foreground mutations and recovery wait until the entire run releases the gate. */
    suspend fun runJobs(jobIds: List<String>, retryFailures: Boolean): List<JobRunOutcome> = pump.withLock {
        buildList {
            for (jobId in jobIds.distinct()) {
                if (!tryStartJob(jobId)) break
                try {
                    val items = store.itemsOf(jobId)
                    if (items.isEmpty()) {
                        add(JobRunOutcome(VaultResult.Rejected("unknown job"), emptySet(), emptyMap()))
                        continue
                    }
                    check(items.map { it.id }.toSet().size == items.size) { "duplicate upload item in job $jobId" }
                    val ready = items.filter {
                        it.state in setOf(ItemState.QUEUED, ItemState.STAGED, ItemState.TRANSFERRING) ||
                            (retryFailures && it.state == ItemState.FAILED)
                    }
                    val retriedIds = HashSet<String>()
                    val result = runWorkers(jobId, ready, retriedIds)
                    val after = store.itemsOf(jobId)
                    OpDebugLog.info(OpDebugCategory.UPLOAD,
                        "上传结束 job=$jobId 状态=${queries.stateCounts(after)}")
                    val retryStates = after.filter { it.id in retriedIds }.associate { it.id to it.state }
                    add(JobRunOutcome(result, retriedIds, retryStates))
                } finally {
                    onJobFinished(jobId)
                }
            }
        }
    }

    private suspend fun runWorkers(
        jobId: String,
        ready: List<UploadItem>,
        retriedIds: MutableSet<String>,
    ): VaultResult<Unit> {
        OpDebugLog.info(OpDebugCategory.UPLOAD, "开始上传 job=$jobId 可推进=${ready.size}")

        var next = 0
        coroutineScope {
            List(minOf(maxConcurrentItems, ready.size)) {
                async(Dispatchers.IO) {
                    while (true) {
                        ensureActive()
                        val item = synchronized(claimLock) {
                            val candidate = ready.getOrNull(next) ?: return@synchronized null
                            check(candidate.id !in activeClaims) { "upload item already claimed: ${candidate.id}" }
                            if (!tryStartItem(jobId, candidate.id)) return@synchronized null
                            check(activeClaims.add(candidate.id))
                            if (candidate.state == ItemState.FAILED) retriedIds.add(candidate.id)
                            next++
                            candidate
                        } ?: break
                        try {
                            itemRunner.advanceItem(item, jobId, retryFailed = item.state == ItemState.FAILED)
                        } catch (c: CancellationException) {
                            throw c
                        } catch (e: Exception) {
                            OpDebugLog.record(OpDebugCategory.UPLOAD, "上传项未能领取 item=${item.id}", e)
                        } finally {
                            synchronized(claimLock) { check(activeClaims.remove(item.id)) }
                        }
                        onItemBoundary(jobId, item.id)
                    }
                }
            }.awaitAll()
        }
        return if (next == 0) VaultResult.Rejected("该目标没有待上传的照片") else VaultResult.Success(Unit)
    }

    /** 拆回：见 [UploadQueuePort.unsend]。实现=把涉及照片的全部未结项转 SKIPPED 并释放
     *  资源；组内任何一项处于传输中/待核对/冲突待处理、或携带 RENAME_ISSUED 的 FAILED（未决远端
     *  提交）都会让**整次**拆回被拒绝——绝不部分拆回（2026-11-03；同日细化：
     *  FAILED 仅在 phase==RENAME_ISSUED 时拒绝，见下方判定）。 */
    override suspend fun unsend(photoIds: Collection<String>, gesture: UnlockedUserGesture): VaultResult<UploadQueuePort.UnsendOutcome> = pump.withLock {
        if (photoIds.isEmpty()) return@withLock VaultResult.Rejected("empty selection")
        if (!gestures.isCurrent(gesture)) return@withLock VaultResult.Rejected("requires current authorization")
        data class Hit(val jobId: String, val item: UploadItem)
        // unsend 视角的"已结集"：RECONCILIATION_REQUIRED 不再像 TERMINAL 那样被过滤——原实现把待核对
        // 当终态过滤掉，纯待核对的选择会假报"成功拆回"却无动作，混选时则部分拆回。
        val settled = setOf(ItemState.SUCCEEDED, ItemState.SKIPPED, ItemState.COMMITTED_TIME_UNKNOWN)
        val hits = store.jobIds().flatMap { jobId ->
            store.itemsOf(jobId).filter { it.photoId in photoIds && it.state !in settled }
                .map { Hit(jobId, it) }
        }
        // 整组拒绝：下面任一命中都拒绝整次拆回（不是剔除单项），并给出对应原因，不动任何 staged/lease。
        if (hits.any { it.item.state == ItemState.RECONCILIATION_REQUIRED }) {
            return@withLock VaultResult.Rejected("该组有待核对的照片，请先在上传任务页完成核对再撤回")
        }
        // FAILED+RENAME_ISSUED（2026-11-03）：是"rename 可能已执行、ACK
        // 丢失"的未决提交——UploadCommitter preflight 恢复依赖 stagedIntact 的 staged 字节与仍开放的
        // 服务器/目标配置引用（VaultRepository.holdsConfigReference 对 FAILED+RENAME_ISSUED 保持引用），
        // 拆回会删 staged、释放 UPLOAD lease，破坏该恢复前提，必须整组拒绝（既有测试原样保留）。
        if (hits.any { it.item.state == ItemState.FAILED && it.item.phase == CommitPhase.RENAME_ISSUED }) {
            return@withLock VaultResult.Rejected("该组有失败项（可能处于提交恢复中），请在上传任务页处理后再撤回")
        }
        // 其余 FAILED（phase 不是 RENAME_ISSUED）允许拆回：引擎层依据=恢复消费者唯一是
        // UploadCommitter.recoverAfterRenameIssued，它只对 phase==RENAME_ISSUED 的行运行；phase 为
        // NONE/PART_VERIFIED/COMMITTED 的 FAILED 没有未决远端提交，staged 字节只服务 retry 复用，而
        // 拆回本身就是用户明确放弃该任务（重新发送会重新渲染），故无恢复价值。partFileId 仅在能
        // 证明归属时由下方通用路径 deleteOwnPart 清理。这解锁了 TARGET_CHANGED 死路：改服务器连接
        // 配置后 guardEndpointFrozen 产出的 FAILED（phase 保持 NONE）现在可以拆回再重新发送。
        if (hits.any { it.item.state == ItemState.TRANSFERRING || it.item.phase == CommitPhase.RENAME_ISSUED }) {
            return@withLock VaultResult.Rejected("该组有正在上传或提交中的照片，不能撤回")
        }
        if (hits.any { it.item.state == ItemState.CONFLICT_WAITING }) {
            return@withLock VaultResult.Rejected("该组有待处理冲突的照片，请先在上传任务页处理冲突")
        }
        val manualCleanupParts = mutableListOf<String>()
        val pending = hits.toMutableList()
        while (pending.isNotEmpty()) {
            // A photo can have an older failed item and a newer queued item. Settle the
            // current lease holder before claiming another item for that photo.
            val (hit, item) = pending.firstNotNullOfOrNull { hit ->
                store.claimUpload(hit.item)?.let { hit to it }
            } ?: return@withLock VaultResult.Rejected("upload item changed")
            pending.remove(hit)
            manualCleanupParts.addAll(itemRunner.unsendItem(hit.jobId, item))
        }
        OpDebugLog.info(OpDebugCategory.UPLOAD, "撤回到图库 张数=${hits.size} 远端残留=${manualCleanupParts.size}")
        VaultResult.Success(UploadQueuePort.UnsendOutcome(manualCleanupParts.toList()))
    }

    override suspend fun abandonDriftedRenameIssued(itemId: String, gesture: UnlockedUserGesture): VaultResult<UploadItem> = pump.withLock {
        itemRunner.abandonDriftedRenameIssued(itemId, gesture)
    }

    private companion object {
        const val MAX_LEGACY_REMOTES = 64

        /** Raw read cap before adapter-side downsampling. */
        const val PREVIEW_MAX_BYTES = 32L * 1024 * 1024
    }
}
