// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
class SingleWriterUploadQueueTest {

    private val snapshot = TargetSnapshot("srv-1", "photos", "shutter", 1)
    private val gesture = UnlockedUserGesture(0, Instant.EPOCH)
    private val clock = Clock.fixed(Instant.parse("2026-11-01T00:00:00Z"), ZoneOffset.UTC)

    private class Harness(val store: InMemoryUploadQueueStore, private val clock: Clock) {
        var failNextCreate: IOException? = null
        var corruptNextWrite = false
        var quotaBytes = Long.MAX_VALUE
        var mutateRevisionOnRender: String? = null
        var remote: FakeRemoteTarget? = null

        val bytes = HashMap<String, ByteArray>()

        fun queue(scope: CoroutineScope): SingleWriterUploadQueue = SingleWriterUploadQueue(
            store = store,
            remoteFactory = { FakeRemoteTarget(quotaBytes = quotaBytes, bytesOf = { s -> store.stagedBytes(s.localName)!! }).also {
                it.failNextCreate = failNextCreate
                it.corruptNextWrite = corruptNextWrite
                remote = it
            } },
            renderUploadJpeg = { photoId, _ ->
                mutateRevisionOnRender?.let { store.photos.getValue(it).revision++ }
                bytes[photoId]?.let { VaultResult.Success(it) } ?: VaultResult.Failure("RENDER_MISSING")
            },
            gestures = { true },
            clock = clock,
        )
    }

    private fun harness(vararg photoIds: String): Harness {
        val store = InMemoryUploadQueueStore()
        store.targets["t-1"] = snapshot
        store.targetLabels["srv-1"] = "Fake NAS"
        val h = Harness(store, clock)
        photoIds.forEachIndexed { i, id ->
            store.seedPhoto(id, planned = "2026-01-0${i + 1} 000000-${i + 1}.jpg")
            h.bytes[id] = "jpeg-$id".toByteArray()
        }
        return h
    }

    @Test fun `collecting job detail reads remote metadata without creating an adapter`() = runTest {
        val h = harness("p1")
        var factoryCalls = 0
        val presentedTargets = mutableListOf<TargetSnapshot>()
        val queue = SingleWriterUploadQueue(
            store = h.store,
            remoteFactory = { factoryCalls++; FakeRemoteTarget(bytesOf = { error("unused") }) },
            renderUploadJpeg = { _, _ -> error("unused") },
            gestures = { true },
            clock = clock,
            remotePresentation = { target ->
                presentedTargets += target
                UploadRemotePresentation(replaceSupported = true, debugRemote = true)
            },
        )
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        val actual = snapshot.copy(directory = "updated")
        val item = h.store.itemsOf(jobId).single()
        h.store.seedJournal(item.copy(attemptTarget = actual))

        repeat(2) {
            val detail = requireNotNull(queue.job(jobId).first())
            assertTrue(detail.replaceSupported)
            assertTrue(detail.debugRemote)
        }
        assertEquals(listOf(actual, actual), presentedTargets)
        assertEquals(0, factoryCalls)
    }

    @Test fun `endpointless adapter cache retains recent jobs and evicts old ones`() = runTest {
        val store = InMemoryUploadQueueStore()
        val createdRemotes = mutableListOf<FakeRemoteTarget>()
        val queue = SingleWriterUploadQueue(
            store = store,
            remoteFactory = { FakeRemoteTarget(bytesOf = { error("unused") }).also { createdRemotes.add(it) } },
            renderUploadJpeg = { _, _ -> error("unused") },
            gestures = { true },
            clock = clock,
        )
        val missing = RemoteIdentity("missing", "v")
        val itemIds = (0..64).map { index ->
            val photoId = "p$index"
            val targetId = "target-$index"
            store.targets[targetId] = snapshot
            store.seedPhoto(photoId, planned = "2026-01-01 000000-${index + 1}.jpg")
            val jobId = (queue.createJob(listOf(photoId), targetId, gesture) as VaultResult.Success).value
            val item = store.itemsOf(jobId).single()
            store.seedJournal(item.copy(attemptTarget = snapshot))
            queue.remotePreview(item.id, missing).last()
            item.id
        }

        assertEquals(65, createdRemotes.size)
        for (itemId in itemIds.drop(1).asReversed()) {
            queue.remotePreview(itemId, missing).last()
            assertEquals("recent job must reuse its adapter", 65, createdRemotes.size)
        }
        queue.remotePreview(itemIds.first(), missing).last()
        assertEquals("the oldest job must recreate its evicted adapter", 66, createdRemotes.size)

        // The reverse traversal above made the newest job the least recently used.
        queue.remotePreview(itemIds[1], missing).last()
        assertEquals("cache hits must refresh eviction order", 66, createdRemotes.size)
        queue.remotePreview(itemIds.last(), missing).last()
        assertEquals("the least recently used adapter must be evicted", 67, createdRemotes.size)
    }

    @Test fun `modern stateless adapters are recreated while the active fake keeps its files`() = runTest {
        val target = snapshot.copy(endpoint = FrozenEndpoint("nas.invalid", 445, "user", null))
        val name = "2026-01-01 000000-1.jpg"
        val bytes = byteArrayOf(1, 2, 3)
        for (stateless in listOf(true, false)) {
            val store = InMemoryUploadQueueStore().apply {
                targets["t-1"] = target
                seedPhoto("p1", planned = name)
            }
            val createdRemotes = mutableListOf<FakeRemoteTarget>()
            val queue = SingleWriterUploadQueue(
                store = store,
                remoteFactory = {
                    val fake = FakeRemoteTarget(bytesOf = { store.stagedBytes(it.localName)!! }).apply { seed(name, bytes) }
                    createdRemotes.add(fake)
                    if (stateless) object : StatelessRemoteTarget, RemoteTargetPort by fake, RemotePreviewSupport by fake {}
                    else fake
                },
                renderUploadJpeg = { _, _ -> VaultResult.Success(bytes) },
                gestures = { true },
                clock = clock,
            )
            val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
            queue.runJob(jobId)
            val item = store.itemsOf(jobId).single()
            val identity = requireNotNull(item.conflictSeen)
            // Change the conflict file on the original instance, preserving its file ID.
            // A fresh adapter sees the original seed, while a retained fake sees the new version.
            createdRemotes.single().seedOwned(name, byteArrayOf(4, 5, 6), identity.fileId)
            val preview = queue.remotePreview(item.id, identity).last()
            if (stateless) assertTrue(preview is RemotePreviewState.Available)
            else assertEquals(RemotePreviewState.NotAvailable, preview)
            assertEquals(if (stateless) 2 else 1, createdRemotes.size)
        }
    }

    @Test fun `happy path commits receipts and archives`() = runTest {
        val h = harness("p1", "p2")
        val queue = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val job = queue.createJob(listOf("p1", "p2"), "t-1", gesture)
        assertTrue(job.toString(), job is VaultResult.Success)
        val jobId = (job as VaultResult.Success).value
        queue.runJob(jobId) // Manual trigger pumps
        val items = h.store.itemsOf(jobId)
        assertEquals(2, items.size)
        items.forEach { assertEquals(ItemState.SUCCEEDED, it.state) }
        assertEquals(2, h.store.receipts.size)
        assertEquals(setOf("p1", "p2"), h.store.receipts.map { it.photoId }.toSet())
        assertEquals(listOf("p1", "p2"), h.store.archivedPhotos.sorted())
        assertTrue(h.store.leases.isEmpty())
        assertTrue(h.store.stagedFiles.isNotEmpty())
        assertEquals(Digests.fingerprint("jpeg-p1".toByteArray()), h.store.receipts.first { it.photoId == "p1" }.fingerprint)
        val remote = h.remote!!
        assertTrue(remote.contains("2026-01-01 000000-1.jpg"))
        assertTrue(remote.orphanPartNames().isEmpty())
    }

    @Test fun `detail retains directory A residue after retry succeeds in B`() = runTest {
        val h = harness("p1")
        val original = snapshot.copy(directory = "A")
        val moved = original.copy(directory = "B")
        h.store.targets["t-1"] = original
        h.store.remoteOrphans += "legacy.part"
        val remoteA = FakeRemoteTarget(bytesOf = { h.store.stagedBytes(it.localName)!! })
        val remoteB = FakeRemoteTarget(bytesOf = { h.store.stagedBytes(it.localName)!! })
        val lostCreateResponse = object : RemoteTargetPort by remoteA {
            override fun createExclusiveAndWrite(
                partName: String,
                staged: StagedJpeg,
                onProgress: (Double) -> Unit,
            ): RemoteIdentity {
                remoteA.createExclusiveAndWrite(partName, staged)
                throw IOException("create response lost")
            }
        }
        val queue = SingleWriterUploadQueue(
            store = h.store,
            remoteFactory = { if (it == original) lostCreateResponse else remoteB },
            renderUploadJpeg = { id, _ -> VaultResult.Success(h.bytes.getValue(id)) },
            gestures = { true },
            clock = clock,
        )
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId)
        val failed = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.FAILED, failed.state)
        assertTrue(failed.partCreationPending)
        assertTrue(remoteA.contains(failed.partName))

        h.store.targets["t-1"] = moved
        queue.retry(listOf(failed.id))
        val detail = requireNotNull(queue.job(jobId).first())
        val completed = detail.items.single()
        assertEquals(ItemState.SUCCEEDED, completed.state)
        assertEquals(moved, completed.attemptTarget)
        assertTrue(remoteB.contains(completed.finalOutputName))
        assertTrue(remoteA.contains(failed.partName))
        assertEquals(listOf(RemoteOrphan(failed.partName, original), RemoteOrphan("legacy.part")), detail.remoteOrphans)
    }

    @Test fun `render failure note carries the reason end to end`() = runTest {
        // 0.1.10 note format: "render failed: <variant class> | <reason>" — the controlled segment ends
        // at " | ", the reason is free text, and classifyUploadFailure maps these notes to UNKNOWN.
        for ((result, expected) in listOf(
            VaultResult.Unsupported("working budget too small for this image even at maximal downsampling") to "render failed: Unsupported | working budget too small for this image even at maximal downsampling",
            VaultResult.NeedsValidation("IMAGE_DECODE_UNPROVEN") to "render failed: NeedsValidation | IMAGE_DECODE_UNPROVEN",
            VaultResult.Rejected("output already exists") to "render failed: Rejected | output already exists",
            VaultResult.Failure("IMAGE_IO_OR_CODEC_FAILURE") to "render failed: Failure | IMAGE_IO_OR_CODEC_FAILURE",
        )) {
            val h = harness("p1")
            val queue = SingleWriterUploadQueue(
                store = h.store,
                remoteFactory = { FakeRemoteTarget(bytesOf = { s -> h.store.stagedBytes(s.localName)!! }) },
                renderUploadJpeg = { _, _ -> result },
                gestures = { true }, clock = clock,
            )
            val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
            queue.runJob(jobId)
            val item = h.store.itemsOf(jobId).single()
            assertEquals(ItemState.FAILED, item.state)
            assertEquals(expected, item.note)
            assertEquals(UploadFailureCode.UNKNOWN, classifyUploadFailure(item))
        }
    }

    @Test fun `seeded conflict waits then CRC rename succeeds`() = runTest {
        val h = harness("p1")
        // seed a conflicting remote file under the planned name by pre-creating a fake with it
        val queue = SingleWriterUploadQueue(
            store = h.store,
            remoteFactory = { FakeRemoteTarget(bytesOf = { s -> h.store.stagedBytes(s.localName)!! }).also {
                it.seed("2026-01-01 000000-1.jpg", "someone-else".toByteArray()); h.remote = it
            } },
            renderUploadJpeg = { photoId, _ -> VaultResult.Success(h.bytes.getValue(photoId)) },
            gestures = { true }, clock = clock, 
        )
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId) // Upload executes only on explicit user trigger
        val item = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.CONFLICT_WAITING, item.state)
        val decided = queue.decide(item.id, ConflictDecision.RenameWithCrc32, gesture) as VaultResult.Success
        assertEquals(ItemState.SUCCEEDED, decided.value.state)
        assertTrue(decided.value.crcRenamed)
        val crc = Digests.crc32Hex("jpeg-p1".toByteArray())
        assertEquals("2026-01-01 000000-1-$crc.jpg", decided.value.finalOutputName)
        assertEquals(decided.value.finalOutputName, h.store.receipts.single().outputName)
        assertTrue(h.store.leases.isEmpty())
    }

    @Test fun `legacy staged bytes cannot be committed through a conflict decision`() = runTest {
        val h = harness("p1")
        val queue = SingleWriterUploadQueue(
            store = h.store,
            remoteFactory = { FakeRemoteTarget(bytesOf = { s -> h.store.stagedBytes(s.localName)!! }).also {
                it.seed("2026-01-01 000000-1.jpg", "someone-else".toByteArray()); h.remote = it
            } },
            renderUploadJpeg = { photoId, _ -> VaultResult.Success(h.bytes.getValue(photoId)) },
            gestures = { true }, clock = clock,
        )
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId)
        val item = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.CONFLICT_WAITING, item.state)
        val legacyBytes = "legacy-jpeg".toByteArray()
        val legacyName = "up-${item.id}.jpg"
        h.store.writeStaged(legacyName, legacyBytes)
        h.store.save(item.copy(staged = StagedJpeg(legacyName, Digests.fingerprint(legacyBytes), Digests.crc32Hex(legacyBytes))))
        val decided = queue.decide(item.id, ConflictDecision.RenameWithCrc32, gesture) as VaultResult.Success
        assertEquals(ItemState.FAILED, decided.value.state)
        assertTrue(decided.value.note.orEmpty().contains("capture-time"))
        assertTrue(h.store.receipts.isEmpty())
        assertFalse(decided.value.crcRenamed)
    }

    @Test fun `conflict skip keeps photo active and releases lease`() = runTest {
        val h = harness("p1")
        val queue = SingleWriterUploadQueue(
            store = h.store,
            remoteFactory = { FakeRemoteTarget(bytesOf = { s -> h.store.stagedBytes(s.localName)!! }).also {
                it.seed("2026-01-01 000000-1.jpg", "x".toByteArray()); h.remote = it
            } },
            renderUploadJpeg = { photoId, _ -> VaultResult.Success(h.bytes.getValue(photoId)) },
            gestures = { true }, clock = clock, 
        )
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId) // Upload executes only on explicit user trigger
        val item = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.CONFLICT_WAITING, item.state)
        val skipped = queue.decide(item.id, ConflictDecision.Skip, gesture) as VaultResult.Success
        assertEquals(ItemState.SKIPPED, skipped.value.state)
        assertTrue(h.store.leases.isEmpty())
        assertTrue(h.remote!!.orphanPartNames().isEmpty())
        assertEquals("photo stays active", true, h.store.photos.getValue("p1").active)
    }

    @Test fun `network fault fails then retry succeeds`() = runTest {
        val h = harness("p1")
        h.failNextCreate = RemoteNetworkFaultIOException()
        val queue = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId) // Upload executes only on explicit user trigger
        val item = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.FAILED, item.state)
        assertEquals(UploadFailureCode.NETWORK, classifyUploadFailure(item))
        val retry = queue.retry(listOf(item.id))
        assertTrue(retry is VaultResult.Success)
        assertEquals(ItemState.SUCCEEDED, h.store.itemsOf(jobId).single().state)
    }

    @Test fun `quota and auth faults classify distinctly`() = runTest {
        val h = harness("p1")
        h.failNextCreate = RemoteQuotaFaultIOException()
        val queue = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId) // Upload executes only on explicit user trigger
        assertEquals(UploadFailureCode.QUOTA, classifyUploadFailure(h.store.itemsOf(jobId).single()))
    }

    @Test fun `auth fault classifies AUTH`() = runTest {
        val h = harness("p1")
        h.failNextCreate = RemoteAuthFaultIOException()
        val queue = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId) // Upload executes only on explicit user trigger
        assertEquals(UploadFailureCode.AUTH, classifyUploadFailure(h.store.itemsOf(jobId).single()))
    }

    @Test fun `corrupted write fails read-back and leaves no owned part`() = runTest {
        val h = harness("p1")
        h.corruptNextWrite = true
        val queue = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId) // Upload executes only on explicit user trigger
        val item = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.FAILED, item.state)
        assertEquals(UploadFailureCode.READBACK_MISMATCH, classifyUploadFailure(item))
        assertTrue(h.remote!!.orphanPartNames().isEmpty())
        assertEquals(1, item.attempt)
        assertNull(item.partFileId)
        assertTrue(h.store.receipts.isEmpty())
        assertTrue(queue.retry(listOf(item.id)) is VaultResult.Success)
        assertEquals(2, h.store.load(item.id).attempt)
        assertEquals(ItemState.SUCCEEDED, h.store.load(item.id).state)
    }

    @Test fun `photo modified during staging fails preflight`() = runTest {
        val h = harness("p1")
        h.mutateRevisionOnRender = "p1"
        val queue = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId) // Upload executes only on explicit user trigger
        val item = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.FAILED, item.state)
        assertEquals(UploadFailureCode.PREFLIGHT_CHANGED, classifyUploadFailure(item))
    }

    @Test fun `createJob rejects leased photos and unknown targets`() = runTest {
        val h = harness("p1")
        val queue = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        assertTrue(queue.createJob(listOf("p1"), "missing", gesture) is VaultResult.Rejected)
        h.store.leases["p1"] = "someone-else"
        assertTrue(queue.createJob(listOf("p1"), "t-1", gesture) is VaultResult.Rejected)
    }

    // The storage-layer enqueue transaction rejects an interleaved target delete/edit — the
    // Fake engine must surface that as a Rejected (no job created), never propagate the exception.
    @Test fun `createJob surfaces the enqueue transaction rejection instead of crashing`() = runTest {
        val h = harness("p1")
        h.store.failNextCreateTxn = true
        val queue = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val result = queue.createJob(listOf("p1"), "t-1", gesture)
        assertTrue(result is VaultResult.Rejected)
        assertTrue("no half-created job may survive the failed txn", h.store.jobs.isEmpty())
        assertTrue("photo must keep no lease from the failed txn", h.store.leases["p1"] == null)
    }

    // Direction-unproven flow (2026-11): a photo sorted by the user in the 整理 tab
    // meets the upload bar — an unconfirmed orientation must NOT block createJob; the batch
    // uploads end-to-end just like any other (the renderer treats 0 as NORMAL).
    @Test fun `createJob uploads an unconfirmed-orientation photo without rejection`() = runTest {
        val h = harness("p1", "p2")
        h.store.seedPhoto("p3", planned = "2026-01-03 000000-3.jpg") // direction unconfirmed
        h.bytes["p3"] = "jpeg-p3".toByteArray()
        val queue = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val job = queue.createJob(listOf("p1", "p3"), "t-1", gesture)
        assertTrue(job.toString(), job is VaultResult.Success)
        val jobId = (job as VaultResult.Success).value
        queue.runJob(jobId) // Manual trigger pumps
        val items = h.store.itemsOf(jobId)
        assertEquals(2, items.size)
        items.forEach { assertEquals(ItemState.SUCCEEDED, it.state) }
        assertEquals(setOf("p1", "p3"), h.store.receipts.map { it.photoId }.toSet())
    }

    private fun guardedQueue(h: Harness, scope: CoroutineScope, seedConflict: Boolean = false): SingleWriterUploadQueue =
        SingleWriterUploadQueue(
            store = h.store,
            remoteFactory = {
                FakeRemoteTarget(
                    capabilities = REQUIRED_CAPABILITIES + RemoteCapability.GUARDED_REPLACE,
                    bytesOf = { s -> h.store.stagedBytes(s.localName)!! },
                ).also {
                    if (seedConflict) it.seed("2026-01-01 000000-1.jpg", "someone-else".toByteArray())
                    h.remote = it
                }
            },
            renderUploadJpeg = { photoId, _ -> VaultResult.Success(h.bytes.getValue(photoId)) },
            gestures = { true }, clock = clock, 
        )

    @Test fun `guarded replace succeeds with the user-confirmed snapshot`() = runTest {
        val h = harness("p1")
        val queue = guardedQueue(h, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), seedConflict = true)
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId) // Upload executes only on explicit user trigger
        var item = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.CONFLICT_WAITING, item.state)
        val seen = item.conflictSeen!!
        val decided = queue.decide(item.id, ConflictDecision.Replace(seen), gesture) as VaultResult.Success
        assertEquals(ItemState.SUCCEEDED, decided.value.state)
        assertEquals("2026-01-01 000000-1.jpg", h.store.receipts.single().outputName)
        assertEquals(h.bytes.getValue("p1"), h.remote!!.bytesOf("2026-01-01 000000-1.jpg"))
    }

    @Test fun `stale replace snapshot re-enters conflict instead of overwriting`() = runTest {
        val h = harness("p1")
        val queue = guardedQueue(h, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), seedConflict = true)
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId) // Upload executes only on explicit user trigger
        val item = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.CONFLICT_WAITING, item.state)
        val stale = item.conflictSeen!!.copy(fileId = "fid-someone-else")
        val decided = queue.decide(item.id, ConflictDecision.Replace(stale), gesture) as VaultResult.Success
        assertEquals(ItemState.CONFLICT_WAITING, decided.value.state)
        assertTrue(
            "old remote content must survive a stale-snapshot replace",
            h.remote!!.bytesOf("2026-01-01 000000-1.jpg")!!.contentEquals("someone-else".toByteArray()),
        )
    }

    @Test fun `recheck recovers a rename-issued item when the final file is provably ours`() = runTest {
        val h = harness("p1")
        val queue = guardedQueue(h, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId) // Upload executes only on explicit user trigger
        val committed = h.store.itemsOf(jobId).single()
        // simulate crash-before-receipt: same remote state (rename done, fileId ours), reconcile-required row
        h.store.receipts.clear(); h.store.archivedPhotos.clear()
        h.store.seedJournal(committed.copy(state = ItemState.RECONCILIATION_REQUIRED, phase = CommitPhase.RENAME_ISSUED))
        val after = queue.recheck(committed.id) as VaultResult.Success
        assertEquals(ItemState.COMMITTED_TIME_UNKNOWN, after.value.state)
        assertTrue(h.store.leases.isEmpty())
    }

    @Test fun `same hash does not claim ownership - recheck stays reconciling then abandon skips`() = runTest {
        val h = harness("p1")
        val queue = guardedQueue(h, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId) // Upload executes only on explicit user trigger
        val committed = h.store.itemsOf(jobId).single()
        // another writer replaced the final name with identical content under a different fileId
        val name = "2026-01-01 000000-1.jpg"
        h.remote!!.filesRemove(name)
        h.remote!!.seed(name, h.bytes.getValue("p1"))
        h.store.receipts.clear(); h.store.archivedPhotos.clear()
        h.store.seedJournal(committed.copy(state = ItemState.RECONCILIATION_REQUIRED, phase = CommitPhase.RENAME_ISSUED))
        val rechecked = queue.recheck(committed.id) as VaultResult.Success
        assertEquals(ItemState.RECONCILIATION_REQUIRED, rechecked.value.state)
        assertEquals(0, h.store.receipts.size) // never archived, no expiry clock
        assertTrue(h.store.archivedPhotos.isEmpty())
        val abandoned = queue.abandonReconcile(committed.id, gesture) as VaultResult.Success
        assertEquals(ItemState.SKIPPED, abandoned.value.state)
        assertEquals("photo stays active", true, h.store.photos.getValue("p1").active)
        assertTrue(h.store.leases.isEmpty())
    }

    @Test fun `abandonReconcile rejects non-reconciling items`() = runTest {
        val h = harness("p1")
        val queue = guardedQueue(h, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId) // Upload executes only on explicit user trigger
        val item = h.store.itemsOf(jobId).single()
        assertTrue(queue.abandonReconcile(item.id, gesture) is VaultResult.Rejected)
        assertTrue(queue.abandonReconcile("missing", gesture) is VaultResult.Rejected)
    }

    // ---------------------------------------------------------------- defect regression: pre-staging failures

    @Test fun `render failure before staging lands FAILED releases lease and batch continues`() = runTest {
        val h = harness("p1", "p2")
        h.bytes.remove("p1") // renderer stand-in fails for p1 only, before any staging exists
        val queue = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val jobId = (queue.createJob(listOf("p1", "p2"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId) // Upload executes only on explicit user trigger
        val items = h.store.itemsOf(jobId)
        val failed = items.first { it.photoId == "p1" }
        assertEquals(ItemState.FAILED, failed.state)
        assertNull("FAILED before staging must persist with staged=null", failed.staged)
        assertNotNull("failure note expected", failed.note)
        // the healthy sibling of the same batch still reaches its terminal state
        assertEquals(ItemState.SUCCEEDED, items.first { it.photoId == "p2" }.state)
        assertNull("UPLOAD lease of the failed item must be released", h.store.leases["p1"])
        assertTrue(h.store.leases.isEmpty())
    }

    @Test fun `throwing renderer fails one item without stalling the batch`() = runTest {
        val h = harness("p1", "p2")
        val queue = SingleWriterUploadQueue(
            store = h.store,
            remoteFactory = { FakeRemoteTarget(bytesOf = { s -> h.store.stagedBytes(s.localName)!! }) },
            renderUploadJpeg = { photoId, _ ->
                if (photoId == "p1") throw IllegalStateException("renderer crash") else VaultResult.Success(h.bytes.getValue(photoId))
            },
            gestures = { true }, clock = clock, 
        )
        val jobId = (queue.createJob(listOf("p1", "p2"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId) // Upload executes only on explicit user trigger
        val items = h.store.itemsOf(jobId)
        val failed = items.first { it.photoId == "p1" }
        assertEquals(ItemState.FAILED, failed.state)
        assertTrue("note should name the pump error", failed.note.orEmpty().contains("pump error"))
        assertEquals(ItemState.SUCCEEDED, items.first { it.photoId == "p2" }.state)
        assertTrue(h.store.leases.isEmpty())
    }

    // ---------------------------------------------------------------- startup recovery (resumeAll)

    @Test fun `resumeAll re-pumps persisted QUEUED crash residue and is idempotent`() = runTest {
        val h = harness("p1", "p2")
        // StandardTestDispatcher: createJob returns before the background pump runs — items stay QUEUED
        // holding their UPLOAD leases, exactly the persisted shape a dead process leaves behind.
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1", "p2"), "t-1", gesture) as VaultResult.Success).value
        assertEquals(2, h.store.itemsOf(jobId).count { it.state == ItemState.QUEUED })
        assertNotNull("dead-process residue holds leases", h.store.leases["p1"])
        // a NEW queue over the same store (process restart) recovers everything
        val revived = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        assertTrue(revived.runJob(jobId) is VaultResult.Success) // Manual trigger pumps
        h.store.itemsOf(jobId).forEach { assertEquals(ItemState.SUCCEEDED, it.state) }
        assertEquals(2, h.store.receipts.size)
        assertEquals(listOf("p1", "p2"), h.store.archivedPhotos.sorted())
        assertTrue(h.store.leases.isEmpty())
        // second pass is a no-op: all items terminal → nothing to pump, no duplicate receipts or archives
        assertTrue("second runJob must be a clean no-op", revived.runJob(jobId) is VaultResult.Rejected)
        assertEquals(2, h.store.receipts.size)
        assertEquals(listOf("p1", "p2"), h.store.archivedPhotos.sorted())
    }

    @Test fun `resumeAll back-fills receipt archive for the crash window`() = runTest {
        val h = harness("p1")
        val queue = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId) // Upload executes only on explicit user trigger
        assertTrue(h.store.archivedPhotos.contains("p1"))
        // simulate the crash window between saveReceipt and archiveAfterReceipt:
        // remote success + receipt persisted, but the archive never ran and the lease is still held
        h.store.archivedPhotos.clear()
        h.store.leases["p1"] = h.store.itemsOf(jobId).single().id
        val report = h.store.sweepUnarchivedReceipts()
        assertEquals(ReceiptSweepReport(archived = 1, pending = 0), report)
        assertTrue(h.store.archivedPhotos.contains("p1"))
        assertNull("archived photo's UPLOAD lease must be released", h.store.leases["p1"])
    }

    @Test fun `sweep leaves lease-conflict receipts pending and never force-archives`() = runTest {
        val h = harness("p1")
        val queue = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        queue.runJob((queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value) // Manual trigger
        h.store.archivedPhotos.clear()
        h.store.leases["p1"] = "someone-else" // foreign holder: cannot prove the receipt is actionable
        val report = h.store.sweepUnarchivedReceipts()
        assertEquals(ReceiptSweepReport(archived = 0, pending = 1), report)
        assertTrue(h.store.archivedPhotos.isEmpty())
        assertEquals("someone-else", h.store.leases["p1"])
    }

    // ---------------------------------------------------------------- endpoint freeze guard

    @Test fun `configVersion drift fails items with re-create hint instead of retargeting`() = runTest {
        val h = harness("p1")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        assertEquals(ItemState.QUEUED, h.store.itemsOf(jobId).single().state)
        h.store.configVersion = 2L // server edited after the job froze its snapshot
        val revived = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        assertTrue(revived.runJob(jobId) is VaultResult.Success) // Manual trigger pumps
        val item = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.FAILED, item.state)
        assertTrue(item.note.orEmpty().contains("服务器配置已变更"))
        assertEquals(UploadFailureCode.TARGET_CHANGED, classifyUploadFailure(item))
        assertNull("guard failure must not keep the photo locked", h.store.leases["p1"])
    }

    @Test fun `decide is also blocked when configVersion moved past the frozen snapshot`() = runTest {
        val h = harness("p1")
        val queue = guardedQueue(h, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), seedConflict = true)
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId) // Upload executes only on explicit user trigger
        val item = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.CONFLICT_WAITING, item.state)
        h.store.configVersion = 2L
        val seen = item.conflictSeen!!
        val decided = queue.decide(item.id, ConflictDecision.Replace(seen), gesture) as VaultResult.Success
        assertEquals(ItemState.FAILED, decided.value.state)
        assertEquals(UploadFailureCode.TARGET_CHANGED, classifyUploadFailure(decided.value))
        // the seeded remote file survives untouched — the guard fired before any remote call
        assertTrue(h.remote!!.bytesOf("2026-01-01 000000-1.jpg")!!.contentEquals("someone-else".toByteArray()))
    }

    // ---------------------------------------------------------------- unsend eligibility (2026-11-03)

    // FAILED+RENAME_ISSUED is an unresolved commit ("rename may have executed, ACK lost"). Unsend must
    // refuse the whole batch and keep every recovery premise: staged bytes (UploadCommitter preflight
    // relies on stagedIntact) and the UPLOAD lease / config reference the reconciler needs.
    @Test fun `unsend rejects FAILED plus RENAME_ISSUED and preserves staged bytes and lease`() = runTest {
        val h = harness("p1", "p2")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1", "p2"), "t-1", gesture) as VaultResult.Success).value
        val bytes = "jpeg-p1".toByteArray()
        val staged = StagedJpeg("staged-p1", Digests.fingerprint(bytes), Digests.crc32Hex(bytes))
        h.store.stagedFiles[staged.localName] = bytes
        val queued = h.store.itemsOf(jobId).first { it.photoId == "p1" }
        h.store.save(queued.copy(state = ItemState.FAILED, phase = CommitPhase.RENAME_ISSUED, staged = staged))
        val queue = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val result = queue.unsend(listOf("p1"), gesture)
        assertTrue(result is VaultResult.Rejected)
        assertTrue((result as VaultResult.Rejected).reason.contains("失败"))
        val item = h.store.itemsOf(jobId).first { it.photoId == "p1" }
        assertEquals(ItemState.FAILED, item.state)
        assertEquals(CommitPhase.RENAME_ISSUED, item.phase)
        assertTrue("staged bytes must survive for commit recovery", bytes.contentEquals(h.store.stagedBytes(staged.localName)))
        assertEquals("UPLOAD lease must stay held by the recovering item", item.id, h.store.leases["p1"])
    }

    // Any RECONCILIATION_REQUIRED item in the selection refuses the WHOLE unsend (no partial
    // unsend); a reconciliation-only selection must be honestly rejected instead of the old
    // fake "success with no action" (it used to be filtered out as TERMINAL).
    @Test fun `unsend rejects the whole mixed selection when any item needs reconciliation`() = runTest {
        val h = harness("p1", "p2")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1", "p2"), "t-1", gesture) as VaultResult.Success).value
        val p1 = h.store.itemsOf(jobId).first { it.photoId == "p1" }
        h.store.save(p1.copy(state = ItemState.RECONCILIATION_REQUIRED, phase = CommitPhase.RENAME_ISSUED))
        val queue = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val mixed = queue.unsend(listOf("p1", "p2"), gesture)
        assertTrue(mixed is VaultResult.Rejected)
        assertTrue((mixed as VaultResult.Rejected).reason.contains("核对"))
        assertEquals("QUEUED sibling must be untouched by the refused batch", ItemState.QUEUED,
            h.store.itemsOf(jobId).first { it.photoId == "p2" }.state)
        assertEquals("RECONCILIATION_REQUIRED row must stay as-is", ItemState.RECONCILIATION_REQUIRED,
            h.store.itemsOf(jobId).first { it.photoId == "p1" }.state)
        val pure = queue.unsend(listOf("p1"), gesture)
        assertTrue("reconciliation-only selection must not fake success", pure is VaultResult.Rejected)
    }

    // Happy path regression: pure QUEUED items unsend to SKIPPED and release their leases.
    @Test fun `unsend skips queued items and releases their leases`() = runTest {
        val h = harness("p1", "p2")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1", "p2"), "t-1", gesture) as VaultResult.Success).value
        val queue = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        assertTrue(queue.unsend(listOf("p1", "p2"), gesture) is VaultResult.Success)
        h.store.itemsOf(jobId).forEach {
            assertEquals(ItemState.SKIPPED, it.state)
            assertEquals("撤回到图库", it.note)
        }
        assertTrue(h.store.leases.isEmpty())
    }

    // ---------------------------------------------------------------- unsend FAILED eligibility (2026-11-03)

    // FAILED without RENAME_ISSUED has NO unresolved remote commit: the only recovery consumer is
    // UploadCommitter.recoverAfterRenameIssued, which runs exclusively for phase==RENAME_ISSUED rows.
    // Staged bytes for such a row only serve retry reuse; unsend is the user explicitly abandoning the
    // job (a re-send re-renders), so the item may be unsent: staged cleaned, lease released.
    @Test fun `unsend allows FAILED without RENAME_ISSUED and cleans staged and lease`() = runTest {
        val h = harness("p1")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        val bytes = "jpeg-p1".toByteArray()
        val staged = StagedJpeg("staged-p1", Digests.fingerprint(bytes), Digests.crc32Hex(bytes))
        h.store.stagedFiles[staged.localName] = bytes
        h.store.leases["p1"] = h.store.itemsOf(jobId).single().id
        h.store.save(h.store.itemsOf(jobId).single().copy(state = ItemState.FAILED, phase = CommitPhase.NONE, staged = staged))
        val queue = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val result = queue.unsend(listOf("p1"), gesture)
        assertTrue(result.toString(), result is VaultResult.Success)
        val item = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.SKIPPED, item.state)
        assertEquals("撤回到图库", item.note)
        assertNull("staged bytes have no recovery value and must be cleaned", h.store.stagedBytes(staged.localName))
        assertNull("UPLOAD lease must be released so the photo can be re-sent", h.store.leases["p1"])
    }

    // The TARGET_CHANGED dead end, end to end: a server connection edit freezes out the old job
    // (FAILED/TARGET_CHANGED, phase stays NONE), retry loops back to the same FAILED, and photo
    // deletion is blocked by the upload rows — unsend is the only exit and must now succeed, after
    // which the photo can be re-sent against the new config.
    @Test fun `TARGET_CHANGED FAILED unsends then re-sends against the new config`() = runTest {
        val h = harness("p1")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        h.store.configVersion = 2L // server connection edited after the job froze its snapshot
        val queue = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        assertTrue(queue.runJob(jobId) is VaultResult.Success)
        val failed = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.FAILED, failed.state)
        assertEquals(CommitPhase.NONE, failed.phase)
        assertEquals(UploadFailureCode.TARGET_CHANGED, classifyUploadFailure(failed))
        // retry cannot escape: it re-pumps straight into the endpoint-freeze guard
        assertTrue(queue.retry(listOf(failed.id)) is VaultResult.Success)
        val still = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.FAILED, still.state)
        assertTrue(still.note.orEmpty().contains("服务器配置已变更"))
        // unsend is the exit: photo returns to the un-sorted area, lease free for a fresh job
        assertTrue(queue.unsend(listOf("p1"), gesture) is VaultResult.Success)
        assertEquals(ItemState.SKIPPED, h.store.itemsOf(jobId).single().state)
        assertTrue(h.store.leases.isEmpty())
        // re-send freezes the NEW config version and is accepted
        h.store.targets["t-1"] = TargetSnapshot("srv-1", "photos", "shutter", 2L)
        val resend = queue.createJob(listOf("p1"), "t-1", gesture)
        assertTrue(resend.toString(), resend is VaultResult.Success)
    }

    // ------------------------------------------------- 2026-11-03 regressions (remote factory / password boundary)

    /** Helper: a queue whose remote factory counts creations. NOTE (2026-11-03)
     *  ：app 工厂只**构建闭包**，真实取密是 per-operation（RealSmbRemoteTarget 每次远端操作
     *  调 password()）。"factory never invoked"只是"没有 adapter、没有远端调用"的判据；"没有取密"
     *  的强断言见 [AuditedRemote]（在密码回调层面直接断言）。 */
    private fun countingQueue(
        h: Harness,
        seed: (FakeRemoteTarget) -> Unit = {},
    ): Pair<SingleWriterUploadQueue, IntArray> {
        val creations = intArrayOf(0)
        val queue = SingleWriterUploadQueue(
            store = h.store,
            remoteFactory = {
                creations[0]++
                FakeRemoteTarget(bytesOf = { s -> h.store.stagedBytes(s.localName)!! }).also(seed)
            },
            renderUploadJpeg = { photoId, _ ->
                h.bytes[photoId]?.let { VaultResult.Success(it) } ?: VaultResult.Failure("RENDER_MISSING")
            },
            gestures = { true }, clock = clock,
        )
        return queue to creations
    }

    private fun craftedStage(h: Harness, photoId: String): StagedJpeg {
        val bytes = "jpeg-$photoId".toByteArray()
        val staged = StagedJpeg("staged-$photoId", Digests.fingerprint(bytes), Digests.crc32Hex(bytes))
        h.store.stagedFiles[staged.localName] = bytes
        return staged
    }

    // Case (a): a non-IOException escaping AFTER the remote rename completed (saveReceipt txn dies)
    // must fail the LATEST persisted row — phase/partFileId/attempt survive, never the pre-run snapshot.
    @Test fun `non-IO failure after remote rename keeps journal fields on the latest row`() = runTest {
        val h = harness("p1")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        h.store.failNextSaveReceipt = RuntimeException("receipt txn dead")
        val queue = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        assertTrue(queue.runJob(jobId) is VaultResult.Success)
        val item = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.FAILED, item.state)
        assertEquals("rename already executed: phase must stay RENAME_ISSUED, not roll back", CommitPhase.RENAME_ISSUED, item.phase)
        assertNotNull("partFileId written mid-run must survive the fallback save", item.partFileId)
        assertTrue(item.note.orEmpty().contains("pump error"))
        assertTrue("staged bytes survive for commit recovery", h.store.stagedBytes(item.staged!!.localName) != null)
        // unsend semantics key on the LATEST row: FAILED+RENAME_ISSUED still rejected (unresolved commit)
        val result = queue.unsend(listOf("p1"), gesture)
        assertTrue(result is VaultResult.Rejected)
        assertTrue((result as VaultResult.Rejected).reason.contains("失败"))
    }

    // Case (b): a non-IOException AFTER the receipt was persisted (archive txn dies) must not
    // downgrade the already-COMMITTED row; the startup sweep back-fills the archive via the lease.
    @Test fun `non-IO failure after persisted receipt never downgrades COMMITTED`() = runTest {
        val h = harness("p1")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        h.store.failNextArchive = RuntimeException("archive txn dead")
        val queue = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        assertTrue(queue.runJob(jobId) is VaultResult.Success)
        val item = h.store.itemsOf(jobId).single()
        assertEquals("committed row must never be downgraded by the pump fallback", ItemState.SUCCEEDED, item.state)
        assertEquals(CommitPhase.COMMITTED, item.phase)
        assertEquals(1, h.store.receipts.size)
        assertTrue("archive did not run yet", h.store.archivedPhotos.isEmpty())
        // lease deliberately NOT released for terminal rows: the sweep CAS keys on it
        assertEquals(item.id, h.store.leases["p1"])
        val report = h.store.sweepUnarchivedReceipts()
        assertEquals(ReceiptSweepReport(archived = 1, pending = 0), report)
        assertTrue(h.store.archivedPhotos.contains("p1"))
        assertNull(h.store.leases["p1"])
    }

    // After the user edits the same server's host/account/password, unsend must NEVER reach
    // the remote (the app factory would read the NEW password and authenticate the OLD endpoint).
    // Local safe-abandon: staged deleted, SKIPPED, lease released, note names the leftover part.
    @Test fun `unsend with config drift never calls the remote and abandons locally`() = runTest {
        val h = harness("p1")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        val queued = h.store.itemsOf(jobId).single()
        val staged = craftedStage(h, "p1")
        val partName = ".sd-${queued.id}-1.part"
        h.store.save(queued.copy(state = ItemState.FAILED, phase = CommitPhase.PART_VERIFIED, attemptTarget = snapshot, attempt = 1, partFileId = "fid-p1", staged = staged))
        h.store.configVersion = 2L // host/account/password edited on the same serverId
        val (queue, creations) = countingQueue(h)
        val result = queue.unsend(listOf("p1"), gesture)
        assertTrue(result.toString(), result is VaultResult.Success)
        assertEquals("no remote call, no current-password read", 0, creations[0])
        val item = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.SKIPPED, item.state)
        assertTrue("leftover part must be visible, not silent", item.note.orEmpty().contains(partName))
        assertTrue(item.note.orEmpty().contains("人工"))
        assertNull("local staged bytes are cleaned", h.store.stagedBytes(staged.localName))
        assertNull("UPLOAD lease released", h.store.leases["p1"])
    }

    // Config unchanged → unsend still cleans a provably-owned part remotely and settles.
    @Test fun `unsend deletes our own part when config is unchanged`() = runTest {
        val h = harness("p1")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        val queued = h.store.itemsOf(jobId).single()
        val staged = craftedStage(h, "p1")
        val partName = ".sd-${queued.id}-1.part"
        h.store.save(queued.copy(state = ItemState.FAILED, phase = CommitPhase.PART_VERIFIED, attemptTarget = snapshot, attempt = 1, partFileId = "fid-p1", staged = staged))
        var remote: FakeRemoteTarget? = null
        val (queue, _) = countingQueue(h) { target ->
            // the part exists on the remote and its fileId proves our ownership
            target.seedOwned(partName, "part-bytes".toByteArray(), "fid-p1")
            remote = target
        }
        val result = queue.unsend(listOf("p1"), gesture)
        assertTrue(result.toString(), result is VaultResult.Success)
        assertFalse("owned part must be deleted remotely", remote!!.contains(partName))
        val item = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.SKIPPED, item.state)
        assertEquals("撤回到图库", item.note)
        assertNull(h.store.leases["p1"])
    }

    // A part that is provably NOT ours (fileId mismatch) must not block settlement — the
    // delete is best-effort and the row still lands SKIPPED with lease released.
    @Test fun `unsend survives a part that is no longer ours`() = runTest {
        val h = harness("p1")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        val queued = h.store.itemsOf(jobId).single()
        val staged = craftedStage(h, "p1")
        val partName = ".sd-${queued.id}-1.part"
        h.store.save(queued.copy(state = ItemState.FAILED, phase = CommitPhase.PART_VERIFIED, attemptTarget = snapshot, attempt = 1, partFileId = "fid-p1", staged = staged))
        var remote: FakeRemoteTarget? = null
        val (queue, _) = countingQueue(h) { target ->
            target.seedOwned(partName, "someone-else".toByteArray(), "fid-other")
            remote = target
        }
        val result = queue.unsend(listOf("p1"), gesture)
        assertTrue(result.toString(), result is VaultResult.Success)
        val item = h.store.itemsOf(jobId).single()
        assertEquals("not-our part cannot block settlement", ItemState.SKIPPED, item.state)
        assertEquals("撤回到图库", item.note)
        assertTrue("the other writer's part must survive", remote!!.contains(partName))
        assertNull(h.store.leases["p1"])
    }

    // 2026-11-03：远端 part 实际存在，deleteOwnPart 的 OPEN_DELETE 报共享/
    // 父路径故障（NAS 挂载/父目录临时不可达，STATUS_OBJECT_PATH_NOT_FOUND/BAD_NETWORK_* 一类）。
    // 这类状态与"名称不存在"在适配器分类时同型抛出——不能证明 part 不在，绝不能判 Clean：
    // part 必须进人工清理名单，note 警告人工核对，且不得误称"配置已变更"。
    @Test fun `unsend treats a path fault on an existing part as uncertain cleanup residue`() = runTest {
        val h = harness("p1")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        val queued = h.store.itemsOf(jobId).single()
        val staged = craftedStage(h, "p1")
        val partName = ".sd-${queued.id}-1.part"
        h.store.save(queued.copy(state = ItemState.FAILED, phase = CommitPhase.PART_VERIFIED, attemptTarget = snapshot, attempt = 1, partFileId = "fid-p1", staged = staged))
        var remote: FakeRemoteTarget? = null
        val faults = mutableMapOf<String, Exception>(partName to RemoteShareOrPathFaultIOException())
        val queue = SingleWriterUploadQueue(
            store = h.store,
            remoteFactory = {
                FakeRemoteTarget(bytesOf = { s -> h.store.stagedBytes(s.localName)!! }).also {
                    it.seedOwned(partName, "part-bytes".toByteArray(), "fid-p1") // the part EXISTS
                    remote = it
                }.let { PartFaultRemote(it, faults) }
            },
            renderUploadJpeg = { photoId, _ ->
                h.bytes[photoId]?.let { VaultResult.Success(it) } ?: VaultResult.Failure("RENDER_MISSING")
            },
            gestures = { true }, clock = clock,
        )
        val result = queue.unsend(listOf("p1"), gesture)
        assertTrue(result.toString(), result is VaultResult.Success)
        assertEquals("path fault on an existing part is manual-cleanup residue", listOf(partName),
            (result as VaultResult.Success).value.manualCleanupParts)
        assertTrue("the un-deleted part must survive on the remote", remote!!.contains(partName))
        val item = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.SKIPPED, item.state)
        assertTrue(item.note.orEmpty().contains("人工核对"))
        assertTrue("must be reported as a cleanup failure, not silent success", item.note.orEmpty().contains("清理失败"))
        assertFalse("a plain path fault must NOT be blamed on config drift", item.note.orEmpty().contains("配置已变更"))
        assertNull(h.store.leases["p1"])
    }

    // 反例保留：确切的"名称不存在"（RemotePartAbsentIOException）仍是非阻塞 Clean——part
    // 证明已不在远端，无可清理，outcome 无人工名单。
    @Test fun `unsend treats an exactly-absent part as clean non-blocking`() = runTest {
        val h = harness("p1")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        val queued = h.store.itemsOf(jobId).single()
        val staged = craftedStage(h, "p1")
        h.store.save(queued.copy(state = ItemState.FAILED, phase = CommitPhase.PART_VERIFIED, attemptTarget = snapshot, attempt = 1, partFileId = "fid-p1", staged = staged))
        val (queue, _) = countingQueue(h) // remote left empty: the part NAME is exactly absent
        val result = queue.unsend(listOf("p1"), gesture)
        assertTrue(result.toString(), result is VaultResult.Success)
        assertEquals(emptyList<String>(), (result as VaultResult.Success).value.manualCleanupParts)
        assertEquals("撤回到图库", h.store.itemsOf(jobId).single().note)
        assertNull(h.store.leases["p1"])
    }

    // 同款交错在 abandonReconcile：非漂移 + part 存在 + 清理时路径故障 → 警告人工核对，
    // 不得静默当作已清理，也不得误称配置漂移。
    @Test fun `abandonReconcile with a path fault on an existing part warns manual cleanup`() = runTest {
        val h = harness("p1")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        val queued = h.store.itemsOf(jobId).single()
        val staged = craftedStage(h, "p1")
        val partName = ".sd-${queued.id}-1.part"
        h.store.save(queued.copy(state = ItemState.RECONCILIATION_REQUIRED, phase = CommitPhase.RENAME_ISSUED, attemptTarget = snapshot, attempt = 1, partFileId = "fid-p1", staged = staged))
        val faults = mutableMapOf<String, Exception>(partName to RemoteShareOrPathFaultIOException())
        val queue = SingleWriterUploadQueue(
            store = h.store,
            remoteFactory = {
                PartFaultRemote(FakeRemoteTarget(bytesOf = { s -> h.store.stagedBytes(s.localName)!! }).also {
                    it.seedOwned(partName, "part-bytes".toByteArray(), "fid-p1")
                }, faults)
            },
            renderUploadJpeg = { photoId, _ ->
                h.bytes[photoId]?.let { VaultResult.Success(it) } ?: VaultResult.Failure("RENDER_MISSING")
            },
            gestures = { true }, clock = clock,
        )
        val result = queue.abandonReconcile(queued.id, gesture)
        assertTrue(result.toString(), result is VaultResult.Success)
        val after = (result as VaultResult.Success).value
        assertEquals(ItemState.SKIPPED, after.state)
        assertEquals(CommitPhase.NONE, after.phase)
        assertTrue(after.note.orEmpty().contains("人工核对"))
        assertTrue(after.note.orEmpty().contains(partName))
        assertFalse("path fault must NOT be blamed on config drift", after.note.orEmpty().contains("配置已变更"))
        assertNull(h.store.stagedBytes(staged.localName))
        assertNull(h.store.leases["p1"])
    }

    // The permanent dead end — FAILED+RENAME_ISSUED + config drift — gets a verified exit via
    // explicit user confirmation: local abandon, no remote call, phase reset (photo deletion
    // unblocked), lease released, and a re-send against the new config is accepted.
    @Test fun `drifted RENAME_ISSUED row exits via explicit abandon and frees the photo`() = runTest {
        val h = harness("p1")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        val queued = h.store.itemsOf(jobId).single()
        val staged = craftedStage(h, "p1")
        h.store.save(queued.copy(state = ItemState.FAILED, phase = CommitPhase.RENAME_ISSUED, attemptTarget = snapshot, attempt = 1, partFileId = "fid-p1", staged = staged))
        h.store.configVersion = 2L // lost-ACK row, then the user legitimately edits the server config
        val (queue, creations) = countingQueue(h)
        assertTrue("unsend still refuses the unresolved commit", queue.unsend(listOf("p1"), gesture) is VaultResult.Rejected)
        val result = queue.abandonDriftedRenameIssued(queued.id, gesture)
        assertTrue(result.toString(), result is VaultResult.Success)
        val after = (result as VaultResult.Success).value
        assertEquals(ItemState.SKIPPED, after.state)
        assertEquals("phase must leave RENAME_ISSUED or photo deletion stays blocked", CommitPhase.NONE, after.phase)
        assertTrue(after.note.orEmpty().contains("人工核对"))
        assertNull("staged deleted locally", h.store.stagedBytes(staged.localName))
        assertNull("UPLOAD lease released", h.store.leases["p1"])
        assertEquals("no remote call, no current-password read", 0, creations[0])
        // re-send freezes the new config version and is accepted
        h.store.targets["t-1"] = TargetSnapshot("srv-1", "photos", "shutter", 2L)
        val resend = queue.createJob(listOf("p1"), "t-1", gesture)
        assertTrue(resend.toString(), resend is VaultResult.Success)
    }

    // Variant: recheck first (endpoint-freeze guard turns RECONCILIATION_REQUIRED into FAILED
    // keeping RENAME_ISSUED), then the explicit abandon still settles the row.
    @Test fun `recheck-first FAILED drifted rename row also settles via abandon`() = runTest {
        val h = harness("p1")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        val queued = h.store.itemsOf(jobId).single()
        val staged = craftedStage(h, "p1")
        h.store.save(queued.copy(state = ItemState.RECONCILIATION_REQUIRED, phase = CommitPhase.RENAME_ISSUED, attemptTarget = snapshot, attempt = 1, partFileId = "fid-p1", staged = staged))
        h.store.configVersion = 2L
        val (queue, creations) = countingQueue(h)
        val rechecked = queue.recheck(queued.id) as VaultResult.Success
        assertEquals(ItemState.FAILED, rechecked.value.state)
        assertEquals(CommitPhase.RENAME_ISSUED, rechecked.value.phase)
        val abandoned = queue.abandonDriftedRenameIssued(queued.id, gesture)
        assertTrue(abandoned.toString(), abandoned is VaultResult.Success)
        assertEquals(ItemState.SKIPPED, (abandoned as VaultResult.Success).value.state)
        assertEquals(CommitPhase.NONE, abandoned.value.phase)
        assertNull(h.store.leases["p1"])
        assertEquals(0, creations[0])
    }

    // Rejects: no drift (normal recovery still available), wrong phase, wrong state.
    @Test fun `abandonDriftedRenameIssued rejects rows with a recovery path or wrong shape`() = runTest {
        val h = harness("p1", "p2")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1", "p2"), "t-1", gesture) as VaultResult.Success).value
        val p1 = h.store.itemsOf(jobId).first { it.photoId == "p1" }
        val p2 = h.store.itemsOf(jobId).first { it.photoId == "p2" }
        val staged = craftedStage(h, "p1")
        h.store.save(p1.copy(state = ItemState.FAILED, phase = CommitPhase.RENAME_ISSUED, staged = staged))
        val (queue, _) = countingQueue(h)
        assertTrue("no drift → normal recovery path", queue.abandonDriftedRenameIssued(p1.id, gesture) is VaultResult.Rejected)
        h.store.configVersion = 2L
        h.store.save(h.store.load(p1.id).copy(state = ItemState.FAILED, phase = CommitPhase.PART_VERIFIED, staged = staged))
        assertTrue("wrong phase → rejected", queue.abandonDriftedRenameIssued(p1.id, gesture) is VaultResult.Rejected)
        // SKIPPED+RENAME_ISSUED is NO LONGER a "wrong shape" under drift: it is the historical dead row
        // the pre-fix drifted abandonReconcile wrote, and the relaxed outlet must settle it .
        h.store.save(p2.copy(state = ItemState.SKIPPED, phase = CommitPhase.RENAME_ISSUED))
        val settled = queue.abandonDriftedRenameIssued(p2.id, gesture) as VaultResult.Success
        assertEquals(CommitPhase.NONE, settled.value.phase)
        assertEquals(ItemState.SKIPPED, settled.value.state)
        // Any other terminal state with RENAME_ISSUED stays rejected (no outlet beyond FAILED/SKIPPED).
        h.store.seedJournal(p2.copy(state = ItemState.SUCCEEDED, phase = CommitPhase.RENAME_ISSUED))
        assertTrue("terminal-with-commit shape → rejected", queue.abandonDriftedRenameIssued(p2.id, gesture) is VaultResult.Rejected)
        assertTrue(queue.abandonDriftedRenameIssued("missing", gesture) is VaultResult.Rejected)
    }

    // Sibling: abandonReconcile has the same credential/endpoint skew hazard — with drift it
    // must not touch the remote either, and the leftover part stays visible via the note.
    // 2026-11-03 扩展：漂移"跳过"=显式人工决议收尾——phase 必须复位 NONE、staged 必须
    // 删除（否则 SKIPPED+RENAME_ISSUED 死行永远挡住照片删除，且 retry/新出口都不收它）。
    @Test fun `abandonReconcile with drift does not call the remote`() = runTest {
        val h = harness("p1")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        val queued = h.store.itemsOf(jobId).single()
        val staged = craftedStage(h, "p1")
        val partName = ".sd-${queued.id}-1.part"
        h.store.save(queued.copy(state = ItemState.RECONCILIATION_REQUIRED, phase = CommitPhase.RENAME_ISSUED, attemptTarget = snapshot, attempt = 1, partFileId = "fid-p1", staged = staged))
        h.store.configVersion = 2L
        val (queue, creations) = countingQueue(h)
        val result = queue.abandonReconcile(queued.id, gesture)
        assertTrue(result.toString(), result is VaultResult.Success)
        val after = (result as VaultResult.Success).value
        assertEquals(ItemState.SKIPPED, after.state)
        assertEquals("manual resolution must reset the phase (no dead RENAME_ISSUED row)", CommitPhase.NONE, after.phase)
        assertTrue("leftover part must be visible, not silent", after.note.orEmpty().contains("人工"))
        assertTrue(after.note.orEmpty().contains(partName))
        assertNull("staged bytes must be deleted by the manual resolution", h.store.stagedBytes(staged.localName))
        assertNull(h.store.leases["p1"])
        assertEquals("no remote call, no current-password read", 0, creations[0])
    }

    // Non-drift sibling: the same explicit-resolution closure — phase reset and staged cleanup apply
    // identically when the remote part delete did run (no residue note, ordinary skip text).
    @Test fun `abandonReconcile without drift also resets phase and cleans staged`() = runTest {
        val h = harness("p1")
        val queue = guardedQueue(h, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId) // Manual trigger pumps
        val committed = h.store.itemsOf(jobId).single()
        val staged = craftedStage(h, "p1")
        h.store.seedJournal(committed.copy(state = ItemState.RECONCILIATION_REQUIRED, phase = CommitPhase.RENAME_ISSUED, staged = staged))
        val abandoned = queue.abandonReconcile(committed.id, gesture) as VaultResult.Success
        assertEquals(ItemState.SKIPPED, abandoned.value.state)
        assertEquals(CommitPhase.NONE, abandoned.value.phase)
        assertNull("staged cleaned even when the remote delete ran", h.store.stagedBytes(staged.localName))
        assertFalse(abandoned.value.note.orEmpty().contains("远端可能残留"))
        assertTrue(h.store.leases.isEmpty())
    }

    // ------------------------------------------------- 2026-11-03:unsend outcome

    @Test fun `drifted unsend reports the leftover parts in the outcome`() = runTest {
        val h = harness("p1")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        val queued = h.store.itemsOf(jobId).single()
        val staged = craftedStage(h, "p1")
        val partName = ".sd-${queued.id}-1.part"
        h.store.save(queued.copy(state = ItemState.FAILED, phase = CommitPhase.PART_VERIFIED, attemptTarget = snapshot, attempt = 1, partFileId = "fid-p1", staged = staged))
        h.store.configVersion = 2L
        val (queue, _) = countingQueue(h)
        val result = queue.unsend(listOf("p1"), gesture) as VaultResult.Success
        // The manual-cleanup warning rides on the OPERATION RESULT (VM feedback text), not only
        // the row note — an all-SKIPPED job drops out of the tasks list (unresolved=0).
        assertEquals(listOf(partName), result.value.manualCleanupParts)
    }

    @Test fun `undrifted unsend outcome carries no manual cleanup`() = runTest {
        val h = harness("p1", "p2")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1", "p2"), "t-1", gesture) as VaultResult.Success).value
        val (queue, _) = countingQueue(h)
        val result = queue.unsend(listOf("p1", "p2"), gesture) as VaultResult.Success
        assertEquals(emptyList<String>(), result.value.manualCleanupParts)
    }

    // ------------------------------------------------- 2026-11-03 password-gate test seam

    /** Test seam: delegates to a Fake remote but routes EVERY remote operation through a
     *  password gate first — the app's per-operation decrypt boundary (RealSmbRemoteTarget.withTarget
     *  calls password() before each SMB op, including readPreview). Counters make "did not fetch the
     *  password / refused at the boundary" directly assertable at the callback level. */
    private class AuditedRemote(
        private val inner: FakeRemoteTarget,
        private val password: () -> CharArray,
    ) : RemoteTargetPort by inner, RemotePreviewSupport {
        var passwordFetches = 0; private set
        var driftRefusals = 0; private set
        var previewReads = 0; private set
        private fun gate() {
            try { password().fill('\u0000'); passwordFetches++ } catch (e: TargetDriftIOException) { driftRefusals++; throw e }
        }
        override fun createExclusiveAndWrite(
            partName: String,
            staged: StagedJpeg,
            onProgress: (Double) -> Unit,
        ): RemoteIdentity {
            gate(); return inner.createExclusiveAndWrite(partName, staged)
        }
        override fun readBack(name: String): Fingerprint? { gate(); return inner.readBack(name) }
        override fun identity(name: String): RemoteIdentity? { gate(); return inner.identity(name) }
        override fun renameNoReplace(from: String, to: String, expectedPartFileId: String, fingerprint: Fingerprint): RenameResult { gate(); return inner.renameNoReplace(from, to, expectedPartFileId, fingerprint) }
        override fun replaceIfStill(part: String, expectedPartFileId: String, target: String, expected: RemoteIdentity,
            stagedFingerprint: Fingerprint): ReplaceResult {
            gate(); return inner.replaceIfStill(part, expectedPartFileId, target, expected, stagedFingerprint)
        }
        override fun deleteOwnPart(partName: String, expectedFileId: String) { gate(); inner.deleteOwnPart(partName, expectedFileId) }
        override suspend fun readPreview(name: String, identity: RemoteIdentity, maxBytes: Long): RemotePreviewState {
            gate(); previewReads++; return inner.readPreview(name, identity, maxBytes)
        }
    }

    /** 冲突页自动订阅场景：collect 即订阅（ConflictScreen RemotePreview）。冻结期内预览可用；
     *  同一 job 的 adapter 已缓存（remotes map）后发生漂移——再订阅必须被拒，且不再取密、
     *  不再调远端（漂移检查必须 per-call，不能烘焙进工厂）。 */
    @Test fun `remotePreview serves the conflict then refuses the cached adapter after drift`() = runTest {
        val h = harness("p1")
        var audited: AuditedRemote? = null
        val queue = SingleWriterUploadQueue(
            store = h.store,
            remoteFactory = {
                AuditedRemote(
                    FakeRemoteTarget(bytesOf = { s -> h.store.stagedBytes(s.localName)!! })
                        .also { it.seed("2026-01-01 000000-1.jpg", "someone-else".toByteArray()) },
                    password = { "pw".toCharArray() },
                ).also { audited = it }
            },
            renderUploadJpeg = { photoId, _ -> VaultResult.Success(h.bytes.getValue(photoId)) },
            gestures = { true }, clock = clock,
        )
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId) // Manual trigger pumps
        val item = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.CONFLICT_WAITING, item.state)
        val seen = item.conflictSeen!!

        val fetchesBefore = audited!!.passwordFetches
        val readsBefore = audited.previewReads
        val before = queue.remotePreview(item.id, seen).last()
        assertTrue("control: the preview is available while the config is frozen", before is RemotePreviewState.Available)
        assertEquals(readsBefore + 1, audited.previewReads)
        assertEquals(fetchesBefore + 1, audited.passwordFetches)

        h.store.configVersion = 2L // host/account/password edited on the same serverId
        val after = queue.remotePreview(item.id, seen).last()
        assertTrue("drift must refuse the preview", after is RemotePreviewState.NotAvailable)
        assertEquals("no extra remote read after drift (cached adapter must not be consulted)", readsBefore + 1, audited.previewReads)
        assertEquals("no credential fetch after drift", fetchesBefore + 1, audited.passwordFetches)
        assertEquals(0, audited.driftRefusals)
    }

    /** 预览在漂移**之后**才第一次订阅（改配置→重开冲突页）：连 adapter 都不该构建。 */
    @Test fun `remotePreview never builds the adapter when the config already drifted`() = runTest {
        val h = harness("p1")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        val item = h.store.itemsOf(jobId).single()
        val staged = craftedStage(h, "p1")
        val seen = RemoteIdentity("fid-x", "v1")
        h.store.save(item.copy(state = ItemState.CONFLICT_WAITING, conflictSeen = seen))
        h.store.configVersion = 2L
        val (queue, creations) = countingQueue(h)
        val state = queue.remotePreview(item.id, seen).last()
        assertTrue(state is RemotePreviewState.NotAvailable)
        assertEquals("no adapter, no password closure, no remote call", 0, creations[0])
    }

    /** Mid-render TOCTOU：guard 在渲染前通过（此刻配置未变），用户在渲染期间保存了新配置
     *  ——guard 只查一次，但下一次远端操作的取密闭包按冻结 configVersion 校验当前 server 行，
     *  版本不符在解密边界抛 TargetDriftIOException → FAILED(io:…)，绝不拿当前密码认证冻结端点。 */
    @Test fun `config edit during render is refused at the next password fetch`() = runTest {
        val h = harness("p1")
        var audited: AuditedRemote? = null
        val queue = SingleWriterUploadQueue(
            store = h.store,
            remoteFactory = {
                AuditedRemote(FakeRemoteTarget(bytesOf = { s -> h.store.stagedBytes(s.localName)!! }),
                    password = {
                        if (h.store.configVersion != 1L) throw TargetDriftIOException() else "pw".toCharArray()
                    }).also { audited = it }
            },
            // the guard runs BEFORE the render: it passes, then the settings save lands mid-render
            renderUploadJpeg = { photoId, _ -> h.store.configVersion = 2L; VaultResult.Success(h.bytes.getValue(photoId)) },
            gestures = { true }, clock = clock,
        )
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        assertTrue(queue.runJob(jobId) is VaultResult.Success)
        val item = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.FAILED, item.state)
        assertTrue(item.note.orEmpty().contains("io: TargetDriftIOException"))
        assertEquals("the drift must surface as TARGET_CHANGED, not an auth fault", UploadFailureCode.TARGET_CHANGED, classifyUploadFailure(item))
        assertEquals("the very first remote op was refused at the decrypt boundary", 0, audited!!.passwordFetches)
        assertTrue(audited.driftRefusals >= 1)
        // committer-FAILED (io fault) keeps the UPLOAD lease by existing semantics (retry/repair CAS on it),
        // unlike the guard/render paths that release immediately; unsend below settles and releases it.
        assertEquals("lease stays held by the failed item (pre-existing FAILED semantics)", item.id, h.store.leases["p1"])
        assertTrue(queue.unsend(listOf("p1"), gesture) is VaultResult.Success)
        assertNull("unsend settles the row and releases the lease", h.store.leases["p1"])
    }

    /** Adjacent-ops TOCTOU：第一次 SMB 操作（createExclusive）取密成功后、第二次操作前用户
     *  保存了新配置——第二次取密按冻结版本校验即拒绝，part 不再推进，FAILED(io:…)。 */
    @Test fun `config edit between two remote operations is refused before the second fetch`() = runTest {
        val h = harness("p1")
        var audited: AuditedRemote? = null
        var fetches = 0
        val queue = SingleWriterUploadQueue(
            store = h.store,
            remoteFactory = {
                AuditedRemote(FakeRemoteTarget(bytesOf = { s -> h.store.stagedBytes(s.localName)!! }),
                    password = {
                        fetches++
                        if (fetches > 1) {
                            // the settings save lands right after the first SMB operation
                            h.store.configVersion = 2L
                            throw TargetDriftIOException()
                        } else "pw".toCharArray()
                    }).also { audited = it }
            },
            renderUploadJpeg = { photoId, _ -> VaultResult.Success(h.bytes.getValue(photoId)) },
            gestures = { true }, clock = clock,
        )
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        assertTrue(queue.runJob(jobId) is VaultResult.Success)
        val item = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.FAILED, item.state)
        assertTrue(item.note.orEmpty().contains("io: TargetDriftIOException"))
        assertEquals(UploadFailureCode.TARGET_CHANGED, classifyUploadFailure(item))
        assertEquals("exactly one password fetch went through before the drift", 1, audited!!.passwordFetches)
        assertEquals(1, audited.driftRefusals)
    }

    // ------------------------------------------------- 2026-11-03 drift-after-Loading seams

    /** 入口门禁通过（配置未变）→ Loading 已发出 → readPreview 的取密边界抛
     *  TargetDriftIOException（保存配置落在 Loading 与密码回调之间）——异常必须在预览边界转为
     *  NotAvailable，绝不穿出 flow 崩溃收集协程（ConflictScreen collectAsStateWithLifecycle 无 catch）；
     *  缓存 adapter 的第二次订阅在入口门禁被拒。确定性：漂移由密码回调本身触发，无真实时序。 */
    @Test fun `mid-op drift during preview lands NotAvailable instead of escaping the flow`() = runTest {
        val h = harness("p1")
        var audited: AuditedRemote? = null
        var calls = 0
        var callsAllowed = Int.MAX_VALUE // runJob's own fetches are unrestricted
        val queue = SingleWriterUploadQueue(
            store = h.store,
            remoteFactory = {
                AuditedRemote(
                    FakeRemoteTarget(bytesOf = { s -> h.store.stagedBytes(s.localName)!! })
                        .also { it.seed("2026-01-01 000000-1.jpg", "someone-else".toByteArray()) },
                    // the settings save lands after runJob: from the NEXT credential fetch on, the
                    // per-op decrypt boundary refuses (deterministic — no wall-clock interleaving)
                    password = {
                        calls++
                        if (calls > callsAllowed) {
                            h.store.configVersion = 2L
                            throw TargetDriftIOException()
                        } else "pw".toCharArray()
                    },
                ).also { audited = it }
            },
            renderUploadJpeg = { photoId, _ -> VaultResult.Success(h.bytes.getValue(photoId)) },
            gestures = { true }, clock = clock,
        )
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId)
        val item = h.store.itemsOf(jobId).single()
        assertEquals(ItemState.CONFLICT_WAITING, item.state)
        val seen = item.conflictSeen!!

        // The preview's readPreview is the FIRST credential fetch after runJob — the drift lands exactly
        // between the entry gate (passed: config still frozen) and the read. toList() completes only when
        // the flow completes normally; an escaping drift exception fails here.
        callsAllowed = calls
        val states = queue.remotePreview(item.id, seen).toList()
        assertEquals(listOf(RemotePreviewState.Loading, RemotePreviewState.NotAvailable), states)
        assertTrue("the drift was refused at the credential boundary", audited!!.driftRefusals >= 1)

        // cached adapter, entry gate now sees the drift: immediate NotAvailable, no Loading, no read
        val second = queue.remotePreview(item.id, seen).toList()
        assertEquals(listOf(RemotePreviewState.NotAvailable), second)
    }

    /** 未漂移的历史 SKIPPED+RENAME_ISSUED 死行（旧 abandonReconcile 只改 state 不
     *  复位 phase 造出）——出口不要求漂移即可收尾：phase 复位、staged 删除、lease 释放、note 人工
     *  核对且**不误称配置已变更**；全程不触远端（无恢复消费者，本地结案即安全）。 */
    @Test fun `undrifted historical SKIPPED RENAME_ISSUED row settles via the outlet`() = runTest {
        val h = harness("p1")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        val item = h.store.itemsOf(jobId).single()
        val staged = craftedStage(h, "p1")
        h.store.releaseUploadLease(h.store.load(item.id)) // historical row: the old abandonReconcile already released it
        h.store.seedJournal(item.copy(state = ItemState.SKIPPED, phase = CommitPhase.RENAME_ISSUED, attemptTarget = snapshot, attempt = 1, partFileId = "fid-p1", staged = staged))
        val (queue, creations) = countingQueue(h)
        val result = queue.abandonDriftedRenameIssued(item.id, gesture)
        assertTrue(result.toString(), result is VaultResult.Success)
        val after = (result as VaultResult.Success).value
        assertEquals(ItemState.SKIPPED, after.state)
        assertEquals("phase must leave RENAME_ISSUED or photo deletion stays blocked", CommitPhase.NONE, after.phase)
        assertTrue(after.note.orEmpty().contains("人工核对"))
        assertFalse("undrifted row must not be told the config changed", after.note.orEmpty().contains("配置已变更"))
        assertNull("staged deleted locally", h.store.stagedBytes(staged.localName))
        assertNull("UPLOAD lease released", h.store.leases["p1"])
        assertEquals("local-only outlet: no adapter, no remote call", 0, creations[0])
    }

    /** 残留按 deleteOwnPart 的**实际结果**归档——单项漂移（mid-op TargetDriftIOException，
     *  即取密边界拒绝）、单项真实 IO 失败、单项清理成功，三项各自的 note 与 outcome 必须区分成因；
     *  普通网络故障不得误写"配置已变更"。 */
    private class PartFaultRemote(
        private val inner: FakeRemoteTarget,
        private val faults: MutableMap<String, Exception>,
    ) : RemoteTargetPort by inner {
        override fun deleteOwnPart(partName: String, expectedFileId: String) {
            faults[partName]?.let { throw it } ?: inner.deleteOwnPart(partName, expectedFileId)
        }
    }

    @Test fun `unsend classifies part cleanup residue by the actual outcome per item`() = runTest {
        val h = harness("p1", "p2", "p3")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1", "p2", "p3"), "t-1", gesture) as VaultResult.Success).value
        val rows = h.store.itemsOf(jobId).associateBy { it.photoId }
        fun crafted(photoId: String) = craftedStage(h, photoId)
        fun partName(photoId: String) = ".sd-${rows.getValue(photoId).id}-1.part"
        h.store.save(rows.getValue("p1").copy(state = ItemState.FAILED, phase = CommitPhase.PART_VERIFIED, attemptTarget = snapshot, attempt = 1, partFileId = "fid-p1", staged = crafted("p1")))
        h.store.save(rows.getValue("p2").copy(state = ItemState.FAILED, phase = CommitPhase.PART_VERIFIED, attemptTarget = snapshot, attempt = 1, partFileId = "fid-p2", staged = crafted("p2")))
        h.store.save(rows.getValue("p3").copy(state = ItemState.FAILED, phase = CommitPhase.PART_VERIFIED, attemptTarget = snapshot, attempt = 1, partFileId = "fid-p3", staged = crafted("p3")))
        val faults: MutableMap<String, Exception> = mutableMapOf(
            partName("p1") to TargetDriftIOException(),          // mid-op drift at the credential boundary
            partName("p2") to RemoteNetworkFaultIOException(),   // plain network failure during cleanup
        )
        val queue = SingleWriterUploadQueue(
            store = h.store,
            remoteFactory = { PartFaultRemote(FakeRemoteTarget(bytesOf = { s -> h.store.stagedBytes(s.localName)!! }), faults) },
            renderUploadJpeg = { photoId, _ -> h.bytes[photoId]?.let { VaultResult.Success(it) } ?: VaultResult.Failure("RENDER_MISSING") },
            gestures = { true }, clock = clock,
        )
        val result = queue.unsend(listOf("p1", "p2", "p3"), gesture)
        assertTrue(result.toString(), result is VaultResult.Success)
        val outcome = (result as VaultResult.Success).value
        assertEquals("only the two failed cleanups are residue", listOf(partName("p1"), partName("p2")), outcome.manualCleanupParts)
        val after = h.store.itemsOf(jobId).associateBy { it.photoId }
        after.values.forEach {
            assertEquals(ItemState.SKIPPED, it.state)
            assertNull(h.store.leases[it.photoId])
            assertNull("staged bytes cleaned for every row", h.store.stagedBytes(it.staged!!.localName))
        }
        val note1 = after.getValue("p1").note.orEmpty()
        assertTrue(note1.contains("配置已变更")); assertTrue(note1.contains(partName("p1"))); assertTrue(note1.contains("人工核对"))
        val note2 = after.getValue("p2").note.orEmpty()
        assertTrue("IO failure must warn about the residue", note2.contains("远端可能残留")); assertTrue(note2.contains(partName("p2")))
        assertFalse("plain network failure must NOT claim a config change", note2.contains("配置已变更"))
        assertEquals("clean delete settles with the ordinary text", "撤回到图库", after.getValue("p3").note)
    }

    /** Sibling：abandonReconcile 非漂移分支的 deleteOwnPart 真实失败（网络故障）同样
     *  不得静默当作已清理——note 必须给出人工核对警告且不误写配置已变更。 */
    @Test fun `abandonReconcile reports residue when the part cleanup actually fails`() = runTest {
        val h = harness("p1")
        val cold = h.queue(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()))
        val jobId = (cold.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        val item = h.store.itemsOf(jobId).single()
        val staged = craftedStage(h, "p1")
        val partName = ".sd-${item.id}-1.part"
        h.store.save(item.copy(state = ItemState.RECONCILIATION_REQUIRED, phase = CommitPhase.RENAME_ISSUED, attemptTarget = snapshot, attempt = 1, partFileId = "fid-p1", staged = staged))
        val faults: MutableMap<String, Exception> = mutableMapOf(partName to RemoteNetworkFaultIOException())
        val queue = SingleWriterUploadQueue(
            store = h.store,
            remoteFactory = { PartFaultRemote(FakeRemoteTarget(bytesOf = { s -> h.store.stagedBytes(s.localName)!! }), faults) },
            renderUploadJpeg = { photoId, _ -> h.bytes[photoId]?.let { VaultResult.Success(it) } ?: VaultResult.Failure("RENDER_MISSING") },
            gestures = { true }, clock = clock,
        )
        val result = queue.abandonReconcile(item.id, gesture)
        assertTrue(result.toString(), result is VaultResult.Success)
        val after = (result as VaultResult.Success).value
        assertEquals(ItemState.SKIPPED, after.state)
        assertEquals(CommitPhase.NONE, after.phase)
        val note = after.note.orEmpty()
        assertTrue("IO failure must warn about the residue", note.contains("远端可能残留"))
        assertTrue(note.contains(partName)); assertTrue(note.contains("人工核对"))
        assertFalse("plain network failure must NOT claim a config change", note.contains("配置已变更"))
        assertNull(h.store.stagedBytes(staged.localName))
        assertNull(h.store.leases["p1"])
    }

    /** With one worker, stopping at the first item boundary leaves the remaining photos queued. */
    @Test fun `stop requested after first item leaves remaining queued`() = runTest {
        val h = harness("p1", "p2", "p3")
        var completed = 0
        val queue = SingleWriterUploadQueue(
            store = h.store,
            remoteFactory = { FakeRemoteTarget(bytesOf = { s -> h.store.stagedBytes(s.localName)!! }) },
            renderUploadJpeg = { photoId, _ -> VaultResult.Success(h.bytes.getValue(photoId)) },
            gestures = { true },
            maxConcurrentItems = 1,
            tryStartItem = { _, _ -> completed == 0 },
            onItemBoundary = { _, _ -> completed++ },
            clock = clock,
        )
        val jobId = (queue.createJob(listOf("p1", "p2", "p3"), "t-1", gesture) as VaultResult.Success).value
        val result = queue.runJob(jobId)
        assertTrue(result.toString(), result is VaultResult.Success)
        val items = h.store.itemsOf(jobId)
        assertEquals(ItemState.SUCCEEDED, items.first { it.photoId == "p1" }.state)
        // 剩余项保留原状待上传（QUEUED 项的持有 lease 是创建任务时即有的正常持有，不悬空）；
        // 已完成项 p1 的 lease 已随终态释放。
        listOf("p2", "p3").forEach { photoId ->
            assertEquals(ItemState.QUEUED, items.first { it.photoId == photoId }.state)
            assertNotNull(h.store.leases[photoId])
        }
        assertNull(h.store.leases["p1"])
        assertEquals(1, h.store.receipts.size)
    }

    // ---- 2026-11-05 同目标合单：同 targetId 有未结任务时追加，不新建 job ----

    @Test fun `second createJob on the same target appends to the existing open job`() = runTest {
        val h = harness("p1", "p2", "p3")
        val queue = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val first = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        // p1 已结（SUCCEEDED）；p2 QUEUED 未结 → 任务仍"未完成"，第二次入队必须追加进同一 job。
        val second = (queue.createJob(listOf("p2"), "t-1", gesture) as VaultResult.Success).value
        assertEquals("同目标未完成任务应追加而非新建", first, second)
        assertEquals(listOf("p1", "p2"), h.store.itemsOf(first).map { it.photoId })
        // 追加项沿用既有 job 的冻结快照，且获得自己的 UPLOAD lease。
        assertEquals(h.store.snapshotFrozen(), h.store.itemsOf(first).last().target)
        assertNotNull(h.store.leases["p2"])
        // 不产生第二个 job。
        assertEquals(listOf(first), h.store.jobIds())
    }

    @Test fun `createJob builds a new job once the previous one fully settled`() = runTest {
        val h = harness("p1", "p2")
        val queue = h.queue(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val first = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        h.store.save(h.store.itemsOf(first).single().copy(state = ItemState.SKIPPED))
        // 全部结清 → 不满足合并条件，必须新建 job（既有行为保持）。
        val second = (queue.createJob(listOf("p2"), "t-1", gesture) as VaultResult.Success).value
        assertTrue("结清后应新建任务", first != second)
        assertEquals(2, h.store.jobIds().size)
        assertEquals(listOf("p2"), h.store.itemsOf(second).map { it.photoId })
    }

    private fun InMemoryUploadQueueStore.snapshotFrozen(): TargetSnapshot = jobs.values.first().first
    @Test fun `normal rename ACK with altered terminal bytes cannot receipt or archive`() = runTest {
        val h = harness("p1")
        val fake = FakeRemoteTarget(bytesOf = { h.store.stagedBytes(it.localName)!! })
        val queue = SingleWriterUploadQueue(h.store, {
            object : RemoteTargetPort by fake {
                override fun renameNoReplace(from: String, to: String, expectedPartFileId: String,
                    fingerprint: Fingerprint): RenameResult {
                    val result = fake.renameNoReplace(from, to, expectedPartFileId, fingerprint)
                    if (result == RenameResult.DONE) fake.seedOwned(to, fake.bytesOf(to)!!.copyOf().apply {
                        this[0] = (this[0].toInt() xor 1).toByte()
                    }, expectedPartFileId)
                    return result
                }
            }
        }, { photoId, _ -> VaultResult.Success(h.bytes.getValue(photoId)) }, { true }, clock)
        val job = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(job)
        val item = h.store.itemsOf(job).single()
        assertEquals(ItemState.FAILED, item.state)
        assertEquals(CommitPhase.RENAME_ISSUED, item.phase)
        assertEquals(item.partFileId, fake.identity(item.finalOutputName)?.fileId)
        assertTrue(h.store.receipts.isEmpty())
        assertTrue(h.store.archivedPhotos.isEmpty())
    }

    @Test fun `missing staging after issued rename allows readonly proof or explicit abandonment`() = runTest {
        val h = harness("p1", "p2")
        val queue = guardedQueue(h, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val job = (queue.createJob(listOf("p1", "p2"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(job)
        val items = h.store.itemsOf(job).associateBy { it.photoId }
        h.store.receipts.clear()
        h.store.archivedPhotos.clear()
        for (item in items.values) {
            h.store.deleteStaged(item.staged!!.localName)
            h.store.seedJournal(item.copy(state = ItemState.FAILED, phase = CommitPhase.RENAME_ISSUED))
        }
        queue.resumeAll()
        val p1 = items.getValue("p1")
        val p2 = items.getValue("p2")
        assertTrue(h.store.itemsOf(job).all { it.state == ItemState.RECONCILIATION_REQUIRED })
        h.remote!!.filesRemove(p2.finalOutputName)
        assertEquals(ItemState.COMMITTED_TIME_UNKNOWN, (queue.recheck(p1.id) as VaultResult.Success).value.state)
        assertNull(h.store.receipts.single().uploadedAt)
        assertEquals(ItemState.RECONCILIATION_REQUIRED, (queue.recheck(p2.id) as VaultResult.Success).value.state)
        assertEquals(ItemState.SKIPPED, (queue.abandonReconcile(p2.id, gesture) as VaultResult.Success).value.state)
        assertFalse("unknown outcome preserves the unarchived photo", "p2" in h.store.archivedPhotos)
    }

    @Test fun `render rejection for a drifted revision keeps the preflight-changed classification`() = runTest {
        // 2026-12-01：渲染回调返回 Rejected("…revision changed…") 时落受控短语
        // 「photo revision/lease changed」（PREFLIGHT_CHANGED，不可盲目重试），不再退化为 UNKNOWN。
        val h = harness("p1")
        val queue = SingleWriterUploadQueue(h.store, {
            FakeRemoteTarget(bytesOf = { h.store.stagedBytes(it.localName)!! })
        }, { _, _ -> VaultResult.Rejected("photo missing or revision changed at render") }, { true }, clock)
        val job = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(job)
        val item = h.store.itemsOf(job).single()
        assertEquals(ItemState.FAILED, item.state)
        assertEquals("photo revision/lease changed", item.note)
        assertEquals(UploadFailureCode.PREFLIGHT_CHANGED, classifyUploadFailure(item))
        assertTrue("the failed attempt must not hold the lease", h.store.leases.isEmpty())
    }

    @Test fun `unsend settles a newer lease holder and older failed task for the same photo`() = runTest {
        val h = harness("p1")
        h.store.targets["t-2"] = snapshot.copy(directory = "other")
        val queue = SingleWriterUploadQueue(h.store, {
            FakeRemoteTarget(bytesOf = { h.store.stagedBytes(it.localName)!! })
        }, { _, _ -> VaultResult.Failure("render failed") }, { true }, clock)
        val old = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(old)
        val newer = (queue.createJob(listOf("p1"), "t-2", gesture) as VaultResult.Success).value
        assertTrue(queue.unsend(listOf("p1"), gesture) is VaultResult.Success)
        assertEquals(ItemState.SKIPPED, h.store.itemsOf(old).single().state)
        assertEquals(ItemState.SKIPPED, h.store.itemsOf(newer).single().state)
        assertTrue(h.store.leases.isEmpty())
    }

}
