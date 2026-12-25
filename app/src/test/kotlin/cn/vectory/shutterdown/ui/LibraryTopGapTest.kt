// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.1.5：图库 / 待上传两个网格顶栏到首个栏目标题的间距由同一常量控制且紧凑。 */
class LibraryTopGapTest {
    @Test fun `grid starts beneath the floating bar before applying its own gap`() {
        val statusBarInset = 24.dp
        assertEquals(64.dp, FloatingTopBarTopGap + FloatingTopBarMinHeight)
        assertEquals(statusBarInset + FloatingTopBarTopGap + FloatingTopBarMinHeight, libraryGridTopInset(statusBarInset))
        assertEquals(FloatingTopBarInset, libraryGridTopInset(0.dp) + FloatingTopBarBottomGap)
    }

    @Test fun `grid top gap is compact and first section header adds nothing on top`() {
        assertTrue(LIBRARY_GRID_TOP_GAP_DP in 4..12)
        assertEquals(0, sectionHeaderTopPaddingDp(isFirst = true, normalDp = 8))
        assertEquals(0, sectionHeaderTopPaddingDp(isFirst = true, normalDp = 12))
        assertEquals(8, sectionHeaderTopPaddingDp(isFirst = false, normalDp = 8))
        assertEquals(12, sectionHeaderTopPaddingDp(isFirst = false, normalDp = 12))
    }

    @Test fun `library and pending tabs reach the first header at the same distance`() {
        // 图库：contentPadding 顶部 + 首个分组标题（isFirst）；待上传：contentPadding 顶部 + 首个服务器标题（isFirst）。
        val library = LIBRARY_GRID_TOP_GAP_DP + sectionHeaderTopPaddingDp(true, 8)
        val pending = LIBRARY_GRID_TOP_GAP_DP + sectionHeaderTopPaddingDp(true, 12)
        assertEquals(library, pending)
    }
}
