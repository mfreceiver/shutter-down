// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.smb

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msdtyp.FileTime
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileDispositionInformation
import com.hierynomus.msfscc.fileinformation.FileRenameInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File
import cn.vectory.shutterdown.core.OpDebugCategory
import cn.vectory.shutterdown.core.OpDebugLog
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Production [SmbShareSession] over a connected [DiskShare]. All names are single components under
 * the share's working directory (the directory is part of the endpoint, not of each name). Never uses
 * FILE_OVERWRITE_IF, delete-then-write, or an unguarded replace-rename: the only replace semantics here
 * is [SmbOpenHandle.renameReplace] as the ATOMIC COMMIT STEP of SmbRemoteTarget.replaceIfStill (after its
 * part-identity, staged-fingerprint and target-identity guards). Real-NAS behavior of every mapping
 * here is UNVERIFIED until the per-NAS PoC.
 *
 * Share modes (2026-11-03): READ_DELETE (guarded-replace verify+commit handle) and
 * OPEN_READ (final proof / read-back / preview) are opened WITHOUT FILE_SHARE_WRITE —
 * [shareAccessOf]. While our single verify→commit handle is open, no other client can mutate the
 * part object IN PLACE: their write open fails with STATUS_SHARING_VIOLATION. Symmetrically, if a
 * writer already holds the file when we open, OUR open fails with STATUS_SHARING_VIOLATION, which
 * SmbFaults.classify maps to a retryable network fault — never a half-committed replace. This is
 * the "single handle + write exclusion" guarantee behind SmbRemoteTarget.replaceIfStill, NOT a
 * closure of the adjudicated Guard2→rename residual window (still open by
 * design).
 */
internal class DiskShareSession(
    private val share: DiskShare,
    directory: String,
) : SmbShareSession {

    override val volumeSerialNumber: Long by lazy {
        share.volumeInfo.volumeSerialNumber.toLong() and 0xffffffffL
    }

    /** 2026-11-05 根因修复：工作目录的 SMB 路径前缀（"dir\"，共享根为 ""）。useOpen 的 openFile
     *  路径与 FileRenameInformation 的 FileName 都必须是**共享根相对路径**——此前 rename 传裸文件名，
     *  RootDirectory=0 时服务器按共享根解析，子目录里的 .part 被静默 rename 到共享根。 */
    private val dirPrefix = directory.removeSuffix("/").replace('/', '\\')
        .let { if (it.isEmpty()) "" else "$it\\" }

    override fun <T> useOpen(name: String, purpose: SmbOpenPurpose, block: (SmbOpenHandle) -> T): T {
        SmbNames.checkComponent(name)
        // 空目录（共享根）不能拼出 "\name" 的前导反斜杠——相对路径须是 "name" 或 "dir\name"。
        val path = dirPrefix + name
        val file = share.openFile(path, accessOf(purpose), attributesOf(purpose), shareAccessOf(purpose), dispositionOf(purpose),
            setOf(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE))
        return file.use { block(DiskShareHandle(path, it, dirPrefix)) }
    }

    private fun accessOf(purpose: SmbOpenPurpose) = when (purpose) {
        SmbOpenPurpose.CREATE_EXCLUSIVE -> setOf(AccessMask.FILE_WRITE_DATA, AccessMask.FILE_READ_ATTRIBUTES)
        SmbOpenPurpose.OPEN_READ -> setOf(AccessMask.FILE_READ_DATA, AccessMask.FILE_READ_ATTRIBUTES)
        SmbOpenPurpose.OPEN_ATTRIBUTES -> setOf(AccessMask.FILE_READ_ATTRIBUTES)
        SmbOpenPurpose.OPEN_DELETE -> setOf(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES)
        SmbOpenPurpose.READ_DELETE -> setOf(AccessMask.FILE_READ_DATA, AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES)
    }

    private fun attributesOf(purpose: SmbOpenPurpose) = when (purpose) {
        SmbOpenPurpose.CREATE_EXCLUSIVE -> setOf(FileAttributes.FILE_ATTRIBUTE_NORMAL)
        else -> setOf(FileAttributes.FILE_ATTRIBUTE_NORMAL)
    }

    private fun dispositionOf(purpose: SmbOpenPurpose) = when (purpose) {
        SmbOpenPurpose.CREATE_EXCLUSIVE -> SMB2CreateDisposition.FILE_CREATE
        else -> SMB2CreateDisposition.FILE_OPEN
    }

    override fun close() { /* the owner (SmbConnectionManager) closes the underlying connection */ }

    /** [openedPath] = 共享根相对路径（含目录前缀），仅用于诊断日志。 */
    private class DiskShareHandle(private val openedPath: String, private val file: File,
        private val dirPrefix: String) : SmbOpenHandle {
        override fun writeAll(bytes: ByteArray, onProgress: (Double) -> Unit) =
            writeSmbChunks(bytes.size, onProgress) { offset, length ->
                file.write(bytes, offset.toLong(), offset, length)
            }

        override fun flush() = file.flush()

        override fun queryObjectIdentity(): SmbObjectIdentity {
            val all = file.fileInformation   // FileAllInformation on THIS handle
            return SmbObjectIdentity(
                all.internalInformation.indexNumber,
                all.standardInformation.endOfFile,
                epochMsOf(all.basicInformation.lastWriteTime),
            )
        }

        private fun epochMsOf(time: FileTime?): Long = time?.toInstant()?.toEpochMilli() ?: 0L

        override fun fingerprint(checkpoint: () -> Unit): cn.vectory.shutterdown.core.Fingerprint =
            file.inputStream.use { cn.vectory.shutterdown.core.Digests.fingerprint(it, checkpoint) }

        override fun readAll(): ByteArray = ByteArrayOutputStream().use { out ->
            file.getInputStream().use { input -> input.copyTo(out, 64 * 1024) }
            out.toByteArray()
        }

        /** Chunked preview read: 64 KiB steps, per-chunk checkpoint, hard cap at [maxBytes]. */
        override fun readAll(maxBytes: Long, checkpoint: (cumulativeBytes: Long) -> Unit): ByteArray =
            ByteArrayOutputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                file.getInputStream().use { input ->
                    var cumulative = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read > 0) {
                            cumulative += read
                            if (cumulative > maxBytes) throw IOException("preview size cap exceeded")
                            out.write(buffer, 0, read)
                            checkpoint(cumulative)
                        }
                    }
                }
                out.toByteArray()
            }

        override fun renameNoReplace(newName: String) {
            SmbNames.checkComponent(newName)
            // 2026-11-05 根因修复：FileName 必须是共享根相对路径（RootDirectory=0），裸名会被服务器
            // 按共享根解析——子目录场景下就是"上传落共享根"的直接根因。
            val target = dirPrefix + newName
            OpDebugLog.info(OpDebugCategory.NETWORK, "SMB rename $openedPath → $target")
            file.setFileInformation(FileRenameInformation(false, 0L, target))
        }

        /** Guarded-replace commit step: FileRenameInformation(ReplaceIfExists=true) — one server-side
         *  atomic move that replaces whatever held [newName]; guards ran before this in the caller. */
        override fun renameReplace(newName: String) {
            SmbNames.checkComponent(newName)
            val target = dirPrefix + newName
            OpDebugLog.info(OpDebugCategory.NETWORK, "SMB rename(replace) $openedPath → $target")
            file.setFileInformation(FileRenameInformation(true, 0L, target))
        }

        override fun markDeleteOnClose() {
            file.setFileInformation(FileDispositionInformation(true))
        }

        override fun close() { /* closed by useOpen's finally */ }
    }

    companion object {
        private val SHARE_ALL = setOf(
            SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE, SMB2ShareAccess.FILE_SHARE_DELETE,
        )

        /** Write-excluding share: READ + DELETE allowed, other writers denied. */
        private val SHARE_NO_WRITE = setOf(
            SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_DELETE,
        )

        /** Share mode per purpose (2026-11-03). READ_DELETE (guarded-replace verify+commit
         *  handle) and OPEN_READ (post-commit proof, read-back, preview) EXCLUDE FILE_SHARE_WRITE:
         *  with our handle open the object cannot be mutated in place, and an already-open writer
         *  makes our open fail with STATUS_SHARING_VIOLATION (retryable fault — no half commit).
         *  Internal + pure so the JVM semantics test can assert the mapping without a server. */
        internal fun shareAccessOf(purpose: SmbOpenPurpose): Set<SMB2ShareAccess> = when (purpose) {
            SmbOpenPurpose.READ_DELETE, SmbOpenPurpose.OPEN_READ -> SHARE_NO_WRITE
            else -> SHARE_ALL
        }
    }
}


/** Report only bytes acknowledged by successful write calls, including short writes. */
internal fun writeSmbChunks(size: Int, onProgress: (Double) -> Unit, write: (Int, Int) -> Long) {
    var offset = 0
    while (offset < size) {
        val length = minOf(64 * 1024, size - offset)
        val written = write(offset, length)
        if (written !in 1L..length.toLong()) throw IOException("SMB write made invalid progress at $offset/$size")
        offset += written.toInt()
        onProgress(offset.toDouble() / size)
    }
}
