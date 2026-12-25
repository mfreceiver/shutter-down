// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.platform.smb.SmbBrowseOutcome
import cn.vectory.shutterdown.platform.smb.SmbDirectoryEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * m3（2026-11-02）：浏览失败不得把失败目录变成可"选定"状态。
 * 锁 browseOutcomeState 纯函数：失败保留最后成功目录、listedOk=false；成功才 listedOk=true。
 */
class BrowseOutcomeStateTest {

    private fun entries(vararg names: String) =
        names.map { SmbDirectoryEntry(it, isDirectory = true) }

    @Test fun `successful listing adopts the directory and marks it selectable`() {
        val current = SettingsViewModel.BrowseState(share = "old", path = listOf("old"))
        val next = browseOutcomeState(current, "photos", listOf("2026", "11"), SmbBrowseOutcome.Entries(entries("a", "b")))
        assertEquals("photos", next.share)
        assertEquals(listOf("2026", "11"), next.path)
        assertTrue(next.listedOk)
        assertFalse(next.loading)
        assertNull(next.error)
        assertEquals(listOf("a", "b"), next.entries.map { it.name })
    }

    @Test fun `failure keeps the last successful directory and is not selectable`() {
        val current = SettingsViewModel.BrowseState(
            share = "photos", path = listOf("2026"),
            entries = entries("keep"), listedOk = true,
        )
        val next = browseOutcomeState(current, "photos", listOf("2026", "broken"), SmbBrowseOutcome.Failure("路径不存在：上级目录不存在"))
        // 失败的 (share,path) 不落为当前目录——保留最后成功位置。
        assertEquals("photos", next.share)
        assertEquals(listOf("2026"), next.path)
        assertFalse(next.listedOk)   // 选定按钮必须因此禁用
        assertFalse(next.loading)
        assertEquals("路径不存在：上级目录不存在", next.error)
        assertTrue(next.entries.isEmpty())
    }

    @Test fun `failure after success in another directory still clears selectable`() {
        val current = SettingsViewModel.BrowseState(share = "photos", path = listOf(), listedOk = true)
        val next = browseOutcomeState(current, "photos", listOf("nope"), SmbBrowseOutcome.Failure("共享或目录不可访问（NTSTATUS …）"))
        assertEquals(emptyList<String>(), next.path)
        assertFalse(next.listedOk)
    }

    @Test fun `non terminal outcome just stops loading`() {
        val current = SettingsViewModel.BrowseState(share = "photos", path = listOf("2026"), loading = true, listedOk = true)
        val next = browseOutcomeState(current, "photos", listOf("2026"), SmbBrowseOutcome.Exists(true))
        assertFalse(next.loading)
    }
}
