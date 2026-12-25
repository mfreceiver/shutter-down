// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.net.toUri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import cn.vectory.shutterdown.core.*
import cn.vectory.shutterdown.platform.media.AndroidMediaSource
import cn.vectory.shutterdown.platform.media.MediaImageEntry
import cn.vectory.shutterdown.platform.media.MediaStoreImageBrowser
import cn.vectory.shutterdown.platform.media.PrivateExifReader
import cn.vectory.shutterdown.storage.BatchImportOutcome
import cn.vectory.shutterdown.storage.VaultRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/** Maps a storage per-item outcome onto the core UI-neutral outcome (ErrorPresenter, IMPORT context). */
fun BatchImportOutcome.toBatchOutcome(): BatchOutcome = when (this) {
    is BatchImportOutcome.Imported -> BatchOutcome.Imported(photoId = photo.id)
    is BatchImportOutcome.Failed -> BatchOutcome.Failed(message = result.toUserMessage(OperationContext.IMPORT))
}

/** S3a source-browser state: bucket-grouped candidates, multi-select, and the access verdict. */
data class SourceBrowserUiState(
    val loading: Boolean = false,
    val importSubmitted: Boolean = false,
    val submitError: String? = null,
    val queryError: String? = null,
    val buckets: List<SourceBucket> = emptyList(),
    val activeBucketId: Long? = null,
    val selectedIds: Set<Long> = emptySet(),
    val access: SourceAccess = SourceAccess.DENIED,
    /** 是否已收到首次权限判定，查询尚未完成时 access 的默认值仅用于初始化。 */
    val accessChecked: Boolean = false,
    /**
     * 相册刷新的请求代次（原实现为 check-then-write 竞态）。
     * [SourceRefreshTransitions.begin] 发布本代请求；任何 IO 结果提交都在 StateFlow.update 的
     * CAS lambda 内比对状态内代次，只有状态代次仍等于自己的代次才落地——旧请求 A 过检后暂停、
     * 新请求 B 发布并完成后，A 恢复时的任何写入（含 DENIED 分支清空勾选）都会被拒绝。
     */
    val refreshGeneration: Long = 0,
)

/**
 * Pure selection transitions of the S3a browser (no Android types), so the
 * “leaving the flow drops uncommitted picks” invariant is JVM-testable.
 *
 * Why this exists (2026-11-02): [ImportFlowViewModel] is activity-scoped and outlives
 * the screen, so a ticked-but-not-imported photo survived 返回/取消 and re-appeared on the next visit.
 * Only [ImportFlowViewModel.confirmImport] turns the selection into a session spec; every exit path
 * therefore drops it via [leaveFlow].
 */
internal object SourceSelectionTransitions {
    fun toggle(state: SourceBrowserUiState, mediaId: Long): SourceBrowserUiState =
        state.copy(
            selectedIds = if (mediaId in state.selectedIds) state.selectedIds - mediaId
            else state.selectedIds + mediaId,
        )

    /**
     * 滑动连续选择（2026-11-08）：整体替换勾选集。拖选基准（[applyDragRange] 的 base）已含其它相册的
     * 勾选，所以结果里不会丢失它们；集合未变化时原样返回状态，避免无谓重组。
     */
    fun setSelected(state: SourceBrowserUiState, ids: Set<Long>): SourceBrowserUiState =
        if (ids == state.selectedIds) state else state.copy(selectedIds = ids)

    /** 当前相册（[SourceBrowserUiState.activeBucketId]）的全部条目 id；相册一次性全量查询、不分页，故即全量。 */
    fun activeBucketIds(state: SourceBrowserUiState): List<Long> =
        state.buckets.firstOrNull { it.bucketId == state.activeBucketId }?.items?.map { it.mediaId }.orEmpty()

    /** 当前相册是否已被全选（空相册不算全选）。 */
    fun isActiveBucketAllSelected(state: SourceBrowserUiState): Boolean {
        val ids = activeBucketIds(state)
        return ids.isNotEmpty() && state.selectedIds.containsAll(ids)
    }

    /**
     * 顶栏“全选 / 取消全选”：当前相册未全选 → 一次性并入全部 id；已全选 → 一次性移除这些 id
     * （其它相册的勾选保持不变）。一次 Set 运算、一次状态写入，避免上千张时逐张重组。
     */
    fun toggleSelectAll(state: SourceBrowserUiState): SourceBrowserUiState {
        val ids = activeBucketIds(state)
        if (ids.isEmpty()) return state
        return state.copy(
            selectedIds = if (isActiveBucketAllSelected(state)) state.selectedIds - ids.toSet()
            else state.selectedIds + ids,
        )
    }

    /**
     * 离开浏览（返回 / 取消 / 切到底栏其它页）：丢弃所有未提交勾选；相册数据本身不再在此处重查，
     * 由 SourceBrowserScreen 每次进入页面时 LaunchedEffect 强制 refreshAccessAndLoad（2026-11-04
     * 每次点击导入按钮都取最新相册内容）。
     */
    fun leaveFlow(state: SourceBrowserUiState): SourceBrowserUiState =
        state.copy(selectedIds = emptySet(), importSubmitted = false, submitError = null)
}

/**
 * 导入选择页顶栏标题（2026-11-04）：有勾选时显示“已选 n 张”，否则显示当前相册名，
 * 相册尚未加载 / 无相册时回落到“导入”。
 */
internal fun sourceBrowserTitle(state: SourceBrowserUiState): String {
    if (state.selectedIds.isNotEmpty()) return "已选 ${state.selectedIds.size} 张"
    val name = state.buckets.firstOrNull { it.bucketId == state.activeBucketId }?.bucketName
    return name?.takeIf { it.isNotBlank() } ?: "导入"
}

/**
 * 相册刷新的纯状态转移：latest-wins 由状态内代次
 * [SourceBrowserUiState.refreshGeneration] 保证——[begin] 写入自己的代次，commit* 只有在
 * 当前状态的代次仍等于自己的代次时才落地，否则原样返回（旧请求的迟到结果作废）。
 * ViewModel 在 StateFlow.update 的 CAS lambda 里调用这些函数，判定与写入原子完成，
 * 消除“检查过时代次后、写入前被新请求插队”的窗口。
 */
internal object SourceRefreshTransitions {
    /** 发起一代刷新：置 loading、清错误、占位本代代次。 */
    fun begin(state: SourceBrowserUiState, generation: Long): SourceBrowserUiState =
        state.copy(loading = true, queryError = null, refreshGeneration = generation)

    private fun SourceBrowserUiState.owns(generation: Long) = refreshGeneration == generation

    /** DENIED 结果提交：旧代次迟到时不得落地（尤其不得清掉新一代请求下的勾选）。 */
    fun commitDenied(state: SourceBrowserUiState, generation: Long): SourceBrowserUiState =
        if (!state.owns(generation)) state
        else state.copy(loading = false, accessChecked = true, access = SourceAccess.DENIED, buckets = emptyList(),
            activeBucketId = null, selectedIds = emptySet())

    /** 查询成功提交：保留现有勾选与仍存在的 activeBucketId。 */
    fun commitSuccess(state: SourceBrowserUiState, generation: Long, access: SourceAccess, buckets: List<SourceBucket>): SourceBrowserUiState =
        if (!state.owns(generation)) state
        else state.copy(
            loading = false, accessChecked = true, access = access, buckets = buckets, queryError = null,
            activeBucketId = state.activeBucketId?.takeIf { id -> buckets.any { it.bucketId == id } }
                ?: buckets.firstOrNull()?.bucketId,
        )

    /** 查询失败提交：失败绝不显示为空相册（S3a acceptance）。 */
    fun commitError(state: SourceBrowserUiState, generation: Long, access: SourceAccess, error: String): SourceBrowserUiState =
        if (!state.owns(generation)) state
        else state.copy(loading = false, accessChecked = true, access = access, queryError = error)
}

enum class ImportPhase { IDLE, RUNNING, FINISHED, CANCELLED, INTERRUPTED }

/** Pending import item spec; only restartable facts (URI string + display name) are kept. */
data class ImportSpec(val uriString: String, val displayName: String)

data class ImportUiState(
    val phase: ImportPhase = ImportPhase.IDLE,
    val rows: List<ImportRow> = emptyList(),
    val summary: ImportSummary = ImportSummary(0, 0, 0, 0),
    val specs: List<ImportSpec> = emptyList(),
    val checked: Int = 0,
    val checkTotal: Int = 0,
    /** Expandable per-row debug text for FAILED rows only (user): phase, reason code, exception identity. */
    val debugDetails: Map<Int, String> = emptyMap(),
)

/** Builds the plain-text debug detail for one failed row (no credentials; local names/URIs are fine). */
private fun importDebugDetail(displayName: String, uri: String, mime: String?, stage: String,
                              code: String?, exceptionClass: String? = null, exceptionMessage: String? = null): String =
    buildString {
        appendLine("文件名: $displayName")
        appendLine("URI: $uri")
        appendLine("MIME: ${mime ?: "未知"}")
        appendLine("失败阶段: $stage")
        appendLine("原因码: ${code ?: "未知"}")
        exceptionClass?.let { appendLine("异常: $it${exceptionMessage?.let { m -> ": $m" } ?: ""}") }
    }.trimEnd()

/** Reason/diagnostic code of a vault refusal for debug output. */
private fun vaultDebugCode(result: VaultResult<*>): String? = when (result) {
    is VaultResult.Rejected -> result.reason
    is VaultResult.NeedsValidation -> result.reason
    is VaultResult.Unsupported -> result.reason
    is VaultResult.Failure -> result.code
    is VaultResult.Success -> null
}

/** Runs one selection, reporting settled rows as preparation or per-item commit finishes. */
internal suspend fun importSelection(
    specs: List<ImportSpec>,
    indexes: List<Int>,
    preExisting: Set<String>,
    prepareImport: suspend (String) -> VaultResult<ImportRequest>,
    importBatch: suspend (List<ImportRequest>, () -> Unit, (Int, BatchImportOutcome) -> Unit) -> VaultResult<List<BatchImportOutcome>>,
    onChecked: () -> Unit = {},
    report: (ImportRow, String?) -> Unit,
) {
    fun reportFailure(index: Int, result: VaultResult<*>, stage: String, mime: String? = null) {
        val spec = specs[index]
        val row = ImportRow(index, spec.displayName, spec.uriString, ImportRowStage.FAILED,
            message = result.toUserMessage(OperationContext.IMPORT))
        report(row, importDebugDetail(spec.displayName, spec.uriString, mime, stage, vaultDebugCode(result)))
    }

    val requests = linkedMapOf<Int, ImportRequest>()
    for (index in indexes) {
        currentCoroutineContext().ensureActive()
        val spec = specs[index]
        when (val request = prepareImport(spec.uriString)) {
            is VaultResult.Success -> {
                val value = request.value
                if (value.sourceIdentity.isBlank() || value.originalName.isBlank()) {
                    reportFailure(index, VaultResult.Rejected("invalid input or missing record"), "校验", value.declaredMime)
                    onChecked()
                } else requests[index] = value
            }
            else -> {
                reportFailure(index, request, "相册读取")
                onChecked()
            }
        }
    }
    if (requests.isEmpty()) return
    val batchIndexes = requests.keys.toList()
    // One call lets the repository order all prepared requests before allocating names.
    val settled = mutableSetOf<Int>()
    val result = importBatch(requests.values.toList(), onChecked) { requestIndex, outcome ->
        val index = batchIndexes[requestIndex]
        val spec = specs[index]
        val row = importRowFor(index, spec.displayName, spec.uriString, outcome.toBatchOutcome(), preExisting)
        val detail = (outcome as? BatchImportOutcome.Failed)?.let { failure ->
            importDebugDetail(spec.displayName, spec.uriString, failure.declaredMime, failure.stage,
                vaultDebugCode(failure.result), failure.exceptionClass, failure.exceptionMessage)
        }
        report(row, detail)
        settled += index
    }
    if (result !is VaultResult.Success) {
        for ((index, request) in requests) {
            if (index !in settled) reportFailure(index, result, "校验", request.declaredMime)
        }
    }
}

/** Activity-scoped ViewModel for the M1 import flow (S3a SourceBrowser + S4 ImportSession). The import runs
 * in viewModelScope so navigating away from the session screen never cancels it; leaving requires the S4
 * exit confirmation, and an explicit cancel keeps every already-committed item (no rollback).
 * Permission/settings detours go through SessionViewModel's external-flow stash so the permission dialog
 * can never eat session state (design §2.3 rule 5).
 */
class ImportFlowViewModel internal constructor(
    application: Application,
    private val session: SessionViewModel,
    private val repository: VaultRepository,
    private val inspector: PrivateAssetInspector,
    private val prepareImport: suspend (Uri) -> VaultResult<ImportRequest>,
    private val browserAccess: suspend () -> SourceAccess,
    private val queryImages: () -> VaultResult<List<MediaImageEntry>>,
    private val loadThumbnail: (Uri, Int) -> VaultResult<Bitmap>,
) : AndroidViewModel(application) {

    constructor(application: Application, session: SessionViewModel) :
        this(application, session, MediaStoreImageBrowser(application))

    private constructor(application: Application, session: SessionViewModel, browser: MediaStoreImageBrowser) :
        this(application, session, SharedVaultRepository.get(application), PrivateExifReader(),
            AndroidMediaSource(application)::prepareImport, browser::access, browser::queryImages, browser::loadThumbnail)

    private var permissionToken: String? = null
    val settingsLaunchError = session.settingsLaunchError
    fun clearSettingsLaunchError() = session.clearSettingsLaunchError()

    private val mutableSource = MutableStateFlow(SourceBrowserUiState())
    val sourceUi: StateFlow<SourceBrowserUiState> = mutableSource.asStateFlow()

    /** Vault photos, for the browsing-stage “已导入” badge (identity match only). */
    val photos: StateFlow<List<Photo>> = repository.photos
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val mutableImport = MutableStateFlow(ImportUiState())
    val importUi: StateFlow<ImportUiState> = mutableImport.asStateFlow()

    private var importJob: Job? = null
    private val importMutex = Mutex()
    private var cancelRequested = false
    private var sessionCounter = 0

    // ---- S3a source browser ----

    // 2026-11-04：相册刷新的请求代次——每次 refreshAccessAndLoad 自增并随
    // begin() 写进状态对象；IO 结果的采纳在 update 的 CAS lambda 内比对状态内代次
    // （SourceRefreshTransitions），旧请求任何迟到写入（含 DENIED 分支与失败分支的选中清理）
    // 都不得落地，保证 latest-wins。AtomicLong：入口可能来自主线程与 ON_RESUME。
    private val refreshGeneration = java.util.concurrent.atomic.AtomicLong(0)

    /** 首次查询由 SourceBrowserScreen 进入页面时的 LaunchedEffect 触发（init 已惰性化，
     *  避免 VM 创建 + 首帧各查一次的重复 IO；无界面消费者时也不再查询）。 */
    fun refreshAccessAndLoad() {
        val generation = refreshGeneration.incrementAndGet()
        // 代次与 loading 同步发布进同一个状态对象；结果的采纳判定在 update 的 CAS lambda 内
        // （SourceRefreshTransitions），check 与 write 原子，不存在过检后写入的窗口。
        mutableSource.update { SourceRefreshTransitions.begin(it, generation) }
        viewModelScope.launch(Dispatchers.IO) {
            val access = browserAccess()
            when (access) {
                SourceAccess.DENIED -> mutableSource.update {
                    SourceRefreshTransitions.commitDenied(it, generation)
                }
                else -> when (val query = queryImages()) {
                    is VaultResult.Success -> {
                        val candidates = query.value.map(::toCandidateRow)
                        // v0.1.4: “Up” first, “Camera” second, rest in the existing newest-first order.
                        val buckets = prioritizeBuckets(groupSourceByBucket(candidates))
                        mutableSource.update { state ->
                            SourceRefreshTransitions.commitSuccess(state, generation, access, buckets)
                        }
                    }
                    // A denied/failed query is never shown as an empty album (S3a acceptance).
                    else -> mutableSource.update { state ->
                        SourceRefreshTransitions.commitError(state, generation, access,
                            resultToBrowserError(query))
                    }
                }
            }
        }
    }

    private fun toCandidateRow(entry: MediaImageEntry) = SourceCandidateRow(
        mediaId = entry.mediaId,
        bucketId = entry.bucketId,
        bucketName = entry.bucketName,
        displayName = entry.displayName,
        sourceIdentity = MediaStoreImageBrowser.canonicalImageUri(entry.mediaId).toString(),
        dateTakenMs = entry.dateTakenMs,
    )

    private fun resultToBrowserError(result: VaultResult<*>): String = when (result) {
        is VaultResult.Rejected -> "没有相册读取权限；未把失败当作空相册。"
        is VaultResult.NeedsValidation, is VaultResult.Unsupported -> "相册读取未通过校验；未把失败当作空相册。"
        is VaultResult.Failure -> "读取相册失败（诊断码 ${result.code}）；未把失败当作空相册。"
        is VaultResult.Success -> error("unreachable")
    }

    fun setActiveBucket(bucketId: Long) { mutableSource.update { it.copy(activeBucketId = bucketId) } }

    fun toggle(mediaId: Long) {
        mutableSource.update { if (it.importSubmitted) it else SourceSelectionTransitions.toggle(it, mediaId) }
    }

    /** 滑动连续选择：见 [SourceSelectionTransitions.setSelected]。 */
    fun setSelected(ids: Set<Long>) {
        mutableSource.update { if (it.importSubmitted) it else SourceSelectionTransitions.setSelected(it, ids) }
    }

    /** 顶栏“全选 / 取消全选”：见 [SourceSelectionTransitions.toggleSelectAll]。 */
    fun toggleSelectAll() {
        mutableSource.update { if (it.importSubmitted) it else SourceSelectionTransitions.toggleSelectAll(it) }
    }

    /**
     * 离开来源浏览（返回键 / 顶栏返回 / 切到底栏其它页）时必须调用：未真正开始导入的选择
     * 不得留到下一次进入（2026-11-02）。
     */
    fun leaveBrowsing() { mutableSource.update(SourceSelectionTransitions::leaveFlow) }

    // ---- External flows: permission dialog + system settings, via the stash interface ----

    /** Wraps the runtime permission launch in an external flow; the dialog itself must not eat session state. */
    fun requestPermission(launch: () -> Unit) {
        if (permissionToken == null) permissionToken = session.beginExternal(ExternalKind.PERMISSION_DIALOG)
        launch()
    }

    /** Callback of the permission launcher: stash the raw result, consume it, close the flow, refresh. */
    fun onPermissionDialogResult() {
        val token = permissionToken ?: return
        session.stashResult(token, ExternalPayload.SystemResult(true))
        session.consumeStashed()
        session.endExternal(token)
        permissionToken = null
        refreshAccessAndLoad()
    }

    fun openSystemSettings(launch: () -> Unit) =
        session.openSystemSettings(fromSourceBrowser = true, launch = launch)

    /** Activity resume owns the token. The unlocked browser reloads when it re-enters composition. */
    fun onSettingsResumeCheck(): Boolean {
        val fromSourceBrowser = session.finishSystemSettings() ?: return false
        if (fromSourceBrowser && !session.lockEnabled.value) refreshAccessAndLoad()
        return true
    }

    // ---- Thumbnails (S3a: never through our own original-byte pipeline) ----

    private val thumbnailLock = Any()
    private val thumbnails = object : LinkedHashMap<String, Bitmap>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>) = size > 64
    }

    suspend fun thumbnail(uri: Uri): Bitmap? = withContext(Dispatchers.IO) {
        val key = uri.toString()
        synchronized(thumbnailLock) { thumbnails[key] }?.let { return@withContext it }
        when (val result = loadThumbnail(uri, 256)) {
            is VaultResult.Success -> {
                val bitmap = result.value
                synchronized(thumbnailLock) { thumbnails[key] = bitmap }
                bitmap
            }
            else -> null // thumbnail failures never block browsing or import
        }
    }

    // ---- S3 confirm -> S4 session ----

    /** Builds the import spec from the current selection; returns the new session id for navigation. */
    fun confirmImport(): Int? {
        val state = mutableSource.value
        if (state.importSubmitted || state.selectedIds.isEmpty()) return null
        if (importJob?.isActive == true) {
            mutableSource.update { it.copy(submitError = "上一次导入仍在运行，请稍后重试。") }
            return null
        }
        val byId = state.buckets.flatMap { it.items }.associateBy { it.mediaId }
        val specs = state.selectedIds.sorted().mapNotNull { id ->
            byId[id]?.let { ImportSpec(it.sourceIdentity, it.displayName) }
        }
        if (specs.isEmpty()) {
            mutableSource.update { it.copy(submitError = "所选照片已不在相册列表中，请刷新后重试。") }
            return null
        }
        sessionCounter += 1
        mutableImport.value = ImportUiState(specs = specs)
        mutableSource.update { it.copy(selectedIds = emptySet(), importSubmitted = true, submitError = null) }
        return sessionCounter
    }

    /** Starts a fresh session's import batch (S4 entry). Retries go through [retryFailed] instead. */
    fun start(sessionId: Int) {
        val current = mutableImport.value
        if (sessionId != sessionCounter || current.specs.isEmpty() || current.rows.isNotEmpty()) return
        val rows = current.specs.mapIndexed { i, s -> ImportRow(i, s.displayName, s.uriString, ImportRowStage.WAITING) }
        runImport(rows, rows.map { it.index })
    }

    /**
     * True when [sessionId] still names the in-memory import session. Specs live in memory only, so
     * after process death / navigation restore the session screen must not spin on IDLE forever —
     * it checks this and shows an explicit "session gone" prompt with a way back instead.
     */
    fun sessionRecognized(sessionId: Int): Boolean =
        sessionId == sessionCounter && mutableImport.value.specs.isNotEmpty()

    /** Retry CTA: re-imports only the failed rows through the same repository batch API (subset). */
    fun retryFailed() {
        val current = mutableImport.value
        if (current.phase != ImportPhase.FINISHED && current.phase != ImportPhase.INTERRUPTED) return
        val retry = failedRowIndexes(current.rows)
        if (retry.isEmpty()) return
        runImport(current.rows, retry)
    }

    private fun runImport(rows: List<ImportRow>, runIndexes: List<Int>) {
        importJob = viewModelScope.launch(Dispatchers.IO) {
            if (!importMutex.tryLock()) return@launch
            cancelRequested = false
            try {
                mutableImport.update { state ->
                    val nextRows = rows.map { row -> if (row.index in runIndexes) row.copy(stage = ImportRowStage.WAITING, message = null) else row }
                    state.copy(
                        phase = ImportPhase.RUNNING,
                        rows = nextRows,
                        checked = 0,
                        checkTotal = runIndexes.size,
                        summary = summarizeImportRows(nextRows),
                    )
                }
                // 2026-11-05 日志：只记张数（无文件名/URI）。
                OpDebugLog.info(OpDebugCategory.IMPORT, "导入开始 共 ${runIndexes.size} 张（含重试）")
                val specs = mutableImport.value.specs
                // Browsing-stage identities already present decide IMPORTED vs REUSED presentation.
                val preExisting = alreadyImportedSourceIdentities(repository.photos.first())
                importSelection(
                    specs, runIndexes, preExisting,
                    prepareImport = { prepareImport(it.toUri()) },
                    importBatch = { requests, onChecked, onOutcome ->
                        repository.importBatch(requests, inspector, onOutcome = onOutcome, onChecked = onChecked)
                    },
                    onChecked = { mutableImport.update { it.copy(checked = it.checked + 1) } },
                ) { row, detail ->
                    mutableImport.update { state ->
                        val nextRows = state.rows.map { if (it.index == row.index) row else it }
                        state.copy(
                            rows = nextRows,
                            summary = summarizeImportRows(nextRows),
                            debugDetails = if (detail == null) state.debugDetails - row.index
                                else state.debugDetails + (row.index to detail),
                        )
                    }
                }
                mutableImport.update { state -> state.copy(phase = ImportPhase.FINISHED) }
                summarizeImportRows(mutableImport.value.rows).let {
                    OpDebugLog.info(OpDebugCategory.IMPORT,
                        "导入完成 新增=${it.imported} 已有=${it.reused} 失败=${it.failed}")
                }
            } catch (cancelled: CancellationException) {
                // Leaving the screen or process death: committed items stay; the rest never started importing.
                val committed = withContext(NonCancellable) {
                    runCatching { alreadyImportedSourceIdentities(repository.photos.first()) }.getOrDefault(emptySet())
                }
                mutableImport.update { state ->
                    state.copy(
                        phase = if (cancelRequested) ImportPhase.CANCELLED else ImportPhase.INTERRUPTED,
                        rows = state.rows.map { row ->
                            when {
                                row.stage != ImportRowStage.WAITING -> row
                                row.sourceIdentity in committed -> row.copy(stage = ImportRowStage.REUSED,
                                    message = null, photoId = null)
                                else -> row.copy(stage = ImportRowStage.WAITING)
                            }
                        },
                    )
                }
                summarizeImportRows(mutableImport.value.rows).let {
                    OpDebugLog.info(OpDebugCategory.IMPORT,
                        "导入${if (cancelRequested) "已取消" else "被中断"} 新增=${it.imported} 已有=${it.reused} 失败=${it.failed} 未处理=${it.waiting}")
                }
                if (!cancelRequested) throw cancelled
            } finally {
                mutableImport.update { it.copy(summary = summarizeImportRows(it.rows)) }
                importMutex.unlock()
            }
            mutableImport.update { it.copy(summary = summarizeImportRows(it.rows)) }
        }
    }

    /** S4 cancel: keeps every committed item; un-started items are simply not imported. */
    fun cancelImport() {
        cancelRequested = true
        importJob?.cancel()
    }

    /** True while an import run is in flight; drives the S4 exit confirmation. */
    val importRunning: Boolean get() = mutableImport.value.phase == ImportPhase.RUNNING

    override fun onCleared() {
        importJob?.cancel()
        // The repository is process-wide (SharedVaultRepository) and deliberately NOT closed here.
    }

    companion object {
        fun factory(application: Application, session: SessionViewModel): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    ImportFlowViewModel(application, session) as T
            }
    }
}
