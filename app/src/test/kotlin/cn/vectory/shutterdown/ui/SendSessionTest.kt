// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class SendSessionTest {
    @Test fun `submission is guarded immediately and failure permits retry`() = runTest {
        withUploadActions { fixture ->
            val vm = fixture.vm
            val ids = setOf("photo")
            vm.openSend(ids)
            vm.submitSend(ids, "first", "First")
            vm.submitSend(ids, "second", "Second")
            assertEquals("first", vm.sendSession.value?.submittingTargetId)
            fixture.relockAndUnlock()
            runCurrent()
            assertEquals(ids, vm.sendSession.value?.ids)
            assertNull(vm.sendSession.value?.submittingTargetId)
            assertNotNull(vm.sendSession.value?.error)
            assertNull(vm.ui.value.error)
            vm.submitSend(ids, "second", "Second")
            assertEquals("second", vm.sendSession.value?.submittingTargetId)
            runCurrent()
            assertNotNull(vm.sendSession.value?.error)
        }
    }

    @Test fun `session survives relock and dismiss clears it`() = runTest {
        withUploadActions { fixture ->
            fixture.vm.openSend(setOf("photo"))
            fixture.relockAndUnlock()
            assertEquals(setOf("photo"), fixture.vm.sendSession.value?.ids)
            fixture.vm.dismissSend()
            assertNull(fixture.vm.sendSession.value)
        }
    }
}
