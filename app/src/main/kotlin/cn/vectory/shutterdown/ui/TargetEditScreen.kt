// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.shutterdown.R
import cn.vectory.shutterdown.core.RetestRules
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.ServerConfigRules
import cn.vectory.shutterdown.core.Target
import cn.vectory.shutterdown.core.TargetPaths
import cn.vectory.shutterdown.core.displayLabel

/** 目标表单支持完整路径和服务器基础路径下的相对目录。 */
@Composable
fun TargetEditScreen(
    vm: SettingsViewModel,
    servers: List<Server>?,
    targets: List<Target>?,
    targetId: String?,
    preselectedServerId: String?,
    addedServerId: String?,
    onAddedServerSelected: () -> Unit,
    onAddServer: () -> Unit,
    onBack: () -> Unit,
) {
    val existing = targets?.firstOrNull { it.id == targetId }
    if (targetId != null && existing == null) {
        EditRecordUnavailable(loading = targets == null, record = "目标", onBack = onBack)
        return
    }
    if (servers == null) {
        LoadingState("正在加载服务器…", Modifier.padding(Dimens.PageHorizontal))
        return
    }
    val draftId = rememberSaveable { targetId ?: "tgt-" + java.util.UUID.randomUUID() }
    val initialServerId = existing?.serverId ?: preselectedServerId.orEmpty()
    val existingHost = servers.firstOrNull { it.id == existing?.serverId }?.host.orEmpty()
    val savedPath = existing?.let {
        TargetPaths.displayAbsolute(existingHost, it.shareName, it.relativePath)
    }.orEmpty()
    val draft = TargetEditDraft(
        serverId = rememberSaveable { mutableStateOf(initialServerId) },
        baselineServerId = rememberSaveable { mutableStateOf(initialServerId) },
        modeOverride = rememberSaveable { mutableStateOf<TargetEditMode?>(null) },
        tailOverride = rememberSaveable { mutableStateOf<String?>(null) },
        pickedOutsideBase = rememberSaveable { mutableStateOf(false) },
        absolutePath = rememberSaveable { mutableStateOf(savedPath) },
        label = rememberSaveable { mutableStateOf(existing?.label.orEmpty()) },
    )
    LaunchedEffect(addedServerId) {
        if (addedServerId != null) {
            draft.selectServer(addedServerId)
            draft.baselineServerId = addedServerId
            vm.clearPathTest()
            onAddedServerSelected()
        }
    }
    TargetEditForm(vm, servers, existing, draftId, draft, savedPath, onAddServer, onBack)
}

private class TargetEditDraft(
    serverId: MutableState<String>,
    baselineServerId: MutableState<String>,
    modeOverride: MutableState<TargetEditMode?>,
    tailOverride: MutableState<String?>,
    pickedOutsideBase: MutableState<Boolean>,
    absolutePath: MutableState<String>,
    label: MutableState<String>,
) {
    var serverId by serverId
        private set
    var baselineServerId by baselineServerId
    var modeOverride by modeOverride
        private set
    var tailOverride by tailOverride
        private set
    var pickedOutsideBase by pickedOutsideBase
        private set
    var absolutePath by absolutePath
        private set
    var label by label

    fun selectServer(id: String) {
        serverId = id
        modeOverride = null
        tailOverride = null
        pickedOutsideBase = false
    }

    fun useBasePath() {
        modeOverride = TargetEditMode.Tail
        tailOverride = ""
        pickedOutsideBase = false
    }

    fun editPath(mode: TargetEditMode, input: String) {
        if (mode == TargetEditMode.Tail) {
            tailOverride = input
        } else {
            absolutePath = input
            // 手动改写完整路径后不再沿用上次浏览的越界提示；是否越界按当前输入重新判断。
            pickedOutsideBase = false
        }
    }

    fun applyPick(picked: TargetBrowsePick) {
        if (picked.plan.mode == TargetEditMode.Tail) {
            tailOverride = picked.plan.tail
        } else {
            absolutePath = picked.fullPath
            modeOverride = TargetEditMode.FullPath
        }
        pickedOutsideBase = picked.plan.outsideBase
    }
}

@Composable
private fun TargetEditForm(
    vm: SettingsViewModel,
    servers: List<Server>,
    existing: Target?,
    draftId: String,
    draft: TargetEditDraft,
    savedPath: String,
    onAddServer: () -> Unit,
    onBack: () -> Unit,
) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val chosenServer = servers.firstOrNull { it.id == draft.serverId }
    val editPlan = targetEditPlan(chosenServer, existing)
    val mode = if (chosenServer?.baseShare == null) TargetEditMode.FullPath else draft.modeOverride ?: editPlan.mode
    val tail = draft.tailOverride ?: editPlan.tail
    val outsideBase = chosenServer?.baseShare != null && mode == TargetEditMode.FullPath &&
        (editPlan.outsideBase || draft.pickedOutsideBase)
    EditFormBackHandler(
        dirty = draft.serverId != draft.baselineServerId || draft.absolutePath != savedPath ||
            draft.label != existing?.label.orEmpty() || draft.modeOverride != null || tail != editPlan.tail,
        onBack = onBack,
    )
    // Validation errors only surface after the user tries to submit — not on first frame.
    var attemptedSubmit by rememberSaveable { mutableStateOf(false) }
    // 浏览与路径测试、编辑页内删除。
    var showPicker by remember { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    var failureTitle by rememberSaveable { mutableIntStateOf(R.string.settings_operation_failed) }
    val pathTest by vm.pathTest.collectAsStateWithLifecycle()
    val browse = vm.browse.collectAsStateWithLifecycle()
    DisposableEffect(Unit) {
        onDispose {
            vm.clearPathTest()
            vm.closeBrowse()
        }
    }

    val tailError = if (mode == TargetEditMode.Tail) validateTargetTail(tail) else null
    val parsed = if (mode == TargetEditMode.Tail && chosenServer != null) {
        if (tailError == null) targetTailPath(chosenServer, tail) else TargetPaths.AbsoluteParse.Invalid(tailError)
    } else {
        TargetPaths.parseAbsolute(draft.absolutePath)
    }
    val resolvedPath = parsed as? TargetPaths.AbsoluteParse.Ok
    val validation = tailError ?: ServerConfigRules.validateTargetAbsoluteForm(
        draft.serverId,
        if (mode == TargetEditMode.Tail && resolvedPath != null) {
            TargetPaths.displayAbsolute("", resolvedPath.share, resolvedPath.relativePath)
        } else draft.absolutePath,
        draft.label,
    )

    EditFormLayout {
        SettingsSectionTitle("服务器")
        if (servers.isEmpty()) {
            Text("添加服务器后即可填写上传目标。", style = AppTypography.body)
            Button(onClick = onAddServer, enabled = !ui.busy) { Text("添加服务器") }
            return@EditFormLayout
        }
        TargetServerOptions(servers, draft.serverId, ui.busy) { serverId ->
            draft.selectServer(serverId)
            vm.clearPathTest()
        }
        if (chosenServer == null) Text("请选择服务器后保存。", style = AppTypography.supporting)
        if (ui.busy) Text("正在处理设置操作…", style = AppTypography.supporting)
        if (outsideBase) {
            TargetOutsideBaseNotice(draft.pickedOutsideBase, enabled = !ui.busy) {
                draft.useBasePath()
                vm.clearPathTest()
            }
        }
        TargetEditFields(
            label = draft.label, absolutePath = draft.absolutePath, mode = mode, tail = tail,
            server = chosenServer, parsed = parsed, tailError = tailError, attemptedSubmit = attemptedSubmit,
            browseEnabled = chosenServer != null && !ui.busy,
            onLabelChange = { draft.label = it },
            onPathChange = {
                draft.editPath(mode, it)
                vm.clearPathTest()
            },
            onBrowse = {
                if (chosenServer != null) {
                    val start = if (mode == TargetEditMode.Tail && resolvedPath == null) targetTailPath(chosenServer, "") else parsed
                    vm.openBrowse(chosenServer, start)
                    showPicker = true
                }
            },
        )
        val pathErrorShown = tailError != null ||
            (mode == TargetEditMode.FullPath && draft.absolutePath.isNotBlank() && parsed is TargetPaths.AbsoluteParse.Invalid)
        TargetEditFeedback(attemptedSubmit, pathErrorShown, validation, ui.error, pathTest, failureTitle)
        EditFormActions(
            saveEnabled = !ui.busy && chosenServer != null,
            testEnabled = !ui.busy && !pathTest.running && chosenServer != null && resolvedPath != null,
            testRunning = pathTest.running,
            testLabel = "测试路径",
            deleteEnabled = !ui.busy,
            deleteLabel = "删除目标",
            onSave = save@{
                attemptedSubmit = true
                if (validation != null || chosenServer == null || resolvedPath == null) return@save
                val base = existing ?: Target(id = draftId, serverId = draft.serverId, shareName = "", relativePath = "", label = "")
                // 保存成功经本次操作绑定的 onSaved 回调直接返回列表。
                failureTitle = R.string.settings_save_target_failed
                vm.saveTarget(base, draft.serverId, resolvedPath, draft.label, requireExisting = existing != null, onSaved = onBack)
            },
            // 路径存在性测试：路径或服务器改动会作废旧结果（clearPathTest）。
            onTest = { if (chosenServer != null && resolvedPath != null) vm.testTargetDraft(chosenServer, resolvedPath) },
            onDelete = if (existing == null) null else ({ confirmDelete = true }),
        )
        if (confirmDelete && existing != null) {
            TargetDeleteDialog(existing, onDismiss = { confirmDelete = false }) {
                confirmDelete = false
                failureTitle = R.string.settings_delete_target_failed
                vm.deleteTarget(existing, onDeleted = onBack)
            }
        }
        if (showPicker && chosenServer != null) {
            SettingsDirectoryPicker(vm, browse, chosenServer, onClose = { showPicker = false }) { directory ->
                draft.applyPick(vm.browsePick(chosenServer, mode, directory.share, directory.path))
                vm.clearPathTest()
            }
        }
    }
}

@Composable
private fun TargetDeleteDialog(target: Target, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    EditDeleteDialog(
        title = "删除目标？",
        text = "将删除「${target.label}」；引用它的未完成任务会自动撤回到图库（不可自动撤回的项会提示先处理）。",
        onDismiss = onDismiss,
        onConfirm = onConfirm,
    )
}

@Composable
private fun TargetServerOptions(
    servers: List<Server>,
    selectedServerId: String,
    busy: Boolean,
    onSelect: (String) -> Unit,
) {
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(Dimens.s8)) {
        servers.forEach { server ->
            val selected = selectedServerId == server.id
            GlassCard(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                selected = selected,
                enabled = !busy,
                onClick = { if (!selected) onSelect(server.id) },
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = Dimens.m12, vertical = Dimens.xs4),
                    horizontalArrangement = Arrangement.spacedBy(Dimens.m12),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = selected, onClick = null, enabled = !busy)
                    Column {
                        Text(server.displayLabel, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyLarge)
                        if (RetestRules.needsRetest(server.configVersion, server.connTestedVersion)) {
                            Text("服务器连接需要重测", style = AppTypography.supporting)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TargetOutsideBaseNotice(pickedOutsideBase: Boolean, enabled: Boolean, onUseBasePath: () -> Unit) {
    Notice(
        "此目标当前位于服务器基础路径之外",
        if (pickedOutsideBase) "已将选中的目录填入绝对路径。" else "保存时会使用表单中的绝对路径。",
    )
    TextButton(onClick = onUseBasePath, enabled = enabled) { Text("改用服务器基础路径") }
}

@Composable
private fun TargetEditFields(
    label: String,
    absolutePath: String,
    mode: TargetEditMode,
    tail: String,
    server: Server?,
    parsed: TargetPaths.AbsoluteParse,
    tailError: String?,
    attemptedSubmit: Boolean,
    browseEnabled: Boolean,
    onLabelChange: (String) -> Unit,
    onPathChange: (String) -> Unit,
    onBrowse: () -> Unit,
) {
    val resolvedPath = parsed as? TargetPaths.AbsoluteParse.Ok
    EditFormCard {
        OutlinedTextField(
            value = label,
            onValueChange = onLabelChange,
            label = { Text("目标昵称（必填）") },
            placeholder = { Text("例如：NAS 相册") },
            singleLine = true,
            shape = FormFieldShape,
            modifier = Modifier.fillMaxWidth(),
        )
        if (mode == TargetEditMode.Tail && server != null) {
            val base = TargetPaths.displaySharePath(requireNotNull(server.baseShare), server.basePath.orEmpty())
            Text("基础路径：$base", style = AppTypography.supporting)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.s8)) {
            val tailMode = mode == TargetEditMode.Tail
            OutlinedTextField(
                value = if (tailMode) tail else absolutePath,
                onValueChange = onPathChange,
                label = { Text(if (tailMode) "目标路径（基础路径之下）" else "绝对路径") },
                placeholder = { Text(if (tailMode) "Person/健身房" else TargetPaths.ABSOLUTE_PATH_EXAMPLE) },
                singleLine = true,
                shape = FormFieldShape,
                modifier = Modifier.weight(1f),
                isError = parsed is TargetPaths.AbsoluteParse.Invalid && (attemptedSubmit || tailError != null),
            )
            OutlinedIconButton(
                onClick = onBrowse,
                enabled = browseEnabled,
            ) { Icon(Icons.Filled.FolderOpen, contentDescription = "浏览目录") }
        }
        if (mode == TargetEditMode.Tail) {
            if (resolvedPath != null) {
                val fullPath = TargetPaths.displaySharePath(resolvedPath.share, resolvedPath.relativePath)
                Text("完整路径：$fullPath", style = AppTypography.supporting)
            } else if (tailError != null) {
                Text(tailError, style = AppTypography.supporting, color = MaterialTheme.colorScheme.error)
            }
        } else {
            Text(
                """支持 UNC（\\服务器\共享名\文件夹）或 /共享名/文件夹。""",
                style = AppTypography.supporting,
            )
            if (absolutePath.isNotBlank() && parsed is TargetPaths.AbsoluteParse.Invalid) {
                Text(parsed.message, style = AppTypography.supporting, color = MaterialTheme.colorScheme.error)
            }
            val pathHost = resolvedPath?.host
            if (pathHost != null && server != null && !pathHost.equals(server.host, ignoreCase = true)) {
                Text(
                    "路径里的服务器「$pathHost」与所选服务器「${server.displayLabel}」不同：保存后使用所选服务器的地址。",
                    style = AppTypography.supporting,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun TargetEditFeedback(
    attemptedSubmit: Boolean,
    pathErrorShown: Boolean,
    validation: String?,
    operationError: String?,
    pathTest: SettingsViewModel.PathTestState,
    failureTitle: Int,
) {
    if (attemptedSubmit && !pathErrorShown) validation?.let {
        Text(it, color = MaterialTheme.colorScheme.error, style = AppTypography.supporting) // 行内错误：bodySmall 不加粗（全应用一致）
    }
    operationError?.let { Notice(stringResource(failureTitle), it, tone = NoticeTone.Error) }
    pathTest.message?.let { text ->
        Notice(if (pathTest.passed == true) "路径测试通过" else "路径测试未通过", text)
    }
}
