// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** v0.1.5：分享子目录清理策略与防重入（临时目录 + 纯协程，无 Android 依赖）。 */
class ShareDirsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val now = 1_000_000_000L
    private val tenMinutes = SHARE_STALE_MILLIS

    private fun dirWithFile(root: File, name: String, lastModified: Long): File {
        val dir = File(root, name).apply { mkdirs() }
        File(dir, "a.jpg").writeBytes(byteArrayOf(1, 2, 3))
        assertTrue(dir.setLastModified(lastModified))
        return dir
    }

    @Test fun `each share gets its own session dir`() {
        val root = tmp.newFolder("share")
        val a = createShareSessionDir(root, now, "aaaa1111")!!
        val b = createShareSessionDir(root, now, "bbbb2222")!!
        assertTrue(a.isDirectory && b.isDirectory)
        assertNotEquals(a, b)
        assertEquals(root, a.parentFile)
        assertEquals("$now-aaaa1111", a.name)
    }

    @Test fun `session dir is created even when share root does not exist yet`() {
        val root = File(tmp.root, "cache/share")
        assertTrue(createShareSessionDir(root, now, "x")!!.isDirectory)
    }

    @Test fun `prune removes only stale entries and never the current session`() {
        val root = tmp.newFolder("share")
        val stale = dirWithFile(root, "old", now - tenMinutes - 1)
        val fresh = dirWithFile(root, "fresh", now - tenMinutes + 60_000)
        // 本次目录即使时间戳很旧（时钟/mtime 异常）也绝不删。
        val current = dirWithFile(root, "current", now - 5 * tenMinutes)
        val deleted = pruneStaleShareEntries(root, keep = current, nowMillis = now)
        assertEquals(1, deleted)
        assertFalse(stale.exists())
        assertTrue(fresh.isDirectory)
        assertTrue(File(current, "a.jpg").isFile)
    }

    @Test fun `exactly ten minutes old is kept`() {
        val root = tmp.newFolder("share")
        val edge = dirWithFile(root, "edge", now - tenMinutes)
        assertEquals(0, pruneStaleShareEntries(root, keep = null, nowMillis = now))
        assertTrue(edge.isDirectory)
    }

    @Test fun `prune also removes stale loose files and tolerates a missing root`() {
        val root = tmp.newFolder("share")
        val loose = File(root, "legacy.jpg").apply { writeBytes(byteArrayOf(9)); setLastModified(now - 2 * tenMinutes) }
        assertEquals(1, pruneStaleShareEntries(root, keep = null, nowMillis = now))
        assertFalse(loose.exists())
        assertEquals(0, pruneStaleShareEntries(File(tmp.root, "missing"), keep = null, nowMillis = now))
    }

    @Test fun `repeated prepare cycles never delete the session just created`() {
        val root = tmp.newFolder("share")
        var clock = now
        val created = ArrayList<File>()
        repeat(4) { i ->
            // 与 ShareFiles.prepare 同序：先建本次目录，再以它为 keep 清理旧目录。
            val session = createShareSessionDir(root, clock, "r$i")!!
            File(session, "p.jpg").writeBytes(byteArrayOf(i.toByte()))
            pruneStaleShareEntries(root, keep = session, nowMillis = clock)
            assertTrue("session $i must survive its own prune", File(session, "p.jpg").isFile)
            created.add(session)
            clock += 1_000 // 间隔远小于 10 分钟：前面的目录也不应被清理
        }
        assertTrue(created.all { it.isDirectory })
    }

    @Test fun `startup clear empties the root but keeps it`() {
        val root = tmp.newFolder("share")
        dirWithFile(root, "s1", now)
        File(root, "loose.jpg").writeBytes(byteArrayOf(1))
        clearShareRoot(root)
        assertTrue(root.isDirectory)
        assertEquals(0, root.listFiles()!!.size)
    }

    @Test fun `guard ignores a second call while the first is running and resets afterwards`() = runBlocking {
        val guard = ShareReentryGuard()
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val first = async { guard.runExclusive { entered.complete(Unit); gate.await(); "first" } }
        entered.await()
        assertTrue(guard.isBusy)
        assertNull(guard.runExclusive { "second" }) // 准备期间的重复点击被忽略
        gate.complete(Unit)
        assertEquals("first", first.await())
        assertFalse(guard.isBusy)
        assertEquals("third", guard.runExclusive { "third" }) // 完成后可再次分享
    }

    @Test fun `guard resets after a failure so it cannot deadlock`() = runBlocking {
        val guard = ShareReentryGuard()
        try {
            guard.runExclusive<Unit> { error("boom") }
        } catch (_: IllegalStateException) {
        }
        assertFalse(guard.isBusy)
        assertEquals("ok", guard.runExclusive { "ok" })
    }
}
