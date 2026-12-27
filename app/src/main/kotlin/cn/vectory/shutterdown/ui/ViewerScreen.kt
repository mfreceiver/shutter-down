// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.graphics.Bitmap
import android.view.ViewConfiguration
import android.widget.OverScroller
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Velocity
import kotlin.math.ceil
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.shape.CircleShape
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cn.vectory.shutterdown.core.*
import cn.vectory.shutterdown.platform.imaging.AndroidImageRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

internal const val OriginalBadgeScrimAlpha = 0.6f

/**
 * S6 Viewer: zoomable view with pinch zoom 1–6×, double-tap toggle 1×↔2.5×, and press-and-hold to
 * inspect the imported original (2026-11-04: the overlaid 「查看原图」button was removed as meaningless).
 * The original (4096) decode is ON DEMAND: it only starts after the first long-press for this file and is cached as a single instance while this photo is
 * shown; the effective layer (≤1600) is the default decode. Decode failure shows a placeholder and never
 * touches the original file. Size is decided by the caller — the fullscreen pager passes fillMaxSize.
 *
 * v0.1.5：手势只在"确有必要"时消费——1× 单指拖动让给外层 HorizontalPager；放大后平移被边界夹取，
 * 贴边时水平拖动放行以继续翻页（纯函数见 ViewerGestures.kt）。长按只在原地按住（不拖动、单指）时触发；
 * 原图解码期间继续显示有效版本并以小角标提示，绝不再把整页换成占位文本（整屏闪动的第二个根因）。
 */
@Composable
internal fun PhotoViewer(
    effectiveFile: File,
    originalFile: File,
    modifier: Modifier = Modifier,
    /**
     * 单击照片回调（2026-11-16 查看器隐藏 chrome）：与双击缩放共用同一个 detectTapGestures——
     * onDoubleTap 非空时该检测器自动等双击窗口（doubleTapTimeoutMillis）超时才回调 onTap，
     * 因此单击与双击/捏合/长按（后者在独立 pointerInput）互不误触。null = 不响应单击。
     */
    onSingleTap: (() -> Unit)? = null,
    toolbarActionLabel: String? = null,
) {
    var showingOriginalWhilePressed by remember(effectiveFile.path) { mutableStateOf(false) }
    var showingOriginalFromAccessibility by remember(effectiveFile.path) { mutableStateOf(false) }
    val showOriginal = showingOriginalWhilePressed || showingOriginalFromAccessibility
    // 原图解码按需触发（长按首次请求后锁存），只缓存当前这一张。
    var originalRequested by remember(effectiveFile.path) { mutableStateOf(false) }
    var transform by remember(effectiveFile.path) { mutableStateOf(ViewerTransform()) }
    var viewSize by remember { mutableStateOf(ViewerSize(0f, 0f)) }
    val latestOnSingleTap by rememberUpdatedState(onSingleTap)
    val context = LocalContext.current
    val config = remember(context) { ViewConfiguration.get(context) }
    // 手势动画（双击、回弹、惯性平移）：同一时刻只有一个动画；新手势/换照片即取消。
    val animScope = rememberCoroutineScope()
    val animJob = remember(effectiveFile.path) { arrayOfNulls<Job>(1) }
    DisposableEffect(effectiveFile.path) { onDispose { animJob[0]?.cancel() } }
    fun animateTransform(from: ViewerTransform, to: ViewerTransform, spec: androidx.compose.animation.core.AnimationSpec<Float>) {
        animJob[0]?.cancel()
        animJob[0] = animScope.launch {
            Animatable(0f).animateTo(1f, spec) { transform = lerpViewerTransform(from, to, value) }
            transform = to
        }
    }
    // 原图查看走更大解码预算；有效版本走常规预览。
    val effective by producePreview(effectiveFile, maxEdge = 1600)
    val original by if (originalRequested) producePreview(originalFile, maxEdge = 4096)
        else remember { mutableStateOf(ViewerFrame()) }
    // 原图未就绪时继续显示有效版本（不换成占位文本）；就绪后才切到原图。
    val originalReady = showOriginal && original.bitmap != null
    val current = if (originalReady) original else effective
    // 2026-11-08（增加动画）：每张照片首帧解码完成后淡入（Medium 250ms），取代"加载文案→图片"的瞬跳；
    // 只在当前可显示的 bitmap 首次就绪时触发（按路径记忆；Animatable 已为 1 后 animateTo(1f) 是空操作，长按切原图、缩放不重放）。
    // 条件取 current.bitmap（有效版或原图任一可显示）而非 effective.bitmap：有效版解码失败而原图可用时 alpha 不能恒为 0。
    // graphicsLayer 在绘制阶段读取，不引起重组。
    val imageAlpha = remember(effectiveFile.path) { Animatable(0f) }
    val hasDisplayableBitmap = current.bitmap != null
    LaunchedEffect(effectiveFile.path, hasDisplayableBitmap) {
        if (hasDisplayableBitmap) imageAlpha.animateTo(1f, Motion.medium())
    }

    // 2026-11-04：背景用应用常规背景色（由 PhotoViewerScreen 提供），图片水平垂直居中（Fit）。
    Box(
        modifier.clipToBounds()
            .onSizeChanged { viewSize = ViewerSize(it.width.toFloat(), it.height.toFloat()) }
            .semantics(mergeDescendants = true) {
                customActions = buildList {
                    if (toolbarActionLabel != null && onSingleTap != null) {
                        add(CustomAccessibilityAction(toolbarActionLabel) { onSingleTap(); true })
                    }
                    val image = current.bitmap
                    if (image != null) {
                        add(CustomAccessibilityAction(if (isViewerZoomed(transform.scale)) "恢复原始缩放" else "放大照片") {
                            val content = fitContentSize(viewSize, image.width, image.height)
                            val from = clampViewerTransform(transform, viewSize, content)
                            val to = doubleTapViewerTransform(from, 0f, 0f, viewSize, content)
                            animateTransform(from, to, Motion.medium())
                            true
                        })
                    }
                    add(CustomAccessibilityAction(if (showingOriginalFromAccessibility) "返回有效版本" else "查看原图") {
                        originalRequested = true
                        showingOriginalFromAccessibility = !showingOriginalFromAccessibility
                        true
                    })
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val image = current.bitmap
        if (image == null) {
            if (current.problem != null) Text(
                current.problem,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onBackground,
            )
            else LoadingState("正在加载…")
        } else {
            val imageBitmap = remember(image) { image.asImageBitmap() }
            Image(imageBitmap, if (originalReady) "导入原图" else "有效版本预览",
                Modifier.fillMaxSize()
                    // 双击 1×↔2.5×（围绕点击点），Medium 250ms 动画过渡
                    .pointerInput(effectiveFile.path, image) {
                        detectTapGestures(
                            onTap = { latestOnSingleTap?.invoke() },
                            onDoubleTap = { tap ->
                                val currentSize = viewSize
                                val content = fitContentSize(currentSize, image.width, image.height)
                                val from = clampViewerTransform(transform, currentSize, content, allowOvershoot = true)
                                val to = doubleTapViewerTransform(
                                    clampViewerTransform(transform, currentSize, content),
                                    tap.x - size.width / 2f, tap.y - size.height / 2f, currentSize, content)
                                animateTransform(from, to, Motion.medium())
                            },
                        )
                    }
                    // 捏合缩放 1–6×、放大后受边界约束的平移；1× 单指拖动不消费，交给 Pager
                    .pointerInput(effectiveFile.path, image) {
                        detectViewerTransform(
                            current = { transform },
                            viewSize = { viewSize },
                            imageWidth = image.width,
                            imageHeight = image.height,
                            onTransform = { transform = it },
                            onGestureStart = {
                                val running = animJob[0]?.isActive == true
                                animJob[0]?.cancel()
                                running
                            },
                            onGestureEnd = { velocity ->
                                // 捏合越界松手：spring 回弹到 [1,6]×。
                                val currentSize = viewSize
                                val content = fitContentSize(currentSize, image.width, image.height)
                                val from = clampViewerTransform(transform, currentSize, content, allowOvershoot = true)
                                val to = clampViewerTransform(transform, currentSize, content)
                                if (from != to) {
                                    animateTransform(from, to, spring(stiffness = Spring.StiffnessMediumLow))
                                } else if (velocity != Velocity.Zero && isViewerZoomed(from.scale)) {
                                    animJob[0]?.cancel()
                                    animJob[0] = animScope.launch {
                                        flingViewer(OverScroller(context), config, from, currentSize, content, velocity) {
                                            if (viewSize == currentSize) transform = it
                                            else cancel()
                                        }
                                    }
                                }
                            },
                        )
                    }
                    // 长按查看原图，松开恢复；首次长按才触发 original 解码。拖动/多指不触发。
                    .pointerInput(effectiveFile.path, originalFile.path) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val slop = viewConfiguration.touchSlop
                            val longPressed = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    val valid = isViewerLongPressStillValid(
                                        distanceFromDown = (change.position - down.position).getDistance(),
                                        touchSlop = slop,
                                        pressedCount = event.changes.count { it.pressed },
                                        consumed = event.changes.any { it.isConsumed },
                                    ) && change.pressed
                                    if (!valid) break
                                }
                            } == null
                            if (longPressed) { // 按住期间显示原图；吞掉其余事件避免同时翻页/平移
                                originalRequested = true
                                showingOriginalWhilePressed = true
                                try {
                                    while (currentEvent.changes.any { it.pressed }) {
                                        val event = awaitPointerEvent()
                                        event.changes.forEach { if (it.positionChanged()) it.consume() }
                                    }
                                } finally { showingOriginalWhilePressed = false }
                            }
                        }
                    }
                    // 只在图层读取逐帧状态。切换原图时按实际宽高比重新限制平移。
                    .graphicsLayer {
                        val content = fitContentSize(viewSize, image.width, image.height)
                        val shown = clampViewerTransform(transform, viewSize, content, allowOvershoot = true)
                        alpha = imageAlpha.value
                        scaleX = shown.scale
                        scaleY = shown.scale
                        translationX = shown.x
                        translationY = shown.y
                    },
                contentScale = ContentScale.Fit)
        }
        // 角标加 scrim 底色（亮图上也可读），与图库徽章同款半透明胶囊 + 固定白字。
        // 2026-11-08：角标显隐淡入淡出（Short 150ms），长按/松开不再瞬跳。
        AnimatedVisibility(
            visible = showOriginal,
            modifier = Modifier.align(Alignment.BottomStart).padding(8.dp),
            enter = fadeIn(Motion.short()),
            exit = fadeOut(Motion.short()),
        ) { Surface(
            color = MaterialTheme.colorScheme.scrim.copy(alpha = OriginalBadgeScrimAlpha),
            contentColor = Color.White,
            shape = CircleShape,
        ) {
            Text(
                when {
                    original.bitmap != null -> "原图"
                    original.problem != null -> original.problem!!
                    else -> "正在解码原图…"
                },
                Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                style = MaterialTheme.typography.labelSmall,
            )
        } }
    }
}

/**
 * 缩放/平移检测：与 detectTransformGestures 的区别是只在 [shouldConsumeViewerGesture] 为真时应用并消费，
 * 平移经 [transformViewerBy] 夹取到边界内。未消费的单指拖动留给外层 Pager。
 * 注意：内层（本检测器）先于外层 Pager 收到事件，看不到 Pager 事后是否消费；它只能靠
 * [shouldConsumeViewerGesture] 预判是否放行，并在后续事件里若发现已被消费（isConsumed）则结束本轮手势。
 */
internal suspend fun PointerInputScope.detectViewerTransform(
    current: () -> ViewerTransform,
    viewSize: () -> ViewerSize,
    imageWidth: Int,
    imageHeight: Int,
    onTransform: (ViewerTransform) -> Unit,
    onGestureStart: () -> Boolean,
    onGestureEnd: (Velocity) -> Unit,
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val interrupted = onGestureStart()
        if (interrupted) down.consume()
        val tracker = VelocityTracker()
        tracker.addPointerInputChange(down)
        var singlePointer = true
        var dragging = false
        var consumedElsewhere: Boolean
        var zoomAcc = 1f
        var panAcc = Offset.Zero
        var pastSlop = interrupted
        val slop = viewConfiguration.touchSlop
        do {
            val event = awaitPointerEvent()
            consumedElsewhere = event.changes.any { it.isConsumed }
            if (!consumedElsewhere) {
                // 多指质心在抬指时会突变，整次捏合都不推算单指惯性。
                singlePointer = singlePointer && event.changes.singleOrNull()?.id == down.id
                if (singlePointer) tracker.addPointerInputChange(event.changes.single())
                val zoom = event.calculateZoom()
                var pan = event.calculatePan()
                if (!pastSlop) {
                    zoomAcc *= zoom
                    panAcc += pan
                    val zoomMotion = abs(1f - zoomAcc) * event.calculateCentroidSize(useCurrent = false)
                    val distance = panAcc.getDistance()
                    pastSlop = zoomMotion > slop || distance > slop
                    // 首帧仅应用越过触摸阈值的位移，避免慢拖起步时跳动。
                    if (pastSlop && singlePointer) pan = panAcc * (1f - slop / distance)
                }
                if (pastSlop && (zoom != 1f || pan != Offset.Zero)) {
                    val view = viewSize()
                    val content = fitContentSize(view, imageWidth, imageHeight)
                    val t = clampViewerTransform(current(), view, content, allowOvershoot = true)
                    val pointers = event.changes.count { it.pressed }
                    val consume = shouldConsumeViewerGesture(
                        scale = t.scale, pointerCount = pointers, panX = pan.x, panY = pan.y,
                        offsetX = t.x, offsetY = t.y,
                        maxPanX = maxViewerPan(content.width, view.width, t.scale),
                        maxPanY = maxViewerPan(content.height, view.height, t.scale),
                    )
                    dragging = consume && singlePointer
                    if (consume) {
                        // transformViewerBy 会再叠加 pan，缩放锚点应取移动前的质心。
                        val centroid = event.calculateCentroid(useCurrent = false)
                        val cx = if (centroid.isSpecified) centroid.x - size.width / 2f else 0f
                        val cy = if (centroid.isSpecified) centroid.y - size.height / 2f else 0f
                        onTransform(transformViewerBy(t, zoom, pan.x, pan.y, cx, cy, view, content, allowOvershoot = true))
                        event.changes.forEach { if (it.positionChanged()) it.consume() }
                    }
                }
            }
        } while (!consumedElsewhere && event.changes.any { it.pressed })
        val velocity = if (!consumedElsewhere && dragging && singlePointer) tracker.calculateVelocity()
            else Velocity.Zero
        onGestureEnd(velocity)
    }
}

/** 用相对位移保留拖动终点的小数像素。两个轴分别到边停下，新按下取消帧循环。 */
internal suspend fun flingViewer(
    scroller: OverScroller,
    config: ViewConfiguration,
    from: ViewerTransform,
    view: ViewerSize,
    content: ViewerSize,
    velocity: Velocity,
    onFrame: (ViewerTransform) -> Unit,
) {
    val maxX = maxViewerPan(content.width, view.width, from.scale)
    val maxY = maxViewerPan(content.height, view.height, from.scale)
    fun speed(v: Float, offset: Float, limit: Float) = viewerFlingVelocity(
        v, offset, limit, config.scaledMinimumFlingVelocity, config.scaledMaximumFlingVelocity,
    )
    val vx = speed(velocity.x, from.x, maxX)
    val vy = speed(velocity.y, from.y, maxY)
    if (vx == 0 && vy == 0) return
    scroller.fling(
        0, 0, vx, vy,
        -ceil(maxX + from.x).toInt(), ceil(maxX - from.x).toInt(),
        -ceil(maxY + from.y).toInt(), ceil(maxY - from.y).toInt(),
    )
    while (!scroller.isFinished) {
        withFrameNanos {
            if (scroller.computeScrollOffset()) {
                val next = from.copy(x = from.x + scroller.currX, y = from.y + scroller.currY)
                onFrame(clampViewerTransform(next, view, content))
            }
        }
    }
}

private data class ViewerFrame(val bitmap: Bitmap? = null, val problem: String? = null)

@Composable
private fun producePreview(file: File, maxEdge: Int): State<ViewerFrame> =
    // lastModified() 是磁盘 stat，按路径只取一次。
    produceState(ViewerFrame(), file.path, remember(file.path) { file.lastModified() }) {
        value = ViewerFrame()
        var owned: Bitmap? = null
        try {
            value = withContext(Dispatchers.IO) {
                when (val result = AndroidImageRenderer().preview(file, maxEdge = maxEdge)) {
                    is VaultResult.Success -> { owned = result.value; ViewerFrame(bitmap = result.value) }
                    is VaultResult.Unsupported -> ViewerFrame(problem = "无法预览此照片")
                    is VaultResult.NeedsValidation -> ViewerFrame(problem = "无法预览此照片")
                    is VaultResult.Rejected -> ViewerFrame(problem = "无法预览此照片")
                    is VaultResult.Failure -> ViewerFrame(problem = "解码失败")
                }
            }
            awaitCancellation()
        } finally { owned?.recycle() }
    }

