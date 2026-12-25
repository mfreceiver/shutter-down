// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 冲突推进纯函数（2026-11-05）：决议当前项后跳到“决议前顺序中位于其后、且当前仍处于
 * 冲突”的下一项；没有了（含 decideAll 清空）返回 null（调用方退回任务页）。
 */
class ConflictAdvanceTest {

    @Test fun `remote preview sample keeps the longest edge within 1024 pixels`() {
        assertEquals(1, conflictPreviewSampleSize(1024))
        assertEquals(2, conflictPreviewSampleSize(1025))
        assertEquals(2, conflictPreviewSampleSize(2048))
        assertEquals(4, conflictPreviewSampleSize(2049))
        assertEquals(8, conflictPreviewSampleSize(6000))
    }

    @Test fun `advances to the next still-conflicting item in the pre-decision order`() {
        assertEquals(
            "c3",
            nextConflictId(previousOrder = listOf("c1", "c2", "c3"), resolvedId = "c2", remaining = listOf("c1", "c3")),
        )
    }

    @Test fun `skips items resolved by an earlier decide-all and falls back to null`() {
        // c3 已被批量决议移出 remaining：c2 之后只剩 c4。
        assertEquals(
            "c4",
            nextConflictId(listOf("c1", "c2", "c3", "c4"), "c2", remaining = listOf("c4")),
        )
        // 其后没有任何仍处于冲突的项 → 退回任务页。
        assertNull(nextConflictId(listOf("c1", "c2"), "c2", remaining = emptyList()))
    }

    @Test fun `resolved item missing from the snapshot yields no advance`() {
        // 快照里没有当前项（极端竞态）：不猜顺序，返回 null。
        assertNull(nextConflictId(listOf("c1"), resolvedId = "c9", remaining = listOf("c1")))
    }
}
