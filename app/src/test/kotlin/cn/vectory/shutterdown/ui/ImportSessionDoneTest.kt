// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression guard（2026-11-02）：导入会话完成/取消后必须回到整理页。
 * 原实现 navigate(Library){popUpTo(Library){saveState=true};restoreState=true} 会把刚弹出的
 * 导入子栈先保存又立即恢复，最终仍停在导入页（Navigation 2.8.5 行为）。
 *
 * STATED TEST BOUNDARY (honest scope): :app 的 JVM 单元测试没有 Robolectric，也不能构造
 * 真 NavController/NavHost，无法断言运行时 back stack。这里锁住的是被 NavHost 使用的行为
 * 意图本身——onDone 的返回目标固定为整理页路由（[AppDestination.importSessionDoneReturnRoute]），
 * 且 NavHost 对它使用 popBackStack(route, inclusive=false)（只弹出不保存/恢复导入子栈，
 * 区别于 tab 切换的 popUpTo{saveState=true}）。popBackStack 调用点的连线不在本测试范围内，
 * 不声称做过设备/导航仪器化验证。
 */
class ImportSessionDoneTest {

    @Test fun `import session done returns to the library route`() {
        assertEquals(AppDestination.Library.route, AppDestination.importSessionDoneReturnRoute())
        assertEquals("library", AppDestination.importSessionDoneReturnRoute())
    }

    @Test fun `source delete auto-starts only for a finished all-success import`() {
        assertTrue(shouldAutoPromptDeleteOriginals(ImportPhase.FINISHED, imported = 3, failed = 0))
        assertFalse("有失败项：先看结果 / 重试", shouldAutoPromptDeleteOriginals(ImportPhase.FINISHED, 3, 1))
        assertFalse("无成功项：无原片可删", shouldAutoPromptDeleteOriginals(ImportPhase.FINISHED, 0, 0))
        assertFalse(shouldAutoPromptDeleteOriginals(ImportPhase.RUNNING, 3, 0))
        assertFalse(shouldAutoPromptDeleteOriginals(ImportPhase.CANCELLED, 3, 0))
        assertFalse(shouldAutoPromptDeleteOriginals(ImportPhase.INTERRUPTED, 3, 0))
    }

    @Test fun `confirming delete clears the import stack so back lands on the library`() {
        val op = AppNavigateOps.importSessionToSourceDelete(listOf("a", "b"))
        assertEquals(AppDestination.SourceDelete.route("a,b"), op.route)
        assertEquals(AppDestination.Library.route, op.popUpTo)
        assertFalse("整理页自身不弹出", op.inclusive)
        assertFalse(op.saveState)
        assertFalse(op.restoreState)
    }

    @Test fun `import tail routes route their back through page handlers`() {
        assertTrue(isImportTailRoute(AppDestination.ImportSession.importRoute(7)))
        assertTrue(isImportTailRoute(AppDestination.SourceDelete.route("a,b")))
        assertFalse(isImportTailRoute(AppDestination.Import.route))
        assertFalse(isImportTailRoute(AppDestination.Library.route))
        assertFalse(isImportTailRoute(null))
    }

    @Test fun `return target is never the import entry or the session itself`() {
        val target = AppDestination.importSessionDoneReturnRoute()
        assertNotEquals(AppDestination.Import.route, target)
        assertNotEquals(AppDestination.ImportSession.route, target)
    }
}
