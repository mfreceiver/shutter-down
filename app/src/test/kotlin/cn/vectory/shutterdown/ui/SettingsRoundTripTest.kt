// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.AppLockContract
import cn.vectory.shutterdown.core.UiLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsRoundTripTest {
    private class Harness {
        val lock = AppLockContract().apply {
            onConfigLoaded(true)
            onForegrounded()
            onAuthResult(true)
        }
        var ended = 0
        var failures = 0
        val trip = SettingsRoundTrip(
            begin = { "settings".also { lock.beginExternalFlow(it) } },
            end = { token ->
                ended++
                lock.endExternalFlow(token)
            },
            lockBeforeReturn = lock::onDeviceLocked,
        )

        fun launch(fromSource: Boolean, start: () -> Unit = {}) {
            trip.launch(fromSource, start) { failures++ }
        }
    }

    @Test fun activityFinishesTheTripEvenAfterLockRemovesTheSourcePage() {
        val h = Harness()
        h.launch(fromSource = true)
        h.lock.onBackgrounded()
        h.lock.onForegrounded()
        assertEquals(UiLock.LOCKED, h.lock.state)
        assertFalse(h.lock.shouldPromptAuth())
        assertEquals(true, h.trip.onResume())
        assertTrue(h.lock.shouldPromptAuth())
        assertEquals(UiLock.LOCKED, h.lock.state)
        h.lock.onAuthResult(true)
        assertEquals(UiLock.UNLOCKED, h.lock.state)
    }

    @Test fun failedLaunchEndsTheFlowImmediatelyAndCanBeRetried() {
        val h = Harness()
        h.launch(fromSource = true) { throw IllegalStateException("Unable to start settings") }
        assertEquals(1, h.ended)
        assertEquals(1, h.failures)
        assertNull(h.trip.onResume())
        h.lock.onBackgrounded()
        h.lock.onForegrounded()
        assertTrue(h.lock.shouldPromptAuth())
        h.launch(fromSource = true)
        assertEquals(true, h.trip.onResume())
    }

    @Test fun repeatedResumeIsIdempotent() {
        val h = Harness()
        h.launch(fromSource = false)
        h.lock.onBackgrounded()
        h.lock.onForegrounded()
        assertEquals(false, h.trip.onResume())
        assertTrue(h.lock.claimAutoPrompt())
        assertNull(h.trip.onResume())
        assertFalse(h.lock.claimAutoPrompt())
        assertEquals(1, h.ended)
    }

    @Test fun resumeRelocksWhenSettingsOnlyPausedTheActivity() {
        val h = Harness()
        h.launch(fromSource = true)
        assertEquals(UiLock.UNLOCKED, h.lock.state)
        assertEquals(true, h.trip.onResume())
        assertEquals(UiLock.LOCKED, h.lock.state)
        assertTrue(h.lock.shouldPromptAuth())
    }
}
