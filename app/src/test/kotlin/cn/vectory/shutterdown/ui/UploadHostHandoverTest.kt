// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.activity.ComponentActivity
import cn.vectory.shutterdown.core.CommitPhase
import cn.vectory.shutterdown.core.ConflictDecision
import cn.vectory.shutterdown.core.Digests
import cn.vectory.shutterdown.core.FakeRemoteTarget
import cn.vectory.shutterdown.core.ItemState
import cn.vectory.shutterdown.core.StagedJpeg
import cn.vectory.shutterdown.core.UploadItem
import cn.vectory.shutterdown.core.UploadQueueStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class UploadHostHandoverTest {
    @Test fun `late Activity cleanup preserves the next session and the claimed item finishes under lock`() = runTest {
        val rows = UploadActionFixture.FixtureStore()
        val remote = FakeRemoteTarget { requireNotNull(rows.stagedBytes(it.localName)) }
        val payload = byteArrayOf(1, 2, 3)
        fun stagedItem(id: String): UploadItem {
            val name = "$id.jpg"
            val stagedName = "$id${StagedJpeg.CAPTURE_TIME_FORMAT_SUFFIX}"
            val staged = StagedJpeg(stagedName, Digests.fingerprint(payload), Digests.crc32Hex(payload))
            rows.bytes[stagedName] = payload
            return UploadItem(id, "photo-$id", 1, rows.target, name, name, staged, ItemState.STAGED)
        }

        val inFlight = rows.save(stagedItem("in-flight"))
        val conflicted = stagedItem("conflict")
        remote.seed(conflicted.finalOutputName, byteArrayOf(4, 5, 6))
        val waiting = conflicted.copy(
            state = ItemState.CONFLICT_WAITING, phase = CommitPhase.PART_VERIFIED, attempt = 1,
            conflictSeen = remote.identity(conflicted.finalOutputName),
            conflictFingerprint = remote.readBack(conflicted.finalOutputName),
            attemptTarget = rows.target,
        )
        rows.save(waiting.copy(partFileId = remote.createExclusiveAndWrite(waiting.partName, requireNotNull(waiting.staged)).fileId))

        val claimed = CountDownLatch(1)
        val releaseClaim = CountDownLatch(1)
        val store = object : UploadQueueStore by rows {
            override fun claimUpload(item: UploadItem): UploadItem {
                if (item.id == inFlight.id) {
                    claimed.countDown()
                    check(releaseClaim.await(15, TimeUnit.SECONDS)) { "test did not release the claimed item" }
                }
                return rows.claimUpload(item)
            }
        }
        withUploadHost(store, remote = { remote }) {
            Robolectric.buildActivity(ComponentActivity::class.java).create().use { oldActivity ->
                val oldSession = unlockedSession()
                val oldGesture = requireNotNull(oldSession.gestureOrNull())
                val oldVm = createViewModel(oldSession, oldActivity.get().viewModelStore)

                try {
                    oldVm.runGroup(listOf("job"))
                    val oldToken = requireNotNull(oldVm.runState.value).token
                    runCurrent()
                    assertTrue("the engine never claimed the in-flight item", claimed.await(10, TimeUnit.SECONDS))
                    assertEquals(setOf(inFlight.id), oldVm.runState.value?.activeItemIds)

                    Robolectric.buildActivity(ComponentActivity::class.java).create().use { newActivity ->
                        val newSession = unlockedSession()
                        val newVm = createViewModel(newSession, newActivity.get().viewModelStore)
                        val newGesture = requireNotNull(newSession.gestureOrNull())
                        assertSame(oldVm.queue, newVm.queue)
                        assertSame(oldToken, newVm.runState.value?.token)
                        assertEquals(oldGesture.lockEpoch, newGesture.lockEpoch)
                        assertTrue(oldSession.gestureValidator.isCurrent(oldGesture))
                        assertFalse(host.gestures.isCurrent(oldGesture))

                        oldActivity.destroy()
                        assertTrue(host.gestures.isCurrent(newGesture))
                        newSession.deviceLocked()
                        assertFalse(host.gestures.isCurrent(newGesture))

                        releaseClaim.countDown()
                        withContext(Dispatchers.Default) {
                            withTimeout(10_000) { newVm.runState.first { it == null } }
                        }
                        assertEquals(ItemState.SUCCEEDED, rows.load(inFlight.id).state)
                        assertArrayEquals(payload, remote.bytesOf(inFlight.finalOutputName))
                        newVm.queue.decide(waiting.id, ConflictDecision.Skip, newGesture)
                        assertEquals(ItemState.CONFLICT_WAITING, rows.load(waiting.id).state)
                        assertTrue(remote.contains(waiting.partName))

                        newSession.onAuthResult(true)
                        newVm.queue.decide(waiting.id, ConflictDecision.Skip, oldGesture)
                        assertEquals(ItemState.CONFLICT_WAITING, rows.load(waiting.id).state)

                        newVm.runGroup(listOf("job"))
                        val newToken = requireNotNull(newVm.runState.value).token
                        assertNotSame(oldToken, newToken)
                        newVm.stopRun(oldToken)
                        assertEquals(false, newVm.runState.value?.stopping)
                        newVm.stopRun(newToken)
                        assertEquals(true, newVm.runState.value?.stopping)
                        runCurrent()

                        val freshGesture = requireNotNull(newSession.gestureOrNull())
                        newVm.queue.decide(waiting.id, ConflictDecision.Skip, freshGesture)
                        assertEquals(ItemState.SKIPPED, rows.load(waiting.id).state)
                        newActivity.destroy()
                        assertFalse(host.gestures.isCurrent(freshGesture))
                    }
                } finally {
                    releaseClaim.countDown()
                }
            }
        }
    }
}
