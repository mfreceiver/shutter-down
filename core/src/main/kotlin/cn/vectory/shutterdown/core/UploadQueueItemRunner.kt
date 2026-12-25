// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Advances or settles one item under the queue's execution gate. */
internal class UploadQueueItemRunner(
    private val store: UploadQueueStore,
    private val destinations: UploadQueueDestinations,
    private val renderUploadJpeg: suspend (photoId: String, expectedRevision: Long) -> VaultResult<ByteArray>,
    private val gestures: GestureValidator,
    private val clock: Clock,
    private val reportProgress: (TransferProgress) -> Unit,
    private val clearProgress: (String) -> Unit,
) {
    private fun UploadItem.hasUnlocatedRemoteEvidence(): Boolean =
        attemptTarget == null && (attempt > 0 || partFileId != null || phase != CommitPhase.NONE || state == ItemState.CONFLICT_WAITING)

    fun requireLocationReview(item: UploadItem): UploadItem =
        store.save(item.copy(state = ItemState.RECONCILIATION_REQUIRED, note = "本次远端位置未记录，请人工核对"))

    suspend fun decide(
        item: UploadItem,
        destination: TargetSnapshot,
        decision: ConflictDecision,
        gesture: UnlockedUserGesture,
    ): UploadItem {
        val context = currentCoroutineContext()
        val committer = UploadCommitter(destinations.remoteFor(jobIdOf(item), destination), store, gestures, clock) { context.ensureActive() }
        val after = committer.decide(item, decision, gesture)
        OpDebugLog.info(OpDebugCategory.CONFLICT,
            "冲突决议 item=${item.id} 选择=${decisionLabel(decision)} → ${after.state}")
        if (after.state in TERMINAL) store.releaseUploadLease(after)
        if (after.state != ItemState.CONFLICT_WAITING) clearProgress(after.id)
        return after
    }

    suspend fun recheck(itemId: String): VaultResult<UploadItem> {
        val observed = store.itemsOrNull(itemId) ?: return VaultResult.Rejected("unknown item")
        if (observed.state != ItemState.RECONCILIATION_REQUIRED)
            return VaultResult.Success(advanceItem(observed, retryFailed = observed.phase == CommitPhase.RENAME_ISSUED))
        val item = store.claimUpload(observed) ?: return VaultResult.Rejected("upload item changed")
        destinations.guardEndpointFrozen(item)?.let {
            clearProgress(it.id)
            return VaultResult.Success(it)
        }
        val destination = item.attemptTarget ?: return VaultResult.Success(item.also(store::releaseUploadLease))
        val context = currentCoroutineContext()
        val committer = UploadCommitter(destinations.remoteFor(jobIdOf(item), destination), store, gestures, clock) { context.ensureActive() }
        val after = committer.reconcile(item)
        if (after.state in TERMINAL) store.releaseUploadLease(after)
        clearProgress(after.id)
        cleanupAfterSettlement(after)
        OpDebugLog.info(OpDebugCategory.UPLOAD, "重新核对 item=$itemId ${item.state} → ${after.state}")
        return VaultResult.Success(after)
    }

    fun abandonReconcile(itemId: String, gesture: UnlockedUserGesture): VaultResult<UploadItem> {
        if (!gestures.isCurrent(gesture)) return VaultResult.Rejected("requires current authorization")
        val observed = store.itemsOrNull(itemId) ?: return VaultResult.Rejected("unknown item")
        if (observed.state != ItemState.RECONCILIATION_REQUIRED) return VaultResult.Rejected("not awaiting reconciliation")
        val item = store.claimUpload(observed) ?: return VaultResult.Rejected("upload item changed")
        // 2026-11-03：配置漂移后不碰远端——旧 TargetSnapshot + 每次读取的当前密码
        // 可能向旧端点认证（凭据/端点版本串用）。远端 part 留待人工清理，note 明示。
        // 2026-11-03：跳过是**显式人工决议收尾**，与 abandonDriftedRenameIssued 同语义
        // ——删 staged、phase 复位 NONE（照片删除闸以 phase=="RENAME_ISSUED" 判未决提交，不复位则
        // SKIPPED+RENAME_ISSUED 成为删除被永久阻断的死行）、释放 lease。不再保留任何未决 phase。
        val drifted = store.targetChangedSince(item.target)
        // 2026-11-03：残留警告按清理**实际结果**决定，不再只看调用前的 drifted
        // 布尔——非漂移分支里 deleteOwnPart 被吞掉的真实失败（含 mid-op 漂移：取密边界在两次
        // SMB 操作间抛 TargetDriftIOException）绝不能静默当作已清理。分类见 [PartCleanupOutcome]。
        val cleanup = cleanupPart(jobIdOf(item), item, drifted)
        store.discardStaged(item)
        val after = store.save(item.copy(
            state = ItemState.SKIPPED,
            phase = CommitPhase.NONE,
            note = when (cleanup) {
                PartCleanupOutcome.Clean -> "已放弃核对；远端结果未知，本机照片已保留"
                PartCleanupOutcome.Unlocated -> "已放弃核对；无远端落点记录，未执行远端清理；本机照片已保留"
                PartCleanupOutcome.Drifted ->
                    "远端配置已变更：已本地放弃；远端可能残留 ${item.partName}，请人工核对清理"
                PartCleanupOutcome.IoFault ->
                    "远端临时文件清理失败：已本地放弃；远端可能残留 ${item.partName}，请人工核对清理"
            },
        ))
        store.releaseUploadLease(after)
        clearProgress(after.id)
        OpDebugLog.info(OpDebugCategory.UPLOAD, "跳过核对项 item=${item.id}（本地放弃，清理结果=$cleanup）")
        return VaultResult.Success(after)
    }

    fun unsendItem(jobId: String, item: UploadItem): List<String> {
        // 2026-11-03：清理 part 前必须过 configVersion 门禁——用户改了同 serverId
        // 的 host/账号/密码后，拆回仍拿旧 TargetSnapshot 调 deleteOwnPart，而 app 层每次读当前
        // serverId 的密码，等于用新密码向旧端点认证。漂移时完全不触远端、不取密码，本地安全放弃，
        // 远端 part 保留并以 note 明示人工清理（不静默）。
        // 2026-11-03：非漂移分支同样按 deleteOwnPart 的**实际结果**归档——真实
        // IO 失败与 mid-op 漂移都算残留（进 manualCleanupParts、note 警告），文案区分成因，
        // 普通网络故障不得误写"配置已变更"。
        val drifted = store.targetChangedSince(item.target)
        val cleanup = cleanupPart(jobId, item, drifted)
        val manualCleanupParts = item.unownedParts.mapTo(mutableListOf(), RemotePartResidue::name)
        if (cleanup != PartCleanupOutcome.Clean) manualCleanupParts.add(item.partName)
        store.discardStaged(item)
        val skipped = store.save(item.copy(
            state = ItemState.SKIPPED,
            note = when (cleanup) {
                PartCleanupOutcome.Clean -> if (item.unownedParts.isEmpty()) "撤回到图库"
                    else "已撤回到图库；远端可能残留 ${item.unownedParts.joinToString { it.name }}，请人工核对清理"
                PartCleanupOutcome.Unlocated ->
                    "已本地撤回；无远端落点记录，可能残留 ${item.partName}，请人工核对清理"
                PartCleanupOutcome.Drifted ->
                    "远端配置已变更：已本地撤回；远端可能残留 ${item.partName}，请人工核对清理"
                PartCleanupOutcome.IoFault ->
                    "远端临时文件清理失败：已本地撤回；远端可能残留 ${item.partName}，请人工核对清理"
            },
        ))
        store.releaseUploadLease(skipped)
        clearProgress(item.id)
        return manualCleanupParts
    }

    /** 2026-11-03 出口：见 [UploadQueuePort.abandonDriftedRenameIssued]。仅本地放弃——
     *  不调远端、不读密码；phase 复位 NONE（照片删除闸以 phase 判未决提交）。 */
    fun abandonDriftedRenameIssued(itemId: String, gesture: UnlockedUserGesture): VaultResult<UploadItem> {
        if (!gestures.isCurrent(gesture)) return VaultResult.Rejected("requires current authorization")
        val observed = store.itemsOrNull(itemId) ?: return VaultResult.Rejected("unknown item")
        // 2026-11-03：同时收 SKIPPED+RENAME_ISSUED 的历史死行（漂移 abandonReconcile
        // 旧实现只改 state 不复位 phase 造出的形状），出口语义一致。
        // 2026-11-03 出口 +：见 [UploadQueuePort.abandonDriftedRenameIssued]。
        // 2026-11-03：SKIPPED+RENAME_ISSUED 的**历史死行不再要求漂移**——旧实现产出的
        // 同形行没有恢复消费者（retry 只收 FAILED、advance/recheck 对 SKIPPED 立即返回、unsend 把
        // SKIPPED 当已结集过滤），配置未漂移时它同样永久挡住照片删除（hardDeletePhoto 以
        // phase=="RENAME_ISSUED" 拒绝）。FAILED+RENAME_ISSUED 仍要求漂移：未漂移时 retry/recheck
        // 的正常恢复路径存在，不提供捷径。
        if (!((observed.state == ItemState.FAILED || observed.state == ItemState.SKIPPED) && observed.phase == CommitPhase.RENAME_ISSUED)) {
            return VaultResult.Rejected("仅适用于未决提交行（FAILED/SKIPPED+RENAME_ISSUED）")
        }
        if (observed.state == ItemState.FAILED && !store.targetChangedSince(observed.target)) {
            return VaultResult.Rejected("配置未漂移，仍可正常恢复：请重试或核对上传结果")
        }
        val item = store.claimUpload(observed) ?: return VaultResult.Rejected("upload item changed")
        val drifted = store.targetChangedSince(item.target)
        store.discardStaged(item)
        val after = store.save(item.copy(
            state = ItemState.SKIPPED,
            phase = CommitPhase.NONE,
            note = (if (drifted) "配置已变更，经确认放弃未决提交" else "经确认放弃未决提交") +
                "；远端可能已存在 ${item.finalOutputName}，请人工核对",
        ))
        store.releaseUploadLease(after)
        clearProgress(after.id)
        OpDebugLog.info(OpDebugCategory.UPLOAD, "放弃未决提交 item=${item.id}（配置漂移=$drifted）")
        return VaultResult.Success(after)
    }

    private fun jobIdOf(item: UploadItem): String = store.jobIds().first { jobId -> store.itemsOf(jobId).any { it.id == item.id } }

    private fun decisionLabel(decision: ConflictDecision): String = when (decision) {
        is ConflictDecision.Replace -> "替换"
        ConflictDecision.RenameWithCrc32 -> "改名"
        ConflictDecision.Skip -> "跳过"
    }

    /** 2026-11-05 日志：只在状态/阶段变化时记一条（item id + 状态名；FAILED 只带 note 的受控前段，不带自由文本）。 */
    private fun logTransition(before: UploadItem, after: UploadItem) {
        if (before.state == after.state && before.phase == after.phase) return
        if (after.state == ItemState.CONFLICT_WAITING) {
            OpDebugLog.info(OpDebugCategory.CONFLICT, "出现冲突 item=${after.id}")
            return
        }
        val reason = if (after.state == ItemState.FAILED) {
            after.note?.substringBefore(" | ")?.take(60)?.takeIf { it.isNotBlank() }?.let { " 原因=$it" } ?: ""
        } else ""
        OpDebugLog.info(OpDebugCategory.UPLOAD,
            "item=${after.id} ${before.state}/${before.phase} → ${after.state}/${after.phase}$reason")
    }

    private val TERMINAL = setOf(ItemState.SUCCEEDED, ItemState.COMMITTED_TIME_UNKNOWN, ItemState.RECONCILIATION_REQUIRED, ItemState.SKIPPED)

    suspend fun advanceItem(item: UploadItem, jobId: String? = null, retryFailed: Boolean = false): UploadItem {
        if (item.state in TERMINAL || item.state == ItemState.CONFLICT_WAITING ||
            (item.state == ItemState.FAILED && !retryFailed)) return item
        val claimed = store.claimUpload(item) ?: return item
        var current = claimed
        try {
            destinations.guardEndpointFrozen(current)?.let {
                clearProgress(it.id)
                return it
            }
            if (current.hasUnlocatedRemoteEvidence()) {
                return requireLocationReview(current).also(store::releaseUploadLease)
            }
            val job = jobId ?: jobIdOf(current)
            if (current.state == ItemState.FAILED) {
                if (current.phase != CommitPhase.RENAME_ISSUED && !current.stagePending &&
                    current.staged?.let { !store.stagedIntact(it) } == true
                ) return store.save(current.copy(note = "staged JPEG missing/changed; not regenerated silently"))
                    .also(store::releaseUploadLease)
                current = prepareRetry(job, current)
                if (current.state == ItemState.RECONCILIATION_REQUIRED) return current.also(store::releaseUploadLease)
            }
            if (current.stagePending) {
                val intended = requireNotNull(current.staged)
                if (store.recoverStaged(intended)) {
                    current = store.save(current.copy(stagePending = false, state = ItemState.STAGED))
                } else {
                    store.discardStaged(current)
                    // Clearing staged fields requires a state the trigger allows to be staged-less.
                    current = store.save(current.copy(staged = null, stagePending = false, state = ItemState.QUEUED))
                }
            }
            val itemId = current.id
            reportProgress(TransferProgress(itemId, 0.05))
            if (current.phase == CommitPhase.NONE && current.staged?.hasCaptureTimeFormat == false) {
                // Legacy staged JPEG (pre-2026-12-13) has no capture-time EXIF. Before any remote part exists,
                // retire it and render again so the upload contract is not silently downgraded.
                val pending = store.save(current.copy(stagePending = true))
                store.discardStaged(pending)
                val reset = pending.copy(staged = null, stagePending = false, state = ItemState.QUEUED)
                current = if (pending.crcRenamed) {
                    // The confirmed CRC32 name was derived from the retired bytes; upload under the planned name
                    // again so the conflict (and the rename decision) is re-established with the new bytes.
                    store.save(reset.copy(
                        finalOutputName = pending.plannedName, crcRenamed = false,
                        note = "上传字节已更新，需重新上传确认改名",
                    ))
                } else store.save(reset)
            }
            if (current.staged == null && current.phase != CommitPhase.RENAME_ISSUED) {
                val bytes = renderUploadJpeg(current.photoId, current.photoRevision)
                val staged = when (bytes) {
                    is VaultResult.Success -> bytes.value
                    else -> {
                        // 0.1.10 note format: controlled segment ("render failed: <variant class>") up to
                        // " | ", free text (the reason) after it — classifyUploadFailure stays UNKNOWN.
                        val reason = when (bytes) {
                            is VaultResult.Unsupported -> bytes.reason
                            is VaultResult.NeedsValidation -> bytes.reason
                            is VaultResult.Rejected -> bytes.reason
                            is VaultResult.Failure -> bytes.code
                            is VaultResult.Success -> bytes.javaClass.simpleName
                        }
                        // 2026-12-01：渲染期发现冻结 revision 已漂移时落受控短语，
                        // 分类保持 PREFLIGHT_CHANGED（不可盲目重试），不退化为可重试的 UNKNOWN。
                        val failed = if (bytes is VaultResult.Rejected && "revision changed" in reason) {
                            store.save(current.copy(state = ItemState.FAILED, note = "photo revision/lease changed"))
                        } else {
                            store.save(current.copy(state = ItemState.FAILED, note = "render failed: ${bytes.javaClass.simpleName} | $reason"))
                        }
                        store.releaseUploadLease(failed)
                        logTransition(current, failed)
                        return failed
                    }
                }
                if (staged.isEmpty()) throw java.io.IOException("rendered JPEG is empty")
                val intended = StagedJpeg("up-${current.id}-${UUID.randomUUID()}${StagedJpeg.CAPTURE_TIME_FORMAT_SUFFIX}",
                    Digests.fingerprint(staged), Digests.crc32Hex(staged))
                current = store.save(current.copy(staged = intended, stagePending = true))
                val digest = store.writePendingStage(current, staged)
                if (Fingerprint(digest.sha256, digest.length) != intended.fingerprint)
                    throw java.io.IOException("upload stage content mismatch")
                val next = store.save(current.copy(stagePending = false, state = ItemState.STAGED))
                logTransition(current, next)
                current = next
            }
            val destination = current.attemptTarget ?: store.effectiveTarget(job, current.target)
            if (current.attemptTarget == null) current = store.save(current.copy(attemptTarget = destination))
            val context = currentCoroutineContext()
            val committer = UploadCommitter(destinations.remoteFor(job, destination), store, gestures, clock) { context.ensureActive() }
            // Prior writes are recorded in the journal. Their recovery starts with a remote proof
            // of unknown duration, and a failed part proof can still lead to a new write.
            var verifying = current.phase == CommitPhase.RENAME_ISSUED ||
                (current.phase == CommitPhase.PART_VERIFIED && current.partFileId != null)
            if (verifying) reportProgress(TransferProgress(itemId, verifying = true))
            var lastFraction = 0.05
            val after = committer.advance(current) { bytesFraction ->
                if (bytesFraction.isFinite()) {
                    val fraction = if (bytesFraction >= 1.0) 0.4 else 0.05 + 0.35 * bytesFraction.coerceAtLeast(0.0)
                    val advancedEnough = fraction > lastFraction &&
                        (fraction - lastFraction >= 0.01 || bytesFraction >= 1.0)
                    if (verifying || advancedEnough) {
                        verifying = false
                        lastFraction = fraction
                        reportProgress(TransferProgress(itemId, fraction))
                    }
                }
            }
            logTransition(current, after)
            if (after.state in TERMINAL) store.releaseUploadLease(after)
            cleanupAfterSettlement(after)
            return after
        } catch (c: CancellationException) {
            throw c
        } catch (e: UploadFencedException) {
            return store.itemsOrNull(item.id) ?: item
        } catch (e: Exception) {
            return recordItemFailure(claimed, e)
        } finally {
            clearProgress(item.id)
        }
    }

    /** 上传成功项的本机副本清理（尽力而为）。返回 true = 本次**真的**删除了文件（只此时记「清理」日志）；
     *  非 SUCCEEDED、无事可做（已清理/不在清理队列）或失败均返回 false——避免启动恢复对每个已完成项刷日志。 */
    suspend fun cleanupAfterSettlement(item: UploadItem): Boolean {
        if (item.state != ItemState.SUCCEEDED) return false
        try {
            val deleted = withContext(Dispatchers.IO) { store.cleanupSettledPhoto(item.photoId) }
            if (deleted) OpDebugLog.info(OpDebugCategory.CLEANUP, "上传成功后已清理本机副本 photo=${item.photoId}")
            return deleted
        }
        catch (c: CancellationException) { throw c }
        catch (e: Exception) {
            // Durable DELETE_QUEUED state is retried by the startup sweep; the debug log keeps the cause visible.
            OpDebugLog.record(OpDebugCategory.OP, "上传后清理失败 photo=${item.photoId}", e)
            return false
        }
    }

    private fun prepareRetry(jobId: String, item: UploadItem): UploadItem {
        val queued = item.copy(
            state = if (item.staged == null || item.stagePending) ItemState.QUEUED else ItemState.STAGED,
            note = null,
        )
        if (item.phase == CommitPhase.RENAME_ISSUED) return store.save(queued)
        val destination = store.effectiveTarget(jobId, item.target)
        val previous = item.attemptTarget
        if (previous == null || previous == destination) return store.save(queued)
        val unowned = if (item.partCreationPending)
            item.unownedParts + RemotePartResidue(item.partName, previous) else item.unownedParts
        if (item.partFileId != null) {
            if (!store.photoStillFrozen(item)) throw UploadFencedException()
            try {
                destinations.remoteFor(jobId, previous).deleteOwnPart(item.partName, item.partFileId)
            } catch (_: RemotePartAbsentIOException) {
                // The old location proved the name absent.
            } catch (_: RemotePartOwnershipMismatchException) {
                return store.save(item.copy(state = ItemState.RECONCILIATION_REQUIRED,
                    note = "远端临时文件归属已变化，请人工核对"))
            }
        }
        return store.save(queued.copy(phase = CommitPhase.NONE, attemptTarget = destination,
            partFileId = null, partCreationPending = false, unownedParts = unowned))
    }

    private fun cleanupPart(jobId: String, item: UploadItem, drifted: Boolean): PartCleanupOutcome {
        val location = item.attemptTarget
        return when {
            item.partFileId == null && !item.partCreationPending &&
                !item.hasUnlocatedRemoteEvidence() -> PartCleanupOutcome.Clean
            location == null -> PartCleanupOutcome.Unlocated
            drifted -> PartCleanupOutcome.Drifted
            item.partFileId == null -> PartCleanupOutcome.IoFault
            else -> {
                if (!store.photoStillFrozen(item)) return PartCleanupOutcome.IoFault
                deleteOwnPartOutcome(destinations.remoteFor(jobId, location), item)
            }
        }
    }

    /** 2026-11-03：远端 part 清理按**实际结果**归档（unsend/abandonReconcile 共用）。
     *  [PartCleanupOutcome.Clean]=已删除或无需清理（part 已不在远端、fileId 证明非我方文件）；
     *  [PartCleanupOutcome.Unlocated]=存在旧尝试证据但无落点记录，未执行远端清理；
     *  [PartCleanupOutcome.Drifted]=取密边界漂移（调用前漂移不触远端，或 mid-op TargetDriftIOException）；
     *  [PartCleanupOutcome.IoFault]=其它真实 IO 失败。Drifted/IoFault 都是"可能残留需人工核对"，但
     *  文案必须区分成因——普通网络故障不得误写"配置已变更"。 */
    private sealed interface PartCleanupOutcome {
        data object Clean : PartCleanupOutcome
        data object Unlocated : PartCleanupOutcome
        data object Drifted : PartCleanupOutcome
        data object IoFault : PartCleanupOutcome
    }

    private fun deleteOwnPartOutcome(remote: RemoteTargetPort, item: UploadItem): PartCleanupOutcome = try {
        remote.deleteOwnPart(item.partName, requireNotNull(item.partFileId) { "partFileId required" })
        PartCleanupOutcome.Clean
    } catch (c: CancellationException) {
        throw c
    } catch (e: TargetDriftIOException) {
        PartCleanupOutcome.Drifted
    } catch (e: RemotePartAbsentIOException) {
        PartCleanupOutcome.Clean   // 确切"名称不存在"状态：part 证明已不在远端，无可清理
    } catch (e: RemotePartOwnershipMismatchException) {
        PartCleanupOutcome.Clean   // fileId 确证非我方文件：不是我们的残留（既有语义，专用类型化）
    } catch (e: java.io.IOException) {
        // 2026-11-03：含 RemoteShareOrPathFaultIOException——共享/父路径不可达并未证明
        // part 不在（STATUS_OBJECT_PATH_NOT_FOUND/BAD_NETWORK_* 等与名称不存在同类抛出），只能算
        // 不确定的清理失败，警告人工核对，绝不能当作已清理。
        PartCleanupOutcome.IoFault
    } catch (e: IllegalStateException) {
        // 非专用 mismatch 的 IllegalState 是适配器 bug：同样按不确定清理失败警告，不假报 Clean。
        PartCleanupOutcome.IoFault
    }

    private fun recordItemFailure(item: UploadItem, error: Exception): UploadItem {
        OpDebugLog.record(OpDebugCategory.NETWORK, "上传中断 item=${item.id}", error)
        try {
            // Keep the durable phase and part identity. A receipt/archive fault cannot downgrade
            // a committed item or overwrite a newer journal with the worker's initial snapshot.
            val latest = store.itemsOrNull(item.id) ?: return item
            if (latest.leaseEpoch == item.leaseEpoch && latest.state !in TERMINAL) {
                val failed = store.save(latest.copy(state = ItemState.FAILED, note = UploadCommitter.failureNote("pump error", error)))
                store.releaseUploadLease(failed)
                return failed
            }
            return latest
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            OpDebugLog.record(OpDebugCategory.UPLOAD, "上传失败状态未保存 item=${item.id}", e)
            return item
        }
    }
}
