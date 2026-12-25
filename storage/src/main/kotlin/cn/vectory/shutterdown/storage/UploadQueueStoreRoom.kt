// SPDX-License-Identifier: GPL-3.0-only
// Room-backed UploadQueueStore for the Fake engine. Real SMB is not wired at this stage.
package cn.vectory.shutterdown.storage

import cn.vectory.shutterdown.core.CommitPhase
import cn.vectory.shutterdown.core.Fingerprint
import cn.vectory.shutterdown.core.ItemState
import cn.vectory.shutterdown.core.JobHeader
import cn.vectory.shutterdown.core.PendingSendTarget
import cn.vectory.shutterdown.core.RemoteIdentity
import cn.vectory.shutterdown.core.RemotePartResidue
import cn.vectory.shutterdown.core.StagedJpeg
import cn.vectory.shutterdown.core.TargetPaths
import cn.vectory.shutterdown.core.TargetSnapshot
import cn.vectory.shutterdown.core.UploadCandidate
import cn.vectory.shutterdown.core.UploadHistoryEntry
import cn.vectory.shutterdown.core.UploadFencedException
import cn.vectory.shutterdown.core.UploadItem
import cn.vectory.shutterdown.core.UploadQueueStore
import cn.vectory.shutterdown.core.UploadReceipt
import cn.vectory.shutterdown.core.UploadStorePort
import cn.vectory.shutterdown.core.FileDigest
import cn.vectory.shutterdown.core.FrozenEndpoint
import cn.vectory.shutterdown.core.ReceiptSweepReport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.time.Instant
import org.json.JSONArray

/**
 * Implements the core upload seams over Room + the private vault files. All calls are synchronous
 * blocking operations. Upload workers use distinct item IDs, and Room serializes write transactions.
 */
internal class UploadQueueStoreRoom(
    private val db: VaultDatabase,
    private val files: PrivateVaultFiles,
    /** 返回 true = 真的物理清理了该照片（见 [UploadQueueStore.cleanupSettledPhoto]）。 */
    private val cleanupSettled: suspend (String) -> Boolean = { false },
) : UploadQueueStore {

    override suspend fun cleanupSettledPhoto(photoId: String): Boolean = cleanupSettled(photoId)

    private val dao get() = db.dao()

    /** Snapshot encoding: "serverId|share|directory|configVersion" (legacy, no frozen endpoint) or the
     *  endpoint-frozen form "serverId|share|directory|configVersion|host|port|username|domain" (empty domain = null).
     *  The '|' separator cannot appear in share paths; the first four parts are a stable prefix (receipt refs). */
    private fun encode(snapshot: TargetSnapshot): String = with(snapshot) {
        val base = "$serverId|$share|$directory|$configVersion"
        endpoint?.let { "$base|${it.host}|${it.port}|${it.username}|${it.domain ?: ""}" } ?: base
    }

    private fun decode(raw: String): TargetSnapshot {
        val parts = raw.split("|")
        require(parts.size == 4 || parts.size == 8) { "corrupt target snapshot" }
        val endpoint = if (parts.size == 8) FrozenEndpoint(parts[4], parts[5].toInt(), parts[6], parts[7].ifEmpty { null }) else null
        return TargetSnapshot(parts[0], parts[1], parts[2], parts[3].toLong(), endpoint)
    }

    override fun targetSnapshot(targetId: String): TargetSnapshot? {
        val target = dao.target(targetId) ?: return null
        val server = dao.server(target.serverId) ?: return null
        // Freeze the resolved endpoint at job creation: later server edits never re-target an existing job.
        return TargetSnapshot(
            server.id, target.shareName, target.relativePath, server.configVersion,
            FrozenEndpoint(server.host, server.port, server.username, server.domain),
        )
    }

    /** 2026-11-05（上传以当前保存的目标为准）：按 job 行冻结的 targetId 解析**当前**
     *  Target/Server 行（路径/端点/昵称均取最新值）。Target 已删除、job/server 行缺失或 legacy
     *  无 targetId 的 job 返回 null（调用方回退冻结快照）。注意 configVersion 也取当前值：路径编辑
     *  不推进 configVersion，此处与冻结值一致；服务器连接配置变更推进版本，但那会先被引擎的
     *  guardEndpointFrozen 拒绝，不会走到这里之后的取密。 */
    override fun currentTargetSnapshot(jobId: String): TargetSnapshot? {
        val targetId = dao.job(jobId)?.targetId ?: return null
        return targetSnapshot(targetId)
    }

    override fun resolveUploadTarget(snapshot: TargetSnapshot): TargetSnapshot {
        if (snapshot.endpoint != null) return snapshot
        val server = dao.server(snapshot.serverId)?.takeIf { it.configVersion == snapshot.configVersion } ?: return snapshot
        return snapshot.copy(endpoint = FrozenEndpoint(server.host, server.port, server.username, server.domain))
    }

    /** Fake round: the job header shows the server display name from the snapshot's connection. */
    // 昵称是任务头部唯一展示名；历史空昵称回退到主机（2026-11-02），再不济才用 "NAS"。
    override fun jobTargetId(jobId: String): String? = dao.job(jobId)?.targetId

    override fun jobTargetName(jobId: String): String? =
        dao.job(jobId)?.targetId?.let { dao.target(it)?.label }

    override fun targetLabel(snapshot: TargetSnapshot): String =
        dao.server(snapshot.serverId)?.let { it.displayName.ifBlank { it.host } } ?: "NAS"

    override fun targetDisplayPath(snapshot: TargetSnapshot): String {
        val server = dao.server(snapshot.serverId)
        return TargetPaths.displayTargetPath(snapshot.share, snapshot.directory, server?.baseShare, server?.basePath)
    }

    /** 待上传 tab（2026-11-03）：以任务建立时冻结快照解析**稳定目标身份
     *  key** = serverId|share|directory|v configVersion|host|port（同 serverId 改连接配置推进
     *  configVersion 后的新旧任务是不同目的地，只按前三段分会错误合组；legacy 无 endpoint 的行
     *  host/port 留空）+ 展示 label 两个字段——分组按 key，label 仅作组标题。server 行缺失时 label
     *  回退冻结 host，连快照都无法解析才诚实标「未知目标」。DAO 已按 createdAt ASC 排序；同照片跨
     *  多个未终态任务时首见保留 → 归最早创建的任务组。 */
    override fun pendingSendTargets(): Map<String, PendingSendTarget> {
        val byPhoto = LinkedHashMap<String, PendingSendTarget>()
        for (row in dao.pendingSendTargetRows()) {
            if (row.photoId in byPhoto) continue // earliest job wins (ORDER BY createdAt ASC)
            val target = try {
                val snapshot = decode(row.targetSnapshot)
                val label = dao.server(snapshot.serverId)?.let { it.displayName.ifBlank { it.host } }
                    ?: snapshot.endpoint?.host ?: "未知目标"
                PendingSendTarget(row.photoId, pendingIdentityKey(snapshot), label)
            } catch (_: IllegalArgumentException) {
                PendingSendTarget(row.photoId, row.targetSnapshot, "未知目标")
            }
            byPhoto[row.photoId] = target
        }
        return byPhoto
    }

    /** 身份 key 纳入 configVersion 与冻结 endpoint（host/port），完整结构化；'|' 不能
     *  出现在 share 路径（同 [encode]），host/port 亦不含 '|'。 */
    private fun pendingIdentityKey(snapshot: TargetSnapshot): String = with(snapshot) {
        "$serverId|$share|$directory|v$configVersion|${endpoint?.host ?: ""}|${endpoint?.port ?: ""}"
    }

    override fun targetChangedSince(snapshot: TargetSnapshot): Boolean =
        dao.server(snapshot.serverId)?.configVersion != snapshot.configVersion

    override fun validateCandidates(photoIds: List<String>): List<UploadCandidate>? {
        if (photoIds.isEmpty()) return null
        return photoIds.map { id ->
            val photo = dao.photo(id)
            val name = dao.name(id)
            if (photo == null || photo.deletedAt != null || photo.libraryState != "ACTIVE" ||
                dao.lease(id) != null || name == null
            ) return null
            // No direction gate (2026-11): an unproven orientation (0) no longer blocks
            // upload; photo.orientationConfirmed is only the editor's optional confirmation state.
            UploadCandidate(id, photo.revision, name.plannedName)
        }
    }

    override fun createJobTxn(jobId: String, targetId: String, snapshot: TargetSnapshot, createdAt: Instant, items: List<UploadItem>) {
        db.runInTransaction {
            checkEnqueueTarget(targetId, snapshot)
            dao.insertJob(JobRow(jobId, encode(snapshot), createdAt.toEpochMilli(), targetId))
            items.forEach { item -> insertItemRows(jobId, item) }
        }
    }

    /** Recheck the frozen destination in the transaction that creates or extends the job. */
    private fun checkEnqueueTarget(targetId: String, snapshot: TargetSnapshot) {
        val target = requireNotNull(dao.target(targetId)) { "target missing at enqueue" }
        val server = requireNotNull(dao.server(target.serverId)) { "server missing at enqueue" }
        check(target.serverId == snapshot.serverId && target.shareName == snapshot.share &&
            target.relativePath == snapshot.directory) { "target identity changed at enqueue" }
        check(server.configVersion == snapshot.configVersion) { "server config changed at enqueue" }
    }

    /** item + UPLOAD lease 的事务内写入（createJobTxn 与 appendToJobTxn 共用；调用方须已开启事务）：
     *  照片缺失抛 IAE，照片已变化或被占用抛 ISE，leaseEpoch 递增后插 lease 与 upload 行。 */
    private fun insertItemRows(jobId: String, item: UploadItem) {
        val photo = requireNotNull(dao.photo(item.photoId)) { "photo missing at enqueue" }
        // Candidate validation precedes this transaction. A stale photo must roll back the entire batch.
        check(photo.revision == item.photoRevision && photo.libraryState == "ACTIVE" && photo.deletedAt == null) {
            "photo changed at enqueue"
        }
        check(dao.lease(item.photoId) == null) { "photo already leased" }
        val epoch = photo.leaseEpoch + 1
        dao.updatePhoto(photo.copy(leaseEpoch = epoch))
        dao.insertLease(LeaseRow(item.photoId, "UPLOAD", item.id, epoch, System.currentTimeMillis()))
        dao.insertUpload(
            UploadRow(
                id = item.id, jobId = jobId, photoId = item.photoId, revision = item.photoRevision,
                plannedName = item.plannedName, finalName = item.finalOutputName, state = item.state.name,
                phase = item.phase.name, epoch = epoch,
            ),
        )
    }

    /** 2026-11-05 同目标合单：未结项状态名集合，与 core 的 [itemUnresolved] 同口径
     *  （SUCCEEDED/SKIPPED 之外的全部状态 + 一切 RENAME_ISSUED 未决提交行）。 */
    private val unresolvedItemStateNames = setOf(
        ItemState.QUEUED, ItemState.STAGED, ItemState.TRANSFERRING, ItemState.FAILED,
        ItemState.CONFLICT_WAITING, ItemState.RECONCILIATION_REQUIRED, ItemState.COMMITTED_TIME_UNKNOWN,
    ).map { it.name }.toSet()

    /** 行级未结判定（core itemUnresolved 的行形态）。 */
    private fun rowUnresolved(row: UploadRow): Boolean =
        row.phase == CommitPhase.RENAME_ISSUED.name || row.state in unresolvedItemStateNames

    /** 同目标合单（2026-11-05）：同 targetId 的任务中仍有未结项的最新一个；无则 null。 */
    override fun openJobIdForTarget(targetId: String): String? =
        dao.jobRows().asSequence().filter { it.targetId == targetId }
            .filter { job -> dao.uploadsOfJob(job.id).any { rowUnresolved(it) } }
            .maxByOrNull { it.createdAt }?.id

    /** 同目标合单（2026-11-05）：单事务内把新 item+lease 追加进既有 job。事务内重验 job 存在、
     *  targetId 一致、仍有未结项；任一不满足返回 false（不写入任何行），job 行/既有 item 行不动。 */
    override fun appendToJobTxn(jobId: String, targetId: String, items: List<UploadItem>): Boolean {
        var appended = false
        db.runInTransaction {
            val job = dao.job(jobId) ?: return@runInTransaction
            if (job.targetId != targetId) return@runInTransaction
            if (dao.uploadsOfJob(jobId).none { rowUnresolved(it) }) return@runInTransaction
            checkEnqueueTarget(targetId, decode(job.targetSnapshot))
            items.forEach { insertItemRows(jobId, it) }
            appended = true
        }
        return appended
    }

    override fun jobIds(): List<String> = dao.jobRows().map { it.id }
    override fun jobCreatedAt(jobId: String): Instant? = dao.job(jobId)?.let { Instant.ofEpochMilli(it.createdAt) }
    /** 一次 job 行 + 至多一次 target 行（原先 summaryOf 分别读 job×3 + target）。 */
    override fun jobHeader(jobId: String): JobHeader? = dao.job(jobId)?.let { job ->
        JobHeader(Instant.ofEpochMilli(job.createdAt), job.targetId, job.targetId?.let { dao.target(it)?.label })
    }
    override fun itemsOf(jobId: String): List<UploadItem> {
        val job = dao.job(jobId) ?: return emptyList()
        return dao.uploadsOfJob(jobId).map { toItem(it, job) }
    }

    override fun claimUpload(item: UploadItem): UploadItem? = db.runInTransaction<UploadItem?> {
        val row = dao.upload(item.id) ?: return@runInTransaction null
        if (!matchesJournal(row, item) || row.phase == CommitPhase.COMMITTED.name) return@runInTransaction null
        val photo = dao.photo(row.photoId) ?: return@runInTransaction null
        if (photo.libraryState != "ACTIVE" || photo.deletedAt != null) return@runInTransaction null
        val existing = dao.lease(photo.id)
        if (existing != null) {
            if (!ownsLease(existing, row)) return@runInTransaction null
            check(dao.releaseLease(photo.id, row.id, row.epoch) == 1)
        }
        val epoch = Math.addExact(photo.leaseEpoch, 1)
        check(dao.updatePhoto(photo.copy(leaseEpoch = epoch)) == 1)
        dao.insertLease(LeaseRow(photo.id, "UPLOAD", row.id, epoch, System.currentTimeMillis()))
        check(dao.updateUpload(row.copy(epoch = epoch)) == 1)
        item.copy(leaseEpoch = epoch)
    }

    override fun releaseUploadLease(item: UploadItem) {
        db.runInTransaction {
            val row = dao.upload(item.id) ?: return@runInTransaction
            if (matchesJournal(row, item) && ownsLease(dao.lease(row.photoId), row))
                check(dao.releaseLease(row.photoId, row.id, row.epoch) == 1)
        }
    }

    private fun ownsLease(lease: LeaseRow?, row: UploadRow): Boolean =
        lease != null && lease.holder == "UPLOAD" && lease.holderRef == row.id &&
            lease.photoId == row.photoId && lease.epoch == row.epoch

    private fun matchesJournal(row: UploadRow, item: UploadItem): Boolean =
        row.photoId == item.photoId && row.revision == item.photoRevision && row.epoch == item.leaseEpoch &&
            row.phase == item.persistedPhase.name && row.journalVersion == item.journalVersion

    override fun recoverStaged(staged: StagedJpeg): Boolean =
        files.recoverUploadStage(staged.localName, FileDigest(staged.fingerprint.sha256, staged.fingerprint.length))

    override fun writePendingStage(item: UploadItem, bytes: ByteArray): FileDigest =
        db.runInTransaction<FileDigest> {
            val row = dao.upload(item.id) ?: throw UploadFencedException()
            val staged = requireNotNull(item.staged)
            if (!matchesJournal(row, item) || !ownsLease(dao.lease(row.photoId), row) ||
                !row.stagePending || row.stagedName != staged.localName
            ) throw UploadFencedException()
            files.writeUploadStage(staged.localName, bytes)
        }

    override fun writeStaged(localName: String, bytes: ByteArray): FileDigest = files.writeUploadStage(localName, bytes)
    override fun discardStaged(item: UploadItem) {
        val staged = item.staged ?: return
        db.runInTransaction {
            val row = dao.upload(item.id) ?: throw UploadFencedException()
            if (!matchesJournal(row, item) || !ownsLease(dao.lease(row.photoId), row) ||
                row.stagedName != staged.localName
            ) throw UploadFencedException()
            files.deleteUploadStage(staged.localName)
        }
    }

    override fun deleteStaged(localName: String) = files.deleteUploadStage(localName)
    override fun stagedBytes(localName: String): ByteArray? = files.uploadStageBytes(localName)

    /** The Fake remote is in-process; nothing durable to list yet (a persistent scan comes with the real engine). */
    override fun remoteOrphanNames(): List<String> = emptyList()

    /** Receipt→archive back-fill uses the same durable proof and lease as normal settlement. */
    override fun sweepUnarchivedReceipts(): ReceiptSweepReport {
        var archived = 0
        var pending = 0
        for (row in dao.activePhotoReceipts()) {
            val done = db.runInTransaction<Boolean> {
                val photo = dao.photo(row.photoId) ?: return@runInTransaction false
                if (photo.libraryState != "ACTIVE" || hasOnlyLegacyFakeReceipts(dao, photo.id)) return@runInTransaction true
                val item = dao.upload(row.itemId) ?: return@runInTransaction false
                if (dao.receipt(row.itemId) != row) return@runInTransaction false
                // 2026-12-01：v11 升级遗留行（leaseEpoch/attemptTarget 恒 NULL）走专用收尾。
                if (row.leaseEpoch == null && item.attemptTarget == null) return@runInTransaction settleLegacyReceipt(row, item, photo)
                archiveProvenReceipt(row, item, photo)
            }
            if (done) archived++ else pending++
        }
        return ReceiptSweepReport(archived, pending)
    }

    override fun jobUpdates(): Flow<Unit> = db.invalidationTracker
        // 目标昵称、服务器昵称与基础路径变化时刷新任务页。
        .createFlow("upload_job", "upload_item", "upload_receipt", "photo", "photo_lease", "upload_history", "target", "server")
        .map { }

    // ---- UploadStorePort ----

    override fun save(item: UploadItem): UploadItem {
        // 状态转移与历史行同事务（2026-11-04 v0.1.4）：FAILED 终态（无未决提交）记一条失败历史；离开该终态
        // （SKIPPED 拆回/取消、重试、提交未决 FAILED+RENAME_ISSUED、COMMITTED_TIME_UNKNOWN）则清除该项旧失败历史行。清理本机副本的门控不经此路径（仍只由回执+archiveAfterReceipt 触发）。
        return db.runInTransaction<UploadItem> {
            val row = advanceJournal(item)
            check(dao.updateUpload(rowFrom(item, row)) == 1)
            when {
                item.state == ItemState.FAILED && item.phase != CommitPhase.RENAME_ISSUED ->
                    recordFailedHistory(item.id)
                // 其余一切状态（SKIPPED、重试后的非失败态、FAILED+RENAME_ISSUED 提交未决、COMMITTED_TIME_UNKNOWN 等）：
                // 该项已离开"已定论失败"，清除旧失败行（只删 outcome='FAILED'；SUCCESS 行不动，成功行由 archiveAfterReceipt 写）。
                else -> dao.deleteFailedHistory(item.id)
            }
            item.copy(journalVersion = row.journalVersion, persistedPhase = item.phase)
        }
    }

    /** 失败历史行：同 itemId 已有成功行则不动（成功不被失败覆盖）；已有失败行则刷新时间/总数。 */
    private fun recordFailedHistory(itemId: String) {
        val item = dao.upload(itemId) ?: return
        val job = dao.job(item.jobId) ?: return
        val total = dao.uploadsOfJob(item.jobId).count { it.state != "SKIPPED" }
        val now = System.currentTimeMillis()
        // Save the job's frozen path so history can outlive cleanup of the job.
        val snapshot = try { decode(job.targetSnapshot) } catch (_: IllegalArgumentException) { null }
        val label = snapshot?.let(::targetLabel) ?: "未知目标"
        val path = snapshot?.let { TargetPaths.displaySharePath(it.share, it.directory) }
        if (dao.insertHistory(HistoryRow(itemId, item.jobId, label, job.createdAt, total, now, HISTORY_FAILED, path)) == -1L) {
            dao.refreshFailedHistory(itemId, now, total)
        }
    }

    override fun load(itemId: String): UploadItem {
        val row = dao.upload(itemId) ?: throw IllegalArgumentException("unknown upload item $itemId")
        val job = requireNotNull(dao.job(row.jobId)) { "orphan upload item" }
        return toItem(row, job)
    }

    override fun saveReceipt(item: UploadItem, receipt: UploadReceipt): UploadItem = db.runInTransaction<UploadItem> {
        val row = advanceJournal(item)
        if (row.phase != CommitPhase.RENAME_ISSUED.name || item.phase != CommitPhase.COMMITTED ||
            receipt.itemId != item.id || receipt.leaseEpoch != row.epoch ||
            receipt.photoId != row.photoId || receipt.photoRevision != row.revision ||
            receipt.outputName != row.finalName ||
            receipt.fingerprint != Fingerprint(requireNotNull(row.sha256), requireNotNull(row.length)) ||
            row.attemptTarget != encode(receipt.target) || row.partFileId == null ||
            item.partFileId != row.partFileId || item.finalOutputName != row.finalName ||
            item.attemptTarget != receipt.target || item.staged?.fingerprint != receipt.fingerprint ||
            row.stagePending || dao.photo(row.photoId)?.revision != row.revision
        ) throw UploadFencedException()
        dao.insertReceipt(
            ReceiptRow(item.id, row.photoId, row.revision, requireNotNull(row.attemptTarget),
                receipt.outputName, receipt.fingerprint.sha256, receipt.fingerprint.length, row.partFileId,
                if (receipt.uploadedAt != null) "KNOWN" else "UNKNOWN", receipt.uploadedAt?.toEpochMilli(), row.epoch),
        )
        check(dao.updateUpload(rowFrom(item, row)) == 1)
        item.copy(journalVersion = row.journalVersion, persistedPhase = item.phase)
    }

    override fun archiveAfterReceipt(receipt: UploadReceipt) {
        db.runInTransaction {
            val row = dao.receipt(receipt.itemId) ?: return@runInTransaction
            val item = dao.upload(row.itemId) ?: return@runInTransaction
            val photo = dao.photo(row.photoId) ?: return@runInTransaction
            if (item.epoch != receipt.leaseEpoch || row.photoId != receipt.photoId || row.revision != receipt.photoRevision ||
                row.targetSnapshot != encode(receipt.target) || row.outputName != receipt.outputName ||
                Fingerprint(row.sha256, row.length) != receipt.fingerprint || row.uploadedAt != receipt.uploadedAt?.toEpochMilli()
            ) return@runInTransaction
            archiveProvenReceipt(row, item, photo)
        }
    }

    private fun archiveProvenReceipt(receipt: ReceiptRow, item: UploadRow, photo: PhotoRow): Boolean {
        val known = receipt.uploadedAt != null
        if (photo.libraryState != "ACTIVE" || photo.deletedAt != null || photo.revision != receipt.revision ||
            item.photoId != photo.id || item.revision != photo.revision || item.phase != CommitPhase.COMMITTED.name ||
            !ownsLease(dao.lease(photo.id), item) || photo.leaseEpoch != item.epoch ||
            receipt.leaseEpoch != item.epoch || item.attemptTarget != receipt.targetSnapshot || item.finalName != receipt.outputName ||
            item.sha256 != receipt.sha256 || item.length != receipt.length || item.partFileId != receipt.remoteFileId ||
            (known && (item.state != ItemState.SUCCEEDED.name || receipt.timeState != "KNOWN")) ||
            (!known && (item.state != ItemState.COMMITTED_TIME_UNKNOWN.name || receipt.timeState != "UNKNOWN"))
        ) return false
        val now = System.currentTimeMillis()
        check(dao.updatePhoto(photo.copy(
            libraryState = if (known) "DELETE_QUEUED" else "ARCHIVED",
            archivedAt = now, uploadedAt = receipt.uploadedAt, deletedAt = now,
        )) == 1)
        check(dao.releaseLease(photo.id, item.id, item.epoch) == 1)
        recordHistory(item.id, receipt.uploadedAt)
        return true
    }

    /** v11→v12 升级遗留的“已落回执未归档”行安全收尾（2026-12-01）。
     *  历史行的 receipt.leaseEpoch / item.attemptTarget 恒为 NULL，archiveProvenReceipt 的 fencing
     *  永远拒绝，UPLOAD lease 永不释放 → 照片被锁死且无任何 UI 解套出口。这里只做两件事，绝不
     *  触发自动物理清理：
     *  · 证据吻合（revision/finalName/sha256/length/partFileId 与回执一致）→ 照片转 ARCHIVED
     *    （即便 uploadedAt 已知也只 ARCHIVED，不 DELETE_QUEUED）、记录历史、释放 lease；
     *  · 证据不吻合 → 仅释放 lease（照片保持 ACTIVE，由用户手工处理），回执保留作核对证据。
     *  幂等：重复 sweep 无 lease 可释放时同样安全。 */
    private fun settleLegacyReceipt(receipt: ReceiptRow, item: UploadRow, photo: PhotoRow): Boolean {
        if (item.phase != CommitPhase.COMMITTED.name ||
            (item.state != ItemState.SUCCEEDED.name && item.state != ItemState.COMMITTED_TIME_UNKNOWN.name)
        ) return false
        val lease = dao.lease(photo.id)
        if (ownsLease(lease, item) && photo.leaseEpoch == item.epoch) {
            check(dao.releaseLease(photo.id, item.id, item.epoch) == 1)
        }
        val proven = photo.revision == receipt.revision && item.revision == photo.revision &&
            item.finalName == receipt.outputName && item.sha256 == receipt.sha256 &&
            item.length == receipt.length && item.partFileId == receipt.remoteFileId
        if (proven) {
            val now = System.currentTimeMillis()
            check(dao.updatePhoto(photo.copy(
                libraryState = "ARCHIVED", archivedAt = now, uploadedAt = receipt.uploadedAt, deletedAt = now,
            )) == 1)
            recordHistory(item.id, receipt.uploadedAt)
        }
        // 证据不吻合：锁已解除但照片保持 ACTIVE、回执留作核对证据 → 记 pending（人工处理）。
        return proven
    }

    /** 记录一条已核实成功项的历史展示行（须在 item/job 行仍存在时、事务内调用）。uploadedAt 未知
     *  （COMMITTED_TIME_UNKNOWN，留人工处理）不记。幂等：同 itemId 重复调用不重复计数。 */
    private fun recordHistory(itemId: String, uploadedAtMillis: Long?) {
        if (uploadedAtMillis == null) return
        val item = dao.upload(itemId) ?: return
        val job = dao.job(item.jobId) ?: return
        val total = dao.uploadsOfJob(item.jobId).count { it.state != "SKIPPED" }
        // 成功覆盖同 itemId 的失败行（REPLACE）；重复成功调用幂等（同键同值）。
        // History groups by job; use its frozen destination even if a later attempt took another path.
        val snapshot = decode(job.targetSnapshot)
        val path = TargetPaths.displaySharePath(snapshot.share, snapshot.directory)
        dao.upsertSuccessHistory(
            HistoryRow(itemId, item.jobId, targetLabel(snapshot), job.createdAt, total, uploadedAtMillis, targetPath = path),
        )
    }

    override fun uploadHistory(): List<UploadHistoryEntry> = dao.historyJobs().map {
        // The archived path is independent of the current target settings.
        UploadHistoryEntry(
            it.jobId, it.targetLabel, Instant.ofEpochMilli(it.createdAt), Instant.ofEpochMilli(it.settledAt),
            it.succeeded, maxOf(it.total, it.succeeded + it.failed), it.failed, targetPath = it.targetPath,
        )
    }

    override fun clearUploadHistory(jobIds: Collection<String>) {
        // 展示表硬删除；SQLite 变量上限 999，分批。
        jobIds.distinct().chunked(500).forEach { dao.deleteHistoryOfJobs(it) }
    }

    override fun photoStillFrozen(item: UploadItem): Boolean = db.runInTransaction<Boolean> {
        val row = dao.upload(item.id) ?: return@runInTransaction false
        val photo = dao.photo(item.photoId) ?: return@runInTransaction false
        matchesJournal(row, item) && photo.revision == item.photoRevision &&
            photo.leaseEpoch == item.leaseEpoch && ownsLease(dao.lease(item.photoId), row)
    }

    override fun stagedIntact(staged: StagedJpeg): Boolean =
        files.uploadStageDigest(staged.localName)?.let { it.sha256 == staged.fingerprint.sha256 && it.length == staged.fingerprint.length } == true

    // ---- mapping ----

    private fun advanceJournal(item: UploadItem): UploadRow {
        if (dao.advanceUploadJournal(item.id, item.leaseEpoch, item.persistedPhase.name, item.journalVersion) != 1)
            throw UploadFencedException()
        val row = requireNotNull(dao.upload(item.id))
        if (row.photoId != item.photoId || row.revision != item.photoRevision || row.phase == CommitPhase.COMMITTED.name)
            throw UploadFencedException()
        return row
    }

    private fun rowFrom(item: UploadItem, existing: UploadRow): UploadRow = UploadRow(
        id = item.id, jobId = existing.jobId, photoId = existing.photoId, revision = item.photoRevision,
        plannedName = item.plannedName, finalName = item.finalOutputName, state = item.state.name,
        phase = item.phase.name,
        stagedName = item.staged?.localName, sha256 = item.staged?.fingerprint?.sha256,
        length = item.staged?.fingerprint?.length, crc32 = item.staged?.crc32,
        partFileId = item.partFileId, attempt = item.attempt, epoch = existing.epoch,
        crcRenamed = item.crcRenamed, note = item.note,
        // 2026-11-05：追加可选 size|lwt（老行为 "fileId|version" 仍可读，新字段读不到时为 null）。
        conflictSeen = item.conflictSeen?.let(::encodeConflictSeen),
        replaceUnsupported = item.replaceUnsupported,
        attemptTarget = item.attemptTarget?.let(::encode), stagePending = item.stagePending, journalVersion = existing.journalVersion,
        partCreationPending = item.partCreationPending,
        unownedParts = item.unownedParts.takeIf { it.isNotEmpty() }?.let { parts ->
            JSONArray().apply { parts.forEach { put(JSONArray().put(it.name).put(encode(it.target))) } }.toString()
        },
        conflictFingerprint = item.conflictFingerprint?.let { "${it.sha256}|${it.length}" },
    )

    private fun toItem(row: UploadRow, job: JobRow): UploadItem = UploadItem(
        id = row.id, photoId = row.photoId, photoRevision = row.revision, target = decode(job.targetSnapshot),
        plannedName = row.plannedName, finalOutputName = row.finalName,
        staged = row.stagedName?.let {
            StagedJpeg(it, Fingerprint(requireNotNull(row.sha256), requireNotNull(row.length)), requireNotNull(row.crc32))
        },
        state = ItemState.valueOf(row.state), phase = CommitPhase.valueOf(row.phase), attempt = row.attempt,
        partFileId = row.partFileId, crcRenamed = row.crcRenamed,
        conflictSeen = row.conflictSeen?.let {
            val parts = it.split("|")
            RemoteIdentity(
                parts[0], parts.getOrElse(1) { "" },
                parts.getOrNull(2)?.toLongOrNull(), parts.getOrNull(3)?.toLongOrNull(),
            )
        },
        replaceUnsupported = row.replaceUnsupported, note = row.note,
        attemptTarget = row.attemptTarget?.let(::decode), stagePending = row.stagePending,
        leaseEpoch = row.epoch, journalVersion = row.journalVersion,
        partCreationPending = row.partCreationPending,
        unownedParts = row.unownedParts?.let { raw ->
            val parts = JSONArray(raw)
            List(parts.length()) { index ->
                val part = parts.getJSONArray(index)
                RemotePartResidue(part.getString(0), decode(part.getString(1)))
            }
        }.orEmpty(),
        conflictFingerprint = row.conflictFingerprint?.let {
            Fingerprint(it.substringBefore("|"), it.substringAfter("|").toLong())
        },
    )
}

internal fun encodeConflictSeen(id: RemoteIdentity): String {
    require(id.sizeBytes != null || id.lastWriteEpochMs == null) {
        "Conflict identity with last-write time requires size"
    }
    return buildString {
        append(id.fileId).append('|').append(id.version)
        id.sizeBytes?.let { append('|').append(it) }
        id.lastWriteEpochMs?.let { append('|').append(it) }
    }
}
