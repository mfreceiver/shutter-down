// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.smb

import androidx.core.graphics.scale
import cn.vectory.shutterdown.core.Fingerprint
import cn.vectory.shutterdown.core.RemoteCapability
import cn.vectory.shutterdown.core.RemoteIdentity
import cn.vectory.shutterdown.core.RemotePartAbsentIOException
import cn.vectory.shutterdown.core.RemotePartOwnershipMismatchException
import cn.vectory.shutterdown.core.RenameResult
import cn.vectory.shutterdown.core.ReplaceResult
import cn.vectory.shutterdown.core.StagedJpeg
import cn.vectory.shutterdown.core.RemotePreviewState
import cn.vectory.shutterdown.core.RemotePreviewSupport
import cn.vectory.shutterdown.core.RemoteTargetPort
import com.hierynomus.mssmb2.SMBApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.util.Locale

/**
 * Real-SMB [RemoteTargetPort] over an [SmbShareSession] (production: [DiskShareSession] via
 * [SmbConnectionManager]; tests: in-memory fake). Synchronous blocking methods per the port
 * contract; callers run them on an IO dispatcher.
 *
 * Semantics mirror FakeRemoteTarget exactly (see SmbRemoteTargetConformanceTest):
 *  - createExclusiveAndWrite: SMB2 CREATE FILE_CREATE — STATUS_OBJECT_NAME_COLLISION ⇒ plain
 *    IOException "exclusive create: part already exists" (never an overwrite; FILE_OVERWRITE_IF is
 *    forbidden); write + flush, then identity queried ON THE CREATING HANDLE;
 *  - readBack: FILE_OPEN, full stream read, SHA-256 + length; absence ⇒ null;
 *  - identity: FILE_OPEN attributes-only, no content read;
 *  - renameNoReplace: FileRenameInformation(ReplaceIfExists=false) — collision ⇒ TARGET_EXISTS,
 *    no overwrite;
 *  - replaceIfStill: safe two-phase replace committed by ONE atomic server operation — no truncate/write
 *    path exists anymore (a half-written target was unrecoverable). (1) The part is opened ONCE with
 *    READ_DELETE access under a WRITE-EXCLUDING share mode (DiskShareSession.shareAccessOf: no
 *    FILE_SHARE_WRITE —): its fileId ON THAT HANDLE must equal the expected part
 *    id and its full bytes' SHA-256 must equal the staged fingerprint (frozen decided content); any
 *    mismatch ⇒ IOException, never REPLACED. The single handle + write exclusion means the verified
 *    object cannot be mutated in place between verification and the commit: another writer's write
 *    open on it fails with STATUS_SHARING_VIOLATION, and an already-open writer makes OUR open fail
 *    the same way (classified a retryable fault — never a half commit). It does NOT close the
 *    adjudicated Guard2→rename residual window below. (2) The target's identity is re-read (final
 *    decision-window guard): not the confirmed identity ⇒ TARGET_CHANGED, nothing touched. (3)
 *    Commit happens ON THE SAME part handle: FileRenameInformation(ReplaceIfExists=true) moves the
 *    verified part object onto the target — the committed object is exactly the verified object
 *    (no second open ⇒ no part-side name substitution window).
 *    DESIGN PREMISE (2026-11-03): between (2) and (3) there remains a
 *    millisecond~network-level residual window in which another writer's unconfirmed new version of the
 *    target WOULD be overwritten — treated exactly like the fileId premise below: documented, disclosed in
 *    the replace confirm text, not closed at protocol level (no SMB lease/CAS). Crash before (3) ⇒ old
 *    target intact + part present (retryable); crash after ⇒ new content complete.
 *    (4) The final path is re-opened: fileId must equal the part's fileId (IndexNumber survives the rename,
 *    the premise above) and a full read-back must equal the staged fingerprint, else IOException. Because
 *    the commit renames the part object, the final file's fileId EQUALS the part's fileId — the receipt
 *    proves ownership through it. SUCCESS CONTRACT (proof bound to the opened object — design premise):
 *    if another client renames the final object AWAY after this proof open resolved, the proof still
 *    passes on the handle's object (correct SMB semantics — the handle binds the object it opened) even
 *    though the final PATH no longer holds it, and REPLACED is still returned. Callers treat REPLACED as
 *    terminal success (receipt + archive, e.g. UploadCommitter) and do NOT run any later path-based
 *    recovery for it — the proof attests the OBJECT that was open at proof time, not a live guarantee
 *    on the path. Target absent ⇒ TARGET_CHANGED;
 *  - deleteOwnPart: open, compare identity on that handle, delete only on exact match.
 *
 * Stable fileId candidate: volume serial number (share-level) + FileInternalInformation.IndexNumber
 * (handle query). The SMB2 CREATE FileId is NOT used — it is a per-open handle id. That
 * IndexNumber+volumeSerial survives close/reopen and a same-directory rename is a DESIGN PREMISE
 * (2026-11): the lost-ACK recovery and ownership-proof paths are built on it, and
 * per-NAS confirmation is carried by the user's own trial.
 *
 * The real upload path is ENABLED: callers pass
 * [SUPPORTED_CAPABILITIES] as [verifiedCapabilities] (the app layer does); all five capabilities
 * are offered on the adapter's verified semantics above.
 *
 * @param verifiedCapabilities enabled subset of [SUPPORTED_CAPABILITIES].
 * @param stagedBytes supplies the frozen staged bytes to transfer (same seam as FakeRemoteTarget's
 *   bytesOf; production reads the local staged file via the UploadQueueStore seam).
 */
class SmbRemoteTarget(
    private val session: SmbShareSession,
    private val stagedBytes: (StagedJpeg) -> ByteArray,
    verifiedCapabilities: Set<RemoteCapability> = emptySet(),
) : RemoteTargetPort, RemotePreviewSupport {

    override val capabilities: Set<RemoteCapability> =
        verifiedCapabilities.intersect(SUPPORTED_CAPABILITIES)

    override fun createExclusiveAndWrite(partName: String, staged: StagedJpeg): RemoteIdentity =
        createExclusiveAndWrite(partName, staged) {}

    override fun createExclusiveAndWrite(
        partName: String,
        staged: StagedJpeg,
        onProgress: (Double) -> Unit,
    ): RemoteIdentity = try {
        SmbNames.checkComponent(partName)
        session.useOpen(partName, SmbOpenPurpose.CREATE_EXCLUSIVE) { handle ->
            val bytes = stagedBytes(staged)
            SmbFaults.during(SmbOperation.WRITE) {
                handle.writeAll(bytes, onProgress)
                handle.flush()
            }
            identityOf(handle.queryObjectIdentity())
        }
    } catch (e: SMBApiException) {
        when {
            SmbFaults.isCollision(e) -> throw IOException("exclusive create: part already exists")
            else -> throw SmbFaults.classify(e, SmbOperation.OPEN)
        }
    } catch (e: IllegalArgumentException) {
        throw e                    // parameter-validation bug, not an IO fault
    } catch (e: Exception) {
        throw SmbFaults.classify(e, SmbOperation.OPEN)
    }

    override fun readBack(name: String): Fingerprint? = readBack(name) {}

    override fun readBack(name: String, checkpoint: () -> Unit): Fingerprint? = try {
        SmbNames.checkComponent(name)
        session.useOpen(name, SmbOpenPurpose.OPEN_READ) { handle ->
            SmbFaults.during(SmbOperation.READ) { handle.fingerprint(checkpoint) }
        }
    } catch (e: SMBApiException) {
        when {
            SmbFaults.isAbsent(e) -> null
            else -> throw SmbFaults.classify(e, SmbOperation.OPEN)
        }
    } catch (e: IOException) {
        throw e
    } catch (e: IllegalArgumentException) {
        throw e                    // parameter-validation bug, not an IO fault
    } catch (e: Exception) {
        throw SmbFaults.classify(e, SmbOperation.OPEN)
    }

    override fun proveIdentityAndFingerprint(name: String, fileId: String, fingerprint: Fingerprint): Boolean =
        try {
            session.useOpen(name, SmbOpenPurpose.OPEN_READ) { handle ->
                proves(handle, fileId, fingerprint)
            }
        } catch (e: SMBApiException) {
            if (SmbFaults.isAbsent(e)) false else throw SmbFaults.classify(e, SmbOperation.OPEN)
        } catch (e: com.hierynomus.smbj.common.SMBRuntimeException) {
            throw SmbFaults.classify(e, SmbOperation.OPEN)
        }

    override fun identity(name: String): RemoteIdentity? = try {
        SmbNames.checkComponent(name)
        session.useOpen(name, SmbOpenPurpose.OPEN_ATTRIBUTES) { handle -> identityOf(handle.queryObjectIdentity()) }
    } catch (e: SMBApiException) {
        when {
            SmbFaults.isAbsent(e) -> null
            else -> throw SmbFaults.classify(e, SmbOperation.OPEN)
        }
    } catch (e: IOException) {
        throw e
    } catch (e: IllegalArgumentException) {
        throw e                    // parameter-validation bug, not an IO fault
    } catch (e: Exception) {
        throw SmbFaults.classify(e, SmbOperation.OPEN)
    }

    override fun renameNoReplace(from: String, to: String, expectedPartFileId: String, fingerprint: Fingerprint): RenameResult = try {
        SmbNames.checkComponent(from); SmbNames.checkComponent(to)
        session.useOpen(from, SmbOpenPurpose.READ_DELETE) { handle ->
            if (!proves(handle, expectedPartFileId, fingerprint))
                throw IOException("guarded rename: part identity or content mismatch")
            SmbFaults.during(SmbOperation.RENAME) { handle.renameNoReplace(to) }
        }
        RenameResult.DONE
    } catch (e: SMBApiException) {
        when {
            SmbFaults.isCollision(e) -> RenameResult.TARGET_EXISTS
            else -> throw SmbFaults.classify(e, SmbOperation.OPEN)
        }
    } catch (e: IllegalArgumentException) {
        throw e                    // parameter-validation bug, not an IO fault
    } catch (e: Exception) {
        throw SmbFaults.classify(e, SmbOperation.OPEN)
    }

    override fun replaceIfStill(part: String, expectedPartFileId: String, target: String, expected: RemoteIdentity,
        stagedFingerprint: Fingerprint): ReplaceResult {
        if (RemoteCapability.GUARDED_REPLACE !in capabilities) return ReplaceResult.UNSUPPORTED
        return try {
            SmbNames.checkComponent(part)
            SmbNames.checkComponent(target)
            // Guard 1 + commit are bound to ONE part handle (READ_DELETE, opened WITHOUT FILE_SHARE_WRITE —
            // DiskShareSession.shareAccessOf): the object this handle was opened on is the object whose
            // identity and full bytes are verified, and renameReplace below commits THAT object. Write
            // exclusion closes IN-PLACE mutation of the part between verification and the commit (another
            // writer's open fails STATUS_SHARING_VIOLATION both ways — retryable fault, never half commit).
            // A swapped part NAME (different object, or the name re-created with other content) fails
            // verification — never REPLACED. Neither closes the Guard2→rename residual window (ruling).
            val partIdentity = session.useOpen(part, SmbOpenPurpose.READ_DELETE) { handle ->
                val id = identityOf(handle.queryObjectIdentity())
                if (id.fileId != expectedPartFileId) throw IOException("guarded replace: part identity mismatch")
                if (SmbFaults.during(SmbOperation.READ) { handle.fingerprint() } != stagedFingerprint)
                    throw IOException("guarded replace: part content mismatch")
                // Guard 2: final decision-window check — the target must still be the object the user
                // confirmed. DESIGN PREMISE (2026-11-03): the residual window between
                // this check and the commit rename is ACCEPTED, same as the fileId premise — a target
                // rewritten by someone else in that millisecond~network-level gap WILL be overwritten.
                // No protocol-level closure is attempted (no SMB lease/CAS).
                val current = session.useOpen(target, SmbOpenPurpose.OPEN_ATTRIBUTES) {
                    identityOf(it.queryObjectIdentity())
                }
                if (current != expected) return@useOpen null
                // Commit: one atomic replace-rename of the PROVEN part object (this handle) onto the
                // target. No server-side CAS exists across the sequence; the residual window above is
                // the strongest guarantee SMB offers without leases — and it is accepted by ruling.
                SmbFaults.during(SmbOperation.RENAME) { handle.renameReplace(target) }
                id
            }
            if (partIdentity == null) return ReplaceResult.TARGET_CHANGED
            // Post-commit proof: the final name must hold OUR object id with the staged content. SUCCESS
            // CONTRACT (design premise, same as the fileId premise): the proof is bound to the object the
            // proof handle opened — if the final object is renamed away AFTER this open resolved, the proof
            // still passes on the handle's object although the final path no longer holds it, and REPLACED
            // is returned as terminal success (the caller receipts immediately; no path-based recovery
            // runs afterwards — that would never fire for a SUCCEEDED item).
            session.useOpen(target, SmbOpenPurpose.OPEN_READ) { handle ->
                if (identityOf(handle.queryObjectIdentity()).fileId != partIdentity.fileId)
                    throw IOException("guarded replace: post-commit identity mismatch")
                if (SmbFaults.during(SmbOperation.READ) { handle.fingerprint() } != stagedFingerprint)
                    throw IOException("guarded replace: post-commit content mismatch")
            }
            ReplaceResult.REPLACED
        } catch (e: SMBApiException) {
            when {
                SmbFaults.isAbsent(e) -> ReplaceResult.TARGET_CHANGED   // part or target vanished
                else -> throw SmbFaults.classify(e, SmbOperation.OPEN)
            }
        } catch (e: IOException) {
            throw e
        } catch (e: IllegalArgumentException) {
            throw e                    // parameter-validation bug, not an IO fault
        } catch (e: Exception) {
            throw SmbFaults.classify(e, SmbOperation.OPEN)
        }
    }

    override fun deleteOwnPart(partName: String, expectedFileId: String) {
        try {
            SmbNames.checkComponent(partName)
            session.useOpen(partName, SmbOpenPurpose.OPEN_DELETE) { handle ->
                val id = identityOf(handle.queryObjectIdentity())
                if (id.fileId != expectedFileId) throw RemotePartOwnershipMismatchException()
                SmbFaults.during(SmbOperation.DELETE) { handle.markDeleteOnClose() }
            }
        } catch (e: SMBApiException) {
            // 2026-11-03：在丢失原始 NTSTATUS 前区分"名称不存在"与"路径/共享故障"——
            // 只有确切的 ABSENT 状态可证明 part 已不在；其余（父路径/挂载不可达等）仍按故障分类。
            if (SmbFaults.isAbsent(e)) throw RemotePartAbsentIOException() else throw SmbFaults.classify(e, SmbOperation.OPEN)
        } catch (e: IllegalStateException) {
            throw e
        } catch (e: IllegalArgumentException) {
            throw e                    // parameter-validation bug, not an IO fault
        } catch (e: Exception) {
            throw SmbFaults.classify(e, SmbOperation.OPEN)
        }
    }

    private fun proves(handle: SmbOpenHandle, expectedFileId: String, fingerprint: Fingerprint): Boolean {
        val identity = identityOf(handle.queryObjectIdentity())
        return identity.fileId == expectedFileId && identity.sizeBytes == fingerprint.length &&
            SmbFaults.during(SmbOperation.READ) { handle.fingerprint() } == fingerprint
    }

    private fun identityOf(o: SmbObjectIdentity) = RemoteIdentity(
        fileId = String.format(Locale.ROOT, "smb:vsn=%08x:idx=%016x", session.volumeSerialNumber, o.indexNumber),
        version = "size=${o.size};lwt=${o.lastWriteEpochMs}",
        // 2026-11-05 冲突替换确认补远端事实：size/修改时间直接携带，不再只藏在 version 串里。
        sizeBytes = o.size,
        lastWriteEpochMs = o.lastWriteEpochMs,
    )

    /**
     * S11/S12 remote preview: check fileId and version on the write-excluding read handle so a
     * replacement or an in-place change since the conflict snapshot never supplies preview bytes.
     * Reads at most [maxBytes] in chunks, checking [kotlinx.coroutines.currentCoroutineContext]
     * liveness at every chunk boundary (collect-side cancellation aborts the blocking read), then
     * downsamples to ≤[PREVIEW_MAX_EDGE] px on the long edge and re-encodes as JPEG. Any absence,
     * mismatch, oversized file or decode failure reports [RemotePreviewState.NotAvailable].
     */
    override suspend fun readPreview(
        name: String,
        identity: RemoteIdentity,
        maxBytes: Long,
    ): RemotePreviewState = try {
        val callerContext = currentCoroutineContext()
        SmbNames.checkComponent(name)
        session.useOpen(name, SmbOpenPurpose.OPEN_READ) { handle ->
            val onHandle = identityOf(handle.queryObjectIdentity())
            if (onHandle.fileId != identity.fileId || onHandle.version != identity.version) {
                return@useOpen RemotePreviewState.NotAvailable
            }
            val raw = handle.readAll(maxBytes) { callerContext.ensureActive() }
            downsample(raw) ?: RemotePreviewState.NotAvailable
        }
    } catch (e: Exception) {
        if (e is CancellationException || SmbFaults.isSessionBroken(e)) throw e
        RemotePreviewState.NotAvailable
    }

    private fun downsample(raw: ByteArray): RemotePreviewState? {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= PREVIEW_MAX_EDGE) sample *= 2
        val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size, options) ?: return null
        val scaled = if (maxOf(bitmap.width, bitmap.height) > PREVIEW_MAX_EDGE) {
            val scale = PREVIEW_MAX_EDGE.toFloat() / maxOf(bitmap.width, bitmap.height)
            val w = (bitmap.width * scale).toInt().coerceAtLeast(1)
            val h = (bitmap.height * scale).toInt().coerceAtLeast(1)
            bitmap.scale(w, h, filter = true)
        } else bitmap
        try {
            val out = java.io.ByteArrayOutputStream()
            scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, out)
            return RemotePreviewState.Available(out.toByteArray(), scaled.width, scaled.height)
        } finally {
            if (scaled !== bitmap) scaled.recycle()
            bitmap.recycle()
        }
    }

    companion object {
        /** Preview long-edge cap before re-encoding (S11/S12 conflict preview). */
        const val PREVIEW_MAX_EDGE = 1024

        /** What this adapter offers on its verified semantics (fileId premise in the class KDoc).
         *  GUARDED_REPLACE: part-identity + staged-fingerprint guard on a single WRITE-EXCLUDED
         *  READ_DELETE handle, decision-window target guard, atomic replace-rename commit,
         *  post-commit identity+content proof (see replaceIfStill). */
        val SUPPORTED_CAPABILITIES: Set<RemoteCapability> = setOf(
            RemoteCapability.EXCLUSIVE_CREATE, RemoteCapability.NO_REPLACE_RENAME,
            RemoteCapability.READ_BACK, RemoteCapability.STABLE_FILE_ID,
            RemoteCapability.GUARDED_REPLACE,
        )
    }
}
