// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.app.Service
import android.os.Looper
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class UploadServiceStartsTest {
    private class ServiceHarness {
        var idle = false
        var collectorCount = 0
        val events = mutableListOf<String>()
        val stops = mutableListOf<Int>()
        private var systemStartId = 0
        val starts = UploadServiceStarts(isIdle = { idle }) { id ->
            events += "stop request $id"
            // Model the framework's stopSelfResult(startId) fence.
            if (id == systemStartId) stops += id
        }

        fun start(id: Int) {
            systemStartId = id
            starts.onStart(id, promote = { events += "foreground $id" }) {
                collectorCount++
                if (idle) starts.onIdle() // immediate StateFlow replay
            }
        }
    }

    @Test fun `a run completed before service startup promotes before stopping`() {
        val service = ServiceHarness().apply { idle = true }

        service.start(1)

        assertEquals(listOf("foreground 1", "stop request 1"), service.events)
        assertEquals(listOf(1), service.stops)
    }

    @Test fun `real service promotes a fast completed run and stops by its start id`() {
        val controller = Robolectric.buildService(UploadService::class.java).create()
        val service = controller.get()
        try {
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 7))
            shadowOf(Looper.getMainLooper()).idle()
            val shadow = shadowOf(service)
            assertNotNull(shadow.lastForegroundNotification)
            assertEquals(7, shadow.stopSelfResultId)
        } finally {
            controller.destroy()
        }
    }

    @Test fun `repeated starts reuse the collector and stop even without another idle emission`() {
        val service = ServiceHarness()
        service.start(1)
        service.start(2)
        assertEquals(emptyList<Int>(), service.stops)

        service.idle = true
        service.starts.onIdle()
        service.start(3)

        assertEquals(1, service.collectorCount)
        assertEquals(listOf(2, 3), service.stops)
        assertEquals(
            listOf("foreground 1", "foreground 2", "stop request 2", "foreground 3", "stop request 3"),
            service.events,
        )
    }

    @Test fun `a timeout for an old start cannot stop the newer active start`() {
        val service = ServiceHarness()
        service.start(1)
        service.start(2)

        service.starts.onTimeout(1)
        assertEquals(listOf("foreground 1", "foreground 2", "stop request 1"), service.events)
        assertEquals(emptyList<Int>(), service.stops)

        service.starts.onTimeout(2)
        assertEquals(listOf(2), service.stops)
    }

    @Test fun `a delayed idle callback rechecks the current run before stopping`() {
        val service = ServiceHarness()
        service.start(1)
        service.start(2)

        service.starts.onIdle()
        assertEquals(emptyList<Int>(), service.stops)

        service.idle = true
        service.starts.onIdle()
        assertEquals(listOf(2), service.stops)
    }

    @Test fun `foreground service launch failure clears the run and permits a retry`() = runTest {
        var starts = 0
        var ran = 0
        val host = UploadRunRuntime(backgroundScope) {
            starts++
            if (starts == 1) error("foreground launch unavailable")
        }
        val app = RuntimeEnvironment.getApplication()
        val run = suspend {
            ran++
            UploadRunFeedback("completed")
        }

        assertFalse(host.launchRun(app, 1, block = run))
        assertFalse(host.isActive)
        assertEquals(0, ran)
        val failure = requireNotNull(host.feedback.pending.first())
        assertTrue(failure.isError)
        host.feedback.acknowledge(failure)

        assertTrue(host.launchRun(app, 1, block = run))
        assertTrue(host.isActive)
        runCurrent()
        assertFalse(host.isActive)
        assertEquals(2, starts)
        assertEquals(1, ran)
        assertEquals("completed", host.feedback.pending.first()?.text)
    }
}
