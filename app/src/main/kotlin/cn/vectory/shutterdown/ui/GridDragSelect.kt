// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * 长按后滑动连续选择的指针检测（2026-11-04）。
 *
 * 为什么不用 detectDragGesturesAfterLongPress：格子自带点击/长按手势时，子节点在自己的长按触发后
 * 会消费事件，父节点的拖动检测随即取消，松手时子节点 onClick 也会误触发。这里全程在 Initial 通道
 * （先于子节点）观察：长按超时前不消费任何事件（点击、列表滚动、多指缩放均不受影响）；超时且
 * [onLongPress] 接受（落在照片格上）后，才消费该指针的后续全部事件，使子节点点击被取消、
 * 网格不再滚动，由 [onDrag] 收到手指位置，抬起/取消时 [onEnd]。
 */
internal suspend fun PointerInputScope.detectLongPressDragSelect(
    onLongPress: (Offset) -> Boolean,
    onDrag: (Offset) -> Unit,
    onEnd: () -> Unit,
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val slop = viewConfiguration.touchSlop
        val cancelled = withTimeoutOrNull<Boolean>(viewConfiguration.longPressTimeoutMillis) {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull true
                if (change.changedToUpIgnoreConsumed() || change.isConsumed) return@withTimeoutOrNull true
                if (event.changes.count { it.pressed } > 1) return@withTimeoutOrNull true
                if ((change.position - down.position).getDistance() > slop) return@withTimeoutOrNull true
            }
            @Suppress("UNREACHABLE_CODE")
            false
        }
        // cancelled == null：超时仍按住且未移动 = 长按；true = 抬起/移动/多指/被消费，按普通手势处理。
        if (cancelled != null) return@awaitEachGesture
        if (!onLongPress(down.position)) return@awaitEachGesture
        down.consume()
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                event.changes.forEach { it.consume() }
                if (change.changedToUpIgnoreConsumed() || !change.pressed) break
                onDrag(change.position)
            }
        } finally {
            onEnd()
        }
    }
}

/** LazyVerticalGrid 的 item offset 已按 RTL 镜像列位置，放置时再加物理左侧和顶部内边距。 */
internal fun gridItemPosition(
    position: Offset,
    contentPadding: PaddingValues,
    layoutDirection: LayoutDirection,
    density: Density,
): Offset = with(density) {
    Offset(
        x = position.x - contentPadding.calculateLeftPadding(layoutDirection).roundToPx(),
        y = position.y - contentPadding.calculateTopPadding().roundToPx(),
    )
}

private class DragSelectSession<K> {
    var anchorId: K? = null
    var base: Set<K> = emptySet()
    var add: Boolean = true
    var lastPosition: Offset = Offset.Zero
}

/** 按布局坐标命中照片格，落在组头、间隙或空白处返回 null。 */
@Suppress("UNCHECKED_CAST")
internal fun <K : Any> itemKeyAt(
    position: Offset,
    itemOffset: IntOffset,
    itemSize: IntSize,
    itemKey: Any,
    orderSet: Set<K>,
): K? {
    val inside = position.x >= itemOffset.x && position.x < itemOffset.x + itemSize.width &&
        position.y >= itemOffset.y && position.y < itemOffset.y + itemSize.height
    return if (inside && (orderSet as Set<Any>).contains(itemKey)) itemKey as K else null
}

/**
 * 通用"长按后滑动连续选择"（2026-11-08 泛化，导入来源浏览页 SourceBrowserScreen 复用）。
 * 与图库行为一致：长按某格 → 以该格原选中态为基准（未选中则拖过的格子加入、已选中则取消）；手指拖过的
 * 范围按阅读顺序 [order] 在锚点与当前格之间连续生效，回退即恢复；拖到网格上/下边缘自动滚动。
 * 长按超时前不消费任何事件，故纵向滚动与点选照常可用（见 [detectLongPressDragSelect]）。
 *
 * [selected] 为 null 表示尚未进入选取态：长按时调用 [onEnter]（图库用，把 order 冻结为 universe）；
 * 非 null 时直接以其为基准。[onSetSelected] 整体替换选中集。
 */
@Composable
internal fun <K : Any> Modifier.dragSelectGridOf(
    gridState: LazyGridState,
    contentPadding: PaddingValues,
    order: List<K>,
    selected: Set<K>?,
    onEnter: (order: List<K>, anchor: K) -> Unit,
    onSetSelected: (Set<K>) -> Unit,
): Modifier {
    val currentOrder by rememberUpdatedState(order)
    // 命中判断用哈希集合（order 变化才重算），拖动中每次指针移动 O(1)。
    val currentOrderSet by rememberUpdatedState(remember(order) { order.toHashSet() })
    val currentSelected by rememberUpdatedState(selected)
    val currentOnEnter by rememberUpdatedState(onEnter)
    val currentOnSetSelected by rememberUpdatedState(onSetSelected)
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val toItemPosition by rememberUpdatedState<(Offset) -> Offset> { position ->
        gridItemPosition(position, contentPadding, layoutDirection, density)
    }
    val session = remember { DragSelectSession<K>() }
    var dragging by remember { mutableStateOf(false) }

    fun selectableKeyAt(position: Offset): K? {
        val itemPosition = toItemPosition(position)
        val orderSet = currentOrderSet
        return gridState.layoutInfo.visibleItemsInfo.firstNotNullOfOrNull { item ->
            itemKeyAt(itemPosition, item.offset, item.size, item.key, orderSet)
        }
    }

    fun apply(position: Offset) {
        session.lastPosition = position
        val id = selectableKeyAt(position) ?: return
        val anchor = session.anchorId ?: return
        currentOnSetSelected(applyDragRange(session.base, dragSelectRange(currentOrder, anchor, id), session.add))
    }

    LaunchedEffect(dragging) {
        if (!dragging) return@LaunchedEffect
        val zone = with(density) { 72.dp.toPx() }
        val maxStep = with(density) { 24.dp.toPx() }
        while (true) {
            withFrameNanos { }
            val step = dragAutoScrollStep(
                session.lastPosition.y, gridState.layoutInfo.viewportSize.height.toFloat(), zone, maxStep,
            )
            if (step != 0f) {
                gridState.scrollBy(step)
                apply(session.lastPosition)
            }
        }
    }

    return pointerInput(Unit) {
        detectLongPressDragSelect(
            onLongPress = { position ->
                val id = selectableKeyAt(position) ?: return@detectLongPressDragSelect false
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                val sel = currentSelected
                session.anchorId = id
                session.lastPosition = position
                if (sel == null) {
                    currentOnEnter(currentOrder, id)
                    session.base = setOf(id)
                    session.add = true
                } else {
                    session.base = sel
                    session.add = id !in sel
                    currentOnSetSelected(applyDragRange(session.base, listOf(id), session.add))
                }
                dragging = true
                true
            },
            onDrag = { apply(it) },
            onEnd = { dragging = false },
        )
    }
}

/** 图库用的薄封装：选取态由 [LibraryViewModel] 持有（String 照片 id，冻结 universe）。 */
@Composable
internal fun Modifier.dragSelectGrid(
    gridState: LazyGridState,
    contentPadding: PaddingValues,
    order: List<String>,
    selection: SelectionState?,
    model: LibraryViewModel,
): Modifier = dragSelectGridOf(
    gridState = gridState,
    contentPadding = contentPadding,
    order = order,
    selected = selection?.selected,
    onEnter = { ids, anchor -> model.enterSelection(ids, anchor) },
    onSetSelected = { model.setSelected(it) },
)
