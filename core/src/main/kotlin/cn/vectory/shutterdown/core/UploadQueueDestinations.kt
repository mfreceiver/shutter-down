// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

internal fun UploadQueueStore.effectiveTarget(jobId: String, frozen: TargetSnapshot): TargetSnapshot =
    currentTargetSnapshot(jobId)?.takeIf {
        it.serverId == frozen.serverId && it.configVersion == frozen.configVersion &&
            (frozen.endpoint == null || it.endpoint == frozen.endpoint)
    } ?: resolveUploadTarget(frozen)

/** Resolves execution adapters and enforces the frozen endpoint before remote access. */
internal class UploadQueueDestinations(
    private val store: UploadQueueStore,
    private val remoteFactory: (TargetSnapshot) -> RemoteTargetPort,
    maxLegacyRemotes: Int,
    private val previewMaxBytes: Long,
) {
    // Stateful stand-ins own their simulated files, so retain them across operations.
    private val statefulRemotes = mutableMapOf<Pair<String, TargetSnapshot>, RemoteTargetPort>()
    // Legacy snapshots without a frozen endpoint can accumulate indefinitely as old jobs are
    // visited. Keep recent adapters for reuse across workers and resolve evicted entries normally.
    private val legacyRemotes = object : LinkedHashMap<Pair<String, TargetSnapshot>, RemoteTargetPort>(
        16, 0.75f, true,
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, TargetSnapshot>, RemoteTargetPort>?): Boolean =
            size > maxLegacyRemotes
    }

    fun remoteFor(jobId: String, snapshot: TargetSnapshot): RemoteTargetPort {
        val key = jobId to snapshot
        if (snapshot.endpoint != null) return synchronized(statefulRemotes) {
            statefulRemotes[key] ?: remoteFactory(snapshot).also {
                if (it !is StatelessRemoteTarget) statefulRemotes[key] = it
            }
        }
        return synchronized(legacyRemotes) { legacyRemotes.getOrPut(key) { remoteFactory(snapshot) } }
    }

    /** Endpoint-freeze guard: the server row's configVersion has moved past the job's frozen value. The job
     *  never silently re-resolves host/port/user, and the (current) password is not fetched in that state.
     *  The item lands FAILED with a re-create hint; lease released like other pre-advance failures. */
    fun guardEndpointFrozen(item: UploadItem): UploadItem? {
        if (!store.targetChangedSince(item.target)) return null
        val failed = store.save(item.copy(state = ItemState.FAILED, note = "服务器配置已变更，请重新发起上传"))
        OpDebugLog.info(OpDebugCategory.UPLOAD, "服务器配置已变更，拒绝推进 item=${item.id}")
        store.releaseUploadLease(failed)
        return failed
    }

    /** S11/S12 remote content preview. Only [RemotePreviewSupport] remotes can serve it; unknown items,
     *  identity mismatches and absent files all report [RemotePreviewState.NotAvailable].
     *  2026-11-03：预览同受配置漂移门禁——configVersion 已越过任务冻结值时直接
     *  NotAvailable（不建 adapter、不取密、不调远端；冲突页自动订阅也不可达旧端点）。
     *  2026-11-03：门禁只在入口查一次，取密闭包是 per-op 的——入口通过后、
     *  Loading 已发出、readPreview 的取密边界抛出的 TargetDriftIOException 必须在**预览边界**
     *  转为 NotAvailable（收集协程是 UI collectAsStateWithLifecycle，异常穿透即崩溃）；取消语义
     *  （CancellationException 继续上抛）不受影响。 */
    fun remotePreview(itemId: String, identity: RemoteIdentity): Flow<RemotePreviewState> = flow {
        val job = store.jobIds().firstOrNull { id -> store.itemsOf(id).any { it.id == itemId } }
        val item = job?.let { store.itemsOf(it).firstOrNull { entry -> entry.id == itemId } }
        if (job == null || item == null || store.targetChangedSince(item.target)) {
            emit(RemotePreviewState.NotAvailable)
            return@flow
        }
        val destination = item.attemptTarget ?: run {
            emit(RemotePreviewState.NotAvailable)
            return@flow
        }
        val remote = remoteFor(job, destination)
        if (remote !is RemotePreviewSupport) {
            emit(RemotePreviewState.NotAvailable)
            return@flow
        }
        emit(RemotePreviewState.Loading)
        val read = try {
            withContext(Dispatchers.IO) { remote.readPreview(item.finalOutputName, identity, previewMaxBytes) }
        } catch (c: CancellationException) {
            throw c
        } catch (e: TargetDriftIOException) {
            // 入口通过后、密码回调前用户保存了新配置（mid-op 漂移）：预览收尾为 NotAvailable，
            // 绝不让 TargetDriftIOException 穿出 flow 崩溃收集协程。
            RemotePreviewState.NotAvailable
        } catch (e: Exception) {
            // 远端预览是只读旁路：传输/会话断裂/建连故障只能降级为
            // NotAvailable，绝不让异常穿出 flow 打死界面收集协程；取消仍原样传播。
            OpDebugLog.record(OpDebugCategory.NETWORK, "远端预览不可用 item=${item.id}", e)
            RemotePreviewState.NotAvailable
        }
        emit(read)
    }.flowOn(Dispatchers.IO)
}
