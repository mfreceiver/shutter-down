// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Surface
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.shutterdown.R
import cn.vectory.shutterdown.core.CommitPhase
import cn.vectory.shutterdown.core.ItemState
import cn.vectory.shutterdown.core.TransferProgress
import cn.vectory.shutterdown.core.UploadItem
import cn.vectory.shutterdown.core.UploadItemStatus
import cn.vectory.shutterdown.core.UploadSection
import cn.vectory.shutterdown.core.classifyUploadFailure
import cn.vectory.shutterdown.core.presentItem
import cn.vectory.shutterdown.core.uploadFailureText
import cn.vectory.shutterdown.core.summarizeJob
import cn.vectory.shutterdown.core.uploadSections
import kotlinx.coroutines.launch

/** S10 UploadJob detail: per-item state chips, failure-code copy (no retry button since v0.1.6); S11/S12 conflict & reconcile entry points. */
@Composable
fun UploadJobScreen(
    vm: UploadViewModel,
    jobId: String,
    onBack: () -> Unit,
    onOpenConflict: (itemId: String) -> Unit,
    onOpenReconcile: (itemId: String) -> Unit,
) {
    val detail = vm.collectJobDetail(jobId)
    val progress by vm.progress.collectAsStateWithLifecycle()
    val uploadUi by vm.ui.collectAsStateWithLifecycle()
    val run by vm.runState.collectAsStateWithLifecycle()
    val jobRun = run?.takeIf { it.activeJobId == jobId }
    val inFlight = jobRun?.activeItemIds.orEmpty()
    val stopping = jobRun?.let { it.stopping || it.stoppingJob } == true
    val clipboard = LocalClipboard.current
    val copyScope = rememberCoroutineScope()

    val job = (detail as? UploadJobDetailState.Loaded)?.detail
    if (job == null) {
        Column(Modifier.fillMaxSize().padding(Dimens.PageHorizontal), verticalArrangement = Arrangement.spacedBy(Dimens.s8)) {
            detail.detailOrShowStatus()
            TextButton(onClick = onBack) { Text("返回") }
        }
        return
    }
    val counts = remember(job) { summarizeJob(job.items) }
    val verification = counts.verification
    val sharedDestination = remember(job) { job.sharedDestinationLine() }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = Dimens.PageHorizontal, vertical = Dimens.l16), verticalArrangement = Arrangement.spacedBy(Dimens.m12)) {
        item {
            // 摘要卡 = 结构玻璃（2026-11-28 玻璃覆盖面扩展，与导入会话 SummaryCard 同材质）：采样根壁纸的模糊色相；
            // 下方逐项列表/证据保持实面（长篇内容不进玻璃）。
            GlassCard {
                Column(Modifier.padding(Dimens.l16), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    // 页内重复标题已删后，目标名是页首主标题：显式 bodyLarge+SemiBold（比下方「远端已核实」titleSmall 高一级，保持层级）。
                    Text(job.targetLabel, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyLarge)
                    sharedDestination?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    if (job.targetChangedSince) {
                        Notice("目标配置已变更", "任务使用创建时的服务器地址；配置变更后任务会失败。")
                    }
                    Text(
                        stringResource(R.string.upload_remote_verified_count, verification.verified, counts.total),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    if (verification.localCopiesForManualHandling > 0) {
                        Text(
                            stringResource(R.string.upload_manual_handling_count, verification.localCopiesForManualHandling),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (counts.needsYou > 0) Text(
                        stringResource(R.string.upload_needs_attention_count, counts.needsYou),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (counts.running > 0) Text(
                        // 2026-11-05 状态口径：TRANSFERRING 遗留（无活跃运行）= 已中断，不冒认进行中。
                        when {
                            inFlight.isNotEmpty() -> stringResource(R.string.upload_processing_count, inFlight.size)
                            counts.transferring > 0 && jobRun == null ->
                                stringResource(R.string.upload_interrupted_count, counts.transferring)
                            else -> stringResource(R.string.upload_pending_count, counts.running)
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (counts.failed > 0) Text(
                        stringResource(R.string.upload_failed_count, counts.failed),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    // 2026-11-04：上传失败不需要用户再点「知道了」确认——error/message 横幅改为
                    // 非阻塞：点击横幅本体即关闭（同一 clearError/clearMessage），无确认按钮；语义不变。
                    // 统一 Notice 的"整块点击即关"变体（onDismiss 且无 dismissLabel）；交互保持不变。
                    uploadUi.error?.let { Notice("任务操作失败", it, tone = NoticeTone.Error, onDismiss = vm::clearError) }
                    uploadUi.message?.let { Notice("提示", it, onDismiss = vm::clearMessage) }
                    if (stopping) Text(stringResource(R.string.upload_finishing_current), style = MaterialTheme.typography.bodySmall)
                    if (jobRun != null) {
                        OutlinedButton(
                            onClick = { vm.stopJob(jobRun.token, jobId) },
                            enabled = !stopping,
                        ) { Text("停止本批上传") }
                    }
                }
            }
        }
        uploadSections(job.items).forEach { (section, items) ->
            item(key = "header-${section.name}") {
                SettingsSectionTitle(sectionTitle(section), modifier = Modifier.motionItem(this))
            }
            items(items, key = { it.id }) { item ->
                UploadItemRow(
                    modifier = Modifier.motionItem(this),
                    item = item,
                    destination = if (sharedDestination == null) job.destinationLine(item) else null,
                    transfer = progress[item.id],
                    uploading = item.id in inFlight || progress[item.id] != null,
                    drifted = job.targetChangedSince,
                    onOpenConflict = { onOpenConflict(item.id) },
                    onOpenReconcile = { onOpenReconcile(item.id) },
                    onAbandonDrifted = { vm.abandonDriftedRenameIssued(item.id) },
                )
            }
        }
        val orphanLines = job.remoteOrphanLines()
        if (orphanLines.isNotEmpty()) {
            item(key = "orphans") {
                Column(modifier = Modifier.motionItem(this), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SettingsSectionTitle("远端临时文件")
                    Text("需手动清理。", style = MaterialTheme.typography.bodySmall)
                    orphanLines.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                    TextButton(onClick = {
                        copyScope.launch { clipboard.copyPlainText(orphanLines.joinToString("\n")) }
                    }) { Text("复制残留位置") }
                }
            }
        }
    }

}

@Composable
private fun UploadItemRow(
    modifier: Modifier = Modifier,
    item: UploadItem,
    destination: String?,
    transfer: TransferProgress?,
    uploading: Boolean,
    drifted: Boolean,
    onOpenConflict: () -> Unit,
    onOpenReconcile: () -> Unit,
    onAbandonDrifted: () -> Unit,
) {
    val status = presentItem(item, uploading = uploading, verifying = transfer?.verifying == true)
    val failure = if (status == UploadItemStatus.FAILED) uploadFailureText(classifyUploadFailure(item)) else null
    // 2026-11-03 出口：FAILED+RENAME_ISSUED 且配置已漂移 = 恢复路径全部被冻结，
    // 只有显式人工决议（本地放弃）能结案；入口必须可达且带确认说明（人工核对入口）。
    // 2026-11-03：历史 SKIPPED+RENAME_ISSUED 死行（漂移 abandonReconcile 旧实现只改
    // state 不复位 phase 造出的形状）同由此出口收尾。
    // 2026-11-03：SKIPPED+RENAME_ISSUED **不要求漂移**——该形状没有恢复消费者
    // （retry 只收 FAILED、unsend 把 SKIPPED 当已结集过滤），未漂移的历史行同样永久挡住照片
    // 删除；FAILED+RENAME_ISSUED 未漂移时可由「上传」入口自动恢复（2026-11-04：runJobIds 经
    // queue.retry → 引擎 recoverAfterRenameIssued 安全恢复，证明不了归属转待核对），不显示本出口。
    val abandonAvailable = item.phase == CommitPhase.RENAME_ISSUED &&
        (item.state == ItemState.SKIPPED || (drifted && item.state == ItemState.FAILED))
    val abandonDriftedCase = drifted && item.state == ItemState.FAILED
    var confirmAbandon by remember { mutableStateOf(false) }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(Modifier.padding(Dimens.l16), verticalArrangement = Arrangement.spacedBy(Dimens.s8)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(item.finalOutputName, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                StatusLabel(failure?.title ?: stringResource(itemStatusLabel(status)), error = failure != null)
            }
            destination?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            // 字节进度可用时显示确定性条，否则只显示当前阶段。
            if (item.state == ItemState.TRANSFERRING) {
                val fraction = transfer?.fraction
                if (fraction != null) {
                    // 进度平滑：字节进度是离散上报，tween(300, Linear) 把阶梯抹成匀速推进（仅视觉，不改数据）。
                    val smooth by animateFloatAsState(
                        targetValue = fraction.coerceIn(0.0, 1.0).toFloat(),
                        animationSpec = Motion.progress(), // 2026-11-08：魔数 300 收口到 Motion.Progress（Linear）
                        label = "uploadFraction",
                    )
                    LinearProgressIndicator(progress = { smooth }, modifier = Modifier.fillMaxWidth())
                } else LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            if (item.crcRenamed && item.finalOutputName != item.plannedName) {
                Text(stringResource(R.string.upload_planned_name, item.plannedName), style = MaterialTheme.typography.bodySmall)
            }
            val description = when {
                failure != null -> {
                    val preserved = failure.preserved.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
                    "${failure.title}：${failure.body}$preserved"
                }
                status == UploadItemStatus.VERIFIED_TIME_UNKNOWN -> stringResource(R.string.upload_time_unknown_detail)
                status == UploadItemStatus.CONFLICT -> stringResource(R.string.upload_conflict_detail)
                item.state == ItemState.TRANSFERRING && item.phase == CommitPhase.RENAME_ISSUED ->
                    stringResource(R.string.upload_committing)
                else -> null
            }
            // 失败项只展示原因；归属不明走核对页「重新检查」。
            description?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            // 2026-11-04：FAILED 行追加展示 note（SMB NTSTATUS → typed exception message → note 的链路终点）。
            // UNKNOWN 分类时 note 是唯一线索，必须显示；其余分类的 note 提供服务器侧具体原因。
            if (item.state == ItemState.FAILED && !item.note.isNullOrBlank()) {
                Text(item.note!!, style = MaterialTheme.typography.bodySmall)
            }
            when (item.state) {
                ItemState.CONFLICT_WAITING ->
                    FilledTonalButton(onClick = onOpenConflict) { Text("处理冲突") }
                ItemState.RECONCILIATION_REQUIRED ->
                    FilledTonalButton(onClick = onOpenReconcile) { Text("核对上传结果") }
                else -> Unit
            }
            // 可感知性：本地安全放弃后远端可能残留 part（或已改名的最终文件），note 必须可见，
            // 不做静默丢弃。SKIPPED 行这里补展示。
            if (item.state == ItemState.SKIPPED && item.note != null) {
                Text(item.note!!, style = MaterialTheme.typography.bodySmall)
            }
            if (abandonAvailable) {
                if (confirmAbandon) {
                    AlertDialog(
                        onDismissRequest = { confirmAbandon = false },
                        properties = DialogProperties(securePolicy = LocalSecureWindowPolicy.current),
                        title = { Text("放弃未决提交？") },
                        text = {
                            Text(
                                // 未漂移的历史 SKIPPED+RENAME_ISSUED 行不能误称"配置已变更"——
                                // 文案按成因区分（drifted FAILED 才说配置冻结）。
                                if (abandonDriftedCase) {
                                    "服务器配置已变更，该照片的提交恢复不再可用。放弃将本地删除暂存并释放引用；" +
                                        "远端可能已存在最终文件（${item.finalOutputName}），需你人工核对。此操作不会连接服务器。"
                                } else {
                                    "该照片处于未完成的提交恢复状态且没有可用恢复路径。放弃将本地删除暂存并释放引用；" +
                                        "远端可能已存在最终文件（${item.finalOutputName}），需你人工核对。此操作不会连接服务器。"
                                }
                            )
                        },
                        confirmButton = {
                            // 危险操作：error 色文字按钮。
                            TextButton(onClick = { confirmAbandon = false; onAbandonDrifted() }) {
                                Text("确认放弃", color = MaterialTheme.colorScheme.error)
                            }
                        },
                        dismissButton = { TextButton(onClick = { confirmAbandon = false }) { Text("取消") } },
                    )
                }
                TextButton(onClick = { confirmAbandon = true }) {
                    Text(if (abandonDriftedCase) "放弃未决提交（配置已变更）" else "放弃未决提交")
                }
            }
        }
    }
}

private fun itemStatusLabel(status: UploadItemStatus): Int = when (status) {
    UploadItemStatus.QUEUED -> R.string.upload_queued
    UploadItemStatus.PREPARED -> R.string.upload_prepared
    UploadItemStatus.TRANSFERRING -> R.string.upload_transferring
    UploadItemStatus.VERIFYING -> R.string.upload_verifying
    UploadItemStatus.INTERRUPTED -> R.string.upload_interrupted
    UploadItemStatus.VERIFIED, UploadItemStatus.VERIFIED_TIME_UNKNOWN -> R.string.upload_verified
    UploadItemStatus.CONFLICT -> R.string.upload_conflict
    UploadItemStatus.RECONCILE -> R.string.upload_reconcile
    UploadItemStatus.FAILED -> R.string.upload_failed
    UploadItemStatus.SKIPPED -> R.string.upload_skipped
}

@Composable
private fun sectionTitle(section: UploadSection): String = when (section) {
    UploadSection.NEEDS_YOU -> "待你处理"
    UploadSection.RUNNING -> "进行中"
    UploadSection.FAILED -> stringResource(R.string.upload_failed)
    UploadSection.DONE -> stringResource(R.string.upload_verified)
    UploadSection.SKIPPED -> stringResource(R.string.upload_skipped)
}
