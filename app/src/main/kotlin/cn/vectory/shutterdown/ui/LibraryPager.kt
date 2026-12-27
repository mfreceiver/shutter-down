// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.LibraryView
import kotlin.math.abs

/**
 * 主界面三 tab（主页｜图库｜待上传）的横向滑动页（2026-11-05 "主页面和各页面之间无法横向滑动"）：
 * [LibraryScreen] 用 HorizontalPager 承载三页，pager 页码与 [LibraryView]（Activity 级
 * LibraryViewModel 的 tab 状态）双向同步。本文件只放与 Compose 无关的纯映射/决策，JVM 可测；
 * 实际联动代码在 LibraryScreen。
 *
 * 范围边界：只有这三个 tab 同属"顶层目的地"；设置/上传任务/照片查看等是 NavHost 子路由，不进 pager。
 */

/** pager 页序 = 底部 tab 顺序（页码即下标）。显式列出而不依赖 enum 声明顺序。 */
internal val LIBRARY_PAGES: List<LibraryView> =
    listOf(LibraryView.HOME, LibraryView.LIBRARY, LibraryView.PENDING_UPLOAD)

internal fun libraryViewToPage(view: LibraryView): Int = LIBRARY_PAGES.indexOf(view)

/** 越界页码夹取到合法范围（pager 正常不会越界，防御性）。 */
internal fun libraryPageToView(page: Int): LibraryView = LIBRARY_PAGES[page.coerceIn(0, LIBRARY_PAGES.lastIndex)]

/**
 * tab → pager：当前 view 对应页与 pager 当前页不一致时返回要滚动到的目标页，否则 null（无需滚动）。
 * 用户滑动时 pager 先越过半页、再回写 view，此时两者一致且 pager 仍在滚动（[scrollInProgress]），
 * 返回 null，不会触发反向动画。
 *
 * 页码一致但 pager 停在两页之间（[currentPageOffsetFraction] != 0 且无滚动在进行）也要返回目标页：
 * 程序化 animateScrollToPage 被新的 tab 点击取消、LaunchedEffect(view) 重启时，currentPage 可能恰好已等于
 * 新目标页，但 pager 尚未吸附；只看页码会直接 return，pager 就卡在半页位置。
 */
internal fun libraryPagerSyncTarget(
    view: LibraryView,
    currentPage: Int,
    currentPageOffsetFraction: Float = 0f,
    scrollInProgress: Boolean = false,
): Int? {
    val target = libraryViewToPage(view)
    if (target != currentPage) return target
    return target.takeIf { currentPageOffsetFraction != 0f && !scrollInProgress }
}

/**
 * pager → tab：返回应写回 LibraryViewModel 的新 view；null = 不写回。
 * [suppressed]（tab 点击触发的程序化滚动进行中）时一律不写回——否则 主页→待上传 的动画经过图库页时，
 * 会把 view 临时改成图库（并误清选取态、与目标 tab 抢状态）。
 */
internal fun libraryViewFromPager(suppressed: Boolean, currentPage: Int, view: LibraryView): LibraryView? {
    if (suppressed) return null
    return libraryPageToView(currentPage).takeIf { it != view }
}

/**
 * 选取态禁用滑动换页：换 tab 会清选取态（[onSwitchView]），手指在选取态里拖动过半页就会把选中静默清空；
 * 且选取态由长按+滑动连续选择（[dragSelectGrid]）主导。退出选取后恢复滑动。
 */
internal fun libraryPagerUserScrollEnabled(selecting: Boolean): Boolean = !selecting

/** 滑动页的轻微视觉（淡入 + 视差位移）。[alpha] 0..1；[translationFraction] 为页宽的比例。 */
internal data class LibraryPageEffect(val alpha: Float, val translationFraction: Float)

internal const val PAGE_EFFECT_MIN_ALPHA = 0.6f
internal const val PAGE_EFFECT_PARALLAX = 0.12f

/**
 * [pageOffset] = (pager.currentPage - page) + currentPageOffsetFraction：0 = 该页正居中，
 * 负 = 该页在右侧（待进入/离去），正 = 在左侧。距中心越远越淡（最低 [PAGE_EFFECT_MIN_ALPHA]），
 * 并反向平移 [PAGE_EFFECT_PARALLAX] 倍页宽，使内容比页面慢一点（轻微视差，不夸张）。
 */
internal fun libraryPageEffect(pageOffset: Float): LibraryPageEffect {
    val distance = abs(pageOffset).coerceIn(0f, 1f)
    return LibraryPageEffect(
        alpha = 1f - (1f - PAGE_EFFECT_MIN_ALPHA) * distance,
        translationFraction = -pageOffset.coerceIn(-1f, 1f) * PAGE_EFFECT_PARALLAX,
    )
}

/** 以连续页坐标计算高亮，跨过半页时 currentPage 与 offset 同时变化，合计不跳变。 */
internal fun libraryTabHighlight(page: Int, currentPage: Int, offset: Float): Float =
    (1f - abs((currentPage - page) + offset)).coerceIn(0f, 1f)
