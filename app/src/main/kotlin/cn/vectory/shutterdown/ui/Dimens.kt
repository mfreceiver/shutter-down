// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.ui.unit.dp

/**
 * 间距/布局 token：4 的倍数刻度 + 页面/网格语义常量。
 * 页面水平边距统一 [PageHorizontal]=16；网格四周 [GridEdge]=12、格间 [GridGutter]=8；
 * 网格底部为悬浮栏（GlassTabBar / GlassFab）预留 [FloatingBarReserve]=88。
 */
internal object Dimens {
    val xs4 = 4.dp
    val s8 = 8.dp
    val m12 = 12.dp
    val l16 = 16.dp
    val xl24 = 24.dp

    val PageHorizontal = 16.dp
    val GridGutter = 8.dp
    val GridEdge = 12.dp
    val FloatingBarReserve = 88.dp
}
