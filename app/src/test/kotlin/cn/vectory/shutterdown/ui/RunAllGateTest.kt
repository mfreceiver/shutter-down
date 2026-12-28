// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.cancellation.CancellationException

/**
 * runAllPending 聚合防重入门闩的 CAS 生命周期 host 回归（2026-11-03）：进入后重复触发
 * 被拒；**工作抛异常或协程被取消后 finally 释放，门闩必须可再次触发**——否则一次失败永久熄灭
 * 待上传 FAB。UploadViewModel 本体依赖 Android 运行时无法 JVM 实例化（见
 * [UploadViewModelStartupOrderTest] 的边界声明），这里钉住的是 runAllPending 实际使用的门闩
 * 类型与其强制的 try/finally 使用模式。
 */
class RunAllGateTest {

    @Test fun `second entry is rejected while in flight and allowed after leave`() {
        val gate = RunAllGate()
        assertTrue(gate.tryEnter())
        assertFalse("in-flight re-entry must be rejected", gate.tryEnter())
        gate.leave()
        assertTrue("leave must re-arm the gate", gate.tryEnter())
    }

    @Test fun `leave is idempotent`() {
        val gate = RunAllGate()
        gate.tryEnter(); gate.leave(); gate.leave()
        assertTrue(gate.tryEnter())
    }

    @Test fun `exception during work still re-arms via finally`() {
        val gate = RunAllGate()
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            gate.tryEnter()
            try { error("upload aggregation blew up") } finally { gate.leave() }
        }
        assertTrue("an exception must not permanently close the gate", gate.tryEnter())
    }

    @Test fun `cancellation during work still re-arms via finally`() {
        val gate = RunAllGate()
        try {
            gate.tryEnter()
            try { throw CancellationException("scope cancelled mid-run") } finally { gate.leave() }
        } catch (_: CancellationException) { }
        assertTrue("cancellation must not permanently close the gate", gate.tryEnter())
    }
}
