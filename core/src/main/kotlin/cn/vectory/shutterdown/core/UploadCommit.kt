// SPDX-License-Identifier: GPL-3.0-only
// Adapted from the reference algorithms under docs/reference-code; platform ports remain capability-gated.
package cn.vectory.shutterdown.core

import java.io.IOException
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.zip.CRC32

data class Fingerprint(val sha256: String, val length: Long)                 // the ONLY content-identity check
data class StagedJpeg(val localName: String, val fingerprint: Fingerprint, val crc32: String) {  // crc32: naming only
    companion object {
        /** Files rendered with the capture-time EXIF allowlist carry this name suffix; older renders lack it. */
        const val CAPTURE_TIME_FORMAT_SUFFIX = "-exif.jpg"
    }

    /** False for staged JPEGs rendered by versions before the 2026-12-13 capture-time EXIF ruling. */
    val hasCaptureTimeFormat: Boolean get() = localName.endsWith(CAPTURE_TIME_FORMAT_SUFFIX)
}

object Digests {
    fun fingerprint(bytes: ByteArray) = Fingerprint(
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(Locale.ROOT, it) },
        bytes.size.toLong())
    fun fingerprint(input: java.io.InputStream, checkpoint: () -> Unit): Fingerprint {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var length = 0L
        while (true) {
            checkpoint()
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) throw IOException("digest read made no progress")
            hash.update(buffer, 0, read)
            length = Math.addExact(length, read.toLong())
        }
        checkpoint()
        return Fingerprint(hash.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }, length)
    }

    /** CRC-32/IEEE (java.util.zip.CRC32), unsigned, 8 lower-case hex digits, zero padded. */
    fun crc32Hex(bytes: ByteArray): String = "%08x".format(Locale.ROOT, CRC32().apply { update(bytes) }.value)
}

/** Endpoint frozen into a job at creation time: the job always talks to THIS host/port/user, never the
 *  current server row. Null = legacy snapshot without a frozen endpoint (tests / pre-existing rows). */
data class FrozenEndpoint(val host: String, val port: Int, val username: String, val domain: String?)

data class TargetSnapshot(
    val serverId: String,
    val share: String,
    val directory: String,
    val configVersion: Long,
    val endpoint: FrozenEndpoint? = null,
)
/** fileId: server object identity that survives close/reopen and a same-directory rename (STABLE_FILE_ID).
 *  NOT the SMB2 CREATE response FileId: that is a per-open handle id, not a stable object id across close/reopen.
 *  Real-adapter realization: volume serial number + FileInternalInformation.IndexNumber; surviving rename is a
 *  2026-11 user-ruled DESIGN PREMISE the recovery paths are built on (per-NAS confirmation carried by the user's
 *  own trial — see SmbRemoteTarget's KDoc).
 *  version: fileId + change markers (size, LastWriteTime, ...) for the user-confirmed replace snapshot.
 *  sizeBytes/lastWriteEpochMs (2026-11-05): optional presentation fields so the replace-confirmation copy
 *  can show what the user actually saw; parsed back as null on legacy rows, null on adapters that don't
 *  provide them. Equality keys ONLY on fileId+version (explicit equals/hashCode override,
 *  2026-11-05)：sizeBytes/lastWriteEpochMs 是展示字段，绝不参与身份比较——升级前入库的
 *  conflictSeen 行读回 size=null，与新适配器刚读出的带 size 身份比较必须相等，否则首次"替换"
 *  必误报快照已变（SmbRemoteTarget Guard2 与 UploadCommitter.replace 的 stale 判定都走本 equals）。 */
data class RemoteIdentity(
    val fileId: String,
    val version: String,
    val sizeBytes: Long? = null,
    val lastWriteEpochMs: Long? = null,
) {
    /** 身份 = fileId + version；展示字段（sizeBytes/lastWriteEpochMs）不参与（含 copy/持久化往返差异）。 */
    override fun equals(other: Any?): Boolean =
        other is RemoteIdentity && other.fileId == fileId && other.version == version

    override fun hashCode(): Int = 31 * fileId.hashCode() + version.hashCode()
}

enum class RemoteCapability { EXCLUSIVE_CREATE, NO_REPLACE_RENAME, READ_BACK, STABLE_FILE_ID, GUARDED_REPLACE }
val REQUIRED_CAPABILITIES = setOf(RemoteCapability.EXCLUSIVE_CREATE, RemoteCapability.NO_REPLACE_RENAME,
    RemoteCapability.READ_BACK, RemoteCapability.STABLE_FILE_ID)
enum class RenameResult { DONE, TARGET_EXISTS }
enum class ReplaceResult { REPLACED, TARGET_CHANGED, UNSUPPORTED }

/**
 * Bound to one TargetSnapshot. SMB adapter mapping: exclusive create = SMB2 CREATE with FILE_CREATE
 * disposition; no-replace rename = FileRenameInformation, ReplaceIfExists=false. Forbidden as an
 * UNGUARDED "safe replace": FILE_OVERWRITE_IF on the final name, delete-then-write, stat()+rename
 * without the guard. A replace-rename (ReplaceIfExists=true) is permitted ONLY as the atomic commit
 * step of [replaceIfStill] after the part-identity, staged-fingerprint and target-identity guards.
 */
interface RemoteTargetPort {
    val capabilities: Set<RemoteCapability>
    /** Fails (IOException) if [partName] exists. Creates exclusively, writes all bytes of the local staged file,
     *  flushes, queries the identity ON THAT SAME OPEN HANDLE, closes, returns it. Never "claim by path" afterwards:
     *  between close and a later lookup another client could have replaced the name. If the response is lost the file
     *  is an unknown orphan: it is never deleted, and the next attempt uses a fresh part name. */
    fun createExclusiveAndWrite(partName: String, staged: StagedJpeg): RemoteIdentity
    /** Reports acknowledged bytes divided by the staged byte count during the write. */
    fun createExclusiveAndWrite(
        partName: String,
        staged: StagedJpeg,
        onProgress: (Double) -> Unit,
    ): RemoteIdentity = createExclusiveAndWrite(partName, staged)
    fun readBack(name: String): Fingerprint?          // full read + SHA-256; null = absent
    fun readBack(name: String, checkpoint: () -> Unit): Fingerprint? {
        checkpoint()
        return readBack(name)
    }
    /** Identity and content must be proven on the same write-excluding open object. */
    fun proveIdentityAndFingerprint(name: String, fileId: String, fingerprint: Fingerprint): Boolean
    fun identity(name: String): RemoteIdentity?        // null = absent
    /** Proves the part identity and bytes on a write-excluding handle, then renames through that handle. */
    fun renameNoReplace(from: String, to: String, expectedPartFileId: String, fingerprint: Fingerprint): RenameResult
    /** Safe two-phase replace of [target] by [part], committed by ONE atomic server operation (a replace-rename).
     *  The adapter MUST, in order: (1) open [part] and verify its fileId on that handle == [expectedPartFileId] and
     *  its full bytes' fingerprint == [stagedFingerprint] (any mismatch = IOException, never REPLACED);
     *  (2) re-read [target]'s identity — it must still equal [expected] or return TARGET_CHANGED touching nothing;
     *  (3) atomically move [part] onto [target] (crash before ⇒ old target intact + part present; crash after ⇒ new
     *  content complete at [target]); (4) re-open the final path and verify fileId == [expectedPartFileId] (the part
     *  object survives the rename) and content == [stagedFingerprint], else IOException. Because the commit is a
     *  rename of the part object, the final file's fileId EQUALS the part's fileId (this is what makes the lost-ACK
     *  recovery and the receipt's remote id provable). Adapters that cannot guarantee this must not advertise
     *  GUARDED_REPLACE and must return UNSUPPORTED without touching anything.
     *
     *  DESIGN PREMISE — accepted residual window (2026-11-03; treated exactly like the
     *  fileId premise): between (2) and (3) there is a millisecond~network-level window in which another
     *  writer's UNCONFIRMED new version of the target can be overwritten by the commit. The check in (2)
     *  is "as of the last check", not a compare-and-swap — SMB without leases offers nothing stronger,
     *  and callers must disclose this in the replace confirm text ("覆盖以最后检查时刻为准…"). Adapters
     *  that CAN close the window (true CAS) may do so; this contract does not require it.
     *
     *  SUCCESS CONTRACT — proof bound to the opened object (design premise, same ruling): in step (4) the
     *  adapter re-opens the final path; if a third party renames that object AWAY after the proof open
     *  resolved, the proof still passes on the handle's object (SMB handles bind the object they opened)
     *  and REPLACED is returned as TERMINAL success. Callers receipt and archive immediately
     *  (UploadCommitter: SUCCEEDED) and never run a later path-based recovery for a REPLACED item — the
     *  returned proof attests the object that was open at proof time (its fileId == the part's fileId),
     *  not a continuing guarantee on the path. The part-side complement is REQUIRED, not adjudicated:
     *  between (1) and (3) the verified part object must not be mutable in place (single handle with
     *  write-excluding share mode); adapters that cannot offer both must not advertise GUARDED_REPLACE. */
    fun replaceIfStill(part: String, expectedPartFileId: String, target: String, expected: RemoteIdentity,
        stagedFingerprint: Fingerprint): ReplaceResult
    /** Opens [partName], deletes it only if its fileId on that open handle == [expectedFileId]; otherwise no-op. */
    fun deleteOwnPart(partName: String, expectedFileId: String)
}

enum class ItemState { QUEUED, STAGED, TRANSFERRING, CONFLICT_WAITING, SUCCEEDED, COMMITTED_TIME_UNKNOWN,
    RECONCILIATION_REQUIRED, FAILED, SKIPPED }
enum class CommitPhase { NONE, PART_VERIFIED, RENAME_ISSUED, COMMITTED }

data class RemotePartResidue(val name: String, val target: TargetSnapshot)

data class UploadItem(
    val id: String, val photoId: String, val photoRevision: Long, val target: TargetSnapshot,
    val plannedName: String,                 // fixed at local management time, copied into the job
    val finalOutputName: String,             // = plannedName unless the user chose the CRC rename
    val staged: StagedJpeg?,                 // frozen bytes; every retry reuses them
    val state: ItemState, val phase: CommitPhase = CommitPhase.NONE,
    val attempt: Int = 0, val partFileId: String? = null,     // ownership proof of the current part
    val crcRenamed: Boolean = false, val conflictSeen: RemoteIdentity? = null,
    val replaceUnsupported: Boolean = false, val note: String? = null,
    /** Content fingerprint of the conflicting final name, taken when the conflict snapshot [conflictSeen]
     *  was recorded. The replace path re-reads the name and re-confirms against it, so a remote that changed
     *  during the user's decision window is never silently overwritten (adapters without READ_BACK keep null). */
    val conflictFingerprint: Fingerprint? = null,
    /** Actual destination used for this remote attempt and its associated evidence. */
    val attemptTarget: TargetSnapshot? = null,
    /** The staged path and expected bytes are journaled before CREATE_NEW. */
    val stagePending: Boolean = false,
    val partCreationPending: Boolean = false,
    val unownedParts: List<RemotePartResidue> = emptyList(),
    val leaseEpoch: Long = 0,
    val journalVersion: Long = 0,
    val persistedPhase: CommitPhase = phase,
) {
    val partName: String get() = ".sd-$id-$attempt.part"   // independent of the final name: survives a CRC rename
}

data class UploadReceipt(val itemId: String, val photoId: String, val photoRevision: Long, val target: TargetSnapshot,
                         val outputName: String, val fingerprint: Fingerprint, val uploadedAt: Instant?, val leaseEpoch: Long = 0)

class UploadFencedException : IllegalStateException("upload item lease or journal changed")

/** Durable upload journal. Writes belong to the lease epoch and previously observed journal in [UploadItem]. */
interface UploadStorePort {
    fun save(item: UploadItem): UploadItem
    fun load(itemId: String): UploadItem
    /** Atomically records the receipt and COMMITTED state. */
    fun saveReceipt(item: UploadItem, receipt: UploadReceipt): UploadItem
    /** Verifies the persisted receipt and lease before archiving or queuing cleanup. */
    fun archiveAfterReceipt(receipt: UploadReceipt)
    fun photoStillFrozen(item: UploadItem): Boolean
    fun stagedIntact(staged: StagedJpeg): Boolean     // local re-hash of the frozen staged file
}

sealed interface ConflictDecision {
    data object RenameWithCrc32 : ConflictDecision
    data class Replace(val confirmedRemote: RemoteIdentity) : ConflictDecision   // the snapshot the user looked at
    data object Skip : ConflictDecision
}

/** Issued by the foreground unlocked UI, bound to the lock epoch; any re-lock invalidates it. */
class UnlockedUserGesture(
    val lockEpoch: Long,
    val at: Instant,
    internal val sessionNonce: Any = Any(),
)
fun interface GestureValidator { fun isCurrent(g: UnlockedUserGesture): Boolean }

class UploadCommitter(
    private val remote: RemoteTargetPort, private val store: UploadStorePort,
    private val gestures: GestureValidator, private val clock: Clock,
    private val checkpoint: () -> Unit = {},
) {
    /** Advances one item without any user decision. Cancellation propagates and is never mapped to success. */
    fun advance(start: UploadItem, onWriteProgress: (Double) -> Unit = {}): UploadItem {
        val terminal = setOf(ItemState.SUCCEEDED, ItemState.COMMITTED_TIME_UNKNOWN, ItemState.RECONCILIATION_REQUIRED,
            ItemState.SKIPPED, ItemState.CONFLICT_WAITING)
        if (start.state in terminal) return start
        if (start.phase == CommitPhase.RENAME_ISSUED &&
            (start.staged == null || !store.stagedIntact(start.staged))) return requireReconciliation(start)
        val staged = preflight(start) ?: return store.load(start.id)
        return guarded(start) {
            when {
                start.phase == CommitPhase.RENAME_ISSUED -> recoverAfterRenameIssued(start, staged)
                start.phase == CommitPhase.NONE && remote.identity(start.finalOutputName) != null -> toConflict(start)
                else -> verifiedPart(start, staged, onWriteProgress)?.let(::commitNoReplace) ?: store.load(start.id)
            }
        }
    }

    /** S12 "recheck": re-runs the ownership/content proof for a RECONCILIATION_REQUIRED item. The caller
     *  must hold the UPLOAD lease (re-acquired) before invoking. Never claims ownership by hash alone. */
    fun reconcile(item: UploadItem): UploadItem {
        if (item.state != ItemState.RECONCILIATION_REQUIRED || item.phase != CommitPhase.RENAME_ISSUED) return item
        val staged = item.staged ?: return item
        if (!store.photoStillFrozen(item) ||
            !remote.capabilities.containsAll(REQUIRED_CAPABILITIES)) return item
        return guarded(item) {
            if (store.stagedIntact(staged)) recoverAfterRenameIssued(item, staged)
            else if (item.partFileId != null &&
                remote.proveIdentityAndFingerprint(item.finalOutputName, item.partFileId, staged.fingerprint)
            ) succeed(item, uploadedAt = null)
            else item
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
                        state = ItemState.STAGED, conflictSeen = null, conflictFingerprint = null, note = "user rename at ${gesture.at}")))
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
            !item.staged.hasCaptureTimeFormat && item.phase != CommitPhase.RENAME_ISSUED ->
                "staged JPEG predates capture-time EXIF; regenerate before commit"
            !store.photoStillFrozen(item) -> "photo revision/lease changed"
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
        val decisionFingerprint = item.conflictFingerprint
        if (decisionFingerprint == null || remote.readBack(item.finalOutputName, checkpoint) != decisionFingerprint)
            return toConflict(item)      // content changed inside the decision window: re-confirm, never overwrite
        val part = verifiedPart(item, staged) ?: return store.load(item.id)
        val issued = save(part.copy(phase = CommitPhase.RENAME_ISSUED))
        requireFrozen(issued)
        return when (
            remote.replaceIfStill(
                issued.partName, requireNotNull(issued.partFileId, { "replace requires a proven part id" }),
                issued.finalOutputName, confirmed, staged.fingerprint,
            )
        ) {
            ReplaceResult.REPLACED -> succeed(issued, clock.instant())
            ReplaceResult.TARGET_CHANGED -> toConflict(issued.copy(phase = CommitPhase.PART_VERIFIED))
            ReplaceResult.UNSUPPORTED -> save(issued.copy(phase = CommitPhase.PART_VERIFIED, state = ItemState.CONFLICT_WAITING,
                replaceUnsupported = true, note = "replace refused by adapter; old remote kept"))
        }
    }

    /** Exclusive part in a fresh attempt name -> persist the fileId returned by the creating handle -> full read-back
     *  SHA-256 + length. A lost create response leaves partFileId null: that file is never deleted (unknown owner). */
    private fun verifiedPart(
        item: UploadItem,
        staged: StagedJpeg,
        onWriteProgress: (Double) -> Unit = {},
    ): UploadItem? {
        val ownId = item.partFileId
        if (item.phase == CommitPhase.PART_VERIFIED && ownId != null &&
            remote.proveIdentityAndFingerprint(item.partName, ownId, staged.fingerprint)) return item
        if (ownId != null) {
            requireFrozen(item)
            try {
                remote.deleteOwnPart(item.partName, ownId)
            } catch (_: RemotePartAbsentIOException) {
                // Confirmed absent at this destination. A path/share error still propagates.
            } catch (_: RemotePartOwnershipMismatchException) {
                requireReconciliation(item)
                return null
            }
        }
        val unowned = item.attemptTarget?.takeIf { item.partCreationPending }
            ?.let { item.unownedParts + RemotePartResidue(item.partName, it) } ?: item.unownedParts
        val t = save(item.copy(state = ItemState.TRANSFERRING, phase = CommitPhase.NONE,
            attempt = Math.addExact(item.attempt, 1), partFileId = null, partCreationPending = true, unownedParts = unowned))
        requireFrozen(t)
        val owned = save(t.copy(
            partFileId = remote.createExclusiveAndWrite(t.partName, staged, onWriteProgress).fileId,
            partCreationPending = false,
        ))
        onWriteProgress(1.0)
        if (remote.readBack(owned.partName) != staged.fingerprint) {
            try {
                remote.deleteOwnPart(owned.partName, requireNotNull(owned.partFileId))
            } catch (_: RemotePartAbsentIOException) {
                // Confirmed absent.
            } catch (_: RemotePartOwnershipMismatchException) {
                requireReconciliation(owned)
                return null
            }
            fail(owned.copy(partFileId = null), "read-back mismatch")
            return null
        }
        return save(owned.copy(phase = CommitPhase.PART_VERIFIED))
    }

    private fun commitNoReplace(verified: UploadItem): UploadItem {
        val issued = save(verified.copy(phase = CommitPhase.RENAME_ISSUED))  // persisted BEFORE the remote rename
        requireFrozen(issued)
        val fileId = requireNotNull(issued.partFileId)
        val fingerprint = requireNotNull(issued.staged).fingerprint
        return when (remote.renameNoReplace(issued.partName, issued.finalOutputName, fileId, fingerprint)) {
            RenameResult.DONE ->
                if (remote.proveIdentityAndFingerprint(issued.finalOutputName, fileId, fingerprint))
                    succeed(issued, clock.instant())
                else fail(issued, "commit verify: final identity or content mismatch")
            RenameResult.TARGET_EXISTS -> toConflict(issued.copy(phase = CommitPhase.PART_VERIFIED))
        }
    }

    /**
     * Outcome of the last rename/replace is unknown (crash, lost ack, receipt write failed). Ownership is proven only
     * if the final name now carries OUR part's fileId AND our content; a same-hash file alone proves nothing.
     */
    private fun recoverAfterRenameIssued(item: UploadItem, staged: StagedJpeg): UploadItem {
        val partPresent = item.partFileId != null &&
            remote.proveIdentityAndFingerprint(item.partName, item.partFileId, staged.fingerprint)
        val final = remote.identity(item.finalOutputName)
        return when {
            partPresent && final == null -> verifiedPart(item.copy(phase = CommitPhase.PART_VERIFIED), staged)
                ?.let(::commitNoReplace) ?: store.load(item.id)
            partPresent -> toConflict(item.copy(phase = CommitPhase.PART_VERIFIED))   // someone else owns the name
            item.partFileId != null && remote.proveIdentityAndFingerprint(item.finalOutputName, item.partFileId, staged.fingerprint) ->
                succeed(item, uploadedAt = null)       // ours, but the exact success instant is unprovable
            else -> save(item.copy(state = ItemState.RECONCILIATION_REQUIRED,
                note = "提交结果未确认；不归档、不设期限，留人工核对"))
        }
    }

    private fun requireReconciliation(item: UploadItem) = save(item.copy(
        state = ItemState.RECONCILIATION_REQUIRED, note = "提交结果未确认；不归档、不设期限，留人工核对",
    ))

    private fun succeed(item: UploadItem, uploadedAt: Instant?): UploadItem {
        val staged = requireNotNull(item.staged)
        val done = item.copy(phase = CommitPhase.COMMITTED,
            state = if (uploadedAt != null) ItemState.SUCCEEDED else ItemState.COMMITTED_TIME_UNKNOWN)
        val receipt = UploadReceipt(item.id, item.photoId, item.photoRevision, item.attemptTarget ?: item.target, item.finalOutputName,
            staged.fingerprint, uploadedAt, item.leaseEpoch)
        val committed = store.saveReceipt(done, receipt) // durable success record first
        store.archiveAfterReceipt(receipt)         // ... archive only afterwards
        return committed
    }

    private fun toConflict(item: UploadItem) =
        save(item.copy(state = ItemState.CONFLICT_WAITING, conflictSeen = remote.identity(item.finalOutputName),
            conflictFingerprint = remote.readBack(item.finalOutputName, checkpoint)))

    private fun requireFrozen(item: UploadItem) {
        if (!store.photoStillFrozen(item)) throw UploadFencedException()
    }

    private fun fail(item: UploadItem, why: String) = save(item.copy(state = ItemState.FAILED, note = why))
    private fun save(item: UploadItem): UploadItem = store.save(item)

    /** IOException = retryable failure recorded on the LATEST persisted row: its phase is never rolled back, and a
     *  row that already reached COMMITTED is never downgraded. */
    private inline fun guarded(item: UploadItem, block: () -> UploadItem): UploadItem = try {
        block()
    } catch (c: CancellationException) {
        throw c                                    // never swallowed, never "success"
    } catch (io: IOException) {
        OpDebugLog.record(OpDebugCategory.NETWORK, "提交阶段 IO 失败 item=${item.id}", io)
        val latest = store.load(item.id)
        if (latest.leaseEpoch != item.leaseEpoch) throw UploadFencedException()
        if (latest.phase == CommitPhase.COMMITTED || latest.state == ItemState.RECONCILIATION_REQUIRED) latest
        else if (item.phase == CommitPhase.RENAME_ISSUED && latest.phase == CommitPhase.RENAME_ISSUED)
            requireReconciliation(latest)
        else {
            val prefix = if (io is RemoteServerRejectionIOException) "remote rejected" else "io"
            save(latest.copy(state = ItemState.FAILED, note = failureNote(prefix, io)))
        }
    }

    companion object {
        /**
         * 2026-11-05：note 格式改为 `prefix: SimpleClass | message`——
         * 类名段与自由文本 message 以 " | " 分隔，classifyUploadFailure 只取分隔符前的受控段，
         * message 自由文本里的类名子串（如 QuotaFault message 含 "AuthFault"）不再误分类。
         * message 先单行化，再经 OpDebugLog.redactLine 统一脱敏（smbj 认证失败带 NAS 用户名；
         * 脱敏为保守策略：认证行保留到 `failed for '` 前缀 + `<redacted>`，丢弃行内其余内容），
         * 最后截断到 200 字符——note 进 Room upload_item.note TEXT 列。无 message 时无分隔符
         * （整条均为受控段，旧受控 note 亦无分隔符，分类口径一致）。
         */
        fun failureNote(prefix: String, error: Throwable): String {
            val singleLine = error.message
                ?.replace(Regex("[\\r\\n]+"), " ")
                ?.let { OpDebugLog.redactLine("$prefix: ${error.javaClass.simpleName} | $it") }
                ?: "$prefix: ${error.javaClass.simpleName}"
            return singleLine.take(200)
        }

        /** stem(plannedName) + "-" + crc32 + ".jpg". Always derived from plannedName, so it can never stack. */
        fun crcName(plannedName: String, crc32: String): String {
            require(Regex("[0-9a-f]{8}").matches(crc32)) { "crc32 must be 8 lower-case hex digits" }
            require(plannedName.endsWith(".jpg")) { "planned names end with .jpg" }
            return plannedName.removeSuffix(".jpg") + "-" + crc32 + ".jpg"
        }
    }
}
