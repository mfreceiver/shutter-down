// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UploadQueueConcurrencyTest {
    private val gesture = UnlockedUserGesture(0, Instant.EPOCH)
    private val photos = (1..4).map { "p$it" }

    private fun store() = InMemoryUploadQueueStore().apply {
        targets["target"] = TargetSnapshot("server", "share", "dir", 1)
        for ((index, photo) in this@UploadQueueConcurrencyTest.photos.withIndex()) {
            seedPhoto(photo, planned = "2026-01-01 00000$index-1.jpg")
        }
    }

    @Test fun `three transfers overlap and stop drains them while preserving the fourth and excluding other operations`() = runBlocking {
        val store = store()
        val arrived = CountDownLatch(3)
        val release = CountDownLatch(1)
        val entered = ConcurrentLinkedQueue<String>()
        val completed = ConcurrentLinkedQueue<String>()
        val stopping = AtomicBoolean()
        val encoding = AtomicInteger()
        val peakEncodes = AtomicInteger()
        val remote = FakeRemoteTarget(bytesOf = { store.stagedBytes(it.localName)!! })
        lateinit var failedItem: String
        val queue = SingleWriterUploadQueue(
            store = store,
            remoteFactory = {
                object : RemoteTargetPort by remote {
                    override fun createExclusiveAndWrite(
                        partName: String,
                        staged: StagedJpeg,
                        onProgress: (Double) -> Unit,
                    ): RemoteIdentity {
                        entered += staged.localName
                        arrived.countDown()
                        check(release.await(10, SECONDS)) { "test did not release the transfer" }
                        if (partName == ".sd-$failedItem-1.part") throw IllegalStateException("injected transfer failure")
                        return remote.createExclusiveAndWrite(partName, staged)
                    }
                }
            },
            renderUploadJpeg = { photoId, _ ->
                peakEncodes.accumulateAndGet(encoding.incrementAndGet(), ::maxOf)
                try {
                    delay(5)
                    VaultResult.Success(photoId.toByteArray())
                } finally {
                    encoding.decrementAndGet()
                }
            },
            gestures = { true },
            clock = Clock.systemUTC(),
            tryStartItem = { _, _ -> !stopping.get() },
            onItemBoundary = { _, item -> completed += item },
        )
        val jobId = (queue.createJob(photos, "target", gesture) as VaultResult.Success).value
        val initial = store.itemsOf(jobId)
        failedItem = initial.first().id
        val run = async(start = CoroutineStart.UNDISPATCHED) { queue.runJob(jobId) }
        try {
            assertTrue("three simultaneous writes never arrived", withContext(Dispatchers.IO) { arrived.await(10, SECONDS) })
            assertEquals(initial.take(3).map { store.load(it.id).staged!!.localName }.toSet(), entered.toSet())
            assertEquals(initial.take(3).map { it.id }.toSet(), queue.transferProgress.first().keys)
            assertEquals(ItemState.QUEUED, store.load(initial.last().id).state)
            assertEquals(1, peakEncodes.get())

            val retry = async(start = CoroutineStart.UNDISPATCHED) { queue.retry(listOf("missing")) }
            val decide = async(start = CoroutineStart.UNDISPATCHED) { queue.decide("missing", ConflictDecision.Skip, gesture) }
            val unsend = async(start = CoroutineStart.UNDISPATCHED) { queue.unsend(listOf("missing"), gesture) }
            for (blocked in listOf(retry, decide, unsend)) assertFalse(blocked.isCompleted)

            stopping.set(true)
            release.countDown()
            assertTrue(run.await() is VaultResult.Success)
            retry.await()
            decide.await()
            unsend.await()
            assertEquals(listOf(ItemState.FAILED, ItemState.SUCCEEDED, ItemState.SUCCEEDED, ItemState.QUEUED), store.itemsOf(jobId).map { it.state })
            assertEquals(3, entered.size)
            assertEquals(initial.take(3).map { it.id }.toSet(), completed.toSet())
            assertEquals(3, completed.size)
            assertTrue(queue.transferProgress.first().isEmpty())
            assertEquals(initial.map { it.plannedName }, store.itemsOf(jobId).map { it.finalOutputName })

            stopping.set(false)
            assertTrue(queue.runJob(jobId) is VaultResult.Success)
            assertEquals(ItemState.SUCCEEDED, store.load(initial.last().id).state)
            assertEquals(4, entered.toSet().size)
        } finally {
            release.countDown()
        }
    }

    @Test fun `ordered jobs share the run gate and retry inside it`() = runBlocking {
        val store = store()
        store.targets["second"] = store.targets.getValue("target").copy(directory = "second")
        val entered = List(2) { CountDownLatch(1) }
        val release = List(2) { CountDownLatch(1) }
        val calls = AtomicInteger()
        val failRender = AtomicBoolean(true)
        val started = ConcurrentLinkedQueue<String>()
        val remote = FakeRemoteTarget(bytesOf = { store.stagedBytes(it.localName)!! })
        val queue = SingleWriterUploadQueue(
            store = store,
            remoteFactory = {
                object : RemoteTargetPort by remote {
                    override fun createExclusiveAndWrite(
                        partName: String,
                        staged: StagedJpeg,
                        onProgress: (Double) -> Unit,
                    ): RemoteIdentity {
                        val call = calls.getAndIncrement()
                        entered[call].countDown()
                        check(release[call].await(10, SECONDS))
                        return remote.createExclusiveAndWrite(partName, staged)
                    }
                }
            },
            renderUploadJpeg = { photo, _ ->
                if (photo == "p2" && failRender.get()) VaultResult.Failure("injected render failure")
                else VaultResult.Success(photo.toByteArray())
            },
            gestures = { true },
            clock = Clock.systemUTC(),
            tryStartJob = { started += it; true },
        )
        val first = (queue.createJob(listOf("p1"), "target", gesture) as VaultResult.Success).value
        val second = (queue.createJob(listOf("p2"), "second", gesture) as VaultResult.Success).value
        queue.runJob(second)
        val failed = store.itemsOf(second).single()
        assertEquals(ItemState.FAILED, failed.state)
        started.clear()
        failRender.set(false)

        val run = async(start = CoroutineStart.UNDISPATCHED) { queue.runJobs(listOf(first, second), retryFailures = true) }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered[0].await(10, SECONDS) })
            assertEquals(listOf(first), started.toList())
            val unsend = async(start = CoroutineStart.UNDISPATCHED) { queue.unsend(listOf("p2"), gesture) }
            assertFalse(unsend.isCompleted)
            release[0].countDown()
            assertTrue(withContext(Dispatchers.IO) { entered[1].await(10, SECONDS) })
            assertEquals(listOf(first, second), started.toList())
            assertFalse(unsend.isCompleted)
            release[1].countDown()

            val reports = run.await()
            unsend.await()
            assertTrue(reports.all { it.result is VaultResult.Success })
            assertEquals(setOf(failed.id), reports[1].retriedIds)
            assertEquals(ItemState.SUCCEEDED, reports[1].retryStates[failed.id])
            assertEquals(2, store.receipts.size)
        } finally {
            release.forEach { it.countDown() }
        }
    }

    @Test fun `duplicate IDs in the job snapshot fail before any item is claimed`() = runBlocking {
        val store = store()
        val duplicateStore = object : UploadQueueStore by store {
            override fun itemsOf(jobId: String) = store.itemsOf(jobId).let { it + it }
        }
        val queue = SingleWriterUploadQueue(
            store = duplicateStore,
            remoteFactory = { error("duplicate snapshot must not reach the remote") },
            renderUploadJpeg = { _, _ -> error("duplicate snapshot must not reach the renderer") },
            gestures = { true },
            clock = Clock.systemUTC(),
            maxConcurrentItems = 1,
            tryStartItem = { _, _ -> error("duplicate snapshot must not claim an item") },
        )
        val jobId = (queue.createJob(photos, "target", gesture) as VaultResult.Success).value
        val error = runCatching { queue.runJob(jobId) }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertTrue(error?.message.orEmpty().contains("duplicate upload item"))
        assertTrue(store.itemsOf(jobId).all { it.state == ItemState.QUEUED })
    }
}
