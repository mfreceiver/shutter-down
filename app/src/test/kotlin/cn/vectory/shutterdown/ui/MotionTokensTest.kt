// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.animation.EnterExitState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 动效 / 间距 token 的数值契约：锁住档位，避免各屏散落魔数后被无意改动。 */
class MotionTokensTest {
    @Test fun `motion durations are 150 250 350`() {
        assertEquals(150, Motion.Short)
        assertEquals(250, Motion.Medium)
        assertEquals(350, Motion.Long)
        assertTrue(Motion.Short < Motion.Medium && Motion.Medium < Motion.Long)
    }

    @Test fun `easing endpoints are fixed`() {
        assertEquals(0f, Motion.EmphasizedDecelerate.transform(0f), 0f)
        assertEquals(1f, Motion.EmphasizedDecelerate.transform(1f), 1e-4f)
        assertEquals(0f, Motion.EmphasizedAccelerate.transform(0f), 0f)
        assertEquals(1f, Motion.EmphasizedAccelerate.transform(1f), 1e-4f)
        // 减速曲线前段推进更快，加速曲线前段更慢。
        assertTrue(Motion.EmphasizedDecelerate.transform(0.3f) > 0.3f)
        assertTrue(Motion.EmphasizedAccelerate.transform(0.3f) < 0.3f)
    }

    @Test fun `chrome easing follows photo transition direction`() {
        // 进入查看器 = photoEnter 的减速曲线；返回 = photoLeave 的加速曲线（不再用 Standard 两段观感）。
        assertEquals(Motion.EmphasizedDecelerate, Motion.chromeEasing(toImmersive = true))
        assertEquals(Motion.EmphasizedAccelerate, Motion.chromeEasing(toImmersive = false))
    }

    @Test fun `chrome content route is frozen to last stable route while immersive`() {
        // 进入 photo：顶栏内容沿用进入前的路由（不出现"照片"标题）；非沉浸路由时即当前路由。
        assertEquals("library", chromeContentRoute("photo/{photoId}", "library"))
        assertEquals("library", chromeContentRoute("library", "tasks"))
        assertEquals("tasks", chromeContentRoute("tasks", "library"))
        // 进程恢复直落查看器（无稳定路由可冻结）：回退图库路由（photo 唯一来源），顶栏不显示「照片」。
        assertEquals(AppDestination.Library.route, chromeContentRoute("photo/{photoId}", null))
        assertEquals(null, chromeContentRoute(null, "library"))
    }

    @Test fun `only visible target state is interactive so exiting content cannot be clicked`() {
        // AnimatedContent 退出中的旧内容目标态为 PostExit：淡出 150ms 内不得响应点击。
        assertTrue(isInteractiveEnterExit(EnterExitState.Visible))
        assertFalse(isInteractiveEnterExit(EnterExitState.PostExit))
        assertFalse(isInteractiveEnterExit(EnterExitState.PreEnter))
    }

    @Test fun `spacing tokens`() {
        assertEquals(4f, Dimens.xs4.value)
        assertEquals(8f, Dimens.s8.value)
        assertEquals(12f, Dimens.m12.value)
        assertEquals(16f, Dimens.l16.value)
        assertEquals(24f, Dimens.xl24.value)
        assertEquals(16f, Dimens.PageHorizontal.value)
        assertEquals(8f, Dimens.GridGutter.value)
        assertEquals(12f, Dimens.GridEdge.value)
        assertEquals(88f, Dimens.FloatingBarReserve.value)
    }
}
