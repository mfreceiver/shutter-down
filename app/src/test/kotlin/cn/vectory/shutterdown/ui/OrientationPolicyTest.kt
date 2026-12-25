// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 方向策略（2026-11-05 需求）：主界面（整理页，含 主页/图库/待上传 三 tab）未选取状态允许自由旋转；
 * 选取状态与其余子路由（设置/上传任务/全屏查看器/导入等）保持竖屏。
 */
class OrientationPolicyTest {
    @Test
    fun `主界面未选取允许自由旋转`() {
        assertTrue(allowsFreeRotation(AppDestination.Library.route, selectionActive = false))
    }

    @Test
    fun `主界面选取状态锁定竖屏`() {
        assertFalse(allowsFreeRotation(AppDestination.Library.route, selectionActive = true))
    }

    @Test
    fun `其余子路由一律竖屏`() {
        for (route in listOf(
            "photo/abc", AppDestination.Settings.route, AppDestination.Tasks.route,
            AppDestination.Import.route,
            "uploadJob/j1", "conflict/j1/i1", "reconcile/j1/i1",
            AppDestination.Licenses.route, null,
        )) {
            assertFalse("route=$route 应保持竖屏", allowsFreeRotation(route, selectionActive = false))
            assertFalse("route=$route（选取中）应保持竖屏", allowsFreeRotation(route, selectionActive = true))
        }
    }
}
