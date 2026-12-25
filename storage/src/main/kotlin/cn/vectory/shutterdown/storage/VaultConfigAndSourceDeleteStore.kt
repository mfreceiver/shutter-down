// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.storage

import androidx.room.withTransaction
import cn.vectory.shutterdown.core.DeleteGate
import cn.vectory.shutterdown.core.FileDigest
import cn.vectory.shutterdown.core.ImportRecord
import cn.vectory.shutterdown.core.OpDebugCategory
import cn.vectory.shutterdown.core.OpDebugLog
import cn.vectory.shutterdown.core.RetestRules
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.SkippedSourceDelete
import cn.vectory.shutterdown.core.SourceDeleteRequest
import cn.vectory.shutterdown.core.SourceDeletionGate
import cn.vectory.shutterdown.core.SourceEvidence
import cn.vectory.shutterdown.core.SourcePort
import cn.vectory.shutterdown.core.Target
import cn.vectory.shutterdown.core.TargetPaths
import cn.vectory.shutterdown.core.VaultResult
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal class VaultConfigAndSourceDeleteStore(
    private val db: VaultDatabase,
    private val dao: VaultDao,
    private val files: PrivateVaultFiles,
    private val secrets: KeystoreSecrets,
) {
    suspend fun saveServer(server: Server, password: CharArray?): VaultResult<Server> = vaultIo {
        require(server.id.isNotBlank() && server.displayName.isNotBlank() && server.host.isNotBlank())
        require(server.port in 1..65535 && server.host.none { it in "/\\\u0000" })
        require(TargetPaths.validateServerBasePath(server.baseShare, server.basePath) == null)
        val basePath = server.baseShare?.let { server.basePath?.let(TargetPaths::normalize) }
        val encrypted = password?.let(secrets::encrypt)
        db.withTransaction {
            val previous = dao.server(server.id)
            val secretRef = encrypted?.id ?: previous?.secretRef
            // 2026-11-02 user feedback: configVersion advances only when the CONNECTION config changes
            // (host/port/username/domain, or a newly entered password). A nickname-only or untouched
            // save keeps the version and the passing test's stamp, so the retest badge stays cleared.
            val next = server.copy(host = server.host.trim())
            val version = RetestRules.nextConfigVersion(previous?.let(::toServer), next, encrypted != null)
            val row = ServerRow(
                next.id, next.displayName, next.host, next.port, next.username, next.domain, secretRef, version,
                connTestedVersion = previous?.connTestedVersion,
                baseShare = next.baseShare,
                basePath = basePath,
            )
            if (encrypted != null) dao.insertSecret(encrypted)
            if (previous == null) dao.insertServer(row) else dao.updateServer(row)
            toServer(row)
        }
    }

    suspend fun saveTarget(target: Target): VaultResult<Target> = vaultIo {
        TargetPaths.checkShare(target.shareName); val normalized = TargetPaths.normalize(target.relativePath)
        OpDebugLog.info(OpDebugCategory.UPLOAD, "保存目标 id=${target.id}")
        require(target.id.isNotBlank() && target.label.isNotBlank())
        db.withTransaction {
            requireNotNull(dao.server(target.serverId))
            val row = TargetRow(target.id, target.serverId, target.shareName, normalized, target.label)
            if (dao.target(target.id) == null) dao.insertTarget(row) else dao.updateTarget(row)
            target.copy(relativePath = normalized)
        }
    }

    /** Rewrite matching targets in one transaction. Upload jobs retain their creation snapshots.
     *  [blockedTargetIds]：调用方已知处于活跃上传中的目标（上传引擎领取项后到落库 TRANSFERRING 之前，
     *  数据库里还没有可阻断的状态），一律跳过而不改写路径。 */
    suspend fun syncTargetsToBasePath(
        serverId: String,
        oldShare: String,
        oldPath: String,
        newShare: String,
        newPath: String,
        blockedTargetIds: Set<String>,
    ): SyncTargetsResult = withContext(Dispatchers.IO) {
        val (_, oldBase) = TargetPaths.joinBaseAndTail(oldShare, oldPath, "")
        val (_, newBase) = TargetPaths.joinBaseAndTail(newShare, newPath, "")
        db.withTransaction {
            val updated = mutableListOf<String>()
            val skipped = mutableListOf<SyncTargetsResult.Skipped>()
            for (target in dao.targetsOfServer(serverId)) {
                val tail = TargetPaths.stripBasePrefix(target.shareName, target.relativePath, oldShare, oldBase)
                    ?: continue
                val (share, path) = TargetPaths.joinBaseAndTail(newShare, newBase, tail)
                if (target.shareName == share && target.relativePath == path) continue
                // 2026-11-28：上传运行中（已领取、渲染/暂存、尚未落库 TRANSFERRING）的目标由调用方
                // 传入 blockedTargetIds；此时 SQL 阻断查询看不到未决标记，不能改写路径。
                if (target.id in blockedTargetIds) {
                    skipped.add(SyncTargetsResult.Skipped(target.id, "该目标正在上传中"))
                    continue
                }
                val snapshotPrefix = "${target.serverId}|${target.shareName}|${target.relativePath}|"
                val blocker = dao.targetPathChangeBlocker(target.id, snapshotPrefix)
                if (blocker == null) {
                    dao.updateTarget(target.copy(shareName = share, relativePath = path))
                    updated.add(target.id)
                } else {
                    val reason = when {
                        blocker.phase == "RENAME_ISSUED" -> "有远端提交待恢复或核对"
                        blocker.state == "TRANSFERRING" -> "有正在上传的任务项"
                        blocker.state == "CONFLICT_WAITING" -> "有上传冲突待处理"
                        blocker.state == "RECONCILIATION_REQUIRED" -> "有任务项待人工核对"
                        else -> "有远端临时文件待处理"
                    }
                    skipped.add(SyncTargetsResult.Skipped(target.id, reason))
                }
            }
            SyncTargetsResult(updated, skipped)
        }
    }

    suspend fun serverById(serverId: String): Server? = withContext(Dispatchers.IO) {
        dao.server(serverId)?.let(::toServer)
    }

    /** One-shot credential decrypt for a single network operation; the caller must zero the array after use. */
    suspend fun serverPassword(serverId: String): CharArray? = withContext(Dispatchers.IO) {
        val row = dao.server(serverId) ?: return@withContext null
        val secret = row.secretRef?.let { dao.secret(it) } ?: return@withContext null
        secrets.withDecrypted(secret) { chars -> chars.copyOf() }
    }

    /** 2026-11-03：**绑定冻结任务 configVersion** 的取密。server 行与 secretRef 在同一
     *  事务内读取，行内 configVersion 必须等于 [expectedConfigVersion]，否则抛 [cn.vectory.shutterdown.core.TargetDriftIOException]
     *  ——消除 guard（一次性检查）与每次远端操作取密之间的 TOCTOU：设置保存不受引擎泵互斥保护，
     *  渲染中/两次 SMB 操作间改密码后，下一次操作在解密边界即被拒绝，绝不拿新密码认证旧冻结端点。
     *  服务器或密文缺失仍返回 null（与单参版本一致，交调用方按认证缺失处理）。 */
    suspend fun serverPassword(serverId: String, expectedConfigVersion: Long): CharArray? = withContext(Dispatchers.IO) {
        db.withTransaction {
            val row = dao.server(serverId) ?: return@withTransaction null
            if (row.configVersion != expectedConfigVersion) throw cn.vectory.shutterdown.core.TargetDriftIOException()
            val secret = row.secretRef?.let { dao.secret(it) } ?: return@withTransaction null
            secrets.withDecrypted(secret) { chars -> chars.copyOf() }
        }
    }

    /** Retest mark: stamps the CURRENT configVersion after a fully passing connection test. */
    suspend fun markServerTested(serverId: String) = withContext(Dispatchers.IO) { dao.markServerTested(serverId) }

    /**
     * S14 referential-integrity delete. Two rejections:
     * 1. a server still referenced by any target (the RESTRICT FK backs this check);
     * 2. a server still referenced by an ACTIVE upload job through its frozen identity — the job's
     *    snapshot ("serverId|share|directory|…" / "serverId|…") pins the serverId the job was BUILT
     *    against, so re-pointing the target elsewhere (M2 edit bypass) no longer frees the old server:
     *    [serverPassword] for the in-flight job still resolves through that row. A FAILED item whose
     *    phase is RENAME_ISSUED still counts as open (unresolved commit pending recovery). Once
     *    every item of every referencing job is terminal (SUCCEEDED/FAILED-with-no-pending-phase/
     *    SKIPPED/COMMITTED_TIME_UNKNOWN), the server is deletable again — unless a legacy endpoint-less
     *    receipt still references it (receipts keep their self-describing frozen snapshot for
     *    history attributability). Deleting a server leaves its encrypted secret row behind — harmless.
     */
    suspend fun deleteServer(serverId: String): VaultResult<Unit> = vaultIo {
        db.withTransaction {
            requireNotNull(dao.server(serverId)) { "unknown server" }
            check(dao.targetCountOf(serverId) == 0) { "server still referenced by targets" }
            check(!hasActiveJobReferencingServer(serverId)) { "server still referenced by active upload jobs" }
            // Conservative legacy branch: a legacy job whose target identity could not be proven
            // (targetId NULL after the v5→v6 backfill) still holds its config reference open — reject.
            check(!hasUnprovenActiveLegacyJob()) { "存在目标引用不明的未完成任务，请先完成或放弃任务" }
            // Legacy-receipt attributability: endpoint-less snapshots ("serverId|share|dir|ver")
            // lose their serverId→endpoint mapping when the server row goes; block conservatively.
            // Endpoint-frozen (self-describing) receipts do not block.
            check(!hasLegacyReceiptForServer(serverId)) { "存在旧格式上传回执引用该服务器，保留服务器行以保住端点映射" }
            dao.deleteServerRow(serverId)
        }
    }

    /**
     * S14 delete，2026-11-05 后的语义：删除目标时，引用它的未完成任务**自动回退到"导入后
     * 未整理"**（可回退项 → SKIPPED"目标已删除，撤回到未整理"、释放 UPLOAD lease、删除 staged 文件、
     * 全 SKIPPED 的 job 行随之消失），取代旧的"有活动引用即拒绝"。引用按 targetId FROZEN at job
     * creation（upload_job.targetId，免疫后来的 saveTarget 编辑）判定；legacy pre-v6 jobs
     * （targetId NULL）按冻结快照前缀匹配（"serverId|share|directory|" 不含 '|'，前缀=精确身份匹配）。
     * 不可自动回退的项——上传中、提交未决（RENAME_ISSUED，远端改名可能已发生，恢复前提依赖 staged
     * 与配置引用）、待人工核对、冲突待处理、远端 part 未清理（storage 层无 deleteOwnPart 通道）——
     * 仍拒绝删除并给出中文原因（整组拒绝，绝不部分回退）。回退语义与 core unsend 拆回一致：staged
     * 三列由 upload_staged_update 触发器冻结，保持原值，仅文件在事务提交后删除。
     * 回执（自描述冻结快照）保留历史可归因性，不受影响。
     */
    suspend fun deleteTarget(targetId: String): VaultResult<Unit> = withContext(Dispatchers.IO) {
        val stagedNames = mutableListOf<String>()
        try {
            db.withTransaction {
                val target = requireNotNull(dao.target(targetId)) { "unknown target" }
                val legacyPrefix = "${target.serverId}|${target.shareName}|${target.relativePath}|"
                val jobs = dao.jobRows()
                // Conservative legacy branch（核心不变量，保持不变）：身份无法证明的 legacy 未完成
                // 任务可能正是建立在这个 target 上的——不得冒认归属，保留拒绝。
                check(jobs.none { job ->
                    job.targetId == null && !job.targetSnapshot.startsWith(legacyPrefix) &&
                        dao.uploadsOfJob(job.id).any { it.holdsConfigReference() }
                }) { "存在目标引用不明的未完成任务，请先完成或放弃任务" }
                val referencing = jobs.filter { job ->
                    (job.targetId == target.id || (job.targetId == null && job.targetSnapshot.startsWith(legacyPrefix))) &&
                        dao.uploadsOfJob(job.id).any { it.holdsConfigReference() }
                }
                // 整组校验先行：任一不可回退项即拒绝（给出对应中文原因），不做部分回退。
                for (job in referencing) for (row in dao.uploadsOfJob(job.id)) {
                    if (row.holdsConfigReference()) nonRevertibleReason(row)?.let { throw TargetDeleteRejected(it) }
                }
                for (job in referencing) for (row in dao.uploadsOfJob(job.id)) {
                    if (!row.holdsConfigReference()) continue
                    row.stagedName?.let { stagedNames.add(it) }
                    dao.updateUpload(row.copy(state = "SKIPPED", phase = "NONE", note = "目标已删除，撤回到未整理"))
                    dao.deleteFailedHistory(row.id)
                    dao.leaseByRef(row.id)?.let { lease ->
                        if (lease.holder == "UPLOAD") dao.releaseLease(lease.photoId, row.id, lease.epoch)
                    }
                }
                // 全 SKIPPED 且无 RENAME_ISSUED 的 job 行（含 item/receipt 级联）随之消失——"任务消失"。
                dao.deleteEmptyJobs()
                dao.deleteTargetRow(targetId)
            }
            stagedNames.forEach(files::deleteUploadStage)
            VaultResult.Success(Unit)
        } catch (e: TargetDeleteRejected) {
            VaultResult.Rejected(e.userReason)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            classifyVaultFailure(e)
        }
    }

    /** deleteTarget 的中文拒绝通道：绕过 classifyVaultFailure 的通用英文 IllegalStateException 文案。 */
    private class TargetDeleteRejected internal constructor(val userReason: String) : IllegalStateException(userReason)

    /** null = 可自动回退到未整理；非 null = 不可回退的中文原因。与 core unsend 的整组拒绝判定同口径：
     *  可回退 = QUEUED/STAGED/FAILED(非 RENAME_ISSUED)；storage 层另加 partFileId==null（无 deleteOwnPart
     *  通道，远端临时文件残留只能留给上传任务页撤回处理）。 */
    private fun nonRevertibleReason(row: UploadRow): String? = when {
        row.phase == "RENAME_ISSUED" ->
            "该目标有提交未决（改名可能已在远端执行）的任务项，请先在上传任务页完成恢复或核对后再删除"
        row.state == "TRANSFERRING" ->
            "该目标有正在上传的任务项，请等待完成或在上传任务页撤回后再删除"
        row.state == "CONFLICT_WAITING" ->
            "该目标有待处理冲突的任务项，请先在上传任务页处理冲突后再删除"
        row.state == "RECONCILIATION_REQUIRED" ->
            "该目标有待人工核对的任务项，请先在上传任务页完成核对后再删除"
        row.partFileId != null ->
            "该目标有远端临时文件未清理的任务项，请先在上传任务页撤回该照片后再删除"
        // 2026-12-01：v12 新增的远端残留记录（归属未知的 .part）同样不可静默丢弃。
        row.partCreationPending || !row.unownedParts.isNullOrBlank() ->
            "该目标有远端残留文件记录的任务项，请先在上传任务页撤回该照片后再删除"
        else -> null
    }

    /** Upload item states that still hold their target/server reference open; terminal states release it. */
    private val activeUploadStates = setOf("QUEUED", "STAGED", "TRANSFERRING", "CONFLICT_WAITING", "RECONCILIATION_REQUIRED")

    /** "active" cannot be the state enum alone — FAILED + RENAME_ISSUED is an unresolved commit
     *  (the rename may have happened; recovery re-compares the remote fileId, and the retry path still
     *  needs the live server row for credentials), so it keeps holding the config reference. */
    private fun UploadRow.holdsConfigReference(): Boolean =
        state in activeUploadStates || (state == "FAILED" && phase == "RENAME_ISSUED")

    /** True if any job with at least one reference-holding item was built against [serverId] (first snapshot field). */
    private fun hasActiveJobReferencingServer(serverId: String): Boolean =
        dao.jobRows().any { job ->
            job.targetSnapshot.substringBefore("|") == serverId &&
                dao.uploadsOfJob(job.id).any { it.holdsConfigReference() }
        }

    /** Any legacy (pre-v6) job that still holds its config reference but whose targetId stayed NULL
     *  after the migration backfill — its frozen identity cannot be proven, so every target/server delete
     *  is rejected until the user finishes or abandons the job. */
    private fun hasUnprovenActiveLegacyJob(): Boolean =
        dao.jobRows().any { job ->
            job.targetId == null && dao.uploadsOfJob(job.id).any { it.holdsConfigReference() }
        }

    /** Legacy receipt = endpoint-less 4-field snapshot; its serverId→endpoint mapping lives only in
     *  the live server row. Full 8-field (endpoint-frozen) receipts are self-describing and never block. */
    private fun hasLegacyReceiptForServer(serverId: String): Boolean =
        dao.receipts().any { receipt ->
            receipt.targetSnapshot.substringBefore("|") == serverId && receipt.targetSnapshot.split("|").size == 4
        }

    /**
     * Takes durable, non-expiring protection BEFORE source/private rehash and before constructing any system UI.
     *
     * 2026-11-02：逐张独立判定。不可删的照片（来源系统删不到、正在被其它流程占用）只从本次
     * 请求里剔除并在 [SourceDeleteRequest.skipped] 中返回，绝不因为其中一张而拒绝整批；一张都不剩时
     * 同样以成功返回（逐张原因完整，直接进结果页）。剔除者从未被加锁或改写状态。
     * 2026-11-03：私有副本完好/原片 rehash 两条保守剔除已移除（见 SourceDeletionGate），
     * 剩余剔除均为结构性（不在活动视图/处理中/已归档/来源非相册条目）。
     */
    suspend fun prepareSourceDelete(photoIds: Set<String>, source: SourcePort): VaultResult<SourceDeleteRequest> = vaultIo {
        require(photoIds.isNotEmpty()); val token = UUID.randomUUID().toString(); val now = Instant.now()
        val skipped = linkedMapOf<String, String>()   // photoId -> 结果页的原因文案
        val accepted = ArrayList<String>()
        try {
            // Phase 1 (read-only): snapshot the import records that are still candidates.
            val records = db.withTransaction {
                photoIds.mapNotNull { photoId ->
                    val photo = dao.photo(photoId); val imported = dao.imported(photoId)
                    if (photo == null || imported == null || photo.libraryState != "ACTIVE" ||
                        imported.requestInFlight || dao.lease(photoId) != null
                    ) {
                        skipped[photoId] = when {
                            photo == null || imported == null -> "照片记录不在活动视图，未发起删除"
                            imported.requestInFlight || dao.lease(photoId) != null -> "照片正在处理中，未发起删除"
                            else -> "此照片当前不可删除原片"
                        }
                        null
                    } else {
                        ImportRecord(photoId, photo.sourceIdentity, SourceEvidence.valueOf(imported.evidence),
                            FileDigest(imported.sha256, imported.length), photo.originalAssetId)
                    }
                }
            }
            // Phase 2 (outside the DB transaction): per-photo gate; file/source IO never holds the DB lock.
            // check() maps 1:1 over `records`, so the index pairs each verdict with its photo id even when
            // several photos share one source URI.
            val gates = SourceDeletionGate.check(records, source)
                .mapIndexed { index, gate -> records[index].photoId to gate }
                .toMap()
            db.withTransaction {
                records.forEach { record ->
                    val gate = gates.getValue(record.photoId)
                    val photo = dao.photo(record.photoId); val imported = dao.imported(record.photoId)
                    if (gate !is DeleteGate.MayRequest || photo == null || imported == null ||
                        photo.libraryState != "ACTIVE" || imported.requestInFlight || dao.lease(record.photoId) != null
                    ) {
                        skipped[record.photoId] = when {
                            gate is DeleteGate.Refused -> gate.userText
                            else -> "状态已变化，未发起删除"
                        }
                        return@forEach
                    }
                    dao.acquireVaultLease(photo, "SOURCE_DELETE_UI", token)
                    dao.updateImport(imported.copy(deleteState = "PENDING_REQUEST", requestToken = token,
                        requestInFlight = true, requestCreatedAt = now.toEpochMilli()))
                    accepted += record.photoId
                }
            }
            // 2026-11-02：一张都没剩下时不再抛错整批拒绝——那会连"每张为什么
            // 被剔除"的详情一起丢掉。零张被接受同样以成功返回（photoIds 为空、逐张原因完整）；
            // 此时没有任何 lease/状态被取得，token 从未持久化，上层直接进结果页逐张展示即可。
            SourceDeleteRequest(token, accepted.toList(), now, skipped.map { SkippedSourceDelete(it.key, it.value) })
        } catch (e: Exception) {
            // No request can have been launched: this use case has not returned its token yet.
            withContext(NonCancellable) {
                try { db.withTransaction {
                    accepted.forEach { photoId ->
                        val row = dao.imported(photoId)
                        if (row?.requestToken == token && row.requestInFlight) releaseSourceRequest(photoId, token, "NOT_ELIGIBLE")
                    }
                } }
                catch (releaseError: Exception) { e.addSuppressed(releaseError) }
            }
            throw e
        }
    }

    /**
     * S5 backing store for PersistedSourceDeleteAuthorizer: re-reads the frozen evidence under a
     * transaction and returns the items ONLY while the persisted token and every SOURCE_DELETE_UI
     * lease are still durably active. Any drift (released, completed, foreign lease) yields null,
     * so AndroidMediaSource.buildDeleteRequest refuses to build a system request.
     */
    suspend fun frozenSourceDeleteItems(request: SourceDeleteRequest): List<ImportRecord>? = withContext(Dispatchers.IO) {
        db.withTransaction {
            val rows = request.photoIds.mapNotNull { dao.imported(it) }
                .filter { it.requestToken == request.token && it.requestInFlight }
            if (rows.size != request.photoIds.size) return@withTransaction null
            val items = rows.map { imported ->
                val photo = dao.photo(imported.photoId) ?: return@withTransaction null
                val lease = dao.lease(imported.photoId)
                if (lease == null || lease.holder != "SOURCE_DELETE_UI" || lease.holderRef != request.token)
                    return@withTransaction null
                ImportRecord(imported.photoId, photo.sourceIdentity, SourceEvidence.valueOf(imported.evidence),
                    FileDigest(imported.sha256, imported.length), photo.originalAssetId)
            }
            items
        }
    }

    /**
     * 删源流程收尾（2026-11-04 取代旧 Light-G2“放弃”语义：触发系统相册授权即任务
     * 完成）：把 token 名下的在途行终态记 [finalState]、清 requestInFlight，并经
     * releaseSourceRequest 的 token+holder CAS 释放 SOURCE_DELETE_UI lease——照片不再被
     * 删源保护挡住，记录保留。
     *
     * [finalState] 允许调用方区分两种收尾——默认 UNAVAILABLE（结果未知、不臆断）；请求从未
     * 交给系统（构建失败/未发起即离页）传 NOT_ELIGIBLE（视为从未发起，回到可重删状态）。
     * 两条路径都走 token+holder CAS，不盲释。
     */
    suspend fun abandonSourceDelete(token: String, finalState: String): VaultResult<Unit> = vaultIo {
        db.withTransaction {
            val rows = dao.photos().mapNotNull { dao.imported(it.id) }
                .filter { it.requestToken == token && it.requestInFlight }
            check(rows.isNotEmpty()) { "unknown request token" }
            rows.forEach { row -> releaseSourceRequest(row.photoId, token, finalState) }
        }
    }

    /**
     * 2026-11-04 启动静默收尾：进程死在 prepare→发出系统请求窗口内时，
     * requestInFlight 与 SOURCE_DELETE_UI lease 可能残留；系统请求一旦发出，结果即不再被
     * 跟踪。启动时把所有在途行终态记 UNAVAILABLE（结果未知、不臆断删除成败）、清
     * requestInFlight；lease 仍持有时经 token+holder CAS 释放（releaseSourceRequest），
     * lease 已不在则只补终态，其他 holder 的 lease 不动。同时收尾旧 completeSourceDelete
     * 流程残留的 PENDING_REQUEST 且 requestInFlight=false 的行（这类
     * 行在新流程下无任何出口）——终态同样记 UNAVAILABLE。无 UI、尽力而为（失败留待下次启动）。
     */
    suspend fun settleInFlightSourceDeletesOnStartup() {
        withContext(Dispatchers.IO) {
            // RunCatching 会吞 CancellationException——改为显式 rethrow；
            // 失败只留警告日志（尽力而为，留待下次启动），不打断启动流程。
            try {
                db.withTransaction {
                    dao.photos().mapNotNull { p -> dao.imported(p.id)?.takeIf { it.requestInFlight } }
                        .forEach { row ->
                            val token = requireNotNull(row.requestToken)
                            when (val lease = dao.lease(row.photoId)) {
                                null -> dao.updateImport(row.copy(deleteState = "UNAVAILABLE", requestInFlight = false))
                                // 自有 lease：经 token+holder CAS 释放并一并补终态。
                                else -> if (lease.holder == "SOURCE_DELETE_UI" && lease.holderRef == token)
                                    releaseSourceRequest(row.photoId, token, "UNAVAILABLE")
                                // 他人持有：lease 不动（无凭据不盲释），但 requestInFlight 残留仍补终态。
                                else dao.updateImport(row.copy(deleteState = "UNAVAILABLE", requestInFlight = false))
                            }
                        }
                    // 旧 completeSourceDelete 残留：PENDING_REQUEST 已落库但 requestInFlight=false
                    //（新流程两字段同事务同时写，不存在这种中间态）。终态 UNAVAILABLE（结果未知）。
                    // 有 lease 的行不动（可能正被其他操作持有，留给各自流程）。
                    dao.photos().mapNotNull { p ->
                        dao.imported(p.id)?.takeIf { it.deleteState == "PENDING_REQUEST" && !it.requestInFlight }
                    }.forEach { row ->
                        if (dao.lease(row.photoId) == null) {
                            dao.updateImport(row.copy(deleteState = "UNAVAILABLE"))
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                android.util.Log.w("settleInFlightSourceDeletes", e.javaClass.simpleName)
            }
        }
    }

    private fun releaseSourceRequest(photoId: String, token: String, state: String) {
        val imported = requireNotNull(dao.imported(photoId)); val lease = requireNotNull(dao.lease(photoId))
        check(imported.requestToken == token && lease.holder == "SOURCE_DELETE_UI" && lease.holderRef == token)
        dao.updateImport(imported.copy(deleteState = state, requestInFlight = false))
        check(dao.releaseLease(photoId, token, lease.epoch) == 1)
    }
}
