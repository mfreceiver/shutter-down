// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.content.ActivityNotFoundException
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsRoundTripInstrumentedTest {
    private val events = mutableListOf<String>()
    private val trip = SettingsRoundTrip(
        begin = { "settings" },
        end = { events += "end:$it" },
        lockBeforeReturn = { events += "locked" },
    )

    @Test fun duplicateLaunchPreservesSourceAndLocksBeforeReleasingToken() {
        trip.launch(true, { events += "started" }, { error("unexpected failure") })
        trip.launch(false, { error("duplicate launch") }, { error("duplicate failure") })
        assertEquals(true, trip.onResume())
        assertNull(trip.onResume())
        assertEquals(listOf("started", "locked", "end:settings"), events)
    }

    @Test fun missingSettingsActivityReleasesTokenBeforeReportingFailure() {
        trip.launch(false, { throw ActivityNotFoundException() }, { events += "failed" })
        assertNull(trip.onResume())
        assertEquals(listOf("end:settings", "failed"), events)
    }
}
