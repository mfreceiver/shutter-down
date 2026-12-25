// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.shutterdown.R
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.ServerConfigRules
import cn.vectory.shutterdown.core.TargetPaths

/**
 * S14 ServerEdit: config-only form. Saving validates the address field (host or `host:port`, per the
 * 2026-11-02 user feedback) against the trusted-network rule (literal public IPv4/IPv6 blocked;
 * hostnames re-checked at test time). The nickname is required and is the only name shown in lists.
 * The password goes to Keystore via the repository and the in-memory field is cleared after save.
 * 连接测试 runs against the CURRENT form values (no save needed) — reachability + authentication only,
 * because a share/path does not exist yet at this stage.
 */
@Composable
fun ServerEditScreen(
    vm: SettingsViewModel,
    servers: List<Server>?,
    serverId: String?,
    onBack: () -> Unit,
    onSaved: (String) -> Unit,
) {
    val existing = servers?.firstOrNull { it.id == serverId }
    if (serverId != null && existing == null) {
        EditRecordUnavailable(loading = servers == null, record = "服务器", onBack = onBack)
        return
    }
    // 新建模式同样等配置加载完：首帧 servers==null 时若直接进表单，保存前的地址查重
    // 拿不到全量列表；加载完成后也不回填草稿。列表首帧到达很快，闪一下加载态优于带着不完整校验进入。
    if (servers == null) {
        LoadingState("正在加载服务器…", Modifier.padding(Dimens.PageHorizontal))
        return
    }
    ServerEditForm(vm, existing, serverId, onBack, onSaved)
}

@Composable
private fun ServerEditForm(
    vm: SettingsViewModel,
    existing: Server?,
    serverId: String?,
    onBack: () -> Unit,
    onSaved: (String) -> Unit,
) {
    val draftId = rememberSaveable { serverId ?: "srv-" + java.util.UUID.randomUUID() }
    val ui by vm.ui.collectAsStateWithLifecycle()
    val serverTest by vm.serverTest.collectAsStateWithLifecycle()
    // 离开编辑页即作废测试草稿（页面切换也递增草稿代数，晚到的旧测试结果不落地）。
    DisposableEffect(vm, draftId) {
        onDispose {
            vm.clearServerTest()
            vm.cancelBasePathChange(draftId)
            vm.closeBrowse()
        }
    }

    var displayName by rememberSaveable { mutableStateOf(existing?.displayName ?: "") }
    // 端口不再是单独一栏：默认端口省略，非默认端口写成 host:port（2026-11-02）。
    val savedAddress = existing?.let { ServerConfigRules.editableAddress(it.host, it.port) }.orEmpty()
    var address by rememberSaveable { mutableStateOf(savedAddress) }
    var username by rememberSaveable { mutableStateOf(existing?.username ?: "") }
    var password by remember { mutableStateOf("") }
    val savedBasePath = existing?.let { server ->
        server.baseShare?.let { TargetPaths.displayAbsolute("", it, server.basePath.orEmpty()) }
    }.orEmpty()
    var basePathInput by rememberSaveable { mutableStateOf(savedBasePath) }
    var showPicker by remember { mutableStateOf(false) }
    val browse = vm.browse.collectAsStateWithLifecycle()
    val basePathChange by vm.basePathChange.collectAsStateWithLifecycle()
    val pendingChange = basePathChange?.takeIf { it.serverId == draftId }
    val browseEnabled = existing != null && address == savedAddress && !ui.busy

    // Validation errors only surface after the user tries to submit — not on first frame.
    var attemptedSubmit by rememberSaveable { mutableStateOf(false) }
    // 删除移入编辑页，带确认。
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    var failureTitle by rememberSaveable { mutableIntStateOf(R.string.settings_operation_failed) }

    EditFormBackHandler(
        dirty = displayName != existing?.displayName.orEmpty() || address != savedAddress ||
            username != existing?.username.orEmpty() || password.isNotEmpty() || basePathInput != savedBasePath,
        onBack = { password = ""; onBack() },
    )
    val parsedBase = parseServerBaseDraft(basePathInput, address)
    val baseError = (parsedBase as? TargetPaths.AbsoluteParse.Invalid)?.message
    val validBase = parsedBase as? TargetPaths.AbsoluteParse.Ok
    val validation = baseError ?: ServerConfigRules.validateServerForm(
        displayName, address, username, validBase?.share, validBase?.relativePath,
    )

    fun submitServer(requestId: Long? = null, syncTargets: Boolean = false) {
        attemptedSubmit = true
        if (validation != null) return
        val server = existing ?: Server(id = draftId, displayName = "", host = "", username = "")
        failureTitle = R.string.settings_save_server_failed
        vm.saveServer(
            existing = server,
            displayName = displayName,
            address = address,
            username = username,
            password = password.takeIf { it.isNotEmpty() }?.toCharArray(),
            basePathInput = basePathInput,
            requireExisting = serverId != null,
            basePathRequestId = requestId,
            syncTargets = syncTargets,
            onSaved = { password = ""; onSaved(server.id) },
        )
    }

    EditFormLayout {
        ServerEditFields(
            displayName = displayName, address = address, username = username, password = password,
            hasSavedCredential = existing?.secretRef != null,
            onDisplayNameChange = { displayName = it },
            onAddressChange = { address = it; vm.clearServerTest() },
            onUsernameChange = { username = it; vm.clearServerTest() },
            onPasswordChange = { password = it; vm.clearServerTest() },
        ) {
            ServerBasePathField(
                input = basePathInput, error = baseError, isNewServer = existing == null,
                addressChanged = address != savedAddress, browseEnabled = browseEnabled,
                onInputChange = { basePathInput = it },
                onBrowse = {
                    existing?.let { vm.openBrowse(it, basePathInput) }
                    showPicker = true
                },
            )
        }
        ServerEditFeedback(attemptedSubmit, baseError, validation, serverTest, ui, failureTitle)
        EditFormActions(
            saveEnabled = !ui.busy && pendingChange == null,
            testEnabled = !ui.busy && !serverTest.running && address.isNotBlank() && username.isNotBlank(),
            testRunning = serverTest.running,
            testLabel = "测试连接",
            deleteEnabled = !ui.busy,
            deleteLabel = "删除服务器",
            onSave = { submitServer() },
            onTest = {
                // 显式输入的密码优先；留空时用该服务器已保存凭证（VM 内部决定）。
                val typed = if (password.isEmpty()) null else password.toCharArray()
                vm.testServerDraft(existing, address, username, typed)
                typed?.fill('\u0000')
            },
            onDelete = if (existing == null) null else ({ confirmDelete = true }),
        )
        if (confirmDelete && existing != null) {
            ServerDeleteDialog(existing, onDismiss = { confirmDelete = false }) {
                confirmDelete = false
                failureTitle = R.string.settings_delete_server_failed
                vm.deleteServer(existing, onDeleted = onBack)
            }
        }
        ServerBasePathDialogs(
            vm = vm, server = existing, draftId = draftId, pendingChange = pendingChange, busy = ui.busy,
            browse = browse, showPicker = showPicker,
            onDismissChange = { if (!ui.busy) vm.cancelBasePathChange(draftId) },
            onSubmit = ::submitServer,
            onClosePicker = { showPicker = false },
            onPickPath = { basePathInput = it },
        )
        ServerTestScopeNote()
    }
}

@Composable
private fun ServerEditFields(
    displayName: String,
    address: String,
    username: String,
    password: String,
    hasSavedCredential: Boolean,
    onDisplayNameChange: (String) -> Unit,
    onAddressChange: (String) -> Unit,
    onUsernameChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    basePathField: @Composable () -> Unit,
) {
    EditFormCard {
        OutlinedTextField(
            value = displayName,
            onValueChange = onDisplayNameChange,
            label = { Text("昵称（必填）") },
            singleLine = true,
            shape = FormFieldShape,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = address,
            onValueChange = onAddressChange,
            label = { Text("服务器地址") },
            placeholder = { Text("nas.local 或 192.168.1.9:445") },
            singleLine = true,
            shape = FormFieldShape,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            "格式：主机 或 主机:端口；省略端口时使用 ${ServerConfigRules.DEFAULT_SMB_PORT}。",
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedTextField(
            value = username,
            onValueChange = onUsernameChange,
            label = { Text("用户名") },
            singleLine = true,
            shape = FormFieldShape,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = password,
            onValueChange = onPasswordChange,
            label = { Text(if (hasSavedCredential) "新密码（留空则保留已保存凭证）" else "密码") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            shape = FormFieldShape,
            modifier = Modifier.fillMaxWidth(),
        )
        basePathField()
    }
}

@Composable
private fun ServerBasePathField(
    input: String,
    error: String?,
    isNewServer: Boolean,
    addressChanged: Boolean,
    browseEnabled: Boolean,
    onInputChange: (String) -> Unit,
    onBrowse: () -> Unit,
) {
    OutlinedTextField(
        value = input,
        onValueChange = onInputChange,
        label = { Text("基础路径（可选）") },
        placeholder = { Text("/MFs/Photo") },
        singleLine = true,
        shape = FormFieldShape,
        modifier = Modifier.fillMaxWidth(),
        isError = error != null,
        supportingText = when {
            error != null -> ({ Text(error) })
            isNewServer -> ({ Text("保存服务器后可浏览目录。") })
            addressChanged -> ({ Text("保存新地址后可浏览目录。") })
            else -> null
        },
        trailingIcon = {
            IconButton(
                onClick = onBrowse,
                enabled = browseEnabled && error == null,
            ) { Icon(Icons.Filled.FolderOpen, contentDescription = "浏览目录") }
        },
    )
}

@Composable
private fun ServerEditFeedback(
    attemptedSubmit: Boolean,
    baseError: String?,
    validation: String?,
    serverTest: SettingsViewModel.ServerTestState,
    ui: SettingsViewModel.SettingsUiState,
    failureTitle: Int,
) {
    if (attemptedSubmit && baseError == null) validation?.let {
        Text(it, color = MaterialTheme.colorScheme.error, style = AppTypography.supporting) // 行内错误：bodySmall 不加粗（全应用一致）
    }
    serverTest.message?.let { text ->
        Notice(if (serverTest.passed == true) "连接测试通过" else "连接测试未通过", text)
    }
    ui.error?.let { Notice(stringResource(failureTitle), it, tone = NoticeTone.Error) }
    if (ui.busy) Text("正在处理设置操作…", style = AppTypography.supporting)
}

@Composable
private fun ServerDeleteDialog(server: Server, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    EditDeleteDialog(
        title = "删除服务器？",
        text = "将删除「${server.displayName}」及其保存的凭证；仍有目标指向它或进行中的上传任务引用它时会被拒绝。",
        onDismiss = onDismiss,
        onConfirm = onConfirm,
    )
}

@Composable
private fun ServerBasePathDialogs(
    vm: SettingsViewModel,
    server: Server?,
    draftId: String,
    pendingChange: SettingsViewModel.BasePathChange?,
    busy: Boolean,
    browse: State<SettingsViewModel.BrowseState>,
    showPicker: Boolean,
    onDismissChange: () -> Unit,
    onSubmit: (Long, Boolean) -> Unit,
    onClosePicker: () -> Unit,
    onPickPath: (String) -> Unit,
) {
    if (pendingChange != null) {
        ServerBasePathChangeDialog(
            count = pendingChange.affectedTargetIds.size,
            busy = busy,
            onDismiss = onDismissChange,
            onCancel = { vm.cancelBasePathChange(draftId) },
            onSubmit = { syncTargets -> onSubmit(pendingChange.requestId, syncTargets) },
        )
    }
    if (showPicker && server != null) {
        SettingsDirectoryPicker(vm, browse, server, onClose = onClosePicker) { directory ->
            // 与初始回填同一种写法（不带主机）：重新选同一目录不会被误判为已修改，
            // 之后改服务器地址也不会触发「主机不一致」。
            onPickPath(TargetPaths.displayAbsolute("", directory.share, directory.path.joinToString("/")))
        }
    }
}

@Composable
private fun ServerBasePathChangeDialog(
    count: Int,
    busy: Boolean,
    onDismiss: () -> Unit,
    onCancel: () -> Unit,
    onSubmit: (syncTargets: Boolean) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = LocalSecureWindowPolicy.current),
        title = { Text("修改服务器基础路径") },
        text = { Text("有 $count 个目标位于原基础路径下。是否同步更新它们的路径？同步时会跳过有未决上传的目标。") },
        confirmButton = {
            TextButton(
                onClick = { onSubmit(true) },
                enabled = !busy,
            ) { Text("同步更新 $count 个目标") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onCancel, enabled = !busy) { Text("取消") }
                TextButton(
                    onClick = { onSubmit(false) },
                    enabled = !busy,
                ) { Text("仅修改服务器") }
            }
        },
    )
}

@Composable
private fun ServerTestScopeNote() {
    Text(
        "连接测试只验证可达性与认证；共享与目录的读写权限由「测试路径」（存在性）与上传前的逐层预检验证。",
        style = MaterialTheme.typography.bodySmall,
    )
}
