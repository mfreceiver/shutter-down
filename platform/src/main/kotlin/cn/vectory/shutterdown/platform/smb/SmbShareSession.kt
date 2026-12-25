// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.smb

import cn.vectory.shutterdown.core.RemoteAuthFaultIOException
import cn.vectory.shutterdown.core.RemoteNetworkFaultIOException
import cn.vectory.shutterdown.core.RemoteQuotaFaultIOException
import cn.vectory.shutterdown.core.RemoteShareOrPathFaultIOException
import cn.vectory.shutterdown.core.RemoteSharingConflictIOException
import cn.vectory.shutterdown.core.RemoteServerRejectionIOException
import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.common.SMBRuntimeException
import com.hierynomus.protocol.transport.TransportException
import java.io.EOFException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.io.IOException

/**
 * Testable seam between [SmbRemoteTarget] and SMBJ. All methods are synchronous blocking calls
 * (RemoteTargetPort contract); callers run them on an IO dispatcher. [DiskShareSession] is the only
 * production implementation; JVM tests substitute an in-memory fake because SMBJ cannot be
 * instantiated without a real server.
 */
interface SmbShareSession : AutoCloseable {
    /** Volume serial number of the connected share (part of the stable-fileId candidate). */
    val volumeSerialNumber: Long

    /**
     * Opens [name] for [purpose] and runs [block] on the open handle; the handle is closed when
     * [block] returns and ALSO when it throws (close is unconditional). Throws [SMBApiException]
     * with STATUS_OBJECT_NAME_COLLISION when [SmbOpenPurpose.CREATE_EXCLUSIVE] hits an existing
     * file, and STATUS_OBJECT_NAME_NOT_FOUND / STATUS_OBJECT_PATH_NOT_FOUND when absent.
     */
    fun <T> useOpen(name: String, purpose: SmbOpenPurpose, block: (SmbOpenHandle) -> T): T
}

enum class SmbOpenPurpose {
    CREATE_EXCLUSIVE, OPEN_READ, OPEN_ATTRIBUTES, OPEN_DELETE,
    /** READ + DELETE access in ONE open: used by the guarded-replace protocol so the part is verified
     *  (identity + full read) and committed (renameReplace) through the SAME handle — the object
     *  committed is exactly the object that was verified (2026-11-03). */
    READ_DELETE,
}

/** One SMB2 CREATE handle. Identity queries are ON THIS HANDLE (never a later path lookup). */
interface SmbOpenHandle : AutoCloseable {
    /** Writes all bytes (throws on partial write); the caller must [flush] before querying identity. */
    fun writeAll(bytes: ByteArray, onProgress: (Double) -> Unit)
    fun flush()
    /** FileAllInformation-derived identity parts: index number, size, last-write time. No content read. */
    fun queryObjectIdentity(): SmbObjectIdentity
    /** Full content read. Only used by read-back, never by identity(). */
    fun readAll(): ByteArray
    /** Complete digest with cancellation checkpoints. Production uses a bounded streaming reader. */
    fun fingerprint(checkpoint: () -> Unit = {}): cn.vectory.shutterdown.core.Fingerprint {
        checkpoint()
        return cn.vectory.shutterdown.core.Digests.fingerprint(readAll())
    }
    /**
     * Chunked read for remote preview: reads at most [maxBytes] in 64 KiB steps, invoking
     * [checkpoint] with the cumulative byte count after every chunk so a caller can cancel a
     * blocking read (checkpoint should throw, e.g. CancellationException). Throws
     * [IOException] when the file is larger than [maxBytes]. Default: single-shot [readAll]
     * with the size cap; production override streams chunk by chunk.
     */
    fun readAll(maxBytes: Long, checkpoint: (cumulativeBytes: Long) -> Unit): ByteArray =
        readAll().also {
            if (it.size.toLong() > maxBytes) throw IOException("preview size cap exceeded")
            checkpoint(it.size.toLong())
        }
    /** FileRenameInformation with ReplaceIfExists=false; target exists ⇒ STATUS_OBJECT_NAME_COLLISION. */
    fun renameNoReplace(newName: String)
    /**
     * FileRenameInformation with ReplaceIfExists=true: atomically moves THIS file — the object THIS
     * HANDLE was opened on, even if its name has since been changed by someone else — onto [newName],
     * replacing whatever object held that name (server-side single operation). ONLY for the
     * guarded-replace commit step (see SmbRemoteTarget.replaceIfStill), where the same handle already
     * proved the part's identity and content — never a standalone "safe replace". Requires DELETE access.
     */
    fun renameReplace(newName: String)
    /** FileDispositionInformation delete-on-close; the delete lands when the handle closes. */
    fun markDeleteOnClose()
}

data class SmbObjectIdentity(val indexNumber: Long, val size: Long, val lastWriteEpochMs: Long)

/** Remote object names are single path components: no separators, no traversal, no NUL, non-blank. */
object SmbNames {
    fun checkComponent(name: String) {
        require(name.isNotBlank()) { "remote name must not be blank" }
        require(name.length <= 255) { "remote name too long" }
        require(name != "." && name != "..") { "remote name must not be a traversal component" }
        require(name.none { it == '/' || it == '\\' || it == ':' || it == '\u0000' }) {
            "remote name must be a single path component"
        }
    }
}

enum class SmbOperation { CONNECT, AUTH, SHARE, OPEN, READ, WRITE, RENAME, DELETE }

object SmbFaults {
    private val AUTH = setOf(
        NtStatus.STATUS_LOGON_FAILURE, NtStatus.STATUS_ACCESS_DENIED,
        NtStatus.STATUS_LOGON_TYPE_NOT_GRANTED, NtStatus.STATUS_PASSWORD_EXPIRED,
    )
    private val SHARE_OR_PATH = setOf(
        NtStatus.STATUS_OBJECT_PATH_NOT_FOUND, NtStatus.STATUS_OBJECT_NAME_NOT_FOUND, NtStatus.STATUS_NO_SUCH_FILE,
        NtStatus.STATUS_BAD_NETWORK_PATH, NtStatus.STATUS_BAD_NETWORK_NAME,
        NtStatus.STATUS_NOT_A_DIRECTORY,
    )
    private val QUOTA = setOf(NtStatus.STATUS_DISK_FULL)
    private val DEAD_SESSION = setOf(
        NtStatus.STATUS_IO_TIMEOUT, NtStatus.STATUS_TIMEOUT,
        NtStatus.STATUS_NETWORK_NAME_DELETED, NtStatus.STATUS_USER_SESSION_DELETED,
        NtStatus.STATUS_CONNECTION_DISCONNECTED, NtStatus.STATUS_CONNECTION_RESET,
        NtStatus.STATUS_NETWORK_SESSION_EXPIRED,
    )

    internal fun isSessionBroken(error: Throwable): Boolean {
        val pending = ArrayDeque<Throwable>().apply { add(error) }
        val visited = mutableSetOf<Throwable>()
        while (pending.isNotEmpty()) {
            val cause = pending.removeFirst()
            if (!visited.add(cause)) continue
            if (when (cause) {
                    is SMBApiException -> cause.status in DEAD_SESSION
                    is RemoteNetworkFaultIOException, is TransportException, is SocketException,
                    is SocketTimeoutException, is EOFException -> true
                    else -> false
                }
            ) return true
            cause.cause?.let(pending::add)
            pending.addAll(cause.suppressed.asList())
        }
        return false
    }


    /** Absence statuses that mean "this name does not exist" (vs a broken share/path). */
    private val ABSENT = setOf(NtStatus.STATUS_OBJECT_NAME_NOT_FOUND, NtStatus.STATUS_NO_SUCH_FILE)

    fun isAbsent(e: SMBApiException): Boolean = e.status in ABSENT
    fun isCollision(e: SMBApiException): Boolean = e.status == NtStatus.STATUS_OBJECT_NAME_COLLISION

    /**
     * 修复（2026-11-02）：真实链路（SmbConnectionManager.connect 的 authenticate/connectShare）
     * 抛出的裸 SMBApiException 未经过 classify()，但认证类 NTSTATUS 应与 SmbFaults 同口径识别，
     * 供 SmbBrowser 等直连路径给出"认证失败"而非笼统"共享或目录不可访问"。
     */
    fun isAuthStatus(e: SMBApiException): Boolean = e.status in AUTH

    /**
     * Wraps any SMBJ/runtime failure into the Fake-aligned fault IOException, preserving the cause.
     * 2026-11-04：typed 包装保留 NTSTATUS 与原始 message（`SMB status 0xC0000022 (STATUS_ACCESS_DENIED): 原因`），
     * 原异常作为 cause——否则 note/详情页只剩类名，无具体失败原因。
     */
    inline fun <T> during(operation: SmbOperation, block: () -> T): T = try {
        block()
    } catch (e: SMBApiException) {
        if (operation == SmbOperation.RENAME && isCollision(e)) throw e
        throw classify(e, operation)
    } catch (e: SMBRuntimeException) {
        throw classify(e, operation)
    } catch (e: IOException) {
        throw RemoteNetworkFaultIOException("SMB ${operation.name} failed", e)
    }

    fun classify(error: Throwable, operation: SmbOperation = SmbOperation.AUTH): IOException = when {
        error is java.util.concurrent.CancellationException -> throw error
        error is IOException -> error
        error is SMBApiException -> {
            val detail = "SMB %s status 0x%08X (%s): %s".format(
                operation.name, error.statusCode, error.status.name, error.message ?: "no message",
            )
            when (error.status) {
                in AUTH -> if (operation == SmbOperation.AUTH || error.status != NtStatus.STATUS_ACCESS_DENIED)
                    RemoteAuthFaultIOException(detail, error) else RemoteShareOrPathFaultIOException(detail, error)
                NtStatus.STATUS_SHARING_VIOLATION -> RemoteSharingConflictIOException(detail, error)
                in SHARE_OR_PATH -> RemoteShareOrPathFaultIOException(detail, error)
                in QUOTA -> RemoteQuotaFaultIOException(detail, error)
                NtStatus.STATUS_IO_TIMEOUT -> RemoteNetworkFaultIOException(detail, error)
                else -> RemoteServerRejectionIOException(detail, error)
            }
        }
        error is SMBRuntimeException -> RemoteNetworkFaultIOException(
            "SMB ${operation.name} runtime failure: ${error.javaClass.simpleName}", error,
        )
        else -> IOException("SMB ${operation.name} failure: ${error.javaClass.simpleName}", error)
    }
}
