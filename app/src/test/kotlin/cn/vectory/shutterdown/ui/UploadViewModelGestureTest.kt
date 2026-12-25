// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.lifecycle.viewModelScope
import cn.vectory.shutterdown.core.CommitPhase
import cn.vectory.shutterdown.core.ConflictDecision
import cn.vectory.shutterdown.core.Digests
import cn.vectory.shutterdown.core.FakeRemoteTarget
import cn.vectory.shutterdown.core.FileDigest
import cn.vectory.shutterdown.core.Fingerprint
import cn.vectory.shutterdown.core.ItemState
import cn.vectory.shutterdown.core.REQUIRED_CAPABILITIES
import cn.vectory.shutterdown.core.ReceiptSweepReport
import cn.vectory.shutterdown.core.RemoteCapability
import cn.vectory.shutterdown.core.RemoteIdentity
import cn.vectory.shutterdown.core.RemoteTargetPort
import cn.vectory.shutterdown.core.ReplaceResult
import cn.vectory.shutterdown.core.SingleWriterUploadQueue
import cn.vectory.shutterdown.core.StagedJpeg
import cn.vectory.shutterdown.core.TargetSnapshot
import cn.vectory.shutterdown.core.UploadCandidate
import cn.vectory.shutterdown.core.UploadItem
import cn.vectory.shutterdown.core.UploadQueueStore
import cn.vectory.shutterdown.core.UploadReceipt
import java.time.Clock
import java.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class UploadViewModelGestureTest {
    @Test fun `queued replace rejects the pre-lock gesture and a fresh click replaces the file`() = runTest {
        withUploadActions { fixture ->
            val item = fixture.conflict("a")
            val replace = ConflictDecision.Replace(requireNotNull(item.conflictSeen))
            val clickEpoch = fixture.session.lockContract.epoch

            fixture.vm.decide(item.id, replace)
            assertTrue(fixture.checkedEpochs.isEmpty())
            fixture.relockAndUnlock()
            runCurrent()

            assertEquals(listOf(clickEpoch), fixture.checkedEpochs)
            assertEquals(0, fixture.replaceCalls)
            assertEquals(ItemState.CONFLICT_WAITING, fixture.store.load(item.id).state)
            val failure = requireNotNull(fixture.vm.ui.value.decisionFeedback)
            assertTrue(failure.appliesTo(item.id, listOf(item)))
            assertEquals("应用已重新锁定，请重新操作", failure.message)

            fixture.vm.clearDecisionFeedback()
            fixture.vm.decide(item.id, replace)
            runCurrent()

            assertEquals(fixture.session.lockContract.epoch, fixture.checkedEpochs.last())
            assertEquals(1, fixture.replaceCalls)
            assertEquals(ItemState.SUCCEEDED, fixture.store.load(item.id).state)
            assertNull(fixture.vm.ui.value.decisionFeedback)
        }
    }

    @Test fun `queued batch skip leaves all conflicts waiting after relock`() = runTest {
        withUploadActions { fixture ->
            val ids = listOf(fixture.conflict("a").id, fixture.conflict("b").id)
            val clickEpoch = fixture.session.lockContract.epoch

            fixture.vm.decideAll(ids, ConflictDecision.Skip)
            fixture.relockAndUnlock()
            runCurrent()

            assertEquals(listOf(clickEpoch), fixture.checkedEpochs)
            assertTrue(ids.all { fixture.store.load(it).state == ItemState.CONFLICT_WAITING })
            assertEquals(0, fixture.deletePartCalls)
            assertEquals("应用已重新锁定，请重新操作", fixture.vm.ui.value.decisionFeedback?.message)
            assertNull(fixture.vm.ui.value.message)

            fixture.vm.clearDecisionFeedback()
            fixture.vm.decideAll(ids, ConflictDecision.Skip)
            runCurrent()
            assertTrue(ids.all { fixture.store.load(it).state == ItemState.SKIPPED })
            assertEquals(2, fixture.deletePartCalls)
        }
    }

    @Test fun `queued unsend rejects the old gesture before changing its item`() = runTest {
        withUploadActions { fixture ->
            val item = fixture.conflict("a").copy(state = ItemState.QUEUED, partFileId = null, phase = CommitPhase.NONE)
            fixture.store.save(item)
            val clickEpoch = fixture.session.lockContract.epoch
            var withdrawn = false

            fixture.vm.unsend(setOf(item.photoId)) { withdrawn = true }
            fixture.relockAndUnlock()
            runCurrent()

            assertEquals(listOf(clickEpoch), fixture.checkedEpochs)
            assertEquals(ItemState.QUEUED, fixture.store.load(item.id).state)
            assertEquals("应用已重新锁定，请重新操作", fixture.vm.ui.value.error)
            assertFalse(withdrawn)

            fixture.vm.unsend(setOf(item.photoId)) { withdrawn = true }
            runCurrent()
            assertEquals(ItemState.SKIPPED, fixture.store.load(item.id).state)
            assertTrue(withdrawn)
        }
    }

    @Test fun `queued abandon reconciliation keeps the item unresolved after relock`() = runTest {
        withUploadActions { fixture ->
            val item = fixture.conflict("a").copy(state = ItemState.RECONCILIATION_REQUIRED, phase = CommitPhase.RENAME_ISSUED)
            fixture.store.save(item)
            val clickEpoch = fixture.session.lockContract.epoch

            fixture.vm.abandonReconcile(item.id)
            fixture.relockAndUnlock()
            runCurrent()

            assertEquals(listOf(clickEpoch), fixture.checkedEpochs)
            assertEquals(ItemState.RECONCILIATION_REQUIRED, fixture.store.load(item.id).state)
            assertEquals(0, fixture.deletePartCalls)
            assertEquals("应用已重新锁定，请重新操作", fixture.vm.ui.value.error)

            fixture.vm.abandonReconcile(item.id)
            runCurrent()
            assertEquals(ItemState.SKIPPED, fixture.store.load(item.id).state)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun TestScope.withUploadActions(block: suspend (UploadActionFixture) -> Unit) {
    val dispatcher = StandardTestDispatcher(testScheduler)
    Dispatchers.setMain(dispatcher)
    val fixture = UploadActionFixture(dispatcher)
    try {
        block(fixture)
    } finally {
        fixture.vm.viewModelScope.cancel()
        runCurrent()
        Dispatchers.resetMain()
    }
}

/** Real ViewModel and queue with synthetic staged bytes and an in-memory remote/storage seam. */
internal class UploadActionFixture(dispatcher: CoroutineDispatcher) {
    private val app = RuntimeEnvironment.getApplication()
    val session = SessionViewModel(app).apply {
        lockContract.onConfigLoaded(true)
        foreground()
        onAuthResult(true)
    }
    val store = FixtureStore()
    val checkedEpochs = mutableListOf<Long>()
    var replaceCalls = 0
        private set
    var deletePartCalls = 0
        private set

    private val remote = FakeRemoteTarget(REQUIRED_CAPABILITIES + RemoteCapability.GUARDED_REPLACE) {
        requireNotNull(store.stagedBytes(it.localName))
    }
    private val queue = SingleWriterUploadQueue(
        store = store,
        remoteFactory = {
            object : RemoteTargetPort by remote {
                override fun replaceIfStill(
                    part: String,
                    expectedPartFileId: String,
                    target: String,
                    expected: RemoteIdentity,
                    stagedFingerprint: Fingerprint,
                ): ReplaceResult {
                    replaceCalls++
                    return remote.replaceIfStill(part, expectedPartFileId, target, expected, stagedFingerprint)
                }

                override fun deleteOwnPart(partName: String, expectedFileId: String) {
                    deletePartCalls++
                    remote.deleteOwnPart(partName, expectedFileId)
                }
            }
        },
        renderUploadJpeg = { _, _ -> error("fixture already staged") },
        gestures = { gesture ->
            checkedEpochs += gesture.lockEpoch
            session.gestureValidator.isCurrent(gesture)
        },
        clock = Clock.systemUTC(),
    )
    val vm = UploadViewModel(app, session, store, queue, dispatcher)

    fun relockAndUnlock() {
        session.background()
        session.foreground()
        session.onAuthResult(true)
    }

    fun conflict(id: String): UploadItem {
        val name = "$id.jpg"
        val bytes = "synthetic staged bytes $id".toByteArray()
        val staged = StagedJpeg("$id-exif.jpg", Digests.fingerprint(bytes), "12345678")
        store.bytes[staged.localName] = bytes
        remote.seed(name, "existing $id".toByteArray())
        val item = UploadItem(
            id, "photo-$id", 1, store.target, name, name, staged,
            state = ItemState.CONFLICT_WAITING,
            phase = CommitPhase.PART_VERIFIED,
            attempt = 1,
            conflictSeen = remote.identity(name),
            conflictFingerprint = remote.readBack(name),
            attemptTarget = store.target,
        )
        return store.save(item.copy(partFileId = remote.createExclusiveAndWrite(item.partName, staged).fileId))
    }

    class FixtureStore : UploadQueueStore {
        val target = TargetSnapshot("fake-server", "share", "", 1)
        val bytes = mutableMapOf<String, ByteArray>()
        private val items = linkedMapOf<String, UploadItem>()
        override fun targetSnapshot(targetId: String): TargetSnapshot? = target
        override fun targetLabel(snapshot: TargetSnapshot): String = "Fake"
        override fun targetChangedSince(snapshot: TargetSnapshot): Boolean = false
        override fun validateCandidates(photoIds: List<String>): List<UploadCandidate> = error("not used")
        override fun createJobTxn(jobId: String, targetId: String, snapshot: TargetSnapshot, createdAt: Instant, items: List<UploadItem>) =
            error("not used")
        override fun jobIds(): List<String> = listOf("job")
        override fun jobCreatedAt(jobId: String): Instant = Instant.EPOCH
        override fun itemsOf(jobId: String): List<UploadItem> = items.values.toList()
        override fun claimUpload(item: UploadItem): UploadItem = item
        override fun releaseUploadLease(item: UploadItem) = Unit
        override fun writeStaged(localName: String, bytes: ByteArray): FileDigest = error("not used")
        override fun deleteStaged(localName: String) { bytes.remove(localName) }
        override fun stagedBytes(localName: String): ByteArray? = bytes[localName]
        override fun remoteOrphanNames(): List<String> = emptyList()
        override fun sweepUnarchivedReceipts() = ReceiptSweepReport(0, 0)
        override fun jobUpdates() = flowOf(Unit)
        override fun save(item: UploadItem): UploadItem = item.also { items[it.id] = it }
        override fun load(itemId: String): UploadItem = items.getValue(itemId)
        override fun saveReceipt(item: UploadItem, receipt: UploadReceipt): UploadItem = save(item)
        override fun archiveAfterReceipt(receipt: UploadReceipt) = Unit
        override fun photoStillFrozen(item: UploadItem): Boolean = true
        override fun stagedIntact(staged: StagedJpeg): Boolean =
            bytes[staged.localName]?.let { Digests.fingerprint(it) } == staged.fingerprint
    }
}
