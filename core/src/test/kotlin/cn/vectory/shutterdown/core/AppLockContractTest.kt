// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Invariant 6 / docs/design §2.3: the JVM-testable core of the app-lock state machine. */
class AppLockContractTest {
    private fun unlockedForeground(lock: AppLockContract): AppLockContract {
        lock.onConfigLoaded(true); lock.onForegrounded(); lock.onAuthResult(true)
        return lock
    }

    @Test fun `a gesture is rejected by a new session at the same epoch`() {
        val old = unlockedForeground(AppLockContract())
        val current = unlockedForeground(AppLockContract())
        val gesture = requireNotNull(old.gestureOrNull(Instant.EPOCH))
        val fresh = requireNotNull(current.gestureOrNull(Instant.EPOCH))

        assertEquals(gesture.lockEpoch, fresh.lockEpoch)
        assertTrue(old.isCurrent(gesture))
        assertFalse(current.isCurrent(gesture))
        assertTrue(current.isCurrent(fresh))
    }

    @Test fun `worker sees the new epoch and rejects an old gesture after relock and unlock`() {
        val lock = unlockedForeground(AppLockContract())
        val old = requireNotNull(lock.gestureOrNull(Instant.EPOCH))
        val workerStarted = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val result = worker.submit<UnlockedUserGesture?> {
                assertTrue(lock.isCurrent(old))
                workerStarted.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                // No writer-to-reader latch after the transition: the lock publishes its own snapshot.
                while (!Thread.currentThread().isInterrupted && System.nanoTime() < deadline) {
                    val current = lock.gestureOrNull(Instant.EPOCH)
                    if (current != null && current.lockEpoch > old.lockEpoch) {
                        assertFalse(lock.isCurrent(old))
                        assertTrue(lock.isCurrent(current))
                        return@submit current
                    }
                    Thread.yield()
                }
                null
            }
            assertTrue(workerStarted.await(5, TimeUnit.SECONDS))
            lock.onBackgrounded()
            lock.onForegrounded()
            lock.onAuthResult(true)
            assertEquals(old.lockEpoch + 1, result.get(6, TimeUnit.SECONDS)?.lockEpoch)
        } finally {
            worker.shutdownNow()
        }
    }

    @Test fun `cold start with lock enabled begins LOCKED and masked before config`() {
        val lock = AppLockContract()
        assertEquals(UiLock.MASKED_UNKNOWN, lock.state)
        assertFalse(lock.shouldPromptAuth()) // masked: neither foreground nor locked-known yet
        lock.onConfigLoaded(true)
        assertEquals(UiLock.LOCKED, lock.state)
    }

    @Test fun `background then foreground must relock and allow exactly one auto prompt per epoch`() {
        val lock = unlockedForeground(AppLockContract())
        lock.onBackgrounded() // 0 grace
        assertEquals(UiLock.LOCKED, lock.state)
        assertNull(lock.gestureOrNull(Instant.now())) // gestures invalidated by the epoch bump
        lock.onForegrounded()
        assertTrue(lock.shouldPromptAuth())
        assertTrue(lock.claimAutoPrompt())
        assertFalse("auto prompt fires at most once per epoch", lock.claimAutoPrompt())
        // The failed/cancelled prompt stays LOCKED; a manual unlock still works in the same epoch.
        lock.onAuthResult(false)
        assertEquals(UiLock.LOCKED, lock.state)
        lock.onAuthResult(true)
        assertEquals(UiLock.UNLOCKED, lock.state)
    }

    @Test fun `rotation does not relock - caller skips onBackgrounded when isChangingConfigurations G6`() {
        val lock = unlockedForeground(AppLockContract())
        // Rotation: no onBackgrounded call, contract stays unlocked and foreground across recreation.
        assertEquals(UiLock.UNLOCKED, lock.state)
        assertTrue(lock.gestureOrNull(Instant.now()) != null)
        val gesture = lock.gestureOrNull(Instant.now())!!
        assertTrue("same-epoch gesture survives rotation", lock.isCurrent(gesture))
    }

    @Test fun `external flow defers prompt and stale endExternal cannot clear a newer flow`() {
        val lock = AppLockContract()
        lock.onConfigLoaded(true); lock.onForegrounded()
        assertTrue(lock.shouldPromptAuth())
        val token = "picker"
        lock.beginExternalFlow(token)
        assertFalse("prompt deferred while the system flow is in flight", lock.shouldPromptAuth())
        assertFalse(lock.claimAutoPrompt())
        // A picker round trip passes through onStop: background relocks (epoch++), foreground returns —
        // but the prompt STAYS deferred until the flow's own endExternalFlow.
        lock.onBackgrounded(); lock.onForegrounded()
        assertFalse(lock.shouldPromptAuth())
        lock.endExternalFlow("stale-other") // wrong token does not end the flow
        assertFalse(lock.shouldPromptAuth())
        lock.endExternalFlow(token)
        assertTrue(lock.shouldPromptAuth())
    }

    @Test fun `relock-exempt flow keeps UNLOCKED across background and return, gestures stay stale`() {
        val lock = unlockedForeground(AppLockContract())
        val before = lock.gestureOrNull(Instant.now())!!
        lock.beginExternalFlow("share", exemptsRelock = true)
        lock.onBackgrounded()
        assertEquals("share trip does not relock", UiLock.UNLOCKED, lock.state)
        assertFalse("epoch bumped: pre-trip gesture is stale", lock.isCurrent(before))
        assertNull("not foreground: no new gesture while away", lock.gestureOrNull(Instant.now()))
        lock.onForegrounded()
        assertEquals(UiLock.UNLOCKED, lock.state)
        assertFalse(lock.shouldPromptAuth())
        lock.endExternalFlow("share")
        assertEquals(UiLock.UNLOCKED, lock.state)
        assertTrue("fresh gesture after return", lock.gestureOrNull(Instant.now())?.let(lock::isCurrent) == true)
    }

    @Test fun `after the exempt flow ends the next background locks immediately with zero grace`() {
        val lock = unlockedForeground(AppLockContract())
        lock.beginExternalFlow("share", exemptsRelock = true)
        lock.onBackgrounded(); lock.onForegrounded()
        lock.endExternalFlow("share")
        lock.onBackgrounded()
        assertEquals(UiLock.LOCKED, lock.state)
    }

    @Test fun `exemption is not granted by default flows`() {
        val plain = unlockedForeground(AppLockContract())
        plain.beginExternalFlow("picker")
        plain.onBackgrounded()
        assertEquals(UiLock.LOCKED, plain.state)
    }

    @Test fun `exempt begin while already in the background does not grant the exemption (foreground gate)`() {
        val lock = unlockedForeground(AppLockContract())
        lock.beginExternalFlow("share", exemptsRelock = true)
        lock.onBackgrounded()
        // exemption kept the lock open: UNLOCKED yet foreground=false
        assertEquals(UiLock.UNLOCKED, lock.state)
        assertNull(lock.gestureOrNull(Instant.now()))
        // a second SHARE exemption begun while in the background: `exemptsRelock && foreground` must be false
        lock.beginExternalFlow("share-2", exemptsRelock = true)
        lock.onForegrounded(); lock.onBackgrounded()
        assertEquals(UiLock.LOCKED, lock.state)
    }

    @Test fun `after onDeviceLocked the open external flow still defers the prompt until the app drops it`() {
        val lock = unlockedForeground(AppLockContract())
        lock.beginExternalFlow("share", exemptsRelock = true)
        lock.onBackgrounded()
        lock.onDeviceLocked()
        lock.onForegrounded()
        assertEquals(UiLock.LOCKED, lock.state)
        // core alone does not end the flow: the app (SessionViewModel.deviceLocked -> shareFlow.drop) must do it first
        assertFalse(lock.shouldPromptAuth())
        lock.endExternalFlow("share")
        assertTrue(lock.shouldPromptAuth())
    }

    // ---- 60 s time-limited share exemption (2026-11-04option B) ----

    private class Clock(var ms: Long = 1_000L) { val fn: () -> Long = { ms } }

    private fun shareTrip(clock: Clock): AppLockContract {
        val lock = unlockedForeground(AppLockContract(clock.fn))
        lock.beginExternalFlow("share", exemptsRelock = true) // registered at clock.ms
        lock.onBackgrounded()                                  // share sheet covers the app
        assertEquals(UiLock.UNLOCKED, lock.state)
        return lock
    }

    @Test fun `return within 60 s does not lock`() {
        val c = Clock(); val lock = shareTrip(c)
        c.ms += 59_900
        val epoch = lock.epoch
        lock.onForegrounded()
        assertEquals(UiLock.UNLOCKED, lock.state)
        assertEquals("no extra epoch bump inside the window", epoch, lock.epoch)
        lock.endExternalFlow("share") // MainActivity.onResume
        assertEquals(UiLock.UNLOCKED, lock.state)
    }

    @Test fun `boundary - exactly 60 s is still exempt and 1 ms later is not`() {
        val c1 = Clock(); val l1 = shareTrip(c1)
        c1.ms += AppLockContract.SHARE_EXEMPTION_MS
        l1.onForegrounded()
        assertEquals(UiLock.UNLOCKED, l1.state)
        val c2 = Clock(); val l2 = shareTrip(c2)
        c2.ms += AppLockContract.SHARE_EXEMPTION_MS + 1
        l2.onForegrounded()
        assertEquals(UiLock.LOCKED, l2.state)
    }

    @Test fun `return after 60 s locks before onResume, bumps epoch, and ending the flow does not unlock`() {
        val c = Clock(); val lock = shareTrip(c)
        val epochBefore = lock.epoch
        c.ms += 60_000 + 500
        lock.onForegrounded()                   // Activity.onStart: earliest foreground point
        assertEquals(UiLock.LOCKED, lock.state) // locked before any frame / before onResume ends the flow
        assertEquals(epochBefore + 1, lock.epoch)
        assertNull(lock.gestureOrNull(Instant.now()))
        assertFalse("flow token still open: prompt waits for onResume's end", lock.shouldPromptAuth())
        lock.endExternalFlow("share")           // MainActivity.onResume -> shareFlow.onResumed
        assertEquals("ending the flow never unlocks", UiLock.LOCKED, lock.state)
        assertTrue(lock.shouldPromptAuth())
        assertTrue("auto prompt fires on the fresh epoch", lock.claimAutoPrompt())
        lock.onAuthResult(true)
        assertEquals(UiLock.UNLOCKED, lock.state)
    }

    @Test fun `screen off still cancels the exemption inside the window`() {
        val c = Clock(); val lock = shareTrip(c)
        c.ms += 10_000
        lock.onDeviceLocked()
        assertEquals(UiLock.LOCKED, lock.state)
        lock.onForegrounded() // well inside 60 s: nothing to undo, stays locked
        assertEquals(UiLock.LOCKED, lock.state)
    }

    @Test fun `non-share flows are unaffected by the clock`() {
        val c = Clock()
        val lock = unlockedForeground(AppLockContract(c.fn))
        lock.beginExternalFlow("picker") // not exempt: relocks on background as before
        lock.onBackgrounded()
        assertEquals(UiLock.LOCKED, lock.state)
        c.ms += 1_000_000
        lock.onForegrounded()
        assertEquals(UiLock.LOCKED, lock.state)
        assertFalse("picker flow still defers the prompt regardless of age", lock.shouldPromptAuth())
    }

    @Test fun `exempt flow begun in the background records no timestamp and grants nothing`() {
        val c = Clock()
        val lock = unlockedForeground(AppLockContract(c.fn))
        lock.onBackgrounded() // LOCKED, foreground=false
        lock.beginExternalFlow("share", exemptsRelock = true)
        c.ms += 1_000
        lock.onForegrounded()
        assertEquals(UiLock.LOCKED, lock.state)
    }

    @Test fun `ending a failed share launch immediately restores plain relock behaviour`() {
        val lock = unlockedForeground(AppLockContract())
        lock.beginExternalFlow("share", exemptsRelock = true)
        lock.endExternalFlow("share") // startActivity failed
        lock.onBackgrounded()
        assertEquals(UiLock.LOCKED, lock.state)
    }

    @Test fun `share flow registered while foreground is locked grants no exemption`() {
        val lock = AppLockContract()
        lock.onConfigLoaded(true)
        lock.onForegrounded()
        lock.beginExternalFlow("share", exemptsRelock = true)
        lock.onAuthResult(true)
        lock.onBackgrounded()

        assertEquals(UiLock.LOCKED, lock.state)
    }

    @Test fun `a newer non-exempt flow replaces the exemption and a stale end cannot clear it`() {
        val lock = unlockedForeground(AppLockContract())
        lock.beginExternalFlow("share", exemptsRelock = true)
        lock.beginExternalFlow("picker")
        lock.endExternalFlow("share") // stale token
        lock.onBackgrounded()
        assertEquals(UiLock.LOCKED, lock.state)
    }

    @Test fun `device lock while in a share trip locks immediately and drops the exemption`() {
        val lock = unlockedForeground(AppLockContract())
        lock.beginExternalFlow("share", exemptsRelock = true)
        lock.onBackgrounded()
        assertEquals(UiLock.UNLOCKED, lock.state)
        lock.onDeviceLocked()
        assertEquals(UiLock.LOCKED, lock.state)
        lock.onForegrounded(); lock.endExternalFlow("share")
        assertTrue(lock.shouldPromptAuth())
    }

    @Test fun `auth result is ignored unless locked and foreground - fail closed`() {
        val lock = AppLockContract()
        lock.onConfigLoaded(true)
        lock.onAuthResult(true) // not foreground
        assertEquals(UiLock.LOCKED, lock.state)
        lock.onForegrounded(); lock.onAuthResult(true)
        assertEquals(UiLock.UNLOCKED, lock.state)
    }

    @Test fun `unlock gesture is bound to the current epoch and foreground`() {
        val lock = unlockedForeground(AppLockContract())
        val gesture = lock.gestureOrNull(Instant.now())!!
        assertTrue(lock.isCurrent(gesture))
        lock.onBackgrounded()
        assertFalse("gesture from the previous epoch is stale after backgrounding", lock.isCurrent(gesture))
        assertNull(lock.gestureOrNull(Instant.now()))
    }
}
