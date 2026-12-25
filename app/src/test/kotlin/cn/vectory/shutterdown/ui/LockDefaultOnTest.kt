// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.AppLockContract
import cn.vectory.shutterdown.core.UiLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Default-on; upgrades keep the existing choice (2026-11-03).
 * STATED TEST BOUNDARY (honest scope): :app has no Robolectric, so [LockConfigStore]'s
 * SharedPreferences / DB-existence IO is not exercised here; what IS covered is the exact default
 * decision it delegates to ([LockConfigDefaults]) and the core contract behavior the cold start
 * leans on. The store's own contract (explicit value wins → no-key resolves by install age →
 * resolved value persisted → read failure fail-closed ON, unpersisted) is documented on the class.
 */
class LockDefaultOnTest {

    @Test fun `first install (no stored value) defaults the lock ON`() {
        assertTrue(LockConfigDefaults.enabledFrom(null, legacyInstall = false))
    }

    @Test fun `old install with no stored value keeps the legacy OFF default`() {
        // Pre-0.0.14 builds defaulted the toggle to OFF; an upgrade that never toggled keeps OFF.
        assertFalse(LockConfigDefaults.enabledFrom(null, legacyInstall = true))
    }

    @Test fun `an explicit user choice always wins over install age`() {
        assertTrue(LockConfigDefaults.enabledFrom(true, legacyInstall = true))
        assertTrue(LockConfigDefaults.enabledFrom(true, legacyInstall = false))
        assertFalse(LockConfigDefaults.enabledFrom(false, legacyInstall = true))
        assertFalse(LockConfigDefaults.enabledFrom(false, legacyInstall = false))
    }

    @Test fun `cold start with the lock enabled begins LOCKED and stays locked until auth`() {
        val lock = AppLockContract()
        lock.onConfigLoaded(true)
        assertEquals(UiLock.LOCKED, lock.state)
        // Returning to the foreground while still locked changes nothing; only onAuthResult unlocks.
        lock.onForegrounded()
        assertEquals(UiLock.LOCKED, lock.state)
        lock.onAuthResult(true)
        assertEquals(UiLock.UNLOCKED, lock.state)
    }

    @Test fun `cold start with the lock disabled (legacy upgrade) never locks`() {
        val lock = AppLockContract()
        lock.onConfigLoaded(false)
        assertEquals(UiLock.UNLOCKED, lock.state)
    }

    @Test fun `relock on background is immediate (zero grace) and bumps the epoch`() {
        val lock = AppLockContract()
        lock.onConfigLoaded(true)
        lock.onForegrounded()
        lock.onAuthResult(true)
        val before = lock.epoch
        lock.onBackgrounded()
        assertEquals(UiLock.LOCKED, lock.state)
        assertTrue(lock.epoch > before)
    }
}
