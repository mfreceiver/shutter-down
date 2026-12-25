// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.Asset
import cn.vectory.shutterdown.core.Fingerprint
import cn.vectory.shutterdown.core.LibraryState
import cn.vectory.shutterdown.core.LibraryView
import cn.vectory.shutterdown.core.Photo
import cn.vectory.shutterdown.core.SourceDeleteState
import cn.vectory.shutterdown.core.SourceEvidence
import java.io.File
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 2026-11-02 单主界面改造（拆底栏）的纯逻辑测试：
 * - FAB 动作映射（发送/上传；导入已移到主页页面）；
 * - 发送子流程预选集的 S9 可上传过滤；
 * - 导航结构常量：Library 唯一 root；
 * - pageTitleFor 的语义标题。
 */
class SingleHomeNavTest {

    // ---- 顶栏动作映射（v0.1.4：右下角 FAB 已移除，详见 LibraryUiLogicTest）----

    @Test fun `settings only on home, upload only on pending tab, sort only on library tab`() {
        assertEquals(listOf(LibraryTopBarAction.SETTINGS), libraryTopBarActions(LibraryView.HOME, false))
        assertEquals(listOf(LibraryTopBarAction.SORT), libraryTopBarActions(LibraryView.LIBRARY, false))
        assertEquals(listOf(LibraryTopBarAction.UPLOAD), libraryTopBarActions(LibraryView.PENDING_UPLOAD, false))
    }

    @Test fun `selection bar on library has share and delete only (send moved to the bottom-right fab) and pending tab has unsend`() {
        assertEquals(
            listOf(LibraryTopBarAction.SHARE, LibraryTopBarAction.DELETE),
            libraryTopBarActions(LibraryView.LIBRARY, true),
        )
        assertEquals(
            listOf(LibraryTopBarAction.SHARE, LibraryTopBarAction.DELETE, LibraryTopBarAction.UNSEND),
            libraryTopBarActions(LibraryView.PENDING_UPLOAD, true),
        )
    }

    // ---- 导航结构（无 bottomBar；Library 唯一主界面）----

    @Test fun `library is the single root destination`() {
        assertEquals(AppDestination.Library, AppDestination.rootDestination())
    }

    @Test fun `import session done semantics unchanged`() {
        // 0.0.11 修复语义：导入完成返回整理页（false = 不弹出整理页自身）。
        assertEquals(AppDestination.Library.route, AppDestination.importSessionDoneReturnRoute())
    }

    // ---- m5（2026-11-03）：导航操作模型锁完整契约 ----
    // 现有常量断言删掉 popUpTo/inclusive=true 仍全绿；导航参数此前无测试保护。现把导入
    // 完成的导航提取为 NavigateOp 纯模型（AppNavHost 的 performNavigateOp 是唯一执行点），
    // 以下断言模型的完整参数面——包括显式的 false 默认（saveState/restoreState/inclusive）。

    @Test fun `import session done op pops back to library without saving the import stack`() {
        val op = AppNavigateOps.importSessionDone()
        assertEquals(AppDestination.importSessionDoneReturnRoute(), op.route)
        assertEquals(AppDestination.Library.route, op.route)
        assertFalse(op.inclusive)       // 只弹导入子栈，整理页自身不弹
    }

    @Test fun `navigate op defaults refuse implicit state save or restore`() {
        // 模型默认值契约：不显式传参时绝不 saveState/restoreState/inclusive——
        // 防止未来改动悄悄把一次性流程变成 tab 式栈管理。
        val op = NavigateOp.Navigate(route = "x")
        assertNull(op.popUpTo)
        assertFalse(op.inclusive)
        assertFalse(op.saveState)
        assertFalse(op.restoreState)
        val pop = NavigateOp.PopBackTo(route = "x")
        assertFalse(pop.inclusive)
    }

    // ---- 返回键状态机（2026-11-03；根目的地 BackHandler 的纯决策）----

    @Test fun `back with a selection always cancels selection first, even mid double-press window`() {
        assertEquals(LibraryBackAction.CANCEL_SELECTION, libraryBackAction(hasSelection = true, awaitingSecondPress = false))
        assertEquals(LibraryBackAction.CANCEL_SELECTION, libraryBackAction(hasSelection = true, awaitingSecondPress = true))
    }

    @Test fun `back without selection first asks to press again, second press within window exits`() {
        assertEquals(LibraryBackAction.PRESS_AGAIN_TO_EXIT, libraryBackAction(hasSelection = false, awaitingSecondPress = false))
        assertEquals(LibraryBackAction.EXIT_APP, libraryBackAction(hasSelection = false, awaitingSecondPress = true))
    }

    // ---- pageTitleFor ----

    @Test fun `page titles cover tasks`() {
        assertEquals("上传任务", pageTitleFor(AppDestination.Tasks.route))
        assertEquals("ShutterDown", pageTitleFor(AppDestination.Library.route)) // 主界面标题=应用名
        assertEquals("设置", pageTitleFor(AppDestination.Settings.route))
        assertEquals("ShutterDown", pageTitleFor(null))
    }

    @Test fun `server and target edit pages say add when no id argument, edit otherwise`() {
        assertEquals("添加服务器", pageTitleFor(AppDestination.ServerEdit.route))
        assertEquals("编辑服务器", pageTitleFor(AppDestination.ServerEdit.route, serverId = "s1"))
        assertEquals("添加目标", pageTitleFor(AppDestination.TargetEdit.route))
        // targetEdit 的 serverId 只是新增目标时的预选，不应让标题变成「编辑目标」。
        assertEquals("添加目标", pageTitleFor(AppDestination.TargetEdit.route, serverId = "s1"))
        assertEquals("编辑目标", pageTitleFor(AppDestination.TargetEdit.route, serverId = "s1", targetId = "t1"))
    }

    // ---- 发送子流程预选集过滤 ----

    private fun photo(
        id: String,
        plannedName: String? = "$id.jpg",
        state: LibraryState = LibraryState.ACTIVE,
        deleted: Boolean = false,
        lease: cn.vectory.shutterdown.core.LeaseKind? = null,
    ): Photo {
        val asset = Asset(id, File("/tmp/$id"), "image/jpeg", 4, 3, 1, Fingerprint("sha-$id", 1))
        return Photo(
            id, 0, asset, null, "$id.jpg", "identity-$id", null, false, plannedName,
            state, SourceEvidence.UNVERIFIED, SourceDeleteState.NOT_ELIGIBLE,
            Instant.EPOCH, null, if (deleted) Instant.EPOCH else null, lease,
        )
    }

    @Test fun `eligible selection keeps only uploadable photos in preselection order`() {
        val photos = listOf(
            photo("ok1"),
            photo("ok2"),
            photo("no-name", plannedName = null),
            photo("deleted", deleted = true),
            photo("leased", lease = cn.vectory.shutterdown.core.LeaseKind.UPLOAD),
            photo("archived", state = LibraryState.ARCHIVED),
            photo("protected"),
        )
        val preselected = setOf("ok2", "no-name", "deleted", "leased", "archived", "protected", "missing")
        assertEquals(listOf("ok2"), eligibleSelectedPhotoIds(photos, preselected, protectedIds = setOf("protected")))
        assertEquals(6, excludedSelectedCount(photos, preselected, protectedIds = setOf("protected")))
    }

    @Test fun `empty preselection sends nothing`() {
        val photos = listOf(photo("a"))
        assertEquals(emptyList<String>(), eligibleSelectedPhotoIds(photos, emptySet(), emptySet()))
        assertEquals(0, excludedSelectedCount(photos, emptySet(), emptySet()))
    }

    // ----：发送短流程分流决策（纯函数；不声称锁导航栈态——:app 无 Robolectric）----

    @Test fun `send flow creates no job when eligible is empty`() {
        assertEquals(SendFlowDecision.NoEligiblePhotos, sendFlowDecision(emptyList(), listOf("t1"), "t1"))
    }

    @Test fun `send flow creates no job when no selectable targets`() {
        assertEquals(SendFlowDecision.NoSelectableTargets, sendFlowDecision(listOf("p1"), emptyList(), null))
        assertEquals(SendFlowDecision.NoSelectableTargets, sendFlowDecision(listOf("p1"), emptyList(), "t1"))
    }

    @Test fun `send flow waits before a target is chosen`() {
        assertEquals(WaitingForTargetChoice, sendFlowDecision(listOf("p1"), listOf("t1"), null))
        assertEquals(WaitingForTargetChoice, sendFlowDecision(listOf("p1"), listOf("t1"), "stale-target"))
    }

    @Test fun `send flow creates job with eligible ids and chosen target`() {
        assertEquals(
            SendFlowDecision.CreateJob(listOf("p1", "p2"), "t1"),
            sendFlowDecision(listOf("p1", "p2"), listOf("t1", "t2"), "t1"),
        )
    }
}
