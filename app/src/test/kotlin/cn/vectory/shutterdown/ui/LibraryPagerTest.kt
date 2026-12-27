// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.LibraryView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 主界面三 tab 横向滑动页（HorizontalPager）与 [LibraryView] 双向同步的纯逻辑。 */
class LibraryPagerTest {
    @Test fun `page order matches bottom tab order and round-trips`() {
        assertEquals(listOf(LibraryView.HOME, LibraryView.LIBRARY, LibraryView.PENDING_UPLOAD), LIBRARY_PAGES)
        assertEquals(setOf(*LibraryView.values()), LIBRARY_PAGES.toSet()) // 每个 view 恰有一页
        for (view in LibraryView.values()) assertEquals(view, libraryPageToView(libraryViewToPage(view)))
        assertEquals(0, libraryViewToPage(LibraryView.HOME))
        assertEquals(2, libraryViewToPage(LibraryView.PENDING_UPLOAD))
    }

    @Test fun `out of range page is clamped`() {
        assertEquals(LibraryView.HOME, libraryPageToView(-3))
        assertEquals(LibraryView.PENDING_UPLOAD, libraryPageToView(9))
    }

    @Test fun `tab to pager scrolls only when pages differ`() {
        assertEquals(2, libraryPagerSyncTarget(LibraryView.PENDING_UPLOAD, currentPage = 0))
        assertEquals(0, libraryPagerSyncTarget(LibraryView.HOME, currentPage = 1))
        // 用户滑动已让 currentPage 与 view 一致时，不再触发反向动画
        for (view in LibraryView.values()) assertNull(libraryPagerSyncTarget(view, libraryViewToPage(view)))
    }

    @Test fun `tab to pager snaps when cancelled animation left pager between pages`() {
        // 动画被新 tab 点击取消：currentPage 已等于目标页，但 offset≠0 且无滚动在进行 → 仍要吸附
        assertEquals(1, libraryPagerSyncTarget(LibraryView.LIBRARY, currentPage = 1, currentPageOffsetFraction = 0.3f, scrollInProgress = false))
        assertEquals(1, libraryPagerSyncTarget(LibraryView.LIBRARY, currentPage = 1, currentPageOffsetFraction = -0.2f, scrollInProgress = false))
        // 页码不同：无论偏移/滚动状态都返回目标页
        assertEquals(2, libraryPagerSyncTarget(LibraryView.PENDING_UPLOAD, currentPage = 1, currentPageOffsetFraction = 0.4f, scrollInProgress = false))
        // 已吸附（offset==0）→ 不动
        assertNull(libraryPagerSyncTarget(LibraryView.LIBRARY, currentPage = 1, currentPageOffsetFraction = 0f, scrollInProgress = false))
    }

    @Test fun `tab to pager does not fight an in-progress user drag or fling`() {
        // 用户拖过半页 → 回写 view → 页码一致、offset≠0，但手指仍在拖/惯性中：不得反向动画
        assertNull(libraryPagerSyncTarget(LibraryView.LIBRARY, currentPage = 1, currentPageOffsetFraction = 0.4f, scrollInProgress = true))
    }

    @Test fun `pager to tab writes back the settled or crossing page`() {
        assertEquals(LibraryView.LIBRARY, libraryViewFromPager(suppressed = false, currentPage = 1, view = LibraryView.HOME))
        assertEquals(LibraryView.HOME, libraryViewFromPager(suppressed = false, currentPage = 0, view = LibraryView.LIBRARY))
        assertNull(libraryViewFromPager(suppressed = false, currentPage = 1, view = LibraryView.LIBRARY))
    }

    @Test fun `programmatic scroll suppresses write back so intermediate pages do not hijack the tab`() {
        // 主页 → 待上传 的动画经过图库页（currentPage=1）：view 保持目标 tab，不被临时改成图库
        assertNull(libraryViewFromPager(suppressed = true, currentPage = 1, view = LibraryView.PENDING_UPLOAD))
        assertNull(libraryViewFromPager(suppressed = true, currentPage = 0, view = LibraryView.PENDING_UPLOAD))
    }

    @Test fun `interrupted programmatic scroll reconciles view to where the pager stopped`() {
        // 动画被用户手势打断后放开抑制：pager 停在 1，view 仍是目标 2 → 回写为图库
        assertEquals(LibraryView.LIBRARY, libraryViewFromPager(suppressed = false, currentPage = 1, view = LibraryView.PENDING_UPLOAD))
    }

    @Test fun `selection disables swipe paging`() {
        assertTrue(libraryPagerUserScrollEnabled(selecting = false))
        assertFalse(libraryPagerUserScrollEnabled(selecting = true))
    }

    @Test fun `page effect is identity when centered and subtle at the edges`() {
        val center = libraryPageEffect(0f)
        assertEquals(1f, center.alpha, 0f)
        assertEquals(0f, center.translationFraction, 0f)

        val right = libraryPageEffect(-1f) // 页在右侧
        assertEquals(PAGE_EFFECT_MIN_ALPHA, right.alpha, 1e-6f)
        assertEquals(PAGE_EFFECT_PARALLAX, right.translationFraction, 1e-6f)

        val left = libraryPageEffect(1f) // 页在左侧：镜像
        assertEquals(PAGE_EFFECT_MIN_ALPHA, left.alpha, 1e-6f)
        assertEquals(-PAGE_EFFECT_PARALLAX, left.translationFraction, 1e-6f)

        // 超出一页宽（相邻页之外）夹取，不继续变淡/位移
        assertEquals(right, libraryPageEffect(-2.5f))
        // "克制"：最低透明度与视差都保持温和
        assertTrue(PAGE_EFFECT_MIN_ALPHA >= 0.5f)
        assertTrue(PAGE_EFFECT_PARALLAX <= 0.2f)
    }

    @Test fun `page effect alpha decreases monotonically with distance`() {
        val a = listOf(0f, 0.25f, 0.5f, 0.75f, 1f).map { libraryPageEffect(it).alpha }
        assertEquals(a.sortedDescending(), a)
    }

    @Test fun tabHighlightFollowsDragAcrossThePageSwitch() {
        assertEquals(0.75f, libraryTabHighlight(0, 0, 0.25f))
        assertEquals(0.25f, libraryTabHighlight(1, 0, 0.25f))
        assertEquals(0f, libraryTabHighlight(2, 0, 0.25f))
        assertEquals(libraryTabHighlight(0, 0, 0.5f), libraryTabHighlight(0, 1, -0.5f))
    }
}
