// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import cn.vectory.shutterdown.core.*
import cn.vectory.shutterdown.storage.VaultRepository
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/** Startup outcome per G5: recovery success, degraded-ready with protected items, or failure. */
sealed interface StartupState {
    data object Initial : StartupState
    data object Ready : StartupState
    /** NeedsValidation from recovery: entry is allowed; protected items are counted and surfaced for reconciliation. */
    data class ReadyWithProtectedItems(val count: Int) : StartupState
    data object Failed : StartupState
}

internal sealed interface DeletePhotoDisposition {
    data object Deleted : DeletePhotoDisposition
    data object CleanupPending : DeletePhotoDisposition
    data class Rejected(val reason: String) : DeletePhotoDisposition
    data object Failed : DeletePhotoDisposition
}

internal fun deletePhotoDisposition(result: VaultResult<*>): DeletePhotoDisposition = when (result) {
    is VaultResult.Success -> DeletePhotoDisposition.Deleted
    is VaultResult.Rejected -> DeletePhotoDisposition.Rejected(result.reason)
    is VaultResult.Failure -> if (result.code == "CLEANUP_PENDING") DeletePhotoDisposition.CleanupPending else DeletePhotoDisposition.Failed
    else -> DeletePhotoDisposition.Failed
}

internal fun deleteCleanupRetryMessage(result: VaultResult<VaultRepository.CleanupSweepReport>): String = "已删除"

/** M0 host: real storage/codec calls, no upload/delete bypass and no parallel app-owned photo database. */
class LibraryViewModel internal constructor(
    application: Application,
    private val session: SessionViewModel,
    val repository: VaultRepository,
    private val cleanupRan: AtomicBoolean,
) : AndroidViewModel(application) {
    constructor(application: Application, session: SessionViewModel) :
        this(application, session, SharedVaultRepository.get(application), processCleanupRan)

    private val actionMutex = Mutex()
    private val mutableUi = MutableStateFlow(LibraryUiState())
    private fun updateUi(transform: (LibraryUiState) -> LibraryUiState) {
        mutableUi.update(transform)
    }
    val ui: StateFlow<LibraryUiState> = mutableUi.asStateFlow()
    /** Null 哨兵 StateFlow——null = 首次加载未完成，非 null = 至少
     *  发射过一次照片列表（可能是空表）。旧的 LibraryUiState.photosLoaded 在上游 onEach 里
     *  置位，早于 stateIn 存值，存在“已加载但列表仍空”的窗口；null 哨兵让“未加载”与
     *  “已加载且为空”天然可区分。 */
    val photos: StateFlow<List<Photo>?> = repository.photos
        .onEach {
            // "已整理待发送"=仍被未终态上传任务引用的照片（upload_item 也被 photos 流跟踪）。
            runCatching { repository.pendingSendPhotoIds() }
                .onSuccess { ids -> updateUi { state -> state.copy(pendingSendIds = ids) } }
            // 待上传 tab 按目标分组（2026-11-03）：photoId → 稳定目标身份 key + 展示名。
            runCatching { repository.pendingSendTargets() }
                .onSuccess { targets -> updateUi { state -> state.copy(pendingTargets = targets) } }
        }
        .catch { reportFlowFailure() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val servers = repository.servers.catch { reportFlowFailure() }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val targets = repository.targets.catch { reportFlowFailure() }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    // ---- M1 Library browsing state (S2): view, frozen selection snapshot. ----
    private val mutableLibrary = MutableStateFlow(LibraryBrowserState())
    val library: StateFlow<LibraryBrowserState> = mutableLibrary.asStateFlow()

    /** Photo ids whose in-flight journal still needs reconciliation: their operations stay disabled (G5). */
    fun isProtected(photoId: String): Boolean = ui.value.protectedIds.contains(photoId)

    /** 主界面底部三 tab：主页 / 图库 / 待上传。换 tab 退出选取态（旧 selection
     *  属于旧 tab 的照片集合，残留会让新 tab 点选无效、滑动选择作用于不可见集合）；纯函数
     *  onSwitchView 可测。 */
    fun setView(view: LibraryView) { mutableLibrary.update { onSwitchView(it, view) } }

    /** 图库分组风格（2026-11-03）：切换并写 SharedPreferences 持久化。 */
    fun setGroupMode(mode: LibraryGroupMode) {
        mutableLibrary.update { it.copy(groupMode = mode) }
        LibraryGroupStore(getApplication()).store(mode)
    }

    /** 进入选取（2026-11-03 修复长按全选）：universe 仍冻结为当时可见集合，但只选中长按锚点
     *  [anchorId]（不在 ids 中则不选中任何一张）。 */
    fun enterSelection(ids: List<String>, anchorId: String) {
        mutableLibrary.update { it.copy(selection = SelectionState(ids, if (anchorId in ids) setOf(anchorId) else emptySet())) }
    }

    fun exitSelection() { mutableLibrary.update { it.copy(selection = null) } }
    fun clearSentSelection(ids: Set<String>, source: SelectionState) {
        mutableLibrary.update { selectionAfterSend(it, ids, source) }
    }
    fun toggleSelected(id: String) {
        mutableLibrary.update { state ->
            val sel = state.selection ?: return@update state
            // Only frozen-universe members toggle; the snapshot is closed to later arrivals.
            if (id !in sel.universeSet) return@update state
            val next = if (id in sel.selected) sel.selected - id else sel.selected + id
            state.copy(selection = sel.copy(selected = next))
        }
    }
    /** 滑动连续选择（2026-11-04）：整体替换选中集，只保留冻结 universe 内的 id。 */
    fun setSelected(ids: Set<String>) {
        mutableLibrary.update { state ->
            val sel = state.selection ?: return@update state
            val next = ids.filterTo(HashSet()) { it in sel.universeSet }
            if (next == sel.selected) state else state.copy(selection = sel.copy(selected = next))
        }
    }

    private fun refreshProtectedIds() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { repository.protectedPhotoIds() }.onSuccess { ids -> updateUi { it.copy(protectedIds = ids) } }
        }
    }

    // App-lock contract state lives in the activity-scoped SessionViewModel (migrated); gestures are issued only
    // at click boundaries there (UploadViewModel.actWithGesture), never inside action {} IO work.
    fun clearMessage() { updateUi { it.copy(message = null) } }
    fun clearError() { updateUi { it.copy(error = null) } }
    private fun reportFlowFailure() { updateUi { it.copy(error = "照片列表加载失败，请重试") } }

    init {
        // 2026-11-03 图库分组风格从 SharedPreferences 恢复（默认导入时间）。
        mutableLibrary.update { it.copy(groupMode = LibraryGroupStore(getApplication()).load()) }
        initialize()
        // S1: the cleanup pass runs only AFTER the first unlock, once per process (rotation-safe: the
        // lockUi flow simply keeps waiting). A suspect clock makes repository.cleanupExpired skip everything.
        viewModelScope.launch {
            session.lockUi.filter { it == UiLock.UNLOCKED }.first()
            runCleanupOnce()
        }
    }

    private suspend fun runCleanupOnce() {
        if (!cleanupRan.compareAndSet(false, true)) return
        runCleanup()
    }

    /** One conservative automatic cleanup pass. */
    private suspend fun runCleanup() {
        val clockStore = CleanupClockStore(getApplication())
        val previous = clockStore.load()
        val current = clockStore.observe()
        val suspect = clockStore.clockSuspect(previous, current)
        clockStore.store(current)
        when (val result = repository.cleanupExpired(java.time.Instant.now(), suspect)) {
            is VaultResult.Success -> OpDebugLog.info(OpDebugCategory.CLEANUP, "已触发启动清理")
            else -> {
                OpDebugLog.info(OpDebugCategory.CLEANUP, "启动清理未完成（${result.javaClass.simpleName}）")
                report(result, "", OperationContext.CLEANUP)
            }
        }
    }

    /** Exactly once per ViewModel startup (or explicit failed-start retry), never after arbitrary operation errors. */
    fun initialize() {
        if (ui.value.startup != StartupState.Initial && ui.value.startup != StartupState.Failed) return
        action(requireReady = false) {
            if (ui.value.startup != StartupState.Initial && ui.value.startup != StartupState.Failed) return@action
            // 2026-11-04：启动先把在途 SOURCE_DELETE_UI 静默收尾（终态 UNAVAILABLE、
            // 释放 lease、清 requestInFlight），无 UI、不臆断删除成败。
            repository.settleInFlightSourceDeletesOnStartup()
            when (val result = repository.recoverPrivateOperations()) {
                is VaultResult.Success -> {
                    // 一次性回填以 NeedsUserTime 入库的旧照片——放在
                    // recoverPrivateOperations 成功之后执行：恢复流程已处置完 open journal，
                    // 消除"缺时间"角标在恢复窗口的滞留，也不必等待 open journal 收敛。
                    repository.backfillImportTimeOnStartup()
                    val protected = repository.protectedPhotoIds()
                    updateUi { it.copy(startup = StartupState.Ready, protectedIds = protected) }
                }
                // G5: NeedsValidation degrades to ready-with-protected-items instead of blocking entry.
                is VaultResult.NeedsValidation -> {
                    repository.backfillImportTimeOnStartup()
                    val protectedCount = repository.openJournalCount()
                    val protected = repository.protectedPhotoIds()
                    updateUi { it.copy(startup = StartupState.ReadyWithProtectedItems(protectedCount), protectedIds = protected) }
                }
                else -> { updateUi { it.copy(startup = StartupState.Failed) }; report(result, "") }
            }
        }
    }

    private val readyForAction: Boolean
        get() = ui.value.startup is StartupState.Ready || ui.value.startup is StartupState.ReadyWithProtectedItems

    private fun action(requireReady: Boolean = true, onRejected: () -> Unit = {}, block: suspend () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            if ((requireReady && !readyForAction) || !actionMutex.tryLock()) {
                onRejected()
                return@launch
            }
            updateUi { it.copy(busy = true, error = null) }
            try { currentCoroutineContext().ensureActive(); block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { updateUi { it.copy(error = "操作失败，请重试") } }
            finally { updateUi { it.copy(busy = false) }; actionMutex.unlock(); refreshProtectedIds() }
        }
    }

    private fun <T> report(result: VaultResult<T>, success: String, context: OperationContext = OperationContext.EDIT) {
        updateUi { state ->
            when (result) {
                is VaultResult.Success -> state.copy(message = success)
                // User-facing copy comes from ErrorPresenter (§5 mapping); the redacted diagnostic code stays visible.
                else -> {
                    val message = result.toUserMessage(context)
                    state.copy(error = buildString {
                        append(message.title)
                        if (message.body.isNotBlank()) append("：${message.body}")
                        message.preserved?.takeIf { it.isNotBlank() }?.let { append("（$it）") }
                        message.diagnosticCode?.let { append("［诊断码 $it］") }
                    })
                }
            }
        }
    }

    // 2026-11-04：EXIF 拍摄时间缺失时以导入时刻为拍摄时间，confirmTime/timeCandidates
    // 补录链路（TimeEntrySheet、repository.confirmCaptureTime/timeCandidates）随之移除。

    /** CAS deletion; a pending physical cleanup still removes the photo from the library. */
    fun hardDelete(id: String, expectedRevision: Long, onDeleted: () -> Unit) = action {
        val result = repository.hardDeletePhoto(id, expectedRevision)
        val disposition = deletePhotoDisposition(result)
        OpDebugLog.info(OpDebugCategory.CLEANUP, "删除照片 photo=$id 结果=${disposition::class.simpleName}")
        when (disposition) {
            DeletePhotoDisposition.Deleted -> {
                updateUi { it.copy(message = "已删除") }
                kotlinx.coroutines.withContext(Dispatchers.Main) { onDeleted() }
            }
            is DeletePhotoDisposition.Rejected -> updateUi { it.copy(error = disposition.reason) }
            DeletePhotoDisposition.CleanupPending -> {
                val retry = repository.sweepDeleteQueued(id)
                updateUi { it.copy(message = deleteCleanupRetryMessage(retry)) }
                kotlinx.coroutines.withContext(Dispatchers.Main) { onDeleted() }
            }
            DeletePhotoDisposition.Failed -> report(result, "")
        }
    }

    /**
     * 选取模式批量删除（2026-11-04）：选中照片从本应用完全移除（记录 + 私有副本），
     * 逐张走既有 hardDeletePhoto CAS 删除路径；完成后退出选取模式，只以 snackbar 极简反馈，
     * 不弹任何结果总结界面。被仓库层拒绝（保护中/并发冲突）的照片计入未删除数，不中断其余。
     */
    fun hardDeleteSelected(ids: Set<String>) = action {
        if (ids.isEmpty()) return@action
        val snapshot = (photos.value ?: emptyList()).associateBy { it.id }
        var deleted = 0
        var notDeleted = 0
        // 次要建议（2026-11-04）：不再忽略 CLEANUP_PENDING 后的 sweep 结果——
        // 与单张路径（hardDelete）一致，物理清理未完成时如实说“清理将在下次启动时完成”。
        var cleanupPending = false
        ids.forEach { id ->
            val revision = snapshot[id]?.revision
            if (revision == null) { notDeleted++; return@forEach }
            when (deletePhotoDisposition(repository.hardDeletePhoto(id, revision))) {
                DeletePhotoDisposition.Deleted -> deleted++
                DeletePhotoDisposition.CleanupPending -> {
                    val retry = repository.sweepDeleteQueued(id)
                    deleted++
                    if (!(retry is VaultResult.Success &&
                            (retry.value.cleaned > 0 || retry.value.considered == 0))) cleanupPending = true
                }
                else -> notDeleted++
            }
        }
        OpDebugLog.info(OpDebugCategory.CLEANUP,
            "批量删除 选中=${ids.size} 已删=$deleted 未删=$notDeleted${if (cleanupPending) " 清理待完成" else ""}")
        updateUi {
            // 2026-11-04：“部分拒绝 + 部分物理清理未完成”的混合情形也要
            // 如实带出清理待完成事实，不能只报拒绝数。
            val cleanupSuffix = if (cleanupPending) "部分清理待完成，将在下次启动时继续。" else ""
            when {
                notDeleted > 0 -> it.copy(error = "已删除 $deleted 张，$notDeleted 张未能删除（可能正在处理中）$cleanupSuffix")
                cleanupPending -> it.copy(message = "已删除 $deleted 张")
                else -> it.copy(message = "已删除 $deleted 张")
            }
        }
        kotlinx.coroutines.withContext(Dispatchers.Main) { exitSelection() }
    }

    companion object {
        private val processCleanupRan = AtomicBoolean()

        /** The activity-scoped SessionViewModel owns the lock contract; the Library VM is bound to that same session. */
        fun factory(application: Application, session: SessionViewModel): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = LibraryViewModel(application, session) as T
            }
    }


}

data class LibraryUiState(val busy: Boolean = false, val message: String? = null, val error: String? = null,
    val startup: StartupState = StartupState.Initial,
    /** Photo ids with an in-flight journal (ReadyWithProtectedItems): their operations are disabled. */
    val protectedIds: Set<String> = emptySet(),
    /** 已整理待发送：被未终态上传任务引用的照片（待上传 tab 判定来源）。 */
    val pendingSendIds: Set<String> = emptySet(),
    /** 待上传 tab 分组（2026-11-03）：photoId → 稳定目标身份（key=serverId|share|directory
     *  + 展示 label 两字段，按 key 分组、label 展示）。 */
    val pendingTargets: Map<String, PendingSendTarget> = emptyMap())

/** S2 Library browser state; view filtering itself is pure logic in core LibraryLogic and runs in the composable. */
data class LibraryBrowserState(
    /** 底部三 tab（2026-11-04）：主页（HOME，启动落地页）/ 图库（LIBRARY）/ 待上传（PENDING_UPLOAD）。 */
    val view: LibraryView = LibraryView.HOME,
    /** 图库分组风格（2026-11-03）：默认按导入时间，持久化在 SharedPreferences。 */
    val groupMode: LibraryGroupMode = LibraryGroupMode.IMPORT_TIME,
    /** null = not in selection mode. Non-null = the frozen selection snapshot taken when mode was entered. */
    val selection: SelectionState? = null,
)

/** Frozen selection: universe was fixed at entry (select-all uses the then-matching ids); selected ⊆ universe. */
data class SelectionState(
    val universe: List<String>,
    val selected: Set<String>,
    /** universe 的哈希集合（构造时算一次，copy 沿用）：拖选每次指针移动都要做成员判断，避免对 List 做 O(n) 查找。 */
    val universeSet: Set<String> = universe.toHashSet(),
)

internal fun selectionAfterSend(
    state: LibraryBrowserState,
    ids: Set<String>,
    source: SelectionState? = state.selection,
): LibraryBrowserState {
    if (state.selection !== source) return state
    val selection = state.selection ?: return state
    val remaining = selection.selected - ids
    if (remaining == selection.selected) return state
    return state.copy(selection = if (remaining.isEmpty()) null else selection.copy(selected = remaining))
}
