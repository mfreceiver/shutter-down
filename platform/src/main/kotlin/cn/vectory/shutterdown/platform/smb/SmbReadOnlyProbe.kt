// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.smb

import cn.vectory.shutterdown.core.Diagnostic
import cn.vectory.shutterdown.core.M0Check
import cn.vectory.shutterdown.core.RemoteCapability
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.Target
import cn.vectory.shutterdown.core.TargetPaths
import cn.vectory.shutterdown.core.ValidationState
import cn.vectory.shutterdown.core.VaultResult
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

/** Successful READ-ONLY probe is not a remote commit capability or a writable-permission test. */
data class SmbReadOnlyReport(
    val serverId: String,
    val targetId: String,
    val normalizedPath: String,
    val negotiatedProtocol: String,
    val signingRequired: Boolean,
    val encryptionRequested: Boolean,
    val authenticatedNonGuest: Boolean,
    val directoryOpened: Boolean,
    val listingReadable: Boolean,
    val sampledEntryCount: Int,
    val listingTruncated: Boolean,
    val writeCapabilities: Set<RemoteCapability>,
    val diagnostic: Diagnostic,
)

/**
 * Real SMBJ connect/authenticate/tree connect/FILE_OPEN directory/query, never FILE_CREATE/write/delete/rename.
 * No RemoteTargetPort is exposed: every write capability stays CLOSED until per-NAS destructive PoC is authorized.
 * SMB2 CREATE response FileId is a handle ID, NOT stable object identity. IndexNumber+volume ID is only a candidate.
 * No password is stored/logged, and exception messages (which may embed paths/identities) never escape this boundary.
 */
class SmbReadOnlyProbe(
    private val timeoutSeconds: Long = 15,
    private val requireEncryption: Boolean = false,
    private val maxListedEntries: Int = 64,
) {
    init { require(timeoutSeconds in 1..60); require(maxListedEntries in 1..1024) }

    /** Consumes and clears password, including invalid requests/cancellation. Do not reuse the supplied array. */
    suspend fun probe(server: Server, target: Target, password: CharArray): VaultResult<SmbReadOnlyReport> = try {
        withContext(Dispatchers.IO) {
            var authentication: AuthenticationContext? = null
            try {
                require(server.host.isNotBlank() && server.host.none { it in "/\\\u0000" })
                require(server.port in 1..65535 && server.username.isNotBlank())
                require(target.serverId == server.id) { "target server mismatch" }
                TargetPaths.checkShare(target.shareName)
                val path = TargetPaths.normalize(target.relativePath)
                val config = SmbConfig.builder()
                    .withDialects(SMB2Dialect.SMB_3_1_1, SMB2Dialect.SMB_3_0_2, SMB2Dialect.SMB_3_0, SMB2Dialect.SMB_2_1)
                    .withSigningEnabled(true).withSigningRequired(true)
                    .withEncryptData(requireEncryption).withDfsEnabled(false)
                    .withTimeout(timeoutSeconds, TimeUnit.SECONDS).withSoTimeout(timeoutSeconds, TimeUnit.SECONDS)
                    .build()
                ensureActive()
                SMBClient(config).use { client ->
                    client.connect(server.host, server.port).use { connection ->
                        ensureActive()
                        val credentials = AuthenticationContext(server.username, password, server.domain.orEmpty())
                        authentication = credentials
                        connection.authenticate(credentials).use { session ->
                            // Do not mistake guest fallback for successful credential validation.
                            if (session.isGuest || session.isAnonymous) return@withContext VaultResult.Rejected("SMB guest/anonymous authentication is not accepted")
                            ensureActive()
                            session.connectShare(target.shareName).use { share ->
                                if (share !is DiskShare) return@withContext VaultResult.Rejected("SMB target is not a disk share")
                                share.openDirectory(path.replace('/', '\\'),
                                    setOf(AccessMask.FILE_READ_ATTRIBUTES, AccessMask.FILE_LIST_DIRECTORY),
                                    setOf(FileAttributes.FILE_ATTRIBUTE_DIRECTORY),
                                    setOf(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE, SMB2ShareAccess.FILE_SHARE_DELETE),
                                    SMB2CreateDisposition.FILE_OPEN,
                                    setOf(SMB2CreateOptions.FILE_DIRECTORY_FILE),
                                ).use { directory ->
                                    directory.fileInformation // Real attributes query on this open handle; never used as ownership proof.
                                    var count = 0
                                    val iterator = directory.iterator()
                                    while (count < maxListedEntries && iterator.hasNext()) {
                                        ensureActive()
                                        val _ = iterator.next()
                                        count++
                                    }
                                    val truncated = iterator.hasNext()
                                    ensureActive()
                                    VaultResult.Success(SmbReadOnlyReport(
                                        server.id, target.id, path, connection.negotiatedProtocol.dialect.name,
                                        session.isSigningRequired, requireEncryption, true, true, true, count, truncated,
                                        emptySet(), pendingCommitDiagnostic(),
                                    ))
                                }
                            }
                        }
                    }
                }
            } catch (error: CancellationException) { throw error }
            catch (error: IllegalArgumentException) { VaultResult.Rejected("invalid SMB server/target configuration") }
            catch (error: Exception) { VaultResult.Failure("SMB_READ_ONLY_PROBE_FAILED") }
            finally { authentication?.password?.fill('\u0000') }
        }
    } finally { password.fill('\u0000') }

    companion object {
        fun pendingCommitDiagnostic() = Diagnostic(M0Check.SMB_COMMIT, ValidationState.NEEDS_VALIDATION,
            "Network writes disabled. Requires per-NAS exclusive part create, same-handle stable IndexNumber+volume identity, flush/close, full SHA-256+length readback, no-replace rename and persisted phase/fencing PoC. Guarded replace unsupported; no delete-before-replace.")
    }
}
