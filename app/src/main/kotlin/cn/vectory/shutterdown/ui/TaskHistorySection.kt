// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import cn.vectory.shutterdown.R
import cn.vectory.shutterdown.core.UploadHistoryEntry
import cn.vectory.shutterdown.core.UploadJobSummary

internal fun LazyListScope.taskHistorySection(
    history: List<UploadHistoryEntry>?,
    jobs: List<UploadJobSummary>,
    onOpenJob: (String) -> Unit,
    onRequestClear: (HistoryClearRequest?) -> Unit,
) {
    val shownHistory = history.orEmpty()
    item(key = "history-header") {
        Column(modifier = Modifier.motionItem(this).padding(top = Dimens.xl24)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                SettingsSectionTitle("上传历史", modifier = Modifier.weight(1f))
                if (shownHistory.isNotEmpty()) {
                    IconButton(onClick = { onRequestClear(requestHistoryClear(shownHistory.map { it.jobId }, all = true)) }) {
                        Icon(Icons.Filled.DeleteSweep, contentDescription = "清除全部历史")
                    }
                }
            }
        }
    }
    if (history?.isEmpty() == true) {
        item(key = "history-empty") {
            Surface(
                modifier = Modifier.fillMaxWidth().motionItem(this),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Text("暂无上传历史", style = AppTypography.body, modifier = Modifier.padding(Dimens.l16))
            }
        }
    }
    items(shownHistory, key = { "h-" + it.jobId }) { entry ->
        val live = jobs.any { it.jobId == entry.jobId }
        TaskHistoryCard(
            entry = entry,
            live = live,
            onOpen = { onOpenJob(entry.jobId) },
            onRequestClear = { onRequestClear(requestHistoryClear(listOf(entry.jobId), all = false)) },
            modifier = Modifier.fillMaxWidth().motionItem(this),
        )
    }
}

@Composable
private fun TaskHistoryCard(
    entry: UploadHistoryEntry,
    live: Boolean,
    onOpen: () -> Unit,
    onRequestClear: () -> Unit,
    modifier: Modifier,
) {
    // 标题、时间和结果标签后保留单条删除操作。
    // 任务行仍在（如含失败项的任务）→ 点击进详情；删除只清除历史展示行，不动队列。
    val historyRow: @Composable () -> Unit = {
        Row(Modifier.padding(start = 16.dp, top = 4.dp, bottom = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(historyTitle(entry), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                entry.targetPath?.takeIf { it.isNotBlank() }?.let { path ->
                    Text(
                        stringResource(R.string.task_history_original_path, path),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = AppTypography.supporting,
                    )
                }
                Text(historyTime.format(entry.createdAt), style = AppTypography.supporting)
            }
            StatusLabel(historyResult(entry), error = entry.allFailed)
            IconButton(onClick = onRequestClear) {
                Icon(Icons.Filled.Delete, contentDescription = "删除")
            }
        }
    }
    // 历史行保持实面 M3 Card（已归档 = 非操作区，与上方玻璃材质的待上传组拉开层级；
    // 也避免长历史列表同时挂几十个模糊渲染节点）。
    val historyColors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    if (live) {
        Card(
            onClick = onOpen,
            modifier = modifier,
            colors = historyColors,
        ) { historyRow() }
    } else {
        Card(modifier, colors = historyColors) { historyRow() }
    }
}

@Composable
internal fun TaskHistoryClearDialog(
    request: HistoryClearRequest,
    isUnlocked: () -> Boolean,
    clear: (List<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val body: (@Composable () -> Unit)? = if (request.all) { { Text("仅清除记录，不影响照片和上传队列") } } else null
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = LocalSecureWindowPolicy.current),
        title = { Text(historyClearTitle(request)) },
        text = body,
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                runConfirmedHistoryClear(request, unlocked = isUnlocked(), clear = clear)
            }) { Text("清除", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = { onDismiss() }) { Text("取消") } },
    )
}

@Composable
internal fun StatusLabel(text: String, error: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(percent = 50),
        color = if (error) colors.errorContainer else colors.secondaryContainer,
        contentColor = if (error) colors.onErrorContainer else colors.onSecondaryContainer,
    ) {
        Text(text, modifier = Modifier.padding(horizontal = Dimens.s8, vertical = Dimens.xs4), style = AppTypography.caption)
    }
}

/** 待确认的清除历史请求：[all]=标题栏「清除全部历史」，否则为单条记录移除。冻结点击时的 jobId 列表。 */
internal data class HistoryClearRequest(val jobIds: List<String>, val all: Boolean)

/** 点击清除按钮：只产生待确认请求（无可清除项 → null），**不**调用 clearHistory。 */
internal fun requestHistoryClear(jobIds: List<String>, all: Boolean): HistoryClearRequest? =
    if (jobIds.isEmpty()) null else HistoryClearRequest(jobIds, all)

internal fun historyClearTitle(request: HistoryClearRequest): String =
    if (request.all) "清除上传历史？" else "移除这条记录？"

/** 用户点「清除」确认后才调用 [clear]；锁定时不执行。返回是否真正发起。取消 = 不调用本函数。 */
internal fun runConfirmedHistoryClear(
    request: HistoryClearRequest,
    unlocked: Boolean,
    clear: (List<String>) -> Unit,
): Boolean {
    if (!unlocked || request.jobIds.isEmpty()) return false
    clear(request.jobIds)
    return true
}

/** 历史条目的结果：全部成功 / 部分成功(x/y) / 失败（无任何成功、仅有失败）。 */
internal fun historyResult(entry: UploadHistoryEntry): String = when {
    entry.allSucceeded -> "全部成功"
    entry.allFailed -> "失败"
    else -> "部分成功(${entry.succeeded}/${historyCount(entry)})"
}

/** 历史条目张数（任务有效项数；至少覆盖成功+失败）。 */
internal fun historyCount(entry: UploadHistoryEntry): Int = maxOf(entry.total, entry.succeeded + entry.failed)

/** 历史主标题（单行）：「目标名 · N 张」。 */
internal fun historyTitle(entry: UploadHistoryEntry): String = "${entry.targetLabel} · ${historyCount(entry)} 张"

/** 历史副标题（单行）：「MM-dd HH:mm · 结果」。 */
internal fun historySubtitle(entry: UploadHistoryEntry, timeText: String): String = "$timeText · ${historyResult(entry)}"
