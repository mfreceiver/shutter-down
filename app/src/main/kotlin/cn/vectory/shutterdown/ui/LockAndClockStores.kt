// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.core.content.edit
import android.content.Context
import android.os.SystemClock
import java.io.File
import java.time.Instant

/**
 * Pure decision behind [LockConfigStore.loadEnabled].
 * - An explicit stored value (either direction) ALWAYS wins: a user who ever touched the switch keeps
 *   that choice across upgrades (2026-11-03:老用户既有选择必须保留).
 * - No stored value + old install (private DB already existed before this lock-default-on release):
 *   pre-0.0.14 builds defaulted the toggle to OFF, so a never-toggled upgrade stays OFF.
 * - No stored value + fresh install: ON (default-on).
 * - Unreadable storage: the caller fails closed to ON without consulting this (it cannot even know
 *   whether a choice exists) — see [LockConfigStore.loadEnabled].
 */
internal object LockConfigDefaults {
    /** 2026-11-03 升级保留：null key resolves by install age — old install OFF, fresh install ON. */
    fun enabledFrom(stored: Boolean?, legacyInstall: Boolean): Boolean = stored ?: !legacyInstall
}

/**
 * §2.3 rule 8 / invariant 6 (full semantics) — with the 2026-11-03 upgrade-preservation fix:
 * the lock toggle is persisted in SharedPreferences; a FIRST INSTALL defaults to ENABLED (cold start
 * LOCKED), but an upgrade from a pre-default-on build that never touched the toggle keeps the legacy
 * OFF default, and any explicitly stored value (true OR false) is always honored.
 *
 * Old-install channel (simplest reliable): the private Room database file `shutter-down-v1.db`
 * (storage `VaultRepository.openDatabase`) existing on disk at first read. A pre-0.0.14 install that
 * ever ran the app created it; a fresh install has no database file yet at the moment this store is
 * first read (SessionViewModel is constructed before the Lab Room instance is opened). The resolved
 * no-key decision is written back immediately, so later process restarts read an explicit value and
 * the DB-exists heuristic is consulted at most once per install. A read failure stays fail-closed ON
 * and is NOT persisted (it must never clobber a possibly-stored explicit `false`).
 *
 * The Settings switch writes through here (SessionViewModel.setLockEnabled); turning it OFF requires
 * a fresh authentication confirmation first.
 */
internal class LockConfigStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("app_lock", Context.MODE_PRIVATE)

    /**
     * Explicit stored value wins; otherwise old-install → OFF (legacy default), fresh install → ON
     * (default-on); the resolved value is persisted so the install-age heuristic runs only once.
     * Any read failure fails closed to ON.
     */
    fun loadEnabled(): Boolean = try {
        if (prefs.contains(KEY)) prefs.getBoolean(KEY, true)
        else {
            val resolved = LockConfigDefaults.enabledFrom(null, legacyInstall())
            prefs.edit { putBoolean(KEY, resolved) }
            resolved
        }
    } catch (_: Exception) {
        true // fail closed: unreadable storage must not silently disable the lock
    }

    /**
     * True when this install predates the lock-default-on change: the private vault database file
     * already exists (fresh installs have not created it yet when the lock config is first read).
     */
    private fun legacyInstall(): Boolean = try {
        appContext.getDatabasePath("shutter-down-v1.db").exists()
    } catch (_: Exception) {
        false // cannot prove an old install → treat as fresh (default ON, the safe direction)
    }

    /** Settings 应用锁 switch write-through. */
    fun storeEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY, enabled) }
    }

    private companion object { const val KEY = "enabled" }
}

/** One clock sample: wall time plus two boot-stable witnesses used to detect suspect (backwards) clocks. */
internal data class ClockObservation(
    val wall: Instant,
    val elapsedRealtime: Long,
    val bootId: String,
)

/**
 * S1 startup cleanup runs only when the clock is trustworthy. A different boot id, or wall time that went
 * backwards while elapsedRealtime advanced, marks the pass suspect and the whole cleanup is skipped.
 */
internal class CleanupClockStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("cleanup_clock", Context.MODE_PRIVATE)

    fun observe(): ClockObservation = ClockObservation(
        wall = Instant.now(),
        elapsedRealtime = SystemClock.elapsedRealtime(),
        bootId = bootId(),
    )

    /** Previous sample, or null on first run / unreadable storage (no suspect signal either way). */
    fun load(): ClockObservation? = try {
        if (!prefs.contains(WALL)) null else ClockObservation(
            wall = Instant.ofEpochMilli(prefs.getLong(WALL, 0L)),
            elapsedRealtime = prefs.getLong(ELAPSED, 0L),
            bootId = prefs.getString(BOOT, null) ?: "",
        )
    } catch (_: Exception) {
        null
    }

    fun store(o: ClockObservation) {
        try {
            prefs.edit {
                putLong(WALL, o.wall.toEpochMilli())
                putLong(ELAPSED, o.elapsedRealtime)
                putString(BOOT, o.bootId)
            }
        } catch (_: Exception) {
            // A failed witness write only weakens the NEXT comparison; it never enables a deletion.
        }
    }

    /** Returns a redacted suspect reason, or null when the clock looks trustworthy for this pass. */
    fun clockSuspect(previous: ClockObservation?, current: ClockObservation): String? {
        val prev = previous ?: return null
        if (prev.bootId != current.bootId) return "boot-changed"
        if (!current.wall.isAfter(prev.wall)) return "wall-not-monotonic"
        val wallDeltaMs = current.wall.toEpochMilli() - prev.wall.toEpochMilli()
        val elapsedDeltaMs = current.elapsedRealtime - prev.elapsedRealtime
        // Wall must not run backwards relative to the same boot's monotonic clock.
        if (elapsedDeltaMs > 0 && wallDeltaMs + ALLOWANCE_MS < 0) return "wall-behind-elapsed"
        return null
    }

    private fun bootId(): String = try {
        File("/proc/sys/kernel/random/boot_id").readText().trim()
    } catch (_: Exception) {
        "unavailable"
    }

    private companion object {
        const val WALL = "wall"
        const val ELAPSED = "elapsed"
        const val BOOT = "boot"
        /** Small tolerance for scheduling jitter between the two clock reads. */
        const val ALLOWANCE_MS = 5_000L
    }
}
