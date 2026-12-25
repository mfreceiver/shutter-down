// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.vectory.shutterdown.R
import cn.vectory.shutterdown.core.UploadJobSummary

internal fun LazyListScope.taskGroupSection(
    groups: List<TasksTargetGroup>,
    jobsByGroup: Map<String, List<UploadJobSummary>>,
    jobsById: Map<String, UploadJobSummary>,
    runState: State<UploadRunHost.UploadRunState?>,
    expandedGroupKeys: Set<String>,
    uploadEnabled: Boolean,
    onToggleGroup: (String, Boolean) -> Unit,
    onUpload: (List<String>) -> Unit,
    onStop: (Any) -> Unit,
    onOpenJob: (String) -> Unit,
) {
    // 目标组头汇总目标进度，各批次独立进入惰性列表并展示自己的进度。
    val duplicateNames = groups.groupingBy { it.targetName to it.label }.eachCount()
    val run = runState.value
    groups.forEach { group ->
        val groupStop = stopRunInGroup(run, group.key)
        val members = jobsByGroup[group.key].orEmpty()
        val runView = groupProgressForRun(group, members, run)
        val expanded = group.pathsDiffer || group.key in expandedGroupKeys
        val batchJobs = group.cardJobIds.mapNotNull(jobsById::get).filter {
            group.showBatch(it, expanded, activeBatchItemCount(run, it.jobId))
        }
        item(key = "group-${group.key}") {
            TaskGroupCard(
                group = group,
                runView = runView,
                groupStop = groupStop,
                expanded = expanded,
                showPath = expanded || group.legacy || group.targetName.isBlank() ||
                    duplicateNames.getValue(group.targetName to group.label) > 1,
                uploadEnabled = uploadEnabled && group.isUploadable(),
                onToggle = { onToggleGroup(group.key, expanded) },
                onUpload = { onUpload(group.jobIds) },
                onStop = onStop,
                modifier = Modifier.fillMaxWidth().motionItem(this),
            )
        }
        if (batchJobs.isNotEmpty()) {
            items(batchJobs, key = { "batch-${group.key.length}:${group.key}:${it.jobId}" }) { job ->
                TaskBatchRow(
                    group = group,
                    job = job,
                    inFlight = activeBatchItemCount(runState.value, job.jobId),
                    onOpenJob = { onOpenJob(job.jobId) },
                    modifier = Modifier.motionItem(this),
                )
            }
        }
    }
}

@Composable
private fun TaskGroupCard(
    group: TasksTargetGroup,
    runView: GroupRunView?,
    groupStop: UploadRunHost.UploadRunState?,
    expanded: Boolean,
    showPath: Boolean,
    uploadEnabled: Boolean,
    onToggle: () -> Unit,
    onUpload: () -> Unit,
    onStop: (Any) -> Unit,
    modifier: Modifier,
) {
    val expandLabel = stringResource(if (expanded) R.string.task_batches_collapse else R.string.task_batches_expand)
    GlassCard(modifier = modifier) {
        Row(
            Modifier.padding(horizontal = Dimens.l16, vertical = Dimens.m12),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val expandModifier = if (group.pathsDiffer) Modifier else Modifier.clickable(
                onClickLabel = expandLabel,
                role = Role.Button,
                onClick = onToggle,
            )
            Row(Modifier.weight(1f).then(expandModifier).heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (!group.pathsDiffer) Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = expandLabel,
                    modifier = Modifier.rotate(if (expanded) 90f else 0f),
                )
                Column(
                    Modifier.weight(1f).padding(end = Dimens.s8),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        group.headline,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = AppTypography.sectionTitle, fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    if (showPath && !group.pathsDiffer && group.pathLine.isNotBlank()) {
                        Text(
                            group.pathLine,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                            style = AppTypography.supporting, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        if (groupStop?.let { it.stopping || it.stoppingJob } == true) {
                            stringResource(R.string.upload_finishing_current)
                        } else if (runView != null) groupSubtitle(group, runView)
                        else listOfNotNull(
                            "待上传 ${group.pendingCount} 张".takeIf { group.pendingCount > 0 },
                            "待处理 ${group.attentionCount} 张".takeIf { group.attentionCount > 0 },
                            "多个路径".takeIf { group.pathsDiffer },
                        ).joinToString(" · ").ifBlank { "查看待处理批次" },
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = AppTypography.body, fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            if (groupStop != null) {
                StopRunButton(groupStop, onStop = onStop)
            } else {
                val uploadDescription = stringResource(R.string.task_upload_to, group.title)
                Button(
                    onClick = onUpload,
                    enabled = uploadEnabled,
                    modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = uploadDescription },
                ) { Text(stringResource(R.string.task_upload_target), maxLines = 1) }
            }
        }
    }
}

@Composable
internal fun StopRunButton(run: UploadRunHost.UploadRunState, onStop: (Any) -> Unit) {
    TextButton(onClick = { onStop(run.token) }, enabled = !run.stopping) {
        Text(if (run.stopping) "正在停止" else "停止本次上传", maxLines = 1)
    }
}

@Composable
private fun TaskBatchRow(
    group: TasksTargetGroup,
    job: UploadJobSummary,
    inFlight: Int,
    onOpenJob: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val openLabel = stringResource(R.string.task_view_details)
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clickable(onClickLabel = openLabel, role = Role.Button, onClick = onOpenJob)
                .padding(horizontal = Dimens.m12, vertical = Dimens.s8),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimens.s8),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    jobCardTitle(job.counts, inFlight),
                    style = AppTypography.supporting, fontWeight = FontWeight.SemiBold,
                )
                Text(
                    jobCardSubtitle(job.counts, historyTime.format(job.createdAt), inFlight),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = AppTypography.caption,
                    color = if (job.counts.needsYou > 0) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                jobCardPathLine(group, job)?.let { path ->
                    Text(
                        stringResource(R.string.task_target_path, path), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = AppTypography.caption, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
        }
    }
}
