// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import java.time.Clock
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UploadByteProgressTest {
    @Test fun recoveredWritesShowVerificationWhileReadBackIsBlocked() = runBlocking {
        for (phase in listOf(CommitPhase.PART_VERIFIED, CommitPhase.RENAME_ISSUED)) {
            val destination = TargetSnapshot("server", "share", "path", 1)
            val store = InMemoryUploadQueueStore().apply {
                targets["target"] = destination
                seedPhoto("photo", planned = "2026-01-01 000000-1.jpg")
            }
            val inner = FakeRemoteTarget(bytesOf = { store.stagedBytes(it.localName)!! })
            val proofStarted = CompletableDeferred<UploadItem>()
            val allowProof = CountDownLatch(1)
            val writes = AtomicInteger()
            lateinit var itemId: String
            val remote = object : RemoteTargetPort by inner {
                override fun createExclusiveAndWrite(
                    partName: String,
                    staged: StagedJpeg,
                    onProgress: (Double) -> Unit,
                ): RemoteIdentity {
                    writes.incrementAndGet()
                    return inner.createExclusiveAndWrite(partName, staged)
                }

                override fun proveIdentityAndFingerprint(name: String, fileId: String, fingerprint: Fingerprint): Boolean {
                    if (inner.contains(name) && proofStarted.complete(store.load(itemId))) {
                        check(allowProof.await(10, SECONDS))
                    }
                    return inner.proveIdentityAndFingerprint(name, fileId, fingerprint)
                }
            }
            val queue = SingleWriterUploadQueue(
                store, { remote }, { _, _ -> error("already staged") }, { true }, Clock.systemUTC(),
            )
            val gesture = UnlockedUserGesture(0, Instant.EPOCH)
            val jobId = (queue.createJob(listOf("photo"), "target", gesture) as VaultResult.Success).value
            val item = store.itemsOf(jobId).single().copy(attempt = 1)
            itemId = item.id
            val bytes = byteArrayOf(1, 2, 3)
            val staged = StagedJpeg("staged-exif.jpg", Digests.fingerprint(bytes), Digests.crc32Hex(bytes))
            store.writeStaged(staged.localName, bytes)
            val remoteName = if (phase == CommitPhase.PART_VERIFIED) item.partName else item.finalOutputName
            val existing = inner.createExclusiveAndWrite(remoteName, staged)
            store.seedJournal(item.copy(
                state = ItemState.TRANSFERRING, phase = phase, staged = staged,
                attemptTarget = destination, partFileId = existing.fileId,
            ))
            val persisted = store.load(itemId)

            val run = async(Dispatchers.IO) { queue.resumeAll() }
            try {
                val duringProof = withTimeout(5_000) { proofStarted.await() }
                assertEquals(persisted.copy(leaseEpoch = persisted.leaseEpoch + 1), duringProof)
                assertEquals(TransferProgress(itemId, verifying = true), queue.transferProgress.first()[itemId])
                assertEquals(duringProof, store.load(itemId))
                assertEquals(0, writes.get())
            } finally {
                allowProof.countDown()
            }
            assertTrue(run.await() is VaultResult.Success)
            assertEquals(0, writes.get())
            assertEquals(CommitPhase.COMMITTED, store.load(itemId).phase)
            val expected = if (phase == CommitPhase.PART_VERIFIED) ItemState.SUCCEEDED else ItemState.COMMITTED_TIME_UNKNOWN
            assertEquals(expected, store.load(itemId).state)
            if (phase == CommitPhase.RENAME_ISSUED) assertNull(store.receipts.single().uploadedAt)
            assertTrue(queue.transferProgress.first().isEmpty())
        }
    }

    @Test fun writeFractionsIncreaseMonotonicallyWithoutTouchingTheJournal() = runTest {
        val store = InMemoryUploadQueueStore().apply {
            targets["target"] = TargetSnapshot("server", "share", "path", 1)
            seedPhoto("photo", planned = "2026-01-01 000000-1.jpg")
        }
        val inner = FakeRemoteTarget(bytesOf = { store.stagedBytes(it.localName)!! })
        lateinit var queue: SingleWriterUploadQueue
        lateinit var itemId: String
        val samples = mutableListOf<Double>()
        val remote = object : RemoteTargetPort by inner {
            override fun createExclusiveAndWrite(
                partName: String,
                staged: StagedJpeg,
                onProgress: (Double) -> Unit,
            ): RemoteIdentity {
                val journal = store.load(itemId)
                for (bytesFraction in listOf(0.0, 0.25, 0.26, 0.10, 0.75, 0.99, 1.0)) {
                    onProgress(bytesFraction)
                    samples += runBlocking { queue.transferProgress.first().getValue(itemId).fraction!! }
                    assertEquals(journal, store.load(itemId))
                }
                return inner.createExclusiveAndWrite(partName, staged)
            }
        }
        queue = SingleWriterUploadQueue(
            store = store,
            remoteFactory = { remote },
            renderUploadJpeg = { _, _ -> VaultResult.Success(byteArrayOf(1, 2, 3)) },
            gestures = { true },
            clock = Clock.systemUTC(),
        )
        val gesture = UnlockedUserGesture(0, Instant.EPOCH)
        val jobId = (queue.createJob(listOf("photo"), "target", gesture) as VaultResult.Success).value
        itemId = store.itemsOf(jobId).single().id
        assertTrue(queue.runJob(jobId) is VaultResult.Success)
        assertEquals(ItemState.SUCCEEDED, store.load(itemId).state)
        assertEquals(7, samples.size)
        assertEquals(0.05, samples.first(), 0.0)
        assertEquals(0.4, samples.last(), 0.0)
        assertTrue(samples.zipWithNext().all { (before, after) -> after >= before })
        assertTrue(samples.subList(1, samples.lastIndex).all { it > 0.05 && it < 0.4 })
        assertEquals(samples[1], samples[2], 0.0)
        assertEquals(samples[2], samples[3], 0.0)
        assertTrue(queue.transferProgress.first().isEmpty())
    }
}
