// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.storage

import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.db.SupportSQLiteDatabase
import cn.vectory.shutterdown.core.Target
import cn.vectory.shutterdown.core.TargetPaths
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "photo", indices = [Index(value = ["originalAssetId"], unique = true), Index(value = ["processedAssetId"], unique = true)])
internal data class PhotoRow(
    @PrimaryKey val id: String, val revision: Long = 0, val originalAssetId: String,
    val processedAssetId: String? = null, val originalName: String, val sourceIdentity: String,
    val captureWall: String? = null, val captureSubsec: String? = null, val captureOffset: String? = null,
    val captureSource: String? = null, val captureConfidence: String? = null,
    val libraryState: String = "ACTIVE", val importedAt: Long, val archivedAt: Long? = null,
    val uploadedAt: Long? = null, val leaseEpoch: Long = 0,
    /** G11 logical delete mark. NULL on every legacy row; a mark never implies a physical deletion. */
    val deletedAt: Long? = null,
    /** User-confirmed orientation (1..8) for photos whose inspection could not prove one (asset.orientation == 0).
     *  The asset row itself is immutable, so the confirmation lives on the photo row. NULL = not confirmed. */
    val orientationConfirmed: Int? = null,
)
@Entity(tableName = "asset", foreignKeys = [ForeignKey(entity = PhotoRow::class, parentColumns = ["id"], childColumns = ["photoId"], onDelete = ForeignKey.CASCADE)], indices = [Index("photoId")])
internal data class AssetRow(@PrimaryKey val id: String, val photoId: String, val kind: String,
    val mime: String, val width: Int, val height: Int, val orientation: Int, val sha256: String, val length: Long)
@Entity(tableName = "import_item", foreignKeys = [ForeignKey(entity = PhotoRow::class, parentColumns = ["id"], childColumns = ["photoId"], onDelete = ForeignKey.CASCADE)], indices = [Index(value = ["sourceIdentity", "sha256"], unique = true)])
internal data class ImportRow(@PrimaryKey val photoId: String, val sourceIdentity: String, val evidence: String,
    val sha256: String, val length: Long, val deleteState: String = "NOT_ELIGIBLE", val requestToken: String? = null,
    val requestInFlight: Boolean = false, val requestCreatedAt: Long? = null)
@Entity(tableName = "photo_lease", foreignKeys = [ForeignKey(entity = PhotoRow::class, parentColumns = ["id"], childColumns = ["photoId"], onDelete = ForeignKey.CASCADE)])
internal data class LeaseRow(@PrimaryKey val photoId: String, val holder: String, val holderRef: String,
    val epoch: Long, val acquiredAt: Long, val expiresAt: Long? = null)
@Entity(tableName = "asset_journal", indices = [Index("photoId")])
internal data class JournalRow(@PrimaryKey val id: String, val photoId: String, val intent: String,
    val baseRevision: Long, val tempName: String?, val newAssetId: String?, val oldAssetId: String?,
    val sha256: String? = null, val length: Long? = null, val state: String = "STAGING", val leaseEpoch: Long = 0)
@Entity(tableName = "naming_namespace")
internal data class NamespaceRow(@PrimaryKey val id: Int = 1, val policy: String = "ALWAYS_SUFFIX")
@Entity(tableName = "name_high_water")
internal data class HighWaterRow(@PrimaryKey val bucket: String, val highWater: Long)
@Entity(tableName = "photo_upload_name", foreignKeys = [ForeignKey(entity = PhotoRow::class, parentColumns = ["id"], childColumns = ["photoId"], onDelete = ForeignKey.CASCADE), ForeignKey(entity = HighWaterRow::class, parentColumns = ["bucket"], childColumns = ["bucket"])], indices = [Index(value = ["bucket", "seq"], unique = true), Index(value = ["plannedName"], unique = true)])
internal data class NameRow(@PrimaryKey val photoId: String, val bucket: String, val seq: Long, val plannedName: String)
@Entity(tableName = "server")
internal data class ServerRow(@PrimaryKey val id: String, val displayName: String, val host: String, val port: Int,
    val username: String, val domain: String?, val secretRef: String?, val configVersion: Long,
    /** Stamped by a passing connection test (connTestedVersion = configVersion at test time); null = never passed. */
    val connTestedVersion: Long? = null,
    val baseShare: String? = null,
    val basePath: String? = null)
@Entity(tableName = "target", foreignKeys = [ForeignKey(entity = ServerRow::class, parentColumns = ["id"], childColumns = ["serverId"], onDelete = ForeignKey.RESTRICT)], indices = [Index("serverId")])
internal data class TargetRow(@PrimaryKey val id: String, val serverId: String, val shareName: String, val relativePath: String, val label: String)
@Entity(tableName = "secret")
internal data class SecretRow(@PrimaryKey val id: String, val iv: ByteArray, val ciphertext: ByteArray)
/** M2 immutable job→config reference: targetId is frozen at job creation and never rewritten by a later
 *  target edit, so delete-time protection keys on the identity the job was BUILT against, not the current row. */
@Entity(tableName = "upload_job", indices = [Index("targetId")])
internal data class JobRow(@PrimaryKey val id: String, val targetSnapshot: String, val createdAt: Long,
    /** NULL on legacy (pre-v6) rows: their protection falls back to the frozen snapshot prefix match. */
    val targetId: String? = null)
@Entity(tableName = "upload_item", foreignKeys = [ForeignKey(entity = JobRow::class, parentColumns = ["id"], childColumns = ["jobId"], onDelete = ForeignKey.CASCADE), ForeignKey(entity = PhotoRow::class, parentColumns = ["id"], childColumns = ["photoId"], onDelete = ForeignKey.RESTRICT)], indices = [Index(value = ["jobId", "photoId"], unique = true), Index("photoId")])
internal data class UploadRow(@PrimaryKey val id: String, val jobId: String, val photoId: String, val revision: Long,
    val plannedName: String, val finalName: String, val state: String = "QUEUED", val phase: String = "NONE",
    val stagedName: String? = null, val sha256: String? = null, val length: Long? = null, val crc32: String? = null,
    val partFileId: String? = null, val attempt: Int = 0, val epoch: Long, val crcRenamed: Boolean = false,
    /** M2: FAIL note (classified by core), last-seen conflict identity "fileId|version", replace refusal flag. */
    val note: String? = null, val conflictSeen: String? = null, val replaceUnsupported: Boolean = false,
    /** v7: conflict content fingerprint "sha256|length" taken with [conflictSeen] (guarded-replace decision window). */
    val conflictFingerprint: String? = null,
    val attemptTarget: String? = null,
    @ColumnInfo(defaultValue = "0") val stagePending: Boolean = false,
    @ColumnInfo(defaultValue = "0") val journalVersion: Long = 0,
    @ColumnInfo(defaultValue = "0") val partCreationPending: Boolean = false,
    val unownedParts: String? = null,
)

/** 待上传 tab 分组行（2026-11-03）：未终态上传项 → photoId + 任务建立时冻结的目标快照原文。 */
internal data class PendingSendTargetRow(val photoId: String, val targetSnapshot: String)

@Entity(tableName = "upload_receipt", foreignKeys = [ForeignKey(entity = UploadRow::class, parentColumns = ["id"], childColumns = ["itemId"], onDelete = ForeignKey.CASCADE)], indices = [Index("photoId")])
internal data class ReceiptRow(@PrimaryKey val itemId: String, val photoId: String, val revision: Long, val targetSnapshot: String,
    val outputName: String, val sha256: String, val length: Long, val remoteFileId: String,
    val timeState: String, val uploadedAt: Long?, val leaseEpoch: Long? = null)
@Entity(tableName = "cleanup_journal", primaryKeys = ["photoId", "step"])
internal data class CleanupRow(val photoId: String, val step: String, val done: Boolean = false, val lastError: String? = null)
/** G8: capture-time fallback candidates kept when import needs user time (see [cn.vectory.shutterdown.core.TimeCandidatesCodec]). */
@Entity(tableName = "photo_time_candidate", foreignKeys = [ForeignKey(entity = PhotoRow::class, parentColumns = ["id"], childColumns = ["photoId"], onDelete = ForeignKey.CASCADE)])
internal data class TimeCandidateRow(@PrimaryKey val photoId: String, val payload: String)

/** v9 上传历史展示行（2026-11-04）：一行 = 一个已核实成功（回执 SHA-256+length 已持久化且 uploadedAt 已知）
 *  的上传项。**纯展示表，无外键**：不引用 photo/job/item/回执，不参与命名高水位、lease、journal、CAS；
 *  成功项的 job/item/回执行仍按既有流程被 sweepDeleteQueued 物理清除。targetLabel/jobCreatedAt/jobTotal 在
 *  记录时冻结；不含照片标识。清除历史 = 按 jobId 硬删除本表行。
 *  v10（2026-11-04）：`outcome` = SUCCESS | FAILED。FAILED 行 = 该项进入无未决提交的 FAILED 终态（FAILED+RENAME_ISSUED
 *  属未决，不记）；此时 `uploadedAt` 复用为"发生时间"（失败时刻）。同 itemId 成功覆盖失败，失败不覆盖成功。 */
@Entity(tableName = "upload_history", indices = [Index("jobId")])
internal data class HistoryRow(@PrimaryKey val itemId: String, val jobId: String, val targetLabel: String,
    val jobCreatedAt: Long, val jobTotal: Int, val uploadedAt: Long,
    @ColumnInfo(defaultValue = "'SUCCESS'") val outcome: String = HISTORY_SUCCESS,
    val targetPath: String? = null)

internal const val HISTORY_SUCCESS = "SUCCESS"
internal const val HISTORY_FAILED = "FAILED"

/** 按 jobId 聚合的历史行（见 [VaultDao.historyJobs]）。 */
internal data class HistoryAggRow(val jobId: String, val targetLabel: String, val createdAt: Long, val settledAt: Long,
    val succeeded: Int, val failed: Int, val total: Int, val targetPath: String?)

@Dao
internal interface VaultDao {
    @Query("SELECT * FROM photo ORDER BY importedAt DESC, id") fun photos(): List<PhotoRow>
    @Query("SELECT * FROM photo WHERE id=:id") fun photo(id: String): PhotoRow?
    @Insert fun insertPhoto(row: PhotoRow)
    @Update fun updatePhoto(row: PhotoRow): Int
    @Query("SELECT * FROM asset WHERE id=:id") fun asset(id: String): AssetRow?
    @Query("SELECT * FROM asset WHERE photoId=:photoId AND kind='PROCESSED'") fun processedAssets(photoId: String): List<AssetRow>
    @Insert fun insertAsset(row: AssetRow)
    @Query("SELECT * FROM import_item WHERE photoId=:id") fun imported(id: String): ImportRow?
    @Query("SELECT * FROM import_item WHERE sourceIdentity=:source AND sha256=:hash") fun duplicate(source: String, hash: String): ImportRow?
    @Insert fun insertImport(row: ImportRow)
    @Update fun updateImport(row: ImportRow)
    @Query("SELECT * FROM photo_lease WHERE photoId=:id") fun lease(id: String): LeaseRow?
    @Insert fun insertLease(row: LeaseRow)
    @Query("DELETE FROM photo_lease WHERE photoId=:photo AND holderRef=:ref AND epoch=:epoch") fun releaseLease(photo: String, ref: String, epoch: Long): Int
    @Query("SELECT * FROM asset_journal WHERE id=:id") fun journal(id: String): JournalRow?
    @Insert fun insertJournal(row: JournalRow)
    @Update fun updateJournal(row: JournalRow)
    @Query("SELECT * FROM asset_journal WHERE state NOT IN ('DONE','ABORTED')") fun openJournals(): List<JournalRow>
    @Query("SELECT * FROM photo_upload_name WHERE photoId=:id") fun name(id: String): NameRow?
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun initializeNamespace(row: NamespaceRow)
    @Query("INSERT INTO name_high_water(bucket,highWater) VALUES(:bucket,1) ON CONFLICT(bucket) DO UPDATE SET highWater=highWater+1") fun incrementHighWater(bucket: String)
    @Query("SELECT highWater FROM name_high_water WHERE bucket=:bucket") fun highWater(bucket: String): Long
    @Insert fun insertName(row: NameRow)
    @Query("SELECT * FROM server ORDER BY displayName") fun servers(): Flow<List<ServerRow>>
    @Query("SELECT * FROM server WHERE id=:id") fun server(id: String): ServerRow?
    @Insert fun insertServer(row: ServerRow)
    @Update fun updateServer(row: ServerRow)
    /** Retest mark: stamps the passing connection test with the CURRENT configVersion. */
    @Query("UPDATE server SET connTestedVersion=configVersion WHERE id=:id") fun markServerTested(id: String)
    @Query("SELECT * FROM target ORDER BY label") fun targets(): Flow<List<TargetRow>>
    @Query("SELECT * FROM target WHERE id=:id") fun target(id: String): TargetRow?
    @Query("SELECT * FROM target WHERE serverId=:serverId ORDER BY id") fun targetsOfServer(serverId: String): List<TargetRow>
    @Insert fun insertTarget(row: TargetRow)
    @Update fun updateTarget(row: TargetRow)
    @Insert fun insertSecret(row: SecretRow)
    @Query("SELECT * FROM secret WHERE id=:id") fun secret(id: String): SecretRow?
    @Insert fun insertJob(row: JobRow)
    @Insert fun insertUpload(row: UploadRow)
    @Insert fun insertUploads(rows: List<UploadRow>)
    @Insert fun insertReceipt(row: ReceiptRow)
    @Update fun updateReceipt(row: ReceiptRow)
    /** Receipts are immutable (trigger); a test-only rewrite goes delete → re-insert with valid proof. */
    @Query("DELETE FROM upload_receipt WHERE itemId=:id") fun deleteReceipt(id: String)
    @Query("SELECT * FROM upload_item WHERE id=:id") fun upload(id: String): UploadRow?
    @Query("""
        SELECT ui.* FROM upload_item ui JOIN upload_job j ON j.id = ui.jobId
        WHERE (j.targetId = :targetId OR (
            j.targetId IS NULL AND substr(j.targetSnapshot, 1, length(:legacyPrefix)) = :legacyPrefix COLLATE BINARY
        )) AND (
            ui.phase = 'RENAME_ISSUED'
            OR ui.state IN ('TRANSFERRING', 'CONFLICT_WAITING', 'RECONCILIATION_REQUIRED')
            OR (ui.state IN ('QUEUED', 'STAGED', 'FAILED') AND (ui.phase = 'PART_VERIFIED' OR ui.partFileId IS NOT NULL
                OR ui.partCreationPending = 1 OR (ui.unownedParts IS NOT NULL AND ui.unownedParts != '')))
        )
        ORDER BY CASE WHEN ui.phase = 'RENAME_ISSUED' THEN 0 ELSE 1 END, ui.id LIMIT 1
    """)
    fun targetPathChangeBlocker(targetId: String, legacyPrefix: String): UploadRow?

    @Query("SELECT * FROM upload_item WHERE jobId=:jobId ORDER BY id") fun uploadsOfJob(jobId: String): List<UploadRow>
    @Query("SELECT * FROM upload_item WHERE photoId=:photoId") fun uploadsOfPhoto(photoId: String): List<UploadRow>
    @Query("SELECT * FROM upload_job ORDER BY createdAt DESC") fun jobRows(): List<JobRow>
    @Query("SELECT * FROM upload_job WHERE id=:id") fun job(id: String): JobRow?
    @Query("SELECT * FROM upload_receipt WHERE itemId=:id") fun receipt(id: String): ReceiptRow?
    /** Delete-time legacy-receipt scan (endpoint-less snapshots cannot resolve serverId→endpoint). */
    @Query("SELECT * FROM upload_receipt") fun receipts(): List<ReceiptRow>
    @Query("SELECT * FROM photo_lease WHERE holderRef=:ref") fun leaseByRef(ref: String): LeaseRow?
    @Update fun updateUpload(row: UploadRow): Int
    @Query("""
        UPDATE upload_item SET journalVersion=journalVersion+1
        WHERE id=:itemId AND epoch=:epoch AND phase=:phase AND journalVersion=:version
            AND EXISTS (SELECT 1 FROM photo_lease l WHERE l.photoId=upload_item.photoId
                AND l.holder='UPLOAD' AND l.holderRef=:itemId AND l.epoch=:epoch)
    """)
    fun advanceUploadJournal(itemId: String, epoch: Long, phase: String, version: Long): Int
    @Query("SELECT COUNT(*) FROM photo WHERE originalAssetId=:id OR processedAssetId=:id") fun pointerReferences(id: String): Int
    @Query("SELECT COUNT(*) FROM asset_journal WHERE id!=:journalId AND state NOT IN ('DONE','ABORTED') AND (newAssetId=:id OR oldAssetId=:id)") fun journalReferences(id: String, journalId: String): Int
    @Query("SELECT COUNT(*) FROM asset_journal WHERE id!=:journalId AND state NOT IN ('DONE','ABORTED') AND tempName=:name") fun tempReferences(name: String, journalId: String): Int
    @Query("SELECT COUNT(*) FROM photo_lease WHERE photoId=:photoId") fun leaseCount(photoId: String): Int
    @Query("SELECT DISTINCT photoId FROM asset_journal WHERE state NOT IN ('DONE','ABORTED')") fun openJournalPhotoIds(): List<String>
    // Cleanup candidate scan, receipt evidence, and the single-writer CAS claim.
    @Query("SELECT * FROM photo WHERE libraryState='ARCHIVED' ORDER BY importedAt") fun archivedPhotos(): List<PhotoRow>
    @Query("SELECT * FROM upload_receipt WHERE photoId=:photoId") fun receiptsForPhoto(photoId: String): List<ReceiptRow>
    /** Startup receipt→archive back-fill scan: receipts whose photo is still ACTIVE (crash window before archive). */
    @Query("SELECT r.* FROM upload_receipt r JOIN photo p ON p.id = r.photoId WHERE p.libraryState='ACTIVE'") fun activePhotoReceipts(): List<ReceiptRow>
    /** Claims one photo for cleanup: ARCHIVED→DELETE_QUEUED with revision+1, only if row is unchanged and its
     *  persisted uploadedAt matches. Logically-deleted rows are eligible (2026-11: upload success deletes). */
    @Query("UPDATE photo SET libraryState='DELETE_QUEUED', revision=revision+1 WHERE id=:id AND revision=:expectedRevision AND libraryState='ARCHIVED' AND uploadedAt=:uploadedAt") fun claimCleanup(id: String, expectedRevision: Long, uploadedAt: Long): Int
    /** User orientation confirmation (photo row CAS): only an un-confirmed, un-leased, ACTIVE photo at the
     *  expected revision can be confirmed; the immutable asset row is never touched. */
    @Query("UPDATE photo SET orientationConfirmed=:orientation, revision=revision+1 WHERE id=:id AND revision=:expectedRevision AND deletedAt IS NULL AND libraryState='ACTIVE' AND orientationConfirmed IS NULL AND NOT EXISTS(SELECT 1 FROM photo_lease WHERE photoId=:id)") fun confirmOrientation(id: String, expectedRevision: Long, orientation: Int): Int
    @Query("SELECT orientation FROM asset WHERE id=:id") fun assetOrientation(id: String): Int?
    @Query("DELETE FROM asset WHERE id=:id") fun deleteAssetRow(id: String)
    // C1b conservative physical cleanup sweep, driven from DELETE_QUEUED state (crash-resumable, idempotent).
    @Query("SELECT * FROM photo WHERE libraryState='DELETE_QUEUED' ORDER BY importedAt") fun deleteQueuedPhotos(): List<PhotoRow>
    @Query("SELECT * FROM photo WHERE deletedAt IS NOT NULL AND libraryState IN ('ACTIVE','ARCHIVED') ORDER BY importedAt") fun legacyDeletedPhotos(): List<PhotoRow>
    @Query("DELETE FROM upload_job WHERE NOT EXISTS (SELECT 1 FROM upload_item WHERE jobId=upload_job.id AND (state != 'SKIPPED' OR phase='RENAME_ISSUED'))") fun deleteEmptyJobs(): Int
    @Query("SELECT * FROM cleanup_journal WHERE photoId=:photoId") fun cleanupRows(photoId: String): List<CleanupRow>
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertCleanupRow(row: CleanupRow)
    @Update fun updateCleanupRow(row: CleanupRow)
    @Query("DELETE FROM cleanup_journal WHERE photoId=:photoId") fun deleteCleanupRows(photoId: String)
    /** Cascades upload_receipt; upload_item→photo is RESTRICT so rows must go before the photo row. */
    @Query("DELETE FROM upload_item WHERE photoId=:photoId") fun deleteUploadsOfPhoto(photoId: String)
    /** Host-side trigger diagnostics: lets tests confirm VaultConstraints.install actually ran on this open. */
    @Query("SELECT COUNT(*) FROM sqlite_master WHERE type='trigger' AND name LIKE 'upload_%'") fun uploadTriggerCount(): Int
    /** The DELETE_QUEUED guard is load-bearing: a row restored to ACTIVE is never deletable here. */
    @Query("DELETE FROM photo WHERE id=:id AND libraryState='DELETE_QUEUED'") fun deletePhotoRow(id: String): Int
    /** Pointer clear under cleanup: revision+1 satisfies photo_revision; guarded to still-queued rows only. */
    @Query("UPDATE photo SET processedAssetId=NULL, revision=revision+1 WHERE id=:id AND libraryState='DELETE_QUEUED' AND processedAssetId=:assetId AND revision=:expectedRevision") fun clearProcessedPointer(id: String, assetId: String, expectedRevision: Long): Int
    // S14 referential-integrity deletes: history (targets of servers, upload jobs/receipts of targets) stays attributable.
    @Query("SELECT COUNT(*) FROM target WHERE serverId=:serverId") fun targetCountOf(serverId: String): Int
    @Query("DELETE FROM server WHERE id=:id") fun deleteServerRow(id: String)
    @Query("DELETE FROM target WHERE id=:id") fun deleteTargetRow(id: String)
    /** Receipt attributability note (M2): deleteTarget no longer blocks on receipt snapshots — receipts keep
     *  their self-describing frozen snapshot ("serverId|share|directory|configVersion[|endpoint]") for history. */
    /** 两状态库：仍被未终态上传任务引用的照片（"已整理待发送"视图判定）。 */
    @Query("SELECT DISTINCT photoId FROM upload_item WHERE state IN ('QUEUED','STAGED','TRANSFERRING','CONFLICT_WAITING','RECONCILIATION_REQUIRED','FAILED')") fun pendingSendPhotoIds(): List<String>
    /** 待上传 tab 按目标分组（2026-11-03）：未终态项的 photoId + 所在任务的冻结 targetSnapshot。
     *  ORDER BY（2026-11-03）：同照片跨多个未终态任务时，store 侧首见保留 → 归最早创建
     *  的任务组；无 ORDER BY 时 associate 结果不确定。 */
    @Query("SELECT ui.photoId AS photoId, j.targetSnapshot AS targetSnapshot FROM upload_item ui JOIN upload_job j ON j.id = ui.jobId WHERE ui.state IN ('QUEUED','STAGED','TRANSFERRING','CONFLICT_WAITING','RECONCILIATION_REQUIRED','FAILED') ORDER BY j.createdAt ASC, ui.id ASC") fun pendingSendTargetRows(): List<PendingSendTargetRow>
    // v9 上传历史展示表（无外键，见 HistoryRow）。INSERT IGNORE 使记录幂等（同一 item 重复归档不重复计数）。
    // v10：成功行 REPLACE（成功覆盖同 itemId 的失败行）；失败行 IGNORE 后再 UPDATE 仅限已有 FAILED 行，绝不覆盖成功行。
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun upsertSuccessHistory(row: HistoryRow): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertHistory(row: HistoryRow): Long
    @Query("UPDATE upload_history SET uploadedAt=:at, jobTotal=:total WHERE itemId=:itemId AND outcome='FAILED'") fun refreshFailedHistory(itemId: String, at: Long, total: Int): Int
    @Query("DELETE FROM upload_history WHERE itemId=:itemId AND outcome='FAILED'") fun deleteFailedHistory(itemId: String): Int
    @Query("""
        SELECT jobId, MIN(targetLabel) AS targetLabel, MIN(jobCreatedAt) AS createdAt, MAX(uploadedAt) AS settledAt,
            SUM(CASE WHEN outcome='SUCCESS' THEN 1 ELSE 0 END) AS succeeded,
            SUM(CASE WHEN outcome='FAILED' THEN 1 ELSE 0 END) AS failed,
            MAX(jobTotal) AS total, MIN(targetPath) AS targetPath
        FROM upload_history GROUP BY jobId ORDER BY MIN(jobCreatedAt) DESC, jobId
    """)
    fun historyJobs(): List<HistoryAggRow>
    @Query("SELECT outcome FROM upload_history WHERE itemId=:itemId") fun historyOutcome(itemId: String): String?
    @Query("DELETE FROM upload_history WHERE jobId IN (:jobIds)") fun deleteHistoryOfJobs(jobIds: List<String>): Int
    @Query("SELECT COUNT(*) FROM upload_history") fun historyRowCount(): Int
    // G8 capture-time candidates: replaced on import, cleared once the user confirms a time.
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun insertTimeCandidates(row: TimeCandidateRow)
    @Query("SELECT payload FROM photo_time_candidate WHERE photoId=:photoId") fun timeCandidates(photoId: String): String?
    @Query("DELETE FROM photo_time_candidate WHERE photoId=:photoId") fun deleteTimeCandidates(photoId: String)
}

/** Only positive evidence of exclusively simulated receipts permits the legacy recovery. */
internal fun hasOnlyLegacyFakeReceipts(dao: VaultDao, photoId: String): Boolean {
    val receipts = dao.receiptsForPhoto(photoId)
    return receipts.isNotEmpty() && receipts.all { receipt ->
        val parts = receipt.targetSnapshot.split("|")
        val frozenHost = parts.getOrNull(4)
        frozenHost?.equals("fake.local", ignoreCase = true) == true ||
            (frozenHost == null && dao.server(parts[0])?.host?.equals("fake.local", ignoreCase = true) == true)
    }
}

@Database(entities = [PhotoRow::class, AssetRow::class, ImportRow::class, LeaseRow::class, JournalRow::class,
    NamespaceRow::class, HighWaterRow::class, NameRow::class, ServerRow::class, TargetRow::class,
    SecretRow::class, JobRow::class, UploadRow::class, ReceiptRow::class, CleanupRow::class,
    TimeCandidateRow::class, HistoryRow::class], version = 13, exportSchema = true)
internal abstract class VaultDatabase : RoomDatabase() {
    abstract fun dao(): VaultDao
    companion object {
        /** v1→v2 adds the G11 logical-delete mark. Nullable INTEGER, no NOT NULL/default: every old row reads as NULL (not deleted). */
        internal const val MIGRATION_1_2_SQL: String = "ALTER TABLE photo ADD COLUMN deletedAt INTEGER"

        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(MIGRATION_1_2_SQL)
            }
        }

        /** v2→v3 adds the M2 queue columns on upload_item: nullable note, nullable conflict identity, replace flag. */
        internal val MIGRATION_2_3_SQL: List<String> = listOf(
            "ALTER TABLE upload_item ADD COLUMN note TEXT",
            "ALTER TABLE upload_item ADD COLUMN conflictSeen TEXT",
            "ALTER TABLE upload_item ADD COLUMN replaceUnsupported INTEGER NOT NULL DEFAULT 0",
        )

        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_2_3_SQL.forEach(db::execSQL)
            }
        }

        /** v3→v4 adds the retest stamp on server and the G8 capture-time candidate table. */
        internal val MIGRATION_3_4_SQL: List<String> = listOf(
            "ALTER TABLE server ADD COLUMN connTestedVersion INTEGER",
            "CREATE TABLE IF NOT EXISTS photo_time_candidate (photoId TEXT NOT NULL, payload TEXT NOT NULL, " +
                "PRIMARY KEY(photoId), FOREIGN KEY(photoId) REFERENCES photo(id) ON UPDATE NO ACTION ON DELETE CASCADE )",
        )

        val MIGRATION_3_4: Migration = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_3_4_SQL.forEach(db::execSQL)
            }
        }

        /** v4→v5 adds the user orientation-confirmation mark on photo (nullable INTEGER; NULL = not confirmed).
         *  Orientation-unproven photos are now vaulted with asset.orientation = 0 instead of being refused. */
        internal const val MIGRATION_4_5_SQL: String = "ALTER TABLE photo ADD COLUMN orientationConfirmed INTEGER"

        val MIGRATION_4_5: Migration = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(MIGRATION_4_5_SQL)
            }
        }

        /** v5→v6 adds the immutable job→target reference snapshot (M2 edit-bypass fix): upload_job.targetId
         *  is frozen at job creation. Nullable TEXT, no NOT NULL/default — every legacy row reads as NULL
         *  (unknown target identity; protection falls back to the frozen snapshot prefix match). */
        internal val MIGRATION_5_6_SQL: List<String> = listOf(
            "ALTER TABLE upload_job ADD COLUMN targetId TEXT",
            "CREATE INDEX IF NOT EXISTS index_upload_job_targetId ON upload_job(targetId)",
        )

        /** Identity backfill: for every legacy job that still HOLDS its config reference (active
         *  states, plus FAILED items pending a rename recovery — phase RENAME_ISSUED), prove the frozen
         *  snapshot's target identity by a case-sensitive LITERAL serverId|share|path prefix match against
         *  the CURRENT target rows (instr(...) = 1: no LIKE pattern semantics, no wildcard `_`/`%`, no
         *  ASCII case folding). Backfill only when EXACTLY ONE target row matches (unambiguous proof);
         *  ambiguous or unprovable jobs keep targetId NULL and are handled conservatively at delete time
         *  ([cn.vectory.shutterdown.storage.VaultRepository] rejects all target/server deletes then). */
        internal const val MIGRATION_5_6_BACKFILL_SQL: String =
            "UPDATE upload_job SET targetId = (" +
                "SELECT t.id FROM target t " +
                "WHERE instr(upload_job.targetSnapshot, t.serverId || '|' || t.shareName || '|' || t.relativePath || '|') = 1) " +
                "WHERE targetId IS NULL " +
                "AND id IN (SELECT DISTINCT jobId FROM upload_item " +
                "WHERE state IN ('QUEUED','STAGED','TRANSFERRING','CONFLICT_WAITING','RECONCILIATION_REQUIRED') " +
                "OR (state = 'FAILED' AND phase = 'RENAME_ISSUED')) " +
                "AND (SELECT COUNT(*) FROM target t2 " +
                "WHERE instr(upload_job.targetSnapshot, t2.serverId || '|' || t2.shareName || '|' || t2.relativePath || '|') = 1) = 1"

        val MIGRATION_5_6: Migration = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_5_6_SQL.forEach(db::execSQL)
                db.execSQL(MIGRATION_5_6_BACKFILL_SQL)
            }
        }

        /** v6→v7 adds the guarded-replace decision-window fingerprint on upload_item: nullable TEXT
         *  "sha256|length", no NOT NULL/default — legacy conflict rows read as NULL (no fingerprint
         *  guard recorded; the replace path re-confirms instead of overwriting). */
        internal const val MIGRATION_6_7_SQL: String = "ALTER TABLE upload_item ADD COLUMN conflictFingerprint TEXT"

        val MIGRATION_6_7: Migration = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(MIGRATION_6_7_SQL)
            }
        }

        /** v7→v8 removes the tag feature line (2026-11-03:无照片使用 tag，直接删除表)。
         *  DROP IF EXISTS keeps it idempotent for databases that never had the table. */
        internal const val MIGRATION_7_8_SQL: String = "DROP TABLE IF EXISTS photo_tag"

        val MIGRATION_7_8: Migration = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(MIGRATION_7_8_SQL)
            }
        }

        /** v8→v9 adds the display-only upload history table (no foreign keys; existing rows untouched —
         *  history starts empty, earlier uploads were already physically cleaned and left no record). */
        internal val MIGRATION_8_9_SQL: List<String> = listOf(
            "CREATE TABLE IF NOT EXISTS `upload_history` (`itemId` TEXT NOT NULL, `jobId` TEXT NOT NULL, " +
                "`targetLabel` TEXT NOT NULL, `jobCreatedAt` INTEGER NOT NULL, `jobTotal` INTEGER NOT NULL, " +
                "`uploadedAt` INTEGER NOT NULL, PRIMARY KEY(`itemId`))",
            "CREATE INDEX IF NOT EXISTS `index_upload_history_jobId` ON `upload_history` (`jobId`)",
        )

        val MIGRATION_8_9: Migration = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_8_9_SQL.forEach(db::execSQL)
            }
        }

        /** v9→v10 adds the history outcome (existing rows are all successes → DEFAULT 'SUCCESS'). */
        internal const val MIGRATION_9_10_SQL: String =
            "ALTER TABLE `upload_history` ADD COLUMN `outcome` TEXT NOT NULL DEFAULT 'SUCCESS'"

        val MIGRATION_9_10: Migration = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(MIGRATION_9_10_SQL)
            }
        }

        internal val MIGRATION_10_11_SQL = mapOf(
            "baseShare" to "ALTER TABLE server ADD COLUMN baseShare TEXT",
            "basePath" to "ALTER TABLE server ADD COLUMN basePath TEXT",
        )

        val MIGRATION_10_11: Migration = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val columns = db.query("PRAGMA table_info(server)").use { rows ->
                    val name = rows.getColumnIndexOrThrow("name")
                    buildSet { while (rows.moveToNext()) add(rows.getString(name)) }
                }
                MIGRATION_10_11_SQL.forEach { (column, sql) ->
                    if (column !in columns) db.execSQL(sql)
                }
                val serverIds = db.query("SELECT id FROM server WHERE baseShare IS NULL AND basePath IS NULL").use { rows ->
                    buildList { while (rows.moveToNext()) add(rows.getString(0)) }
                }
                for (id in serverIds) {
                    val targets = db.query(
                        "SELECT id, shareName, relativePath, label FROM target WHERE serverId = ?", arrayOf(id),
                    ).use { rows ->
                        buildList {
                            while (rows.moveToNext()) {
                                add(Target(rows.getString(0), id, rows.getString(1), rows.getString(2), rows.getString(3)))
                            }
                        }
                    }
                    val (share, path) = TargetPaths.commonBasePrefix(targets) ?: continue
                    db.execSQL(
                        "UPDATE server SET baseShare=?, basePath=? WHERE id=? AND baseShare IS NULL AND basePath IS NULL",
                        arrayOf(share, path, id),
                    )
                }
            }
        }

        val MIGRATION_11_12: Migration = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Older rows offer no proof of the actual attempt destination.
                db.execSQL("ALTER TABLE upload_item ADD COLUMN attemptTarget TEXT")
                db.execSQL("ALTER TABLE upload_item ADD COLUMN stagePending INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE upload_item ADD COLUMN journalVersion INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE upload_item ADD COLUMN partCreationPending INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE upload_item ADD COLUMN unownedParts TEXT")
                db.execSQL("ALTER TABLE upload_receipt ADD COLUMN leaseEpoch INTEGER")
            }
        }

        val MIGRATION_12_13: Migration = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE upload_history ADD COLUMN targetPath TEXT")
            }
        }

        val ALL_MIGRATIONS: List<Migration> = listOf(
            MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6,
            MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13,
        )

        val constraints = object : Callback() {
            override fun onCreate(db: SupportSQLiteDatabase) { VaultConstraints.install(db) }
            override fun onOpen(db: SupportSQLiteDatabase) { VaultConstraints.install(db) }
            // Defect fix: Room 2.7 invokes the SQLiteConnection overloads when the database is opened
            // through a androidx.sqlite SQLiteDriver (host tests do exactly that). Without these the
            // SQL constraints silently never installed on the driver path.
            override fun onCreate(connection: SQLiteConnection) { VaultConstraints.install(connection) }
            override fun onOpen(connection: SQLiteConnection) { VaultConstraints.install(connection) }
        }
    }
}
