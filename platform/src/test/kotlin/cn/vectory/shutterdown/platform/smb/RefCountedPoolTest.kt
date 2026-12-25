// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.smb

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 并发语义验证：多线程在同一 key 上交替 acquire/release，活跃（refcount>0）资源绝不允许
 * 被关闭 —— 这正是旧 SmbConnectionManager 竞态（降计数在同步区外，另一调用在 remove/close
 * 前取到 entry）的回归测试。
 */
class RefCountedPoolTest {

    private class Resource(val violations: AtomicInteger = AtomicInteger(0)) {
        val closed = AtomicBoolean(false)
    }

    @Test fun concurrentAcquireReleaseNeverClosesInUseResource() {
        val violations = AtomicInteger(0)
        val pool = RefCountedPool<String, Resource>(close = { it.closed.set(true) })
        val createCount = AtomicInteger(0)
        val threads = 8
        val iterations = 400
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(threads)
        val futures = (0 until threads).map {
            executor.submit {
                start.await()
                repeat(iterations) { i ->
                    pool.withResource("share", createIfAbsent = {
                        createCount.incrementAndGet(); Resource(violations)
                    }) { r ->
                        // 活跃期不变量：资源绝不能已被关闭（旧竞态的 stale close 会在此命中）
                        if (r.closed.get()) r.violations.incrementAndGet()
                        if (i % 7 == 0) Thread.sleep(1) // 拉开时序窗口
                    }
                }
            }
        }
        start.countDown()
        futures.forEach { it.get(120, TimeUnit.SECONDS) }
        executor.shutdown()
        assertEquals("use-after-close detected under concurrency", 0, violations.get())
        assertTrue("create must happen at least once", createCount.get() >= 1)
    }

    @Test fun sequentialCallsRecreateAfterDrainAndEachIsClosed() {
        // 非重叠调用之间引用计数归零即关闭（无空闲保活），下一次调用重新创建 —— 与池化语义一致
        val pool = RefCountedPool<String, Resource>(close = { it.closed.set(true) })
        val created = Collections.synchronizedList(mutableListOf<Resource>())
        repeat(3) {
            pool.withResource("k", createIfAbsent = { Resource().also(created::add) }) { /* use */ }
        }
        assertEquals(3, created.size)
        assertTrue("each drained resource is closed", created.all { it.closed.get() })
    }

    @Test fun nestedWithResourceReusesSameInstanceAndClosesOnceAtEnd() {
        val pool = RefCountedPool<String, Resource>(close = { it.closed.set(true) })
        val created = Collections.synchronizedList(mutableListOf<Resource>())
        pool.withResource("k", createIfAbsent = { Resource().also(created::add) }) { outer ->
            pool.withResource("k", createIfAbsent = { Resource().also(created::add) }) { inner ->
                assertSame("nested call must reuse the pooled instance", outer, inner)
            }
            assertFalse("inner release must not close while outer still holds", outer.closed.get())
        }
        assertEquals(1, created.size)
        assertTrue(outerClosedEventually(created))
    }

    private fun outerClosedEventually(created: List<Resource>): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (created[0].closed.get()) return true
            Thread.sleep(5)
        }
        return false
    }

    @Test fun differentKeysAreIndependent() {
        val pool = RefCountedPool<String, Resource>(close = { it.closed.set(true) })
        val a = Resource(); val b = Resource()
        pool.withResource("a", createIfAbsent = { a }) { ra ->
            pool.withResource("b", createIfAbsent = { b }) { rb ->
                assertSame(a, ra); assertSame(b, rb)
                assertFalse(a.closed.get()); assertFalse(b.closed.get())
            }
            assertTrue("b closed when its refcount drains", b.closed.get())
            assertFalse(a.closed.get())
        }
        assertTrue(a.closed.get())
    }

    @Test fun createFailureLeavesNoStaleEntry() {
        val pool = RefCountedPool<String, Resource>(close = { it.closed.set(true) })
        val boom = Runnable { }
        try {
            pool.withResource("k", createIfAbsent = { throw java.io.IOException("connect failed") }) { }
            throw AssertionError("expected IOException")
        } catch (_: java.io.IOException) {
        }
        // 下一次调用应重新尝试创建（无残留 entry 被复用/关闭）
        val fresh = Resource()
        val out = pool.withResource("k", createIfAbsent = { fresh }) { r -> assertSame(fresh, r); "ok" }
        assertEquals("ok", out)
        assertTrue(fresh.closed.get())
    }

    // 2026-11-28（上传三并发）：兄弟 worker 仍持有资源时，一个 worker 失败退出不得让坏句柄留在池中
    // 被后续领取复用；但也不得从兄弟脚下关闭它。
    @Test fun failedUserEvictsEntryWithoutClosingResourceHeldBySibling() {
        val pool = RefCountedPool<String, Resource>(close = { it.closed.set(true) })
        val created = Collections.synchronizedList(mutableListOf<Resource>())
        val firstInUse = CountDownLatch(1)
        val siblingSawEviction = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val sibling = executor.submit {
                pool.withResource("k", createIfAbsent = { Resource().also(created::add) }) { r ->
                    firstInUse.countDown()
                    siblingSawEviction.await(30, TimeUnit.SECONDS)
                    assertFalse("sibling must keep an open handle", r.closed.get())
                }
            }
            assertTrue(firstInUse.await(30, TimeUnit.SECONDS))
            // 同一 key 的第二个使用者失败：entry 被驱逐，但兄弟（计数 2→1）仍持有旧句柄。
            try {
                pool.withResource("k", createIfAbsent = { Resource().also(created::add) }) { throw java.io.IOException("transport reset") }
                throw AssertionError("expected IOException")
            } catch (_: java.io.IOException) {
            }
            assertEquals("failed entry evicted; no new resource created yet", 1, created.size)
            // 驱逐后的新领取必须拿到新建资源，而不是那条已出故障的旧句柄。
            pool.withResource("k", createIfAbsent = { Resource().also(created::add) }) { r ->
                assertNotSame("must not reuse the failed handle", created[0], r)
            }
            assertEquals(2, created.size)
            assertTrue("new handle closed once its own refcount drains", created[1].closed.get())
            assertFalse("old handle stays open while sibling still uses it", created[0].closed.get())
            // 驱逐后旧 entry 已不在 map 中：兄弟释放使计数归零，此时 map 里没有该 key（或已是新 entry），
            // 最后一个离开者负责关闭旧句柄；关闭发生在监视器外、且兄弟已不再使用它。
            siblingSawEviction.countDown()
            sibling.get(30, TimeUnit.SECONDS)
            assertTrue("old handle closed by its last user", created[0].closed.get())
        } finally {
            executor.shutdownNow()
        }
    }

    private fun expectIo(block: () -> Unit) {
        try {
            block()
            throw AssertionError("expected IOException")
        } catch (_: java.io.IOException) {
        }
    }

    // 单使用者抛错退出：它就是最后一个使用者，必须在异常路径上关闭句柄（否则连接/会话永久泄漏）。
    @Test fun singleFailingUserClosesHandleOnTheExceptionPath() {
        val r = Resource()
        val pool = RefCountedPool<String, Resource>(close = { it.closed.set(true) })
        expectIo { pool.withResource("k", createIfAbsent = { r }) { throw java.io.IOException("transport reset") } }
        assertTrue("last (only) user failed: handle must still be closed", r.closed.get())
        // 池中无残留：下一次领取重新创建。
        val fresh = Resource()
        pool.withResource("k", createIfAbsent = { fresh }) { res -> assertNotSame(r, res) }
        assertTrue(fresh.closed.get())
    }

    // 抛错的那个使用者不是最后离开者：它不得关闭句柄（兄弟仍占用）；兄弟稍后抛错退出成为最后离开者，
    // 仍必须关闭。即“最后一个离开者关闭”与它是否抛错无关。
    @Test fun lastFailingSiblingClosesEvictedHandle() {
        val pool = RefCountedPool<String, Resource>(close = { it.closed.set(true) })
        val r = Resource()
        val firstInUse = CountDownLatch(1)
        val secondIn = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit {
                expectIo {
                    pool.withResource("k", createIfAbsent = { r }) {
                        firstInUse.countDown()
                        releaseFirst.await(30, TimeUnit.SECONDS)
                        throw java.io.IOException("first fails last")
                    }
                }
            }
            assertTrue(firstInUse.await(30, TimeUnit.SECONDS))
            // 第二个使用者先失败退出（计数 2→1）：驱逐 entry，但不得关闭句柄。
            expectIo { pool.withResource("k", createIfAbsent = { r }) { secondIn.countDown(); throw java.io.IOException("second fails first") } }
            assertTrue(secondIn.await(1, TimeUnit.SECONDS))
            assertFalse("sibling still holds the handle", r.closed.get())
            releaseFirst.countDown()
            first.get(30, TimeUnit.SECONDS)
            assertTrue("last leaver failing must still close the evicted handle", r.closed.get())
        } finally {
            executor.shutdownNow()
        }
    }

    // 驱逐后另一 worker 已重建新条目并正在使用：旧条目的兄弟此时退出（成为旧条目最后离开者），
    // 关闭旧句柄，但绝不能关闭/误删新条目。
    @Test fun oldSiblingLeavingWhileNewEntryActiveClosesOnlyOldHandle() {
        val pool = RefCountedPool<String, Resource>(close = { it.closed.set(true) })
        val created = Collections.synchronizedList(mutableListOf<Resource>())
        val firstInUse = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val newInUse = CountDownLatch(1)
        val releaseNew = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(3)
        try {
            val first = executor.submit {
                pool.withResource("k", createIfAbsent = { Resource().also(created::add) }) {
                    firstInUse.countDown()
                    releaseFirst.await(30, TimeUnit.SECONDS)
                }
            }
            assertTrue(firstInUse.await(30, TimeUnit.SECONDS))
            expectIo { pool.withResource("k", createIfAbsent = { Resource().also(created::add) }) { throw java.io.IOException("evict") } }
            val newHolder = executor.submit {
                pool.withResource("k", createIfAbsent = { Resource().also(created::add) }) {
                    newInUse.countDown()
                    releaseNew.await(30, TimeUnit.SECONDS)
                }
            }
            assertTrue(newInUse.await(30, TimeUnit.SECONDS))
            assertEquals(2, created.size)
            assertNotSame(created[0], created[1])
            // 旧句柄的兄弟退出：旧句柄关闭（它是旧条目的最后离开者），新句柄不受影响。
            releaseFirst.countDown()
            first.get(30, TimeUnit.SECONDS)
            assertTrue("old handle closed by its last user", created[0].closed.get())
            assertFalse("new handle untouched while in use", created[1].closed.get())
            releaseNew.countDown()
            newHolder.get(30, TimeUnit.SECONDS)
            assertTrue("new handle closed by its own last user", created[1].closed.get())
        } finally {
            executor.shutdownNow()
        }
    }

    // 正常路径 close 抛错：没有主异常可附加，close 的失败必须直接抛给调用者，不能静默吞掉。
    @Test fun closeFailureOnTheNormalPathPropagates() {
        val r = Resource()
        var closed = 0
        val failNextClose = AtomicBoolean(true)
        val pool = RefCountedPool<String, Resource>(close = { res ->
            closed++
            res.closed.set(true)
            if (failNextClose.getAndSet(false)) throw IllegalStateException("close boom")
        })
        try {
            pool.withResource("k", createIfAbsent = { r }) { "ok" }
            throw AssertionError("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("close boom", e.message)
        }
        assertEquals(1, closed)
        assertTrue("handle was closed before the failure surfaced", r.closed.get())
        // 条目已摘除：下一次领取重新创建，不会复用已关闭的句柄。
        val fresh = Resource()
        pool.withResource("k", createIfAbsent = { fresh }) { res -> assertNotSame(r, res) }
        assertTrue(fresh.closed.get())
    }

    // block 抛错且 close 也抛错：主异常原样抛出，close 的异常作为 suppressed 附加，不被吞掉。
    @Test fun closeFailureIsSuppressedUnderThePrimaryFailure() {
        val r = Resource()
        var closed = 0
        val pool = RefCountedPool<String, Resource>(close = { _ -> closed++; throw IllegalStateException("close boom") })
        try {
            pool.withResource("k", createIfAbsent = { r }) { throw java.io.IOException("primary") }
            throw AssertionError("expected IOException")
        } catch (e: java.io.IOException) {
            assertEquals("primary", e.message)
            assertEquals(1, e.suppressed.size)
            assertTrue(e.suppressed[0] is IllegalStateException)
        }
        assertEquals(1, closed)
    }
    @Test fun `a suspending borrower resumes and cancellation returns its reference on one thread`() {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            runBlocking(dispatcher) {
                val closed = AtomicInteger()
                val pool = RefCountedPool<String, Resource> { closed.incrementAndGet() }
                val resumed = CompletableDeferred<Unit>()
                val child = launch {
                    pool.withResourceSuspending("share", { Resource() }) {
                        yield()
                        resumed.complete(Unit)
                        awaitCancellation()
                    }
                }
                withTimeout(5_000) { resumed.await() }
                assertEquals(0, closed.get())
                child.cancelAndJoin()
                assertEquals(1, closed.get())
                pool.withResourceSuspending("share", { Resource() }) { yield() }
                assertEquals(2, closed.get())
            }
        }
    }

}
