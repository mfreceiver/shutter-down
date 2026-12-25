// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.shutterdown.core.ConflictPresentation
import cn.vectory.shutterdown.core.ItemState

/**
 * S12 reconciliation screen: shows why identical content does NOT prove ownership (invariant 4),
 * the evidence (hash / length / planned name / part file id), and offers only Recheck or Skip.
 * There is deliberately NO claim-ownership action (user-ruled).
 */
@Composable
fun ReconcileScreen(
    vm: UploadViewModel,
    jobId: String,
    itemId: String,
    onBack: () -> Unit,
) {
    val detailState = vm.collectJobDetail(jobId)
    val detail = detailState.detailOrShowStatus()
    val ui by vm.ui.collectAsStateWithLifecycle()
    // 任务已被清理（最后一项结算后空任务被扫掉）：不能停在无返回键的裸“任务已不存在”页。
    LaunchedEffect(detailState) { if (detailState is UploadJobDetailState.Missing) onBack() }
    val job = detail ?: return
    val item = job.items.firstOrNull { it.id == itemId }
    var action by rememberSaveable(itemId) { mutableStateOf<String?>(null) }
    LaunchedEffect(item?.state) {
        if (item == null || (item.state != ItemState.RECONCILIATION_REQUIRED && action != "recheck")) onBack()
    }
    if (item == null) {
        LoadingState("正在更新…", Modifier.fillMaxSize().padding(Dimens.xl24))
        return
    }
    val needsReconcile = item.state == ItemState.RECONCILIATION_REQUIRED

    fun performAction(recheck: Boolean) {
        vm.clearError()
        vm.clearMessage()
        action = if (recheck) "recheck" else "skip"
        if (recheck) vm.recheck(item.id) else vm.abandonReconcile(item.id)
    }

    val evidence = remember(item) { ConflictPresentation.reconcileEvidence(item) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Dimens.PageHorizontal),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (action != null && ui.busy) {
            LoadingState(if (action == "recheck") "正在检查归属…" else "正在跳过…")
        }
        if (action != null && !ui.busy) ui.error?.let {
            Notice(if (action == "recheck") "检查失败" else "跳过失败", "$it。可重试或稍后处理。", tone = NoticeTone.Error)
        }
        if (action == "recheck" && !ui.busy && ui.message != null) {
            val result = when (item.state) {
                ItemState.RECONCILIATION_REQUIRED -> "现有证据仍不足以确认远端文件归属。可重新检查、跳过或稍后处理。"
                ItemState.COMMITTED_TIME_UNKNOWN -> "已确认归属。上传成功时间未知，应用会保留本机副本。"
                ItemState.SUCCEEDED -> "已确认归属。可返回任务详情查看上传结果。"
                else -> "检查已结束。请返回任务详情查看当前状态与可执行操作。"
            }
            Notice("检查结果", result)
        }
        if (needsReconcile) Text(ConflictPresentation.reconcileExplanation(item.finalOutputName), style = AppTypography.body)
        Text(job.destinationLine(item), style = AppTypography.supporting)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Column(Modifier.padding(Dimens.l16)) {
                DiagnosticsSection(listOf(
                    "计划名：${evidence.plannedName}",
                    "当前上传名：${evidence.finalName}",
                    "本地 SHA-256 前 8 位：${evidence.sha256Prefix ?: "（暂无 staged 指纹）"} · 长度：${evidence.lengthBytes ?: "?"} 字节",
                    "我方临时文件 ID：${evidence.partFileId ?: "未知（创建结果丢失，不删除任何远端文件）"}",
                ) + listOfNotNull(evidence.note?.let { "引擎备注：$it" }))
            }
        }
        if (needsReconcile) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { performAction(recheck = true) }, enabled = !ui.busy) { Text("重新检查") }
                OutlinedButton(onClick = { performAction(recheck = false) }, enabled = !ui.busy) { Text("跳过") }
            }
        }
        TextButton(onClick = onBack) { Text(if (needsReconcile) "稍后" else "返回任务详情") }
    }
}
