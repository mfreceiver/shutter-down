// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 反馈通道统一（§8.3）纯逻辑单测：[FeedbackQueue] 的同文案去重窗口、不同文案/窗口过后放行、
 * 首条必显示（对应“新消息替换旧消息、同一事件不重复反馈”的可判定部分；替换/串行由
 * FeedbackController 在主线程 scope 上保证，不在此 JVM 测试范围内）。
 */
class FeedbackQueueTest {

    private fun queue(windowMs: Long = 2_000L): Pair<FeedbackQueue, () -> Unit> {
        var now = 0L
        return FeedbackQueue(windowMs, clock = { now }) to { now += 1 }
    }

    @Test
    fun `first message always shows`() {
        val (q, _) = queue()
        assertEquals(FeedbackDecision.SHOW, q.submit("已复制"))
    }

    @Test
    fun `same text inside window is deduplicated`() {
        val (q, tick) = queue()
        q.submit("再按一次退出")
        tick() // 仍在窗口内
        assertEquals(FeedbackDecision.IGNORED_DUPLICATE, q.submit("再按一次退出"))
    }

    @Test
    fun `same text after window shows again`() {
        // 窗口 1ms：now=0 提交后推进到 now=1，1 - 0 = 1 已不小于窗口 → 再次显示。
        val (q, tick) = queue(windowMs = 1L)
        q.submit("再按一次退出")
        tick()
        assertEquals(FeedbackDecision.SHOW, q.submit("再按一次退出"))
    }

    @Test
    fun `different text inside window still shows`() {
        val (q, tick) = queue()
        q.submit("已加入 目标A 待上传")
        tick()
        assertEquals(FeedbackDecision.SHOW, q.submit("已加入 目标B 待上传"))
    }

    @Test
    fun `dedup only compares against last shown text`() {
        val (q, tick) = queue(windowMs = 1_000L)
        q.submit("A")
        tick()
        q.submit("B") // lastText 变为 B
        tick()
        assertEquals(FeedbackDecision.SHOW, q.submit("A")) // A 只与 B 比较，不与历史 A 比较
    }

    @Test
    fun `locked state drops new messages and does not replay after unlock`() {
        val (q, tick) = queue()
        q.locked = true
        assertEquals(FeedbackDecision.DROPPED_LOCKED, q.submit("已加入 目标A 待上传"))
        tick()
        q.locked = false
        // 锁定期间被丢弃的文案不记入去重状态：解锁后同文案可正常显示，但不会被自动补发。
        assertEquals(FeedbackDecision.SHOW, q.submit("已加入 目标A 待上传"))
    }

    @Test
    fun `locked drop does not disturb dedup window of an earlier shown message`() {
        val (q, tick) = queue()
        q.submit("A")
        tick()
        q.locked = true
        assertEquals(FeedbackDecision.DROPPED_LOCKED, q.submit("B"))
        q.locked = false
        tick()
        assertEquals(FeedbackDecision.IGNORED_DUPLICATE, q.submit("A")) // B 未改写 lastText
    }
}
