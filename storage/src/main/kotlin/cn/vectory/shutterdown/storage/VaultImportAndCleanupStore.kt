// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.storage

import androidx.room.withTransaction
import cn.vectory.shutterdown.core.ArchivedEntry
import cn.vectory.shutterdown.core.CaptureTime
import cn.vectory.shutterdown.core.CaptureTimeParser
import cn.vectory.shutterdown.core.CleanupReport
import cn.vectory.shutterdown.core.CleanupStep
import cn.vectory.shutterdown.core.FallbackCandidate
import cn.vectory.shutterdown.core.FileDigest
import cn.vectory.shutterdown.core.Fingerprint
import cn.vectory.shutterdown.core.ImportRequest
import cn.vectory.shutterdown.core.ImportedInspection
import cn.vectory.shutterdown.core.JournalState
import cn.vectory.shutterdown.core.LibraryState
import cn.vectory.shutterdown.core.Photo
import cn.vectory.shutterdown.core.PrivateAssetInspector
import cn.vectory.shutterdown.core.RetentionVerdict
import cn.vectory.shutterdown.core.SourceEvidence
import cn.vectory.shutterdown.core.TimeSource
import cn.vectory.shutterdown.core.VaultResult
import cn.vectory.shutterdown.core.cleanupVerdicts
import cn.vectory.shutterdown.core.conservativePhysicalSteps
import cn.vectory.shutterdown.core.retentionVerdict
import java.io.OutputStream
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class VaultImportAndCleanupStore(
    private val db: VaultDatabase,
    private val dao: VaultDao,
    private val files: PrivateVaultFiles,
    private val thumbnailsDir: java.io.File?,
    private val cleanupMutex: Mutex,
    private val rowMappers: VaultRowMappers,
    private val onDurablePhase: (String) -> Unit,
) {
    suspend fun importCopy(request: ImportRequest, inspector: PrivateAssetInspector): VaultResult<Photo> = vaultIo {
        require(request.sourceIdentity.isNotBlank() && request.originalName.isNotBlank())
        val photoId = id(); val assetId = id(); val journalId = id(); val temp = files.newTempName(); val now = Instant.now()
        var journal = JournalRow(journalId, photoId, "IMPORT", 0, temp, assetId, null, state = "V2_STAGING")
        // Journal precedes creating any file, including the temporary file.
        try {
            db.withTransaction { dao.insertJournal(journal) }
            val digest = files.writeAndSync(temp, { out -> request.openStream().use { it.copyTo(out) } }) {
                journal = advanceOutsideTransaction(journal, journal.copy(state = "V2_TEMP_OWNED"))
            }
            require(digest.length > 0) { "empty original" }
            val inspected = inspector.inspect(files.tempFile(temp))
            require(inspected.mime.startsWith("image/")) { "image required" }
            val sourceMatches = request.expectedSource == Fingerprint(digest.sha256, digest.length)
            val evidence = if (sourceMatches) request.evidence else SourceEvidence.UNVERIFIED
            val resolved = CaptureTimeParser.resolve(inspected.captureTags, request.mediaStoreDateTaken, now)
            // 2026-11-04：EXIF 拍摄时间缺失/无效时以导入时刻为拍摄时间（设备本地时区墙钟，
            // 置信度按“用户既定策略”记 USER_CONFIRMED），不再进入“待补录”状态，导入即定名。
            val time = resolvedCaptureTime(resolved, now)
            journal = advance(journal, journal.copy(sha256 = digest.sha256, length = digest.length, state = "V2_STAGED_FSYNCED"))
            journal = advance(journal, journal.copy(state = "V2_PUBLISH_INTENT"))
            files.publishNoReplace(temp, assetId, digest) {
                journal = advanceOutsideTransaction(journal, journal.copy(state = "V2_NEW_OWNED"))
            }
            journal = advance(journal, journal.copy(state = "V2_PUBLISHED"))
            val result = try {
                db.withTransaction {
                    checkJournal(journal)
                    check(journal.state == "V2_PUBLISHED") { "incomplete original" }
                    val duplicate = dao.duplicate(request.sourceIdentity, digest.sha256)
                    if (duplicate != null) return@withTransaction requireNotNull(dao.photo(duplicate.photoId))
                    val photo = withTime(PhotoRow(photoId, originalAssetId = assetId, originalName = request.originalName,
                        sourceIdentity = request.sourceIdentity, importedAt = now.toEpochMilli()), time)
                    dao.insertPhoto(photo)
                    dao.insertAsset(assetRow(assetId, photoId, "ORIGINAL", inspected, digest))
                    dao.insertImport(ImportRow(photoId, request.sourceIdentity, evidence.name, digest.sha256, digest.length))
                    allocateName(photoId, time)   // 2026-11-04：导入即有拍摄时间，导入即定名
                    dao.updateJournal(journal.copy(state = "V2_DB_COMMITTED"))
                    photo
                }.also { onDurablePhase("V2_DB_COMMITTED") }
            } catch (e: Exception) {
                // A lost response is not proof of rollback. Re-read the committed identity before any cleanup.
                val committed = db.withTransaction {
                    val durable = dao.journal(journalId)
                    dao.photo(photoId)?.takeIf { it.originalAssetId == assetId && phase(durable).committed }
                }
                if (committed == null) throw e else committed
            }
            if (result.id != photoId) db.withTransaction { check(discardUnreferenced(requireNotNull(dao.journal(journalId)))) }
            else try { finishCommitted(journal.copy(state = "V2_DB_COMMITTED")) } catch (_: java.io.IOException) {
                // The committed original stays visible. Durable journal records pending temp cleanup.
            }
            db.withTransaction { rowMappers.toPhoto(result) }
        } catch (error: Exception) {
            settleFailure(journal, error)
            throw error
        }
    }

    /**
     * Batch import with per-item independent failure semantics: every photo
     * succeeds or fails on its own journal transaction; successful items are imported and take over their originals,
     * failed items are neither imported nor have their source deleted. Within the batch, photos of the same second
     * are numbered by sub-second, then batch index; late imports always take high-water + 1, never reordering.
     * Duplicates reuse the existing photo without allocating a new name.
     * [onChecked] runs once per prepared or rejected item before the batch allocates names.
     * [onOutcome] reports each settled result with its original request index, in settlement order.
     */
    suspend fun importBatch(
        requests: List<ImportRequest>,
        inspector: PrivateAssetInspector,
        onChecked: () -> Unit,
        onOutcome: (Int, BatchImportOutcome) -> Unit,
    ): VaultResult<List<BatchImportOutcome>> = vaultIo {
        require(requests.isNotEmpty()) { "empty batch" }
        require(requests.all { it.sourceIdentity.isNotBlank() && it.originalName.isNotBlank() })
        class Staged(val index: Int, val request: ImportRequest, val photoId: String, val assetId: String,
                     val digest: FileDigest, val inspected: ImportedInspection, val time: CaptureTime,
                     val evidence: SourceEvidence, val journal: JournalRow)
        val now = Instant.now()
        val openJournals = LinkedHashMap<String, JournalRow>()
        fun tracked(next: JournalRow): JournalRow { openJournals[next.id] = next; return next }
        val staged = mutableListOf<Staged>()
        val outcomes = MutableList<BatchImportOutcome?>(requests.size) { null }
        fun report(index: Int, outcome: BatchImportOutcome) {
            outcomes[index] = outcome
            onOutcome(index, outcome)
        }
        fun failed(index: Int, request: ImportRequest, error: Exception, stage: String) {
            report(index, BatchImportOutcome.Failed(request.sourceIdentity, request.originalName, classifyVaultFailure(error),
                stage, request.declaredMime, error.javaClass.name, error.message?.take(240)))
        }
        try {
            requests.forEachIndexed { index, request ->
                val photoId = id(); val assetId = id(); val journalId = id(); val temp = files.newTempName()
                var journal = JournalRow(journalId, photoId, "IMPORT", 0, temp, assetId, null, state = "V2_STAGING")
                // Phase marker for the per-item debug detail (user): copy → inspect → publish → commit.
                var stage = "复制"
                try {
                    // Journal precedes creating any file, including the temporary file.
                    db.withTransaction { dao.insertJournal(journal) }.also { openJournals[journalId] = journal }
                    val digest = files.writeAndSync(temp, { out -> request.openStream().use { it.copyTo(out) } }) {
                        journal = tracked(advanceOutsideTransaction(journal, journal.copy(state = "V2_TEMP_OWNED")))
                    }
                    require(digest.length > 0) { "empty original" }
                    stage = "校验"
                    val inspected = inspector.inspect(files.tempFile(temp))
                    require(inspected.mime.startsWith("image/")) { "image required" }
                    val sourceMatches = request.expectedSource == Fingerprint(digest.sha256, digest.length)
                    val evidence = if (sourceMatches) request.evidence else SourceEvidence.UNVERIFIED
                    val resolved = CaptureTimeParser.resolve(inspected.captureTags, request.mediaStoreDateTaken, now)
                    // 同 importCopy：导入时刻兜底（2026-11-04），batch 内不再出现无拍摄时间项。
                    val time = resolvedCaptureTime(resolved, now)
                    journal = tracked(advance(journal, journal.copy(sha256 = digest.sha256, length = digest.length, state = "V2_STAGED_FSYNCED")))
                    journal = tracked(advance(journal, journal.copy(state = "V2_PUBLISH_INTENT")))
                    stage = "发布"
                    files.publishNoReplace(temp, assetId, digest) {
                        journal = tracked(advanceOutsideTransaction(journal, journal.copy(state = "V2_NEW_OWNED")))
                    }
                    journal = tracked(advance(journal, journal.copy(state = "V2_PUBLISHED")))
                    staged += Staged(index, request, photoId, assetId, digest, inspected, time, evidence, journal)
                } catch (error: Exception) {
                    settleFailure(journal, error)
                    if (error is CancellationException) throw error
                    openJournals.remove(journalId)
                    failed(index, request, error, stage)
                }
                onChecked()
            }
            // Intra-batch deterministic numbering: EXIF wall clock, then sub-second, then batch index.
            staged.sortedWith(compareBy({ it.time.wallClock }, { it.time.subSecond }, { it.index })).forEach { s ->
                val request = s.request; val journal = s.journal
                val outcome = try {
                    db.withTransaction {
                        checkJournal(journal)
                        check(journal.state == "V2_PUBLISHED") { "incomplete original" }
                        val duplicate = dao.duplicate(request.sourceIdentity, s.digest.sha256)
                        if (duplicate != null) return@withTransaction requireNotNull(dao.photo(duplicate.photoId))
                        // Photo, asset, import, name and journal commit land in ONE per-item transaction; the
                        // capture time is always present (import-moment fallback), so every
                        // committed photo is named in the same transaction.
                        val photo = withTime(PhotoRow(s.photoId, originalAssetId = s.assetId, originalName = request.originalName,
                            sourceIdentity = request.sourceIdentity, importedAt = now.toEpochMilli()), s.time)
                        dao.insertPhoto(photo)
                        dao.insertAsset(assetRow(s.assetId, s.photoId, "ORIGINAL", s.inspected, s.digest))
                        dao.insertImport(ImportRow(s.photoId, request.sourceIdentity, s.evidence.name, s.digest.sha256, s.digest.length))
                        allocateName(s.photoId, s.time)   // 2026-11-04：导入即有拍摄时间，导入即定名
                        dao.updateJournal(journal.copy(state = "V2_DB_COMMITTED"))
                        photo
                    }.also { onDurablePhase("V2_DB_COMMITTED") }
                } catch (e: Exception) {
                    if (e is CancellationException) { settleFailure(journal, e); throw e }
                    // A lost response is not proof of rollback. Re-read the committed identity before any cleanup.
                    // A duplicate commits no photo of its own: a durable match on sourceIdentity+sha256 means the
                    // reuse itself was confirmed, so the existing identity is the committed outcome.
                    val committed = db.withTransaction {
                        val durable = dao.journal(journal.id)
                        dao.photo(s.photoId)?.takeIf { it.originalAssetId == s.assetId && phase(durable).committed }
                            ?: dao.duplicate(request.sourceIdentity, s.digest.sha256)?.let { dao.photo(it.photoId) }
                    }
                    openJournals.remove(journal.id)
                    if (committed == null) { settleFailure(journal, e); failed(s.index, request, e, "落库"); return@forEach }
                    committed
                }
                openJournals.remove(journal.id)
                // A confirmed result is final: cleanup NEVER upgrades it into a batch failure (§185). A failed
                // cleanup keeps the durable journal open for startup recovery while the item still reports Imported
                // and the batch continues; only cancellation still aborts everything.
                if (outcome.id != s.photoId) {
                    // A duplicate reuses the existing photo; its unreferenced original is discarded under the journal CAS.
                    try { db.withTransaction { check(discardUnreferenced(requireNotNull(dao.journal(journal.id)))) } }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { openJournals[journal.id] = journal }
                } else try { finishCommitted(journal.copy(state = "V2_DB_COMMITTED")) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { openJournals[journal.id] = journal }
                report(s.index, BatchImportOutcome.Imported(request.sourceIdentity, request.originalName,
                    db.withTransaction { rowMappers.toPhoto(outcome) }))
            }
            outcomes.map { requireNotNull(it) }
        } catch (error: Exception) {
            openJournals.values.forEach { journal -> settleFailure(journal, error) }
            throw error
        }
    }

    /**
     * Records the user's confirmation of the direction for a photo whose inspection could not prove one
     * (asset.orientation == 0). Photo-row CAS only: the immutable original asset row is never rewritten;
     * confirming clears the "方向待确认" state and re-enables upload for this photo. Rotation fixes go
     * through the normal editor (saveProcessed), never through this mark.
     */
    suspend fun confirmOrientation(photoId: String, expectedRevision: Long, orientation: Int): VaultResult<Photo> = vaultIo {
        require(orientation in 1..8) { "invalid orientation" }
        db.withTransaction {
            val photo = requireNotNull(dao.photo(photoId)) { "unknown photo" }
            check(photo.deletedAt == null && photo.libraryState == "ACTIVE" && dao.lease(photoId) == null) {
                "photo is protected or no longer active"
            }
            check(dao.confirmOrientation(photoId, expectedRevision, orientation) == 1) { "stale revision or already confirmed" }
            rowMappers.toPhoto(requireNotNull(dao.photo(photoId)))
        }
    }

    /** render must preserve the original separately. Unsupported rendering must throw BEFORE successful publication. */
    suspend fun saveProcessed(photoId: String, expectedRevision: Long, render: (OutputStream) -> Unit,
                              inspector: PrivateAssetInspector): VaultResult<Photo> = vaultIo {
        val journalId = id(); val newId = id(); val temp = files.newTempName()
        var journal = JournalRow(journalId, photoId, "EDIT", expectedRevision, temp, newId, null, state = "V2_STAGING")
        try {
            journal = db.withTransaction {
                val photo = requireActiveUnleased(photoId, expectedRevision)
                val epoch = dao.acquireVaultLease(photo, "EDIT", journalId)
                JournalRow(journalId, photoId, "EDIT", photo.revision, temp, newId, photo.processedAssetId, state = "V2_STAGING", leaseEpoch = epoch)
                    .also(dao::insertJournal)
            }
            val digest = files.writeAndSync(temp, render) {
                journal = advanceOutsideTransaction(journal, journal.copy(state = "V2_TEMP_OWNED"))
            }
            val metadata = inspector.inspect(files.tempFile(temp))
            require(digest.length > 0 && metadata.mime.startsWith("image/"))
            journal = advance(journal, journal.copy(sha256 = digest.sha256, length = digest.length, state = "V2_STAGED_FSYNCED"))
            journal = advance(journal, journal.copy(state = "V2_PUBLISH_INTENT"))
            files.publishNoReplace(temp, newId, digest) {
                journal = advanceOutsideTransaction(journal, journal.copy(state = "V2_NEW_OWNED"))
            }
            journal = advance(journal, journal.copy(state = "V2_PUBLISHED"))
            try {
                db.withTransaction {
                    checkJournal(journal)
                    check(journal.state == "V2_PUBLISHED") { "incomplete processed asset" }
                    val photo = requireNotNull(dao.photo(photoId))
                    dao.insertAsset(assetRow(newId, photoId, "PROCESSED", metadata, digest))
                    check(dao.updatePhoto(photo.copy(processedAssetId = newId, revision = photo.revision + 1)) == 1)
                    dao.updateJournal(journal.copy(state = "V2_DB_COMMITTED"))
                }
                onDurablePhase("V2_DB_COMMITTED")
            } catch (e: Exception) {
                val committed = db.withTransaction { phase(dao.journal(journalId)).committed && dao.photo(photoId)?.processedAssetId == newId }
                if (!committed) throw e
            }
            // Cleanup is a later transaction. Failure never rolls back or deletes the new current asset.
            try { finishCommitted(journal.copy(state = "V2_DB_COMMITTED")) } catch (e: java.io.IOException) {
                db.withTransaction { dao.releaseLease(photoId, journalId, journal.leaseEpoch) }
            }
            db.withTransaction { rowMappers.toPhoto(requireNotNull(dao.photo(photoId))) }
        } catch (error: Exception) {
            settleFailure(journal, error)
            throw error
        }
    }

    suspend fun undoProcessed(photoId: String, expectedRevision: Long): VaultResult<Photo> = vaultIo {
        val journalId = id()
        var journal = JournalRow(journalId, photoId, "UNDO", expectedRevision, null, null, null)
        try {
            journal = db.withTransaction {
                val photo = requireActiveUnleased(photoId, expectedRevision)
                val epoch = dao.acquireVaultLease(photo, "EDIT", journalId)
                val row = JournalRow(journalId, photoId, "UNDO", photo.revision, null, null, photo.processedAssetId,
                    state = "DB_COMMITTED", leaseEpoch = epoch)
                dao.insertJournal(row)
                dao.updatePhoto(requireNotNull(dao.photo(photoId)).copy(processedAssetId = null, revision = photo.revision + 1))
                row
            }
            try { finishCommitted(journal) } catch (e: java.io.IOException) {
                db.withTransaction { dao.releaseLease(photoId, journalId, journal.leaseEpoch) }
            }
            db.withTransaction { rowMappers.toPhoto(requireNotNull(dao.photo(photoId))) }
        } catch (error: Exception) {
            settleFailure(journal, error)
            throw error
        }
    }

    /**
     * 2026-11-04 回填（导入时刻即拍摄时刻）：此前以 NeedsUserTime 入库的旧照片
     * ——ACTIVE、captureWall 为空（无拍摄时间）且尚未分配名字——以 importedAt（截断到整秒，
     * [resolvedCaptureTime] 同语义）+ 回填当时的系统时区按 IMPORT_TIME 回填拍摄时间并随即分配
     * 名字（[allocateName]，同秒高水位 +1，幂等）。
     *
     * 时区口径：取**回填当时**的系统时区——导入后更换系统时区再启动，
     * 回填结果可能与此前的展示/命名不同，这是接受的口径，特此注明。
     *
     * 跳过项：有在途 journal 的照片（交给恢复流程）；有 lease 的照片（可能正被上传/删源等
     * 操作持有，本轮不回填，留待下次启动）。逐行独立事务：单行失败只回滚该行并继续，
     * 不再让整批每次启动都回滚重来。重复启动天然幂等：已回填（captureWall 非空）或已定名的
     * 照片自动不在候选集内。尽力而为：失败只留警告日志（留待下次启动），CancellationException
     * 原样上抛。
     */
    suspend fun backfillImportTimeOnStartup() {
        withContext(Dispatchers.IO) {
            try {
                val openJournal = db.withTransaction { dao.openJournalPhotoIds().toSet() }
                val candidates = db.withTransaction {
                    dao.photos()
                        .filter { it.libraryState == "ACTIVE" && it.captureWall == null && it.id !in openJournal }
                        .sortedBy { it.importedAt }
                }
                candidates.forEach { row ->
                    // 逐行事务：单行失败隔离，不影响其余行，也不会让整批在下次启动时重复回滚。
                    try {
                        db.withTransaction {
                            // 防御：理论上有名必有 captureWall，双保险跳过已定名行；lease 出现则本轮跳过。
                            if (dao.name(row.id) != null || dao.lease(row.id) != null) return@withTransaction
                            val importedAt = Instant.ofEpochMilli(row.importedAt)
                            val time = CaptureTimeParser.confirm(
                                FallbackCandidate.EpochInstant(TimeSource.IMPORT_TIME, importedAt.truncatedTo(ChronoUnit.SECONDS)),
                                java.time.ZoneId.systemDefault().rules.getOffset(importedAt))
                            dao.updatePhoto(withTime(row, time).copy(revision = row.revision + 1))
                            allocateName(row.id, time)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        android.util.Log.w("backfillImportTimeCaptureTime", "Photo backfill failed (${e.javaClass.simpleName})")
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                android.util.Log.w("backfillImportTimeCaptureTime", e.javaClass.simpleName)
            }
        }
    }

    /** Explicit startup recovery fences old edit writers; it NEVER releases a SOURCE_DELETE_UI request or upload. */
    suspend fun recoverPrivateOperations(): VaultResult<Unit> {
        var pending = false
        val result: VaultResult<Unit> = vaultIo {
            val journals = db.withTransaction { dao.openJournals() }
            journals.forEach { snapshot ->
                val claimed = db.withTransaction {
                    val journal = dao.journal(snapshot.id) ?: return@withTransaction null
                    if (journal.state in listOf("DONE", "ABORTED")) return@withTransaction null
                    val photo = dao.photo(journal.photoId)
                    val lease = dao.lease(journal.photoId)
                    if (lease != null && !ownsEditLease(journal, lease)) { pending = true; return@withTransaction null }
                    // Persist fencing BEFORE filesystem cleanup, even when no ownership can be proved (including IMPORT).
                    if (photo != null && ownsEditLease(journal, lease)) {
                        dao.releaseLease(photo.id, journal.id, journal.leaseEpoch)
                        dao.updatePhoto(photo.copy(leaseEpoch = Math.addExact(photo.leaseEpoch, 1)))
                    }
                    retainForReconciliation(journal)
                }
                if (claimed != null) db.withTransaction {
                    val journal = dao.journal(claimed.id) ?: return@withTransaction
                    if (journal.state in listOf("DONE", "ABORTED")) return@withTransaction
                    // A different writer may have acquired a new lease after fencing committed. Do not touch its assets.
                    if (journal != claimed || dao.lease(journal.photoId) != null) { pending = true; return@withTransaction }
                    val cleaned = if (isCommitted(journal, dao.photo(journal.photoId))) cleanCommitted(journal) else discardUnreferenced(journal)
                    if (!cleaned) pending = true
                }
            }
        }
        return if (result is VaultResult.Success && pending)
            VaultResult.NeedsValidation("private journal retains unknown ownership or protected cleanup; manual reconciliation required") else result
    }

    // 2026-11-04：缺 EXIF 拍摄时间改以导入时刻兜底（见 resolvedCaptureTime），补录链路
    // （confirmCaptureTime / timeCandidates / TimeEntrySheet 的一键填充）随之移除；photo_time_candidate
    // 表与编解码保留仅作旧库数据兼容，不再有写入方。

    /**
     * Read-only visibility for the Settings cleanup section: ids of archived photos the NEXT cleanup pass would
     * claim — same criteria as [cleanupExpired] (ARCHIVED, receipt persisted, uploadedAt known, not leased,
     * no open journal) without any state change. Suspect-clock gating is not applied here: this
     * is a preview; the claim CAS re-verifies everything. Cleanup also removes private ORIGINAL bytes.
     */
    suspend fun pendingCleanupPhotoIds(now: Instant): List<String> = withContext(Dispatchers.IO) {
        db.withTransaction {
            val openJournal = dao.openJournalPhotoIds().toSet()
            dao.archivedPhotos().mapNotNull { row ->
                val entry = ArchivedEntry(
                    photoId = row.id,
                    state = LibraryState.ARCHIVED,
                    receiptPersisted = dao.receiptsForPhoto(row.id).isNotEmpty() && !hasOnlyLegacyFakeReceipts(dao, row.id),
                    retentionFrom = row.uploadedAt?.let(Instant::ofEpochMilli),
                    leased = dao.lease(row.id) != null,
                )
                if (row.id !in openJournal && retentionVerdict(entry, now, null) is RetentionVerdict.Expired) row.id else null
            }
        }
    }

    /**
     * S1 conservative cleanup pass (amended invariant 5): ARCHIVED rows whose receipt
     * upload time is PERSISTED (`uploadedAt` non-null) are immediately cleanable — no waiting period — and are
     * flipped to DELETE_QUEUED via a revision CAS.
     * After claiming, the DELETE_QUEUED-driven [sweepDeleteQueued] second pass runs the conservative physical
     * steps (THUMBNAIL/CACHE/PROCESSED/ORIGINAL/DB_ROWS). Never touches a row with
     * an open journal, a lease (upload/source-delete/edit/cleanup/restore), an unknown upload time, or a
     * suspect clock. Pure candidate judgement is delegated to [cleanupVerdicts]; every condition is
     * re-verified inside the per-photo claim transaction regardless.
     */
    suspend fun cleanupExpired(now: Instant, clockSuspect: String?): VaultResult<CleanupReport> = vaultIo {
        // Old Lab uploads never left the device. Restore only rows proven to have exclusively fake receipts.
        db.withTransaction {
            for (row in dao.photos()) {
                if (row.libraryState in setOf("ACTIVE", "ARCHIVED") && (row.libraryState == "ARCHIVED" || row.deletedAt != null) &&
                    hasOnlyLegacyFakeReceipts(dao, row.id) && dao.lease(row.id) == null &&
                    dao.imported(row.id)?.requestInFlight == false && row.id !in dao.openJournalPhotoIds() && !hasUnresolvedUploads(row.id)) {
                    dao.updatePhoto(row.copy(libraryState = "ACTIVE", deletedAt = null, archivedAt = null, revision = row.revision + 1))
                }
            }
        }
        val candidates = db.withTransaction {
            val openJournal = dao.openJournalPhotoIds().toSet()
            dao.archivedPhotos().map { row ->
                ArchivedEntry(
                    photoId = row.id,
                    state = LibraryState.ARCHIVED,
                    receiptPersisted = dao.receiptsForPhoto(row.id).isNotEmpty() && !hasOnlyLegacyFakeReceipts(dao, row.id),
                    retentionFrom = row.uploadedAt?.let(Instant::ofEpochMilli),
                    leased = dao.lease(row.id) != null,
                )
            } to openJournal
        }
        val verdicts = cleanupVerdicts(candidates.first, now, clockSuspect)
        var claimed = 0; var kept = 0; var skipped = 0
        val reasons = mutableListOf<String>()
        for ((photoId, verdict) in verdicts) {
            when (verdict) {
                is RetentionVerdict.SkipClockSuspect -> { skipped++; if (reasons.size < 8) reasons.add("$photoId:clock") }
                is RetentionVerdict.Keep -> { kept++; if (reasons.size < 8) reasons.add("$photoId:${verdict.why}") }
                is RetentionVerdict.Expired -> {
                    // Full re-verification under the claim transaction: only the CAS below actually claims.
                    val won = db.withTransaction {
                        val row = dao.photo(photoId) ?: return@withTransaction false
                        val from = row.uploadedAt ?: return@withTransaction false
                        row.libraryState == "ARCHIVED" &&   // logically-deleted (uploaded) rows stay eligible: verified-upload fallback
                            dao.lease(photoId) == null && dao.imported(photoId)?.requestInFlight == false &&
                            photoId !in dao.openJournalPhotoIds() && dao.receiptsForPhoto(photoId).isNotEmpty() && !hasOnlyLegacyFakeReceipts(dao, photoId) &&
                            !hasUnresolvedUploads(photoId) && !now.isBefore(Instant.ofEpochMilli(from)) &&
                            dao.claimCleanup(photoId, row.revision, from) == 1
                    }
                    if (won) claimed++ else { kept++; if (reasons.size < 8) reasons.add("$photoId:claim-race") }
                }
            }
        }
        // Legacy logical deletions are user-confirmed, but never override an in-flight request,
        // open journal, lease, or any unresolved upload (including unknown commit time).
        db.withTransaction {
            for (row in dao.legacyDeletedPhotos()) {
                if (dao.lease(row.id) == null && dao.imported(row.id)?.requestInFlight == false &&
                    row.id !in dao.openJournalPhotoIds() && !hasUnresolvedUploads(row.id) && !hasOnlyLegacyFakeReceipts(dao, row.id)) {
                    dao.updatePhoto(row.copy(libraryState = "DELETE_QUEUED", revision = row.revision + 1))
                }
            }
        }
        val report = CleanupReport(considered = candidates.first.size, claimed = claimed, kept = kept, skipped = skipped, reasons = reasons)
        // The startup pass also runs the DELETE_QUEUED-driven second sweep.
        when (val swept = sweepDeleteQueued()) {
            is VaultResult.Success -> report.copy(reasons = report.reasons +
                listOf("sweep:cleaned ${swept.value.cleaned}/${swept.value.considered}") + swept.value.reasons)
            else -> report.copy(reasons = report.reasons + listOf("sweep:failed"))
        }
    }

    private fun hasUnresolvedUploads(photoId: String): Boolean = dao.uploadsOfPhoto(photoId).any {
        it.state !in setOf("SUCCEEDED", "SKIPPED") || it.phase == "RENAME_ISSUED"
    }

    /** One photo's outcome in [sweepDeleteQueued]: counts only, never paths or identities. */

    /**
     * C1b conservative physical cleanup (invariant 5; production plan §C1b): the second, DELETE_QUEUED-driven
     * pass. Per photo one claim transaction re-verifies (still DELETE_QUEUED, no foreign lease, no source-delete
     * request in flight, no open journal), takes the CLEANUP lease and records [conservativePhysicalSteps] as
     * pending steps. File IO runs OUTSIDE the transactions; every step is
     * idempotent (a missing file is success) and re-verifies DELETE_QUEUED before mutating, so a row that went
     * back to ACTIVE is never touched. DELETE_QUEUED is created either by explicit user deletion or by
     * a verified upload with known success time. [CleanupStep.ORIGINAL] removes private original bytes;
     * the asset row is subsequently deleted with the photo at DB_ROWS.
     * Failures record lastError on the
     * first pending step and the row stays DELETE_QUEUED for the next sweep; the CLEANUP lease is retained while
     * steps are pending (single-writer protection; photo_delete_protected only exempts holder='CLEANUP').
     */
    suspend fun sweepDeleteQueued(onlyPhotoId: String?): VaultResult<VaultRepository.CleanupSweepReport> = cleanupMutex.withLock {
        vaultIo {
            val rows = db.withTransaction { dao.deleteQueuedPhotos().filter { onlyPhotoId == null || it.id == onlyPhotoId } }
            var cleaned = 0
            val reasons = mutableListOf<String>()
            for (row in rows) {
                val photoId = row.id
                try {
                    val claimed = db.withTransaction {
                        val photo = dao.photo(photoId) ?: return@withTransaction false // already fully removed
                        check(photo.libraryState == "DELETE_QUEUED") { "no longer queued for cleanup" }
                        val imported = requireNotNull(dao.imported(photoId))
                        check(!imported.requestInFlight) { "source-delete request in flight" } // invariant 7 protection
                        check(photoId !in dao.openJournalPhotoIds()) { "open journal" }
                        check(!hasUnresolvedUploads(photoId)) { "unresolved upload" }
                        val lease = dao.lease(photoId)
                        if (lease == null) dao.acquireVaultLease(photo, "CLEANUP", "cleanup")
                        else check(lease.holder == "CLEANUP") { "leased by ${lease.holder}" } // resume our own claim
                        conservativePhysicalSteps().forEach { dao.insertCleanupRow(CleanupRow(photoId, it.name)) }
                        true
                    }
                    if (claimed) { sweepSteps(photoId); cleaned++ }
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Exception) {
                    if (reasons.size < 8) reasons.add("$photoId:${e.javaClass.simpleName}")
                    // Best-effort failure note; the row and its pending steps survive for the next sweep.
                    try { db.withTransaction {
                        dao.cleanupRows(photoId).firstOrNull { !it.done }?.let { dao.updateCleanupRow(it.copy(lastError = e.javaClass.simpleName)) }
                    } } catch (_: Exception) { }
                }
            }
            db.withTransaction { dao.deleteEmptyJobs() }
            VaultRepository.CleanupSweepReport(considered = rows.size, cleaned = cleaned, retained = rows.size - cleaned, reasons = reasons)
        }
    }

    private suspend fun sweepDeleteQueued(): VaultResult<VaultRepository.CleanupSweepReport> = sweepDeleteQueued(null)

    /** Fixed [CleanupStep] order; each step's own transaction re-verifies before mutating DB rows. */
    private suspend fun sweepSteps(photoId: String) {
        for (step in conservativePhysicalSteps()) {
            when (step) {
                CleanupStep.THUMBNAIL -> clearThumbnailCache()
                CleanupStep.CACHE -> db.withTransaction { dao.uploadsOfPhoto(photoId) }
                    .mapNotNull { it.stagedName }.forEach(files::deleteUploadStage)
                CleanupStep.PROCESSED -> clearProcessedUnderCleanup(photoId)
                // 成功即清除：删除私有原片字节（文件先删，资产 DB 行随 DB_ROWS 的照片级联删除）。
                CleanupStep.ORIGINAL -> deleteOriginalUnderCleanup(photoId)
                CleanupStep.DB_ROWS -> deleteRowsUnderCleanup(photoId)
            }
            db.withTransaction {
                dao.cleanupRows(photoId).firstOrNull { it.step == step.name }
                    ?.let { dao.updateCleanupRow(it.copy(done = true, lastError = null)) }
            }
        }
    }

    /** Bounded shared cache: clearing all entries is safe; a missing directory is success. */
    private fun clearThumbnailCache() {
        val dir = thumbnailsDir ?: return
        val entries = dir.listFiles() ?: return
        for (file in entries) if (file.isFile) check(file.delete()) { "thumbnail cache cleanup failed" }
    }

    private suspend fun clearProcessedUnderCleanup(photoId: String) {
        val assetIds = db.withTransaction {
            val photo = requireNotNull(dao.photo(photoId)) { "photo already removed" }
            check(photo.libraryState == "DELETE_QUEUED") { "no longer queued for cleanup" }
            check(dao.lease(photoId)?.holder == "CLEANUP") { "cleanup lease lost" }
            photo.processedAssetId?.let { pointer ->
                check(dao.clearProcessedPointer(photoId, pointer, photo.revision) == 1) { "processed pointer CAS failed" }
            }
            // Keep the asset rows as durable work records until their files are actually removed.
            dao.processedAssets(photoId).map { it.id }
        }
        for (assetId in assetIds) {
            files.deleteIfExists(assetId)
            db.withTransaction { dao.deleteAssetRow(assetId) }
        }
    }

    /**
     * 成功即清除：删除 DELETE_QUEUED 照片的私有原片字节。只删文件，不动 DB 指针/资产行
     * （originalAssetId 触发器 immutable，asset_delete_protected 拒绝仍被引用的资产行删除）；资产行
     * 随后的 [deleteRowsUnderCleanup] 照片行删除级联清除。先校验状态+CLEANUP lease 再动文件，
     * 崩溃重入安全（缺文件即成功）。processed 副本由 [clearProcessedUnderCleanup] 负责。
     */
    private suspend fun deleteOriginalUnderCleanup(photoId: String) {
        val assetId = db.withTransaction {
            val photo = requireNotNull(dao.photo(photoId)) { "photo already removed" }
            check(photo.libraryState == "DELETE_QUEUED") { "no longer queued for cleanup" }
            check(dao.lease(photoId)?.holder == "CLEANUP") { "cleanup lease lost" }
            photo.originalAssetId
        }
        files.deleteIfExists(assetId)
    }

    /** FK order: upload_item (cascades receipts) → photo (cascades asset/import/name/lease) → journal rows. */
    private suspend fun deleteRowsUnderCleanup(photoId: String) {
        db.withTransaction {
            val photo = dao.photo(photoId) ?: return@withTransaction // already removed (idempotent)
            check(photo.libraryState == "DELETE_QUEUED") { "no longer queued for cleanup" }
            check(dao.lease(photoId)?.holder == "CLEANUP") { "cleanup lease lost" }
            dao.deleteUploadsOfPhoto(photoId)
            check(dao.deletePhotoRow(photoId) == 1) { "photo delete blocked" }
            dao.deleteCleanupRows(photoId)
        }
    }

    /** User-confirmed permanent removal. A durable DELETE_QUEUED claim precedes all file IO. */
    suspend fun hardDeletePhoto(photoId: String, expectedRevision: Long): VaultResult<Photo> = withContext(Dispatchers.IO) {
        try {
            val snapshot = db.withTransaction {
                val photo = dao.photo(photoId) ?: return@withTransaction VaultResult.Rejected("照片不存在")
                if (photo.revision != expectedRevision || photo.libraryState !in listOf("ACTIVE", "ARCHIVED"))
                    return@withTransaction VaultResult.Rejected("照片状态已变化，请刷新后重试")
                val lease = dao.lease(photoId)
                if (lease != null || dao.imported(photoId)?.requestInFlight == true || photoId in dao.openJournalPhotoIds())
                    return@withTransaction VaultResult.Rejected(if (lease?.holder == "UPLOAD") "照片正在处理中，请先撤回到图库" else "照片正在处理中，暂时不能删除")
                if (dao.uploadsOfPhoto(photoId).any { it.state !in setOf("SUCCEEDED", "SKIPPED") || it.phase == "RENAME_ISSUED" })
                    return@withTransaction VaultResult.Rejected("照片仍有未完成的上传任务，暂时不能删除")
                val before = rowMappers.toPhoto(photo)
                check(dao.updatePhoto(photo.copy(libraryState = "DELETE_QUEUED", deletedAt = photo.deletedAt ?: System.currentTimeMillis(), revision = photo.revision + 1)) == 1)
                VaultResult.Success(before)
            }
            if (snapshot !is VaultResult.Success) return@withContext snapshot
            val swept = sweepDeleteQueued(photoId)
            if ((swept is VaultResult.Success && swept.value.cleaned == 1) || db.withTransaction { dao.photo(photoId) == null }) snapshot
            else VaultResult.Failure("CLEANUP_PENDING")
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { classifyVaultFailure(e) }
    }

    private fun phase(journal: JournalRow?): JournalState =
        JournalState.entries.firstOrNull { it.name == journal?.state?.removePrefix("RECONCILE:") } ?: JournalState.STAGING
    /** Keep the original ownership evidence, but make every stale exact-row phase CAS fail durably. */
    private fun retainForReconciliation(journal: JournalRow): JournalRow {
        check(dao.journal(journal.id) == journal) { "recovery journal changed" }
        val fenced = if (journal.state.startsWith("RECONCILE:")) journal else journal.copy(state = "RECONCILE:${journal.state}")
        if (fenced != journal) dao.updateJournal(fenced)
        return fenced
    }
    private fun checkJournal(expected: JournalRow) {
        check(!expected.state.startsWith("RECONCILE:")) { "journal reserved for reconciliation" }
        check(dao.journal(expected.id) == expected) { "journal phase/identity changed" }
        if (expected.intent == "EDIT") {
            checkFenced(expected)
            val photo = requireNotNull(dao.photo(expected.photoId))
            check(photo.revision == expected.baseRevision && photo.processedAssetId == expected.oldAssetId && photo.libraryState == "ACTIVE") { "edit revision changed" }
        } else if (expected.intent == "IMPORT") check(dao.photo(expected.photoId) == null) { "import identity already committed" }
    }
    private fun advanceInTransaction(expected: JournalRow, next: JournalRow) {
        checkJournal(expected)
        check(next.copy(state = expected.state, sha256 = expected.sha256, length = expected.length) == expected) { "journal allocation is immutable" }
        val prior = when (next.state) {
            "V2_TEMP_OWNED" -> "V2_STAGING"
            "V2_STAGED_FSYNCED" -> "V2_TEMP_OWNED"
            "V2_PUBLISH_INTENT" -> "V2_STAGED_FSYNCED"
            "V2_NEW_OWNED" -> "V2_PUBLISH_INTENT"
            "V2_PUBLISHED" -> "V2_NEW_OWNED"
            else -> error("invalid journal transition")
        }
        check(expected.state == prior) { "invalid prior journal phase" }
        if (next.state == "V2_TEMP_OWNED") check(dao.tempReferences(requireNotNull(next.tempName), next.id) == 0) { "temporary path protected" }
        if (next.state == "V2_NEW_OWNED") {
            val id = requireNotNull(next.newAssetId)
            check(dao.asset(id) == null && dao.pointerReferences(id) == 0 && dao.journalReferences(id, next.id) == 0) { "asset path protected" }
        }
        dao.updateJournal(next)
    }
    private suspend fun advance(expected: JournalRow, next: JournalRow): JournalRow {
        db.withTransaction { advanceInTransaction(expected, next) }
        onDurablePhase(next.state)
        return next
    }
    /** Called by a file creation callback on blocking IO only, AFTER every outer withTransaction returned. */
    private fun advanceOutsideTransaction(expected: JournalRow, next: JournalRow): JournalRow {
        check(!db.inTransaction()) { "file creation callback inside transaction" }
        db.runInTransaction { advanceInTransaction(expected, next) }
        onDurablePhase(next.state)
        return next
    }
    /** Only this operation's allocated paths are considered; uncertain DB outcome leaves protection in place. */
    private suspend fun settleFailure(journal: JournalRow, originalError: Exception) = withContext(NonCancellable) {
        try {
            db.withTransaction {
                val snapshot = dao.journal(journal.id) ?: return@withTransaction
                if (snapshot.state in listOf("DONE", "ABORTED")) return@withTransaction
                val durable = retainForReconciliation(snapshot)
                val photo = dao.photo(durable.photoId)
                val ownsLease = ownsEditLease(durable, dao.lease(durable.photoId))
                try {
                    if (isCommitted(durable, photo)) cleanCommitted(durable) else discardUnreferenced(durable)
                } catch (cleanupError: java.io.IOException) {
                    originalError.addSuppressed(cleanupError) // Journal remains open; never report cleanup completed.
                }
                // DB re-read proved the outcome. Unknown filesystem ownership does not permanently hold this EDIT lease.
                if (ownsLease) dao.releaseLease(durable.photoId, durable.id, durable.leaseEpoch)
            }
        } catch (recoveryError: Exception) {
            // Do not guess rollback when even the re-read failed. Journal + lease remain for explicit startup recovery.
            originalError.addSuppressed(recoveryError)
        }
    }
    private fun checkFenced(journal: JournalRow) {
        val lease = requireNotNull(dao.lease(journal.photoId))
        check(lease.holder == "EDIT" && lease.holderRef == journal.id && lease.epoch == journal.leaseEpoch) { "edit writer fenced" }
    }

    private fun requireActiveUnleased(photoId: String, revision: Long): PhotoRow = requireNotNull(dao.photo(photoId)).also {
        check(it.revision == revision && it.libraryState == "ACTIVE" && dao.lease(photoId) == null) { "stale revision, inactive or leased" }
    }
    private fun ownsEditLease(journal: JournalRow, lease: LeaseRow?): Boolean =
        journal.intent in listOf("EDIT", "UNDO") && lease?.holder == "EDIT" && lease.holderRef == journal.id && lease.epoch == journal.leaseEpoch
    private fun isCommitted(journal: JournalRow, photo: PhotoRow?): Boolean = phase(journal).committed ||
        (journal.newAssetId != null && (photo?.processedAssetId == journal.newAssetId || photo?.originalAssetId == journal.newAssetId))
    private suspend fun finishCommitted(journal: JournalRow) = db.withTransaction {
        val durable = requireNotNull(dao.journal(journal.id))
        check(durable.copy(state = journal.state) == journal && isCommitted(durable, dao.photo(journal.photoId))) { "commit identity uncertain" }
        if (durable.state != "DONE") cleanCommitted(durable)
        if (ownsEditLease(durable, dao.lease(durable.photoId))) dao.releaseLease(durable.photoId, durable.id, durable.leaseEpoch)
    }
    private fun cleanCommitted(journal: JournalRow): Boolean {
        val oldCleaned = cleanOld(journal)
        val tempCleaned = cleanOwnedTemp(journal)
        if (oldCleaned && tempCleaned) dao.updateJournal(journal.copy(state = "DONE"))
        return oldCleaned && tempCleaned
    }
    private fun cleanOwnedTemp(journal: JournalRow): Boolean {
        val temp = journal.tempName ?: return true
        if (!phase(journal).ownsTemp || dao.tempReferences(temp, journal.id) != 0) return false
        files.deleteIfExists(temp)
        return true
    }
    private fun cleanOld(journal: JournalRow): Boolean {
        val old = journal.oldAssetId ?: return true
        val asset = dao.asset(old) ?: return true
        // Transaction is the cleanup claim: other writers cannot insert references during this unlink.
        if (asset.kind != "PROCESSED" || dao.pointerReferences(old) != 0 || dao.journalReferences(old, journal.id) != 0) return false
        val lease = dao.lease(asset.photoId)
        if (lease != null && (lease.holder != "EDIT" || lease.holderRef != journal.id || lease.epoch != journal.leaseEpoch)) return false
        files.deleteIfExists(old); dao.deleteAssetRow(old)
        return true
    }
    private fun discardUnreferenced(journal: JournalRow): Boolean {
        val state = phase(journal)
        if (isCommitted(journal, dao.photo(journal.photoId))) return false
        val tempCleaned = cleanOwnedTemp(journal)
        var newCleaned = state.newNeverAttempted || journal.newAssetId == null
        if (state.ownsNew) journal.newAssetId?.let { newId ->
            if (dao.pointerReferences(newId) != 0 || dao.journalReferences(newId, journal.id) != 0) return false
            val row = dao.asset(newId)
            if (row != null && (row.kind != "PROCESSED" || row.photoId != journal.photoId)) return false
            files.deleteIfExists(newId); if (row != null) dao.deleteAssetRow(newId)
            newCleaned = true
        }
        // STAGING/INTENT/legacy paths may predate this attempt. Their files and journal survive, even for equal hashes.
        if (tempCleaned && newCleaned) dao.updateJournal(journal.copy(state = "ABORTED"))
        return tempCleaned && newCleaned
    }

    private fun allocateName(photoId: String, time: CaptureTime) {
        if (dao.name(photoId) != null) return
        dao.initializeNamespace(NamespaceRow()); val bucket = CaptureTimeParser.nameStem(time)
        dao.incrementHighWater(bucket); val seq = dao.highWater(bucket)
        dao.insertName(NameRow(photoId, bucket, seq, "$bucket-$seq.jpg"))
    }

    private fun id() = UUID.randomUUID().toString()
}
