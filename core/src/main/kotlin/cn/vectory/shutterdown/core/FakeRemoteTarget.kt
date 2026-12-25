// SPDX-License-Identifier: GPL-3.0-only
// M2 Fake SMB remote: in-process directory tree with configurable fault injection. Debug/tests only — never a real network.
package cn.vectory.shutterdown.core

import java.io.IOException

/**
 * Injectable Fake-remote faults; classified by [classifyUploadFailure] via class-name patterns.
 * 2026-11-04：typed fault 构造支持可选 message/cause——真实适配器（SmbFaults.classify）包装
 * SMBApiException 时保留 NTSTATUS 与原始 message，否则失败详情只剩类名（"上传失败"无具体原因）。
 * 无参构造保持原默认文案（Fake/既有调用兼容）。
 */
class RemoteAuthFaultIOException(message: String? = null, cause: Throwable? = null) :
    IOException(message ?: "fake remote: auth rejected", cause)
class RemoteShareOrPathFaultIOException(message: String? = null, cause: Throwable? = null) :
    IOException(message ?: "fake remote: share or path missing", cause)
class RemoteQuotaFaultIOException(message: String? = null, cause: Throwable? = null) :
    IOException(message ?: "fake remote: quota exceeded", cause)
class RemoteNetworkFaultIOException(message: String? = null, cause: Throwable? = null) :
    IOException(message ?: "fake remote: network dropped", cause)

class RemoteSharingConflictIOException(message: String, cause: Throwable) : IOException(message, cause)
class RemoteServerRejectionIOException(message: String, cause: Throwable) : IOException(message, cause)

/** Thrown at the decrypt/auth boundary when the server row's configVersion no longer matches the job's
 *  frozen snapshot (2026-11-03): the CURRENT password must never authenticate the
 *  frozen old endpoint. classifyUploadFailure maps it to TARGET_CHANGED. */
class TargetDriftIOException : IOException("server config drifted from the frozen job snapshot")

/** Evidenced EXACT absence of the part NAME (real adapter: NTSTATUS OBJECT_NAME_NOT_FOUND /
 *  NO_SUCH_FILE) — the part is provably not there, so "nothing to clean" is a sound conclusion.
 *  Contrast [RemoteShareOrPathFaultIOException], which ALSO covers unreachable share/parent-path
 *  faults where absence is NOT proven and the part may still exist. classifyUploadFailure maps
 *  this to SHARE_OR_PATH like its sibling (2026-11-03). */
class RemotePartAbsentIOException : IOException("remote: part name absent (exact not-found status)")

/** Evidenced ownership mismatch on [RemoteTargetPort.deleteOwnPart]: the name exists but its fileId
 *  is provably NOT ours, so the file is not our residue and must not block settlement. Kept an
 *  [IllegalStateException] with the historical message; adapters MUST throw this dedicated type so
 *  queue-side cleanup can tell "provably not ours" apart from arbitrary IllegalState bugs. */
class RemotePartOwnershipMismatchException : IllegalStateException("not our part file")

/**
 * In-memory SMB stand-in. `bytesOf` supplies the staged bytes to "transfer" (the port signature carries
 * only [StagedJpeg], matching the real adapter that streams from the local staged file). Seeded files
 * simulate pre-existing conflicts; `.sd-*` leftovers can be listed as orphans.
 */
class FakeRemoteTarget(
    @Volatile override var capabilities: Set<RemoteCapability> = REQUIRED_CAPABILITIES,
    private val quotaBytes: Long = Long.MAX_VALUE,
    private val bytesOf: (StagedJpeg) -> ByteArray,
) : RemoteTargetPort, RemotePreviewSupport {

    class FakeFile(internal val fileId: String, internal val bytes: ByteArray, internal val version: String)

    private val files = LinkedHashMap<String, FakeFile>()
    private var nextId = 0L
    private var usedBytes = 0L

    /** One-shot or persistent fault injection, consumed in call order per operation kind. */
    @Volatile var failNextCreate: IOException? = null
    @Volatile var failNextRename: IOException? = null
    @Volatile var failNextReadBack: IOException? = null
    /** Next create writes corrupt bytes (read-back mismatch path). */
    @Volatile var corruptNextWrite = false

    /** Pre-place a file (e.g. a conflicting same-name upload from another writer). */
    @Synchronized
    fun seed(name: String, bytes: ByteArray) {
        files[name] = FakeFile(newId(), bytes, "seed-0")
        usedBytes += bytes.size
    }

    /** Test hook: pre-place a file with a KNOWN fileId — e.g. our own part re-appeared under the final
     *  name — to drive the S12 recheck/recovery paths deterministically. */
    @Synchronized
    fun seedOwned(name: String, bytes: ByteArray, fileId: String) {
        files[name] = FakeFile(fileId, bytes, "v0")
        usedBytes += bytes.size
    }

    @Synchronized
    fun contains(name: String): Boolean = name in files
    @Synchronized
    fun bytesOf(name: String): ByteArray? = files[name]?.bytes

    /** Test hook: remove a seeded file (simulating another writer replacing the name). */
    @Synchronized
    fun filesRemove(name: String) {
        files.remove(name)?.let { usedBytes -= it.bytes.size }
    }

    /** Part files of unknown ownership, as S10 would list them. */
    @Synchronized
    fun orphanPartNames(): List<String> = files.keys.filter { it.startsWith(".sd-") && it.endsWith(".part") }

    private fun newId() = "fid-${nextId++}"

    private fun quotaRoom(bytes: Int) {
        if (usedBytes + bytes > quotaBytes) throw RemoteQuotaFaultIOException()
    }

    @Synchronized
    override fun createExclusiveAndWrite(partName: String, staged: StagedJpeg): RemoteIdentity {
        failNextCreate?.let { throw it.also { failNextCreate = null } }
        if (partName in files) throw IOException("exclusive create: part already exists")
        val payload = bytesOf(staged)
        quotaRoom(payload.size)
        val stored = if (corruptNextWrite) payload.copyOf().also { corruptNextWrite = false; if (it.isNotEmpty()) it[0] = (it[0].toInt() xor 0x5A).toByte() } else payload
        files[partName] = FakeFile(newId(), stored, "v0")
        usedBytes += stored.size
        return RemoteIdentity(files.getValue(partName).fileId, files.getValue(partName).version)
    }

    @Synchronized
    override fun readBack(name: String): Fingerprint? {
        failNextReadBack?.let { throw it.also { failNextReadBack = null } }
        return files[name]?.let { Digests.fingerprint(it.bytes) }
    }

    @Synchronized
    override fun identity(name: String): RemoteIdentity? =
        files[name]?.let { RemoteIdentity(it.fileId, it.version) }

    @Synchronized
    override fun proveIdentityAndFingerprint(name: String, fileId: String, fingerprint: Fingerprint): Boolean =
        files[name]?.let { it.fileId == fileId && Digests.fingerprint(it.bytes) == fingerprint } == true

    @Synchronized
    override fun renameNoReplace(from: String, to: String, expectedPartFileId: String, fingerprint: Fingerprint): RenameResult {
        failNextRename?.let { throw it.also { failNextRename = null } }
        if (!proveIdentityAndFingerprint(from, expectedPartFileId, fingerprint))
            throw IOException("guarded rename: part identity or content mismatch")
        if (to in files) return RenameResult.TARGET_EXISTS
        val file = files.remove(from) ?: throw RemoteShareOrPathFaultIOException()
        files[to] = file
        return RenameResult.DONE
    }

    @Synchronized
    override fun replaceIfStill(part: String, expectedPartFileId: String, target: String, expected: RemoteIdentity,
        stagedFingerprint: Fingerprint): ReplaceResult {
        if (RemoteCapability.GUARDED_REPLACE !in capabilities) return ReplaceResult.UNSUPPORTED
        // Guard 1: the part must still be OUR object holding the DECIDED content (frozen staged bytes).
        val own = files[part] ?: throw RemoteShareOrPathFaultIOException()
        if (own.fileId != expectedPartFileId || Digests.fingerprint(own.bytes) != stagedFingerprint)
            throw IOException("guarded replace: part identity or content mismatch")
        // Guard 2: decision-window check on the target.
        val existing = files[target] ?: return ReplaceResult.TARGET_CHANGED
        if (existing.fileId != expected.fileId) return ReplaceResult.TARGET_CHANGED
        // Atomic commit: the part OBJECT moves onto the target (fileId survives, name consumed).
        files[target] = files.remove(part)!!
        // Post-commit proof: same object id + decided content at the final name.
        val done = files[target]!!
        if (done.fileId != expectedPartFileId || Digests.fingerprint(done.bytes) != stagedFingerprint)
            throw IOException("guarded replace: post-commit proof mismatch")
        return ReplaceResult.REPLACED
    }

    @Synchronized
    override fun deleteOwnPart(partName: String, expectedFileId: String) {
        val file = files[partName] ?: throw RemotePartAbsentIOException()
        if (file.fileId != expectedFileId) throw RemotePartOwnershipMismatchException()
        files.remove(partName)
        usedBytes -= file.bytes.size
    }

    /** In-memory preview: no decode needed, dimensions are unknown (0/0) — the UI decodes bytes itself. */
    override suspend fun readPreview(name: String, identity: RemoteIdentity, maxBytes: Long): RemotePreviewState {
        val file = synchronized(this) { files[name] } ?: return RemotePreviewState.NotAvailable
        if (file.fileId != identity.fileId || file.version != identity.version) return RemotePreviewState.NotAvailable
        if (file.bytes.size.toLong() > maxBytes) return RemotePreviewState.NotAvailable
        return RemotePreviewState.Available(file.bytes.copyOf(), 0, 0)
    }
}
