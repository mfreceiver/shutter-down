// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cn.vectory.shutterdown.core.Photo
import cn.vectory.shutterdown.core.LibraryState
import cn.vectory.shutterdown.core.RetestRules
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.Target
import cn.vectory.shutterdown.core.TargetPaths
import cn.vectory.shutterdown.core.displayLabel

internal data class SendTargetGroup(val serverId: String, val server: Server?, val targets: List<Target>)

internal fun groupSendTargets(targets: List<Target>, servers: List<Server>): List<SendTargetGroup> =
    targets.groupBy { it.serverId }.map { (serverId, grouped) ->
        SendTargetGroup(serverId, servers.firstOrNull { it.id == serverId }, grouped)
    }

/** S9: exclude unnamed, non-active, deleted, leased, and protected photos. */
internal fun uploadEligiblePhotos(photos: List<Photo>, protectedIds: Set<String>): List<Photo> =
    photos.filter {
        it.plannedUploadName != null && it.libraryState == LibraryState.ACTIVE &&
            it.deletedAt == null && it.activeLease == null && it.id !in protectedIds
    }

/** 从图库选图快照中取出当前仍可发送的照片。 */
internal fun eligibleSelectedPhotoIds(
    photos: List<Photo>,
    preselectedIds: Set<String>,
    protectedIds: Set<String>,
): List<String> {
    val eligible = uploadEligiblePhotos(photos, protectedIds).map { it.id }.toSet()
    return preselectedIds.filter { it in eligible }
}

/**
 * S9 排除原因（单测可锁口径）：被预选但不满足上传条件的照片数量提示。
 */
internal fun excludedSelectedCount(
    photos: List<Photo>,
    preselectedIds: Set<String>,
    protectedIds: Set<String>,
): Int = preselectedIds.size - eligibleSelectedPhotoIds(photos, preselectedIds, protectedIds).size

/**
 * m5（2026-11-02）：发送短流程的分流决策提取为纯函数（可 JVM 单测）——composable 只负责渲染，
 * "eligible=0 不建任务 / 无可用目标不建任务 / 正常创建"的调用契约在这里锁定。
 */
internal sealed interface SendFlowDecision {
    /** 无可发送照片：展示提示并返回，绝不调用 createJob。 */
    data object NoEligiblePhotos : SendFlowDecision

    /** 无可用目标（目标过滤后为空）：展示提示并返回，绝不调用 createJob。 */
    data object NoSelectableTargets : SendFlowDecision

    /** 正常路径：[photoIds] 与 [targetId] 传给 createJob；任务创建后返回整理页。 */
    data class CreateJob(val photoIds: List<String>, val targetId: String) : SendFlowDecision
}

internal fun sendFlowDecision(
    eligibleIds: List<String>,
    selectableTargetIds: List<String>,
    chosenTargetId: String?,
): SendFlowDecision = when {
    eligibleIds.isEmpty() -> SendFlowDecision.NoEligiblePhotos
    selectableTargetIds.isEmpty() -> SendFlowDecision.NoSelectableTargets
    chosenTargetId == null || chosenTargetId !in selectableTargetIds -> WaitingForTargetChoice
    else -> SendFlowDecision.CreateJob(eligibleIds, chosenTargetId)
}

/** UI 初始态：已进入正常列表但用户尚未点选目标（点选即 createJob）。 */
internal object WaitingForTargetChoice : SendFlowDecision

internal fun recentSendTargetIds(targets: List<Target>, newestTargetIds: List<String>): List<String> {
    val known = targets.map { it.id }.toSet()
    return newestTargetIds.asSequence().filter { it in known }.distinct().take(3).toList()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SendTargetScreen(
    vm: UploadViewModel,
    session: SendSession,
    photos: List<Photo>,
    servers: List<Server>,
    targets: List<Target>,
    ui: LibraryUiState,
    dataLoaded: Boolean,
    onAddTarget: () -> Unit,
) {
    val eligibleIds = eligibleSelectedPhotoIds(photos, session.ids, ui.protectedIds)
    val excluded = session.ids.size - eligibleIds.size
    val groups = groupSendTargets(targets, servers)
    val selectable = groups.filter { it.server != null }.flatMap { it.targets }
    val repeatedNames = targets.groupingBy { it.label }.eachCount()
    val recent = if (selectable.size > 3) {
        recentSendTargetIds(selectable, vm.recentTargetIds)
            .mapNotNull { id -> selectable.find { it.id == id } }
    } else emptyList()
    fun submit(target: Target) {
        val decision = sendFlowDecision(eligibleIds, selectable.map { it.id }, target.id)
        if (decision is SendFlowDecision.CreateJob) vm.submitSend(decision.photoIds.toSet(), decision.targetId, target.label)
    }
    val submitting = session.submittingTargetId != null
    val currentSubmitting by rememberUpdatedState(submitting)
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = false,
        confirmValueChange = { it != SheetValue.Hidden || !currentSubmitting },
    )

    ModalBottomSheet(
        onDismissRequest = { if (!submitting) vm.dismissSend() },
        sheetState = sheetState,
        sheetGesturesEnabled = !submitting,
    ) {
        session.error?.let { error ->
            Text("发送失败：$error", color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
        }
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 600.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            item {
                Text("发送到 · ${session.ids.size} 张", style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
            }
            if (!dataLoaded) item { Text("正在加载…", modifier = Modifier.padding(24.dp)) }
            if (dataLoaded && excluded > 0) item {
                Text("可发送 ${eligibleIds.size} 张，跳过 $excluded 张。原因可能是无固定上传名、处理中、已删除或受保护。",
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 24.dp))
            }
            if (dataLoaded && eligibleIds.isEmpty()) item {
                Text("没有可发送的照片", modifier = Modifier.padding(24.dp))
            }
            if (dataLoaded && targets.isEmpty()) item {
                Column(Modifier.padding(horizontal = 24.dp, vertical = 12.dp)) {
                    Text("暂无上传目标")
                    TextButton(onClick = onAddTarget, enabled = !submitting) { Text("添加上传目标") }
                }
            }
            if (dataLoaded && targets.isNotEmpty()) {
                if (recent.isNotEmpty()) {
                    item { Text("最近使用", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)) }
                    items(recent, key = { "recent:${it.id}" }) { target ->
                        val server = servers.find { it.id == target.serverId }
                        SendTargetRow(target, server, session.submittingTargetId, eligibleIds.isNotEmpty() && !submitting,
                            repeatedNames.getValue(target.label) > 1, showServer = groups.size > 1) { submit(target) }
                    }
                    item { Text("全部目标", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)) }
                }
                groups.forEach { group ->
                    val server = group.server
                    val retest = server != null && RetestRules.needsRetest(server.configVersion, server.connTestedVersion)
                    if (groups.size > 1 || retest || server == null) item(key = "server:${group.serverId}") {
                        val heading = when {
                            server == null -> "服务器已不存在，请重新配置"
                            groups.size == 1 -> "连接需重测，仍可加入待上传"
                            retest -> "${server.displayLabel} · 连接需重测"
                            else -> server.displayLabel
                        }
                        Text(heading, style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
                    }
                    items(group.targets, key = { "target:${it.id}" }) { target ->
                        SendTargetRow(target, server, session.submittingTargetId, eligibleIds.isNotEmpty() && !submitting,
                            repeatedNames.getValue(target.label) > 1) { submit(target) }
                    }
                }
            }
        }
    }
}

@Composable
private fun SendTargetRow(
    target: Target,
    server: Server?,
    submittingTargetId: String?,
    enabled: Boolean,
    showPath: Boolean,
    showServer: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .clickable(enabled = enabled && server != null, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Filled.FolderOpen, contentDescription = null)
        Column(Modifier.weight(1f)) {
            Text(target.label, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyLarge)
            if (showServer && server != null) Text(server.displayLabel, style = AppTypography.supporting)
            if (showPath) Text(
                TargetPaths.displayTargetPath(target.shareName, target.relativePath, server?.baseShare, server?.basePath),
                style = AppTypography.supporting,
            )
        }
        if (submittingTargetId == target.id) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
    }
}
