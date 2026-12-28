// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.app.Application
import android.app.PendingIntent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import cn.vectory.shutterdown.core.*
import cn.vectory.shutterdown.platform.media.AndroidMediaSource
import cn.vectory.shutterdown.platform.media.PersistedSourceDeleteAuthorizer
import cn.vectory.shutterdown.storage.VaultRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * S5 delete-request states（2026-11-04：触发系统相册的授权后，本应用的任务即完成）：
 * 进入即直接发起系统删除请求；屏幕把系统 PendingIntent 发出去（系统删除授权对话框弹出）的
 * 那一刻，本应用的任务已结束——不再跟踪系统删除结果、没有任何恢复/跟进 UI（Unknown 出口、
 * 图库横幅已移除）。上游（导入会话完成后自动进入；2026-11-08：应用内
 * "是否删除原片"确认框已移除；2026-11-04 起逐张"从相册删除原片"入口不保留）不再另行
 * 询问，系统自己的授权弹窗就是唯一确认。
 *
 * 不变量第 7 条的 SOURCE_DELETE_UI lease 语义收窄为只保护 prepare→launch 窗口（方案 a，
 * 2026-11-04）：prepare 取得 lease 后，屏幕真正把系统 PendingIntent 发出
 * （[onLaunched]）的那一刻本应用任务即完成——lease 立即以「结果未知、不臆断」语义收尾释放
 * （abandonSourceDelete UNAVAILABLE，token+holder CAS，不盲释），此后不再持有删源 lease、
 * 不做任何系统结果跟踪（onSystemResult 回调链已整体移除）。窗口内任何未发起的退出路径
 * （构建失败 / beginJob 取消 / entry 过时 / launch 前离页）都以 NOT_ELIGIBLE（视为从未
 * 发起、回到可重删状态）回滚释放，杜绝「未发起即永久卡死」。
 */
sealed interface SourceDeleteUiState {
    data object Loading : SourceDeleteUiState
    data object Preparing : SourceDeleteUiState
    data class AwaitingSystem(val token: String) : SourceDeleteUiState

    /**
     * 流程结束：系统删除请求已发起（授权对话框已交给系统）。终态展示文案，无自动返回、
     * 无结果跟进。回调到达后也不改变此状态——本应用任务已在此刻完成。
     *
     * [entry] 是产生本次 Done 的页面进入代次（[SourceDeleteDoneGate]）。
     */
    data class Done(val entry: Long = 0) : SourceDeleteUiState

    /** 无法发起/未能完成的真实错误（结构性不可删、照片不在库、构建失败等），仍需用户看到。 */
    data class Failed(val message: UserMessage) : SourceDeleteUiState
}

/**
 * SourceDelete 页面进入代次门：activity 级 VM 的 StateFlow 会跨页面存续，状态若不绑定
 * “产生它的那次进入”，下一次进入的首帧就会读到旧终态。每次 begin/leave 自增代次；状态
 * 写入只有当前代次的 [commit] 才被采纳。纯 JVM 可测（无 Android 类型）。
 */
internal class SourceDeleteDoneGate {
    private val generation = java.util.concurrent.atomic.AtomicLong(0)

    /** 新一次进入（begin）领取的代次。 */
    fun nextEntry(): Long = generation.incrementAndGet()

    /** 离页/作废旧代次：此后旧代次的任何状态写入都不再被采纳。 */
    fun invalidate(): Long = generation.incrementAndGet()

    fun current(): Long = generation.get()

    fun isStale(entry: Long): Boolean = entry != generation.get()

    /**
     * 原子提交段：核对 [entry] 仍是当前代次后**立即**执行 [body] 并发布其返回的状态——
     * 段内无挂起点，与 begin/leave（Main 线程）串行化，“过检后挂起、恢复仍覆盖新页面”
     * 的 check-then-write 窗口不再存在。旧 entry 的迟到提交一律被拒（返回 false，body 不
     * 执行）；耗时数据必须在段外算好，只把纯赋值留在这里。
     */
    fun commit(
        entry: Long,
        flow: MutableStateFlow<SourceDeleteUiState>,
        body: () -> SourceDeleteUiState,
    ): Boolean {
        if (isStale(entry)) return false
        flow.value = body()
        return true
    }

    /**
     * 屏幕 owner 的离页作废：entry 属于拥有它的那次进入——仅当 [entry] 仍是当前代次
     * （owner 未被后续 begin 覆盖）时才作废；导航过渡期延后 onDispose 的旧 composition
     * 不得作废/取消新屏幕的管线。返回是否执行了作废。
     */
    fun leave(entry: Long): Boolean {
        if (generation.get() != entry) return false
        generation.incrementAndGet()
        return true
    }

    /**
     * [leave] + 作废成功时把 [flow] 重置为 [SourceDeleteUiState.Loading]：activity 级 VM 的
     * StateFlow 跨页面存续，begin() 要到屏幕首帧之后才置 Loading，上一次的 Failed/Done 否则
     * 会在下一次进入的首帧被读到（自动退出立即弹旧 snackbar 并 onBack）。旧 owner（entry 已被
     * 后续 begin 覆盖）的延后 leave 返回 false 且不动状态，不会冲掉新屏幕的状态。
     */
    fun leave(entry: Long, flow: MutableStateFlow<SourceDeleteUiState>): Boolean {
        if (!leave(entry)) return false
        flow.value = SourceDeleteUiState.Loading
        return true
    }
}

/**
 * S5 SourceDelete flow:（用户确认后）Preparing -> AwaitingSystem（屏幕发出系统请求即
 * Done，本应用任务完成，lease 同时收尾释放；无任何系统结果跟踪）。
 */
class SourceDeleteViewModel internal constructor(
    application: Application,
    private val session: SessionViewModel,
    private val repository: VaultRepository,
    private val source: SourcePort,
    private val buildDeleteRequest: (SourceDeleteRequest, PersistedSourceDeleteAuthorizer) -> VaultResult<PendingIntent>,
) : AndroidViewModel(application) {

    constructor(application: Application, session: SessionViewModel) :
        this(application, session, AndroidMediaSource(application))

    private constructor(application: Application, session: SessionViewModel, source: AndroidMediaSource) :
        this(application, session, SharedVaultRepository.get(application), source, source::buildDeleteRequest)

    /** Re-reads frozen, lease-backed evidence; null refuses to authorize any system request. */
    private val authorizer = PersistedSourceDeleteAuthorizer { request ->
        runBlocking { repository.frozenSourceDeleteItems(request) }
    }

    private val mutableState = MutableStateFlow<SourceDeleteUiState>(SourceDeleteUiState.Loading)
    val state: StateFlow<SourceDeleteUiState> = mutableState.asStateFlow()

    /** One-shot built-but-never-launched system request; the screen owns the actual launch. */
    private val mutablePendingIntent = MutableStateFlow<PendingIntent?>(null)
    val pendingIntent: StateFlow<PendingIntent?> = mutablePendingIntent.asStateFlow()

    /** Repository-side delete-lease token (prepareSourceDelete); used only with repository calls. */
    private var externalToken: String? = null

    /** SessionViewModel-side external-flow token (beginExternal's return); pairs stash/end one-to-one. */
    private var sessionExternalToken: String? = null

    /** 页面进入代次门：状态绑定 entry，离页作废旧代次。 */
    private val doneGate = SourceDeleteDoneGate()

    /** begin 管线（loadDirect -> prepare/build）的在途 Job；离页/重入即取消。 */
    private var beginJob: Job? = null

    /** 请求是否已真正交给系统（onLaunched）：此后 lease 不再属于本流程，离页不回滚。 */
    private var launched = false

    /** Entry: photoId != null 直接发起删除请求（逗号分隔的多张也接受，导入完成批量入口）——
     *  上游（导入完成自动进入，2026-11-08）不再询问，这里也没有应用内 Review 二次确认；
     *  null（旧横幅恢复入口，2026-11-04 后无入口）直接报无可删照片。
     *  返回本次进入的代次（屏幕 onDispose 时交回 [leave]）。
     *
     *  不再跨组合去重复用 entry——双击导航两次进入共用同一 entry 时，旧
     *  composition 的 onDispose 会作废新屏幕正在用的代次。activity 重建场景改由屏幕侧
     *  rememberSaveable 持有 entry（重建后 entry 仍有效则不重新 begin），本方法每次调用都
     *  领新代次并重启管线。 */
    fun begin(photoId: String?): Long {
        val entry = doneGate.nextEntry()
        // 重入（完成 A 后进入 B）：旧管线的 loadDirect/prepare/build 一律取消——
        // 不取消会在 pop 后继续取得 lease / 生成无人展示的 PendingIntent。
        beginJob?.cancel()
        beginJob = null
        launched = false
        // 清掉上一轮残留的 lease token——B 的 leave 不得拿 A 的旧 token
        // 错误 abandon(NOT_ELIGIBLE)（A 若已 onLaunched，其 lease 已在彼处收尾）。
        externalToken = null
        mutablePendingIntent.value = null
        mutableState.value = SourceDeleteUiState.Loading
        beginJob = viewModelScope.launch(Dispatchers.IO) {
            val ids = photoId?.split(',')?.filter { it.isNotBlank() }
            if (!ids.isNullOrEmpty()) loadDirect(ids, entry)
            else {
                val failed = SourceDeleteUiState.Failed(UserMessage(
                    "没有可删除的照片", "未指定要删除原片的照片；未发起删除。",
                    null, UserMessageSeverity.NEUTRAL, false))
                commitFresh(entry) { failed }
            }
        }
        return entry
    }

    /** 屏幕（rememberSaveable 持有 entry）重建后判断是否需要重新 begin：entry 仍有效（无
     *  begin/leave 推进过代次）则跳过，系统授权对话框不会被自动重弹。 */
    fun isEntryStale(entry: Long): Boolean = doneGate.isStale(entry)

    /** 屏幕离开 composition（onBack/onDispose）时携带自己的 entry 调用：仅当该 entry 仍是
     *  当前代次（owner 未被后续 begin 覆盖）才作废并取消在途 begin 管线——导航过渡期延后
     *  onDispose 的旧 composition（A）不得取消新屏幕（B）的管线。
     *  launch 前离页（系统请求尚未发出）：本进程独占的 prepare lease 以 NOT_ELIGIBLE（视为
     *  从未发起）回滚释放——「未发起即离页」不再永久卡死。已 [onLaunched] 则 lease
     *  已在彼处收尾，此处只关 session external flow，不动 token 字段（字段不再清 null）。 */
    fun leave(entry: Long) {
        // owner 匹配时同时把 mutableState 重置为 Loading：下一次进入首帧不得读到本次的旧终态。
        if (!doneGate.leave(entry, mutableState)) return
        beginJob?.cancel()
        beginJob = null
        mutablePendingIntent.value = null
        sessionExternalToken?.let(session::endExternal)
        if (launched) return
        val token = externalToken
        if (token != null) abandonAsync(token, eligible = true)
    }

    /** Fire-and-forget 的 lease 收尾在 NonCancellable 中执行——VM clear
     *  （viewModelScope 取消）时不丢；UNDISPATCHED 启动确保协程体立即进入不可取消段。
     *  [eligible]=true 表示请求从未交给系统，以 NOT_ELIGIBLE（回到可重删状态）回滚释放；
     *  否则默认 UNAVAILABLE（结果未知、不臆断）。永不抛出。 */
    private fun abandonAsync(token: String, eligible: Boolean = false) {
        viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                val _ = runCatching {
                    if (eligible) repository.abandonSourceDelete(token, "NOT_ELIGIBLE")
                    else repository.abandonSourceDelete(token)
                }
            }
        }
    }

    /**
     * 状态提交统一入口：在 Main.immediate 的无挂起原子段内“核对 entry + 发布状态”
     * （[SourceDeleteDoneGate.commit]），与 begin/leave 串行。所有 suspend 数据必须在调用前
     * 算好；token/Intent 等附带字段赋值放在 [body] 内（stale 时 body 不执行，旧 entry
     * 不会污染新屏幕）。
     */
    private suspend fun commitFresh(entry: Long, body: () -> SourceDeleteUiState): Boolean =
        withContext(Dispatchers.Main.immediate) {
            doneGate.commit(entry, mutableState, body)
        }

    private suspend fun loadDirect(photoIds: List<String>, entry: Long) {
        val snapshot = repository.photos.first()
        val wanted = snapshot.filter { it.id in photoIds }
        if (wanted.isEmpty()) {
            val failed = SourceDeleteUiState.Failed(UserMessage(
                "照片不在图库", "未能读取照片；未发起删除。", "未做任何改动", UserMessageSeverity.NEUTRAL, false))
            commitFresh(entry) { failed }
            return
        }
        val protected = repository.protectedPhotoIds()
        val review = SourceDeleteFlow.reviewEligibility(wanted, protected)
        val eligible = review.eligible.map { it.photoId }.toSet()
        if (eligible.isEmpty()) {
            val reasons = review.ineligible.joinToString("；") { "${it.originalName}：${it.reason?.userText()}" }
            val failed = SourceDeleteUiState.Failed(UserMessage(
                "没有发起删除请求", reasons.ifBlank { "所选照片当前不可删除原片。" } ,
                "未对系统发起任何删除请求", UserMessageSeverity.NEUTRAL, false))
            commitFresh(entry) { failed }
            return
        }
        requestDeletion(eligible, entry)
    }

    /**
     * prepare (lease + re-verify) then build the system request (never launch).
     *
     * prepare 成功取得 lease 后到屏幕 onLaunched 之前的**一切**退出路径都在
     * withContext(NonCancellable) 中以 NOT_ELIGIBLE 回滚释放；CancellationException 原样
     * 上抛（runCatching 不吞取消），绝不带着 lease 走回旧逻辑。
     */
    private suspend fun requestDeletion(ids: Set<String>, entry: Long) {
        commitFresh(entry) { SourceDeleteUiState.Preparing }
        // prepare 交付 token 后的每一处挂起点都可能被取消；heldToken 记录已独占的 lease。
        var heldToken: String? = null
        try {
            when (val prepared = repository.prepareSourceDelete(ids, source)) {
                is VaultResult.Success -> {
                    if (prepared.value.photoIds.isEmpty()) {
                        // 全部被剔除：没有任何 lease/状态被取得、没有系统请求被发起。
                        val reasons = prepared.value.skipped.joinToString("；") { "${it.photoId}：${it.text}" }
                        val failed = SourceDeleteUiState.Failed(UserMessage(
                            "没有照片进入本次删除请求",
                            reasons.ifBlank { "所选照片全部被剔除。" },
                            "未对系统发起任何删除请求", UserMessageSeverity.NEUTRAL, false))
                        commitFresh(entry) { failed }
                        return
                    }
                    heldToken = prepared.value.token
                    OpDebugLog.info(OpDebugCategory.CLEANUP,
                        "删源请求就绪 ${prepared.value.photoIds.size} 张（剔除 ${prepared.value.skipped.size} 张）")
                    when (val built = buildDeleteRequest(prepared.value, authorizer)) {
                        is VaultResult.Success -> {
                            // 全部字段赋值收进同一个无挂起原子段：过检后 leave/begin 不得再插入
                            // ——旧 entry 的 AwaitingSystem/PendingIntent 不会发布给新屏幕。
                            // The session-side token must be kept: endExternal must close exactly
                            // the flow this token opened.
                            val published = commitFresh(entry) {
                                externalToken = heldToken
                                sessionExternalToken = session.beginExternal(ExternalKind.SOURCE_DELETE)
                                mutablePendingIntent.value = built.value
                                SourceDeleteUiState.AwaitingSystem(heldToken)
                            }
                            if (!published) rollbackNeverLaunched(heldToken)
                        }
                        // The system request was never launched; nothing was sent to the system.
                        // 本进程刚取得且独占的 prepare lease 以 NOT_ELIGIBLE（视为从未发起）回滚
                        // （token+holder CAS，不触碰任何他人 lease），然后如实报错。
                        else -> {
                            rollbackNeverLaunched(heldToken)
                            val failed = SourceDeleteUiState.Failed(
                                built.toUserMessage(OperationContext.SOURCE_DELETE))
                            commitFresh(entry) { failed }
                        }
                    }
                }
                // Re-verification refused (source bytes changed / protected): the repository already
                // rolled the lease back; surface the reason as a failure notice.
                else -> {
                    val failed = SourceDeleteUiState.Failed(
                        prepared.toUserMessage(OperationContext.SOURCE_DELETE))
                    commitFresh(entry) { failed }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // beginJob 被取消（重入/离页）：取消原样上抛，已独占的 lease 在不可取消段回滚，
            // 不得被 runCatching 吞掉后继续走旧逻辑。onLaunched 已把
            // lease 以 UNAVAILABLE 收尾（launched=true）后到达的取消不再回滚 NOT_ELIGIBLE，
            // 避免与 onLaunched 的收尾抢写同一 token 的终态。
            if (!launched) heldToken?.let { rollbackNeverLaunched(it) }
            throw e
        }
    }

    /** 窗口内收尾：请求从未交给系统 → NOT_ELIGIBLE（回到可重删状态）。永不抛出、永不取消。 */
    private suspend fun rollbackNeverLaunched(token: String) {
        withContext(kotlinx.coroutines.NonCancellable) {
            runCatching { repository.abandonSourceDelete(token, "NOT_ELIGIBLE") }
        }
    }

    /**
     * The screen launched the system request（entry 校验：只接受当前代次的屏幕发起）：
     * 本应用任务完成（2026-11-04）。lease 在此刻收尾释放——结果未知、不臆断
     * （abandonSourceDelete 默认 UNAVAILABLE，token+holder CAS，fail-closed 不盲释他人
     * lease）；session external flow 同时关闭。此后本流程不再持有删源 lease，系统回调
     * （onSystemResult 链已移除）不再被跟踪。
     */
    fun onLaunched(entry: Long) {
        if (doneGate.isStale(entry)) return
        launched = true
        OpDebugLog.info(OpDebugCategory.CLEANUP, "删源系统授权请求已发出（不跟踪结果）")
        mutablePendingIntent.value = null
        mutableState.value = SourceDeleteUiState.Done(entry)
        sessionExternalToken?.let(session::endExternal)
        val token = externalToken
        if (token != null) abandonAsync(token)
    }

    companion object {
        fun factory(application: Application, session: SessionViewModel): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    SourceDeleteViewModel(application, session) as T
            }
    }
}
