// SPDX-License-Identifier: GPL-3.0-only
// M2 upload queue: port + store seam. The real SMB adapter (platform SmbRemoteTarget) is wired in the app
// layer per the 2026-11 decision to enable the real path; per-NAS PoC-4 verification relies on manual real-device trials.
package cn.vectory.shutterdown.core

import kotlinx.coroutines.flow.Flow
import java.time.Instant

/** Per-item transfer telemetry for the S10 running section. `verifying` marks the SHA-256 read-back stage. */
data class TransferProgress(val itemId: String, val fraction: Double? = null, val verifying: Boolean = false)

/** S10 header counts; `active` = anything still running or waiting for the user. `startable` = items
 *  [UploadQueuePort.runJob] would actually advance (QUEUED/STAGED/TRANSFERRING) — 2026-11-03：
 *  FAB 资格必须与 runJob 同源；`unresolved` 还含 FAILED/CONFLICT_WAITING/RECONCILIATION_REQUIRED/
 *  COMMITTED_TIME_UNKNOWN，用它会误亮"没有可执行项"的 FAB。 */
data class UploadJobCounts(val total: Int, val needsYou: Int, val running: Int, val failed: Int, val done: Int, val skipped: Int, val unresolved: Int = 0, val startable: Int = 0,
    /** running 中处于 TRANSFERRING（真在传）的项数；QUEUED/STAGED 是"待上传"而非"上传中"。
     *  2026-11-05 状态口径：无活跃运行（宿主 runState 为空）而 transferring>0 = 进程中断遗留，
     *  UI 须显示「已中断」，不得冒认进行中。 */
    val transferring: Int = 0,
    /** FAILED 且无未决提交（phase≠RENAME_ISSUED）的项数——已定论的失败，用作上区卡片/历史区门控
     *  （仅剩此类失败项的任务才进历史）。FAILED+RENAME_ISSUED 提交结果未决，不计入（此类项也不进历史，
     *  见 UploadPresentation.summarizeJob）。 */
    val failedSettled: Int = 0,
    /** 全部 FAILED 项数（含 FAILED+RENAME_ISSUED 未决提交）——「上传」入口可自动
     *  重试的口径：FAILED+RENAME_ISSUED 走引擎 recoverAfterRenameIssued 安全恢复（fileId+内容证明归属；
     *  证明不了转 RECONCILIATION_REQUIRED 人工核对，不按哈希冒认、不覆盖远端）。FAILED+COMMITTED 一并
     *  放开（该形态不可达，撞名只走冲突路径）。与 [failedSettled]（历史门控）区分。 */
    val failedAutoRetryable: Int = 0,
    val verifiedTimeUnknown: Int = 0,
) {
    val verification: UploadVerificationSummary get() = UploadVerificationSummary(done + verifiedTimeUnknown, verifiedTimeUnknown)

    val active: Boolean get() = running > 0
    val allSettled: Boolean get() = done + skipped + needsYou == total
}

/** 待上传 tab 分组目标（2026-11-03）：[key] 是任务冻结快照的稳定目标身份
 *  ——**含 configVersion 与冻结 endpoint（host/port）**的序列化：同 serverId 改连接配置（host/port/
 *  user/domain 推进 configVersion）后新任务与旧任务是不同目的地，只按 serverId|share|directory 分组
 *  会错误合组。[label] 仅作展示。同一 NAS 的不同 share/directory 也是不同目标，displayName 相同
 *  不能合组。 */
data class PendingSendTarget(val photoId: String, val key: String, val label: String)

data class UploadJobSummary(
    val jobId: String, val targetLabel: String, val counts: UploadJobCounts,
    val createdAt: Instant,
    /** 2026-11-05（任务分组修复）：任务创建时冻结的目标身份。任务页分组按它而不是按
     *  [targetLabel]（label 只是服务器昵称，两台服务器同名/同服务器多目标时会错误合组）。
     *  legacy 行（v5→v6 迁移前）读不到时为 null，调用方回退按 jobId 单独成组，绝不因缺失合错组。 */
    val targetId: String? = null,
    /** 2026-11-05（任务页标题自解释）：任务创建时冻结快照里的「共享 / 文件夹」展示路径
     *  （经 [UploadQueueStore.targetDisplayPath]，服务器配置了基础路径时只显示其下的尾段，如 "Body / 2026"；
     *  否则回退 [TargetPaths.displaySharePath] 的完整路径）。[targetLabel] 只是服务器
     *  昵称，同一服务器多目标时无法区分；路径取自冻结快照，不受之后目标编辑/删除影响。读不到时为空串。 */
    val targetPath: String = "",
    /** 2026-11-05（任务页标题改「目标昵称 @ 服务器昵称」）：job 引用的目标（Target）当前昵称，按 job 的 [targetId]
     *  解析（目标有任务引用时不可删，故一般读得到；改名后随之更新，分组键 targetId 不变）。读不到
     *  （legacy 行 / 目标行缺失）为空串，UI 退化为只显示服务器昵称。无 DB 变更。 */
    val targetName: String = "",
)

/** Adapter capabilities advertised from local configuration for the queue UI. */
data class UploadRemotePresentation(val replaceSupported: Boolean = false, val debugRemote: Boolean = false)

/** A part requiring manual cleanup. Legacy names may have no recorded destination. */
data class RemoteOrphan(val name: String, val target: TargetSnapshot? = null)

data class UploadJobDetail(
    val jobId: String,
    val target: TargetSnapshot,
    val targetLabel: String,
    /** Display path frozen at job creation. An item may have a different persisted attempt target. */
    val sharePath: String,
    /** Target config changed since the job snapshot was frozen. The endpoint stays frozen (never silently
     *  re-targeted), but the engine refuses to execute such items: they fail with a re-create hint instead. */
    val targetChangedSince: Boolean,
    val items: List<UploadItem>,
    /** Remote ".sd-*" part files of unknown ownership: listed, never deleted automatically. */
    val remoteOrphans: List<RemoteOrphan>,
    val createdAt: Instant,
    /** True only when the job's remote advertises GUARDED_REPLACE (real SMB and the Fake debug target
     *  both do; a target without READ_BACK cannot). Conflict UI uses it to pre-disable Replace. */
    val replaceSupported: Boolean,
    /** True when this job runs against the in-process Fake debug remote (label decoration only). */
    val debugRemote: Boolean = false,
)

/**
 * Remote content preview (S11/S12). [NotAvailable] = no preview possible (unsupported adapter, identity
 * mismatch, or absent file); [Loading] precedes a read; [Available] carries a downsampled image
 * (adapter-chosen format, ≤1024px on the long edge for SMB). Collecting the flow is cancellable:
 * cancellation propagates into the adapter's blocking chunked read.
 */
sealed interface RemotePreviewState {
    data object NotAvailable : RemotePreviewState
    data object Loading : RemotePreviewState
    data class Available(val bytes: ByteArray, val width: Int, val height: Int) : RemotePreviewState
}

/**
 * Optional [RemoteTargetPort] extension: adapters that can read back a preview of a remote file.
 * [readPreview] opens by name and verifies the fileId and version against the conflict snapshot
 * before reading any content. It reads at most maxBytes raw bytes with per-chunk cancellation
 * checkpoints and downsamples before returning.
 */
interface RemotePreviewSupport {
    suspend fun readPreview(name: String, identity: RemoteIdentity, maxBytes: Long): RemotePreviewState
}

/**
 * Interface from §S9/S10. The engine serializes mutations through one pump
 * mutex; the app layer supplies the remote factory (Fake debug target or the real SMB adapter).
 */
interface UploadQueuePort {
    val jobs: Flow<List<UploadJobSummary>>
    fun job(jobId: String): Flow<UploadJobDetail?>
    suspend fun createJob(photoIds: List<String>, targetId: String, gesture: UnlockedUserGesture): VaultResult<String>

    suspend fun retry(itemIds: List<String>): VaultResult<Unit>
    suspend fun decide(itemId: String, decision: ConflictDecision, gesture: UnlockedUserGesture): VaultResult<UploadItem>
    suspend fun recheck(itemId: String): VaultResult<UploadItem>
    /** S12: user gives up on an unresolved RECONCILIATION_REQUIRED item — releases the UPLOAD lease and
     *  marks it SKIPPED (photo returns to the active area, never archived, no 72h timer). No ownership claim. */
    suspend fun abandonReconcile(itemId: String, gesture: UnlockedUserGesture): VaultResult<UploadItem>
    /** Startup recovery (idempotent): first back-fills receipt→archive for items whose receipt was persisted
     *  but the archive transaction never ran (crash window), then re-pumps every job. QUEUED/STAGED/TRANSFERRING
     *  items resume through the normal advance path; CONFLICT_WAITING/RECONCILIATION_REQUIRED stay awaiting the
     *  user; FAILED stays failed (retry/cancel as usual). TRANSFERRING is never blindly cancelled. */
    suspend fun resumeAll(): VaultResult<Unit>
    /** 三段流程：上传由用户在上传页按目标主动触发（网络具备时）。执行一个任务的全部
     *  QUEUED/STAGED/TRANSFERRING 项（2026-11-03：FAILED **不在** runJob 的推进集合内
     *  ——引擎实现只推进 QUEUED/STAGED/TRANSFERRING，FAILED 走 retry 或 unsend，CONFLICT_WAITING/
     *  RECONCILIATION_REQUIRED/SKIPPED/终态不动）。发送（整理/预分发）创建任务时不再自动开泵。 */
    suspend fun runJob(jobId: String): VaultResult<Unit>
    /** 拆回：把一组已整理待发送的照片撤回未整理。仅当这些照片的现有任务项全部处于
     *  QUEUED/STAGED，或处于**无未决提交的 FAILED**（phase != RENAME_ISSUED；此类失败没有恢复价值，拆回解锁 TARGET_CHANGED 死路）——传输中、冲突待处理、待核对、
     *  FAILED+RENAME_ISSUED（未决提交恢复前提）任一存在即**整组拒绝**，不产生孤儿任务、不部分拆回。
     *  满足时项转为 SKIPPED（注记拆回）、清 staged/远端 part、释放 UPLOAD lease，照片即回到
     *  "导入后未整理"视图。失败返回 [VaultResult.Rejected]。
     *
     *  返回 [UnsendOutcome]（2026-11-03）：配置漂移而无法安全清理的远端 part 名单
     *  在操作结果里显式带回（manualCleanupParts 非空 = 远端可能残留临时文件需人工清理），调用方
     *  必须把该警告呈现给用户，不靠保留未决 phase 维持可见性。 */
    suspend fun unsend(photoIds: Collection<String>, gesture: UnlockedUserGesture): VaultResult<UnsendOutcome>

    /** unsend 的结果载荷：manualCleanupParts = 未能确认清理、可能残留在 NAS 上的临时 part 文件名
     *  （需人工清理）。成因二分（2026-11-03，行 note 文案区分）：配置漂移（未触远端，
     *  或取密边界 mid-op 拒绝）与真实 IO 清理失败。空列表 = 无残留。 */
    data class UnsendOutcome(val manualCleanupParts: List<String>)
    /** 2026-11-03：RENAME_ISSUED + 配置漂移（configVersion 越过任务冻结值）的 FAILED 行，
     *  retry/recheck/decide 被 guardEndpointFrozen 挡住、unsend 拒绝、abandonReconcile 不收、重启不处理，
     *  行+staged+配置引用会永久无出口（照片删除被 VaultRepository 阻止）。本出口=**用户显式确认后的
     *  本地放弃**，安全前提：
     *  1. 仅适用于 (state==FAILED 或 state==SKIPPED) && phase==RENAME_ISSUED（2026-11-03：
     *     SKIPPED+RENAME_ISSUED 历史死行——漂移 abandonReconcile 旧实现只改 state 不复位 phase——同样
     *     由此出口收尾：**SKIPPED+RENAME_ISSUED 不再要求漂移**——该形状没有恢复消费者
     *     （retry 只收 FAILED、advance/recheck 立即返回、unsend 按 settled 过滤），未漂移时同样永久
     *     挡住照片删除）。FAILED+RENAME_ISSUED 仍要求 targetChangedSince 为真——未漂移时 retry/recheck
     *     的正常恢复路径存在，不提供捷径。
     *  2. 不发起任何远端调用、不读取当前密码（漂移后旧 TargetSnapshot + 新密码可能向旧端点认证）。
     *  3. 本地删 staged、保存 SKIPPED 并把 phase 复位为 NONE（VaultRepository 照片删除闸以
     *     phase=="RENAME_ISSUED" 判未决提交，不复位则删除永远被阻止）、释放 UPLOAD lease 与配置引用。
     *  4. 远端可能已存在重命名产物（finalOutputName）——以 note 明示留人工核对，绝不静默。
     *  覆盖旧行：出口按**当前持久化行**判定，历史已陷入该状态的行无需 DB migration 即可用。 */
    suspend fun abandonDriftedRenameIssued(itemId: String, gesture: UnlockedUserGesture): VaultResult<UploadItem>
    val transferProgress: Flow<Map<String, TransferProgress>>
    /** Remote content preview (S11/S12). Cancellable: cancelling the collector aborts the chunked read.
     *  Mid-operation [TargetDriftIOException] (entry gate passed, then the config was saved between
     *  Loading and the password callback) is converted to [RemotePreviewState.NotAvailable] at the
     *  flow boundary — it never escapes to the collector. */
    fun remotePreview(itemId: String, identity: RemoteIdentity): Flow<RemotePreviewState>
}

/** A photo validated for enqueue: active, unleased, and planned name already fixed. Direction
 *  confirmation is an optional editor tool — an unproven orientation never blocks upload (2026-11
 * A photo sorted in the 整理 tab meets the upload bar; the renderer treats 0 as 1). */
data class UploadCandidate(val photoId: String, val revision: Long, val plannedName: String)

/**
 * Storage seam the Fake queue engine drives. Extends the reference [UploadStorePort] commit seam with
 * queue-level persistence (jobs, items, UPLOAD leases, staged files, target snapshots). Implementations
 * must keep each operation single-transaction where stated; they are synchronous blocking calls made
 * from an IO dispatcher by the engine.
 */
/** [UploadQueueStore.jobHeader] 的返回值：任务创建时间、冻结 targetId（legacy 为 null）、目标当前昵称（读不到为 null）。 */
data class JobHeader(val createdAt: Instant, val targetId: String?, val targetName: String?)

interface UploadQueueStore : UploadStorePort {
    fun targetSnapshot(targetId: String): TargetSnapshot?
    fun targetLabel(snapshot: TargetSnapshot): String
    fun targetDisplayPath(snapshot: TargetSnapshot): String =
        TargetPaths.displaySharePath(snapshot.share, snapshot.directory)
    /** 待上传 tab（2026-11-03）：未终态项 photoId → 冻结快照解析出的稳定目标身份 + 展示名；
     *  无法解析时由实现给出诚实占位。默认空实现，仅 Room store 提供。 */
    fun pendingSendTargets(): Map<String, PendingSendTarget> = emptyMap()
    fun targetChangedSince(snapshot: TargetSnapshot): Boolean
    /** Null = at least one photo is not eligible (missing, leased, unnamed, archived/deleted). */
    fun validateCandidates(photoIds: List<String>): List<UploadCandidate>?
    /** ONE transaction: job row + all item rows + every UPLOAD lease (holder_ref = item id). The
     *  [targetId] is persisted as the job's immutable config reference (delete-time protection keys on
     *  it, so a later target edit cannot orphan the job's identity). */
    fun createJobTxn(jobId: String, targetId: String, snapshot: TargetSnapshot, createdAt: Instant, items: List<UploadItem>)
    /** 2026-11-05（上传以当前保存的目标为准）：job 行冻结的 targetId 对应**当前** Target/Server
     *  行解析出的路径+端点快照（share/directory/host/port/username/domain/configVersion 均取当前值）。
     *  Target 行已删除（或 job/server 行缺失、legacy 无 targetId）返回 null——调用方回退任务创建时冻结的
     *  快照。仅用于上传执行路径的目的地解析；configVersion 漂移门禁仍以冻结快照为准（见
     *  [targetChangedSince]），密码凭据绑定**生效快照**的 serverId+configVersion，语义不变。默认 null。 */
    fun currentTargetSnapshot(jobId: String): TargetSnapshot? = null
    /** Completes an endpoint-less job snapshot before a new attempt binds to it. */
    fun resolveUploadTarget(snapshot: TargetSnapshot): TargetSnapshot = snapshot
    /** 2026-11-05（同目标合单）：targetId 对应的**未完成**任务（存在任一未结项，口径见 [itemUnresolved]）；
     *  同一目标有多个未完成任务时返回最新创建的一个；无则 null。默认 null（未实现的 store 不参与合单）。 */
    fun openJobIdForTarget(targetId: String): String? = null
    /** 2026-11-05（同目标合单）：把 [items]（调用方已按该 job 的冻结快照构建、并走完与 createJob 相同的
     *  validateCandidates 冻结/校验路径）追加为既有任务的新 UploadItem + UPLOAD lease——ONE transaction。
     *  事务内重验：job 存在、job 行冻结的 targetId 与 [targetId] 一致、且仍有未结项（否则返回 false，
     *  调用方回退为新建任务）；不改动 job 行（冻结快照不动）与既有 item 行。照片缺失/已被 lease 等
     *  竞态与 [createJobTxn] 同样以 IllegalArgumentException/IllegalStateException 抛出。默认 false。 */
    fun appendToJobTxn(jobId: String, targetId: String, items: List<UploadItem>): Boolean = false
    fun jobIds(): List<String>
    /** 2026-11-05（任务分组修复）：job 行冻结的 targetId；legacy 行/无该列数据返回 null。默认 null。 */
    fun jobTargetId(jobId: String): String? = null
    /** 2026-11-05：job 引用目标（Target）的当前昵称（任务页标题「目标昵称 @ 服务器昵称」）；读不到返回 null。默认 null。 */
    fun jobTargetName(jobId: String): String? = null
    fun jobCreatedAt(jobId: String): Instant?
    /** 任务头部元数据一次读取（createdAt + targetId + 目标昵称），供 [SingleWriterUploadQueue] 摘要用；默认由上面三个
     *  单项读取拼成（行为不变），Room store 覆盖为一次 job 行 + 一次 target 行查询，避免逐 job 重复 N+1。 */
    fun jobHeader(jobId: String): JobHeader? =
        jobCreatedAt(jobId)?.let { JobHeader(it, jobTargetId(jobId), jobTargetName(jobId)) }
    fun itemsOf(jobId: String): List<UploadItem>
    /** Claims the observed row and returns a fresh fencing epoch to its executor. */
    fun claimUpload(item: UploadItem): UploadItem?
    fun releaseUploadLease(item: UploadItem)
    /** Re-sync and prove a complete file left by an interrupted staging write. */
    fun recoverStaged(staged: StagedJpeg): Boolean = stagedIntact(staged)
    fun writePendingStage(item: UploadItem, bytes: ByteArray): FileDigest =
        writeStaged(requireNotNull(item.staged).localName, bytes)
    fun writeStaged(localName: String, bytes: ByteArray): FileDigest
    fun discardStaged(item: UploadItem) {
        item.staged?.let { deleteStaged(it.localName) }
    }
    fun deleteStaged(localName: String)
    fun stagedBytes(localName: String): ByteArray?
    /** ".sd-*" part names visible on the (Fake) remote that no current item owns. */
    fun remoteOrphanNames(): List<String>
    /** Receipt→archive back-fill (idempotent, safe to re-run): for every persisted terminal receipt whose photo
     *  is still ACTIVE, re-verify the UPLOAD lease (holder + holder_ref == item) inside the same transaction and
     *  archive exactly as [UploadStorePort.archiveAfterReceipt] would. Items whose lease cannot be proven ours
     *  (foreign holder / released) are left untouched and reported as pending — never force-archived. */
    fun sweepUnarchivedReceipts(): ReceiptSweepReport
    /** Best-effort post-settlement single-photo cleanup; durable sweeps retry failures.
     *  Returns true only if this call actually physically cleaned the photo (false = nothing to do / retained). */
    suspend fun cleanupSettledPhoto(photoId: String): Boolean = false
    /** Invalidation signal for jobs/job flows. */
    fun jobUpdates(): Flow<Unit>
    /** 上传任务页「历史已上传」（2026-11-04）：只含已核实成功（回执含 SHA-256+length 且 uploadedAt 已知）
     *  的项按任务聚合而成的展示记录，新到旧。与 job/item/回执/命名高水位无外键、无联动。默认空实现，仅 Room store 提供。 */
    fun uploadHistory(): List<UploadHistoryEntry> = emptyList()
    /** 清除历史展示记录（硬删除展示行；不触及 job/item/回执/照片/高水位/lease/journal）。默认 no-op。 */
    fun clearUploadHistory(jobIds: Collection<String>) { }
}

/** 一次上传任务的历史摘要：[createdAt] 发起时间，[settledAt] 最近一次成功回执 / 失败发生的时间，
 *  [succeeded] 张已核实成功，[failed] 张进入失败终态（v0.1.4），[total] 为任务建立时的有效项数（不含已跳过项）。 */
data class UploadHistoryEntry(
    val jobId: String, val targetLabel: String, val createdAt: Instant, val settledAt: Instant,
    val succeeded: Int, val total: Int, val failed: Int = 0,
    /** Frozen job destination; null for historical rows that predate path recording. */
    val targetPath: String? = null,
) {
    /** 全部成功且无失败；否则为「部分成功」（其余项已被用户跳过/取消，或另行处理）或「失败」。 */
    val allSucceeded: Boolean get() = failed == 0 && succeeded >= total
    /** 无任何成功、仅有失败。 */
    val allFailed: Boolean get() = succeeded == 0 && failed > 0
}

/** Outcome of [UploadQueueStore.sweepUnarchivedReceipts]. */
data class ReceiptSweepReport(val archived: Int, val pending: Int)
