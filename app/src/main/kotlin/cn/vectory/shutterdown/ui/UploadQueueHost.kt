// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.app.Application
import android.util.Log
import cn.vectory.shutterdown.core.FrozenEndpoint
import cn.vectory.shutterdown.core.GestureValidator
import cn.vectory.shutterdown.core.RemoteCapability
import cn.vectory.shutterdown.core.RemoteTargetPort
import cn.vectory.shutterdown.core.SingleWriterUploadQueue
import cn.vectory.shutterdown.core.TargetSnapshot
import cn.vectory.shutterdown.core.UploadQueueStore
import cn.vectory.shutterdown.core.UploadRemotePresentation
import cn.vectory.shutterdown.core.OpDebugCategory
import cn.vectory.shutterdown.core.OpDebugLog
import cn.vectory.shutterdown.core.RemoteAuthFaultIOException
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.VaultResult
import cn.vectory.shutterdown.platform.imaging.AndroidImageRenderer
import cn.vectory.shutterdown.platform.smb.SmbConnectionManager
import cn.vectory.shutterdown.platform.smb.SmbEndpoint
import cn.vectory.shutterdown.platform.smb.SmbRemoteTarget
import cn.vectory.shutterdown.platform.smb.SmbServerRevision
import cn.vectory.shutterdown.storage.VaultRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Clock
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** A process shares one queue and its writer mutex across Activity recreation. */
object UploadQueueHost {
    internal val process = UploadQueueRuntime()
}

internal class UploadQueueRuntime(
    val runHost: UploadRunRuntime = UploadRunHost.process,
    private val hostScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val storeFor: (VaultRepository) -> UploadQueueStore = VaultRepository::uploadStore,
    private val remoteOverride: ((TargetSnapshot) -> RemoteTargetPort)? = null,
    private val startupRecoverHook: suspend (SingleWriterUploadQueue) -> VaultResult<Unit> =
        SingleWriterUploadQueue::resumeAll,
) {
    class Attachment internal constructor(
        val queue: SingleWriterUploadQueue,
        val store: UploadQueueStore,
        private val unbind: () -> Unit,
    ) : AutoCloseable {
        override fun close() = unbind()
    }

    private enum class RecoveryState { Pending, Running, Done }

    private class SessionBinding(val validator: GestureValidator)
    private class QueueResources(val queue: SingleWriterUploadQueue, val store: UploadQueueStore)

    @Volatile private var resources: QueueResources? = null
    private val currentBinding = AtomicReference<SessionBinding?>()
    private val recovery = AtomicReference(RecoveryState.Pending)

    internal val gestures = GestureValidator { gesture ->
        val bound = currentBinding.get()
        bound != null && bound.validator.isCurrent(gesture) && currentBinding.get() === bound
    }

    /** 服务端配置快照供同步的远端工厂解析。 */
    @Volatile private var serversById: Map<String, Server> = emptyMap()
    private val smbManager = SmbConnectionManager.process
    private val renderer = AndroidImageRenderer()

    @Synchronized
    fun attach(application: Application, session: SessionViewModel, repository: VaultRepository): Attachment {
        val attached = resources ?: buildQueue(application, repository).also { resources = it }
        val bound = SessionBinding(session.gestureValidator)
        currentBinding.set(bound)
        return Attachment(attached.queue, attached.store) { currentBinding.compareAndSet(bound, null) }
    }

    private fun buildQueue(application: Application, repository: VaultRepository): QueueResources {
        val store = storeFor(repository)
        val queue = SingleWriterUploadQueue(
            store = store,
            remoteFactory = remoteOverride ?: { snapshot ->
                // 2026-11-05：上传以**当前保存的目标**为准。引擎（SingleWriterUploadQueue.remoteFor）
                // 已在此前解析：工厂收到的 snapshot 是当前 Target/Server 行的最新 share/directory/endpoint
                // （store.currentTargetSnapshot(jobId)）；仅当 Target 已删除时才回退任务创建时冻结的快照。
                // 凭据按本（生效）快照的 serverId+configVersion 解密（VaultRepository.kt，版本不符即抛
                // TargetDriftIOException）——防密码漂移语义不变；服务器连接配置漂移仍被引擎
                // guardEndpointFrozen 先行拒绝。
                val endpoint = endpointFor(snapshot)
                when {
                    endpoint == null -> MissingServerRemoteTarget()
                    else -> {
                        // 2026-11-05 诊断日志：每次构造端点都记（适配器按需创建后为每项/每次预览一次）；目录为空记 根。
                        OpDebugLog.info(
                            OpDebugCategory.NETWORK,
                            "SMB 端点 share=${snapshot.share} directory=${snapshot.directory.ifEmpty { "(根)" }}"
                        )
                        RealSmbRemoteTarget(
                            manager = smbManager,
                            endpoint = SmbEndpoint(
                                host = endpoint.host, port = endpoint.port, username = endpoint.username,
                                domain = endpoint.domain, shareName = snapshot.share, directory = snapshot.directory,
                                revision = SmbServerRevision(snapshot.serverId, snapshot.configVersion),
                            ),
                            // Keystore decrypt per network operation; the adapter zeroes each array after use.
                            // 2026-11-03：取密绑定任务冻结的 configVersion（行+密文同一事务读取，
                            // 版本不符即抛 TargetDriftIOException）——渲染中/两次 SMB 操作间改配置后，下一次
                            // 操作在解密边界被拒，绝不拿当前密码认证冻结的旧端点（消除 guard TOCTOU）。
                            password = {
                                // 2026-11-05 调试日志需求：每次解密取密记短指纹（前 8 hex，截断取舍见
                                // CredentialFingerprints）——只记 来源/指纹，不记密码本身。
                                runBlocking { repository.serverPassword(snapshot.serverId, snapshot.configVersion) }
                                    ?.also { pw ->
                                        OpDebugLog.info(
                                            OpDebugCategory.NETWORK,
                                            "上传取密 来源=已保存 指纹=${cn.vectory.shutterdown.core.CredentialFingerprints.short(pw)}",
                                        )
                                    }
                                    ?: throw RemoteAuthFaultIOException()
                            },
                            stagedBytes = { staged -> requireNotNull(store.stagedBytes(staged.localName)) },
                        )
                    }
                }
            },
            remotePresentation = { snapshot ->
                UploadRemotePresentation(replaceSupported = endpointFor(snapshot) != null &&
                    RemoteCapability.GUARDED_REPLACE in SmbRemoteTarget.SUPPORTED_CAPABILITIES)
            },
            renderUploadJpeg = { photoId, revision -> renderUploadJpeg(application, repository, photoId, revision) },
            gestures = gestures,
            tryStartJob = runHost::tryStartJob,
            onJobFinished = runHost::onJobFinished,
            tryStartItem = runHost::tryStartItem,
            onItemBoundary = runHost::onItemBoundary,
            clock = Clock.systemUTC(),
        )
        hostScope.launch(ioDispatcher) {
            repository.servers.collect { list ->
                val previous = serversById
                val current = list.associateBy(Server::id)
                serversById = current
                for ((id, server) in current) {
                    if (previous[id]?.configVersion != server.configVersion && server.configVersion > 0) {
                        smbManager.evictServer(id, server.configVersion - 1)
                    }
                }
                for ((id, server) in previous) {
                    if (id !in current) smbManager.evictServer(id, server.configVersion)
                }
            }
        }
        return QueueResources(queue, store)
    }

    private fun endpointFor(snapshot: TargetSnapshot): FrozenEndpoint? =
        snapshot.endpoint ?: serversById[snapshot.serverId]?.let {
            FrozenEndpoint(it.host, it.port, it.username, it.domain)
        }

    /** Successful recovery runs once per process. An interrupted or failed pass can be requested again. */
    fun startupRecover() {
        val queue = resources?.queue ?: return
        if (recovery.get() != RecoveryState.Pending) return
        runHost.recoverWhenIdle {
            if (!recovery.compareAndSet(RecoveryState.Pending, RecoveryState.Running)) return@recoverWhenIdle null
            hostScope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
                try {
                    if (startupRecoverHook(queue) is VaultResult.Success) recovery.set(RecoveryState.Done)
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Exception) {
                    val failureType = e.javaClass.name
                    Log.w("UploadQueueHost", "startup resumeAll failed type=$failureType")
                    OpDebugLog.info(OpDebugCategory.OP, "启动恢复失败（$failureType）")
                }
            }.also { job ->
                job.invokeOnCompletion { recovery.compareAndSet(RecoveryState.Running, RecoveryState.Pending) }
            }
        }
    }

    /** Upload output invariants (q80, white bg, sRGB, capture-time-only EXIF) come from the platform renderer —
     *  never re-implemented here. */
    private suspend fun renderUploadJpeg(
        application: Application,
        repository: VaultRepository,
        photoId: String,
        expectedRevision: Long,
    ): VaultResult<ByteArray> = withContext(ioDispatcher) {
        val input = repository.uploadRenderInput(photoId, expectedRevision)
            ?: return@withContext VaultResult.Rejected("photo missing or revision changed at render")
        // 2026-12-13：上传 JPG 必须携带拍摄时间；缺失时失败关闭，绝不猜一个时间。
        val captureTime = input.captureTime
            ?: return@withContext VaultResult.Rejected("capture time missing at render")
        // The renderer requires the target NOT to exist (its own createNewFile is the exclusivity proof),
        // so a unique never-created path is generated here instead of File.createTempFile (which would
        // pre-create the file and make every export fail).
        val cacheDir = application.cacheDir
        var output: File
        do {
            output = File(cacheDir, "up-render-$photoId-${UUID.randomUUID()}.jpg")
        } while (output.exists() && !output.delete())
        try {
            when (val rendered = renderer.exportJpeg(input.asset.file, output, captureTime)) {
                is VaultResult.Success -> VaultResult.Success(output.readBytes())
                is VaultResult.Unsupported -> rendered
                is VaultResult.NeedsValidation -> rendered
                is VaultResult.Rejected -> rendered
                is VaultResult.Failure -> rendered
            }
        } finally {
            output.delete()
        }
    }
}
