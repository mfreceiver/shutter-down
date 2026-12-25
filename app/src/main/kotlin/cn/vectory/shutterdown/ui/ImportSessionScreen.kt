// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.shutterdown.R
import cn.vectory.shutterdown.core.ImportRowStage
import kotlinx.coroutines.launch

/**
 * S4 ImportSession (§2/S4): the import-in-progress screen. Per-item result
 * rows (success / reused / failure with ErrorPresenter copy + the fixed preservation statement), an overall
 * N-success / M-failure summary, retry of just the failed subset through the same batch API, and an exit
 * confirmation while running. The import itself lives in viewModelScope: navigating away never cancels it.
 */
@Composable
internal fun ImportSessionScreen(
    vm: ImportFlowViewModel,
    sessionId: Int,
    onDone: () -> Unit,
    onReselect: () -> Unit,
    feedback: FeedbackController,
    onOpenSourceDelete: (List<String>) -> Unit = {},
) {
    val ui by vm.importUi.collectAsStateWithLifecycle()
    var confirmExit by remember { mutableStateOf(false) }
    // rememberSaveable：“请求进入删源”旗标在旋转 / Activity 重建后仍在（2026-11-08 起不再有应用内确认框）。
    var confirmDeleteOriginals by rememberSaveable { mutableStateOf(false) }
    val clipboard = LocalClipboard.current
    val copyScope = rememberCoroutineScope()
    var expandedDebug by remember { mutableStateOf<Int?>(null) }

    // Entering the screen starts the session exactly once per session id.
    LaunchedEffect(sessionId) { vm.start(sessionId) }

    // 2026-11-08：导入全部完成（无失败项）后自动进入删源页并发出系统删除请求；有失败项时保留重试
    // 入口，并要求用户明确选择是否发起系统删源授权。
    LaunchedEffect(ui.phase, ui.summary.imported, ui.summary.failed) {
        if (shouldAutoPromptDeleteOriginals(ui.phase, ui.summary.imported, ui.summary.failed)) {
            confirmDeleteOriginals = true
        }
    }

    // 运行中退出必须确认：已完成的保留，未开始的不再导入。
    BackHandler(enabled = ui.phase == ImportPhase.RUNNING) { confirmExit = true }
    // 非运行中的系统返回键 / 顶栏返回 = 页面上的“返回”：一律进入图库（见 AppNavHost onDone）。
    BackHandler(enabled = ui.phase != ImportPhase.RUNNING) { onDone() }

    Column(Modifier.fillMaxSize().padding(Dimens.PageHorizontal), verticalArrangement = Arrangement.spacedBy(Dimens.m12)) {
        // 2026-11-08（增加动画）：阶段切换（运行中→完成/取消/中断）整块交叉淡化 150ms，不再瞬间换版面。
        AnimatedContent(
            targetState = ui.phase,
            transitionSpec = { Motion.fadeThrough() },
            label = "importPhase",
        ) { phase ->
        // 退出中的旧阶段内容（淡出 150ms）仍可点：Visible 门控——容器层吞指针事件，各按钮回调内再复核
        // （否则点「重试」后误点退出中的 FINISHED「完成」会在 RUNNING 期间保留删源旗标）。
        val settled = isSettled()
        Column(Modifier.blockPointerUnless(settled), verticalArrangement = Arrangement.spacedBy(Dimens.m12)) { when (phase) {
            ImportPhase.RUNNING -> {
                // Combine staging and settlement so completing phase 1 never resets the progress bar.
                // Rows outside a retry subset already count as settled in the session summary.
                val workTotal = ui.checkTotal + ui.summary.total
                val smooth by animateFloatAsState(
                    targetValue = if (workTotal > 0) (ui.checked + ui.summary.done).toFloat() / workTotal else 0f,
                    animationSpec = Motion.progress(),
                    label = "importProgress",
                )
                if (workTotal > 0) LinearProgressIndicator(
                    progress = { smooth },
                    modifier = Modifier.fillMaxWidth(),
                ) else LinearProgressIndicator(Modifier.fillMaxWidth())
                if (ui.checked < ui.checkTotal) {
                    Text(
                        stringResource(R.string.import_check_progress, ui.checked, ui.checkTotal),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Text(
                    stringResource(R.string.import_saved_progress, ui.summary.imported, ui.summary.total),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            ImportPhase.FINISHED -> {
                SummaryCard(ui.summary.imported, ui.summary.reused, ui.summary.failed)
                if (ui.summary.failed > 0) {
                    Button(onClick = { if (isSettled()) onDone() }) { Text("保留原片并回图库") }
                    OutlinedButton(onClick = { if (isSettled()) vm.retryFailed() }) {
                        Text("重试失败项（${ui.summary.failed}）")
                    }
                    if (ui.summary.imported > 0) {
                        Text(
                            "可向系统相册请求删除已成功导入的 ${ui.summary.imported} 张原片。应用私有副本与上传计划会保留。",
                            style = AppTypography.body,
                        )
                        TextButton(onClick = { if (isSettled()) confirmDeleteOriginals = true }) {
                            Text("请求删除系统相册原片")
                        }
                    }
                } else if (ui.summary.imported == 0) {
                    Button(onClick = { if (isSettled()) onDone() }) { Text("保留原片并回图库") }
                }
                val details = ui.rows.filter { it.stage == ImportRowStage.FAILED }
                    .sortedBy { it.index }
                    .mapNotNull { row -> ui.debugDetails[row.index]?.let { "—— 第 ${row.index + 1} 项 ——\n$it" } }
                if (details.isNotEmpty()) OutlinedButton(onClick = {
                    copyScope.launch {
                        if (isSettled()) copyDiagnosticEntries(details, "\n\n", clipboard, feedback)
                    }
                }) {
                    Text("复制失败详情")
                }
            }
            ImportPhase.CANCELLED -> {
                SummaryCard(ui.summary.imported, ui.summary.reused, ui.summary.failed)
                Text("已按你的要求停止导入。", style = MaterialTheme.typography.bodyMedium)
                // 2026-11-08：取消后「返回」与系统返回键一致，只走 onDone，不触发系统删除。
                Button(onClick = { if (isSettled()) onDone() }) { Text("返回") }
            }
            ImportPhase.INTERRUPTED -> {
                Notice("导入被中断", "已提交的照片保留。")
                SummaryCard(ui.summary.imported, ui.summary.reused, ui.summary.failed)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (ui.summary.failed > 0 || ui.summary.waiting > 0) Button(onClick = { if (isSettled()) vm.retryFailed() }) { Text("重试未完成项") }
                    // 2026-11-08：中断后「返回」只走 onDone，不触发系统删除。
                    Button(onClick = { if (isSettled()) onDone() }) { Text("返回") }
                }
            }
            // IDLE with an unrecognized session (nav restore / process death): specs are memory-only, so
            // there is nothing to run or show — an explicit prompt instead of an forever-spinning bar.
            ImportPhase.IDLE -> if (!vm.sessionRecognized(sessionId)) {
                Text("导入已结束", style = MaterialTheme.typography.titleMedium)
                Text(
                    "请返回重新选择照片。",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Button(onClick = { if (isSettled()) onReselect() }) { Text("返回重新选择") }
            } else {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        } } }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxSize()) {
            items(ui.rows, key = { it.index }) { row ->
                val title = when (row.stage) {
                    ImportRowStage.WAITING -> "排队中"
                    ImportRowStage.IMPORTED -> "已导入"
                    ImportRowStage.REUSED -> "已导入过，未重复导入"
                    ImportRowStage.FAILED -> row.message?.title ?: "导入失败"
                }
                val supporting = buildList {
                    if (row.stage == ImportRowStage.FAILED) {
                        row.message?.body?.let(::add)
                        row.message?.preserved?.let(::add)
                        if (row.message?.preserved == null) add(row.failurePreservedNote ?: "")
                        row.message?.diagnosticCode?.let { add("诊断码 $it") }
                    }
                    // 2026-11-04：缺 EXIF 拍摄时间时以导入时刻为拍摄时间，“缺拍摄时间 · 补录后
                    // 才能上传”状态与阻塞不复存在。
                }.filter { it.isNotBlank() }
                Surface(
                    modifier = Modifier.fillMaxWidth().motionItem(this),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    Row(
                        Modifier.padding(Dimens.l16),
                        horizontalArrangement = Arrangement.spacedBy(Dimens.m12),
                    ) {
                        Crossfade(targetState = row.stage, animationSpec = Motion.short(), label = "importRowIcon") { stage ->
                            val colors = MaterialTheme.colorScheme
                            val failed = stage == ImportRowStage.FAILED
                            Surface(
                                modifier = Modifier.size(36.dp),
                                shape = CircleShape,
                                color = if (failed) colors.errorContainer else colors.secondaryContainer,
                                contentColor = if (failed) colors.onErrorContainer else colors.onSecondaryContainer,
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        when (stage) {
                                            ImportRowStage.WAITING -> Icons.Default.DateRange
                                            ImportRowStage.IMPORTED -> Icons.Default.Check
                                            ImportRowStage.REUSED -> Icons.Default.Done
                                            ImportRowStage.FAILED -> Icons.Default.Warning
                                        },
                                        contentDescription = null,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        }
                        Column(Modifier.weight(1f).motionSize(), verticalArrangement = Arrangement.spacedBy(Dimens.xs4)) {
                            Text(row.displayName, style = AppTypography.cardTitle)
                            Text(title, style = AppTypography.supporting)
                            supporting.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                            val debug = ui.debugDetails[row.index]
                            if (row.stage == ImportRowStage.FAILED && debug != null) {
                                if (expandedDebug == row.index) {
                                    Text(debug, style = MaterialTheme.typography.bodySmall)
                                    Row(horizontalArrangement = Arrangement.spacedBy(Dimens.s8)) {
                                        TextButton(onClick = { copyScope.launch { clipboard.copyPlainText(debug) } }) {
                                            Text("复制详情")
                                        }
                                        TextButton(onClick = { expandedDebug = null }) { Text("收起") }
                                    }
                                } else {
                                    TextButton(onClick = { expandedDebug = row.index }) { Text("查看详情") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmExit) AlertDialog(
        onDismissRequest = { confirmExit = false },
        properties = DialogProperties(securePolicy = LocalSecureWindowPolicy.current),
        title = { Text("停止剩余导入？") },
        text = { Text("已导入 ${ui.summary.done} 张。") },
        confirmButton = {
            // 2026-11-08：停止并退出 = 取消导入后只走 onDone，不触发系统删除（与取消页「返回」一致）。
            TextButton(onClick = { confirmExit = false; vm.cancelImport(); onDone() }) { Text("停止并退出") }
        },
        dismissButton = { TextButton(onClick = { confirmExit = false }) { Text("继续导入") } },
    )

    // 2026-11-08：导入完成后不再在应用内询问“是否删除原片”——直接进入删源页，由它发出系统
    // 删除请求（系统自己的授权弹窗是唯一确认）；本应用不跟踪结果、无二次确认。photoIds 只取本次成功导入的行。
    // lease 语义不变（SourceDeleteViewModel：prepare→发出系统请求期间持有，请求发出即释放，见 docs/ARCHITECTURE.md「删源与应用锁」）。
    // 旗标 confirmDeleteOriginals（沿用名，现义为“请求进入删源”）用 rememberSaveable：旋转 / 重建后仍在；
    // 触发前先清旗标，保证只触发一次。
    val importedPhotoIds = remember(ui) { ui.rows.filter { it.stage == ImportRowStage.IMPORTED }.mapNotNull { it.photoId } }
    val deleteStep = importDeleteStep(confirmDeleteOriginals, ui.phase, importedPhotoIds.size)
    LaunchedEffect(deleteStep) {
        when (deleteStep) {
            ImportDeleteStep.IDLE -> Unit
            ImportDeleteStep.OPEN_DELETE -> { confirmDeleteOriginals = false; onOpenSourceDelete(importedPhotoIds) }
            ImportDeleteStep.SKIP -> { confirmDeleteOriginals = false; onDone() }
        }
    }
}

/**
 * 导入结束后进入删源页的决策（2026-11-08，取代原“删原片提示框”可见性决策）：
 * 未请求 = IDLE；已请求但导入仍在运行（“停止并退出”后取消尚未落定）= IDLE（等终态再决定，避免用不完整的成功行
 * 发起删除）；已请求、已落定且有已导入照片 = OPEN_DELETE（直接进入删源页发出系统请求）；已请求、已落定但没有
 * 已导入照片 = SKIP（无原片可删，直接收尾回图库）。
 * 2026-11-08：CANCELLED / INTERRUPTED 落定后一律 SKIP（只收尾回图库，不删源，无论已导入多少张）；
 * 页面上这两阶段的「返回」/「停止并退出」本就直接走 onDone，此分支是纯函数层的兜底。
 */
internal enum class ImportDeleteStep { IDLE, OPEN_DELETE, SKIP }

internal fun importDeleteStep(requested: Boolean, phase: ImportPhase, importedCount: Int): ImportDeleteStep = when {
    !requested || phase == ImportPhase.RUNNING -> ImportDeleteStep.IDLE
    phase == ImportPhase.CANCELLED || phase == ImportPhase.INTERRUPTED -> ImportDeleteStep.SKIP
    importedCount > 0 -> ImportDeleteStep.OPEN_DELETE
    else -> ImportDeleteStep.SKIP
}

/**
 * 导入结束后是否自动进入删源（系统删除请求）：仅在会话 FINISHED、至少一张成功导入且没有失败项时。
 * 有失败项时先让用户看结果或重试，再明确选择是否发起删源。
 */
internal fun shouldAutoPromptDeleteOriginals(phase: ImportPhase, imported: Int, failed: Int): Boolean =
    phase == ImportPhase.FINISHED && imported > 0 && failed == 0

@Composable
private fun SummaryCard(imported: Int, reused: Int, failed: Int) {
    // 结构玻璃（2026-11-28 玻璃覆盖面扩展）：与任务详情页首摘要同材质，统一走 GlassCard。
    GlassCard {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("${imported} 张成功导入 / ${failed} 张失败",
                style = AppTypography.cardTitle,
                color = MaterialTheme.colorScheme.onSurface)
            if (reused > 0) Text("另有 $reused 张已导入过，未重复导入。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface)
            if (failed > 0) Text("失败项未导入。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface)
        }
    }
}
