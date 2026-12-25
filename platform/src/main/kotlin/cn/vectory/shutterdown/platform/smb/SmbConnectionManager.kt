// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.smb

import cn.vectory.shutterdown.core.OpDebugCategory
import cn.vectory.shutterdown.core.OpDebugLog
import cn.vectory.shutterdown.core.RemoteAuthFaultIOException
import cn.vectory.shutterdown.core.RemoteNetworkFaultIOException
import cn.vectory.shutterdown.core.RemotePreviewState
import cn.vectory.shutterdown.core.RemoteShareOrPathFaultIOException
import cn.vectory.shutterdown.core.TargetDriftIOException
import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mssmb2.messages.SMB2Echo
import com.hierynomus.protocol.commons.concurrent.Futures
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.common.SMBRuntimeException
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

/** Stable identity of the saved credential and connection settings. Draft credentials have no revision. */
data class SmbServerRevision(val serverId: String, val configVersion: Long)

data class SmbEndpoint(
    val host: String,
    val port: Int,
    val username: String,
    val domain: String?,
    val shareName: String,
    val directory: String,
    val revision: SmbServerRevision? = null,
) {
    internal fun serverEndpoint() = SmbServerEndpoint(host, port, username, domain, revision)
}

data class SmbServerEndpoint(
    val host: String,
    val port: Int,
    val username: String,
    val domain: String?,
    val revision: SmbServerRevision? = null,
)

/** Only the authentication copy is cleared here. The caller retains responsibility for its own array. */
internal fun copyCredentialOrThrow(password: CharArray): CharArray {
    checkCredential(password)
    return password.copyOf()
}

private fun checkCredential(password: CharArray) {
    check(password.any { it != '\u0000' }) { "password already consumed" }
}

private const val IDLE_LINGER_SECONDS = 30L

internal interface SmbAuthenticatedSession : AutoCloseable {
    fun isHealthy(): Boolean
    fun diskShare(name: String): DiskShare
    fun target(endpoint: SmbEndpoint): SmbShareSession = DiskShareSession(diskShare(endpoint.shareName), endpoint.directory)
}

/** Reuses saved SMB logins and their trees across operations. Each entry owns its own SMBJ client. */
class SmbConnectionManager internal constructor(
    private val resolve: (String) -> InetAddress,
    private val openSession: (SmbServerEndpoint, String, CharArray) -> SmbAuthenticatedSession,
    lingerMillis: Long = TimeUnit.SECONDS.toMillis(IDLE_LINGER_SECONDS),
    schedule: (Long, () -> Unit) -> (() -> Unit) = ::schedulePoolExpiry,
) {
    constructor(timeoutSeconds: Long = 15, requireEncryption: Boolean = false) : this(
        SmbPrivateAddressPolicy::resolveAndValidate,
        smbSessionFactory(timeoutSeconds, requireEncryption),
    )

    private data class Key(val endpoint: SmbServerEndpoint, val address: String)
    private val retiredVersions = ConcurrentHashMap<String, Long>()
    private val pool = RefCountedPool<Key, SmbAuthenticatedSession>(
        lingerMillis = lingerMillis,
        schedule = schedule,
        healthy = { it.isHealthy() },
        doomedBy = SmbFaults::isSessionBroken,
        validateKey = { validateRevision(it.endpoint.revision) },
        close = { session ->
            try {
                session.close()
            } catch (e: Exception) {
                // Closing an idle or detached transport cannot change the operation's outcome.
                OpDebugLog.record(OpDebugCategory.NETWORK, "SMB 会话关闭失败", e)
            }
        },
    )

    /** Retires a saved revision and all older versions, including any connection still being built. */
    fun evictServer(serverId: String, throughConfigVersion: Long) {
        retiredVersions.compute(serverId) { _, prior -> maxOf(prior ?: Long.MIN_VALUE, throughConfigVersion) }
        pool.evictWhere { key ->
            val revision = requireNotNull(key.endpoint.revision)
            revision.serverId == serverId && revision.configVersion <= throughConfigVersion
        }
    }

    private fun validateRevision(revision: SmbServerRevision?) {
        val retired = revision?.let { retiredVersions[it.serverId] } ?: return
        if (revision.configVersion <= retired) throw TargetDriftIOException()
    }

    fun <T> withShare(endpoint: SmbEndpoint, password: CharArray, block: (SmbShareSession) -> T): T {
        val server = endpoint.serverEndpoint()
        val address = uploadStep(SmbOperation.CONNECT) { resolveEndpoint(server, password) }
        return useSession(server, address, password, upload = true) { session ->
            val target = uploadStep(SmbOperation.SHARE) { session.target(endpoint) }
            block(target)
        }
    }

    /** Keeps the reference across suspension; blocking calls belong on an IO dispatcher. */
    suspend fun <T> withShareSuspending(
        endpoint: SmbEndpoint,
        password: CharArray,
        block: suspend (SmbShareSession) -> T,
    ): T {
        val server = endpoint.serverEndpoint()
        val address = uploadStep(SmbOperation.CONNECT) { resolveEndpoint(server, password) }
        val open: (Key) -> SmbAuthenticatedSession = { connect(server, address, password, upload = true) }
        if (server.revision == null) {
            return connect(server, address, password, upload = true).use {
                block(uploadStep(SmbOperation.SHARE) { it.target(endpoint) })
            }
        }
        return pool.withResourceSuspending(Key(server, address), open) {
            block(uploadStep(SmbOperation.SHARE) { it.target(endpoint) })
        }
    }

    /**
     * Read-only borrow for the conflict page's side-by-side preview. A session-broken fault still
     * dooms (closes) the pool entry inside [withShareSuspending] — the exception propagates past the
     * detach — but the caller only ever sees [RemotePreviewState.NotAvailable]: a lost NAS link or a
     * rejected login degrades the comparison instead of killing the collecting coroutine.
     */
    suspend fun preview(
        endpoint: SmbEndpoint,
        password: CharArray,
        block: suspend (SmbShareSession) -> RemotePreviewState,
    ): RemotePreviewState = try {
        withShareSuspending(endpoint, password, block)
    } catch (c: CancellationException) {
        throw c
    } catch (e: Exception) {
        OpDebugLog.record(OpDebugCategory.NETWORK, "SMB 远端预览不可用", e)
        RemotePreviewState.NotAvailable
    }

    internal fun <T> withDiskShare(endpoint: SmbEndpoint, password: CharArray, block: (DiskShare) -> T): T {
        val server = endpoint.serverEndpoint()
        val address = browseStep(SmbFailurePhase.AUTH) { resolveEndpoint(server, password) }
        return useSession(server, address, password, upload = false) { session ->
            val share = browseStep(SmbFailurePhase.OPERATION) { session.diskShare(endpoint.shareName) }
            block(share)
        }
    }

    /**
     * Server tests always verify the supplied password with a fresh login. A passing saved login
     * can then supply the browse and upload operations for that revision.
     */
    fun authenticate(endpoint: SmbServerEndpoint, password: CharArray) {
        val address = uploadStep(SmbOperation.CONNECT) { resolveEndpoint(endpoint, password) }
        val session = connect(endpoint, address, password, upload = true)
        if (endpoint.revision == null) session.use { /* draft authentication completed */ }
        else pool.replace(Key(endpoint, address), session)
    }

    private fun resolveEndpoint(endpoint: SmbServerEndpoint, password: CharArray): String {
        validateRevision(endpoint.revision)
        require(endpoint.host.isNotBlank() && endpoint.port in 1..65535 && endpoint.username.isNotBlank()) {
            "invalid SMB endpoint"
        }
        checkCredential(password)
        // The literal address selected by this validation is also part of the key and used to connect.
        return requireNotNull(resolve(endpoint.host).hostAddress)
    }

    private inline fun <T> useSession(
        endpoint: SmbServerEndpoint,
        address: String,
        password: CharArray,
        upload: Boolean,
        crossinline block: (SmbAuthenticatedSession) -> T,
    ): T {
        if (endpoint.revision == null) return connect(endpoint, address, password, upload).use { block(it) }
        return pool.withResource(Key(endpoint, address), { connect(endpoint, address, password, upload) }) { block(it) }
    }

    private fun connect(
        endpoint: SmbServerEndpoint,
        address: String,
        password: CharArray,
        upload: Boolean,
    ): SmbAuthenticatedSession {
        return if (upload) uploadStep(SmbOperation.AUTH) { openSession(endpoint, address, password) }
        else browseStep(SmbFailurePhase.AUTH) { openSession(endpoint, address, password) }
    }

    companion object {
        val process: SmbConnectionManager by lazy { SmbConnectionManager() }
    }
}

private inline fun <T> uploadStep(operation: SmbOperation, block: () -> T): T = try {
    block()
} catch (e: Exception) {
    throw when (e) {
        is TargetDriftIOException, is SmbPublicAddressException -> e
        is SmbConnectPhaseException -> {
            val cause = requireNotNull(e.cause)
            if (cause is IOException) RemoteNetworkFaultIOException("SMB CONNECT failed", cause)
            else SmbFaults.classify(cause, SmbOperation.CONNECT)
        }
        is SmbGuestSessionException -> RemoteAuthFaultIOException("SMB AUTH rejected", e)
        is SmbNonDiskShareException -> RemoteShareOrPathFaultIOException("SMB SHARE is not a disk share", e)
        is IOException -> RemoteNetworkFaultIOException("SMB ${operation.name} failed", e)
        else -> SmbFaults.classify(e, operation)
    }
}

private inline fun <T> browseStep(phase: SmbFailurePhase, block: () -> T): T = try {
    block()
} catch (e: Exception) {
    if (e is SmbConnectPhaseException) throw e
    throw SmbConnectPhaseException(e, phase)
}

private fun smbSessionFactory(
    timeoutSeconds: Long,
    requireEncryption: Boolean,
): (SmbServerEndpoint, String, CharArray) -> SmbAuthenticatedSession {
    require(timeoutSeconds in 1..60)
    val config = SmbConfig.builder()
        .withDialects(SMB2Dialect.SMB_3_1_1, SMB2Dialect.SMB_3_0_2, SMB2Dialect.SMB_3_0, SMB2Dialect.SMB_2_1)
        .withSigningEnabled(true).withSigningRequired(true)
        .withEncryptData(requireEncryption).withDfsEnabled(false)
        .withTimeout(timeoutSeconds, TimeUnit.SECONDS)
        // The socket reader also waits while idle. Give it time to outlive the linger window
        // while SMBJ still enforces the original deadline for each protocol request.
        .withSoTimeout(timeoutSeconds + IDLE_LINGER_SECONDS, TimeUnit.SECONDS)
        .build()
    return { endpoint, address, password -> connectSmbSession(config, timeoutSeconds, endpoint, address, password) }
}

private fun connectSmbSession(
    config: SmbConfig,
    timeoutSeconds: Long,
    endpoint: SmbServerEndpoint,
    address: String,
    password: CharArray,
): SmbAuthenticatedSession {
    val own = copyCredentialOrThrow(password)
    val auth = AuthenticationContext(endpoint.username, own, endpoint.domain.orEmpty())
    var connection: Connection? = null
    try {
        // SMBClient serializes connect and indexes its own transports by IP and port. By owning a
        // client per entry, slow peers and detached generations never share its monitor or sockets.
        connection = browseStep(SmbFailurePhase.AUTH) { SMBClient(config).connect(address, endpoint.port) }
        val session = connection.authenticate(auth)
        if (session.isGuest || session.isAnonymous) throw SmbGuestSessionException()
        OpDebugLog.info(
            OpDebugCategory.NETWORK,
            "SMB 认证成功 ${endpoint.host}:${endpoint.port} user=${endpoint.username} dialect=${connection.negotiatedProtocol.dialect}",
        )
        return SmbjSession(endpoint, session, timeoutSeconds)
    } catch (t: Throwable) {
        logSmbFailure("会话认证", endpoint, connection, share = null, t)
        try {
            connection?.close()
        } catch (closing: Exception) {
            if (closing !== t) t.addSuppressed(closing)
        }
        throw t
    } finally {
        auth.password.fill('\u0000')
        own.fill('\u0000')
    }
}

private class SmbjSession(
    private val endpoint: SmbServerEndpoint,
    private val session: Session,
    private val timeoutSeconds: Long,
) : SmbAuthenticatedSession {
    private val connection = session.connection

    override fun isHealthy(): Boolean {
        if (!connection.isConnected) return false
        return try {
            // Authenticated, signed (or encrypted) ECHO, with no dependency on share-root ACLs.
            val echo = SMB2Echo(connection.negotiatedProtocol.dialect).apply { header.sessionId = session.sessionId }
            val reply = Futures.get(session.send<SMB2Echo>(echo), timeoutSeconds, TimeUnit.SECONDS, TransportException.Wrapper)
            reply.header.statusCode == NtStatus.STATUS_SUCCESS.value
        } catch (_: TransportException) {
            false
        } catch (_: SMBRuntimeException) {
            false
        }
    }

    @Synchronized
    override fun diskShare(name: String): DiskShare = try {
        val share = session.connectShare(name)
        if (share !is DiskShare) {
            share.close()
            throw SmbNonDiskShareException()
        }
        if (!share.isConnected) throw TransportException("SMB tree disconnected")
        share
    } catch (t: Throwable) {
        logSmbFailure("打开共享", endpoint, connection, name, t)
        throw t
    }

    override fun close() {
        try {
            session.close() // SMBJ disconnects its cached trees on logoff.
        } finally {
            connection.close()
        }
    }
}

private fun logSmbFailure(
    stage: String,
    endpoint: SmbServerEndpoint,
    connection: Connection?,
    share: String?,
    error: Throwable,
) {
    val api = ((error as? SmbConnectPhaseException)?.cause ?: error) as? SMBApiException
    val headline = buildString {
        append("SMB 连接失败 阶段=").append(stage)
        append(' ').append(endpoint.host).append(':').append(endpoint.port).append(" user=").append(endpoint.username)
        if (!endpoint.domain.isNullOrBlank()) append(" domain=").append(endpoint.domain)
        if (share != null) append(" share=").append(share)
        if (api != null) append(" status=0x%08X %s".format(api.statusCode, api.status.name))
        connection?.connectionContext?.negotiatedProtocol?.dialect?.let { append(" dialect=").append(it) }
    }
    OpDebugLog.record(OpDebugCategory.NETWORK, headline, error)
}
