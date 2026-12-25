// REFERENCE SAMPLE — pure Kotlin + JDK; SMB is a port (no SMBJ dependency here).
// Difficulty E: verified, no-replace remote commit; user-only conflict answers; receipt before archive.
package shutterdown.reference

import java.io.IOException
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.zip.CRC32

data class Fingerprint(val sha256: String, val length: Long)                 // the ONLY content-identity check
data class StagedJpeg(val localName: String, val fingerprint: Fingerprint, val crc32: String)  // crc32: naming only

object Digests {
    fun fingerprint(bytes: ByteArray) = Fingerprint(
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(Locale.ROOT, it) },
        bytes.size.toLong())
    /** CRC-32/IEEE (java.util.zip.CRC32), unsigned, 8 lower-case hex digits, zero padded. */
    fun crc32Hex(bytes: ByteArray): String = "%08x".format(Locale.ROOT, CRC32().apply { update(bytes) }.value)
}

data class TargetSnapshot(val serverId: String, val share: String, val directory: String, val configVersion: Long)
/** fileId: server object identity that survives close/reopen and a same-directory rename (STABLE_FILE_ID).
 *  NOT the SMB2 CREATE response FileId: that is a per-open handle id, not a stable object id across close/reopen.
 *  Candidate only after per-NAS PoC: FileInternalInformation.IndexNumber + volume id (+ generation where offered).
 *  version: fileId + change markers (size, LastWriteTime, ...) for the user-confirmed replace snapshot. */
data class RemoteIdentity(val fileId: String, val version: String)

enum class RemoteCapability { EXCLUSIVE_CREATE, NO_REPLACE_RENAME, READ_BACK, STABLE_FILE_ID, GUARDED_REPLACE }
val REQUIRED_CAPABILITIES = setOf(RemoteCapability.EXCLUSIVE_CREATE, RemoteCapability.NO_REPLACE_RENAME,
    RemoteCapability.READ_BACK, RemoteCapability.STABLE_FILE_ID)
enum class RenameResult { DONE, TARGET_EXISTS }
enum class ReplaceResult { REPLACED, TARGET_CHANGED, UNSUPPORTED }

/**
 * Bound to one TargetSnapshot. SMB adapter NOT implemented; PoC mapping candidates (unverified per NAS): exclusive
 * create = SMB2 CREATE with FILE_CREATE disposition; no-replace rename = FileRenameInformation, ReplaceIfExists=false.
 * Forbidden: FILE_OVERWRITE_IF on the final name, delete-then-write, stat()+rename(replace=true) as "safe replace".
 */
interface RemoteTargetPort {
    val capabilities: Set<RemoteCapability>
    /** Fails (IOException) if [partName] exists. Creates exclusively, writes all bytes of the local staged file,
     *  flushes, queries the identity ON THAT SAME OPEN HANDLE, closes, returns it. Never "claim by path" afterwards:
     *  between close and a later lookup another client could have replaced the name. If the response is lost the file
     *  is an unknown orphan: it is never deleted, and the next attempt uses a fresh part name. */
    fun createExclusiveAndWrite(partName: String, staged: StagedJpeg): RemoteIdentity
    fun readBack(name: String): Fingerprint?          // full read + SHA-256; null = absent
    fun identity(name: String): RemoteIdentity?        // null = absent
    fun renameNoReplace(from: String, to: String): RenameResult
    /** One server-guarded operation replacing [target] by [part] only if target is still [expected]. Adapters that
     *  cannot guarantee this must not advertise GUARDED_REPLACE and must return UNSUPPORTED without touching anything. */
    fun replaceIfStill(part: String, target: String, expected: RemoteIdentity): ReplaceResult
    /** Opens [partName], deletes it only if its fileId on that open handle == [expectedFileId]; otherwise no-op. */
    fun deleteOwnPart(partName: String, expectedFileId: String)
}

enum class ItemState { QUEUED, STAGED, TRANSFERRING, CONFLICT_WAITING, SUCCEEDED, COMMITTED_TIME_UNKNOWN,
    RECONCILIATION_REQUIRED, FAILED, SKIPPED }
enum class CommitPhase { NONE, PART_VERIFIED, RENAME_ISSUED, COMMITTED }

data class UploadItem(
    val id: String, val photoId: String, val photoRevision: Long, val target: TargetSnapshot,
    val plannedName: String,                 // fixed at local management time, copied into the job
    val finalOutputName: String,             // = plannedName unless the user chose the CRC rename
    val staged: StagedJpeg?,                 // frozen bytes; every retry reuses them
    val state: ItemState, val phase: CommitPhase = CommitPhase.NONE,
    val attempt: Int = 0, val partFileId: String? = null,     // ownership proof of the current part
    val crcRenamed: Boolean = false, val conflictSeen: RemoteIdentity? = null,
    val replaceUnsupported: Boolean = false, val note: String? = null,
) {
    val partName: String get() = ".sd-$id-$attempt.part"   // independent of the final name: survives a CRC rename
}

data class UploadReceipt(val itemId: String, val photoId: String, val photoRevision: Long, val target: TargetSnapshot,
                         val outputName: String, val fingerprint: Fingerprint, val uploadedAt: Instant?)

/**
 * Room side. NOT implemented. Adapter preconditions (not shown here): each item is advanced by at most one worker at a
 * time (single flight, e.g. unique WorkManager work per item); the UPLOAD lease row carries holder_ref = item id and a
 * fencing epoch with an expiry; every write below is a conditional UPDATE on (holder_ref, epoch) and throws a
 * non-IOException (worker stops, nothing is retried by it) when a stale worker was fenced out.
 */
interface UploadStorePort {
    fun save(item: UploadItem)
    fun load(itemId: String): UploadItem              // latest persisted row
    /** ONE transaction: receipt row + item terminal state (phase COMMITTED). */
    fun saveReceipt(item: UploadItem, receipt: UploadReceipt)
    /** Separate, later transaction: photo -> ARCHIVED, retention_from = receipt.uploadedAt (NULL when unknown).
     *  If it fails, startup re-runs it for every receipt whose photo is not yet archived. */
    fun archiveAfterReceipt(receipt: UploadReceipt)
    /** photo.revision == [revision] AND the UPLOAD lease is held with holder_ref == [itemId] at this worker's epoch. */
    fun photoStillFrozen(itemId: String, photoId: String, revision: Long): Boolean
    fun stagedIntact(staged: StagedJpeg): Boolean     // local re-hash of the frozen staged file
}

sealed interface ConflictDecision {
    data object RenameWithCrc32 : ConflictDecision
    data class Replace(val confirmedRemote: RemoteIdentity) : ConflictDecision   // the snapshot the user looked at
    data object Skip : ConflictDecision
}

/** Issued by the foreground unlocked UI, bound to the lock epoch; any re-lock invalidates it. */
class UnlockedUserGesture(val lockEpoch: Long, val at: Instant)
fun interface GestureValidator { fun isCurrent(g: UnlockedUserGesture): Boolean }

class UploadCommitter(
    private val remote: RemoteTargetPort, private val store: UploadStorePort,
    private val gestures: GestureValidator, private val clock: Clock,
) {
    /** Advances one item without any user decision. Cancellation propagates and is never mapped to success. */
    fun advance(start: UploadItem): UploadItem {
        val terminal = setOf(ItemState.SUCCEEDED, ItemState.COMMITTED_TIME_UNKNOWN, ItemState.RECONCILIATION_REQUIRED,
            ItemState.SKIPPED, ItemState.CONFLICT_WAITING)
        if (start.state in terminal) return start
        val staged = preflight(start) ?: return store.load(start.id)
        return guarded(start) {
            when {
                start.phase == CommitPhase.RENAME_ISSUED -> recoverAfterRenameIssued(start, staged)
                start.phase == CommitPhase.NONE && remote.identity(start.finalOutputName) != null -> toConflict(start)
                else -> verifiedPart(start, staged)?.let(::commitNoReplace) ?: fail(start, "read-back mismatch")
            }
        }
    }

    /** Only a CURRENT user gesture answers a conflict; there is no default, timeout or background answer. */
    fun decide(item: UploadItem, decision: ConflictDecision, gesture: UnlockedUserGesture): UploadItem {
        if (item.state != ItemState.CONFLICT_WAITING || !gestures.isCurrent(gesture)) return item   // stale: ignored
        val staged = preflight(item) ?: return store.load(item.id)
        return guarded(item) {
            when (decision) {
                ConflictDecision.RenameWithCrc32 ->
                    if (item.crcRenamed) save(item.copy(note = "CRC name also exists; choose replace or skip"))
                    else advance(save(item.copy(finalOutputName = crcName(item.plannedName, staged.crc32), crcRenamed = true,
                        state = ItemState.STAGED, conflictSeen = null, note = "user rename at ${gesture.at}")))
                is ConflictDecision.Replace -> replace(item, staged, decision.confirmedRemote)
                ConflictDecision.Skip -> {
                    item.partFileId?.let { remote.deleteOwnPart(item.partName, it) }
                    save(item.copy(state = ItemState.SKIPPED))
                }
            }
        }
    }

    /** Fail closed before touching the server: capabilities, frozen revision/lease, intact staged bytes. */
    private fun preflight(item: UploadItem): StagedJpeg? {
        val missing = REQUIRED_CAPABILITIES - remote.capabilities
        val why = when {
            missing.isNotEmpty() -> "adapter lacks $missing"
            item.staged == null -> "not staged"
            !store.photoStillFrozen(item.id, item.photoId, item.photoRevision) -> "photo revision/lease changed"
            !store.stagedIntact(item.staged) -> "staged JPEG missing/changed; not regenerated silently"
            else -> return item.staged
        }
        fail(item, why)
        return null
    }

    private fun replace(item: UploadItem, staged: StagedJpeg, confirmed: RemoteIdentity): UploadItem {
        if (RemoteCapability.GUARDED_REPLACE !in remote.capabilities)
            return save(item.copy(replaceUnsupported = true, note = "server cannot guard replace; old remote kept"))
        if (item.conflictSeen != confirmed) return toConflict(item)          // user saw a stale snapshot: ask again
        val part = verifiedPart(item, staged) ?: return fail(item, "read-back mismatch")
        val issued = save(part.copy(phase = CommitPhase.RENAME_ISSUED))
        return when (remote.replaceIfStill(issued.partName, issued.finalOutputName, confirmed)) {
            ReplaceResult.REPLACED -> succeed(issued, clock.instant())
            ReplaceResult.TARGET_CHANGED -> toConflict(issued.copy(phase = CommitPhase.PART_VERIFIED))
            ReplaceResult.UNSUPPORTED -> save(issued.copy(phase = CommitPhase.PART_VERIFIED, state = ItemState.CONFLICT_WAITING,
                replaceUnsupported = true, note = "replace refused by adapter; old remote kept"))
        }
    }

    /** Exclusive part in a fresh attempt name -> persist the fileId returned by the creating handle -> full read-back
     *  SHA-256 + length. A lost create response leaves partFileId null: that file is never deleted (unknown owner). */
    private fun verifiedPart(item: UploadItem, staged: StagedJpeg): UploadItem? {
        val ownId = item.partFileId
        if (item.phase == CommitPhase.PART_VERIFIED && ownId != null &&
            remote.identity(item.partName)?.fileId == ownId && remote.readBack(item.partName) == staged.fingerprint) return item
        ownId?.let { remote.deleteOwnPart(item.partName, it) }             // only a part proven to be ours
        val t = save(item.copy(state = ItemState.TRANSFERRING, phase = CommitPhase.NONE, attempt = item.attempt + 1, partFileId = null))
        val owned = save(t.copy(partFileId = remote.createExclusiveAndWrite(t.partName, staged).fileId))
        if (remote.readBack(owned.partName) != staged.fingerprint) {
            remote.deleteOwnPart(owned.partName, requireNotNull(owned.partFileId)); return null
        }
        return save(owned.copy(phase = CommitPhase.PART_VERIFIED))
    }

    private fun commitNoReplace(verified: UploadItem): UploadItem {
        val issued = save(verified.copy(phase = CommitPhase.RENAME_ISSUED))  // persisted BEFORE the remote rename
        return when (remote.renameNoReplace(issued.partName, issued.finalOutputName)) {
            RenameResult.DONE -> succeed(issued, clock.instant())            // uploadedAt = verified + committed
            RenameResult.TARGET_EXISTS -> toConflict(issued.copy(phase = CommitPhase.PART_VERIFIED))
        }
    }

    /**
     * Outcome of the last rename/replace is unknown (crash, lost ack, receipt write failed). Ownership is proven only
     * if the final name now carries OUR part's fileId AND our content; a same-hash file alone proves nothing.
     */
    private fun recoverAfterRenameIssued(item: UploadItem, staged: StagedJpeg): UploadItem {
        val partPresent = remote.identity(item.partName) != null
        val final = remote.identity(item.finalOutputName)
        return when {
            partPresent && final == null -> verifiedPart(item.copy(phase = CommitPhase.PART_VERIFIED), staged)
                ?.let(::commitNoReplace) ?: fail(item, "read-back mismatch")
            partPresent -> toConflict(item.copy(phase = CommitPhase.PART_VERIFIED))   // someone else owns the name
            final != null && final.fileId == item.partFileId && remote.readBack(item.finalOutputName) == staged.fingerprint ->
                succeed(item, uploadedAt = null)       // ours, but the exact success instant is unprovable
            else -> save(item.copy(state = ItemState.RECONCILIATION_REQUIRED,
                note = "cannot prove the final file is ours; no archive, no expiry; user review"))
        }
    }

    private fun succeed(item: UploadItem, uploadedAt: Instant?): UploadItem {
        val staged = requireNotNull(item.staged)
        val done = item.copy(phase = CommitPhase.COMMITTED,
            state = if (uploadedAt != null) ItemState.SUCCEEDED else ItemState.COMMITTED_TIME_UNKNOWN)
        val receipt = UploadReceipt(item.id, item.photoId, item.photoRevision, item.target, item.finalOutputName,
            staged.fingerprint, uploadedAt)
        store.saveReceipt(done, receipt)           // durable success record first ...
        store.archiveAfterReceipt(receipt)         // ... archive only afterwards
        return done
    }

    private fun toConflict(item: UploadItem) =
        save(item.copy(state = ItemState.CONFLICT_WAITING, conflictSeen = remote.identity(item.finalOutputName)))

    private fun fail(item: UploadItem, why: String) = save(item.copy(state = ItemState.FAILED, note = why))
    private fun save(item: UploadItem): UploadItem = item.also(store::save)

    /** IOException = retryable failure recorded on the LATEST persisted row: its phase is never rolled back, and a
     *  row that already reached COMMITTED is never downgraded. */
    private inline fun guarded(item: UploadItem, block: () -> UploadItem): UploadItem = try {
        block()
    } catch (c: CancellationException) {
        throw c                                    // never swallowed, never "success"
    } catch (io: IOException) {
        val latest = store.load(item.id)
        if (latest.phase == CommitPhase.COMMITTED) latest
        else save(latest.copy(state = ItemState.FAILED, note = "io: ${io.javaClass.simpleName}"))
    }

    companion object {
        /** stem(plannedName) + "-" + crc32 + ".jpg". Always derived from plannedName, so it can never stack. */
        fun crcName(plannedName: String, crc32: String): String {
            require(Regex("[0-9a-f]{8}").matches(crc32)) { "crc32 must be 8 lower-case hex digits" }
            require(plannedName.endsWith(".jpg")) { "planned names end with .jpg" }
            return plannedName.removeSuffix(".jpg") + "-" + crc32 + ".jpg"
        }
    }
}
