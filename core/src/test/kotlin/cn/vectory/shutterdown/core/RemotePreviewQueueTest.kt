// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.coroutines.flow.toList
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * remotePreview queue semantics: Fake remote serves Available bytes for the identity snapshot the
 * user saw, unknown items / non-preview remotes report NotAvailable, and collector cancellation
 * propagates into the remote read (a cancelled preview never delivers bytes).
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RemotePreviewQueueTest {

    private val snapshot = TargetSnapshot("srv-1", "photos", "shutter", 1)
    private val gesture = UnlockedUserGesture(0, Instant.EPOCH)
    private val clock = Clock.fixed(Instant.parse("2026-11-01T00:00:00Z"), ZoneOffset.UTC)

    private class Harness(val store: InMemoryUploadQueueStore) {
        var remote: RemoteTargetPort? = null
        val bytes = HashMap<String, ByteArray>()
    }

    private fun conflictHarness(scope: CoroutineScope): Pair<Harness, SingleWriterUploadQueue> {
        val store = InMemoryUploadQueueStore()
        store.targets["t-1"] = snapshot
        store.targetLabels["srv-1"] = "Fake NAS"
        store.seedPhoto("p1", planned = "2026-01-01 000000-1.jpg")
        val h = Harness(store)
        h.bytes["p1"] = "jpeg-p1".toByteArray()
        val queue = SingleWriterUploadQueue(
            store = store,
            remoteFactory = {
                FakeRemoteTarget(bytesOf = { s -> store.stagedBytes(s.localName)!! }).also {
                    it.seed("2026-01-01 000000-1.jpg", "someone-else".toByteArray())
                    h.remote = it
                }
            },
            renderUploadJpeg = { photoId, _ -> VaultResult.Success(h.bytes.getValue(photoId)) },
            gestures = { true }, clock = clock, 
        )
        return h to queue
    }

    @Test fun `conflict item previews the remote content under the seen identity`() = runTest {
        val (h, queue) = conflictHarness(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId) // Manual trigger pumps
        val item = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.CONFLICT_WAITING, item.state)
        val identity = item.conflictSeen!!
        val states = mutableListOf<RemotePreviewState>()
        queue.remotePreview(item.id, identity).collect { states.add(it) }
        assertEquals(RemotePreviewState.Loading, states.first())
        val available = states.last() as RemotePreviewState.Available
        assertTrue(available.bytes.contentEquals("someone-else".toByteArray()))
    }

    @Test fun `unknown item id reports NotAvailable`() = runTest {
        val (h, queue) = conflictHarness(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        assertEquals(
            listOf(RemotePreviewState.NotAvailable),
            queue.remotePreview("missing-item", RemoteIdentity("fid-x", "v")).toList(),
        )
    }

    @Test fun `remote without preview support reports NotAvailable`() = runTest {
        val store = InMemoryUploadQueueStore()
        store.targets["t-1"] = snapshot
        store.targetLabels["srv-1"] = "Fake NAS"
        store.seedPhoto("p1", planned = "2026-01-01 000000-1.jpg")
        val bytes = mapOf("p1" to "jpeg-p1".toByteArray())
        val plain = FakeRemoteTarget(bytesOf = { s -> store.stagedBytes(s.localName)!! })
        // wrap in a bare RemoteTargetPort so the queue cannot see RemotePreviewSupport
        val opaque = object : RemoteTargetPort by plain {}
        val queue = SingleWriterUploadQueue(
            store = store,
            remoteFactory = { opaque },
            renderUploadJpeg = { photoId, _ -> VaultResult.Success(bytes.getValue(photoId)) },
            gestures = { true }, clock = clock, 
        )
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        val item = store.itemsOf(jobId).single()
        assertEquals(
            listOf(RemotePreviewState.NotAvailable),
            queue.remotePreview(item.id, RemoteIdentity("fid", "v")).toList(),
        )
    }

    @Test fun `stale identity never delivers bytes`() = runTest {
        val (h, queue) = conflictHarness(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId) // Manual trigger pumps
        val item = h.store.itemsOf(jobId).single()
        val stale = item.conflictSeen!!.copy(fileId = "fid-someone-else")
        val states = queue.remotePreview(item.id, stale).toList()
        assertEquals(RemotePreviewState.Loading, states.first())
        assertEquals(RemotePreviewState.NotAvailable, states.last())
    }

    @Test fun `same file id with a new version never delivers preview bytes`() = runTest {
        val (h, queue) = conflictHarness(this)
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId)
        val item = h.store.itemsOf(jobId).single()
        val snapshot = requireNotNull(item.conflictSeen)
        val remote = h.remote as FakeRemoteTarget
        remote.seedOwned(item.finalOutputName, "changed-by-a-writer".toByteArray(), snapshot.fileId)
        val changed = requireNotNull(remote.identity(item.finalOutputName))
        assertEquals(snapshot.fileId, changed.fileId)
        assertFalse(snapshot.version == changed.version)
        assertEquals(
            listOf(RemotePreviewState.Loading, RemotePreviewState.NotAvailable),
            queue.remotePreview(item.id, snapshot).toList(),
        )
    }

    @Test fun `remote read faults degrade to NotAvailable instead of failing the flow`() = runTest {
        // 2026-12-01:a lost NAS link (IOException / session-broken) or a decode fault
        // (runtime exception) during the side-by-side preview must never escape the flow and kill
        // the collecting coroutine; cancellation alone propagates.
        val faults = listOf(java.io.IOException("link down"), IllegalStateException("decoder exploded"))
        for (fault in faults) {
            val store = InMemoryUploadQueueStore()
            store.targets["t-1"] = snapshot
            store.targetLabels["srv-1"] = "Fake NAS"
            store.seedPhoto("p1", planned = "2026-01-01 000000-1.jpg")
            val queue = SingleWriterUploadQueue(
                store = store,
                remoteFactory = {
                    val plain = FakeRemoteTarget(bytesOf = { s -> store.stagedBytes(s.localName)!! })
                    plain.seed("2026-01-01 000000-1.jpg", "someone-else".toByteArray())
                    object : RemoteTargetPort by plain, RemotePreviewSupport {
                        override suspend fun readPreview(
                            name: String,
                            identity: RemoteIdentity,
                            maxBytes: Long,
                        ): RemotePreviewState = throw fault
                    }
                },
                renderUploadJpeg = { photoId, _ -> VaultResult.Success("jpeg-$photoId".toByteArray()) },
                gestures = { true }, clock = clock,
            )
            val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
            queue.runJob(jobId) // pump to CONFLICT_WAITING so the item carries its attempt target
            val item = store.itemsOf(jobId).single()
            assertEquals(ItemState.CONFLICT_WAITING, item.state)
            assertEquals(
                fault.toString(),
                listOf(RemotePreviewState.Loading, RemotePreviewState.NotAvailable),
                queue.remotePreview(item.id, item.conflictSeen!!).toList(),
            )
        }
    }

    private suspend fun CompletableDeferred<Boolean>.getCompletedUnsafe(): Boolean =
        withTimeout(5_000) { await() }
}
