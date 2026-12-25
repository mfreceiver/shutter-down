// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.ConflictDecision
import cn.vectory.shutterdown.core.ItemState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class UploadRunFeedbackTest {
    @Test fun `subscribers receive a completed result until the UI acknowledges it`() = runTest {
        val store = UploadRunFeedbackStore()
        val result = UploadRunFeedback("已停止本次上传")
        store.publish(result)

        assertSame(result, store.pending.first())
        assertSame(result, store.pending.first())

        store.acknowledge(result)
        assertNull(store.pending.first())
    }

    @Test fun `identical text is shown once per result and acknowledgement uses the displayed instance`() = runTest {
        val store = UploadRunFeedbackStore()
        val shown = mutableListOf<UploadRunFeedback>()
        val first = UploadRunFeedback("后台上传异常中断，请重试", isError = true)
        val second = UploadRunFeedback(first.text, isError = true)
        store.publish(first)
        store.publish(second)
        backgroundScope.launch {
            store.consumeWhen(MutableStateFlow(true)) { result ->
                shown += result
                if (result === second) {
                    store.acknowledge(first)
                    assertSame(second, store.pending.first())
                }
            }
        }
        runCurrent()

        assertEquals(listOf(first, second), shown)
        assertNull(store.pending.first())
    }

    @Test fun `skipping a conflict leaves a background failure pending for the task list`() = runTest {
        withUploadActions { fixture ->
            val item = fixture.conflict("a")
            val store = UploadRunHost.feedback
            val onTaskList = MutableStateFlow(false)
            val shown = mutableListOf<UploadRunFeedback>()
            backgroundScope.launch { store.consumeWhen(onTaskList) { shown += it } }

            val failure = UploadRunFeedback("后台上传异常中断，请重试", isError = true)
            try {
                store.publish(failure)
                runCurrent()
                assertTrue(shown.isEmpty())

                fixture.vm.clearDecisionFeedback()
                fixture.vm.decide(item.id, ConflictDecision.Skip)
                runCurrent()

                assertEquals(ItemState.SKIPPED, fixture.store.load(item.id).state)
                assertNull(fixture.vm.ui.value.error)
                assertNull(fixture.vm.ui.value.decisionFeedback)
                assertSame(failure, store.pending.first())
                assertTrue(shown.isEmpty())

                onTaskList.value = true
                runCurrent()
                onTaskList.value = false
                runCurrent()
                onTaskList.value = true
                runCurrent()

                assertEquals(listOf(failure), shown)
                assertNull(store.pending.first())
            } finally {
                // 进程级单例：断言失败时也不把事件泄漏到同 JVM 的后续测试。
                store.acknowledge(failure)
            }
        }
    }
}
