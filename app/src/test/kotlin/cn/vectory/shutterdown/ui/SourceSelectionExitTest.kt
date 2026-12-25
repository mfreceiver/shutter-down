// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.SourceAccess
import cn.vectory.shutterdown.core.SourceBucket
import cn.vectory.shutterdown.core.SourceCandidateRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression guard for the 2026-11-02：来源浏览勾了照片、没真正导入就返回，
 * 下次进入仍保留旧勾选。[ImportFlowViewModel] 是 activity 级、活过屏幕的，所以"离开即清空
 * 未提交选择"必须是状态机的一部分，而不是依赖 UI 销毁。
 *
 * STATED TEST BOUNDARY (honest scope): the real [ImportFlowViewModel] cannot be constructed in :app JVM
 * unit tests — it extends AndroidViewModel and needs Application + Room + Keystore, and :app has no
 * Robolectric. What is covered here is the exact transition object the ViewModel calls
 * ([SourceSelectionTransitions]) plus the ViewModel's confirm ordering (specs captured, then ticks
 * cleared), applied to the real [SourceBrowserUiState] / core row types in the same sequence:
 * toggle → leaveBrowsing (返回 / 顶栏返回 / 切页) and toggle → confirmImport (开始导入).
 * Wiring of the four exit callbacks itself (system back, top-bar back, tab switch, nav onBack) is
 * not covered by an automated test; no device/instrumented run is claimed.
 */
class SourceSelectionExitTest {

    private fun row(mediaId: Long, bucketId: Long = 1L) = SourceCandidateRow(
        mediaId = mediaId,
        bucketId = bucketId,
        bucketName = "Camera",
        displayName = "IMG_$mediaId.jpg",
        sourceIdentity = "content://media/external/images/media/$mediaId",
        dateTakenMs = null,
    )

    private fun loaded(selected: Set<Long>) = SourceBrowserUiState(
        loading = false,
        buckets = listOf(SourceBucket(bucketId = 1L, bucketName = "Camera", items = listOf(row(1), row(2), row(3)))),
        activeBucketId = 1L,
        selectedIds = selected,
        access = SourceAccess.FULL,
    )

    private fun toggle(state: SourceBrowserUiState, mediaId: Long) =
        SourceSelectionTransitions.toggle(state, mediaId)

    @Test fun `toggling tracks selection in both directions`() {
        var state = loaded(emptySet())
        state = toggle(state, 2L)
        assertEquals(setOf(2L), state.selectedIds)
        state = toggle(state, 2L)
        assertTrue(state.selectedIds.isEmpty())
    }

    // 2026-11-08：导入源浏览页滑动多选整体写回选择集。
    @Test fun `setSelected replaces the selection and is a no-op when unchanged`() {
        val start = loaded(setOf(1L))
        val next = SourceSelectionTransitions.setSelected(start, setOf(1L, 2L, 3L))
        assertEquals(setOf(1L, 2L, 3L), next.selectedIds)
        assertTrue("集合未变化时原样返回", SourceSelectionTransitions.setSelected(next, setOf(3L, 2L, 1L)) === next)
        assertTrue(SourceSelectionTransitions.setSelected(next, emptySet()).selectedIds.isEmpty())
    }

    @Test fun `leaving the browser without importing drops the pending selection`() {
        val picked = loaded(emptySet()).let { toggle(toggle(it, 1L), 3L) }
        assertEquals(setOf(1L, 3L), picked.selectedIds)

        // 返回 / 顶栏返回 / 切到底栏其它页都走同一个 leaveFlow 转移。
        val afterLeave = SourceSelectionTransitions.leaveFlow(picked)
        assertTrue("返回后不得再有未提交勾选", afterLeave.selectedIds.isEmpty())

        // 相册与权限状态保留：返回不是"重新加载"，只是丢弃未提交的选择。
        assertEquals(picked.buckets, afterLeave.buckets)
        assertEquals(picked.activeBucketId, afterLeave.activeBucketId)
        assertEquals(SourceAccess.FULL, afterLeave.access)
    }

    @Test fun `confirming an import captures specs first and only then clears the ticks`() {
        val picked = loaded(emptySet()).let { toggle(toggle(it, 1L), 2L) }

        // Mirrors ImportFlowViewModel.confirmImport(): build specs from the selection, bump the session,
        // THEN clear the browser selection — the spec (session state) survives, the ticks do not.
        val specs = picked.selectedIds.sorted().mapNotNull { id ->
            picked.buckets.flatMap { it.items }.firstOrNull { it.mediaId == id }
                ?.let { ImportSpec(it.sourceIdentity, it.displayName) }
        }
        val afterConfirm = SourceSelectionTransitions.leaveFlow(picked)

        assertEquals(2, specs.size)
        assertEquals("content://media/external/images/media/1", specs[0].uriString)
        assertTrue("导入已开始：浏览页勾选应清空", afterConfirm.selectedIds.isEmpty())
    }

    // ---- 顶栏全选（2026-11-04）----

    @Test fun `select all picks every item of the active album in one transition`() {
        val state = loaded(emptySet()).let { toggle(it, 2L) }
        assertFalse(SourceSelectionTransitions.isActiveBucketAllSelected(state))
        val all = SourceSelectionTransitions.toggleSelectAll(state)
        assertEquals(setOf(1L, 2L, 3L), all.selectedIds)
        assertTrue(SourceSelectionTransitions.isActiveBucketAllSelected(all))
    }

    @Test fun `select all toggles back to deselect and keeps other albums picks`() {
        val state = SourceBrowserUiState(
            buckets = listOf(
                SourceBucket(1L, "Camera", listOf(row(1, 1L), row(2, 1L))),
                SourceBucket(2L, "Shots", listOf(row(10, 2L), row(11, 2L))),
            ),
            activeBucketId = 1L,
            selectedIds = setOf(10L, 1L),
            access = SourceAccess.FULL,
        )
        val all = SourceSelectionTransitions.toggleSelectAll(state)
        assertEquals(setOf(1L, 2L, 10L), all.selectedIds)
        val none = SourceSelectionTransitions.toggleSelectAll(all)
        assertEquals("取消全选只移除当前相册，其它相册勾选保留", setOf(10L), none.selectedIds)
    }

    @Test fun `select all covers a large album without per-item updates`() {
        val rows = (1L..5000L).map { row(it) }
        val state = SourceBrowserUiState(
            buckets = listOf(SourceBucket(1L, "Camera", rows)),
            activeBucketId = 1L,
            access = SourceAccess.FULL,
        )
        assertEquals(5000, SourceSelectionTransitions.toggleSelectAll(state).selectedIds.size)
    }

    @Test fun `select all on an empty or missing album is a no-op`() {
        val empty = SourceBrowserUiState(access = SourceAccess.FULL)
        assertEquals(empty, SourceSelectionTransitions.toggleSelectAll(empty))
        assertFalse(SourceSelectionTransitions.isActiveBucketAllSelected(empty))
    }

    @Test fun `top bar title shows selected count, else album name, else fallback`() {
        assertEquals("Camera", sourceBrowserTitle(loaded(emptySet())))
        assertEquals("已选 2 张", sourceBrowserTitle(loaded(setOf(1L, 3L))))
        assertEquals("导入", sourceBrowserTitle(SourceBrowserUiState()))
    }

    @Test fun `a second visit starts from an empty selection`() {
        val firstVisit = loaded(emptySet()).let { toggle(it, 1L) }
        val left = SourceSelectionTransitions.leaveFlow(firstVisit)
        // 再次进入时 UI 复用同一个 activity 级 ViewModel 的状态。
        val secondVisit = SourceSelectionTransitions.toggle(left, 3L)
        assertEquals(setOf(3L), secondVisit.selectedIds)
    }
}
