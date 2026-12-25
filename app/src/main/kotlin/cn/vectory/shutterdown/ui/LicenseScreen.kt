// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class LoadedLicense(val file: String, val text: String, val failed: Boolean)

/** Offline, verbatim notices shipped in this APK; no network or storage permissions. */
@Composable
fun LicenseScreen() {
    val assets = LocalContext.current.assets
    var selected by remember { mutableStateOf("INDEX.txt") }
    val files by produceState<List<String>>(emptyList()) {
        value = withContext(Dispatchers.IO) { assets.list("licenses")?.sorted().orEmpty() }
    }
    var reload by remember { mutableIntStateOf(0) }
    val loaded = key(selected, reload) {
        val file = selected
        val result by produceState<LoadedLicense?>(null, file, reload) {
            value = withContext(Dispatchers.IO) {
                runCatching { assets.open("licenses/$file").bufferedReader().use { it.readText() } }
                    .fold(
                        onSuccess = { LoadedLicense(file, it, failed = false) },
                        onFailure = { LoadedLicense(file, "许可文件读取失败", failed = true) },
                    )
            }
        }
        result?.takeIf { it.file == file }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(Dimens.PageHorizontal), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text("自有代码 GPL-3.0-only；第三方保持原许可。", style = AppTypography.body)
        }
        if (loaded?.failed == true) item { TextButton(onClick = { reload++ }) { Text("重试") } }
        item {
            LazyRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Dimens.s8),
            ) {
                item {
                    FilterChip(
                        selected = selected == "INDEX.txt",
                        onClick = { selected = "INDEX.txt" },
                        label = { Text("运行时组件 / 来源索引", maxLines = 1) },
                        shape = MaterialTheme.shapes.extraLarge,
                    )
                }
                items(files.filter { it != "INDEX.txt" }, key = { it }) { file ->
                    FilterChip(
                        selected = selected == file,
                        onClick = { selected = file },
                        label = { Text(file, maxLines = 1) },
                        shape = MaterialTheme.shapes.extraLarge,
                    )
                }
            }
        }
        item { Text(selected, style = AppTypography.sectionTitle) }
        item {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Text(
                    loaded?.text ?: "正在读取本地许可…",
                    modifier = Modifier.padding(Dimens.l16),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}
