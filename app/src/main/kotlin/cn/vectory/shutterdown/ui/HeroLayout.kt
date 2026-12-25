// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 锁屏（[LockGate]）与主页（HomePage）共用的版式常量与构件（2026-11-04 v0.1.4，
 * 主页版式参考解锁页）。两处共用同一份几何，避免漂移：
 * - 上块：min 高 62% 屏高、顶部让出 14%，内容居中 → 组中心≈38% 屏高；
 * - 主按钮：半宽且 ≤200dp、标准高 56dp、首选底距 160dp；
 * - 主页固定按钮位于滚动区之外，滚动视口底部为它让出 232dp。锁屏按钮随内容滚动。
 */
internal object HeroLayout {
    const val UpperMinFraction = 0.62f
    const val UpperTopFraction = 0.14f
    val UpperSpacing = 12.dp
    val ButtonBottomPadding = 160.dp
    val ButtonHeight = 56.dp
    val ButtonMaxWidth = 200.dp
    const val ButtonWidthFraction = 0.5f
    val ViewportBottomReserve = 232.dp
    /** 次级按钮与主按钮的垂直间距（2026-11-05 首页上传按钮）。 */
    val SecondarySpacing = 12.dp
    val HorizontalPadding = Dimens.xl24
    val IconTextSpacing = 8.dp
    /** 主页/空态上块的图标占位直径（= [AppEmblem] 默认尺寸），空态图标圈与应用标志同占位。 */
    val EmblemSize = 116.dp
}

/**
 * Hero 版式的几何基准高度：窗口内容区高度（px→dp），未测量时回退配置里的屏幕高度。
 *
 * 上块的局部几何按窗口高度计算，容器高度用于确定滚动视口。各路由独立布局 inset 和顶部留白，
 * 转场重叠期间各自保持屏幕原点，正在退场的 Hero 不会随新页面的留白移动。
 */
@Composable
internal fun rememberHeroViewportHeight(): Dp {
    val fromWindow = LocalWindowInfo.current.containerSize.height
    val density = LocalDensity.current
    // 窗口尚未测量（containerSize 为 0）时才退回 Configuration；lint 的 ConfigurationScreenWidthHeight 只认
    // “完全不用 Configuration”，对纯回退分支同样报警，因此整函数局部抑制并在上面说明回退条件。
    val configured = @Suppress("ConfigurationScreenWidthHeight") LocalConfiguration.current.screenHeightDp
    return remember(fromWindow, density, configured) {
        if (fromWindow > 0) with(density) { fromWindow.toDp() } else configured.dp
    }
}

/**
 * 主页与三页空态（图库/待上传空图库/空筛选）共用的整页版式（2026-11-05，以主页为基准统一）：
 * 竖向可滚动视口止于底部 [HeroLayout.ViewportBottomReserve]，水平边距 [HeroLayout.HorizontalPadding]，
 * 上块 [HeroUpperBlock]（组中心≈38% 屏高）；可选 [button] 为底部主按钮（[HeroPrimaryButton] 几何）。
 * 三个 pager 页因此图标/标题/说明/按钮位置完全一致，不会随页滑动时跳位。
 */
@Composable
internal fun HeroPage(
    modifier: Modifier = Modifier,
    button: (@Composable BoxScope.() -> Unit)? = null,
    upper: @Composable ColumnScope.() -> Unit,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val screenHeight = rememberHeroViewportHeight()
        Column(
            Modifier
                .fillMaxSize()
                .padding(bottom = HeroLayout.ViewportBottomReserve)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = HeroLayout.HorizontalPadding),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            HeroUpperBlock(screenHeight, upper)
        }
        button?.invoke(this)
    }
}

/** 上块：圆底 emblem 等内容居中（组中心≈38% 屏高）。 */
@Composable
internal fun HeroUpperBlock(screenHeight: Dp, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(min = screenHeight * HeroLayout.UpperMinFraction)
            .padding(top = screenHeight * HeroLayout.UpperTopFraction),
        verticalArrangement = Arrangement.spacedBy(HeroLayout.UpperSpacing, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
        content = content,
    )
}

/** 底部主按钮（半宽 ≤200dp、高 56dp、底距 160dp、titleMedium）；可选前置图标（与文字间距 8dp）。 */
@Composable
internal fun BoxScope.HeroPrimaryButton(onClick: () -> Unit, text: String, leadingIcon: ImageVector? = null) {
    HeroActionButton(
        onClick = onClick,
        text = text,
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(bottom = HeroLayout.ButtonBottomPadding)
            .fillMaxWidth(HeroLayout.ButtonWidthFraction)
            .widthIn(max = HeroLayout.ButtonMaxWidth)
            .height(HeroLayout.ButtonHeight),
        leadingIcon = leadingIcon,
    )
}

@Composable
internal fun HeroActionButton(
    onClick: () -> Unit,
    text: String,
    modifier: Modifier = Modifier,
    leadingIcon: ImageVector? = null,
) {
    GlassSurface(
        modifier = modifier.heightIn(min = HeroLayout.ButtonHeight),
        role = GlassRole.Float,
        onClick = onClick,
        enabled = true,
    ) {
        val foreground = MaterialTheme.colorScheme.onSurface
        Row(
            modifier = Modifier.fillMaxWidth().padding(8.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (leadingIcon != null) {
                Icon(leadingIcon, contentDescription = null, tint = foreground)
                Spacer(Modifier.width(HeroLayout.IconTextSpacing))
            }
            Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = foreground)
        }
    }
}

/** 2026-11-05（首页上传按钮）：与主按钮同宽高、叠在主按钮正上方（间距 12dp）的次级按钮；
 *  [enabled]=false 时置灰不响应。几何常量复用 HeroLayout，主按钮自身布局不动。 */
@Composable
internal fun BoxScope.HeroSecondaryButton(
    onClick: () -> Unit,
    text: String,
    enabled: Boolean = true,
    leadingIcon: ImageVector? = null,
) {
    GlassSurface(
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(bottom = HeroLayout.ButtonBottomPadding + HeroLayout.ButtonHeight + HeroLayout.SecondarySpacing)
            .fillMaxWidth(HeroLayout.ButtonWidthFraction)
            .widthIn(max = HeroLayout.ButtonMaxWidth)
            .height(HeroLayout.ButtonHeight),
        role = GlassRole.Float,
        onClick = onClick,
        enabled = enabled,
    ) {
        val foreground = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f)
        Row(
            modifier = Modifier.fillMaxSize().padding(8.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (leadingIcon != null) {
                Icon(leadingIcon, contentDescription = null, tint = foreground)
                Spacer(Modifier.width(HeroLayout.IconTextSpacing))
            }
            Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium, color = foreground)
        }
    }
}
