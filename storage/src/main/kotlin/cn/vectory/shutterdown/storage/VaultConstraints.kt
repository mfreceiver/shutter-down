// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.storage

import androidx.sqlite.db.SupportSQLiteDatabase

/** SQL-enforced constraints are deliberately independent of process-local locks. Also reused by database tests. */
internal object VaultConstraints {
    val statements: List<String> = listOf(
        "CREATE TRIGGER IF NOT EXISTS namespace_immutable_update BEFORE UPDATE ON naming_namespace BEGIN SELECT RAISE(ABORT,'namespace immutable'); END",
        "CREATE TRIGGER IF NOT EXISTS namespace_immutable_delete BEFORE DELETE ON naming_namespace BEGIN SELECT RAISE(ABORT,'namespace immutable'); END",
        "CREATE TRIGGER IF NOT EXISTS namespace_valid BEFORE INSERT ON naming_namespace WHEN NEW.id != 1 OR NEW.policy != 'ALWAYS_SUFFIX' BEGIN SELECT RAISE(ABORT,'one ALWAYS_SUFFIX namespace'); END",
        "CREATE TRIGGER IF NOT EXISTS highwater_no_delete BEFORE DELETE ON name_high_water BEGIN SELECT RAISE(ABORT,'highwater retained'); END",
        "CREATE TRIGGER IF NOT EXISTS highwater_monotonic BEFORE UPDATE ON name_high_water WHEN NEW.bucket != OLD.bucket OR NEW.highWater <= OLD.highWater OR typeof(NEW.highWater) != 'integer' BEGIN SELECT RAISE(ABORT,'highwater monotonic'); END",
        "CREATE TRIGGER IF NOT EXISTS highwater_valid BEFORE INSERT ON name_high_water WHEN NEW.highWater < 1 OR typeof(NEW.highWater) != 'integer' BEGIN SELECT RAISE(ABORT,'positive highwater'); END",
        "CREATE TRIGGER IF NOT EXISTS name_immutable BEFORE UPDATE ON photo_upload_name BEGIN SELECT RAISE(ABORT,'assigned name immutable'); END",
        "CREATE TRIGGER IF NOT EXISTS name_valid BEFORE INSERT ON photo_upload_name WHEN NEW.seq < 1 OR NOT EXISTS(SELECT 1 FROM name_high_water WHERE bucket=NEW.bucket AND highWater>=NEW.seq) OR NEW.plannedName != NEW.bucket || '-' || NEW.seq || '.jpg' BEGIN SELECT RAISE(ABORT,'name ledger mismatch'); END",
        // Orientation 0 = "unproven, pending user confirmation" (asset rows are immutable, so the
        // confirmation mark lives on photo.orientationConfirmed; see VaultDatabase.MIGRATION_4_5).
        // Triggers are reinstalled on every open, so widening 1..8 to 0..8 needs no schema-migration bump.
        "CREATE TRIGGER IF NOT EXISTS asset_valid BEFORE INSERT ON asset WHEN NEW.kind NOT IN ('ORIGINAL','PROCESSED') OR NEW.length < 1 OR length(NEW.sha256) != 64 OR NEW.sha256 GLOB '*[^0-9a-f]*' OR NEW.width < 1 OR NEW.height < 1 OR NEW.orientation NOT BETWEEN 0 AND 8 BEGIN SELECT RAISE(ABORT,'invalid asset'); END",
        "CREATE TRIGGER IF NOT EXISTS asset_immutable BEFORE UPDATE ON asset BEGIN SELECT RAISE(ABORT,'asset immutable'); END",
        "CREATE TRIGGER IF NOT EXISTS original_immutable BEFORE UPDATE ON photo WHEN NEW.originalAssetId != OLD.originalAssetId BEGIN SELECT RAISE(ABORT,'original pointer immutable'); END",
        "CREATE TRIGGER IF NOT EXISTS pointer_valid BEFORE UPDATE OF processedAssetId ON photo WHEN NEW.processedAssetId IS NOT NULL AND NOT EXISTS(SELECT 1 FROM asset WHERE id=NEW.processedAssetId AND photoId=NEW.id AND kind='PROCESSED') BEGIN SELECT RAISE(ABORT,'invalid processed pointer'); END",
        "CREATE TRIGGER IF NOT EXISTS photo_revision BEFORE UPDATE ON photo WHEN NEW.revision < OLD.revision OR NEW.leaseEpoch < OLD.leaseEpoch OR ((NEW.processedAssetId IS NOT OLD.processedAssetId) AND NEW.revision != OLD.revision+1) BEGIN SELECT RAISE(ABORT,'stale revision or epoch'); END",
        "CREATE TRIGGER IF NOT EXISTS asset_delete_protected BEFORE DELETE ON asset WHEN EXISTS(SELECT 1 FROM photo WHERE originalAssetId=OLD.id OR processedAssetId=OLD.id) BEGIN SELECT RAISE(ABORT,'referenced asset'); END",
        "CREATE TRIGGER IF NOT EXISTS source_request_insert BEFORE INSERT ON import_item WHEN NEW.requestInFlight != 0 AND (NEW.requestToken IS NULL OR NEW.requestCreatedAt IS NULL) BEGIN SELECT RAISE(ABORT,'persistent delete token required'); END",
        "CREATE TRIGGER IF NOT EXISTS source_request_update BEFORE UPDATE ON import_item WHEN NEW.requestInFlight != 0 AND (NEW.requestToken IS NULL OR NEW.requestCreatedAt IS NULL) BEGIN SELECT RAISE(ABORT,'persistent delete token required'); END",
        "CREATE TRIGGER IF NOT EXISTS source_lease_protect BEFORE DELETE ON photo_lease WHEN OLD.holder='SOURCE_DELETE_UI' AND EXISTS(SELECT 1 FROM import_item WHERE photoId=OLD.photoId AND requestInFlight=1) BEGIN SELECT RAISE(ABORT,'delete request in flight'); END",
        "CREATE TRIGGER IF NOT EXISTS photo_delete_protected BEFORE DELETE ON photo WHEN EXISTS(SELECT 1 FROM photo_lease WHERE photoId=OLD.id AND holder!='CLEANUP') OR EXISTS(SELECT 1 FROM import_item WHERE photoId=OLD.id AND requestInFlight=1) BEGIN SELECT RAISE(ABORT,'photo protected'); END",
        "CREATE TRIGGER IF NOT EXISTS lease_valid BEFORE INSERT ON photo_lease WHEN NEW.epoch != (SELECT leaseEpoch FROM photo WHERE id=NEW.photoId) OR NEW.holder NOT IN ('EDIT','UPLOAD','SOURCE_DELETE_UI','CLEANUP','VIEW') OR (NEW.holder='SOURCE_DELETE_UI' AND NEW.expiresAt IS NOT NULL) BEGIN SELECT RAISE(ABORT,'invalid lease epoch or expiry'); END",
        // Defect fix: FAILED/SKIPPED can be reached BEFORE staging exists (render failure, pre-staging cancel),
        // so requiring a digest for every non-QUEUED state aborted those saves and leaked the UPLOAD lease forever.
        // Only states that imply staged bytes exist require the full digest; FAILED/SKIPPED may carry staged=NULL,
        // and once staged columns are set (any state) they stay frozen below. Triggers are dropped and recreated by
        // [install] on every database open, so no schema-migration bump is needed for this corrected definition.
        "CREATE TRIGGER IF NOT EXISTS upload_staged_insert BEFORE INSERT ON upload_item WHEN (NEW.state IN ('STAGED','TRANSFERRING','CONFLICT_WAITING','SUCCEEDED','COMMITTED_TIME_UNKNOWN') OR (NEW.state='RECONCILIATION_REQUIRED' AND NEW.phase!='RENAME_ISSUED')) AND (NEW.stagedName IS NULL OR length(NEW.stagedName)=0 OR NEW.sha256 IS NULL OR length(NEW.sha256)!=64 OR NEW.sha256 GLOB '*[^0-9a-f]*' OR NEW.length IS NULL OR typeof(NEW.length)!='integer' OR NEW.length<1 OR NEW.crc32 IS NULL OR length(NEW.crc32)!=8 OR NEW.crc32 GLOB '*[^0-9a-f]*') BEGIN SELECT RAISE(ABORT,'staged digest required'); END",
        "CREATE TRIGGER IF NOT EXISTS upload_staged_update BEFORE UPDATE ON upload_item WHEN ((NEW.state IN ('STAGED','TRANSFERRING','CONFLICT_WAITING','SUCCEEDED','COMMITTED_TIME_UNKNOWN') OR (NEW.state='RECONCILIATION_REQUIRED' AND NEW.phase!='RENAME_ISSUED')) AND (NEW.stagedName IS NULL OR length(NEW.stagedName)=0 OR NEW.sha256 IS NULL OR length(NEW.sha256)!=64 OR NEW.sha256 GLOB '*[^0-9a-f]*' OR NEW.length IS NULL OR typeof(NEW.length)!='integer' OR NEW.length<1 OR NEW.crc32 IS NULL OR length(NEW.crc32)!=8 OR NEW.crc32 GLOB '*[^0-9a-f]*')) OR (OLD.stagePending=0 AND OLD.stagedName IS NOT NULL AND (NEW.stagedName IS NOT OLD.stagedName OR NEW.sha256 IS NOT OLD.sha256 OR NEW.length IS NOT OLD.length OR NEW.crc32 IS NOT OLD.crc32)) BEGIN SELECT RAISE(ABORT,'frozen staged bytes required'); END",
        "CREATE TRIGGER IF NOT EXISTS upload_state_insert BEFORE INSERT ON upload_item WHEN NEW.state NOT IN ('QUEUED','STAGED','TRANSFERRING','CONFLICT_WAITING','SUCCEEDED','COMMITTED_TIME_UNKNOWN','RECONCILIATION_REQUIRED','FAILED','SKIPPED') OR NEW.phase NOT IN ('NONE','PART_VERIFIED','RENAME_ISSUED','COMMITTED') OR NEW.attempt<0 OR NEW.epoch<1 OR NEW.crcRenamed NOT IN (0,1) BEGIN SELECT RAISE(ABORT,'invalid upload state'); END",
        "CREATE TRIGGER IF NOT EXISTS upload_state_update BEFORE UPDATE ON upload_item WHEN NEW.state NOT IN ('QUEUED','STAGED','TRANSFERRING','CONFLICT_WAITING','SUCCEEDED','COMMITTED_TIME_UNKNOWN','RECONCILIATION_REQUIRED','FAILED','SKIPPED') OR NEW.phase NOT IN ('NONE','PART_VERIFIED','RENAME_ISSUED','COMMITTED') OR NEW.attempt<0 OR NEW.epoch<OLD.epoch OR NEW.crcRenamed NOT IN (0,1) BEGIN SELECT RAISE(ABORT,'invalid upload state'); END",
        "CREATE TRIGGER IF NOT EXISTS receipt_valid BEFORE INSERT ON upload_receipt WHEN NEW.sha256 IS NULL OR length(NEW.sha256)!=64 OR NEW.sha256 GLOB '*[^0-9a-f]*' OR NEW.length IS NULL OR NEW.length<1 OR NEW.remoteFileId IS NULL OR length(NEW.remoteFileId)=0 OR NEW.timeState IS NULL OR NEW.timeState NOT IN ('KNOWN','UNKNOWN') OR (NEW.timeState='KNOWN' AND NEW.uploadedAt IS NULL) OR (NEW.timeState='UNKNOWN' AND NEW.uploadedAt IS NOT NULL) OR NOT EXISTS(SELECT 1 FROM upload_item WHERE id=NEW.itemId AND photoId=NEW.photoId AND revision=NEW.revision AND finalName=NEW.outputName AND sha256=NEW.sha256 AND length=NEW.length) BEGIN SELECT RAISE(ABORT,'invalid receipt proof'); END",
        "CREATE TRIGGER IF NOT EXISTS receipt_immutable BEFORE UPDATE ON upload_receipt BEGIN SELECT RAISE(ABORT,'receipt immutable'); END",
        "CREATE TRIGGER IF NOT EXISTS lease_immutable BEFORE UPDATE ON photo_lease BEGIN SELECT RAISE(ABORT,'lease must be released and fenced'); END",
        // Fires on UPDATE OF libraryState even when the value is unchanged (Room writes all columns), so the
        // receipt proof is only demanded on a transition INTO ARCHIVED. 2026-11: upload success now also marks
        // the row logically deleted; updates can bump revision while staying ARCHIVED —
        // those must not re-match the (immutable, old-revision) receipt. Leaving ARCHIVED (archive restore,
        // cleanup claim) never matches NEW.libraryState='ARCHIVED' and is unaffected.
        "CREATE TRIGGER IF NOT EXISTS archive_receipt_required BEFORE UPDATE OF libraryState ON photo WHEN NEW.libraryState='ARCHIVED' AND OLD.libraryState!='ARCHIVED' AND NOT EXISTS(SELECT 1 FROM upload_receipt WHERE photoId=NEW.id AND revision=NEW.revision AND uploadedAt IS NEW.uploadedAt) BEGIN SELECT RAISE(ABORT,'archive requires durable matching receipt'); END",
    )
    fun install(db: SupportSQLiteDatabase) {
        db.execSQL("PRAGMA recursive_triggers = ON")
        val ownsTransaction = !db.inTransaction()
        if (ownsTransaction) db.beginTransaction()
        try {
            // Replace only our fixed, source-controlled triggers. Existing rows/high-water ledger are never removed.
            // The schema transaction excludes concurrent writers; no connection observes a partially repaired set.
            statements.forEach { sql ->
                val name = requireNotNull(Regex("CREATE TRIGGER IF NOT EXISTS ([a-z_]+) ").find(sql)).groupValues[1]
                db.execSQL("DROP TRIGGER IF EXISTS $name")
                db.execSQL(sql)
            }
            if (ownsTransaction) db.setTransactionSuccessful()
        } finally { if (ownsTransaction) db.endTransaction() }
    }
    /** Driver-path twin of [install] (Room 2.7 opens via androidx.sqlite SQLiteConnection when a driver is set). */
    fun install(connection: androidx.sqlite.SQLiteConnection) {
        fun run(sql: String) = connection.prepare(sql).use { it.step() }
        run("PRAGMA recursive_triggers = ON")
        // Room invokes onCreate/onOpen from inside its own transaction on the driver path, so only
        // begin one when the caller has not; both paths still install the identical statement set.
        val ownsTransaction = runCatching { run("BEGIN IMMEDIATE") }.isSuccess
        try {
            statements.forEach { sql ->
                val name = requireNotNull(Regex("CREATE TRIGGER IF NOT EXISTS ([a-z_]+) ").find(sql)).groupValues[1]
                run("DROP TRIGGER IF EXISTS $name")
                run(sql)
            }
            if (ownsTransaction) run("COMMIT")
        } catch (e: Throwable) {
            if (ownsTransaction) {
                val _ = runCatching { run("ROLLBACK") }
            }
            throw e
        }
    }
}
