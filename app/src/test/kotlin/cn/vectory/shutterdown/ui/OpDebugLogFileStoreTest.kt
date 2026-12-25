// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 2026-11-05：调试日志仅内存后，OpDebugLogFileStore 只剩启动时清理升级前遗留文件（纯 JVM，临时目录验证）。 */
class OpDebugLogFileStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `clearLegacy removes the legacy log file and its empty debug directory`() {
        val dir = tmp.newFolder()
        val legacy = File(dir, "debug/op-debug.log").apply { parentFile!!.mkdirs(); writeText("old line\n") }
        OpDebugLogFileStore.clearLegacy(dir)
        assertFalse(legacy.exists())
        assertFalse(File(dir, "debug").exists())
    }

    @Test fun `clearLegacy keeps unrelated files in the debug directory`() {
        val dir = tmp.newFolder()
        val other = File(dir, "debug/other.txt").apply { parentFile!!.mkdirs(); writeText("keep") }
        File(dir, "debug/op-debug.log").writeText("old")
        OpDebugLogFileStore.clearLegacy(dir)
        assertTrue(other.exists())
        assertFalse(File(dir, "debug/op-debug.log").exists())
    }

    @Test fun `clearLegacy is a silent no-op when nothing exists`() {
        val dir = tmp.newFolder()
        OpDebugLogFileStore.clearLegacy(dir)
        OpDebugLogFileStore.clearLegacy(File(dir, "missing"))
        assertTrue(dir.exists())
    }
}
