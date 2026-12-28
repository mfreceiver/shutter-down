// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.app.Application
import androidx.core.content.edit
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import cn.vectory.shutterdown.core.ConflictDecision
import cn.vectory.shutterdown.core.GestureValidator
import cn.vectory.shutterdown.core.SingleWriterUploadQueue
import cn.vectory.shutterdown.core.ItemState
import cn.vectory.shutterdown.core.TransferProgress
import cn.vectory.shutterdown.core.UnlockedUserGesture
import cn.vectory.shutterdown.core.UploadHistoryEntry
import cn.vectory.shutterdown.core.UploadItem
import cn.vectory.shutterdown.core.UploadJobDetail
import cn.vectory.shutterdown.core.UploadJobSummary
import cn.vectory.shutterdown.core.UploadQueueStore
import cn.vectory.shutterdown.core.toUserMessage
import cn.vectory.shutterdown.core.VaultResult
import cn.vectory.shutterdown.storage.VaultRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Activity-scoped upload host. Configured endpoints use [RealSmbRemoteTarget]
 * (SmbConnectionManager + per-operation Keystore decrypt). Per-NAS verification remains a separate PoC.
 * 2026-11-05：队列引擎本体（含 smbManager/远端工厂/渲染器）移入进程级
 * [UploadQueueHost]——本 VM 只是它的 UI 视图，不再每 VM 一份实例（单写者不变量恢复）。
 */
class UploadViewModel internal constructor(
    application: Application,
    private val session: SessionViewModel,
    private val uploadStore: UploadQueueStore,
    val queue: SingleWriterUploadQueue,
    private val actionDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val runHost: UploadRunRuntime = UploadRunHost.process,
    private val gestureValidator: GestureValidator = session.gestureValidator,
) : AndroidViewModel(application) {

    constructor(application: Application, session: SessionViewModel, repository: VaultRepository) :
        this(application, session, repository, UploadQueueHost.process)

    private constructor(
        application: Application,
        session: SessionViewModel,
        repository: VaultRepository,
        host: UploadQueueRuntime,
    ) : this(application, session, host, host.attach(application, session, repository))

    private constructor(
        application: Application,
        session: SessionViewModel,
        host: UploadQueueRuntime,
        attachment: UploadQueueRuntime.Attachment,
    ) : this(
        application, session, attachment.store, attachment.queue,
        runHost = host.runHost, gestureValidator = host.gestures,
    ) {
        addCloseable(attachment)
        host.startupRecover()
    }

    // flowOn before stateIn: the jobs/job cold chains start with an immediate onStart emission that
    // synchronously reads the Room-backed store (assertNotMainThread). viewModelScope is Main.immediate,
    // so without this hop the Tasks tab's first subscription crashes the process even on an empty store.
    //
    // 2026-11-05 空态闪现修复：null 哨兵——null = 首次加载未完成（UI 显示加载态，不得渲染「暂无待上传」空态），
    // 非 null（含空表）= 已加载。旧初值 emptyList() 让上传页首帧就把"尚未加载"当成"确实为空"。
    val jobsOrNull: StateFlow<List<UploadJobSummary>?> =
        queue.jobs.flowOn(Dispatchers.IO)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** VM 内部读当前任务快照：未加载视同空（与旧 emptyList 初值语义一致，仅内部决策用，不用于 UI 空态）。 */
    private val currentJobs: List<UploadJobSummary> get() = jobsOrNull.value.orEmpty()

    /** 上传任务页「历史已上传」：已核实成功项的任务级摘要（新到旧）。展示表读取，同样需 IO 线程；
     *  与 [jobsOrNull] 配合使用：仍有未决项（unresolved>0）的任务由 UI 过滤，留在上区处理。
     *  null 哨兵同 [jobsOrNull]：未加载时 UI 不显示「暂无上传历史」。 */
    val history: StateFlow<List<UploadHistoryEntry>?> =
        uploadStore.jobUpdates().onStart { emit(Unit) }.map { uploadStore.uploadHistory() }.flowOn(Dispatchers.IO)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** 清除历史展示记录（用户明确要求无确认）：只删展示行，不触及 job/item/回执/高水位/lease/journal。 */
    fun clearHistory(jobIds: Collection<String>) {
        if (jobIds.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            try { uploadStore.clearUploadHistory(jobIds) } catch (_: kotlinx.coroutines.CancellationException) {
            } catch (_: Exception) { fail("清除历史失败，请重试") }
        }
    }

    val progress: StateFlow<Map<String, TransferProgress>> =
        queue.transferProgress.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    private val mutableUi = MutableStateFlow(UploadUiState())
    val ui: StateFlow<UploadUiState> = mutableUi.asStateFlow()

    private val sendLock = Any()
    private val mutableSendSession = MutableStateFlow<SendSession?>(null)
    val sendSession: StateFlow<SendSession?> = mutableSendSession.asStateFlow()

    private val recents = application.getSharedPreferences("send_recent_targets", Application.MODE_PRIVATE)
    internal val recentTargetIds: List<String>
        get() = (0..2).mapNotNull { recents.getString("target_$it", null) }

    private fun recordRecentTarget(targetId: String) {
        val updated = (listOf(targetId) + recentTargetIds).distinct().take(3)
        recents.edit {
            updated.forEachIndexed { index, id -> putString("target_$index", id) }
        }
    }

    fun openSend(ids: Set<String>, source: SelectionState? = null) = synchronized(sendLock) {
        if (mutableSendSession.value == null && ids.isNotEmpty()) {
            mutableSendSession.value = SendSession(ids.toSet(), source)
        }
    }

    fun dismissSend() = synchronized(sendLock) {
        val current = mutableSendSession.value
        if (current?.submittingTargetId == null && current?.success == null) mutableSendSession.value = null
    }

    fun consumeSendSuccess() = synchronized(sendLock) {
        if (mutableSendSession.value?.success != null) mutableSendSession.value = null
    }

    fun submitSend(ids: Set<String>, targetId: String, label: String) {
        val frozenIds = ids.toSet()
        val gesture = synchronized(sendLock) {
            val current = mutableSendSession.value
            if (current == null || frozenIds.isEmpty() || !current.ids.containsAll(frozenIds) || current.submittingTargetId != null || current.success != null) return
            val captured = session.gestureOrNull()
            if (captured == null) {
                mutableSendSession.value = current.copy(error = "请先解锁应用，再发送")
                return
            }
            mutableSendSession.value = current.copy(submittingTargetId = targetId, error = null)
            captured
        }
        viewModelScope.launch(actionDispatcher) {
            try {
                val result = queue.createJob(frozenIds.toList(), targetId, gesture)
                synchronized(sendLock) {
                    val current = mutableSendSession.value ?: return@synchronized
                    mutableSendSession.value = when (result) {
                        is VaultResult.Success -> {
                            // A preference write must never turn a committed enqueue into a retry.
                            val _ = runCatching { recordRecentTarget(targetId) }
                            current.copy(submittingTargetId = null, success = SendSuccess(frozenIds, label))
                        }
                        else -> current.copy(submittingTargetId = null, error = present(result))
                    }
                }
            } catch (c: kotlinx.coroutines.CancellationException) {
                synchronized(sendLock) {
                    mutableSendSession.value = mutableSendSession.value?.copy(submittingTargetId = null)
                }
                throw c
            } catch (e: Exception) {
                cn.vectory.shutterdown.core.OpDebugLog.record(cn.vectory.shutterdown.core.OpDebugCategory.OP, "发送失败", e)
                synchronized(sendLock) {
                    mutableSendSession.value = mutableSendSession.value?.copy(submittingTargetId = null, error = "操作失败，请重试")
                }
            }
        }
    }

    private val jobDetails = UploadJobDetailSubscriptions(viewModelScope, queue::job)

    internal fun jobDetail(jobId: String): StateFlow<UploadJobDetailState> = jobDetails[jobId]

    /** 用户在上传页对一个目标触发上传（执行该目标下全部待上传任务）。
     *  2026-11-05：执行移入 [UploadRunHost] 进程级作用域 + 前台服务——Activity 销毁/退出应用/
     *  锁屏不再中断上传；UI busy 仍随运行置位/复位。 */
    fun runGroup(jobIds: List<String>) {
        val gesture = session.gestureOrNull() ?: return fail("请先解锁应用，再上传")
        startBackgroundRun(jobIds, gesture)
    }

    /** 是否有后台上传运行中——直接暴露进程级运行状态；TRANSFERRING 遗留项在无运行时显示「已中断」，不冒认进行中。 */
    val runState = runHost.runState

    internal fun stopRun(token: Any) {
        if (runHost.requestStop(token)) message("正在完成当前照片，剩余照片保留待上传")
    }

    internal fun stopJob(token: Any, jobId: String) {
        if (runHost.requestStop(token, jobId)) message("正在完成当前照片，本批剩余照片保留待上传")
    }

    /** 后台运行的公共入口：防重入（与 runAllGate 互补，runGroup 无 gate 由此兜底）、算通知初始张数
     *  （可推进项 + 将自动重试的失败项），块体在宿主作用域执行。
     *  S2/S5（2026-11-05）：返回是否真正启动——调用方（runAllPending）在 false 时
     *  释放 runAllGate，杜绝"上传已在进行"永久卡死；不再置 UI busy——后台运行状态由
     *  [runState] 表达，busy 仅属于前台单项操作（发送/撤回/冲突决议），与后台运行解耦。 */
    private fun startBackgroundRun(
        jobIds: List<String>,
        gesture: UnlockedUserGesture,
        gate: RunAllGate? = null,
    ): Boolean {
        if (runHost.isActive) return fail("上传已在进行，请勿重复触发").let { false }
        if (jobIds.isEmpty()) return fail("该目标没有待上传的照片").let { false }
        // Freeze the initial group totals and job order for this run.
        val ids = jobIds.toList()
        val jobs = currentJobs.filter { it.jobId in ids }
        val total = jobs.sumOf { it.counts.startable + it.counts.failedAutoRetryable }
        val jobGroupKeys = jobs.associate { it.jobId to tasksGroupKey(it) }
        val queueForRun = queue
        val hostForRun = runHost
        val validator = gestureValidator
        return hostForRun.launchRun(
            getApplication(), total, computeRunGroupTotals(jobs, ids), jobGroupKeys,
            onFinished = { gate?.leave() },
        ) {
            runJobIds(queueForRun, hostForRun, ids, gesture, validator)
        }
    }

    /** 聚合级防重入门闩（2026-11-03）：runAllPending 是全场聚合，执行中重复触发
     *  直接拒绝——否则运行中的任务会被重复入队（engine pump 串行，但反馈与进度语义都会失真）。
     *  抽出为独立类型以钉住 CAS 生命周期语义：**异常/取消后 finally 必须释放**，门闩永不卡死
     *  （[RunAllGateTest] 覆盖异常与取消后的释放）。 */
    private val runAllGate = RunAllGate()

    /** 待上传 tab FAB（2026-11-03）：触发全部仍有可推进项的任务——含 startable（QUEUED/STAGED/
     *  TRANSFERRING，与 runJob 同源的 counts.startable）**和失败项**（failedAutoRetryable=全部 FAILED，
     *  含 RENAME_ISSUED 未决提交，先经 queue.retry 自动重试再推进，2026-11-04 "失败后直接
     *  重新上传"）；按目标顺序执行，聚合复用 [runJobIds] 的逐任务语义。
     *
     *  2026-11-05：上传任务页顶栏「全部上传」复用本入口（传入 [tasksUploadAllJobIds] 按页面分组顺序算出的 jobIds）。
     *  **一次聚合 = 一个 UploadRunHost 运行（单写者）**，不是逐组各起一个 run——startBackgroundRun 在
     *  UploadRunHost.isActive 时拒绝并发，逐组各起会被第二组拒绝；聚合在同一运行里按任务顺序推进。
     *  与「上传」按钮同样需要前台解锁手势（[runJobIds] 内复核）。 */
    fun runAllPending(jobIds: List<String>? = null) {
        val gesture = session.gestureOrNull() ?: return fail("请先解锁应用，再上传")
        // S2（2026-11-05）：拒绝路径全部经 beginAggregateRun 释放 gate——
        // hasWork 为空或 start 被拒（isActive/FGS 启动失败）时 leave()，杜绝 gate 泄漏
        // 导致的永久"上传已在进行"。可测语义钉在 RunAllGateRejectionPathTest。
        val ids = jobIds ?: pendingUploadJobIds(currentJobs)
        beginAggregateRun(
            gate = runAllGate,
            hasWork = { ids.isNotEmpty() },
            start = { startBackgroundRun(ids, gesture, runAllGate) },
            reject = ::fail,
        )
    }

    /** 撤回：把已发送待上传的一组照片撤回图库（需前台解锁；传输中/冲突/待核对/
     *  FAILED+RENAME_ISSUED 任一存在即整组拒绝——engine 侧仅拒绝
     *  RENAME_ISSUED 的 FAILED）。成功后回调 [onDone]（主界面用来退出选取态：撤回收尾
     *  不让顶栏停留在隐藏任务的选取模式）。 */
    fun unsend(photoIds: Set<String>, onDone: () -> Unit = {}) = actWithGesture("撤回") { gesture ->
        when (val result = queue.unsend(photoIds, gesture)) {
            is VaultResult.Success -> {
                // 2026-11-03：漂移未清理的远端 part 在操作反馈里显式警告——整组 SKIPPED
                // 后 unresolved 归零、任务从列表过滤，只靠行 note 不可发现。
                // 残留成因二分（漂移 / IO 清理失败），反馈文案成因中立——不再断言
                // "因服务器配置已变更"（真实网络故障的残留不得误写配置变更），具体成因看行 note。
                val residue = result.value.manualCleanupParts
                message(
                    if (residue.isEmpty()) "已撤回到图库"
                    else "已撤回到图库。其中 ${residue.size} 项未能确认清理远端临时文件" +
                        "（${residue.joinToString("、")}），可能残留在 NAS 上，请人工核对清理。"
                )
                onDone()
            }
            else -> fail(present(result))
        }
    }

    // v0.1.6：UI 层独立「重试」按钮已移除；2026-11-04 "失败后直接重新上传"——
    // 失败项的恢复入口就是「上传」按钮本身（runJobIds 先 retry 再 runJob），不再有单独重试 UI。
    // core/storage 的 queue.retry 保留并重新成为该路径的引擎。

    /** S11: answer one conflict with a CURRENT gesture; records snapshot-changed / rename-again feedback. */
    fun decide(itemId: String, decision: ConflictDecision) {
        val scope = DecisionScope.Item(itemId)
        actWithGesture("处理冲突", scope) { gesture ->
            when (val result = queue.decide(itemId, decision, gesture)) {
                is VaultResult.Success -> {
                    val item = result.value
                    if (item.state != ItemState.CONFLICT_WAITING) return@actWithGesture
                    when {
                        !gestureValidator.isCurrent(gesture) -> decisionError(scope, RELOCKED)
                        decision is ConflictDecision.Replace && item.replaceUnsupported ->
                            decisionError(scope, "此 NAS 不支持替换，请改名或跳过")
                        decision is ConflictDecision.Replace ->
                            mutableUi.update { it.copy(decisionFeedback = DecisionFeedback(scope, snapshotChanged = true)) }
                        decision == ConflictDecision.RenameWithCrc32 ->
                            decisionError(scope, "改名后的名字也已存在，请选择替换或跳过")
                    }
                }
                else -> decisionError(scope, present(result))
            }
        }
    }

    /** One click authorizes the batch; each item still goes through the queue's gesture check. */
    fun decideAll(itemIds: List<String>, decision: ConflictDecision) {
        val scope = DecisionScope.Batch(itemIds.toSet())
        if (decision is ConflictDecision.Replace) return decisionError(scope, "替换必须逐张确认，不提供批量替换")
        actWithGesture("批量处理冲突", scope) { gesture ->
            var done = 0
            for (itemId in itemIds) {
                val result = queue.decide(itemId, decision, gesture)
                // A stale gesture can return Success with the original waiting item from the queue.
                val settled = result is VaultResult.Success && result.value.state != ItemState.CONFLICT_WAITING
                if (!settled && !gestureValidator.isCurrent(gesture)) {
                    if (done > 0) message("已批量处理 $done 项")
                    return@actWithGesture decisionError(scope, RELOCKED)
                }
                if (result is VaultResult.Success) done++
            }
            if (done > 0) message("已批量处理 $done 项") else decisionError(scope, "没有可批量处理的冲突项")
        }
    }

    /** S12: re-run the ownership/content proof. */
    fun recheck(itemId: String) = act("重新检查") {
        when (val result = queue.recheck(itemId)) {
            is VaultResult.Success -> message("已重新检查")
            else -> fail(present(result))
        }
    }

    /** S12: give up on an unresolved item — photo returns to the active area, never archived. */
    fun abandonReconcile(itemId: String) = actWithGesture("跳过核对") { gesture ->
        when (val result = queue.abandonReconcile(itemId, gesture)) {
            // The skipped row may leave the active list, so carry its cleanup result into feedback.
            is VaultResult.Success -> message(result.value.note ?: "已跳过")
            else -> fail(present(result))
        }
    }

    /** 2026-11-03 出口：配置已漂移的 FAILED/SKIPPED+RENAME_ISSUED（未决提交）行，经用户
     *  显式确认后本地放弃。不发起远端调用、不读取当前密码；远端可能已存在重命名产物，行内
     *  note 会提示人工核对。安全前提详见 UploadQueuePort.abandonDriftedRenameIssued 的 KDoc。 */
    fun abandonDriftedRenameIssued(itemId: String) = actWithGesture("放弃未决提交") { gesture ->
        when (val result = queue.abandonDriftedRenameIssued(itemId, gesture)) {
            is VaultResult.Success -> message("已放弃该未决提交；远端可能已存在最终文件，请人工核对")
            else -> fail(present(result))
        }
    }

    fun clearDecisionFeedback() = mutableUi.update { it.copy(decisionFeedback = null) }

    fun clearMessage() = mutableUi.update { it.copy(message = null) }

    fun clearError() = mutableUi.update { it.copy(error = null) }


    private fun actWithGesture(
        label: String,
        decisionScope: DecisionScope? = null,
        block: suspend (UnlockedUserGesture) -> Unit,
    ) {
        // Capture at the click boundary before the dispatcher can defer the work to a later epoch.
        val gesture = session.gestureOrNull() ?: return reportActionError("请先解锁应用，再$label", decisionScope)
        act(label, decisionScope) { block(gesture) }
    }

    private fun act(label: String, decisionScope: DecisionScope? = null, block: suspend () -> Unit) {
        viewModelScope.launch(actionDispatcher) {
            mutableUi.update { it.copy(busy = true, error = if (decisionScope == null) null else it.error) }
            try { block() } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (e: Exception) {
                // 调试日志（2026-11-04 需求）：act 的泛化失败提示无细节，这里保留异常供设置→异常日志查看。
                cn.vectory.shutterdown.core.OpDebugLog.record(cn.vectory.shutterdown.core.OpDebugCategory.OP, "$label 失败", e)
                reportActionError("操作失败，请重试", decisionScope)
            } finally { mutableUi.update { it.copy(busy = false) } }
        }
    }

    private fun reportActionError(text: String, decisionScope: DecisionScope?) {
        if (decisionScope == null) fail(text) else decisionError(decisionScope, text)
    }

    private fun decisionError(scope: DecisionScope, text: String) =
        mutableUi.update { it.copy(decisionFeedback = DecisionFeedback(scope, message = text)) }

    private fun message(text: String) = mutableUi.update { it.copy(message = text) }
    private fun fail(text: String) = mutableUi.update { it.copy(error = text) }

    companion object {
        fun factory(application: Application, session: SessionViewModel, repository: VaultRepository): ViewModelProvider.Factory =
            factory(application, session, repository, UploadQueueHost.process)

        internal fun factory(
            application: Application,
            session: SessionViewModel,
            repository: VaultRepository,
            host: UploadQueueRuntime,
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                UploadViewModel(application, session, repository, host) as T
        }
    }
}

private const val RELOCKED = "应用已重新锁定，请重新操作"

private suspend fun runJobIds(
    queue: SingleWriterUploadQueue,
    runHost: UploadRunRuntime,
    jobIds: List<String>,
    gesture: UnlockedUserGesture,
    validator: GestureValidator,
): UploadRunFeedback {
    if (!validator.isCurrent(gesture)) return UploadRunFeedback(RELOCKED, isError = true)
    var ran = 0
    var retried = 0
    var stillFailed = 0
    var lastError: String? = null
    for (outcome in queue.runJobs(jobIds, retryFailures = true)) {
        when (val result = outcome.result) {
            is VaultResult.Success -> ran++
            is VaultResult.Rejected -> if (result.reason != "unknown job") lastError = result.reason
            else -> lastError = present(result)
        }
        val (ok, failed) = retryOutcome(
            outcome.retriedIds.toList(),
            outcome.retryStates.filterValues { it == ItemState.FAILED }.keys,
        )
        retried += ok
        stillFailed += failed
    }
    val feedback = retryRunFeedback(ran, retried, stillFailed, lastError)
    val stoppedNote = when {
        runHost.isStopRequested() -> "已停止本次上传，剩余照片保留待上传"
        runHost.runState.value?.stoppedJobIds?.isNotEmpty() == true -> "已停止所选批次，剩余照片保留待上传"
        else -> ""
    }
    return when {
        stoppedNote.isNotEmpty() -> UploadRunFeedback(listOfNotNull(feedback, stoppedNote).joinToString("；"))
        feedback != null -> UploadRunFeedback(feedback)
        else -> UploadRunFeedback(lastError ?: "该目标没有待上传的照片", isError = true)
    }
}

private fun present(result: VaultResult<*>): String {
    if (result is VaultResult.Rejected && result.reason == "requires current authorization") return RELOCKED
    val message = result.toUserMessage(cn.vectory.shutterdown.core.OperationContext.UPLOAD)
    val preserved = message.preserved?.takeIf { it.isNotBlank() }?.let { "（$it）" } ?: ""
    val diagnostic = message.diagnosticCode?.let { "［诊断码 $it］" } ?: ""
    val body = message.body.takeIf { it.isNotBlank() }?.let { "：$it" } ?: ""
    return "${message.title}$body$preserved$diagnostic"
}

data class UploadUiState(
    val busy: Boolean = false,
    val message: String? = null,
    val error: String? = null,
    /** S11 decision feedback: either a stale-snapshot banner or an inline "cannot apply" message. */
    val decisionFeedback: DecisionFeedback? = null,
)

sealed interface DecisionScope {
    data class Item(val id: String) : DecisionScope
    data class Batch(val ids: Set<String>) : DecisionScope
}

data class DecisionFeedback(
    val scope: DecisionScope,
    val snapshotChanged: Boolean = false,
    val message: String? = null,
) {
    internal fun appliesTo(itemId: String, jobItems: List<UploadItem>): Boolean = when (scope) {
        is DecisionScope.Item -> scope.id == itemId
        is DecisionScope.Batch -> jobItems.any { it.id in scope.ids }
    }
}

internal sealed interface UploadJobDetailState {
    data object Loading : UploadJobDetailState
    data object Missing : UploadJobDetailState
    data class Loaded(val detail: UploadJobDetail) : UploadJobDetailState
}

internal class UploadJobDetailSubscriptions(
    private val scope: CoroutineScope,
    private val source: (String) -> Flow<UploadJobDetail?>,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val byJob = mutableMapOf<String, StateFlow<UploadJobDetailState>>()

    @Synchronized
    operator fun get(jobId: String): StateFlow<UploadJobDetailState> = byJob.getOrPut(jobId) {
        source(jobId)
            .map { detail -> detail?.let { UploadJobDetailState.Loaded(it) } ?: UploadJobDetailState.Missing }
            .flowOn(dispatcher)
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000, 0), UploadJobDetailState.Loading)
    }
}

@Composable
internal fun UploadViewModel.collectJobDetail(jobId: String): UploadJobDetailState = key(this, jobId) {
    jobDetail(jobId).collectAsStateWithLifecycle().value
}

@Composable
internal fun UploadJobDetailState.detailOrShowStatus(): UploadJobDetail? = when (this) {
    UploadJobDetailState.Loading -> {
        LoadingState("正在读取任务…")
        null
    }
    UploadJobDetailState.Missing -> {
        Text("任务已不存在")
        null
    }
    is UploadJobDetailState.Loaded -> detail
}
