// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.storage

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import cn.vectory.shutterdown.core.*
import cn.vectory.shutterdown.core.Target
import java.io.OutputStream
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/** Per-item outcome of a batch import: successes take over; failures import nothing. */
sealed interface BatchImportOutcome {
    val sourceIdentity: String
    val originalName: String
    /** A new photo, or an existing photo reused because the same source/bytes were already imported. */
    data class Imported(override val sourceIdentity: String, override val originalName: String, val photo: Photo) : BatchImportOutcome
    /** Typed per-item failure carrying the same classification as importCopy/importBatch results. */
    data class Failed(override val sourceIdentity: String, override val originalName: String,
                      val result: VaultResult<Nothing>,
                      /** Expandable debug detail (user): which import phase failed and the raw exception identity.
                       *  Local file names are fine; never credentials or provider URIs beyond sourceIdentity itself. */
                      val stage: String = "校验", val declaredMime: String? = null,
                      val exceptionClass: String = "", val exceptionMessage: String? = null) : BatchImportOutcome {
        /** Redacted diagnostic code derived from [result], mirroring VaultResult.Failure: never credentials, URI or a full host/path. */
        val code: String = when (result) {
            is VaultResult.Unsupported -> result.reason
            is VaultResult.NeedsValidation -> result.reason
            is VaultResult.Rejected -> result.reason
            is VaultResult.Failure -> result.code
            is VaultResult.Success<*> -> error("unreachable")
        }
    }
}

data class SyncTargetsResult(val updated: List<String>, val skipped: List<Skipped>) {
    data class Skipped(val targetId: String, val reason: String)
}

/** The frozen revision's effective asset plus the capture time its upload JPEG must carry (2026-12-13). */
data class UploadRenderInput(val asset: Asset, val captureTime: CaptureTime?)

/** Durable private vault. This is an M0 foundation, not a device/provider/NAS validation claim. */
class VaultRepository internal constructor(
    private val db: VaultDatabase,
    private val files: PrivateVaultFiles,
    /** Coil thumbnail disk-cache directory; the THUMBNAIL sweep step clears its files (null = no-op, tests). */
    private val thumbnailsDir: java.io.File? = null,
) : AutoCloseable {
    constructor(context: Context) : this(
        openDatabase(context.applicationContext),
        PrivateVaultFiles(context.applicationContext.filesDir),
        java.io.File(context.applicationContext.cacheDir, "thumbnails"),
    )
    private val secrets = KeystoreSecrets()
    private val dao = db.dao()
    /** Read-only digest access for platform-side delete-request building (S5); never writes files. */
    /** M2 Fake upload: the queue engine's storage seam, sharing this repository's Room instance. */
    val uploadStore: cn.vectory.shutterdown.core.UploadQueueStore get() = uploadStoreBacking
    private val uploadStoreBacking by lazy { UploadQueueStoreRoom(db, files) { photoId ->
        (sweepDeleteQueued(photoId) as? VaultResult.Success)?.value?.let { it.cleaned > 0 } ?: false
    } }
    /** Test-only post-commit fault seam: it can throw after real durability, never skip/replace a DB operation. */
    internal var afterDurablePhase: ((String) -> Unit)? = null
    private companion object {
        // A persisted CLEANUP lease can be recovered after process death, but must never be shared
        // by two live sweeps in this process (startup versus immediate/user cleanup).
        val cleanupMutex = Mutex()
        fun openDatabase(app: Context): VaultDatabase = Room.databaseBuilder(app, VaultDatabase::class.java, "shutter-down-v1.db")
            .addMigrations(*VaultDatabase.ALL_MIGRATIONS.toTypedArray())
            .addCallback(VaultDatabase.constraints).build()
    }

    private val rowMappers = VaultRowMappers(dao, files)
    private val configAndSourceDelete = VaultConfigAndSourceDeleteStore(db, dao, files, secrets)
    private val importAndCleanup = VaultImportAndCleanupStore(db, dao, files, thumbnailsDir, cleanupMutex, rowMappers) {
        afterDurablePhase?.invoke(it)
    }

    /** photo_lease is tracked so badge/disable state (activeLease) re-emits when a lease is taken or released. */
    val photos: Flow<List<Photo>> = db.invalidationTracker.createFlow("photo", "asset", "photo_upload_name", "import_item", "photo_lease", "upload_item")
        .map { db.withTransaction { dao.photos().map(rowMappers::toPhoto) } }.flowOn(Dispatchers.IO)
    /** Reads the effective asset for the upload item's frozen revision in one transaction.
     *  Fail-closed on non-ACTIVE/deleted photos too. */
    suspend fun uploadRenderInput(photoId: String, expectedRevision: Long): UploadRenderInput? = db.withTransaction {
        val photo = dao.photo(photoId)?.takeIf {
            it.revision == expectedRevision && it.libraryState == "ACTIVE" && it.deletedAt == null
        } ?: return@withTransaction null
        val asset = dao.asset(photo.processedAssetId ?: photo.originalAssetId)?.let(rowMappers::toAsset)
            ?: return@withTransaction null
        UploadRenderInput(asset, rowMappers.captureTime(photo))
    }

    val servers: Flow<List<Server>> = dao.servers().map { rows -> rows.map(::toServer) }
    val targets: Flow<List<Target>> = dao.targets().map { rows -> rows.map(::toTarget) }
    val diagnostics: Flow<List<Diagnostic>> = flowOf(M0Check.entries.map {
        Diagnostic(it, ValidationState.NEEDS_VALIDATION, "M0 platform/device validation has not passed")
    })

    suspend fun importCopy(request: ImportRequest, inspector: PrivateAssetInspector): VaultResult<Photo> =
        importAndCleanup.importCopy(request, inspector)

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
        onChecked: () -> Unit = {},
        onOutcome: (Int, BatchImportOutcome) -> Unit = { _, _ -> },
    ): VaultResult<List<BatchImportOutcome>> =
        importAndCleanup.importBatch(requests, inspector, onChecked, onOutcome)

    /**
     * Records the user's confirmation of the direction for a photo whose inspection could not prove one
     * (asset.orientation == 0). Photo-row CAS only: the immutable original asset row is never rewritten;
     * confirming clears the "方向待确认" state and re-enables upload for this photo. Rotation fixes go
     * through the normal editor (saveProcessed), never through this mark.
     */
    suspend fun confirmOrientation(photoId: String, expectedRevision: Long, orientation: Int = 1): VaultResult<Photo> =
        importAndCleanup.confirmOrientation(photoId, expectedRevision, orientation)

    /** render must preserve the original separately. Unsupported rendering must throw BEFORE successful publication. */
    suspend fun saveProcessed(photoId: String, expectedRevision: Long, render: (OutputStream) -> Unit,
                              inspector: PrivateAssetInspector): VaultResult<Photo> =
        importAndCleanup.saveProcessed(photoId, expectedRevision, render, inspector)

    suspend fun undoProcessed(photoId: String, expectedRevision: Long): VaultResult<Photo> =
        importAndCleanup.undoProcessed(photoId, expectedRevision)

    /** User-confirmed permanent removal. A durable DELETE_QUEUED claim precedes all file IO. */
    suspend fun hardDeletePhoto(photoId: String, expectedRevision: Long): VaultResult<Photo> =
        importAndCleanup.hardDeletePhoto(photoId, expectedRevision)

    suspend fun saveServer(server: Server, password: CharArray? = null): VaultResult<Server> =
        configAndSourceDelete.saveServer(server, password)

    suspend fun saveTarget(target: Target): VaultResult<Target> =
        configAndSourceDelete.saveTarget(target)

    /** Rewrite matching targets in one transaction. Upload jobs retain their creation snapshots.
     *  [blockedTargetIds]：调用方已知处于活跃上传中的目标（上传引擎领取项后到落库 TRANSFERRING 之前，
     *  数据库里还没有可阻断的状态），一律跳过而不改写路径。 */
    suspend fun syncTargetsToBasePath(
        serverId: String,
        oldShare: String,
        oldPath: String,
        newShare: String,
        newPath: String,
        blockedTargetIds: Set<String> = emptySet(),
    ): SyncTargetsResult =
        configAndSourceDelete.syncTargetsToBasePath(serverId, oldShare, oldPath, newShare, newPath, blockedTargetIds)

    /**
     * 在构造系统删源请求前为符合条件的照片取得 lease。逐张跳过的原因随 [SourceDeleteRequest.skipped]
     * 返回，整组跳过时也返回成功。
     */
    suspend fun prepareSourceDelete(photoIds: Set<String>, source: SourcePort): VaultResult<SourceDeleteRequest> =
        configAndSourceDelete.prepareSourceDelete(photoIds, source)

    /**
     * Read-only（两状态库）：仍被未终态上传任务引用（QUEUED/STAGED/TRANSFERRING/
     * CONFLICT_WAITING/RECONCILIATION_REQUIRED/FAILED）的照片 id —— 整理页"已整理待发送"视图
     * 由此判定；其余在库照片归"导入后未整理"。SKIPPED（拆回）与已清除的照片都不在其中。
     */
    suspend fun pendingSendPhotoIds(): Set<String> = withContext(Dispatchers.IO) {
        db.withTransaction { dao.pendingSendPhotoIds().toSet() }
    }

    /** 待上传 tab 按目标分组（2026-11-03）：photoId → 组标题（任务建立时身份解析的目标显示名）。 */
    suspend fun pendingSendTargets(): Map<String, PendingSendTarget> = withContext(Dispatchers.IO) {
        uploadStoreBacking.pendingSendTargets()
    }

    /**
     * S5 backing store for PersistedSourceDeleteAuthorizer: re-reads the frozen evidence under a
     * transaction and returns the items ONLY while the persisted token and every SOURCE_DELETE_UI
     * lease are still durably active. Any drift (released, completed, foreign lease) yields null,
     * so AndroidMediaSource.buildDeleteRequest refuses to build a system request.
     */
    suspend fun frozenSourceDeleteItems(request: SourceDeleteRequest): List<ImportRecord>? =
        configAndSourceDelete.frozenSourceDeleteItems(request)

    /**
     * 结束 [token] 对应的删源准备并释放匹配的 lease。系统请求发出后用默认 [finalState]
     * UNAVAILABLE 记录结果未知。请求未发出时传入 NOT_ELIGIBLE，可重新发起。
     */
    suspend fun abandonSourceDelete(token: String, finalState: String = "UNAVAILABLE"): VaultResult<Unit> =
        configAndSourceDelete.abandonSourceDelete(token, finalState)

    /** 启动时静默收尾残留的删源请求，结果记为未知，释放匹配的 lease。 */
    suspend fun settleInFlightSourceDeletesOnStartup() =
        configAndSourceDelete.settleInFlightSourceDeletesOnStartup()

    /** Backfills capture time and upload names for eligible legacy photos using their import times. */
    suspend fun backfillImportTimeOnStartup() =
        importAndCleanup.backfillImportTimeOnStartup()

    /** G5 degraded-ready support: open (non-DONE/ABORTED) journals that still need manual reconciliation. */
    suspend fun openJournalCount(): Int = withContext(Dispatchers.IO) {
        db.withTransaction { dao.openJournals().size }
    }

    /** M1 Library read-only queries. They never mutate journal/lease semantics. */

    /** Photo ids whose open (in-flight) journal still needs reconciliation; their UI operations stay disabled. */
    suspend fun protectedPhotoIds(): Set<String> = withContext(Dispatchers.IO) {
        db.withTransaction { dao.openJournalPhotoIds().toSet() }
    }

    /** Explicit startup recovery fences old edit writers; it NEVER releases a SOURCE_DELETE_UI request or upload. */
    suspend fun recoverPrivateOperations(): VaultResult<Unit> =
        importAndCleanup.recoverPrivateOperations()

    /**
     * Real upload path entry (2026-11): the queue engine in the app layer
     * (UploadViewModel.queue → SingleWriterUploadQueue with an SMB remote factory) owns transfers against
     * SmbRemoteTarget; the repository only persists jobs/receipts through [uploadStore]. There is no
     * separate repository-side upload call — receipts are written exclusively by the engine's committer.
     */
    suspend fun serverById(serverId: String): Server? =
        configAndSourceDelete.serverById(serverId)

    /** One-shot credential decrypt for a single network operation; the caller must zero the array after use. */
    suspend fun serverPassword(serverId: String): CharArray? =
        configAndSourceDelete.serverPassword(serverId)

    /** 2026-11-03：**绑定冻结任务 configVersion** 的取密。server 行与 secretRef 在同一
     *  事务内读取，行内 configVersion 必须等于 [expectedConfigVersion]，否则抛 [cn.vectory.shutterdown.core.TargetDriftIOException]
     *  ——消除 guard（一次性检查）与每次远端操作取密之间的 TOCTOU：设置保存不受引擎泵互斥保护，
     *  渲染中/两次 SMB 操作间改密码后，下一次操作在解密边界即被拒绝，绝不拿新密码认证旧冻结端点。
     *  服务器或密文缺失仍返回 null（与单参版本一致，交调用方按认证缺失处理）。 */
    suspend fun serverPassword(serverId: String, expectedConfigVersion: Long): CharArray? =
        configAndSourceDelete.serverPassword(serverId, expectedConfigVersion)

    /** Retest mark: stamps the CURRENT configVersion after a fully passing connection test. */
    suspend fun markServerTested(serverId: String) =
        configAndSourceDelete.markServerTested(serverId)

    /**
     * Read-only visibility for the Settings cleanup section: ids of archived photos the NEXT cleanup pass would
     * claim — same criteria as [cleanupExpired] (ARCHIVED, receipt persisted, uploadedAt known, not leased,
     * no open journal) without any state change. Suspect-clock gating is not applied here: this
     * is a preview; the claim CAS re-verifies everything. Cleanup also removes private ORIGINAL bytes.
     */
    suspend fun pendingCleanupPhotoIds(now: Instant = Instant.now()): List<String> =
        importAndCleanup.pendingCleanupPhotoIds(now)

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
    suspend fun cleanupExpired(now: Instant = Instant.now(), clockSuspect: String? = null): VaultResult<CleanupReport> =
        importAndCleanup.cleanupExpired(now, clockSuspect)

    /** One photo's outcome in [sweepDeleteQueued]: counts only, never paths or identities. */
    data class CleanupSweepReport(val considered: Int, val cleaned: Int, val retained: Int, val reasons: List<String>)

    /** Physically cleans DELETE_QUEUED photos and preserves unfinished work for the next sweep. */
    suspend fun sweepDeleteQueued(): VaultResult<CleanupSweepReport> = sweepDeleteQueued(null)

    suspend fun sweepDeleteQueued(onlyPhotoId: String?): VaultResult<CleanupSweepReport> =
        importAndCleanup.sweepDeleteQueued(onlyPhotoId)

    suspend fun deleteServer(serverId: String): VaultResult<Unit> =
        configAndSourceDelete.deleteServer(serverId)

    /** 删除目标并将引用它的未完成任务撤回到未整理。任一引用无法自动撤回时拒绝整次删除。 */
    suspend fun deleteTarget(targetId: String): VaultResult<Unit> =
        configAndSourceDelete.deleteTarget(targetId)

    override fun close() = db.close()
}

internal suspend fun <T> vaultIo(block: suspend () -> T): VaultResult<T> = withContext(Dispatchers.IO) {
    try { VaultResult.Success(block()) }
    catch (e: CancellationException) { throw e }
    catch (e: Exception) { classifyVaultFailure(e) }
}

/** Single classification for both batch per-item outcomes and whole-call results: identical categories. */
internal fun classifyVaultFailure(e: Exception): VaultResult<Nothing> = when (e) {
    is AssetInspectionException -> e.asVaultResult()
    is IllegalArgumentException -> VaultResult.Rejected("invalid input or missing record")
    is IllegalStateException -> VaultResult.Rejected("state changed, protected, or requires current authorization")
    else -> VaultResult.Failure(e.javaClass.simpleName)
}

/** The caller holds a transaction for the lease check, epoch update, and insert. */
internal fun VaultDao.acquireVaultLease(photo: PhotoRow, holder: String, ref: String): Long {
    check(lease(photo.id) == null)
    val epoch = Math.addExact(photo.leaseEpoch, 1)
    updatePhoto(photo.copy(leaseEpoch = epoch))
    insertLease(LeaseRow(photo.id, holder, ref, epoch, Instant.now().toEpochMilli()))
    return epoch
}
