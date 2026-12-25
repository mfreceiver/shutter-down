// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import cn.vectory.shutterdown.BuildConfig
import cn.vectory.shutterdown.R
import cn.vectory.shutterdown.core.UiLock

// Dialog and popup properties must read the live policy. Inherit only re-reads the parent on a window update.
internal val LocalSecureWindowPolicy = compositionLocalOf { SecureFlagPolicy.SecureOn }

internal fun secureWindowPolicy(lockEnabled: Boolean): SecureFlagPolicy =
    if (lockEnabled) SecureFlagPolicy.SecureOn else SecureFlagPolicy.SecureOff

/**
 * Global lock layer (§2.3): when locked, the content tree is NOT composed —
 * only this screen — so no protected state leaks into composition. MASKED_UNKNOWN (config not yet loaded)
 * composes a loading screen. Unlock is driven by the existing AppLockContract inside
 * SessionViewModel (platform auth adapter calls SessionViewModel.onAuthResult). The copy never suggests
 * uninstalling or clearing data.
 *
 * 标准高度保留 Hero 的比例布局和解锁按钮首选位置。短窗口或大字号收紧留白，
 * 品牌、问题说明、系统设置与解锁操作随同一列滚动。
 */
@Composable
fun LockGate(
    lockUi: UiLock,
    onUnlockRequest: (() -> Unit)? = null,
    problemText: String? = null,
    onOpenSecuritySettings: (() -> Unit)? = null,
    settingsLaunchError: String? = null,
    onDismissSettingsLaunchError: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    // 【安全边界·不变量 6】锁内容切换永不加退出/交叉动画（不要在此处用 AnimatedContent / Crossfade /
    // AnimatedVisibility / animateContentSize 等包裹 when 分支）：回前台首帧之前必须已上锁，
    // UNLOCKED→LOCKED 必须在同一帧内整棵内容树不再组合，不能有任何动画让旧内容多停留一帧。
    val colors = MaterialTheme.colorScheme
    val lockBackground = Modifier.fillMaxSize().background(colors.background)
    when (lockUi) {
        UiLock.LOCKED -> BoxWithConstraints(lockBackground.safeDrawingPadding()) {
            val viewportHeight = maxHeight
            val compact = viewportHeight < 600.dp || LocalDensity.current.fontScale > 1.3f
            val unlockWidth = (maxWidth * if (compact) 1f else HeroLayout.ButtonWidthFraction)
                .coerceAtMost(HeroLayout.ButtonMaxWidth)
            val bottomPadding = if (compact || onUnlockRequest == null) Dimens.l16 else HeroLayout.ButtonBottomPadding
            val contentMinHeight = if (compact) 0.dp else viewportHeight - bottomPadding
            val lockTextColor = colors.onSurface
            Column(
                Modifier.fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(
                        start = HeroLayout.HorizontalPadding,
                        end = HeroLayout.HorizontalPadding,
                        top = if (compact) Dimens.l16 else 0.dp,
                        bottom = bottomPadding,
                    )
                    .heightIn(min = contentMinHeight),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    HeroUpperBlock(if (compact) 0.dp else viewportHeight) {
                        AppEmblem()
                        Text("ShutterDown", style = MaterialTheme.typography.headlineLarge, color = lockTextColor)
                        Text(
                            stringResource(R.string.lock_version, BuildConfig.VERSION_NAME),
                            style = AppTypography.body,
                            color = lockTextColor,
                        )
                    }
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = Dimens.l16),
                        verticalArrangement = Arrangement.spacedBy(Dimens.l16),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            stringResource(R.string.lock_locked),
                            style = MaterialTheme.typography.headlineMedium,
                            color = lockTextColor,
                        )
                        problemText?.let { Text(it, style = AppTypography.body, color = colors.error) }
                        settingsLaunchError?.let {
                            Text(it, style = AppTypography.body, color = colors.error)
                            if (onDismissSettingsLaunchError != null) {
                                TextButton(onClick = onDismissSettingsLaunchError) {
                                    Text(stringResource(R.string.action_acknowledge))
                                }
                            }
                        }
                        if (problemText != null && onOpenSecuritySettings != null) {
                            OutlinedButton(onClick = onOpenSecuritySettings) {
                                Text(stringResource(R.string.lock_open_security_settings))
                            }
                        }
                    }
                }
                if (onUnlockRequest != null) {
                    HeroActionButton(
                        onClick = onUnlockRequest,
                        text = stringResource(R.string.lock_unlock),
                        modifier = Modifier
                            .widthIn(max = unlockWidth)
                            .fillMaxWidth(),
                    )
                }
            }
        }
        // Config race before SessionViewModel's init publish: compose only the loading state.
        UiLock.MASKED_UNKNOWN -> Column(
            lockBackground.padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // 只加指示器，保持原文案与布局；样式 = AppTypography.body（bodyMedium）；不含任何显隐/交叉动画。
            CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            Text(stringResource(R.string.lock_loading), style = AppTypography.body, color = colors.onBackground)
        }
        UiLock.UNLOCKED -> content()
    }
}
