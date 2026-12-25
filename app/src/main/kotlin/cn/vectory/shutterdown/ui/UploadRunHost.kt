// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.content.Context
import cn.vectory.shutterdown.core.OpDebugCategory
import cn.vectory.shutterdown.core.OpDebugLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 2026-11-05 上传生命周期后台化：上传执行从 viewModelScope（随 Activity 销毁/进程回收即静默
 * 中断）移入本进程级宿主——SupervisorJob + Dispatchers.IO 的独立作用域，Activity finish/旋转不再
 * 取消上传；进程存活期间单场运行（[isActive] 防重入，与 runAllGate 互补）。前台服务
 * [UploadService] 只作生命周期宿主（持有前台通知，防止划掉任务/后台低内存杀进程），不持有队列、
 * 不触碰会话锁——锁屏不中断上传（不变量 6：后台任务与锁分离），冲突决策仍需前台手势（不变量 6：
 * 锁屏不自动回答冲突），journal/lease/CAS/fencing 全部留在 core/storage 引擎内不动。
 *
 * 停止请求与领取项共享同一个原子状态。停止后不再领取，已领取的照片继续到各自的安全边界。
 */
object UploadRunHost {

    internal val process = UploadRunRuntime()
    val runState get() = process.runState
    internal val feedback get() = process.feedback
    val isActive get() = process.isActive

    data class GroupRun(val baseline: Int, val handled: Int = 0)

    data class UploadRunState(
        val done: Int,
        val total: Int,
        val groups: Map<String, GroupRun> = emptyMap(),
        val jobGroupKeys: Map<String, String> = emptyMap(),
        val startedJobIds: Set<String> = emptySet(),
        val activeJobId: String? = null,
        val activeItemIds: Set<String> = emptySet(),
        val stopping: Boolean = false,
        val stoppedJobIds: Set<String> = emptySet(),
        val token: Any = Any(),
    ) {
        val activeGroupKey: String? get() = jobGroupKeys[activeJobId]
        val stoppingJob: Boolean get() = activeJobId in stoppedJobIds

        fun afterJobStarted(jobId: String): UploadRunState =
            copy(startedJobIds = startedJobIds + jobId, activeJobId = jobId)

        fun afterItemStarted(jobId: String, itemId: String): UploadRunState? {
            if (activeJobId != jobId || stopping || stoppingJob) return null
            check(itemId !in activeItemIds) { "duplicate in-flight upload item: $itemId" }
            return copy(activeItemIds = activeItemIds + itemId)
        }

        fun afterItemBoundary(jobId: String, itemId: String): UploadRunState {
            check(jobId == activeJobId && itemId in activeItemIds)
            val groupKey = jobGroupKeys[jobId]
            val nextGroups = if (groupKey == null) groups else {
                val group = groups[groupKey] ?: GroupRun(baseline = 0)
                groups + (groupKey to group.copy(handled = group.handled + 1))
            }
            return copy(done = done + 1, groups = nextGroups, activeItemIds = activeItemIds - itemId)
        }

        fun afterStopRequested(expectedToken: Any, jobId: String?): UploadRunState {
            if (token !== expectedToken || stopping) return this
            return when {
                jobId == null -> copy(stopping = true)
                jobId == activeJobId && !stoppingJob -> copy(stoppedJobIds = stoppedJobIds + jobId)
                else -> this
            }
        }
    }
}

internal class UploadRunRuntime(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val startService: (Context) -> Unit = { UploadService.start(it) },
) {
    private val _runState = MutableStateFlow<UploadRunHost.UploadRunState?>(null)
    val runState: StateFlow<UploadRunHost.UploadRunState?> = _runState.asStateFlow()
    private var recovery: Job? = null
    private var pendingRecovery: (() -> Job?)? = null

    internal val feedback = UploadRunFeedbackStore()

    val isActive: Boolean get() = _runState.value != null
    fun isStopRequested(): Boolean = _runState.value?.stopping == true

    /** A recovery requested during a run gets the writer before the next run. [prepare] returns a lazy job. */
    @Synchronized
    fun recoverWhenIdle(prepare: () -> Job?) {
        if (isActive) {
            pendingRecovery = prepare
        } else {
            prepare()?.let { job ->
                recovery = job
                job.start()
            }
        }
    }

    /** 发起一场后台运行：置初始进度、启动前台服务、在宿主作用域执行 [block]。已有运行中则拒绝。 */
    @Synchronized
    internal fun launchRun(
        context: Context,
        totalItems: Int,
        groupTotals: Map<String, Int> = emptyMap(),
        jobGroupKeys: Map<String, String> = emptyMap(),
        onFinished: () -> Unit = {},
        block: suspend () -> UploadRunFeedback,
    ): Boolean {
        if (isActive) return false
        val precedingRecovery = recovery
        val initial = UploadRunHost.UploadRunState(
            done = 0, total = totalItems,
            groups = groupTotals.mapValues { UploadRunHost.GroupRun(baseline = it.value) },
            jobGroupKeys = jobGroupKeys,
        )
        _runState.value = initial
        // S1：startForegroundService 可能抛（如后台 FGS 启动限制）——_runState 在 start 前已置非空，
        // 不捕获会让 isActive 永真、后续所有上传被永久拒绝。失败即复位并回报 false。
        try {
            startService(context.applicationContext)
        } catch (e: Exception) {
            feedback.publish(UploadRunFeedback("无法启动上传前台服务（${e.javaClass.simpleName}），请回到应用后重试", isError = true))
            OpDebugLog.record(OpDebugCategory.OP, "上传前台服务启动失败", e)
            publishIdle()
            return false
        }
        OpDebugLog.info(OpDebugCategory.SERVICE, "后台上传运行开始 总计=$totalItems 张")
        scope.launch {
            try {
                precedingRecovery?.join()
                feedback.publish(block())
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                OpDebugLog.record(OpDebugCategory.OP, "后台上传运行失败", e)
                feedback.publish(UploadRunFeedback("后台上传异常中断，请重试", isError = true))
            }
        }.invokeOnCompletion {
            finishRun(initial.token, onFinished)
        }
        return true
    }

    @Synchronized
    private fun finishRun(token: Any, onFinished: () -> Unit) {
        val state = _runState.value ?: return
        if (state.token !== token) return
        try {
            OpDebugLog.info(
                OpDebugCategory.SERVICE,
                "后台上传运行结束 完成=${state.done}/${state.total}${if (state.stopping) "（已请求停止）" else ""}",
            )
            onFinished()
        } finally {
            // The service observes idle and stops itself after foreground promotion, fenced by startId.
            publishIdle()
        }
    }

    /** Called under the launch/finish monitor. Install the recovery barrier before publishing idle. */
    private fun publishIdle() {
        val nextRecovery = pendingRecovery?.invoke()
        pendingRecovery = null
        if (nextRecovery != null) recovery = nextRecovery
        _runState.value = null
        nextRecovery?.start()
    }

    /** CAS orders every claim against a stop request, including claims from different workers. */
    fun tryStartItem(jobId: String, itemId: String): Boolean {
        while (true) {
            val current = _runState.value ?: return false
            val next = current.afterItemStarted(jobId, itemId) ?: return false
            if (_runState.compareAndSet(current, next)) return true
        }
    }

    fun onItemBoundary(jobId: String, itemId: String) {
        _runState.update { it?.afterItemBoundary(jobId, itemId) }
    }

    fun tryStartJob(jobId: String): Boolean {
        while (true) {
            val current = _runState.value ?: return false
            if (current.stopping) return false
            check(current.activeJobId == null)
            if (_runState.compareAndSet(current, current.afterJobStarted(jobId))) return true
        }
    }

    fun onJobFinished(jobId: String) {
        _runState.update { state ->
            if (state?.activeJobId == jobId) {
                // runJob joins the workers before returning or propagating cancellation.
                state.copy(activeJobId = null, activeItemIds = emptySet())
            } else state
        }
    }

    fun requestStop(expectedToken: Any, jobId: String? = null): Boolean {
        while (true) {
            val current = _runState.value ?: return false
            val next = current.afterStopRequested(expectedToken, jobId)
            if (next === current) return false
            if (_runState.compareAndSet(current, next)) {
                OpDebugLog.info(OpDebugCategory.SERVICE, "用户请求停止上传（已领取项处理完后停）")
                return true
            }
        }
    }
}

/** Identity distinguishes separate runs even when they produce the same message. */
class UploadRunFeedback internal constructor(internal val text: String, internal val isError: Boolean = false)

/** Results survive Activity recreation and stay in publication order until acknowledged. */
internal class UploadRunFeedbackStore {
    private val state = MutableStateFlow<List<UploadRunFeedback>>(emptyList())
    val pending = state.map { it.firstOrNull() }.distinctUntilChanged()

    fun publish(result: UploadRunFeedback) { state.update { it + result } }

    fun acknowledge(result: UploadRunFeedback) {
        state.update { if (it.firstOrNull() === result) it.drop(1) else it }
    }

    suspend fun consumeWhen(visible: Flow<Boolean>, show: suspend (UploadRunFeedback) -> Unit) {
        pending.filterNotNull().collect { result ->
            visible.first { it }
            if (state.value.firstOrNull() === result) {
                show(result)
                acknowledge(result)
            }
        }
    }
}
