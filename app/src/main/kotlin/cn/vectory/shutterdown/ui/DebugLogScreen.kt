// SPDX-License-Identifier: GPL-3.0-only
// 2026-11-04 需求：系统设置→调试→日志——查看操作/网络日志（2026-11-05 起含导入/上传/冲突/清理/服务等关键流程普通日志），支持单条复制、复制全部、清空（确认）。
// 2026-11-05：仅内存环形缓冲，退出应用即清除——移除 v0.1.10 的文件持久化（不再合并/读取文件，启动时清掉历史遗留文件）。
// 不含凭据（记录点纪律与脱敏见 OpDebugLog.kt）。
package cn.vectory.shutterdown.ui

import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import cn.vectory.shutterdown.core.OpDebugLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** 「复制全部」拼接文本的软封顶（约 150K 字符），防止超长剪贴板内容导致写入失败或卡顿。 */
private const val COPY_ALL_CHAR_CAP = 150_000

@Composable
fun DebugLogScreen(
    /** 全局反馈通道（§8.3）：复制成功等瞬时提示走全局 SnackbarHost。 */
    feedback: FeedbackController,
) {
    val clipboard = LocalClipboard.current
    val copyScope = rememberCoroutineScope()
    // 2026-11-05：仅内存（退出应用即清除），不再合并文件。OpDebugLog 非可观察：进入页面与清空后重读。
    var refresh by remember { mutableIntStateOf(0) }
    val lines = remember(refresh) { OpDebugLog.snapshot() }
    var confirmClear by remember { mutableStateOf(false) }
    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        properties = DialogProperties(securePolicy = LocalSecureWindowPolicy.current),
        title = { Text("清空日志？") },
        text = { Text("清除已记录的日志，不影响照片和上传队列。") },
        confirmButton = {
            TextButton(onClick = {
                OpDebugLog.clear()
                refresh++; confirmClear = false
                feedback.show("已清空")
            }) { Text("清空") }
        },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } },
    )
    Column(Modifier.fillMaxSize().padding(Dimens.PageHorizontal), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        GlassCard {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = Dimens.m12, vertical = Dimens.xs4),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimens.xs4),
            ) {
                Text(
                    "共 ${lines.size} 条",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = { copyScope.launch { copyDiagnosticEntries(lines, "\n", clipboard, feedback) } },
                    enabled = lines.isNotEmpty(),
                ) { Text("复制全部") }
                TextButton(onClick = { confirmClear = true }, enabled = lines.isNotEmpty()) { Text("清空") }
            }
        }
        if (lines.isEmpty()) {
            EmptyState(Icons.AutoMirrored.Filled.List, "暂无日志记录", "应用操作产生的日志将显示在这里。", Modifier.fillMaxSize())
        } else {
            LazyColumn(contentPadding = PaddingValues(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(lines.size) { index ->
                    val line = lines[index]
                    Card(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.padding(start = 12.dp, top = 4.dp, bottom = 4.dp, end = 4.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Text(
                                line,
                                Modifier.weight(1f).padding(vertical = 4.dp),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                            IconButton(onClick = {
                                copyScope.launch {
                                    val copied = clipboard.tryCopyPlainText(line)
                                    feedback.show(if (copied) "已复制" else "内容过大，复制失败")
                                }
                            }) { Icon(Icons.Filled.ContentCopy, contentDescription = "复制") }
                        }
                    }
                }
            }
        }
    }
}

internal suspend fun Clipboard.copyPlainText(text: String) {
    setClipEntry(ClipEntry(ClipData.newPlainText("plain text", text)))
}

private suspend fun Clipboard.tryCopyPlainText(text: String): Boolean =
    runCatching { copyPlainText(text) }.onFailure {
        if (it is CancellationException) throw it
    }.isSuccess

/** Copy whole entries within the clipboard limit and report how many were included. */
internal suspend fun copyDiagnosticEntries(
    entries: List<String>,
    separator: String,
    clipboard: Clipboard,
    feedback: FeedbackController,
) {
    val text = StringBuilder()
    var kept = 0
    for (entry in entries) {
        val prefix = if (kept == 0) "" else separator
        if (text.length + prefix.length + entry.length > COPY_ALL_CHAR_CAP) break
        text.append(prefix).append(entry)
        kept++
    }
    if (kept == 0) {
        feedback.show("单条内容过长，未复制。")
        return
    }
    val skipped = entries.size - kept
    if (skipped > 0) text.append("\n…已截断 $skipped 条")
    val copied = clipboard.tryCopyPlainText(text.toString())
    feedback.show(when {
        !copied -> "内容过大，复制失败"
        skipped > 0 -> "已复制 $kept 条，截断 $skipped 条"
        else -> "已复制全部 $kept 条"
    })
}
