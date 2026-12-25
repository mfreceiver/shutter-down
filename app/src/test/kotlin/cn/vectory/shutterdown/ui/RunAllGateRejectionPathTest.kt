// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-11-05：runAllPending 的每条**拒绝路径**（gate 被占 / 无可做工作 /
 * start 被拒——单场已在进行或 FGS 启动失败）都必须释放 [RunAllGate]，一次失败不得永久熄灭
 * "全部上传"入口；只有 start 成功（运行交给宿主）时 gate 保持占用，由运行块 finally 释放。
 */
class RunAllGateRejectionPathTest {

    @Test fun `gate occupied rejects without releasing the holder`() {
        val gate = RunAllGate()
        assertTrue(gate.tryEnter()) // 模拟一场运行持有 gate
        val rejected = mutableListOf<String>()
        beginAggregateRun(gate, hasWork = { true }, start = { true }, reject = { rejected += it })
        assertEquals(listOf("上传已在进行，请勿重复触发"), rejected)
        // holder 语义不变：仍占用，直到运行块 leave
        assertFalse(gate.tryEnter())
        gate.leave()
        assertTrue(gate.tryEnter())
    }

    @Test fun `no work releases the gate immediately`() {
        val gate = RunAllGate()
        val rejected = mutableListOf<String>()
        var started = false
        beginAggregateRun(gate, hasWork = { false }, start = { started = true; true }, reject = { rejected += it })
        assertEquals(listOf("没有可开始的上传任务"), rejected)
        assertFalse(started)
        assertTrue("gate must be free after the empty-work rejection", gate.tryEnter())
    }

    @Test fun `start rejected (run already active or FGS start failed) releases the gate`() {
        val gate = RunAllGate()
        val rejected = mutableListOf<String>()
        beginAggregateRun(gate, hasWork = { true }, start = { false }, reject = { rejected += it })
        // S2：start 返回 false 时不额外弹文案（startBackgroundRun 内部已 fail），但 gate 必须释放。
        assertTrue(rejected.isEmpty())
        assertTrue("gate must be free after a rejected start", gate.tryEnter())
    }

    @Test fun `successful start holds the gate until the run block leaves it`() {
        val gate = RunAllGate()
        var leaveByRun: (() -> Unit)? = null
        var started = false
        beginAggregateRun(
            gate,
            hasWork = { true },
            start = {
                started = true
                leaveByRun = { gate.leave() } // 模拟运行块的 finally leave()
                true
            },
            reject = { error("no rejection expected") },
        )
        assertTrue(started)
        assertFalse("run in flight: gate stays held", gate.tryEnter())
        leaveByRun!!.invoke()
        assertTrue("run finished: gate released by the run's finally", gate.tryEnter())
    }
}
