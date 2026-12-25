// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import cn.vectory.shutterdown.core.Server

/**
 * 目录选择器（起点规则 / 详尽错误）：共享内逐级浏览，
 * 「选定此目录」回填绝对路径；无 share 起点时手输共享名（smbj 0.14 无共享枚举 API，不猜不谎报）。
 * 失败信息为逐层具体文案（连接失败/认证失败/共享不存在/路径不存在/权限不足 + NTSTATUS）。
 */
@Composable
internal fun SettingsDirectoryPicker(
    vm: SettingsViewModel,
    state: State<SettingsViewModel.BrowseState>,
    server: Server,
    onClose: () -> Unit,
    onPick: (SettingsViewModel.BrowseState) -> Unit,
) {
    fun close() {
        onClose()
        vm.closeBrowse()
    }
    DirectoryPickerDialog(
        state = state.value,
        server = server,
        onDismiss = ::close,
        onEnter = { name -> state.value.let { vm.browseInto(server, it.share, it.path, name) } },
        onUp = { state.value.let { vm.browseUp(server, it.share, it.path) } },
        onShare = { share -> vm.browseShare(server, share) },
        onChangeShare = { vm.openBrowse(server, "") },
        onPick = {
            onPick(state.value)
            close()
        },
    )
}

@Composable
private fun DirectoryPickerDialog(
    state: SettingsViewModel.BrowseState,
    server: Server,
    onDismiss: () -> Unit,
    onEnter: (String) -> Unit,
    onUp: () -> Unit,
    onShare: (String) -> Unit,
    onChangeShare: () -> Unit,
    onPick: () -> Unit,
) {
    var shareInput by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = LocalSecureWindowPolicy.current),
        title = { Text("选择目录 · ${server.displayName}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.share.isBlank()) {
                    if (state.error != null) Notice("无法浏览", state.error)
                    if (state.fallbackNote != null) {
                        Text(state.fallbackNote, style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedTextField(
                        value = shareInput,
                        onValueChange = { shareInput = it },
                        label = { Text("共享名（如 photos）") },
                        singleLine = true,
                        shape = FormFieldShape,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    val breadcrumb = (listOf(state.share) + state.path).joinToString(" / ")
                    Text(breadcrumb, style = MaterialTheme.typography.labelMedium)
                    if (state.fallbackNote != null) {
                        Text(state.fallbackNote, style = MaterialTheme.typography.bodySmall)
                    }
                    if (state.loading) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else {
                        if (state.error != null) Notice("无法浏览", state.error)
                        DirectoryEntries(state, onEnter)
                    }
                }
            }
        },
        confirmButton = {
            if (state.share.isBlank()) {
                TextButton(
                    onClick = { onShare(shareInput.trim()) },
                    enabled = shareInput.isNotBlank() && !state.loading,
                ) { Text("打开共享") }
            } else {
                // 选定要求最近一次该目录列举成功（listedOk）；失败目录不可选定。
                TextButton(onClick = onPick, enabled = !state.loading && state.listedOk) { Text("选定此目录") }
            }
        },
        dismissButton = {
            Row {
                if (state.share.isNotBlank()) {
                    if (state.path.isNotEmpty()) {
                        TextButton(onClick = onUp, enabled = !state.loading) { Text("上一级") }
                    } else {
                        TextButton(onClick = onChangeShare, enabled = !state.loading) { Text("更换共享") }
                    }
                }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        },
    )
}

@Composable
private fun DirectoryEntries(state: SettingsViewModel.BrowseState, onEnter: (String) -> Unit) {
    LazyColumn(
        Modifier.fillMaxWidth().heightIn(max = 320.dp),
        verticalArrangement = Arrangement.spacedBy(Dimens.xs4),
    ) {
        items(state.entries, key = { it.name }) { entry ->
            val open = if (entry.isDirectory) {
                Modifier.clickable(onClickLabel = "打开目录", role = Role.Button) { onEnter(entry.name) }
            } else Modifier
            Surface(
                modifier = Modifier.fillMaxWidth().clip(FormFieldShape),
                shape = FormFieldShape,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                // 点击挂在内部 Row：ripple 画在底色之上（与 GlassCard 同序）。
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).then(open).padding(Dimens.m12),
                    horizontalArrangement = Arrangement.spacedBy(Dimens.s8),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (entry.isDirectory) Icon(Icons.Filled.FolderOpen, contentDescription = null)
                    Text(entry.name + if (entry.isDirectory) "" else "（文件）")
                }
            }
        }
        if (state.entries.isEmpty() && state.error == null) {
            item { Text("（空目录）", style = MaterialTheme.typography.bodySmall) }
        }
    }
}
