// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Warning
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** [Notice] 语气：Info = 普通信息（surfaceContainer），Error = 错误（errorContainer）。 */
internal enum class NoticeTone { Info, Error }

/**
 * 统一提示横幅。
 * - 仅 [title]/[body]：静态提示（与旧 `Notice(title, body)` 调用兼容）。
 * - [onDismiss] != null 且 [dismissLabel] != null：右侧显示文字按钮（如「知道了」），点按钮关闭。
 * - [onDismiss] != null 且 [dismissLabel] == null：整块可点，点击即关（沿用 UploadJobScreen 交互，无障碍标签「关闭提示」）。
 * - Error 语气同时声明 polite live region，读屏在出现时播报。
 */
@Composable
internal fun Notice(
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    tone: NoticeTone = NoticeTone.Info,
    onDismiss: (() -> Unit)? = null,
    dismissLabel: String? = null,
    animateAppear: Boolean = true,
) {
    val isError = tone == NoticeTone.Error
    val container = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainer
    val content = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface
    var surfaceModifier = modifier.fillMaxWidth()
    if (isError) surfaceModifier = surfaceModifier.semantics { liveRegion = LiveRegionMode.Polite }
    if (onDismiss != null && dismissLabel == null) {
        surfaceModifier = surfaceModifier.clickable(onClickLabel = "关闭提示", onClick = onDismiss)
    }
    val surface: @Composable () -> Unit = {
        Surface(modifier = surfaceModifier, shape = MaterialTheme.shapes.medium, color = container, contentColor = content) {
            Column(Modifier.fillMaxWidth().padding(Dimens.l16), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, style = AppTypography.cardTitle)
                Text(body, style = AppTypography.body)
                if (onDismiss != null && dismissLabel != null) {
                    TextButton(onClick = onDismiss) { Text(dismissLabel) }
                }
            }
        }
    }
    if (animateAppear) {
        // Lazy items keep their saveable state after they leave the viewport.
        var hasAppeared by rememberSaveable { mutableStateOf(false) }
        val appear = remember { MutableTransitionState(hasAppeared).apply { targetState = true } }
        SideEffect { hasAppeared = true }
        AnimatedVisibility(visibleState = appear, enter = Motion.AppearEnter) { surface() }
    } else {
        surface()
    }
}

/**
 * 顶栏/工具栏图标按钮：启用↔置灰时图标透明度平滑过渡（Short 150ms），取代 Material 默认的瞬时变灰
 * （2026-11-08：增加动画）。置灰态仍不可点击、语义 disabled 不变；仅视觉过渡，disabled 颜色由本函数的透明度接管。
 */
@Composable
internal fun MotionIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val alpha by animateFloatAsState(if (enabled) 1f else DISABLED_ICON_ALPHA, Motion.state(), label = "iconEnabled")
    IconButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        // 禁用态内容色保持与启用态相同，透明度交给下面的 graphicsLayer 动画，避免 Material 的 0.38 再叠一层。
        colors = IconButtonDefaults.iconButtonColors(disabledContentColor = LocalContentColor.current),
    ) {
        androidx.compose.foundation.layout.Box(Modifier.graphicsLayer { this.alpha = alpha }) { content() }
    }
}

/** Material 禁用态内容透明度（与 IconButton 默认一致）。 */
private const val DISABLED_ICON_ALPHA = 0.38f

/** [EmptyState] 的唯一操作：整页版式落在主页「导入」同位置（[HeroPrimaryButton]），内嵌版式为普通 Button。 */
internal class EmptyStateAction(
    val text: String,
    val onClick: () -> Unit,
    val leadingIcon: ImageVector? = null,
)

/**
 * 统一空态：图标 + 标题 + 说明 + 可选操作。
 *
 * 2026-11-05：以主页（HomePage）为基准统一图库/待上传空态。调用方给定有限高度（如 pager 页
 * `Modifier.fillMaxSize()`）时走整页版式 [HeroPage]——与主页同几何：上块组中心≈38% 屏高、水平边距
 * [HeroLayout.HorizontalPadding]、116dp 图标圈（对应主页应用标志）→ 标题（[AppTypography.pageTitle]，对应
 * slogan）→ 说明（[AppTypography.body]，对应版本号）、间距 [HeroLayout.UpperSpacing]、
 * 操作按钮在 [HeroPrimaryButton] 位置，颜色统一 onSurfaceVariant。无界高度时使用紧凑版式。
 * 在 LazyColumn 中嵌入时仅填充宽度：fillParentMaxSize / fillParentMaxHeight 会给出有限高度并选中整页版式。
 */
@Composable
internal fun EmptyState(
    icon: ImageVector,
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    action: EmptyStateAction? = null,
) {
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    BoxWithConstraints(modifier) {
        if (constraints.hasBoundedHeight) {
            HeroPage(
                button = action?.let { a ->
                    { HeroPrimaryButton(onClick = a.onClick, text = a.text, leadingIcon = a.leadingIcon) }
                },
            ) {
                Box(
                    Modifier.size(HeroLayout.EmblemSize).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(icon, contentDescription = null, modifier = Modifier.size(48.dp), tint = tint)
                }
                Text(title, style = AppTypography.pageTitle, color = tint, textAlign = TextAlign.Center)
                Text(body, style = AppTypography.body, color = tint, textAlign = TextAlign.Center)
            }
        } else {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = HeroLayout.HorizontalPadding, vertical = Dimens.l16),
                verticalArrangement = Arrangement.spacedBy(HeroLayout.UpperSpacing, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(48.dp), tint = tint)
                Text(title, style = AppTypography.pageTitle, color = tint, textAlign = TextAlign.Center)
                Text(body, style = AppTypography.body, color = tint, textAlign = TextAlign.Center)
                if (action != null) {
                    Button(onClick = action.onClick) {
                        action.leadingIcon?.let {
                            Icon(it, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(Dimens.s8))
                        }
                        Text(action.text)
                    }
                }
            }
        }
    }
}

/**
 * 统一加载态：24dp 圆形指示器 + 文字（默认 titleMedium）。
 * 注意：不包含任何显隐/交叉动画（锁相关屏幕复用时不得破坏不变量 6）。
 */
@Composable
internal fun LoadingState(
    text: String,
    modifier: Modifier = Modifier,
    textStyle: TextStyle = AppTypography.sectionTitle, // = titleMedium
) {
    Column(
        modifier,
        verticalArrangement = Arrangement.spacedBy(Dimens.m12, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
        Text(text, style = textStyle)
    }
}

/** 行内警告图标（替代文本里的 "⚠" emoji）。 */
@Composable
internal fun WarningText(text: String, modifier: Modifier = Modifier, style: TextStyle = AppTypography.caption) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.xs4)) {
        Icon(
            Icons.Default.Warning,
            contentDescription = null,
            modifier = Modifier.size(14.dp),
            tint = MaterialTheme.colorScheme.error,
        )
        Text(text, style = style, color = MaterialTheme.colorScheme.error)
    }
}

/**
 * 选取态缩放：选中时内容缩到 0.92（150ms）。应用在单元格内容层，不要加在命中区域外层。
 */
@Composable
internal fun Modifier.selectionScale(selected: Boolean): Modifier {
    val scale by animateFloatAsState(if (selected) 0.92f else 1f, Motion.short(), label = "selectionScale")
    return graphicsLayer { scaleX = scale; scaleY = scale }
}

/** 选中时渐显主色半透明遮罩（150ms），绘制在角标和勾选标记下。 */
@Composable
internal fun BoxScope.SelectionScrim(checked: Boolean) {
    val alpha by animateFloatAsState(if (checked) 1f else 0f, Motion.short(), label = "selectionScrim")
    if (alpha > 0f) {
        Box(
            Modifier
                .matchParentSize()
                .graphicsLayer { this.alpha = alpha }
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.24f)),
        )
    }
}

internal object SelectionMarkStyle {
    /** 未选中态的暗色衬底：照片任何亮度下都保证描边可见（与 HostGlassContrastTest 共用）。 */
    val uncheckedBackdrop: Color = Color(0xFF0F1513).copy(alpha = 0.85f)
    val uncheckedOutline: Color = Color(0xFFBEC9C5)
}

/** 右下角选中徽章，点击和语义由单元格的 toggleable 节点承担。 */
@Composable
internal fun BoxScope.SelectionMark(selectionMode: Boolean, checked: Boolean) {
    AnimatedVisibility(
        visible = selectionMode,
        modifier = Modifier.align(Alignment.BottomEnd).padding(Dimens.xs4),
        enter = fadeIn(Motion.short()) + scaleIn(Motion.short(), initialScale = 0.6f),
        exit = fadeOut(Motion.short()) + scaleOut(Motion.short(), targetScale = 0.6f),
    ) {
        val colors = MaterialTheme.colorScheme
        val badge = Modifier.size(24.dp)
        if (checked) {
            Box(badge.background(colors.primary, CircleShape), contentAlignment = Alignment.Center) {
                // 亮色主题的 onPrimary 是白色。暗色主题的浅 primary 需搭配深色勾号。
                Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp), tint = colors.onPrimary)
            }
        } else {
            Box(
                badge
                    .background(SelectionMarkStyle.uncheckedBackdrop, CircleShape)
                    .border(2.dp, SelectionMarkStyle.uncheckedOutline, CircleShape),
            )
        }
    }
}

/** 缩略图格的占位底色 + 小圆角裁剪（图片未就绪时不显示成空洞）。 */
@Composable
internal fun Modifier.thumbnailCell(): Modifier =
    this.clip(MaterialTheme.shapes.extraSmall).background(MaterialTheme.colorScheme.surfaceContainerLow)
