// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/*
 * 2026-11-04 重做配色：此前 LightColors/DarkColors 只覆盖 6 个 token，其余 token
 * （background/surface/surfaceContainer 系、error 系、outline、inverse 系等）全部回退到
 * material3 darkColorScheme()/lightColorScheme() 的默认紫色调基线，深色模式表面偏紫、
 * 与青绿品牌主色割裂。现按 Material3 tonal palette 方法从品牌种子
 * #0F6256（docs/design/app-icon-wallet.svg 图标底色）派生，显式写全两套 scheme：
 * 中性色带微青绿倾向（green-tinted neutrals），深色 surface 族用 #0F1513 一族暗色分层，
 * 浅色 surface 族用 #FBFDFC 一族，error 用 M3 标准红（深色 #FFB4AB / container #93000A）。
 * primary/onPrimary/primaryContainer/onPrimaryContainer 沿用既有取值（合理且已对齐种子）。
 */
internal val LightColors = lightColorScheme(
    // 2026-11-04 对齐应用图标底色 docs/design/app-icon-wallet.svg（原 0xFF006B60）。
    // primaryContainer/onPrimaryContainer 为 Material tonal palette 的 T90/T10 档，
    // 与新旧种子的色相差可忽略，保持不变；onPrimary 白字对 0F6256 对比度仍充足。
    primary = Color(0xFF0F6256),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF9EF2E2),
    onPrimaryContainer = Color(0xFF00201C),
    secondary = Color(0xFF4B635E),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFCCE9E0),
    onSecondaryContainer = Color(0xFF05201C),
    tertiary = Color(0xFF446179),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFCBE5FF),
    onTertiaryContainer = Color(0xFF001E31),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    background = Color(0xFFFBFDFC),
    onBackground = Color(0xFF191C1B),
    surface = Color(0xFFFBFDFC),
    onSurface = Color(0xFF191C1B),
    surfaceVariant = Color(0xFFDBE5E1),
    onSurfaceVariant = Color(0xFF3F4946),
    surfaceContainerLowest = Color(0xFFFFFFFF), // 2026-11-04：M3 中性 T100 用纯白。
    surfaceContainerLow = Color(0xFFEFF5F2),
    surfaceContainer = Color(0xFFE9EFEC),
    surfaceContainerHigh = Color(0xFFE3E9E7),
    surfaceContainerHighest = Color(0xFFDDE4E1),
    surfaceDim = Color(0xFFDBE1DF),
    surfaceBright = Color(0xFFFBFDFC),
    outline = Color(0xFF6F7976),
    outlineVariant = Color(0xFFBEC9C5),
    inverseSurface = Color(0xFF2E312F),
    inverseOnSurface = Color(0xFFEFF1EF),
    inversePrimary = Color(0xFF82D5C6),
    surfaceTint = Color(0xFF0F6256),
    scrim = Color(0xFF000000),
)
internal val DarkColors = darkColorScheme(
    primary = Color(0xFF82D5C6),
    onPrimary = Color(0xFF003730),
    primaryContainer = Color(0xFF005047),
    onPrimaryContainer = Color(0xFF9EF2E2),
    secondary = Color(0xFFB2CCC4),
    onSecondary = Color(0xFF1F3530),
    secondaryContainer = Color(0xFF364B46),
    onSecondaryContainer = Color(0xFFCCE9E0),
    tertiary = Color(0xFFACCAE5),
    onTertiary = Color(0xFF113248),
    tertiaryContainer = Color(0xFF294960),
    onTertiaryContainer = Color(0xFFCBE5FF),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0F1513),
    onBackground = Color(0xFFDFE4E1),
    surface = Color(0xFF0F1513),
    onSurface = Color(0xFFDFE4E1),
    surfaceVariant = Color(0xFF3F4946),
    onSurfaceVariant = Color(0xFFBEC9C5),
    surfaceContainerLowest = Color(0xFF0A0F0E),
    surfaceContainerLow = Color(0xFF171D1B),
    surfaceContainer = Color(0xFF1B211F),
    surfaceContainerHigh = Color(0xFF252B29),
    surfaceContainerHighest = Color(0xFF303634),
    surfaceDim = Color(0xFF0F1513),
    surfaceBright = Color(0xFF353B39),
    outline = Color(0xFF89938F),
    outlineVariant = Color(0xFF3F4946),
    inverseSurface = Color(0xFFEFF1EF),
    inverseOnSurface = Color(0xFF2E312F),
    inversePrimary = Color(0xFF0F6256),
    surfaceTint = Color(0xFF82D5C6),
    scrim = Color(0xFF000000),
)

/**
 * 2026-11-05 排版语义别名：屏幕按“角色”而非 M3 档位名取样式，全应用同角色同字号。
 * 仅是 MaterialTheme.typography 的只读视图（读取 composition 内当前主题），不引入新字号。
 *
 *  - pageTitle    页面级标题（titleLarge），用于顶栏标题；顶栏已有页标题时页内不再重复。
 *  - sectionTitle 节标题与加载/状态提示主句（titleMedium）。
 *  - cardTitle    卡片/信息行主标题、横幅主句（titleSmall）。
 *  - body         正文、空态说明、说明/横幅正文（bodyMedium）。
 *  - supporting   次要说明、行内错误、图片区占位（bodySmall）。
 *  - caption      角标/徽标等最小字（labelSmall）。
 *
 * 2026-11-05：锁屏的字体大小是观感基准，主页等页面字阶偏小。做法是整体上调主题字阶
 * （见 [AppTypeScale]：body/supporting/caption 及 title 档各上调 1~2sp，按钮 labelLarge 同步上调），AppTypography 的角色→档位映射不变，
 * 因此所有走语义别名或直接取 MaterialTheme.typography 的页面一起变大；锁屏 Hero 标题（headlineLarge/Medium）不动。
 *
 * 刻意不收编的差异（保持原样直接使用 MaterialTheme.typography）：锁屏 Hero（headlineLarge/Medium）、
 * 图库空态大标题与标语、图库两级分组头、查看器顶栏（titleMedium，覆盖在图片上，刻意比页标题小一档）、版本号。
 */
object AppTypography {
    val pageTitle: TextStyle @Composable get() = MaterialTheme.typography.titleLarge
    val sectionTitle: TextStyle @Composable get() = MaterialTheme.typography.titleMedium
    val cardTitle: TextStyle @Composable get() = MaterialTheme.typography.titleSmall
    val body: TextStyle @Composable get() = MaterialTheme.typography.bodyMedium
    val supporting: TextStyle @Composable get() = MaterialTheme.typography.bodySmall
    val caption: TextStyle @Composable get() = MaterialTheme.typography.labelSmall
}

/**
 * 整体上调的字阶（2026-11-05，以锁屏为观感基准）。相对 M3 默认：
 * bodyLarge 16→17、bodyMedium 14→15、bodySmall 12→14、labelLarge 14→15、labelMedium 12→13、labelSmall 11→12、
 * titleSmall 14→16、titleMedium 16→18、titleLarge 22→24；headline 与 display 系列保持 M3 默认
 * （锁屏 Hero 的 headlineLarge 32 / headlineMedium 28 即基准）。行高按比例放宽以免截断。
 *
 * 层级（sp）：titleLarge 24 > titleMedium 18 > bodyLarge 17 > titleSmall 16 > bodyMedium 15 = labelLarge 15 >
 * bodySmall 14 > labelMedium 13 > labelSmall 12。要点：
 *  - 正文 bodyMedium 15 退回 bodyLarge 17 之下 2sp（此前 16 vs 17 仅差 1sp，层级被压扁）；
 *  - titleSmall（cardTitle，Medium）16 严格大于 bodyMedium 15，且高于任务卡/历史行用的 bodyMedium+SemiBold 15，
 *    卡片标题不会被下一级 SemiBold 行标题反超（此前同为 16 时 SemiBold 实际更醒目）；
 *  - 按钮 labelLarge 15（不再比正文 15 小；M3 默认 14 已低于上调后的正文）。
 */
private val AppTypeScale: Typography = Typography().let { d ->
    d.copy(
        titleLarge = d.titleLarge.copy(fontSize = 24.sp, lineHeight = 30.sp),
        titleMedium = d.titleMedium.copy(fontSize = 18.sp, lineHeight = 26.sp),
        titleSmall = d.titleSmall.copy(fontSize = 16.sp, lineHeight = 22.sp),
        bodyLarge = d.bodyLarge.copy(fontSize = 17.sp, lineHeight = 26.sp),
        bodyMedium = d.bodyMedium.copy(fontSize = 15.sp, lineHeight = 22.sp),
        bodySmall = d.bodySmall.copy(fontSize = 14.sp, lineHeight = 20.sp),
        labelLarge = d.labelLarge.copy(fontSize = 15.sp, lineHeight = 20.sp),
        labelMedium = d.labelMedium.copy(fontSize = 13.sp, lineHeight = 18.sp),
        labelSmall = d.labelSmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
    )
}

@Composable
fun ShutterDownTheme(dynamicColor: Boolean = false, content: @Composable () -> Unit) {
    // v0.1.6（R06）：默认品牌色。此前默认 dynamicColor=true 且 minSdk 34 恒支持，品牌 LightColors/DarkColors 从未生效；
    // 现在默认关闭，动态取色仅在显式传入 true 时使用（应用内无此调用）。
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val colors = if (dynamicColor) {
        if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else if (dark) DarkColors else LightColors
    MaterialTheme(
        colorScheme = colors,
        typography = AppTypeScale,
        shapes = Shapes(
            extraSmall = RoundedCornerShape(4.dp),
            small = RoundedCornerShape(12.dp),
            medium = RoundedCornerShape(16.dp),
            large = RoundedCornerShape(24.dp),
            extraLarge = RoundedCornerShape(28.dp),
        ),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = colors.background,
            contentColor = colors.onBackground,
            content = content,
        )
    }
}
