// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.1.5 全屏查看器：手势消费判定、平移夹取、缩放中心、长按有效性（纯函数）。 */
class ViewerGesturesTest {
    private val view = ViewerSize(1000f, 2000f)
    // 4:3 横图在 1000x2000 视口里 Fit：宽 1000、高 750。
    private val content = fitContentSize(view, 4000, 3000)

    @Test fun `fit size keeps aspect and never overflows view`() {
        assertEquals(ViewerSize(1000f, 750f), content)
        assertEquals(ViewerSize(1000f, 2000f), fitContentSize(view, 500, 1000))
        assertEquals(view, fitContentSize(view, 0, 0)) // 未知尺寸不产出 NaN
    }

    @Test fun `single finger at 1x is never consumed so the pager can scroll`() {
        assertFalse(shouldConsumeViewerGesture(1f, 1, 30f, 2f, 0f, 0f, 0f, 0f))
        assertFalse(shouldConsumeViewerGesture(1.005f, 1, -30f, 40f, 0f, 0f, 0f, 0f))
    }

    @Test fun `two finger pinch is always consumed`() {
        assertTrue(shouldConsumeViewerGesture(1f, 2, 0f, 0f, 0f, 0f, 0f, 0f))
        assertTrue(shouldConsumeViewerGesture(3f, 2, 5f, 0f, 500f, 0f, 500f, 0f))
    }

    @Test fun `zoomed single finger pans inside bounds and yields at the horizontal edge`() {
        // 放大 2×：x 轴最大平移 = (1000*2-1000)/2 = 500。
        assertTrue(shouldConsumeViewerGesture(2f, 1, 20f, 3f, 0f, 0f, 500f, 100f))
        assertTrue(shouldConsumeViewerGesture(2f, 1, -20f, 3f, 100f, 0f, 500f, 100f))
        // 已贴右边缘继续向右拖：放行给 Pager（翻到上一张），反向仍消费。
        assertFalse(shouldConsumeViewerGesture(2f, 1, 20f, 3f, 500f, 0f, 500f, 100f))
        assertTrue(shouldConsumeViewerGesture(2f, 1, -20f, 3f, 500f, 0f, 500f, 100f))
        // 该轴没有可平移空间（竖图放大后仍窄于视口）同样放行。
        assertFalse(shouldConsumeViewerGesture(1.5f, 1, 20f, 3f, 0f, 0f, 0f, 100f))
        // 竖向主导且竖向可平移：消费；竖向已贴边且水平也贴边：放行。
        assertTrue(shouldConsumeViewerGesture(2f, 1, 3f, 20f, 500f, 0f, 500f, 100f))
        assertFalse(shouldConsumeViewerGesture(2f, 1, 3f, 20f, 500f, 100f, 500f, 100f))
    }

    @Test fun `wide image that only pans horizontally keeps vertical dominant frames`() {
        // 宽图放大后竖向无可平移空间（maxPanY=0），只能横移：竖向主导帧（带少量横向分量）也不放行，不丢帧。
        assertTrue(shouldConsumeViewerGesture(2f, 1, 4f, 30f, 0f, 0f, 500f, 0f))
        assertTrue(shouldConsumeViewerGesture(2f, 1, -4f, -30f, 100f, 0f, 500f, 0f))
        // 水平已贴边时，水平主导帧放行给 Pager（翻页）。
        assertFalse(shouldConsumeViewerGesture(2f, 1, 30f, 4f, 500f, 0f, 500f, 0f))
        assertFalse(shouldConsumeViewerGesture(2f, 1, -30f, 4f, -500f, 0f, 500f, 0f))
        // 水平贴边但竖向仍能平移：竖向主导消费、水平主导放行。
        assertTrue(shouldConsumeViewerGesture(2f, 1, 4f, 30f, 500f, 0f, 500f, 100f))
        assertFalse(shouldConsumeViewerGesture(2f, 1, 30f, 4f, 500f, 0f, 500f, 100f))
        // 水平贴边且竖向无空间：竖向主导也放行（没有任何可平移处）。
        assertFalse(shouldConsumeViewerGesture(2f, 1, 4f, 30f, 500f, 0f, 500f, 0f))
    }

    @Test fun `max pan is half the overflow and zero when content fits`() {
        assertEquals(500f, maxViewerPan(1000f, 1000f, 2f))
        assertEquals(0f, maxViewerPan(750f, 2000f, 2f)) // 750*2 < 2000
        assertEquals(0f, maxViewerPan(1000f, 1000f, 1f))
    }

    @Test fun `clamp bounds pan and scale and zeroes pan at 1x`() {
        val clamped = clampViewerTransform(ViewerTransform(2f, 9999f, -9999f), view, content)
        assertEquals(2f, clamped.scale)
        assertEquals(500f, clamped.x)
        assertEquals(0f, clamped.y) // 横图 750*2=1500 < 2000：竖向不能平移
        assertEquals(ViewerTransform(1f, 0f, 0f), clampViewerTransform(ViewerTransform(1f, 300f, 300f), view, content))
        assertEquals(VIEWER_MAX_SCALE, clampViewerTransform(ViewerTransform(99f), view, content).scale)
        assertEquals(1f, clampViewerTransform(ViewerTransform(0.2f), view, content).scale)
    }

    @Test fun `pan accumulates then is clamped while pinch keeps the focal point`() {
        // 1× 放大到 2× 围绕触点 (200, 0)：x = (0-200)*2+200 = -200，在边界 500 内。
        val zoomed = transformViewerBy(ViewerTransform(), 2f, 0f, 0f, 200f, 0f, view, content)
        assertEquals(2f, zoomed.scale)
        assertEquals(-200f, zoomed.x)
        // 继续拖动超出边界被夹取。
        val panned = transformViewerBy(zoomed, 1f, -10000f, 50f, 0f, 0f, view, content)
        assertEquals(-500f, panned.x)
        assertEquals(0f, panned.y)
        // 缩回 1× 后平移归零。
        val back = transformViewerBy(panned, 0.1f, 0f, 0f, 0f, 0f, view, content)
        assertEquals(ViewerTransform(1f, 0f, 0f), back)
    }

    @Test fun `overshoot clamp relaxes scale range but keeps default semantics`() {
        assertEquals(VIEWER_OVERSHOOT_MIN_SCALE, clampViewerTransform(ViewerTransform(0.2f), view, content, allowOvershoot = true).scale)
        assertEquals(VIEWER_OVERSHOOT_MAX_SCALE, clampViewerTransform(ViewerTransform(99f), view, content, allowOvershoot = true).scale)
        assertEquals(0.85f, clampViewerTransform(ViewerTransform(0.85f, 300f, 300f), view, content, allowOvershoot = true).scale)
        // 缩小到 <1 时内容小于视口，平移必为 0。
        val small = clampViewerTransform(ViewerTransform(0.85f, 300f, 300f), view, content, allowOvershoot = true)
        assertEquals(0f, small.x)
        assertEquals(0f, small.y)
        // 默认（不越界）语义不变；松手后的回弹目标正是默认夹取。
        assertEquals(1f, clampViewerTransform(ViewerTransform(0.85f), view, content).scale)
        assertEquals(VIEWER_MAX_SCALE, clampViewerTransform(ViewerTransform(7f), view, content).scale)
    }

    @Test fun `pinch with overshoot can exceed 6x and shrink below 1x`() {
        val over = transformViewerBy(ViewerTransform(5f), 1.5f, 0f, 0f, 0f, 0f, view, content, allowOvershoot = true)
        assertEquals(7.5f, over.scale)
        val under = transformViewerBy(ViewerTransform(), 0.8f, 0f, 0f, 0f, 0f, view, content, allowOvershoot = true)
        assertEquals(0.8f, under.scale)
        // 同样输入不开越界则夹在 [1, 6]。
        assertEquals(1f, transformViewerBy(ViewerTransform(), 0.8f, 0f, 0f, 0f, 0f, view, content).scale)
    }

    @Test fun `lerp interpolates scale and translation linearly`() {
        val a = ViewerTransform(1f, 0f, 0f)
        val b = ViewerTransform(3f, 100f, -50f)
        assertEquals(a, lerpViewerTransform(a, b, 0f))
        assertEquals(b, lerpViewerTransform(a, b, 1f))
        assertEquals(ViewerTransform(2f, 50f, -25f), lerpViewerTransform(a, b, 0.5f))
    }

    @Test fun `double tap toggles between 1x and 2_5x`() {
        val zoomed = doubleTapViewerTransform(ViewerTransform(), 100f, 0f, view, content)
        assertEquals(VIEWER_DOUBLE_TAP_SCALE, zoomed.scale)
        assertTrue(isViewerZoomed(zoomed.scale))
        assertEquals(ViewerTransform(), doubleTapViewerTransform(zoomed, 0f, 0f, view, content))
        // 边缘点击放大后平移仍在边界内。
        val edge = doubleTapViewerTransform(ViewerTransform(), -500f, 0f, view, content)
        assertTrue(edge.x <= maxViewerPan(content.width, view.width, edge.scale))
    }

    @Test fun `long press is cancelled by movement second finger or consumption`() {
        assertTrue(isViewerLongPressStillValid(2f, 8f, 1, false))
        assertFalse(isViewerLongPressStillValid(20f, 8f, 1, false)) // 拖动中不触发原图
        assertFalse(isViewerLongPressStillValid(0f, 8f, 2, false))
        assertFalse(isViewerLongPressStillValid(0f, 8f, 1, true))
        assertFalse(isViewerLongPressStillValid(0f, 8f, 0, false))
    }

    @Test fun flingRespectsPlatformSpeedsAndAvailableSpace() {
        fun speed(v: Float, x: Float) = viewerFlingVelocity(v, x, 100f, 50, 8000)
        assertEquals(0, speed(50f, 0f))
        assertEquals(0, speed(-500f, -100f))
        assertEquals(8000, speed(9000f, -100f))
        assertEquals(-8000, speed(-9000f, 100f))
        assertEquals(0, speed(Float.NaN, 0f))
    }
}
