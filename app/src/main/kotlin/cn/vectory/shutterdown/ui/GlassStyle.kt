// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.graphics.RuntimeShader
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.isRenderEffectSupported

/*
 * 「液态玻璃」风格（2026-11-16 改造）：真实 backdrop blur 由 io.github.kyant0:backdrop（Apache-2.0）实现——
 * 背景层由使用方挂 Modifier.layerBackdrop()（捕获其绘制到一个 GraphicsLayer），GlassSurface 用
 * drawBackdrop 采样该层并施加 RenderEffect blur（默认 28dp）；库的 highlight/shadow 不用，避免双重效果。
 * 2026-11-17 更新：高光、描边与底色改用角色 tokens；无源或 RenderEffect 不可用时采用 solid 底色下限，
 * 取代 2026-11-04 的半透明近似，同时保留显式兼容回退。
 * 系统兼容：库在 Android 上以 Build.VERSION.SDK_INT >= S（31）门控 RenderEffect；本项目 minSdk = 34
 * 恒满足，但此处仍显式调用 isRenderEffectSupported() 保留近似回退，防止未来 minSdk 下调时崩溃。
 */

/**
 * 当前可采样的背景层。由把背景内容挂 layerBackdrop 的使用方提供（见 LibraryScreen 的 HorizontalPager）；
 * 默认 null = 无真实模糊，GlassSurface 使用角色的 solid 底色下限。
 */
val LocalGlassBackdrop = staticCompositionLocalOf<LayerBackdrop?> { null }

/** 真实 backdrop blur 半径（2026-11-16 v0.3.2：16dp→28dp，反馈"玻璃难辨"后加大；纯黑/纯白端点 blur 后亮度不变，故本文件四象限端点口径不受影响——有纹理照片的局部像素亮度当然会变）。 */
private val GlassBlurRadius = 28.dp

internal val FloatingTopBarTopGap = 8.dp
internal val FloatingTopBarHorizontalMargin = 12.dp
internal val FloatingTopBarMinHeight = 56.dp
internal val FloatingTopBarBottomGap = 8.dp
internal val FloatingTopBarInset = FloatingTopBarTopGap + FloatingTopBarMinHeight + FloatingTopBarBottomGap

internal const val STATUS_BAR_SCRIM_ALPHA = 0.85f
internal val StatusBarScrimFadeHeight = 12.dp

/** 状态栏图标下方保持恒定底色，渐变从系统 inset 下沿开始。 */
@Composable
internal fun StatusBarScrim(colors: Color, modifier: Modifier = Modifier) {
    val density = LocalDensity.current
    val statusBarHeight = with(density) { WindowInsets.statusBars.getTop(this).toDp() }
    val height = statusBarHeight + StatusBarScrimFadeHeight
    val scrimColor = colors.copy(alpha = STATUS_BAR_SCRIM_ALPHA)
    val gradient = if (statusBarHeight > 0.dp) {
        Brush.verticalGradient(
            0f to scrimColor,
            (statusBarHeight / height) to scrimColor,
            1f to Color.Transparent,
        )
    } else {
        Brush.verticalGradient(listOf(scrimColor, Color.Transparent))
    }
    Box(modifier.fillMaxWidth().height(height).background(gradient))
}

/** 模糊路径下的底色调淡系数：原 containerAlpha(0.78) 太不透明会盖住模糊，先按此调淡，再受下方两档不透明度下限托底。 */
private const val GLASS_BLUR_TINT_FACTOR = 0.6f

/*
 * 以下为历史决策与原高光计算留档；2026-11-17 角色化后全幅高光和非模糊回退已由新 tokens 替代，旧数值不代表当前结果。
 * 暗色玻璃对比度：真实模糊路径下最坏情况是"纯白照片 blur 后仍是白"（或纯黑），
 * 半透明 surfaceContainerHigh 挡不住极端背景，浮层文字对比不足。为此按主题给模糊路径底色设定不透明度下限，
 * 且暗色主题底色改用 colorScheme.surface（更深的 #0F1513，比 surfaceContainerHigh #252B29 更压得住白底）：
 *
 * WCAG 相对亮度 L = 0.2126R+0.7152G+0.0722B（sRGB 分量先线性化），对比度 CR = (L1+0.05)/(L2+0.05)。
 * 合成按标准 alpha over（src 分量×α + dst×(1−α)）；高光层白色渐变取文字所在的中带峰值近似
 * （亮色主题 0.22、暗色主题 0.22×0.55=0.121，见 [GLASS_DARK_ALPHA_FACTOR]）。
 *
 * 亮色主题（tint=surfaceContainerHigh #E3E9E7，下限 α=0.64；最坏 = 纯黑照片、无高光处）：
 *   （2026-11-16 v0.3.2：原定 0.65→0.62 增透，但 0.62 时 onSurfaceVariant 对纯黑照片 CR=0.327/0.1126=2.91<3:1
 *    不达 AA 图形档，收紧到 0.64 = 刚好达标并留 ~3% 裕量；暗色 0.85 不动。）
 *   底色合成 = 0.64×E3E9E7 + 0.36×000000 = (145,149,148)，L=0.297；
 *   标题 onSurface #191C1B：CR = 0.347/0.061 = 5.67 ≥ 4.5 ✓（AA 正文）
 *   图标 onSurfaceVariant #3F4946：CR = 0.347/0.1126 = 3.08 ≥ 3.0 ✓（图形组件）
 *   （纯白照片端合成 (237,241,240)，L=0.871；onSurface CR ≈ 15.0、onSurfaceVariant ≈ 8.2，更安全。）
 * 暗色主题（tint=surface #0F1513，下限 α=0.85；最坏 = 纯白照片 + 高光 0.121）：
 *   先 0.85×0F1513+0.15×FFFFFF=(46,51,49)，再叠高光 0.121×白 = (76,80,78)，L=0.079；
 *   标题 onSurface #DFE4E1：CR = 0.816/0.129 = 6.35 ≥ 4.5 ✓
 *   图标 onSurfaceVariant #BEC9C5：CR = 0.618/0.129 = 4.81 ≥ 3.0 ✓
 *   （纯黑照片端 CR ≈ 15+，更安全。）
 *
 * LibraryScreen 校验（GlassTab 仅图标，label 只是 contentDescription；AA 3:1 图形档）：
 *   tab 容器同上底色：未选中 onSurfaceVariant 亮色 3.08 / 8.18（黑/白照片，无高光最坏点；下限 0.64）、暗色 9.69 / 5.83 ✓。
 *   旧选中态（primary 图标 + 填充 0.22 + 子高光顶 0.28）在亮色黑照片端
 *   CR 仅 2.75（primary #0F6256 图标被同色填充拖暗的底色反噬）、暗色白照片端按满子高光仅 3.08。修正：
 *   a) 选中态前景亮色主题改用 onSurface #191C1B（暗色主题保持 primary #82D5C6——它是亮色，本就达标）；
 *   b) 选中子高光顶 0.28→0.14，选中+按下填充 0.22→0.26（按下反馈保留）。
 *   修正后选中态四象限 CR（完整叠层：容器底色→父高光中带 0.11→primary 填充→子高光中带 0.07）：
 *     （历史口径，已被下方"图标矩形保守下界"CR 表取代，仅留档：亮色/黑 5.90、亮/白 11.34、暗/黑 5.12、
 *     暗/白 3.38；按下 5.69/10.62/4.62/3.12。）
 *   上述为**中线**口径，改按"图标矩形保守下界"复算（高光不是常数，
 *   按位置函数取最坏点 = 图标上沿）。几何：GlassTabBar 行内边距 vertical 4dp + tab minHeight 48dp +
 *   icon 24dp 居中 → surface 高 56dp，图标上沿在 surface 顶下方 16dp、tab 顶下方 12dp。
 *   高光位置函数（线性渐隐到容器底）：父高光 α(y) = 0.22·hl·(1−y/56dp)，图标上沿 y=16dp →
 *     亮色 0.157、暗色 0.0864；子高光(选中) α(y) = 0.14·edge·hl·(1−y/48dp)，图标上沿 y=12dp →
 *     亮色 0.105、暗色 0.0578。叠层顺序：容器底色(α 下限 over 极端照片) → 父高光 → tab 填充 → 子高光，
 *   全部标准 alpha over 逐 sRGB 分量合成，WCAG L/CR 同上。
 *   复算发现：暗色主题旧前景纯 primary #82D5C6 在「选中+按下 + 白照片」图标上沿 CR = 2.85 < 3:1
 *   （按下填充 0.26 + 父/子高光在图标上沿叠加）。修正：暗色选中/选中+按下前景改为
 *   lerp(primary, White, 0.25)——注意 Compose 的 Color.lerp 在 Oklab 插值，实际结果是 #A4E0D4
 *   （相对亮度 0.660，比 sRGB 直插的 #A2DEDA 略亮、更安全）；亮色主题保持 onSurface 不变，未选中路径零改动。
 *   最坏点口径：高光对暗色亮图标的最坏点在图标**上沿**（高光最强），
 *   对亮色深图标在图标**下沿**（底色最暗、高光最弱）；父高光图标区间 y=16..40dp、子高光 y=12..36dp，
 *   上沿父 α（亮/暗）0.157/0.0864、子 α 0.105/0.0578；亮色下沿父 α=0.0629、子 α=0.035。
 *   修正后图标矩形保守下界 CR 表（逐 sRGB 分量 alpha over 叠层 + WCAG 线性化，暗色前景用实际 #A4E0D4；
 *   2026-11-16 v0.3.2 亮色下限 0.65→0.64 后亮色两行按同口径重算，暗色两行不变）：
 *                          选中(填充0.22)   选中+按下(填充0.26)   最坏点
 *     亮色 / 黑照片            5.29             5.10              下沿
 *     亮色 / 白照片          11.06            10.39              下沿
 *     暗色 / 黑照片           5.21             4.74              上沿
 *     暗色 / 白照片           3.53             3.29              上沿   ← 全局最小，对 3:1 留 ~10% 余量 ✓
 *   未选中四象限矩形下界（口径同上）：亮/黑 3.35、亮/白 8.25、暗/黑 8.981、暗/白 5.361，
 *     全部 ≥3:1；未选中路径的 fill/tint/高光/edge=0 分支未变，仅底色下限 0.65→0.64 一项重算。
 *   GlassFab 不走上述底色（自带渐变体色），四象限粗算口径 = 图标所处表面顶部/底部带的渐变合成底
 *   （底带无高光、顶带含峰值高光，忽略 1dp 描边；2026-11-16 v0.3.2 随体色 alpha 下调重算；
 *   v0.3.5 再调透 0.90/0.65→0.86/0.63，逐 sRGB alpha over + WCAG 同口径重算）：
 *   亮色白 icon：底部带 primary(α=0.63)×白照片底 CR=3.10（FAB 端带全局最小）、
 *   顶部带 primary(α=0.86)+高光0.24×白照片 CR=3.26；黑照片端 12.0 / 4.69 ✓。
 *   暗色 onPrimary #003730：底部带 primary(α=0.63)×黑照片 CR=3.19、顶部带 6.49；
 *   白照片端 9.48 / 8.91 ✓。全象限 ≥3:1，全局最小 3.10（亮/白底带）对 3:1 仍留 ~3% 余量。
 *   （2026-11-17 更正：顶带两处数值笔误——亮/黑顶带 3.39→4.69、暗/白顶带 8.34→8.91，
 *   已复算；HostGlassContrastTest 按 3:1 图形档门槛在 JVM 复验端带口径。）
 *   （v0.3.2 值 0.90/0.65 时为 3.234/3.48/11.69/4.52 与 3.37/6.99/9.36/8.75。注：tab 图标
 *   矩形表最小 3.29 与本表端带最小 3.10 分属不同口径，各自独立成立。）
 * 代价：下限生效时玻璃更接近不透明、模糊观感变弱——这是 WCAG AA 对极端照片背景的必要折衷。
 *
 * 2026-11-17 全局壁纸 + 顶栏玻璃化：应用背景改为固定壁纸层（AppWallpaper），全局 Scaffold 透明、
 * 文档型页面自行铺半透明页面罩层（[documentPageScrim]）；全局顶栏经 GlassSurface 采样壁纸层（rootBackdrop）。顶栏玻璃底色
 * 口径同 GlassSurface（下限 亮0.64/暗0.85），不重算全表——壁纸是偏亮的静态图，对比度最坏情况
 * （纯白/纯黑背景）已由既有四象限表覆盖。
 * v0.3.5（2026-11-17 整改）：全局顶栏采样内容。原尝试把 rootBackdrop 录制层上移为
 * "壁纸 + Scaffold 内容"，实测 RenderThread 栈溢出崩溃（LayerBackdrop 录整棵内容树供层外消费者
 * 在 hwui 上成渲染环），弃用；最终为桥接方案——图库路由把本地 glassBackdrop（壁纸+pager 内容）
 * 上抛给顶栏消费，其余路由回落 rootBackdrop（壁纸），细节见 ShutterDownApp 根 Box 注释。
 * 口径不变，仍被四象限表覆盖。
 * 同轮 GlassFab 体色再调透：enabled 渐变 顶 0.90→0.86 / 底 0.65→0.63（见下方 GlassFab 表）。
 */
/** 旧 tab 子高光仍使用独立渐变；父表面的历史全幅高光已移除。 */
private fun glassBorderBrush(topAlpha: Float = 0.55f, bottomAlpha: Float = 0.08f): Brush =
    Brush.verticalGradient(listOf(Color.White.copy(alpha = topAlpha), Color.White.copy(alpha = bottomAlpha)))
private fun glassHighlightBrush(topAlpha: Float): Brush =
    Brush.verticalGradient(listOf(Color.White.copy(alpha = topAlpha), Color.Transparent))
private const val GLASS_DARK_ALPHA_FACTOR = 0.55f

/**
 * 玻璃角色。Viewer 指照片查看器工具条：它直接压在任意亮度的照片上（不像顶栏/卡片下是壁纸或页面罩层），
 * 所以模糊填充下限比 Float 更高一档（暗 0.90 / 亮 0.85，Float 为 0.85 / 0.64），其余（底色、前景、高光）
 * 随当前主题——与全局顶栏、悬浮栏在亮/暗两套主题下保持同一种材质，亮色主题下不再是孤立的黑色浮条。
 * 填充下限的两端对比度由 [glassTokens] 调用方 HostGlassContrastTest 的 viewerToolbarOverPhotoEndpoints 锁定。
 */
internal enum class GlassRole { Card, Float, Modal, Viewer }

/**
 * 玻璃内容的前景色：各角色都沿用当前主题前景（2026-11-28 起 Viewer 不再强制暗色，见 [GlassRole]）。
 *
 * 作用域约束（2026-11-28）：本函数只决定 GlassSurface 内的 `LocalContentColor`——图标、标题、
 * 进度圈都必须显式取 `LocalContentColor.current` 作为 tint（见 PhotoViewerScreen 工具条）。它**不**切换
 * `MaterialTheme.colorScheme`：玻璃内不要放依赖"另一套主题"色角色的控件；需要主题色控件时按当前主题取色即可，
 * 前景与容器同属一套方案。
 */
internal fun glassContentColor(role: GlassRole, onSurface: Color): Color = onSurface

/** 未选中按下颜色同时供 tab 绘制和主机侧回归使用。 */
internal fun glassTabUnselectedPressedColor(dark: Boolean, onSurface: Color): Color =
    if (dark) onSurface.copy(alpha = .10f) else Color.White.copy(alpha = .04f)

/** 角色化材质定值；边带和描边只覆盖边缘，内容避让由调用方负责。 */
@Immutable
internal data class GlassTokens(
    val blurRadius: Dp = 28.dp,
    val rimWidth: Dp = 1.dp,
    val edgeBandHeight: Dp = 4.dp,
    val contentClearance: Dp = 8.dp,
    val sheenEndFraction: Float = 0.60f,
    val grainAlphaMax: Float = GLASS_GRAIN_ALPHA_LIMIT,
    val grainCellSize: Dp = 1.dp,
    val includeGrain: Boolean = false,
    val tintRgb: Color,
    val solidRgb: Color,
    val blurFillAlpha: Float,
    val solidFillAlpha: Float,
    val sheenAlpha: Float,
    val rimAlphaTop: Float,
    val rimAlphaMiddle: Float,
    val rimShadeAlpha: Float,
    val innerWhiteAlpha: Float,
    val innerShadeAlpha: Float,
    val shadeColor: Color,
    val ambientRadius: Dp,
    val ambientOffsetY: Dp,
    val ambientAlpha: Float,
    val contactRadius: Dp,
    val contactOffsetY: Dp,
    val contactAlpha: Float,
)

internal fun glassTokens(role: GlassRole, dark: Boolean): GlassTokens {
    val d = dark
    // 全部角色共用背景色调：暗色下玻璃 = 比所在页面更暗的烟色玻璃（页面罩层透出 40% 壁纸、玻璃只透 15%），
    // 顶栏/悬浮栏/结构卡片明暗关系一致；亮色反之（surfaceContainerHigh 色调略暗于近白页面）。
    val tint = if (d) Color(0xFF0F1513) else Color(0xFFE3E9E7)
    val shade = if (d) Color.Black else Color(0xFF00201C)
    val blur = when (role) {
        GlassRole.Card, GlassRole.Float -> if (d) 0.85f else 0.64f
        GlassRole.Modal -> if (d) 0.90f else 0.78f
        GlassRole.Viewer -> if (d) 0.90f else 0.85f
    }
    val solid = if (role == GlassRole.Card || role == GlassRole.Float) 0.96f else 0.98f
    val edge = when (role) {
        GlassRole.Card -> if (d) listOf(.30f,.07f,.22f,.10f,.14f) else listOf(.58f,.14f,.08f,.30f,.04f)
        GlassRole.Float -> if (d) listOf(.36f,.09f,.26f,.12f,.18f) else listOf(.66f,.18f,.10f,.36f,.05f)
        GlassRole.Modal -> if (d) listOf(.40f,.10f,.30f,.14f,.20f) else listOf(.72f,.20f,.12f,.40f,.06f)
        GlassRole.Viewer -> if (d) listOf(.32f,.08f,.26f,.10f,.18f) else listOf(.56f,.15f,.10f,.30f,.05f)
    }
    val radii = when (role) {
        GlassRole.Card -> listOf(18, 6, 3, 1)
        GlassRole.Float -> listOf(22, 8, 4, 2)
        GlassRole.Modal -> listOf(30, 12, 6, 2)
        GlassRole.Viewer -> if (d) listOf(18, 5, 3, 1) else listOf(20, 6, 3, 1)
    }
    val alphas = when (role) {
        GlassRole.Card -> if (d) .25f to .20f else .08f to .07f
        GlassRole.Float -> if (d) .30f to .24f else .11f to .09f
        GlassRole.Modal -> if (d) .38f to .26f else .15f to .11f
        GlassRole.Viewer -> if (d) .30f to .24f else .13f to .10f
    }
    // 所有角色默认关闭颗粒，视觉启用留待真机评估。
    return GlassTokens(tintRgb = tint, solidRgb = tint, blurFillAlpha = blur, solidFillAlpha = solid,
        sheenAlpha = if (role == GlassRole.Modal) 0f else if (d) .025f else .06f,
        rimAlphaTop = edge[0], rimAlphaMiddle = edge[1], rimShadeAlpha = edge[2],
        innerWhiteAlpha = edge[3], innerShadeAlpha = edge[4], shadeColor = shade,
        ambientRadius = radii[0].dp, ambientOffsetY = radii[1].dp, ambientAlpha = alphas.first,
        contactRadius = radii[2].dp, contactOffsetY = radii[3].dp, contactAlpha = alphas.second,
        includeGrain = false)
}

internal fun resolvedGlassFillAlpha(tokens: GlassTokens, blurActive: Boolean, containerAlpha: Float): Float =
    (if (blurActive) maxOf(tokens.blurFillAlpha, containerAlpha * GLASS_BLUR_TINT_FACTOR)
    else maxOf(tokens.solidFillAlpha, containerAlpha)).coerceIn(0f, 1f)

private fun Modifier.glassShadows(shape: Shape, t: GlassTokens, elevation: Dp): Modifier {
    val scale = (elevation / 6.dp).coerceIn(0f, 2f)
    if (scale == 0f) return this
    return this.dropShadow(shape, Shadow(radius = t.ambientRadius * scale,
        color = t.shadeColor.copy(alpha = t.ambientAlpha), offset = DpOffset(0.dp, t.ambientOffsetY * scale)))
        .dropShadow(shape, Shadow(radius = t.contactRadius * scale,
            color = t.shadeColor.copy(alpha = t.contactAlpha), offset = DpOffset(0.dp, t.contactOffsetY * scale)))
}

private const val GLASS_GRAIN_ALPHA_LIMIT = 0.002f

internal data class GlassGrainTile(val cellsPerSide: Int, val cellSize: Dp, val alphaMax: Float)

internal fun glassGrainTile(tokens: GlassTokens): GlassGrainTile? =
    tokens.grainAlphaMax.coerceIn(0f, GLASS_GRAIN_ALPHA_LIMIT)
        .takeIf { tokens.includeGrain && it > 0f }
        ?.let { GlassGrainTile(cellsPerSide = 32, cellSize = tokens.grainCellSize, alphaMax = it) }

private const val GLASS_GRAIN_SHADER = """
    uniform float cellsPerSide;
    uniform float cellSizePx;
    uniform float alphaMax;

    half4 main(float2 pixel) {
        float2 position = pixel / cellSizePx;
        float2 cell = mod(floor(position), cellsPerSide);
        float seed = dot(cell, float2(0.1031, 0.11369));
        float hash = fract(seed * (seed + 33.33) * (seed + 17.17));
        if (hash >= 0.25 || any(greaterThanEqual(fract(position), float2(0.5)))) {
            return half4(0.0);
        }
        float tone = step(0.5, fract(hash * 127.0));
        float alpha = fract(hash * 251.0) * alphaMax;
        // AGSL expects premultiplied color.
        return half4(half3(tone * alpha), half(alpha));
    }
"""

/** The enabled grain pass draws a fixed repeating tile with one cached shader. */
private fun Modifier.glassDecoration(t: GlassTokens, includeSheen: Boolean = true): Modifier = drawWithCache {
    val grain = glassGrainTile(t)?.let { tile ->
        ShaderBrush(RuntimeShader(GLASS_GRAIN_SHADER).apply {
            setFloatUniform("cellsPerSide", tile.cellsPerSide.toFloat())
            setFloatUniform("cellSizePx", tile.cellSize.toPx().coerceAtLeast(.1f))
            setFloatUniform("alphaMax", tile.alphaMax)
        })
    }
    val sheen = Brush.linearGradient(0f to Color.White.copy(alpha = t.sheenAlpha),
        t.sheenEndFraction to Color.Transparent, 1f to Color.Transparent,
        start = Offset.Zero, end = Offset(size.width, size.height))
    val band = minOf(t.edgeBandHeight.toPx(), size.height / 4f)
    val top = Brush.verticalGradient(listOf(Color.White.copy(alpha = t.innerWhiteAlpha), Color.Transparent), 0f, band.coerceAtLeast(.001f))
    val bottom = Brush.verticalGradient(listOf(Color.Transparent, t.shadeColor.copy(alpha = t.innerShadeAlpha)),
        (size.height - band).coerceAtLeast(0f), size.height.coerceAtLeast(.001f))
    onDrawBehind {
        if (includeSheen) drawRect(sheen)
        grain?.let { drawRect(it) }
        if (band > 0f) {
            drawRect(top, size = Size(size.width, band))
            drawRect(bottom, topLeft = Offset(0f, size.height - band), size = Size(size.width, band))
        }
    }
}

private fun rimBrush(t: GlassTokens): Brush = Brush.linearGradient(
    0f to Color.White.copy(alpha = t.rimAlphaTop),
    .5f to Color.White.copy(alpha = t.rimAlphaMiddle),
    1f to t.shadeColor.copy(alpha = t.rimShadeAlpha),
)

@Composable
private fun pressScale(pressed: Boolean): Float {
    val scale by animateFloatAsState(if (pressed) .97f else 1f,
        tween(durationMillis = 120, easing = FastOutSlowInEasing), label = "glassPress")
    return scale
}

/** 背景采样、底色和边缘按角色统一；无隐式 padding，也不让点击膜覆盖内容。 */
@Composable
internal fun GlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = CircleShape,
    containerAlpha: Float = 0.78f,
    shadowElevation: Dp = 6.dp,
    role: GlassRole = GlassRole.Float,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    interactionSource: MutableInteractionSource? = null,
    content: @Composable () -> Unit,
) {
    val backdrop = LocalGlassBackdrop.current
    val blurActive = backdrop != null && isRenderEffectSupported()
    val t = glassTokens(role, isSystemInDarkTheme())
    val defaultInteraction = remember { MutableInteractionSource() }
    val interaction = interactionSource ?: defaultInteraction
    val pressed by interaction.collectIsPressedAsState()
    val animatedScale = pressScale(onClick != null && enabled && pressed)
    val scale = if (onClick != null && enabled) animatedScale else 1f
    val click = if (onClick != null) Modifier.clickable(interactionSource = interaction, indication = null,
        enabled = enabled, role = Role.Button, onClick = onClick) else Modifier
    val fill = (if (blurActive) t.tintRgb else t.solidRgb).copy(alpha = resolvedGlassFillAlpha(t, blurActive, containerAlpha))
    val contentColor = glassContentColor(role, MaterialTheme.colorScheme.onSurface)
    // propagateMinConstraints 与 M3 Surface 一致：调用方的 heightIn(min)/size 约束传到内容，
    // 让挂在内容上的点击区铺满整张玻璃，而不是缩到自然高度后在底部留死区（2026-11-28）。
    Box(
        modifier.then(click).graphicsLayer { scaleX = scale; scaleY = scale }
            .glassShadows(shape, t, shadowElevation).clip(shape)
            .then(if (blurActive) Modifier.drawBackdrop(
            backdrop = backdrop, shape = { shape }, effects = { blur(t.blurRadius.toPx()) },
            highlight = null, shadow = null) else Modifier)
            .background(fill).glassDecoration(t).border(BorderStroke(t.rimWidth, rimBrush(t)), shape),
        propagateMinConstraints = true,
    ) {
        CompositionLocalProvider(LocalContentColor provides contentColor, content = content)
    }
}

/**
 * 文档型页面的页面罩层（2026-11-28 玻璃覆盖面扩展）：主题底色按主题强度半透明地压在壁纸上。
 *
 * 此前文档页铺完全不透明底色，页面上的玻璃只能采到被自己遮住的壁纸，玻璃感无从体现。壁纸本身已是柔焦
 * 无细节的低对比度色场，仅带一层轻罩层（见 [WallpaperWash]），这里再叠一层页面罩层把色场压到"隐约可见"：暗色 60%、亮色 50%。
 * 最坏像素上的正文对比度由主机侧 HostGlassContrastTest 的文档页用例锁定（暗色 ≥ 7:1）。
 * 锁定页不走本罩层（保持不透明，避免锁前内容透出）。
 */
internal fun documentPageScrim(dark: Boolean, background: Color): Color =
    background.copy(alpha = if (dark) 0.60f else 0.50f)

/**
 * 结构玻璃卡片（2026-11-28 玻璃覆盖面扩展）：文档型页面里的摘要卡 / 列表行容器。
 *
 * 与 [GlassSurface] 的差别只在"是否允许退化为实色"：
 * - 有可用采样层且设备支持 RenderEffect 时，按 [GlassRole.Card] 采样背后内容并模糊。采样层是根壁纸本身
 *   （与全局顶栏同一个 rootBackdrop，不含页面罩层）：文档页铺 [documentPageScrim] 让壁纸以受控强度透出，
 *   卡片比所在页面更通透，模糊后的壁纸色斑缓慢变化，这是"玻璃感"的来源；
 * - 否则（无采样层 / API<31）保持实色 `surfaceContainer`，与改造前的 M3 Card 完全一致，不出现"半透明压在文字上"。
 *
 * 内容前景沿用主题（[MaterialTheme.colorScheme.onSurface]），不切主题：卡片内可以放 Button / Switch 等主题色控件。
 * 可点语义用 [onClick]（按钮角色）或 [selected] + [onClick]（单选行）表达，由本函数在玻璃内容上挂
 * `clickable`/`selectable`——ripple 画在填充之上并被圆角裁切；不要在 [modifier] 上再挂点击修饰符。
 *
 * 采样层是根壁纸：录制节点与消费者是同窗兄弟，不把 Scaffold 录进层。
 */
@Composable
internal fun GlassCard(
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.medium,
    role: GlassRole = GlassRole.Card,
    /** 普通可点卡片（Role.Button）；与 [selected] 二选一。 */
    onClick: (() -> Unit)? = null,
    /** 非空 = 单选行（Role.RadioButton），[onClick] 必填。 */
    selected: Boolean? = null,
    enabled: Boolean = true,
    onClickLabel: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    require(selected == null || onClick != null) { "selectable GlassCard needs onClick" }
    val backdrop = LocalGlassBackdrop.current
    val blurActive = backdrop != null && isRenderEffectSupported()
    // 点击/选择修饰符挂在玻璃内容上而不是外层 [modifier]：ripple 画在玻璃填充之上、再被外层圆角裁切；
    // 挂外层会被 85% 填充盖住，行点了没有反馈（与 M3 Surface(onClick) 内部顺序一致）。
    val click = when {
        // selectable 的便捷重载没有 onClickLabel；单选行的无障碍语义由 Role.RadioButton + selected 表达。
        selected != null -> Modifier.selectable(
            selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick!!,
        )
        onClick != null -> Modifier.clickable(
            enabled = enabled, role = Role.Button, onClickLabel = onClickLabel, onClick = onClick,
        )
        else -> Modifier
    }
    if (!blurActive) {
        androidx.compose.material3.Surface(
            modifier = modifier, shape = shape,
            color = MaterialTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Column(Modifier.fillMaxWidth().then(click), content = content)
        }
        return
    }
    GlassSurface(
        modifier = modifier, shape = shape, containerAlpha = 0f, shadowElevation = 2.dp, role = role,
    ) { Column(Modifier.fillMaxWidth().then(click), content = content) }
}

/** 壁纸上那层主题色罩层的强度：亮色 [WALLPAPER_WASH_LIGHT]、暗色 [WALLPAPER_WASH_DARK]。 */
internal data class WallpaperWashStrength(val light: Float, val dark: Float)

/** 底色渐变上先叠主题罩层，再画品牌光斑。合成顺序与 HostGlassContrastTest 一致。 */
internal val WallpaperWash = WallpaperWashStrength(light = .50f, dark = .30f)

internal fun wallpaperColors(dark: Boolean): List<Color> =
    if (dark) listOf(Color(0xFF294C48), Color(0xFF2F4151), Color(0xFF3E3E3B))
    else listOf(Color(0xFFB2D4CE), Color(0xFFBAC4D3), Color(0xFFC9C6C7))

@Composable
internal fun AppWallpaper(modifier: Modifier = Modifier) {
    val dark = isSystemInDarkTheme()
    Box(modifier.drawWithCache {
        val short = minOf(size.width, size.height)
        if (short <= 0f) return@drawWithCache onDrawBehind {}
        val base = Brush.verticalGradient(wallpaperColors(dark))
        val wash = if (dark) Color(0xFF0F1513).copy(alpha = WallpaperWash.dark)
            else Color(0xFFFBFDFC).copy(alpha = WallpaperWash.light)

        fun spot(x: Float, y: Float, radius: Float, color: Color, alpha: Float) = Brush.radialGradient(
            0f to color.copy(alpha = alpha),
            .5f to color.copy(alpha = alpha * .45f),
            1f to color.copy(alpha = 0f),
            center = Offset(x * size.width, y * size.height),
            radius = radius * short,
        )
        val teal = if (dark) spot(.12f, .16f, .85f, Color(0xFF0F6256), .55f)
            else spot(.12f, .16f, .85f, Color(0xFF9EF2E2), .24f)
        val blue = if (dark) spot(.90f, .43f, .65f, Color(0xFF446179), .45f)
            else spot(.90f, .43f, .65f, Color(0xFFCBE5FF), .18f)
        val mint = if (dark) spot(.25f, .88f, .75f, Color(0xFF4B635E), .40f)
            else spot(.25f, .88f, .75f, Color(0xFFCCE9E0), .14f)
        onDrawBehind {
            drawRect(base)
            drawRect(wash)
            drawRect(teal)
            drawRect(blue)
            drawRect(mint)
        }
    })
}

/** 玻璃胶囊 tab 容器（selectableGroup，横向排列 [GlassTab]）。 */
@Composable
internal fun GlassTabBar(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    GlassSurface(modifier, shape = CircleShape) {
        Row(Modifier.selectableGroup().padding(horizontal = 6.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically, content = content)
    }
}

/**
 * 玻璃胶囊 tab（icon-only）。选中高亮是裁成胶囊（CircleShape）的半透明主色 tonal 填充 + 淡内高光 +
 * 细描边；不用 ripple（原实现曾出现矩形 ripple），按下态画在同一胶囊内；触摸层置于缩放层之外保持尺寸。
 */
@Composable
internal fun GlassTab(
    selected: Boolean,
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val hl = if (isSystemInDarkTheme()) GLASS_DARK_ALPHA_FACTOR else 1f
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val fill by animateColorAsState(
        when {
            // 选中+按下填充 0.26 上限由对比度反推（见文件头注释四象限表），0.34 会使暗色白照片端 <3:1。
            selected && pressed -> colors.primary.copy(alpha = 0.26f)
            selected -> colors.primary.copy(alpha = 0.22f)
            pressed -> glassTabUnselectedPressedColor(isSystemInDarkTheme(), colors.onSurface)
            else -> Color.Transparent
        },
        animationSpec = Motion.state(),
        label = "glassTabFill",
    )
    // 选中态前景——亮色主题用 onSurface（深色 #191C1B，primary #0F6256 图标会被同色
    // 填充拖暗的底色压到 <3:1）；暗色主题用 primary 混入 25% 白（见下方"图标矩形保守下界"CR 表）。
    val dark = isSystemInDarkTheme()
    val selectedTint = if (dark) {
        // 暗色选中前景 = lerp(primary #82D5C6, White, 0.25)，Oklab 插值实际 #A4E0D4。
        // 纯 primary 在"选中+按下 + 白照片"图标上沿最坏点 CR 仅 2.85<3:1，混白后见文件头四象限表。
        lerp(colors.primary, Color.White, 0.25f)
    } else {
        colors.onSurface
    }
    val tint by animateColorAsState(
        if (selected) selectedTint else colors.onSurfaceVariant,
        animationSpec = Motion.state(),
        label = "glassTabTint",
    )
    val edge by animateFloatAsState(if (selected) 1f else 0f, Motion.state(), label = "glassTabEdge")
    val scale = pressScale(pressed)
    Box(
        Modifier
            .defaultMinSize(minWidth = 60.dp, minHeight = 48.dp)
            .selectable(
                selected = selected,
                interactionSource = interaction,
                indication = null,
                role = Role.Tab,
                onClick = onClick,
            )
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(CircleShape)
            .background(fill)
            // 选中子高光顶 0.28→0.14——0.28 的中带高光会把暗色主题白照片端底色刷亮到图标 CR<3:1。
            .background(glassHighlightBrush(topAlpha = 0.14f * edge * hl))
            .border(BorderStroke(1.dp, glassBorderBrush(topAlpha = 0.5f * edge * hl, bottomAlpha = 0.04f * edge * hl)), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(24.dp))
    }
}

internal data class GlassFabPalette(
    val enabled: Boolean,
    val top: Color,
    val bottom: Color,
    val icon: Color,
    val highlightAlpha: Float,
)

internal fun glassFabPalette(colors: ColorScheme, dark: Boolean, enabled: Boolean): GlassFabPalette =
    if (enabled) {
        GlassFabPalette(
            enabled = true,
            // These alpha floors keep the icon legible over black and white photos.
            top = colors.primary.copy(alpha = 0.86f),
            bottom = colors.primary.copy(alpha = 0.63f),
            icon = colors.onPrimary,
            highlightAlpha = if (dark) 0.14f else 0.24f,
        )
    } else {
        GlassFabPalette(
            enabled = false,
            top = colors.surfaceVariant.copy(alpha = 0.78f),
            bottom = colors.surfaceVariant.copy(alpha = 0.55f),
            icon = colors.onSurface.copy(alpha = 0.38f),
            highlightAlpha = 0.18f * (if (dark) GLASS_DARK_ALPHA_FACTOR else 1f),
        )
    }

/**
 * 右下角常驻按钮（发送 / 上传全部）：统一的圆角矩形（主题 shapes.large）玻璃按钮。可用时为半透明主色渐变 +
 * 高光描边；不可用时降为半透明 surfaceVariant。尺寸 56dp，沿用既有 FAB 位置/避让规则。
 * 背景层由外层 [LocalGlassBackdrop] 提供（调用方须把它作为背景内容的兄弟节点），提供时叠真实 backdrop blur。
 */
@Composable
internal fun GlassFab(
    onClick: () -> Unit,
    enabled: Boolean,
    icon: ImageVector,
    contentDescription: String,
    modifier: Modifier = Modifier,
    /** 2026-11-08：图库「送入待上传」按钮要求圆形，传 [CircleShape]；默认保持主题圆角矩形。 */
    shape: Shape = MaterialTheme.shapes.large, // 统一走主题 shapes（24dp），不再硬编码 20dp
) {
    val dark = isSystemInDarkTheme()
    // Switch the whole palette with clickability. Intermediate colors can lose icon contrast.
    val palette = glassFabPalette(MaterialTheme.colorScheme, dark, enabled)
    val body = Brush.verticalGradient(listOf(palette.top, palette.bottom))
    // FAB draws its own gradient over optional backdrop blur.
    val backdrop = LocalGlassBackdrop.current
    val blurActive = backdrop != null && isRenderEffectSupported()
    val t = glassTokens(GlassRole.Float, dark)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val animatedScale = pressScale(enabled && pressed)
    val scale = if (enabled) animatedScale else 1f
    Box(
        modifier
            .size(56.dp)
            .clickable(interactionSource = interaction, indication = null, enabled = palette.enabled, role = Role.Button, onClick = onClick)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .glassShadows(shape, t, 6.dp)
            .clip(shape)
            .then(
                if (blurActive) {
                    // 与 GlassSurface 同一档模糊半径；highlight/shadow 传 null，叠加层由下方 modifiers 自己画。
                    Modifier.drawBackdrop(
                        backdrop = backdrop,
                        shape = { shape },
                        effects = { blur(GlassBlurRadius.toPx()) },
                        highlight = null,
                        shadow = null,
                    )
                } else {
                    Modifier
                },
            )
            .background(body)
            .background(glassHighlightBrush(topAlpha = palette.highlightAlpha))
            .glassDecoration(t, includeSheen = false)
            .border(BorderStroke(t.rimWidth, rimBrush(t)), shape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = contentDescription, tint = palette.icon)
    }
}
