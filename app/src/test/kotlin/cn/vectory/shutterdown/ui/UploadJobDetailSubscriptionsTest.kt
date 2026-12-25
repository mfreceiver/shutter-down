// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.TargetSnapshot
import cn.vectory.shutterdown.core.UploadJobDetail
import java.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UploadJobDetailSubscriptionsTest {
    @Test fun `same job shares one subscription and leaving releases it and resets to loading`() = runTest {
        val starts = mutableMapOf<String, Int>()
        val active = mutableSetOf<String>()
        val detail = UploadJobDetail(
            "a", TargetSnapshot("server", "share", "", 1), "NAS", "share/", false,
            emptyList(), emptyList(), Instant.EPOCH, false,
        )
        val subscriptions = UploadJobDetailSubscriptions(backgroundScope, { id ->
            flow {
                check(active.add(id)) { "more than one active subscription for $id" }
                starts[id] = starts.getOrDefault(id, 0) + 1
                try {
                    emit(detail.takeIf { it.jobId == id })
                    awaitCancellation()
                } finally {
                    active.remove(id)
                }
            }
        }, StandardTestDispatcher(testScheduler))

        val a = subscriptions["a"]
        assertEquals(UploadJobDetailState.Loading, a.value)
        val jobScreen = backgroundScope.launch { a.collect {} }
        runCurrent()
        repeat(5) { assertSame(a, subscriptions["a"]) }
        val conflictScreen = backgroundScope.launch { subscriptions["a"].collect {} }
        runCurrent()
        assertEquals(mapOf("a" to 1), starts)
        assertEquals(UploadJobDetailState.Loaded(detail), a.value)

        jobScreen.cancel()
        runCurrent()
        assertEquals(setOf("a"), active)
        conflictScreen.cancel()
        // 2026-11-28：最后一个订阅者离开后保留 5s 热缓存，避免旋转/切页闪「正在读取任务…」；
        // 5s 内重新进入不重订阅（starts 不变），超过 5s 才真正释放上游订阅并回到 Loading。
        val b = subscriptions["b"]
        assertEquals(UploadJobDetailState.Loading, b.value)
        val reconcileScreen = backgroundScope.launch { b.collect {} }
        runCurrent()
        // 「a」仍在 5s 宽限期内：上游订阅尚未释放，状态也仍是已加载的 detail（不闪 Loading）。
        assertEquals(setOf("a", "b"), active)
        assertEquals(UploadJobDetailState.Loaded(detail), a.value)
        assertEquals(UploadJobDetailState.Missing, b.value)

        reconcileScreen.cancel()
        advanceTimeBy(5_001)
        runCurrent()
        assertTrue("grace elapsed: upstream subscriptions released", active.isEmpty())
        assertEquals(UploadJobDetailState.Loading, a.value)
        assertEquals(UploadJobDetailState.Loading, b.value)

        val reopen = backgroundScope.launch { a.collect {} }
        runCurrent()
        assertEquals(setOf("a"), active)
        assertEquals(mapOf("a" to 2, "b" to 1), starts)
        reopen.cancel()
        advanceTimeBy(5_001)
        runCurrent()
        assertEquals(emptySet<String>(), active)
    }
}
