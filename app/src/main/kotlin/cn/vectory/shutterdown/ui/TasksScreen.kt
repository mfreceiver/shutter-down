// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.shutterdown.R
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val jobTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())
internal val historyTime = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault())

/**
 * 上传任务页顶栏右上角「全部上传」（挂在全局 TopAppBar actions，仅 Tasks 路由组合）：一次聚合发起页面全部
 * 可上传分组的上传，走 [UploadViewModel.runAllPending] 同一后台运行入口（单写者，见其注释）。
 */
@Composable
internal fun TasksTopBarActions(vm: UploadViewModel, uploadUi: UploadUiState, canAct: () -> Boolean) {
    val jobs by vm.jobsOrNull.collectAsStateWithLifecycle()
    val run by vm.runState.collectAsStateWithLifecycle()
    val active = run
    if (active != null) {
        FilledTonalIconButton(onClick = { if (canAct()) vm.stopRun(active.token) }, enabled = !active.stopping) {
            Icon(Icons.Filled.Close, contentDescription = if (active.stopping) "正在停止" else "停止本次上传")
        }
        return
    }
    val ids = remember(jobs) { tasksUploadAllJobIds(jobs) }
    val enabled = tasksUploadAllEnabled(ids, uploadUi.busy)
    TextButton(
        onClick = { if (enabled && canAct()) vm.runAllPending(ids) },
        enabled = enabled,
    ) { Text("全部上传") }
}

/** The root route registers this after the library's ordinary double-back handler. */
@Composable
internal fun UploadExitGuard(vm: UploadViewModel, selecting: Boolean) {
    val run by vm.runState.collectAsStateWithLifecycle()
    val activity = LocalActivity.current
    var exitToken by remember { mutableStateOf<Any?>(null) }
    BackHandler(enabled = run != null && !selecting) {
        exitToken = vm.runState.value?.token
    }
    val active = run?.takeIf { it.token === exitToken } ?: return
    AlertDialog(
        onDismissRequest = { exitToken = null },
        properties = DialogProperties(securePolicy = LocalSecureWindowPolicy.current),
        title = { Text("正在上传，确认退出？") },
        text = {
            Column {
                Text(
                    if (active.stopping) "正在完成当前照片，剩余照片保留待上传。"
                    else stringResource(R.string.task_upload_exit_background)
                )
                if (!active.stopping) StopRunButton(active, onStop = vm::stopRun)
            }
        },
        confirmButton = {
            TextButton(onClick = { exitToken = null; activity?.finish() }) { Text("退出（后台继续）") }
        },
        dismissButton = {
            TextButton(onClick = { exitToken = null }) { Text("留在应用") }
        },
    )
}

/**
 * 上传页：没有"新建上传"，也不再选照片——发送（整理/预分发）在主界面完成；
 * 这里按目标分组显示每个目标名下待上传的照片数，点「上传」即执行（runGroup）。
 * 任务卡片保留：进入任务详情 / 处理冲突与失败。
 */
@Composable
internal fun TasksScreen(
    listState: LazyListState,
    topPadding: Dp,
    vm: UploadViewModel,
    uploadUi: UploadUiState,
    hasTarget: Boolean? = true,
    onOpenJob: (String) -> Unit,
    /** 实时读会话锁：确认执行前复核（默认 fail closed）。 */
    isUnlocked: () -> Boolean = { false },
    // 2026-11-05：无目标时的「去设置」入口（只加按钮，不触碰本页状态口径）。
    onOpenSettings: () -> Unit = {},
) {
    val jobsOrNull by vm.jobsOrNull.collectAsStateWithLifecycle()
    val historyOrNull by vm.history.collectAsStateWithLifecycle()
    val sections = remember(jobsOrNull, historyOrNull) { tasksSectionState(jobsOrNull, historyOrNull) }
    val jobs = jobsOrNull.orEmpty()
    val runState = vm.runState.collectAsStateWithLifecycle()
    val run = runState.value
    val activeGroupKey = run?.activeGroupKey
    val groups = remember(jobs, activeGroupKey, run) { tasksGroups(jobs, activeGroupKey, run) }
    val jobsByGroup = remember(jobs) { jobs.groupBy(::tasksGroupKey) }
    val jobsById = remember(jobs) { jobs.associateBy { it.jobId } }
    var expandedGroupKeys by remember { mutableStateOf(emptySet<String>()) }
    val busyBar = remember { MutableTransitionState(false) }.apply { targetState = uploadUi.busy }
    // v0.1.6（R02）：清除历史先确认。待确认请求与对话框都在 LockGate content 的组合内——锁定时整棵内容树
    // （含对话框与本状态）不再组合；确认执行前再复核会话锁。请求冻结的是点击当时的 jobId 列表。
    var pendingClear by remember { mutableStateOf<HistoryClearRequest?>(null) }
    pendingClear?.let { request ->
        TaskHistoryClearDialog(request, isUnlocked, clear = vm::clearHistory, onDismiss = { pendingClear = null })
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = listState,
        contentPadding = PaddingValues(
            start = Dimens.PageHorizontal, end = Dimens.PageHorizontal,
            top = topPadding + Dimens.xl24, bottom = Dimens.xl24,
        ),
        verticalArrangement = Arrangement.spacedBy(Dimens.m12),
    ) {
        // Keep the row during its exit transition; omit it at rest to avoid an empty list gap.
        if (busyBar.currentState || busyBar.targetState || !busyBar.isIdle) {
            item(key = "busy") {
                AnimatedVisibility(
                    visibleState = busyBar,
                    enter = fadeIn(Motion.enter()) + expandVertically(Motion.enter()),
                    exit = fadeOut(Motion.exit(Motion.Medium)) + shrinkVertically(Motion.exit(Motion.Medium)),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(Dimens.s8)) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(stringResource(R.string.task_operation_in_progress), style = AppTypography.supporting)
                    }
                }
            }
        }
        if (hasTarget == false) {
            item(key = "no-target") {
                Column(verticalArrangement = Arrangement.spacedBy(Dimens.m12)) {
                    Notice(
                        "还没有上传目标", "先在「设置」里配置一台服务器和目标，之后就能把照片上传到你的 NAS。",
                        animateAppear = false,
                    )
                    Button(onClick = onOpenSettings) { Text("去设置") }
                }
            }
        }
        if (!sections.jobsLoaded) {
            item(key = "loading") {
                LoadingState("正在读取任务…", Modifier.fillMaxWidth().padding(vertical = Dimens.xl24))
            }
        } else if (groups.isEmpty() && hasTarget != false && sections.history.isNullOrEmpty()) {
            item(key = "empty") {
                EmptyState(
                    icon = Icons.AutoMirrored.Filled.List,
                    title = "暂无待上传的照片",
                    body = "发送后的照片会显示在这里。",
                    modifier = Modifier.fillMaxWidth().motionItem(this),
                )
            }
        }
        taskGroupSection(
            groups = groups,
            jobsByGroup = jobsByGroup,
            jobsById = jobsById,
            runState = runState,
            expandedGroupKeys = expandedGroupKeys,
            uploadEnabled = !uploadUi.busy && run == null,
            onToggleGroup = { key, expanded ->
                expandedGroupKeys = if (expanded) expandedGroupKeys - key else expandedGroupKeys + key
            },
            onUpload = vm::runGroup,
            onStop = vm::stopRun,
            onOpenJob = onOpenJob,
        )
        if (!sections.history.isNullOrEmpty()) {
            taskHistorySection(sections.history, jobs, onOpenJob, onRequestClear = { pendingClear = it })
        }
    }
}
