// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Surface
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import coil3.compose.AsyncImage
import cn.vectory.shutterdown.R
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import cn.vectory.shutterdown.core.ConflictDecision
import cn.vectory.shutterdown.core.ConflictPresentation
import cn.vectory.shutterdown.core.ItemState
import cn.vectory.shutterdown.core.REQUIRED_CAPABILITIES
import cn.vectory.shutterdown.core.RemoteCapability
import cn.vectory.shutterdown.core.RemoteIdentity
import cn.vectory.shutterdown.core.RemotePreviewState
import cn.vectory.shutterdown.core.UploadJobDetail

/** 冲突推进（2026-11-05）：决议当前项后跳到“决议前顺序里位于其后、且当前仍处于冲突”的下一项；
 *  没有了才退回任务页。纯函数，JVM 可测。 */
internal fun nextConflictId(previousOrder: List<String>, resolvedId: String, remaining: List<String>): String? =
    previousOrder.dropWhile { it != resolvedId }.drop(1).firstOrNull { it in remaining }

/**
 * S11 conflict screen: four choices per item — CRC rename (the only rename path, invariant 3),
 * guarded replace (always per-item, confirmed against the snapshot the user actually saw),
 * skip, later. Batch entry points are rename-all / skip-all only (user-ruled; replace is never batched).
 */
@Composable
fun ConflictScreen(
    vm: UploadViewModel,
    jobId: String,
    itemId: String,
    onBack: () -> Unit,
    onOpenItem: (String) -> Unit,
    // 导航层把 photoId 映射到应用私有原图；没有文件时显示占位。
    localThumb: ((String) -> File?)? = null,
) {
    val detailState = vm.collectJobDetail(jobId)
    val detail = detailState.detailOrShowStatus()
    val ui by vm.ui.collectAsStateWithLifecycle()
    // 任务已被清理（最后一项结算后空任务被扫掉）：不能停在无返回键的裸“任务已不存在”页。
    LaunchedEffect(detailState) { if (detailState is UploadJobDetailState.Missing) onBack() }
    val job: UploadJobDetail = detail ?: return
    val conflicts = job.items.filter { it.state == ItemState.CONFLICT_WAITING }
    val item = job.items.firstOrNull { it.id == itemId }
    // 2026-11-05 冲突自动推进：决议当前项后不退回任务页，而是跳到“决议前顺序中位于其后、
    // 当前仍在冲突”的下一项；没有了才 onBack。orderSnapshot 在项仍处于 CONFLICT_WAITING 时
    // 跟随最新 conflicts 列表，决议后（state 离开 WAITING 的那次重组）不再覆盖，保留决议前顺序。
    var orderSnapshot by remember { mutableStateOf(conflicts.map { it.id }) }
    LaunchedEffect(conflicts) {
        if (item != null && item.state == ItemState.CONFLICT_WAITING) orderSnapshot = conflicts.map { it.id }
    }
    LaunchedEffect(item?.state) {
        if (item == null || item.state != ItemState.CONFLICT_WAITING) {
            val next = item?.let { nextConflictId(orderSnapshot, it.id, conflicts.map { c -> c.id }) }
            if (next != null) onOpenItem(next) else onBack()
        }
    }
    if (item == null) {
        LoadingState("正在更新…", Modifier.fillMaxSize().padding(Dimens.xl24))
        return
    }

    var confirmReplace by remember { mutableStateOf(false) }
    fun submitDecision(submit: () -> Unit) {
        vm.clearDecisionFeedback()
        submit()
    }
    val feedback = ui.decisionFeedback?.takeIf { it.appliesTo(itemId, job.items) }
    // 2026-11-05：decide 同步传整张会让按钮长时间无响应——执行期间禁用按钮并显示进度。
    val busy = ui.busy
    // Replace is pre-disabled only for targets without GUARDED_REPLACE (targets with no READ_BACK, e.g.
    // a missing-server stub). Real SMB and the Fake debug target both sell it. item.replaceUnsupported
    // additionally covers a failed attempt.
    val replaceSupported = job.replaceSupported && !item.replaceUnsupported
    val capabilities = remember(replaceSupported) {
        if (replaceSupported) REQUIRED_CAPABILITIES + RemoteCapability.GUARDED_REPLACE else REQUIRED_CAPABILITIES
    }
    val options = ConflictPresentation.conflictOptions(item, capabilities)
    val crcCandidate = ConflictPresentation.crcRenameCandidate(item)
    val plan = remember(conflicts) { ConflictPresentation.batchPlan(conflicts) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = Dimens.PageHorizontal, vertical = Dimens.l16),
    ) {
        // 快照变化横幅：显隐 Medium 档动效（fadeIn+expandVertically）。放在带间距的内层 Column 之外，
        // 隐藏时不残留一格 12dp 间距；记住最近一次是否显示以便退出动画期间内容不闪烁。
        AnimatedVisibility(
            visible = feedback?.snapshotChanged == true,
            enter = fadeIn(Motion.enter()) + expandVertically(Motion.enter()),
            exit = fadeOut(Motion.exit(Motion.Medium)) + shrinkVertically(Motion.exit(Motion.Medium)),
        ) {
            Notice(
                title = "NAS 上的文件在你查看后已变化，请重新确认",
                body = "替换未执行，请重新选择",
                modifier = Modifier.padding(bottom = Dimens.m12),
                tone = NoticeTone.Error,
                onDismiss = vm::clearDecisionFeedback,
                dismissLabel = "知道了",
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(Dimens.m12)) {
            feedback?.message?.let { Notice("无法执行", it, tone = NoticeTone.Error) }
            val identity = item.conflictSeen
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Dimens.s8)) {
                ConflictPreviewCard(stringResource(R.string.conflict_local_original), Modifier.weight(1f)) {
                    LocalPreview(localThumb?.invoke(item.photoId))
                }
                ConflictPreviewCard("远端同名文件", Modifier.weight(1f)) {
                    if (identity == null) {
                        Text("远端预览不可用", style = AppTypography.supporting)
                    } else {
                        key(item.id, identity, job.targetChangedSince) {
                            RemotePreview(vm, item.id, identity, job.targetChangedSince)
                        }
                    }
                }
            }
            Text("上传名：${item.finalOutputName}", style = AppTypography.supporting)
            crcCandidate?.let { Text("改名候选：$it", style = AppTypography.supporting) }
            DiagnosticsSection(buildList {
                add("计划名：${item.plannedName}")
                add("替换以文件 ID 快照为准。")
                identity?.let { add("远端文件 ID：${it.fileId} · 版本：${it.version}") }
            })
            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("正在处理冲突…", style = AppTypography.supporting)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    // Renames/skips are reversible or non-destructive: executed directly, no confirmation dialog.
                    onClick = { submitDecision { vm.decide(item.id, ConflictDecision.RenameWithCrc32) } },
                    enabled = options.rename.enabled && !busy,
                ) { Text("改名") }
                // 破坏性操作不用实心主按钮：Tonal 弱化（真正的执行在二次确认对话框里）。
                FilledTonalButton(onClick = { confirmReplace = true }, enabled = options.replace.enabled && !busy) { Text("替换") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { submitDecision { vm.decide(item.id, ConflictDecision.Skip) } }, enabled = !busy) { Text("跳过") }
                TextButton(onClick = onBack) { Text("稍后") }
            }
            options.rename.disabledReason?.let { Text(it, style = AppTypography.supporting, color = MaterialTheme.colorScheme.error) }
            options.replace.disabledReason?.let { Text(it, style = AppTypography.supporting, color = MaterialTheme.colorScheme.error) }
            if (conflicts.size > 1) {
                GlassCard {
                    Column(Modifier.padding(Dimens.l16), verticalArrangement = Arrangement.spacedBy(Dimens.s8)) {
                        Text("批量处理（${conflicts.size} 个冲突）", style = AppTypography.sectionTitle)
                        Text(plan.confirmText, style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { submitDecision { vm.decideAll(plan.renameIds, ConflictDecision.RenameWithCrc32) } }, enabled = plan.renameIds.isNotEmpty() && !busy) { Text("全部改名") }
                            OutlinedButton(onClick = { submitDecision { vm.decideAll(plan.skipIds, ConflictDecision.Skip) } }, enabled = plan.skipIds.isNotEmpty() && !busy) { Text("全部跳过") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val index = conflicts.indexOf(item)
                            TextButton(
                                onClick = { onOpenItem(conflicts[index - 1].id) },
                                enabled = index > 0,
                            ) { Text("上一张（${index + 1}/${conflicts.size}）") }
                            TextButton(
                                onClick = { onOpenItem(conflicts[index + 1].id) },
                                enabled = index < conflicts.lastIndex,
                            ) { Text("下一张") }
                        }
                    }
                }
            }
        }
    }

    if (confirmReplace) AlertDialog(
        onDismissRequest = { confirmReplace = false },
        properties = DialogProperties(securePolicy = LocalSecureWindowPolicy.current),
        title = { Text("替换远端文件？") },
        text = {
            // 2026-11-05：用决议时守卫的同一份 identity 快照补远端 size/修改时间（Fake 目标没有时降级为原文案）。
            val identity = item.conflictSeen
            val confirmation = ConflictPresentation.replaceConfirmText(
                item.finalOutputName,
                sizeBytes = identity?.sizeBytes,
                lastWriteText = identity?.lastWriteEpochMs?.let { conflictTimeFormatter.format(Instant.ofEpochMilli(it)) },
            )
            val hasFileDetails = identity?.sizeBytes != null || identity?.lastWriteEpochMs != null
            Text(if (hasFileDetails) "$confirmation\n\n远端文件详情记录于发现冲突时。" else confirmation)
        },
        confirmButton = {
            TextButton(onClick = {
                confirmReplace = false
                item.conflictSeen?.let { identity -> submitDecision { vm.decide(item.id, ConflictDecision.Replace(identity)) } }
            }) { Text("替换") }
        },
        dismissButton = { TextButton(onClick = { confirmReplace = false }) { Text("返回") } },
    )
}

private const val CONFLICT_PREVIEW_MAX_EDGE = 1024

@Composable
private fun ConflictPreviewCard(title: String, modifier: Modifier, content: @Composable () -> Unit) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(Modifier.padding(Dimens.s8), verticalArrangement = Arrangement.spacedBy(Dimens.s8)) {
            Text(title, style = AppTypography.cardTitle, minLines = 2)
            Box(
                Modifier.fillMaxWidth().height(160.dp).clip(MaterialTheme.shapes.small),
                contentAlignment = Alignment.Center,
            ) { content() }
        }
    }
}

/** Collect the identity-bound preview while this card is visible. */
@Composable
private fun RemotePreview(vm: UploadViewModel, itemId: String, identity: RemoteIdentity, drifted: Boolean) {
    val preview = remember(vm, itemId, identity) {
        vm.queue.remotePreview(itemId, identity).map { state ->
            when (state) {
                RemotePreviewState.Loading -> ConflictPreview.Loading
                RemotePreviewState.NotAvailable -> ConflictPreview.Unavailable
                is RemotePreviewState.Available -> withContext(Dispatchers.Default) {
                    // Retain only the sampled bitmap in UI state, releasing the encoded response.
                    ConflictPreview.Decoded(decodeSampled(state.bytes))
                }
            }
        }
    }
    val state by preview.collectAsStateWithLifecycle(initialValue = ConflictPreview.Loading)
    Crossfade(targetState = state, animationSpec = Motion.short(), label = "remotePreview") { current ->
        when (current) {
            ConflictPreview.Loading -> LoadingState("远端预览加载中…", textStyle = AppTypography.supporting)
            is ConflictPreview.Decoded -> {
                val bitmap = current.bitmap
                if (bitmap == null) {
                    Text("远端预览解码失败", style = AppTypography.supporting)
                } else {
                    Image(bitmap.asImageBitmap(), "远端同名文件预览", Modifier.fillMaxSize())
                }
            }
            ConflictPreview.Unavailable -> Text(
                if (drifted) "服务器配置已变更，远端预览不可用；请重新发起上传后再查看"
                else "远端预览不可用",
                style = AppTypography.supporting,
            )
        }
    }
}

private sealed interface ConflictPreview {
    data object Loading : ConflictPreview
    data object Unavailable : ConflictPreview
    data class Decoded(val bitmap: Bitmap?) : ConflictPreview
}

/** BitmapFactory rounds sampling to powers of two. Round up so the decoded edge stays within the limit. */
internal fun conflictPreviewSampleSize(longerEdge: Int): Int {
    var sample = 1
    while (longerEdge.toLong() > sample.toLong() * CONFLICT_PREVIEW_MAX_EDGE) sample *= 2
    return sample
}

private fun decodeSampled(bytes: ByteArray): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val opts = BitmapFactory.Options().apply {
        inSampleSize = conflictPreviewSampleSize(maxOf(bounds.outWidth, bounds.outHeight))
    }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
}

private val conflictTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())

@Composable
private fun LocalPreview(file: File?) {
    val unavailable = stringResource(R.string.conflict_local_unavailable)
    if (file == null) {
        Text(unavailable, style = AppTypography.supporting)
        return
    }
    val context = LocalContext.current
    val request = remember(context, file.path, file.lastModified()) {
        Thumbnails.thumbnailRequest(context, file, CONFLICT_PREVIEW_MAX_EDGE)
    }
    var failed by remember(request) { mutableStateOf(false) }
    AsyncImage(
        model = request,
        imageLoader = remember(context) { Thumbnails.imageLoader(context) },
        contentDescription = stringResource(R.string.conflict_local_original),
        modifier = Modifier.fillMaxSize(),
        onError = { failed = true },
        onSuccess = { failed = false },
    )
    if (failed) Text(unavailable, style = AppTypography.supporting)
}
