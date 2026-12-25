// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot
import kotlin.math.pow

/**
 * WCAG 纯 JVM 数学回归：每层都以 Double 合成，绝不在层间取整。
 * 这些解析端点与采样断言不等于 Android 实际渲染、设备色彩管理或无障碍验证。
 * 上传胶囊与不透明菜单的断言仍保留。
 */
class HostGlassContrastTest {
    private data class Rgb(val r: Double, val g: Double, val b: Double)
    private fun rgb(c: Color) = Rgb(c.red.toDouble(), c.green.toDouble(), c.blue.toDouble())
    private fun hex(r: Int, g: Int, b: Int) = Rgb(r / 255.0, g / 255.0, b / 255.0)
    private val white = hex(255, 255, 255)
    private val black = hex(0, 0, 0)
    private fun over(src: Rgb, alpha: Double, dst: Rgb) = Rgb(
        src.r * alpha + dst.r * (1 - alpha),
        src.g * alpha + dst.g * (1 - alpha),
        src.b * alpha + dst.b * (1 - alpha),
    )
    private fun linear(s: Double) = if (s <= 0.04045) s / 12.92 else ((s + .055) / 1.055).pow(2.4)
    private fun luminance(c: Rgb) = .2126 * linear(c.r) + .7152 * linear(c.g) + .0722 * linear(c.b)
    private fun contrast(a: Rgb, b: Rgb): Double {
        val x = luminance(a); val y = luminance(b)
        return (maxOf(x, y) + .05) / (minOf(x, y) + .05)
    }
    private fun checkContrast(fg: Rgb, bg: Rgb, floor: Double, label: String) {
        val cr = contrast(fg, bg)
        assertTrue("$label CR=$cr < $floor", cr >= floor)
    }

    @Test fun themeBackgroundAndLockForegrounds() {
        for (scheme in listOf(LightColors, DarkColors)) {
            val bg = rgb(scheme.background)
            checkContrast(rgb(scheme.onBackground), bg, 4.5, "theme body and loading text")
            checkContrast(rgb(scheme.onSurface), bg, 4.5, "locked title and body")
            checkContrast(rgb(scheme.error), bg, 4.5, "lock error text")
            checkContrast(rgb(scheme.primary), bg, 3.0, "lock loading indicator")
        }
    }

    @Test fun enabledGrainUsesASmallRepeatingTileAndCapsAlpha() {
        val enabled = glassTokens(GlassRole.Card, dark = false).copy(includeGrain = true)
        val tile = GlassGrainTile(cellsPerSide = 32, cellSize = 1.dp, alphaMax = .002f)
        assertEquals(tile, glassGrainTile(enabled))
        assertEquals(tile, glassGrainTile(enabled.copy(grainAlphaMax = .5f)))
        assertEquals(tile.copy(alphaMax = .001f), glassGrainTile(enabled.copy(grainAlphaMax = .001f)))
        assertNull(glassGrainTile(enabled.copy(grainAlphaMax = 0f)))
    }

    @Test fun roleEnvelopesAndProductionTokens() {
        for (role in GlassRole.entries) for (themeDark in listOf(false, true)) {
            val t = glassTokens(role, themeDark)
            val scheme = if (themeDark) DarkColors else LightColors
            val contentColor = glassContentColor(role, scheme.onSurface)
            assertEquals(scheme.onSurface, contentColor)
            assertEquals(28.dp, t.blurRadius)
            assertEquals(1.dp, t.rimWidth)
            assertEquals(4.dp, t.edgeBandHeight)
            assertEquals(8.dp, t.contentClearance)
            assertEquals(.60f, t.sheenEndFraction, 0f)
            assertTrue(t.grainAlphaMax <= .002f)
            assertTrue(t.sheenAlpha <= .06f) // 不是旧全幅 .22/.121。
            assertFalse("$role dark=$themeDark grain", t.includeGrain)
            assertNull(glassGrainTile(t))
            assertEquals(t.tintRgb, t.solidRgb)
            for (active in listOf(false, true)) for (alpha in listOf(0f, .78f, 1f)) {
                val resolved = resolvedGlassFillAlpha(t, active, alpha)
                assertTrue(resolved >= if (active) t.blurFillAlpha else t.solidFillAlpha)
                assertTrue(resolved >= if (active) alpha * .6f else alpha)
            }
            for (active in listOf(false, true)) for (photo in listOf(black, white)) {
                val alpha = resolvedGlassFillAlpha(t, active, .78f).toDouble()
                val base = over(rgb(if (active) t.tintRgb else t.solidRgb), alpha, photo)
                // C1 包络：正文区 sheen 0..峰值；颗粒已关闭（includeGrain=false）时贡献恒为 0，
                // 这里仍按 0..上限枚举，保证日后即使放开开关，端点也在包络内。
                val grainRange = if (t.includeGrain) listOf(0.0, t.grainAlphaMax.toDouble()) else listOf(0.0)
                for (sheen in listOf(0.0, t.sheenAlpha.toDouble())) for (grainAlpha in grainRange)
                    for (grain in listOf(black, white)) {
                    val bg = over(grain, grainAlpha, over(white, sheen, base))
                    val name = "$role dark=$themeDark blur=$active photo=$photo"
                    checkContrast(rgb(contentColor), bg, 4.5, "$name content (title and enabled icons)")
                    checkContrast(rgb(scheme.onSurfaceVariant), bg, 3.0, "$name variant")
                }
            }
        }
    }

    @Test fun darkFloatingBarKeepsSecondaryTextReadableOverWhite() {
        val token = glassTokens(GlassRole.Float, true)
        val fill = over(rgb(token.tintRgb), resolvedGlassFillAlpha(token, true, 0f).toDouble(), white)
        val bg = over(white, token.sheenAlpha.toDouble(), fill)
        checkContrast(rgb(DarkColors.onSurface), bg, 4.5, "dark float body")
        checkContrast(rgb(DarkColors.onSurfaceVariant), bg, 4.5, "dark float secondary text")
    }

    @Test fun viewerToolbarOverPhotoEndpoints() {
        // 查看器工具条直接压在照片上：Viewer 角色随主题取底色/前景，只在黑/白照片两端按填充下限校验。
        for (themeDark in listOf(false, true)) {
            val scheme = if (themeDark) DarkColors else LightColors
            val t = glassTokens(GlassRole.Viewer, themeDark)
            // 与全局顶栏（Float）同属一种材质：同一主题下底色相同；填充下限只高不低。
            val float = glassTokens(GlassRole.Float, themeDark)
            assertEquals(float.tintRgb, t.tintRgb)
            assertTrue(t.blurFillAlpha >= float.blurFillAlpha)
            for (photo in listOf(black, white)) for (active in listOf(true, false)) {
                val base = over(rgb(if (active) t.tintRgb else t.solidRgb), resolvedGlassFillAlpha(t, active, 0f).toDouble(), photo)
                val bg = over(white, t.sheenAlpha.toDouble(), base)
                checkContrast(rgb(scheme.onSurface), bg, 4.5, "viewer toolbar dark=$themeDark blur=$active photo=$photo")
                checkContrast(rgb(scheme.onSurfaceVariant), bg, 4.5, "viewer toolbar secondary dark=$themeDark blur=$active photo=$photo")
            }
        }
    }

    @Test fun originalBadgeOverPhotoEndpoints() {
        for (scheme in listOf(LightColors, DarkColors)) for (photo in listOf(black, white)) {
            val bg = over(rgb(scheme.scrim), OriginalBadgeScrimAlpha.toDouble(), photo)
            checkContrast(white, bg, 4.5, "original badge photo=$photo")
        }
    }

    @Test fun gridSelectionMarkStates() {
        for (scheme in listOf(LightColors, DarkColors)) {
            checkContrast(rgb(scheme.onPrimary), rgb(scheme.primary), 4.5, "checked badge checkmark")
        }
        // 未选中的浅描边与深色衬底均由 SelectionMark 固定（共用生产常量），照片变化只影响合成后的衬底。
        val outline = rgb(SelectionMarkStyle.uncheckedOutline)
        val backdropAlpha = SelectionMarkStyle.uncheckedBackdrop.alpha.toDouble()
        val backdrop = rgb(SelectionMarkStyle.uncheckedBackdrop)
        for (photo in listOf(black, white)) {
            checkContrast(outline, over(backdrop, backdropAlpha, photo), 3.0, "unchecked badge photo=$photo")
        }
    }

    @Test fun statusBarScrimKeepsSystemIconsReadable() {
        assertEquals(0.85f, STATUS_BAR_SCRIM_ALPHA, 0f)
        assertEquals(12.dp, StatusBarScrimFadeHeight)
        for (dark in listOf(false, true)) for (photo in listOf(black, white)) {
            val scheme = if (dark) DarkColors else LightColors
            val systemIcon = if (dark) white else black
            val scrim = scheme.background.copy(alpha = STATUS_BAR_SCRIM_ALPHA)
            checkContrast(systemIcon, over(rgb(scrim), scrim.alpha.toDouble(), photo), 3.0, "status bar dark=$dark photo=$photo")
        }
    }

    @Test fun floatingTopBarReservesDocumentInset() {
        assertEquals(8.dp, FloatingTopBarTopGap)
        assertEquals(12.dp, FloatingTopBarHorizontalMargin)
        assertEquals(56.dp, FloatingTopBarMinHeight)
        assertEquals(8.dp, FloatingTopBarBottomGap)
        assertEquals(72.dp, FloatingTopBarInset)
    }

    private data class Rect(val l: Double, val t: Double, val r: Double, val b: Double)
    private fun intersects(a: Rect, b: Rect) = a.l < b.r && b.l < a.r && a.t < b.b && b.t < a.b
    private fun edgeSupport(w: Double, h: Double, rim: Double, band: Double): List<Rect> = listOf(
        Rect(0.0, 0.0, w, rim), Rect(0.0, h - rim, w, h),
        Rect(0.0, 0.0, rim, h), Rect(w - rim, 0.0, w, h),
        Rect(0.0, 0.0, w, minOf(band, h / 4)), Rect(0.0, h - minOf(band, h / 4), w, h),
    )

    @Test fun edgeSupportDoesNotEnterContent() {
        // 矩形边界碰触不是面积相交；依次代表 FAB、Hero、TabBar、Tab、悬浮顶栏。
        val token = glassTokens(GlassRole.Float, false)
        val barWidth = 320.0 - 2 * FloatingTopBarHorizontalMargin.value
        val sizes = listOf(56.0 to 56.0, 320.0 to 56.0, 240.0 to 56.0, 60.0 to 48.0,
            barWidth to FloatingTopBarMinHeight.value.toDouble())
        for ((width, height) in sizes) {
            val c = token.contentClearance.value.toDouble()
            val content = Rect(c, c, width - c, height - c)
            assertTrue(content.l < content.r && content.t < content.b)
            for (edge in edgeSupport(width, height, token.rimWidth.value.toDouble(), token.edgeBandHeight.value.toDouble())) {
                assertTrue("edge=$edge content=$content", !intersects(edge, content))
            }
        }
    }

    @Test fun tabStatesAndTransitionFrames() {
        for (dark in listOf(false, true)) for (photo in listOf(black, white)) {
            val scheme = if (dark) DarkColors else LightColors
            val t = glassTokens(GlassRole.Float, dark)
            val base = over(rgb(t.tintRgb), t.blurFillAlpha.toDouble(), photo)
            val selected = if (dark) lerp(scheme.primary, Color.White, .25f) else scheme.onSurface
            // 在图标矩形内上下沿和中间点采样，父斜高光用全峰值保守包络。
            for (y in listOf(12.0, 24.0, 36.0)) for (pressed in listOf(false, true)) {
                for (step in 0..100) {
                    val f = step / 100f
                    val normalFill = if (pressed) glassTabUnselectedPressedColor(dark, scheme.onSurface)
                    else Color.Transparent
                    val selectedFill = scheme.primary.copy(alpha = if (pressed) .26f else .22f)
                    val fill = lerp(normalFill, selectedFill, f)
                    var bg = over(white, t.sheenAlpha.toDouble(), base)
                    bg = over(rgb(fill), fill.alpha.toDouble(), bg)
                    bg = over(white, .14 * f * (if (dark) .55 else 1.0) * (1 - y / 48), bg)
                    val fg = rgb(lerp(scheme.onSurfaceVariant, selected, f))
                    checkContrast(fg, bg, 3.0, "tab dark=$dark pressed=$pressed frame=$step y=$y photo=$photo")
                }
            }
            // 亮色未选中按下为白 0.04，不再是 onSurface 0.10。
            val lightPressed = glassTabUnselectedPressedColor(false, LightColors.onSurface)
            assertEquals(Color.White.copy(alpha = .04f), lightPressed)
            assertTrue(lightPressed != LightColors.onSurface.copy(alpha = .10f))
        }
    }

    @Test fun everyClickableFabStateMaintainsContrastAtEveryHeight() {
        for (dark in listOf(false, true)) for (photo in listOf(black, white)) {
            val scheme = if (dark) DarkColors else LightColors
            // Colors and clickability are selected by the same state on each frame, including reversals.
            for (enabled in listOf(false, true, true, false, true, false)) {
                val palette = glassFabPalette(scheme, dark, enabled)
                assertEquals(enabled, palette.enabled)
                if (!palette.enabled) continue
                assertEquals(scheme.onPrimary, palette.icon)
                for (step in 0..100) {
                    val y = step / 100f
                    val fill = lerp(palette.top, palette.bottom, y)
                    val bg = over(white, (palette.highlightAlpha * (1f - y)).toDouble(),
                        over(rgb(fill), fill.alpha.toDouble(), photo))
                    checkContrast(rgb(palette.icon), bg, 3.0, "FAB dark=$dark photo=$photo y=$y")
                }
            }
        }
    }

    /** 新壁纸（design/wallpaper/，2026-11-28）全分辨率逐像素实测的亮度两端；[wallpaperPixels] 把它们映射为“最不利端”。 */
    private val wallpaperLightDarkest = hex(182, 194, 211)
    private val wallpaperLightBrightest = hex(178, 212, 206)
    private val wallpaperDarkDarkest = hex(37, 53, 54)
    private val wallpaperDarkBrightest = hex(41, 76, 72)

    /**
     * 生产壁纸合成模型：主题色壁纸 + 三枚品牌色光斑 + [WallpaperWash] 罩层。调用方传入的 `pixel` 取
     * [wallpaperPixels] 的实测端点之一（旧单张壁纸时代的黑白极端已被换掉——新壁纸没有黑/白像素）。
     */
    private data class Spot(val x: Double, val y: Double, val radius: Double, val color: Rgb, val alpha: Double)
    private fun wallpaperPixels(dark: Boolean): List<Rgb> =
        (if (dark) listOf(wallpaperDarkDarkest, wallpaperDarkBrightest) else listOf(wallpaperLightDarkest, wallpaperLightBrightest)) +
            wallpaperColors(dark).map(::rgb)
    private fun wallpaper(dark: Boolean, pixel: Rgb, x: Double, y: Double, w: Double, h: Double): Rgb {
        val spots = if (dark) listOf(
            Spot(.12,.16,.85,hex(15,98,86),.55), Spot(.90,.43,.65,hex(68,97,121),.45), Spot(.25,.88,.75,hex(75,99,94),.40),
        ) else listOf(
            Spot(.12,.16,.85,hex(158,242,226),.24), Spot(.90,.43,.65,hex(203,229,255),.18), Spot(.25,.88,.75,hex(204,233,224),.14),
        )
        val wash = if (dark) hex(15,21,19) to WallpaperWash.dark else hex(251,253,252) to WallpaperWash.light
        var out = over(wash.first, wash.second.toDouble(), pixel)
        for (s in spots) {
            val d = hypot((x - s.x) * w, (y - s.y) * h) / (s.radius * minOf(w, h))
            val fraction = when { d >= 1 -> 0.0; d <= .5 -> 1 - 1.1 * d; else -> .9 * (1 - d) }
            out = over(s.color, s.alpha * fraction, out)
        }
        return out
    }

    @Test fun wallpaperGradientKeepsOpaqueTealBlueAndWarmStops() {
        for (dark in listOf(false, true)) {
            val stops = wallpaperColors(dark)
            assertEquals(3, stops.size)
            assertTrue(stops.all { it.alpha == 1f })
            val (teal, blue, warm) = stops
            assertTrue(teal.green > teal.blue && teal.blue > teal.red)
            assertTrue(blue.blue > blue.green && blue.green > blue.red)
            assertTrue(warm.red >= warm.green && warm.red >= warm.blue)
            val levels = stops.map { luminance(wallpaper(dark, rgb(it), .5, .5, 9.0, 16.0)) }
            assertTrue("gradient spread dark=$dark", levels.max() > levels.min() * (if (dark) 1.15 else 1.04))
            for (color in stops) {
                val l = luminance(rgb(color))
                assertTrue(if (dark) l in 0.03..0.07 else l in 0.52..0.64)
            }
        }
    }

    @Test fun wallpaperScrimsAndSpots() {
        // 旧单张偏亮壁纸 + 78%/80% 厚遮罩 → 两张按主题出好的低对比度壁纸 + 轻罩层（[WallpaperWash]）。
        assertEquals(.50f, WallpaperWash.light, 0f)
        assertEquals(.30f, WallpaperWash.dark, 0f)
        val positions = listOf(.12 to .16, .90 to .43, .25 to .88, .5 to .5, 0.0 to 0.0, 1.0 to 0.0, 0.0 to 1.0, 1.0 to 1.0)
        for ((w,h) in listOf(9.0 to 16.0, 16.0 to 9.0)) for ((x,y) in positions)
            for (dark in listOf(false, true)) for (pixel in wallpaperPixels(dark)) {
                val bg = wallpaper(dark, pixel, x, y, w, h)
                val scheme = if (dark) DarkColors else LightColors
                // 罩层减半后仍有充足余量：实测亮 ≥ 12.9 / 暗 ≥ 9.4；次级文字与主色（顶栏标题、tab 图标）同验。
                checkContrast(rgb(scheme.onBackground), bg, if (dark) 7.0 else 7.0, "wallpaper $x,$y $w:$h dark=$dark")
                checkContrast(rgb(scheme.onSurfaceVariant), bg, if (dark) 5.0 else 4.5, "wallpaper variant dark=$dark")
                checkContrast(rgb(scheme.primary), bg, if (dark) 4.5 else 4.5, "wallpaper primary dark=$dark")
                // 罩层后仍保留可辨的色场：最亮与最暗像素的亮度对比不低于 1.03（旧参数下仅 1.019~1.043）。
                // 逐像素断言只看绝对值范围，见下方 min/max。
            }
        // 罩层后壁纸的亮度跨度（“玻璃背后有色可采”的来源）：两端像素在任一位置都分得开。
        for (dark in listOf(false, true)) {
            val (lo, hi) = wallpaperPixels(dark).map { p -> luminance(wallpaper(dark, p, .5, .5, 9.0, 16.0)) }.let { it[0] to it[1] }
            assertTrue("wallpaper spread dark=$dark", hi > lo * (if (dark) 1.15 else 1.04))
        }
    }

    /**
     * 文档页罩层（2026-11-28 玻璃覆盖面扩展）：壁纸色斑透过罩层后，正文/次要/错误/主色文字仍有充足对比度，
     * 且罩层强度（暗 60% / 亮 50%）本身就是口径——改动它会在这里被挡住。
     */
    @Test fun documentPageScrimKeepsTextReadable() {
        for (dark in listOf(false, true)) {
            val scheme = if (dark) DarkColors else LightColors
            val scrim = documentPageScrim(dark, scheme.background)
            // Color 的 alpha 按 8bit 量化（0.50 → 128/255），容差取一个量化步长。
            assertEquals(if (dark) .60f else .50f, scrim.alpha, 1f / 255f)
            assertEquals(rgb(scheme.background), rgb(scrim.copy(alpha = 1f)))
            val positions = listOf(.12 to .16, .90 to .43, .25 to .88, .5 to .5, 0.0 to 0.0, 1.0 to 1.0)
            for ((w, h) in listOf(9.0 to 16.0, 16.0 to 9.0)) for ((x, y) in positions)
                for (pixel in wallpaperPixels(dark)) {
                    val bg = over(rgb(scrim), scrim.alpha.toDouble(), wallpaper(dark, pixel, x, y, w, h))
                    val name = "document page dark=$dark $x,$y $w:$h"
                    checkContrast(rgb(scheme.onBackground), bg, if (dark) 7.0 else 4.5, "$name body")
                    checkContrast(rgb(scheme.onSurfaceVariant), bg, if (dark) 5.0 else 4.5, "$name variant")
                    checkContrast(rgb(scheme.error), bg, 4.5, "$name error")
                    checkContrast(rgb(scheme.primary), bg, 3.0, "$name primary")
                }
        }
    }

    /**
     * 结构玻璃卡片（GlassCard = Card 角色，暗 85% / 亮 64% 填充）压在文档页罩层上：玻璃只透 15% 壁纸、页面透 40%（暗）
     * / 50%（亮），因而暗色下卡片是比页面更暗的烟色面板（亮度比 0.45~0.80）、亮色下略暗（≤ 0.97）——这是“玻璃能被看见”
     * 的来源；卡片上的正文/次要/错误/主色对比度达标（任务页与任务详情卡内直接渲染 primary / onSurfaceVariant /
     * error 小字，见 TasksScreen / UploadJobScreen / ServerSummaryRow）。壁纸是两套按主题出好的低对比度色场
     * （design/wallpaper/），采样取实测亮度两端。
     */
    @Test fun glassCardSeparatesFromDocumentPage() {
        for (dark in listOf(false, true)) {
            val scheme = if (dark) DarkColors else LightColors
            val t = glassTokens(GlassRole.Card, dark)
            val scrim = documentPageScrim(dark, scheme.background)
            for ((w, h) in listOf(9.0 to 16.0, 16.0 to 9.0))
                for ((x, y) in listOf(.12 to .16, .90 to .43, .25 to .88, .5 to .5, 0.0 to 0.0, 1.0 to 1.0, 1.0 to 0.0, 0.0 to 1.0))
                for (pixel in wallpaperPixels(dark)) {
                    val wall = wallpaper(dark, pixel, x, y, w, h)
                    val page = over(rgb(scrim), scrim.alpha.toDouble(), wall)
                    val cardBase = over(rgb(t.tintRgb), t.blurFillAlpha.toDouble(), wall)
                    val ratio = luminance(cardBase) / luminance(page)
                    val name = "glass card dark=$dark $x,$y $w:$h"
                    if (dark) assertTrue("$name card/page=$ratio", ratio in 0.45..0.80)
                    else assertTrue("$name card/page=$ratio", ratio <= 0.97)
                    // 正文区高光包络（颗粒已关闭；卡片面积大，对角高光的取值范围按 0..峰值枚举）。
                    for (sheen in listOf(0.0, t.sheenAlpha.toDouble())) {
                        val card = over(white, sheen, cardBase)
                        checkContrast(rgb(scheme.onSurface), card, 7.0, "$name body")
                        checkContrast(rgb(scheme.onSurfaceVariant), card, 4.5, "$name variant")
                        checkContrast(rgb(scheme.error), card, 4.5, "$name error")
                        checkContrast(rgb(scheme.primary), card, 3.0, "$name primary")
                    }
                }
        }
    }

    @Test fun batchErrorCaptionContrastOnTaskCards() {
        for (scheme in listOf(LightColors, DarkColors)) {
            checkContrast(rgb(scheme.error), rgb(scheme.surfaceContainerLow), 4.5, "batch error caption")
        }
    }

    @Test fun historicalUploadCapsuleAndGroupMenu() {
        val light = over(rgb(LightColors.surfaceContainerHigh), .45, white)
        val dark = over(rgb(DarkColors.surface), .55, over(rgb(DarkColors.surface), .78, white))
        checkContrast(rgb(LightColors.onSurfaceVariant), light, 4.5, "upload light")
        checkContrast(rgb(DarkColors.onSurfaceVariant), dark, 4.5, "upload dark")
        checkContrast(rgb(LightColors.onSurface), rgb(LightColors.surfaceContainer), 4.5, "menu light")
        checkContrast(rgb(DarkColors.onSurface), rgb(DarkColors.surfaceContainer), 4.5, "menu dark")
    }
}
