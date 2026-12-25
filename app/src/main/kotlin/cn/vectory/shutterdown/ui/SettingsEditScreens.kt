// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties

internal val FormFieldShape = RoundedCornerShape(12.dp)

@Composable
internal fun EditFormCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(Modifier.padding(Dimens.l16), verticalArrangement = Arrangement.spacedBy(Dimens.m12), content = content)
    }
}

@Composable
internal fun EditRecordUnavailable(loading: Boolean, record: String, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    if (loading) {
        LoadingState("正在加载${record}…", Modifier.padding(Dimens.PageHorizontal))
    } else {
        Column(Modifier.padding(Dimens.PageHorizontal), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Notice("${record}已不存在", "请返回后重新选择要编辑的记录。")
            TextButton(onClick = onBack) { Text("返回") }
        }
    }
}

@Composable
internal fun EditFormBackHandler(dirty: Boolean, onBack: () -> Unit) {
    var confirmDiscard by rememberSaveable { mutableStateOf(false) }
    BackHandler {
        if (dirty) confirmDiscard = true else onBack()
    }
    if (confirmDiscard) AlertDialog(
        onDismissRequest = { confirmDiscard = false },
        properties = DialogProperties(securePolicy = LocalSecureWindowPolicy.current),
        title = { Text("放弃未保存的修改？") },
        text = { Text("返回将丢弃表单中尚未提交的修改。") },
        confirmButton = {
            TextButton(onClick = { confirmDiscard = false; onBack() }) { Text("放弃并返回") }
        },
        dismissButton = {
            TextButton(onClick = { confirmDiscard = false }) { Text("继续编辑") }
        },
    )
}

@Composable
internal fun EditFormLayout(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = Dimens.PageHorizontal, vertical = Dimens.l16),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
internal fun EditFormActions(
    saveEnabled: Boolean,
    testEnabled: Boolean,
    testRunning: Boolean,
    testLabel: String,
    deleteEnabled: Boolean,
    deleteLabel: String,
    onSave: () -> Unit,
    onTest: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        FilledIconButton(onClick = onSave, enabled = saveEnabled) {
            Icon(Icons.Filled.Save, contentDescription = "保存")
        }
        OutlinedIconButton(onClick = onTest, enabled = testEnabled) {
            if (testRunning) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            } else {
                Icon(Icons.Filled.NetworkCheck, contentDescription = testLabel)
            }
        }
        if (onDelete != null) {
            IconButton(
                onClick = onDelete,
                enabled = deleteEnabled,
                colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Icon(Icons.Filled.Delete, contentDescription = deleteLabel) }
        }
    }
}

@Composable
internal fun EditDeleteDialog(
    title: String,
    text: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = LocalSecureWindowPolicy.current),
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = onConfirm) { Text("删除") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
