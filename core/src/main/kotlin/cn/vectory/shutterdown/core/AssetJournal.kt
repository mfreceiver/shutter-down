// SPDX-License-Identifier: GPL-3.0-only
// Adapted from the reference algorithms under docs/reference-code; platform ports remain capability-gated.
package cn.vectory.shutterdown.core

import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CancellationException

data class FileDigest(val sha256: String, val length: Long)
data class Lease(val photoId: String, val holder: String, val ref: String, val revision: Long)

/** App-private storage. The DB pointer, not visibility of a partially copied pathname, publishes bytes to readers. */
interface PrivateFilesPort {
    fun newTempName(): String                          // allocated BEFORE the journal row is written
    /** EXCL create; sync empty file + parent before [onCreated]; retain that same handle through write + fsync. */
    fun writeAndSync(tempName: String, writer: (OutputStream) -> Unit, onCreated: () -> Unit = {}): FileDigest
    /** EXCL create; durable empty entry -> [onCreated] -> copy/fsync/hash [expected]/directory fsync. Keep temp. */
    fun publishNoReplace(tempName: String, assetId: String, expected: FileDigest, onCreated: () -> Unit = {})
    fun digestOf(name: String): FileDigest?            // full re-hash; null if missing
    fun deleteIfExists(name: String)
}

/** Legacy phases carry NO per-path ownership proof. Never upgrade ownership merely because bytes/hash match. */
enum class JournalState {
    STAGING, STAGED_FSYNCED, PUBLISHED, DB_COMMITTED, DONE, ABORTED,
    V2_STAGING, V2_TEMP_OWNED, V2_STAGED_FSYNCED, V2_PUBLISH_INTENT, V2_NEW_OWNED, V2_PUBLISHED, V2_DB_COMMITTED;

    val ownsTemp: Boolean get() = this in setOf(V2_TEMP_OWNED, V2_STAGED_FSYNCED, V2_PUBLISH_INTENT, V2_NEW_OWNED, V2_PUBLISHED, V2_DB_COMMITTED)
    val ownsNew: Boolean get() = this in setOf(V2_NEW_OWNED, V2_PUBLISHED, V2_DB_COMMITTED)
    val newNeverAttempted: Boolean get() = this == V2_TEMP_OWNED || this == V2_STAGED_FSYNCED
    val committed: Boolean get() = this == DB_COMMITTED || this == V2_DB_COMMITTED || this == DONE
}

data class JournalEntry(
    val id: String, val photoId: String, val baseRevision: Long, val tempName: String,
    val newAssetId: String, val oldAssetId: String?, val expected: FileDigest?, val state: JournalState,
)

/** DB side (Room). NOT implemented. Journal rows and photo pointers live in the SAME database. */
interface CatalogPort {
    fun saveJournal(e: JournalEntry)
    /** Compare the complete previous phase/id/paths; implementations also fence the writer's lease/revision. */
    fun advanceJournal(expected: JournalEntry, next: JournalEntry): Boolean
    fun openJournals(): List<JournalEntry>
    /** All pointer, other journal, original-role and active-reader protection checks, in the cleanup transaction. */
    fun safeToDeleteUncommitted(e: JournalEntry): Boolean
    fun currentProcessed(photoId: String): String?     // the committed pointer: the only truth for "current file"
    /** ONE transaction: iff photo.revision == base AND lease still held AND processed_asset_id == e.oldAssetId
     *  -> processed_asset_id = new, revision + 1, journal = DB_COMMITTED. false = nothing changed.
     *  May throw with the outcome unknown to the caller. */
    fun commitProcessedPointer(e: JournalEntry, lease: Lease): Boolean
    fun leaseStillHeld(lease: Lease): Boolean
    /** Re-checked right before deleting an OLD processed file: asset row role == PROCESSED, it is nobody's
     *  original, no photo pointer references it, and no PROTECTING reference exists: other non-terminal journals,
     *  active readers (an upload export rendering from it, an open viewer). The DB_COMMITTED journal being finished
     *  names it as oldAssetId; that is a garbage reference and does not protect it. Anything else = false. */
    fun safeToDeleteOldProcessed(assetId: String): Boolean
}

enum class SaveResult { SAVED, SAVED_OLD_CLEANUP_PENDING, REJECTED, FAILED }

/**
 * Saving an edit. Originals are never written; the logical "single processed version" may briefly exist as two files.
 * Reversible phase: journal(temp name) -> write+fsync -> decode check -> publish under a NEW asset id.
 * Point of no return: the pointer commit. After it (or when its outcome is unknown) nothing is deleted unless the DB
 * pointer was re-read and proven NOT to reference the new asset. Old-file cleanup failures only leave the journal open.
 */
class ProcessedVersionWriter(private val files: PrivateFilesPort, private val catalog: CatalogPort) {

    fun save(lease: Lease, render: (OutputStream) -> Unit, decodes: (String) -> Boolean): SaveResult {
        check(lease.holder == "EDIT" && catalog.leaseStillHeld(lease)) { "edit lease required" }
        var e = JournalEntry(UUID.randomUUID().toString(), lease.photoId, lease.revision, files.newTempName(),
            UUID.randomUUID().toString(), catalog.currentProcessed(lease.photoId), null, JournalState.V2_STAGING)
        catalog.saveJournal(e)
        fun advance(next: JournalEntry) {
            check(catalog.advanceJournal(e, next)) { "journal writer fenced" }
            e = next
        }
        try {
            val digest = files.writeAndSync(e.tempName, render) { advance(e.copy(state = JournalState.V2_TEMP_OWNED)) }
            advance(e.copy(expected = digest, state = JournalState.V2_STAGED_FSYNCED))
            if (!decodes(e.tempName)) { discard(e); return SaveResult.REJECTED }
            advance(e.copy(state = JournalState.V2_PUBLISH_INTENT))
            files.publishNoReplace(e.tempName, e.newAssetId, digest) { advance(e.copy(state = JournalState.V2_NEW_OWNED)) }
            advance(e.copy(state = JournalState.V2_PUBLISHED))
        } catch (c: CancellationException) {
            throw c                                        // journal stays open; recover() resolves it
        } catch (io: IOException) {
            discard(e); return SaveResult.FAILED           // still reversible: pointer never touched
        }
        val committed: Boolean = try {
            catalog.commitProcessedPointer(e, lease)
        } catch (c: CancellationException) {
            throw c
        } catch (io: IOException) {
            catalog.currentProcessed(e.photoId) == e.newAssetId   // outcome unknown: ask the DB, never assume
        }
        if (!committed) { discard(e); return SaveResult.REJECTED }  // proven not referenced (lost CAS)
        return finishOldCleanup(e.copy(state = JournalState.V2_DB_COMMITTED))
    }

    /** Never touches newAssetId. The old id comes from the catalog (inside the lease), never from a caller, and is
     *  deleted only if the catalog re-confirms it is an unreferenced PROCESSED asset; otherwise the file is left as a
     *  harmless orphan. Failure keeps the journal at DB_COMMITTED for the next recover(). */
    private fun finishOldCleanup(e: JournalEntry): SaveResult = try {
        val oldCleaned = e.oldAssetId?.takeIf { it != e.newAssetId }?.let { old ->
            if (!catalog.safeToDeleteOldProcessed(old)) false else { files.deleteIfExists(old); true }
        } ?: true
        if (!oldCleaned || !e.state.ownsTemp) SaveResult.SAVED_OLD_CLEANUP_PENDING else {
            files.deleteIfExists(e.tempName)
            check(catalog.advanceJournal(e, e.copy(state = JournalState.DONE))) { "cleanup journal changed" }
            SaveResult.SAVED
        }
    } catch (c: CancellationException) {
        throw c
    } catch (io: IOException) {
        SaveResult.SAVED_OLD_CLEANUP_PENDING
    }

    /** A name/hash is not ownership. INTENT/legacy gaps remain journaled for manual reconciliation. */
    private fun discard(entry: JournalEntry) {
        val e = catalog.openJournals().firstOrNull { it.id == entry.id } ?: return
        if (e.state.committed || !catalog.safeToDeleteUncommitted(e)) return
        if (e.state.ownsTemp) files.deleteIfExists(e.tempName)
        if (e.state.ownsNew) files.deleteIfExists(e.newAssetId)
        if (e.state.ownsTemp && (e.state.ownsNew || e.state.newNeverAttempted))
            check(catalog.advanceJournal(e, e.copy(state = JournalState.ABORTED))) { "discard journal changed" }
    }

    /** Startup recovery, before any UI shows photos. Decides by the DB pointer, not by the journal state alone. */
    fun recover() {
        for (e in catalog.openJournals()) {
            if (e.state == JournalState.DONE || e.state == JournalState.ABORTED) continue
            // A DB_COMMITTED entry stays committed even if a later save moved the pointer on: its old file is garbage.
            if (e.state.committed || catalog.currentProcessed(e.photoId) == e.newAssetId) {
                finishOldCleanup(e)
            } else {
                discard(e)                                 // STAGING / STAGED_FSYNCED / PUBLISHED, never committed
            }
        }
    }
}

// ---------------------------------------------------------------- source deletion gate

enum class SourceEvidence { MEDIASTORE_ORIGINAL_VERIFIED, UNVERIFIED }
enum class SourceProbe { GONE, STILL_PRESENT, UNKNOWN }
data class ImportRecord(val photoId: String, val sourceUri: String, val evidence: SourceEvidence,
                        val imported: FileDigest, val privateOriginalName: String)

/** The platform adapter queries and addresses source items without rehashing at deletion time. */
interface SourcePort {
    fun probe(uri: String): SourceProbe
    /** Whether the system delete request API can address this source at all (MediaStore image item). */
    fun canDelete(uri: String): Boolean
}

sealed interface DeleteGate {
    data class MayRequest(val uri: String) : DeleteGate
    data class Refused(val photoId: String, val userText: String) : DeleteGate
}

object SourceDeletionGate {
    /**
     * Call immediately before MediaStore.createDeleteRequest, with SOURCE_DELETE_UI leases held (cleanup/restore/logical
     * delete are excluded meanwhile).
     *
     * 2026-11-03：移除保守降级——用户选中的原片全部允许发起删除，不再因"无法证明
     * 应用内私有副本完好"或"VERIFIED rehash 失败/不可读"而 skip。唯一的拒绝条件是结构性系统能力：
     * 来源不是系统删除 API 能寻址的相册条目（[SourcePort.canDelete] 为假，如非 MediaStore 条目）。
     * evidence 保留在导入记录中，不作删除门槛或删源提示。lease/在途保护在仓库层，逐张独立判定。
     * HONEST LIMIT: there is no cross-app lock on the MediaStore item. Between this structural check and the system
     * dialog's completion another app may still edit the same URI; this is NOT a compare-and-delete.
     */
    fun check(items: List<ImportRecord>, source: SourcePort): List<DeleteGate> = items.map { r ->
        when {
            !source.canDelete(r.sourceUri) ->
                DeleteGate.Refused(r.photoId, "来源不是相册条目，系统删除不到它")
            else -> DeleteGate.MayRequest(r.sourceUri)
        }
    }

    /** Per-item verdict after the system dialog. RESULT_OK alone never marks MOVED; unreadable is never "deleted". */
    fun onSystemResult(resultOk: Boolean, uris: List<String>, source: SourcePort): Map<String, String> =
        uris.associateWith { uri ->
            if (!resultOk) "DENIED" else when (source.probe(uri)) {
                SourceProbe.GONE -> "MOVED"
                SourceProbe.STILL_PRESENT -> "PENDING_REQUEST"
                SourceProbe.UNKNOWN -> "UNAVAILABLE"
            }
        }
}
