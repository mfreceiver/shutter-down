// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 全屏查看器手势的纯数学（v0.1.5：滑动/拖动常导致图片位移、整屏闪动）。
 *
 * 根因（ViewerScreen.kt 旧实现）：detectTransformGestures 在缩放=1 时仍消费单指拖动，并把 pan 无边界地
 * 累加到 translation——图片被拖偏、HorizontalPager 拿不到水平滑动；再加上"按住超时即显示原图"的长按判定
 * 不看是否在拖动，拖动中途也会触发原图切换并把整页替换成"正在解码"占位文本（整屏闪动）。
 * 这里把"是否消费手势 / 平移边界 / 缩放中心"抽成纯函数，供 ViewerScreen.kt 的检测器调用并单测。
 */

internal const val VIEWER_MIN_SCALE = 1f
internal const val VIEWER_MAX_SCALE = 6f
internal const val VIEWER_DOUBLE_TAP_SCALE = 2.5f

/** 捏合过程中允许的"橡皮筋"缩放范围；松手后由 ViewerScreen 用 spring 回弹到 [VIEWER_MIN_SCALE, VIEWER_MAX_SCALE]。 */
internal const val VIEWER_OVERSHOOT_MIN_SCALE = 0.7f
internal const val VIEWER_OVERSHOOT_MAX_SCALE = 8f

/** 视为"已放大"的阈值：略大于 1 以免浮点误差让 1× 被当成放大。 */
private const val ZOOMED_EPSILON = 1.01f
private const val PAN_EDGE_EPSILON = 0.5f

internal data class ViewerSize(val width: Float, val height: Float)

/** 缩放与平移（平移单位 px，以视口中心为原点，graphicsLayer 绕中心缩放）。 */
internal data class ViewerTransform(val scale: Float = 1f, val x: Float = 0f, val y: Float = 0f)

internal fun isViewerZoomed(scale: Float): Boolean = scale > ZOOMED_EPSILON

/** ContentScale.Fit 下图片在视口内的显示尺寸；任一尺寸非正则按铺满视口处理（不放出 NaN）。 */
internal fun fitContentSize(view: ViewerSize, imageWidth: Int, imageHeight: Int): ViewerSize {
    if (imageWidth <= 0 || imageHeight <= 0 || view.width <= 0f || view.height <= 0f) return view
    val ratio = min(view.width / imageWidth, view.height / imageHeight)
    return ViewerSize(imageWidth * ratio, imageHeight * ratio)
}

/** 单轴允许的最大平移绝对值：缩放后内容超出视口的一半；内容不超出视口则为 0。 */
internal fun maxViewerPan(contentExtent: Float, viewExtent: Float, scale: Float): Float =
    max(0f, (contentExtent * scale - viewExtent) / 2f)

/**
 * 夹取缩放到 [1, 6] 并把平移约束到边界内；缩放回到 1× 时平移必为 0。
 * [allowOvershoot]=true（仅捏合进行中的渲染/累积用）把缩放范围放宽到 [0.7, 8]，松手后再夹回正常范围；
 * 缩放 <1 时内容小于视口，平移边界自然为 0。默认 false，保持既有语义。
 */
internal fun clampViewerTransform(
    t: ViewerTransform,
    view: ViewerSize,
    content: ViewerSize,
    allowOvershoot: Boolean = false,
): ViewerTransform {
    val scale = if (allowOvershoot) t.scale.coerceIn(VIEWER_OVERSHOOT_MIN_SCALE, VIEWER_OVERSHOOT_MAX_SCALE)
    else t.scale.coerceIn(VIEWER_MIN_SCALE, VIEWER_MAX_SCALE)
    val maxX = maxViewerPan(content.width, view.width, scale)
    val maxY = maxViewerPan(content.height, view.height, scale)
    return ViewerTransform(scale, clampPanAxis(t.x, maxX), clampPanAxis(t.y, maxY))
}

/** 无可平移空间时精确返回 +0（避免 -0f 使数据类相等比较失败）。 */
private fun clampPanAxis(value: Float, maxPan: Float): Float =
    if (maxPan <= 0f) 0f else value.coerceIn(-maxPan, maxPan)

/**
 * 一次捏合/平移增量后的新变换：缩放围绕触点（centroid，相对视口中心的坐标），
 * 即触点下的内容点在缩放前后保持原位，再叠加 pan，最后整体夹取。
 */
internal fun transformViewerBy(
    t: ViewerTransform,
    zoom: Float,
    panX: Float,
    panY: Float,
    centroidX: Float,
    centroidY: Float,
    view: ViewerSize,
    content: ViewerSize,
    allowOvershoot: Boolean = false,
): ViewerTransform {
    val newScale = if (allowOvershoot) (t.scale * zoom).coerceIn(VIEWER_OVERSHOOT_MIN_SCALE, VIEWER_OVERSHOOT_MAX_SCALE)
    else (t.scale * zoom).coerceIn(VIEWER_MIN_SCALE, VIEWER_MAX_SCALE)
    val ratio = if (t.scale == 0f) 1f else newScale / t.scale
    return clampViewerTransform(
        ViewerTransform(
            newScale,
            (t.x - centroidX) * ratio + centroidX + panX,
            (t.y - centroidY) * ratio + centroidY + panY,
        ),
        view, content, allowOvershoot,
    )
}

/** 两个变换的线性插值（动画驱动：双击放大/还原、重置缩放、松手回弹）。fraction 可略超出 [0,1]（spring 过冲）。 */
internal fun lerpViewerTransform(from: ViewerTransform, to: ViewerTransform, fraction: Float): ViewerTransform =
    ViewerTransform(
        from.scale + (to.scale - from.scale) * fraction,
        from.x + (to.x - from.x) * fraction,
        from.y + (to.y - from.y) * fraction,
    )

/** 双击：已放大则回到 1×，否则围绕点击点放大到 2.5×。tapX/tapY 相对视口中心。 */
internal fun doubleTapViewerTransform(
    t: ViewerTransform,
    tapX: Float,
    tapY: Float,
    view: ViewerSize,
    content: ViewerSize,
): ViewerTransform =
    if (isViewerZoomed(t.scale)) ViewerTransform()
    else transformViewerBy(t, VIEWER_DOUBLE_TAP_SCALE / t.scale, 0f, 0f, tapX, tapY, view, content)

/**
 * 本次手势增量是否应由图片消费（true）或让给外层 HorizontalPager（false）：
 * - 双指（捏合）总是消费；
 * - 单指且未放大（1×）：不消费，让 Pager 翻页——图片不得被拖动；
 * - 单指且已放大：只要任一轴在其 delta 方向上还能平移就消费（不按单帧主导轴判断，避免宽图只能横移时
 *   一个竖向主导帧被放行而丢帧/抖动）；仅当水平方向在该方向已贴边（或无可平移空间），并且水平分量占主导
 *   或竖向也无可平移空间时才放行，让水平拖动在图片边缘继续翻到相邻照片。
 */
internal fun shouldConsumeViewerGesture(
    scale: Float,
    pointerCount: Int,
    panX: Float,
    panY: Float,
    offsetX: Float,
    offsetY: Float,
    maxPanX: Float,
    maxPanY: Float,
): Boolean {
    if (pointerCount >= 2) return true
    if (!isViewerZoomed(scale)) return false
    val canX = canPanAlong(panX, offsetX, maxPanX)
    val canY = canPanAlong(panY, offsetY, maxPanY)
    if (canX) return true
    // 水平在该方向不能再平移：水平主导（或竖向也走不动）才放行给 Pager，否则竖向仍可平移则继续消费。
    return canY && abs(panX) < abs(panY)
}

private fun canPanAlong(delta: Float, offset: Float, maxPan: Float): Boolean =
    maxPan > 0f && ((delta > 0f && offset < maxPan - PAN_EDGE_EPSILON) || (delta < 0f && offset > -maxPan + PAN_EDGE_EPSILON))

/**
 * 长按查看原图是否仍成立：按住期间单指、未被他人消费、位移未超过触摸 slop。
 * 位移超过 slop（用户在拖动/翻页）或出现第二指（捏合）即取消，不得触发原图切换。
 */
internal fun isViewerLongPressStillValid(distanceFromDown: Float, touchSlop: Float, pressedCount: Int, consumed: Boolean): Boolean =
    pressedCount == 1 && !consumed && distanceFromDown <= touchSlop

/** 每轴独立判断，贴边时仍可沿另一轴滑行。速度单位为 px/s。 */
internal fun viewerFlingVelocity(
    velocity: Float, offset: Float, maxPan: Float, minimum: Int, maximum: Int,
): Int {
    if (!velocity.isFinite() || abs(velocity) <= minimum || !canPanAlong(velocity, offset, maxPan)) return 0
    return velocity.toInt().coerceIn(-maximum, maximum)
}
