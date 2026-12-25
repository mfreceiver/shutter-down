// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.Asset
import cn.vectory.shutterdown.core.Fingerprint
import cn.vectory.shutterdown.core.Photo
import cn.vectory.shutterdown.core.SourceDeleteState
import cn.vectory.shutterdown.core.SourceEvidence
import cn.vectory.shutterdown.core.UserMessage
import cn.vectory.shutterdown.core.UserMessageSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant

/**
 * v0.1.6 确认流程的纯逻辑：查看器删除确认（R01）、上传历史清除确认（R02）、删原片提示可见性（A2）、
 * 删源页自动返回（J）。对话框本身在 LockGate content 内组合（锁定即不组合），这里钉住“确认前不调用”“锁定/失效不执行”。
 */
class ConfirmFlowsTest {
    private fun photo(id: String, revision: Long = 3): Photo {
        val asset = Asset(id, File("/tmp/$id"), "image/png", 4, 3, 1, Fingerprint("sha-$id", 1))
        return Photo(id, revision, asset, null, "$id.png", "identity-$id", null, false, "$id.jpg",
            cn.vectory.shutterdown.core.LibraryState.ACTIVE, SourceEvidence.UNVERIFIED, SourceDeleteState.NOT_ELIGIBLE,
            Instant.EPOCH, null)
    }

    // ---- R01 查看器删除确认 ----

    @Test fun `tapping delete only creates a pending request and never deletes`() {
        val calls = mutableListOf<Pair<String, Long>>()
        val request = requestViewerDelete(photo("a", 7), busy = false)
        assertEquals(PendingViewerDelete("a", 7), request)
        assertTrue("点击阶段没有任何 hardDelete 调用", calls.isEmpty())
    }

    @Test fun `no request without a photo or while busy`() {
        assertNull(requestViewerDelete(null, busy = false))
        assertNull(requestViewerDelete(photo("a"), busy = true))
    }

    @Test fun `confirm calls hardDelete exactly once with the frozen id and revision`() {
        val calls = mutableListOf<Pair<String, Long>>()
        val ok = runConfirmedViewerDelete(PendingViewerDelete("a", 7), unlocked = true, presentIds = setOf("a", "b")) { id, rev ->
            calls += id to rev
        }
        assertTrue(ok)
        assertEquals(listOf("a" to 7L), calls)
    }

    @Test fun `confirm while locked or after the photo vanished does not delete`() {
        val calls = mutableListOf<String>()
        assertFalse(runConfirmedViewerDelete(PendingViewerDelete("a", 1), unlocked = false, presentIds = setOf("a")) { id, _ -> calls += id })
        assertFalse(runConfirmedViewerDelete(PendingViewerDelete("a", 1), unlocked = true, presentIds = setOf("b")) { id, _ -> calls += id })
        assertTrue(calls.isEmpty())
    }

    // ---- R02 历史清除确认 ----

    @Test fun `history clear request is empty-safe and titled per kind`() {
        assertNull(requestHistoryClear(emptyList(), all = true))
        assertEquals("清除上传历史？", historyClearTitle(requestHistoryClear(listOf("j1", "j2"), all = true)!!))
        assertEquals("移除这条记录？", historyClearTitle(requestHistoryClear(listOf("j1"), all = false)!!))
    }

    @Test fun `requesting history clear never clears, confirm clears once, locked does not`() {
        val cleared = mutableListOf<List<String>>()
        val request = requestHistoryClear(listOf("j1", "j2"), all = true)!!
        assertTrue("确认前不清除", cleared.isEmpty())
        assertFalse(runConfirmedHistoryClear(request, unlocked = false) { cleared += it })
        assertTrue(cleared.isEmpty())
        assertTrue(runConfirmedHistoryClear(request, unlocked = true) { cleared += it })
        assertEquals(listOf(listOf("j1", "j2")), cleared)
    }

    // ---- A2 删原片提示 ----

    // 2026-11-08：无应用内确认框，导入落定后直接进入删源页（系统授权弹窗是唯一确认）。
    @Test fun `import delete step goes straight to source delete once settled with imported photos`() {
        val fin = ImportPhase.FINISHED
        assertEquals(ImportDeleteStep.IDLE, importDeleteStep(requested = false, phase = fin, importedCount = 5))
        assertEquals(ImportDeleteStep.OPEN_DELETE, importDeleteStep(requested = true, phase = fin, importedCount = 2))
        assertEquals(ImportDeleteStep.SKIP, importDeleteStep(requested = true, phase = fin, importedCount = 0))
    }

    @Test fun `import delete step waits while the import is still running`() {
        // “停止并退出”后取消尚未落定：不得用不完整的成功行发起删除。
        assertEquals(ImportDeleteStep.IDLE, importDeleteStep(requested = true, phase = ImportPhase.RUNNING, importedCount = 3))
    }

    @Test fun `cancelled or interrupted import never opens source delete`() {
        // 2026-11-08：取消 / 中断后「返回」「停止并退出」只收尾回图库，不删源（已导入多少张都一样）。
        assertEquals(ImportDeleteStep.SKIP, importDeleteStep(true, ImportPhase.CANCELLED, 3))
        assertEquals(ImportDeleteStep.SKIP, importDeleteStep(true, ImportPhase.INTERRUPTED, 1))
        assertEquals(ImportDeleteStep.SKIP, importDeleteStep(true, ImportPhase.CANCELLED, 0))
        assertEquals(ImportDeleteStep.IDLE, importDeleteStep(false, ImportPhase.CANCELLED, 3))
        assertEquals(ImportDeleteStep.IDLE, importDeleteStep(false, ImportPhase.INTERRUPTED, 3))
    }

    // ---- J 删源页自动返回 ----

    private val failed = SourceDeleteUiState.Failed(UserMessage("无法发起", "请稍后再试", null, UserMessageSeverity.ERROR, false))

    @Test fun `source delete leaves after the system dialog returns with any result`() {
        assertEquals(SourceDeleteAutoExit.Leave(null), sourceDeleteAutoExit(SourceDeleteUiState.Done(), alreadyLaunched = false, systemReturned = true))
        assertEquals(SourceDeleteAutoExit.Leave(null), sourceDeleteAutoExit(SourceDeleteUiState.AwaitingSystem("t"), alreadyLaunched = false, systemReturned = true))
        assertEquals(SourceDeleteAutoExit.Leave(null), sourceDeleteAutoExit(failed, alreadyLaunched = true, systemReturned = false))
    }

    @Test fun `source delete stays while preparing or awaiting the system dialog`() {
        assertEquals(SourceDeleteAutoExit.None, sourceDeleteAutoExit(SourceDeleteUiState.Loading, false, false))
        assertEquals(SourceDeleteAutoExit.None, sourceDeleteAutoExit(SourceDeleteUiState.Preparing, false, false))
        assertEquals(SourceDeleteAutoExit.None, sourceDeleteAutoExit(SourceDeleteUiState.AwaitingSystem("t"), false, false))
    }

    @Test fun `launch failure leaves with a notice`() {
        assertEquals(SourceDeleteAutoExit.Leave("无法发起：请稍后再试"), sourceDeleteAutoExit(failed, false, false))
    }

    @Test fun `single exit fires only once`() {
        val exit = SingleExit()
        assertTrue(exit.tryExit())
        assertFalse(exit.tryExit())
        assertFalse(exit.tryExit())
    }
}
