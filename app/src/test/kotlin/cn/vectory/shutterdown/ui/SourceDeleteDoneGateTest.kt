// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SourceDelete 状态的 entry 绑定回归守护：activity 级 VM 的 StateFlow 跨页面存续，
 * 状态若不绑定“产生它的那次进入”，下一次进入的首帧就会读到旧终态。
 *
 * STATED TEST BOUNDARY：真实 [SourceDeleteViewModel] 无法在 :app JVM 单测构造
 * （AndroidViewModel + Application + Room + MediaStore，无 Robolectric）。这里覆盖的是
 * VM 内状态绑定/提交的精确机制 [SourceDeleteDoneGate]（纯 JVM，无 Android类型），
 * 以真实 MutableStateFlow 驱动，对应 begin/leave/状态提交的真实交错。
 * （2026-11-04 移除结果跟进后，Done 消费机制已删；保留代次/原子提交/owner-leave。）
 */
class SourceDeleteDoneGateTest {

    private fun flowOf(state: SourceDeleteUiState) = kotlinx.coroutines.flow.MutableStateFlow(state)

    /** 基线：begin 置 Loading，当前 entry 的提交被采纳；离页后同 entry 过时。 */
    @Test fun `entry lifecycle - current entry is fresh until invalidated`() {
        val gate = SourceDeleteDoneGate()
        val entry = gate.nextEntry()
        assertFalse(gate.isStale(entry))
        gate.invalidate() // onDispose
        assertTrue(gate.isStale(entry))
        val entryB = gate.nextEntry()
        assertFalse(gate.isStale(entryB))
    }

    /** 交错：A 过了 stale 检查后在提交前“挂起”（begin(B) 插入），
     *  A 恢复后的提交必须被拒——原子提交段的核对在提交时刻完成，不是过检后直接写。 */
    @Test fun `commit is rejected when entry is superseded after an earlier stale check passed`() {
        val gate = SourceDeleteDoneGate()
        val entryA = gate.nextEntry()
        val flow = flowOf(SourceDeleteUiState.Loading)
        assertFalse("前置：A 此刻尚未过时", gate.isStale(entryA)) // A 的旧式 stale 检查点已过
        val entryB = gate.nextEntry() // 挂起窗口内：B begin（并可发布自己的状态）
        assertTrue(gate.commit(entryB, flow) { SourceDeleteUiState.Loading })
        // A 恢复提交：必须被拒，body 不执行（不得覆盖 B）。
        assertFalse("A 的迟到提交必须被拒", gate.commit(entryA, flow) { SourceDeleteUiState.Done(entryA) })
        assertFalse("B 的状态未被 A 覆盖", flow.value is SourceDeleteUiState.Done)
        // B 自己的提交仍正常落地。
        assertTrue(gate.commit(entryB, flow) { SourceDeleteUiState.Done(entryB) })
    }

    /** 交错：begin(B) 之后才到达的 dispose(A) 不得作废 B 的代次。 */
    @Test fun `delayed dispose of previous entry does not invalidate newer entry`() {
        val gate = SourceDeleteDoneGate()
        val entryA = gate.nextEntry()
        val entryB = gate.nextEntry() // 过渡期：B 已 begin，A 的 composition 延后 onDispose
        assertFalse("旧 owner 的 leave 不得作废 B", gate.leave(entryA))
        assertFalse("B 仍是当前代次", gate.isStale(entryB))
        // 当前 owner 自己的离页仍正常作废。
        assertTrue(gate.leave(entryB))
        assertTrue(gate.isStale(entryB))
    }

    private val failed = SourceDeleteUiState.Failed(
        cn.vectory.shutterdown.core.UserMessage(
            "没有可删除的照片", "未指定要删除原片的照片；未发起删除。",
            null, cn.vectory.shutterdown.core.UserMessageSeverity.NEUTRAL, false))

    /** 删源页回归：上一次 Failed 之后再次进入，首帧（begin 尚未置 Loading）不得触发自动退出。 */
    @Test fun `previous Failed does not trigger auto exit on next entry first frame`() {
        val gate = SourceDeleteDoneGate()
        val flow = flowOf(SourceDeleteUiState.Loading)
        val entryA = gate.nextEntry()
        assertTrue(gate.commit(entryA, flow) { failed })
        assertTrue("前置：本次进入确实会自动退出",
            sourceDeleteAutoExit(flow.value, alreadyLaunched = false, systemReturned = false)
                is SourceDeleteAutoExit.Leave)
        assertTrue(gate.leave(entryA, flow)) // 屏幕 onDispose
        // 下一次进入的首帧：begin() 尚未执行（LaunchedEffect 在首帧之后），状态必须已是 Loading。
        assertTrue(flow.value is SourceDeleteUiState.Loading)
        assertTrue(sourceDeleteAutoExit(flow.value, alreadyLaunched = false, systemReturned = false)
            is SourceDeleteAutoExit.None)
    }

    /** 上一次 Done 同理：下一次首帧不得停在 Done 的 ReturnOnly 占位。 */
    @Test fun `previous Done is cleared on leave`() {
        val gate = SourceDeleteDoneGate()
        val flow = flowOf(SourceDeleteUiState.Loading)
        val entryA = gate.nextEntry()
        assertTrue(gate.commit(entryA, flow) { SourceDeleteUiState.Done(entryA) })
        assertTrue(gate.leave(entryA, flow))
        assertTrue(flow.value is SourceDeleteUiState.Loading)
    }

    /** 旧 owner 延后的 leave（entry 已被新 begin 覆盖）不重置新屏幕的状态。 */
    @Test fun `stale owner leave does not reset newer entry state`() {
        val gate = SourceDeleteDoneGate()
        val flow = flowOf(SourceDeleteUiState.Loading)
        val entryA = gate.nextEntry()
        val entryB = gate.nextEntry()
        assertTrue(gate.commit(entryB, flow) { SourceDeleteUiState.Preparing })
        assertFalse(gate.leave(entryA, flow))
        assertTrue("B 的状态未被 A 的延后 leave 冲掉", flow.value is SourceDeleteUiState.Preparing)
    }

    /** leave 的 owner 匹配但被并发 supersede 的兜底：leave 自身也是原子判定+作废。 */
    @Test fun `leave of current owner invalidates exactly that entry`() {
        val gate = SourceDeleteDoneGate()
        val entry = gate.nextEntry()
        assertTrue(gate.leave(entry))
        assertTrue(gate.isStale(entry))
        // 再来一次（重复 onDispose）：entry 已不是当前代次，不得再次推进/误伤。
        assertFalse(gate.leave(entry))
    }
}
