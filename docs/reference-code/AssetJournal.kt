// REFERENCE SAMPLE — pure Kotlin + JDK; filesystem, DB and MediaStore are ports (NOT implemented).
// Difficulty C: crash-safe file-then-DB publication of private assets, and the source-deletion gate.
package shutterdown.reference

import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CancellationException

data class FileDigest(val sha256: String, val length: Long)
data class Lease(val photoId: String, val holder: String, val ref: String, val revision: Long)

/** App-private storage (Android: subdirectories of filesDir, temp and assets on the same volume). NOT implemented. */
interface PrivateFilesPort {
    fun newTempName(): String                          // allocated BEFORE the journal row is written
    /** Create [tempName] exclusively, write, FileDescriptor.sync(), close. Never touches existing files. */
    fun writeAndSync(tempName: String, writer: (OutputStream) -> Unit): FileDigest
    /** Same-volume atomic rename temp -> asset/<assetId>; fails if the destination exists (never overwrites). */
    fun publishNoReplace(tempName: String, assetId: String)
    fun digestOf(name: String): FileDigest?            // full re-hash; null if missing
    fun deleteIfExists(name: String)
}

enum class JournalState { STAGING, STAGED_FSYNCED, PUBLISHED, DB_COMMITTED, DONE, ABORTED }

data class JournalEntry(
    val id: String, val photoId: String, val baseRevision: Long, val tempName: String,
    val newAssetId: String, val oldAssetId: String?, val expected: FileDigest?, val state: JournalState,
)

/** DB side (Room). NOT implemented. Journal rows and photo pointers live in the SAME database. */
interface CatalogPort {
    fun saveJournal(e: JournalEntry)
    fun openJournals(): List<JournalEntry>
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
            UUID.randomUUID().toString(), catalog.currentProcessed(lease.photoId), null, JournalState.STAGING)
        catalog.saveJournal(e)                             // recovery now knows both temp name and new asset id
        try {
            val digest = files.writeAndSync(e.tempName, render)
            e = e.copy(expected = digest, state = JournalState.STAGED_FSYNCED).also(catalog::saveJournal)
            if (!decodes(e.tempName)) { discard(e); return SaveResult.REJECTED }
            files.publishNoReplace(e.tempName, e.newAssetId)
            e = e.copy(state = JournalState.PUBLISHED).also(catalog::saveJournal)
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
        return finishOldCleanup(e.copy(state = JournalState.DB_COMMITTED))
    }

    /** Never touches newAssetId. The old id comes from the catalog (inside the lease), never from a caller, and is
     *  deleted only if the catalog re-confirms it is an unreferenced PROCESSED asset; otherwise the file is left as a
     *  harmless orphan. Failure keeps the journal at DB_COMMITTED for the next recover(). */
    private fun finishOldCleanup(e: JournalEntry): SaveResult = try {
        e.oldAssetId?.takeIf { it != e.newAssetId && catalog.safeToDeleteOldProcessed(it) }?.let(files::deleteIfExists)
        catalog.saveJournal(e.copy(state = JournalState.DONE))
        SaveResult.SAVED
    } catch (c: CancellationException) {
        throw c
    } catch (io: IOException) {
        SaveResult.SAVED_OLD_CLEANUP_PENDING
    }

    /** Only for entries whose new asset is proven unreferenced. Also removes a publish-then-crash orphan. */
    private fun discard(e: JournalEntry) {
        files.deleteIfExists(e.tempName)
        if (catalog.currentProcessed(e.photoId) != e.newAssetId) files.deleteIfExists(e.newAssetId)
        catalog.saveJournal(e.copy(state = JournalState.ABORTED))
    }

    /** Startup recovery, before any UI shows photos. Decides by the DB pointer, not by the journal state alone. */
    fun recover() {
        for (e in catalog.openJournals()) {
            if (e.state == JournalState.DONE || e.state == JournalState.ABORTED) continue
            // A DB_COMMITTED entry stays committed even if a later save moved the pointer on: its old file is garbage.
            if (e.state == JournalState.DB_COMMITTED || catalog.currentProcessed(e.photoId) == e.newAssetId) {
                finishOldCleanup(e.copy(state = JournalState.DB_COMMITTED))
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

/** NOT implemented. Android candidates (PoC): ContentResolver with MediaStore.setRequireOriginal + ACCESS_MEDIA_LOCATION
 *  for rehash; query by id for probe. Nothing here assumes every provider supports either. */
interface SourcePort {
    fun rehashOriginal(uri: String): FileDigest?   // null = cannot read the original representation now
    fun probe(uri: String): SourceProbe
}

sealed interface DeleteGate {
    data class MayRequest(val uri: String) : DeleteGate
    data class Refused(val photoId: String, val why: String) : DeleteGate
}

object SourceDeletionGate {
    /**
     * Call immediately before MediaStore.createDeleteRequest, with SOURCE_DELETE_UI leases held (cleanup/restore/logical
     * delete are excluded meanwhile). Self-hash of the private copy only proves the copy; the evidence flag must come
     * from an import path that proved it read the un-transcoded, un-redacted original.
     * HONEST LIMIT: there is no cross-app lock on the MediaStore item. Between this re-check and the system dialog's
     * completion another app may still edit the same URI; this is NOT a compare-and-delete. Mitigation: re-check as
     * late as possible, advise users not to edit the item in the gallery meanwhile, PoC generation/date-modified checks.
     */
    fun check(items: List<ImportRecord>, files: PrivateFilesPort, source: SourcePort): List<DeleteGate> = items.map { r ->
        when {
            r.evidence != SourceEvidence.MEDIASTORE_ORIGINAL_VERIFIED -> DeleteGate.Refused(r.photoId, "original not proven")
            files.digestOf(r.privateOriginalName) != r.imported -> DeleteGate.Refused(r.photoId, "private copy missing/changed")
            source.rehashOriginal(r.sourceUri) != r.imported -> DeleteGate.Refused(r.photoId, "source changed or unreadable; re-import")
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
