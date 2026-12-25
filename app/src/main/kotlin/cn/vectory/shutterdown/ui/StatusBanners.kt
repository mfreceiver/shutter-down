// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp

/** Keep one measured banner above all destinations and include its height in document padding. */
@Composable
internal fun StatusBannerContainer(
    ui: LibraryUiState,
    onClearError: () -> Unit,
    documentTopPadding: Dp,
    modifier: Modifier = Modifier,
    bannerModifier: Modifier = Modifier,
    content: @Composable (documentContentPadding: Dp) -> Unit,
) {
    var bannerHeightPx by remember { mutableIntStateOf(0) }
    val bannerHeight = with(LocalDensity.current) { bannerHeightPx.toDp() }
    Box(Modifier.fillMaxSize().then(modifier)) {
        content(documentTopPadding + bannerHeight)
        StatusBanners(
            ui,
            onClearError,
            Modifier.align(Alignment.TopCenter).then(bannerModifier).onSizeChanged { bannerHeightPx = it.height },
        )
    }
}

/** 各路由共用的忙碌进度、错误和待核对横幅。 */
@Composable
internal fun StatusBanners(ui: LibraryUiState, onClearError: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier) {
        // 显隐动效（Medium 250ms：fadeIn+expandVertically）。退出时需要保留最后一次文案，否则文案先消失再收起会跳变。
        AnimatedVisibility(
            visible = ui.busy,
            enter = fadeIn(Motion.enter()) + expandVertically(Motion.enter()),
            exit = fadeOut(Motion.exit(Motion.Medium)) + shrinkVertically(Motion.exit(Motion.Medium)),
        ) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        var lastError by remember { mutableStateOf<String?>(null) }
        if (ui.error != null) lastError = ui.error
        AnimatedVisibility(
            visible = ui.error != null,
            enter = fadeIn(Motion.enter()) + expandVertically(Motion.enter()),
            exit = fadeOut(Motion.exit(Motion.Medium)) + shrinkVertically(Motion.exit(Motion.Medium)),
        ) {
            Surface(color = MaterialTheme.colorScheme.errorContainer) {
                Row(Modifier.fillMaxWidth().padding(Dimens.l16), verticalAlignment = Alignment.CenterVertically) {
                    Text(ui.error ?: lastError.orEmpty(), Modifier.weight(1f), style = AppTypography.body, color = MaterialTheme.colorScheme.onErrorContainer)
                    TextButton(onClick = onClearError) { Text("关闭") }
                }
            }
        }
        // G5: degraded-ready banner; photo-level disabling lives in the library screen.
        // 2026-11-05：计数来自资产 journal（NeedsValidation，openJournalCount），与上传任务无关，
        // 现有导航没有处理这些项的出口——所以只做不可点击的纯提示（不再跳「上传任务」误导），计数为 0 不显示。
        val degradedCount = (ui.startup as? StartupState.ReadyWithProtectedItems)?.count?.takeIf { it > 0 }
        var lastDegradedCount by remember { mutableIntStateOf(0) }
        if (degradedCount != null) lastDegradedCount = degradedCount
        AnimatedVisibility(
            visible = degradedCount != null,
            enter = fadeIn(Motion.enter()) + expandVertically(Motion.enter()),
            exit = fadeOut(Motion.exit(Motion.Medium)) + shrinkVertically(Motion.exit(Motion.Medium)),
        ) {
            Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
                Row(Modifier.fillMaxWidth().padding(Dimens.l16), verticalAlignment = Alignment.CenterVertically) {
                    Text("有 ${degradedCount ?: lastDegradedCount} 项照片操作待核对，这些照片暂时不能发送或操作；重新打开应用会再次核对",
                        Modifier.weight(1f), style = AppTypography.body,
                        color = MaterialTheme.colorScheme.onSecondaryContainer)
                }
            }
        }
    }
}
