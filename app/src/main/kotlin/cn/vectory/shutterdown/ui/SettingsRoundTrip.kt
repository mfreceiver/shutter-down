// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

/** Main-thread state retained across Activity recreation with the lock session. */
internal class SettingsRoundTrip(
    private val begin: () -> String,
    private val end: (String) -> Unit,
    private val lockBeforeReturn: () -> Unit,
) {
    private data class Launch(val token: String, val fromSourceBrowser: Boolean)
    private var pending: Launch? = null

    fun launch(fromSourceBrowser: Boolean, start: () -> Unit, onFailure: () -> Unit) {
        if (pending != null) return
        val launch = Launch(begin(), fromSourceBrowser)
        pending = launch
        try {
            start()
        } catch (_: Exception) {
            pending = null
            end(launch.token)
            onFailure()
        }
    }

    /** Returns which entry initiated the trip, or null if this resume has no trip to finish. */
    fun onResume(): Boolean? {
        val launch = pending ?: return null
        lockBeforeReturn()
        pending = null
        end(launch.token)
        return launch.fromSourceBrowser
    }
}
