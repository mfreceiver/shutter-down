// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.AppLockContract
import cn.vectory.shutterdown.core.UiLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant

/** v0.1.6：分享不重锁（R09，ShareFlowTracker + 内核豁免）与锁后位置 holder（R08）。 */
class ShareFlowAndPositionsTest {
    /** 用真实 AppLockContract 驱动 tracker，等价 SessionViewModel.beginExternal/endExternal 的接线。 */
    private class Harness {
        val lock = AppLockContract().apply { onConfigLoaded(true); onForegrounded(); onAuthResult(true) }
        private var counter = 0
        val ended = mutableListOf<String>()
        val tracker = ShareFlowTracker(
            begin = { "share-${++counter}".also { lock.beginExternalFlow(it, exemptsRelock = true) } },
            end = { ended += it; lock.endExternalFlow(it) },
        )
    }

    @Test fun `share round trip does not relock and onResumed ends it so next background locks at zero grace`() {
        val h = Harness()
        h.tracker.launching { Unit }
        assertTrue(h.tracker.isActive)
        h.lock.onBackgrounded()               // 分享面板盖住应用
        assertEquals(UiLock.UNLOCKED, h.lock.state)
        assertNull("旧手势仍作废（epoch 已增）", h.lock.gestureOrNull(Instant.now())) // 后台期间 foreground=false
        h.lock.onForegrounded()
        h.tracker.onResumed()                 // MainActivity.onResume
        assertFalse(h.tracker.isActive)
        assertEquals(UiLock.UNLOCKED, h.lock.state)
        assertFalse("无自动弹验证（仍已解锁）", h.lock.shouldPromptAuth())
        h.lock.onBackgrounded()               // 豁免已结束：恢复 0 宽限即时锁
        assertEquals(UiLock.LOCKED, h.lock.state)
    }

    @Test fun `failed launch ends the flow immediately and rethrows`() {
        val h = Harness()
        try {
            h.tracker.launching<Unit> { throw IllegalStateException("ActivityNotFound") }
            fail("应重抛")
        } catch (_: IllegalStateException) { }
        assertFalse(h.tracker.isActive)
        assertEquals(listOf("share-1"), h.ended)
        h.lock.onBackgrounded()
        assertEquals("失败后不遗留豁免：退后台照常上锁", UiLock.LOCKED, h.lock.state)
    }

    @Test fun `onResumed without a share is a no-op and a second launch closes the previous token`() {
        val h = Harness()
        h.tracker.onResumed()
        assertTrue(h.ended.isEmpty())
        h.tracker.launching { Unit }
        h.tracker.launching { Unit }
        assertEquals(listOf("share-1"), h.ended)
        assertTrue(h.tracker.isActive)
        h.tracker.drop()
        assertEquals(listOf("share-1", "share-2"), h.ended)
    }

    @Test fun `device lock drops the exemption and locks`() {
        val h = Harness()
        h.tracker.launching { Unit }
        h.tracker.drop()
        h.lock.onDeviceLocked()
        assertEquals(UiLock.LOCKED, h.lock.state)
    }

    // ---- UiPositionHolder ----

    @Test fun `grid scroll saves and clamps negatives`() {
        val p = UiPositionHolder()
        p.saveLibraryScroll(12, 40); p.savePendingScroll(-3, -9)
        assertEquals(GridScroll(12, 40), p.libraryScroll)
        assertEquals(GridScroll(0, 0), p.pendingScroll)
    }

    @Test fun `viewer returns to the page seen before lock when still present`() {
        val p = UiPositionHolder()
        p.onRoute("a"); p.saveViewerPage("c")
        assertEquals("c", p.viewerStartId("a", listOf("a", "b", "c")))
    }

    @Test fun `viewer falls back to the route id when the saved photo vanished or route changed`() {
        val p = UiPositionHolder()
        p.onRoute("a"); p.saveViewerPage("c")
        assertEquals("a", p.viewerStartId("a", listOf("a", "b")))
        assertEquals("x", p.viewerStartId("x", listOf("x", "c")))
        p.onRoute("x")
        assertEquals("x", p.viewerStartId("x", listOf("x", "c")))
    }

    @Test fun `leaving the viewer clears and saves outside a route are ignored`() {
        val p = UiPositionHolder()
        p.saveViewerPage("z")
        p.onRoute("a"); p.saveViewerPage("b")
        p.onRoute(null)
        assertEquals("a", p.viewerStartId("a", listOf("a", "b")))
        p.saveViewerPage("b")
        p.onRoute("a")
        assertEquals("a", p.viewerStartId("a", listOf("a", "b")))
    }
}
