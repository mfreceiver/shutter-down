// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.SourceAccess
import cn.vectory.shutterdown.core.SourceBucket
import cn.vectory.shutterdown.core.SourceCandidateRow
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * 回归守护：相册刷新 latest-wins。旧实现是
 * check-then-write——`if (!stale()) mutableSource.update { ... }` 的检查与写入非原子，
 * 旧请求 A 过检后被暂停，新请求 B 发布并完成后，A 恢复仍可覆盖新状态（DENIED 分支还会
 * 清掉 B 请求下用户的新勾选）。
 *
 * STATED TEST BOUNDARY（与 SourceSelectionExitTest 一致）：真实 [ImportFlowViewModel] 无法在
 * :app JVM 单测构造（AndroidViewModel + Application + Room + Keystore，无 Robolectric）。
 * 这里覆盖的是 ViewModel 在 StateFlow.update CAS lambda 内调用的精确转移对象
 * [SourceRefreshTransitions]，以可控交错序列驱动——begin/commit 的每个调用对应
 * refreshAccessAndLoad 主线程发布与 IO 线程结果提交的真实交错。
 */
class SourceRefreshLatestWinsTest {

    private fun row(mediaId: Long, bucketId: Long) = SourceCandidateRow(
        mediaId = mediaId, bucketId = bucketId, bucketName = "Camera",
        displayName = "IMG_$mediaId.jpg",
        sourceIdentity = "content://media/external/images/media/$mediaId",
        dateTakenMs = null,
    )

    private fun buckets(bucketId: Long) = listOf(
        SourceBucket(bucketId = bucketId, bucketName = "Bucket$bucketId", items = listOf(row(1, bucketId))),
    )

    @Test fun `initial and first in flight state have no checked access verdict`() {
        val initial = SourceBrowserUiState()
        assertFalse(initial.accessChecked)
        val loading = SourceRefreshTransitions.begin(initial, 1L)
        assertFalse(loading.accessChecked)
        assertTrue(loading.loading)
    }

    @Test fun `denied commit records a checked verdict and a refresh retains it`() {
        val loading = SourceRefreshTransitions.begin(SourceBrowserUiState(), 1L)
        val denied = SourceRefreshTransitions.commitDenied(loading, 1L)
        assertTrue(denied.accessChecked)
        assertFalse(denied.loading)
        assertEquals(SourceAccess.DENIED, denied.access)
        assertTrue(SourceRefreshTransitions.begin(denied, 2L).accessChecked)
    }

    @Test fun `success and query error both record a checked verdict`() {
        val loading = SourceRefreshTransitions.begin(SourceBrowserUiState(), 1L)
        for (access in listOf(SourceAccess.FULL, SourceAccess.PARTIAL)) {
            val ok = SourceRefreshTransitions.commitSuccess(loading, 1L, access, buckets(20L))
            assertTrue(ok.accessChecked)
            assertFalse(ok.loading)
            assertEquals(access, ok.access)

            val failed = SourceRefreshTransitions.commitError(loading, 1L, access, "读取相册失败")
            assertTrue(failed.accessChecked)
            assertFalse(failed.loading)
            assertEquals(access, failed.access)
            assertEquals("读取相册失败", failed.queryError)
        }
    }

    @Test fun `stale results cannot publish the first checked permission verdict`() {
        val older = SourceRefreshTransitions.begin(SourceBrowserUiState(), 1L)
        val latest = SourceRefreshTransitions.begin(older, 2L)
        assertSame(latest, SourceRefreshTransitions.commitDenied(latest, 1L))
        assertSame(latest, SourceRefreshTransitions.commitSuccess(latest, 1L, SourceAccess.FULL, buckets(20L)))
        assertSame(latest, SourceRefreshTransitions.commitError(latest, 1L, SourceAccess.PARTIAL, "读取相册失败"))
        assertFalse(latest.accessChecked)
        assertTrue(latest.loading)
    }

    /** A 已过校验、尚未提交结果时，B 启动并完成——终态必须属于 B，A 的迟到 DENIED 不得落地。 */
    @Test fun `late denied result of request A cannot override completed newer request B`() {
        // 请求 A（generation 1）发布，IO 查询已返回 access=DENIED（旧实现的 stale() 检查点已过）。
        var state = SourceRefreshTransitions.begin(SourceBrowserUiState(), 1L)
        // 新请求 B（generation 2）发布并完成：成功返回 FULL 相册。
        state = SourceRefreshTransitions.begin(state, 2L)
        state = SourceRefreshTransitions.commitSuccess(state, 2L, SourceAccess.FULL, buckets(20L))
        assertEquals(SourceAccess.FULL, state.access)
        assertEquals(listOf(20L), state.buckets.map { it.bucketId })

        // 交错点：A 的结果此刻才提交（旧实现会无条件清空 buckets/selectedIds）。
        state = SourceRefreshTransitions.commitDenied(state, 1L)
        assertEquals("A 的 DENIED 不得覆盖 B 的结果", SourceAccess.FULL, state.access)
        assertEquals("B 的相册数据不得被清空", listOf(20L), state.buckets.map { it.bucketId })
    }

    /** 交错点在“用户已在 B 请求下勾选”之后：A 的迟到 DENIED 不得清掉新勾选。 */
    @Test fun `late denied result cannot clear selection made under a newer request`() {
        var state = SourceRefreshTransitions.begin(SourceBrowserUiState(), 1L)
        state = SourceRefreshTransitions.begin(state, 2L)
        state = SourceRefreshTransitions.commitSuccess(state, 2L, SourceAccess.FULL, buckets(20L))
        // 用户在 B 的相册里勾选。
        state = SourceSelectionTransitions.toggle(state, 1L)
        assertEquals(setOf(1L), state.selectedIds)

        state = SourceRefreshTransitions.commitDenied(state, 1L)
        assertEquals("A 的 DENIED 不得清掉 B 下的勾选", setOf(1L), state.selectedIds)
        assertEquals(SourceAccess.FULL, state.access)
    }

    /** A 的迟到失败结果同样作废：不得在 B 的成功状态上叠错误文案/loading。 */
    @Test fun `late failed result of request A is discarded after B succeeds`() {
        var state = SourceRefreshTransitions.begin(SourceBrowserUiState(), 7L)
        state = SourceRefreshTransitions.begin(state, 8L)
        state = SourceRefreshTransitions.commitSuccess(state, 8L, SourceAccess.FULL, buckets(8L))
        state = SourceRefreshTransitions.commitError(state, 7L, SourceAccess.FULL, "读取相册失败")
        assertFalse(state.loading)
        assertNull("B 成功后不得残留 A 的错误文案", state.queryError)
    }

    /** 同代提交正常落地（latest-wins 不得误伤自己这一代）。 */
    @Test fun `same-generation commits apply normally`() {
        var state = SourceRefreshTransitions.begin(SourceBrowserUiState(), 3L)
        state = SourceRefreshTransitions.commitSuccess(state, 3L, SourceAccess.FULL, buckets(30L))
        state = SourceSelectionTransitions.toggle(state, 1L)
        state = SourceRefreshTransitions.commitDenied(state, 3L)
        assertEquals(SourceAccess.DENIED, state.access)
        assertEquals(emptyList<Long>(), state.buckets.map { it.bucketId })
        assertEquals("同代 DENIED 仍按契约清空勾选", emptySet<Long>(), state.selectedIds)
    }

    /** begin 之后的 loading 中间态属于最新一代，不被更早请求的迟到提交打断。 */
    @Test fun `late old result cannot cancel newer request loading state`() {
        var state = SourceRefreshTransitions.begin(SourceBrowserUiState(), 1L)
        state = SourceRefreshTransitions.begin(state, 2L)
        assertEquals(true, state.loading)
        state = SourceRefreshTransitions.commitDenied(state, 1L)
        assertEquals("A 不得把 B 的 loading 抢先结束", true, state.loading)
    }

    /** 不属于任何一代的默认状态（generation 0）不会被 generation 0 之外的结果污染——空操作语义。 */
    @Test fun `commit on default state with unmatched generation is a no-op`() {
        val fresh = SourceBrowserUiState()
        assertSame(fresh, SourceRefreshTransitions.commitDenied(fresh, 99L))
        assertSame(fresh, SourceRefreshTransitions.commitError(fresh, 99L, SourceAccess.FULL, "x"))
    }

    /** 迟到的旧代 Success 也不得落地：不得把 B 的相册/activeBucket 换成 A 的旧数据（与 DENIED
     *  分支同构的 stale 写入，此前测试未覆盖）。 */
    @Test fun `late success result of request A is discarded after B succeeds`() {
        var state = SourceRefreshTransitions.begin(SourceBrowserUiState(), 1L)
        state = SourceRefreshTransitions.commitSuccess(state, 1L, SourceAccess.FULL, buckets(10L))
        assertEquals(listOf(10L), state.buckets.map { it.bucketId })
        state = SourceRefreshTransitions.begin(state, 2L)
        state = SourceRefreshTransitions.commitSuccess(state, 2L, SourceAccess.FULL, buckets(20L))
        // A 的迟到成功提交：buckets 与 activeBucketId 都不得回到 A 的旧数据。
        state = SourceRefreshTransitions.commitSuccess(state, 1L, SourceAccess.FULL, buckets(10L))
        assertEquals("A 的相册数据不得覆盖 B", listOf(20L), state.buckets.map { it.bucketId })
        assertEquals(20L, state.activeBucketId)
    }

    /**
     * 真 CAS 竞争（顺序调用转移不是竞争）。用真实 MutableStateFlow 驱动：
     * 先 begin(1) 让 A 真正持有 generation 1（初版在默认 generation=0 上提交 A 的 gen 1，
     * 首轮本就是 no-op，竞争未被证明）。A 的 update lambda 进入后、返回前被 barrier 暂停；
     * B 在此窗口 begin(2) 并完成；A 恢复时 CAS 失败、lambda 重放（以 B 改写后的状态为输入
     * 重新判定）——必须实际经历重试（lambda 执行 ≥2 次），且终态保持 B。
     */
    @Test fun `real cas retry keeps newer request B when A update lambda pauses inside the window`() {
        val flow = kotlinx.coroutines.flow.MutableStateFlow(SourceBrowserUiState())
        val aEnteredBarrier = java.util.concurrent.Semaphore(0)
        val releaseA = java.util.concurrent.Semaphore(0)
        // barrier 只挡第一次 lambda 执行：CAS 失败后 update 会重放 lambda，第二次必须直通，
        // 否则会再次等一个已消费的 permit（死锁）。
        val pausedOnce = java.util.concurrent.atomic.AtomicBoolean(false)
        val lambdaRuns = java.util.concurrent.atomic.AtomicInteger(0)
        runBlocking {
            // A 先 begin：此后的任何提交都属于“旧代次迟到”路径，而非首轮 no-op。
            flow.update { SourceRefreshTransitions.begin(it, 1L) }
            val a = launch(Dispatchers.Default) {
                flow.update { state ->
                    lambdaRuns.incrementAndGet()
                    if (pausedOnce.compareAndSet(false, true)) {
                        aEnteredBarrier.release()
                        releaseA.acquire() // A 的判定与写入之间被暂停（旧 check-then-write 的窗口）
                    }
                    SourceRefreshTransitions.commitDenied(state, 1L)
                }
            }
            assertTrue(aEnteredBarrier.tryAcquire(5, java.util.concurrent.TimeUnit.SECONDS))
            // 窗口内：B 发布并完成（FULL 相册 + 用户勾选）。
            flow.update { SourceRefreshTransitions.begin(it, 2L) }
            flow.update { SourceRefreshTransitions.commitSuccess(it, 2L, SourceAccess.FULL, buckets(20L)) }
            flow.update { SourceSelectionTransitions.toggle(it, 1L) }
            releaseA.release()
            a.join()
        }
        assertTrue("A 的 lambda 必须经历 CAS 失败重试（实际执行 ${lambdaRuns.get()} 次）",
            lambdaRuns.get() >= 2)
        assertEquals("A 的 CAS 重试后终态必须保持 B", SourceAccess.FULL, flow.value.access)
        assertEquals(listOf(20L), flow.value.buckets.map { it.bucketId })
        assertEquals("A 恢复后的 DENIED 提交不得清掉 B 下的勾选", setOf(1L), flow.value.selectedIds)
    }
}
