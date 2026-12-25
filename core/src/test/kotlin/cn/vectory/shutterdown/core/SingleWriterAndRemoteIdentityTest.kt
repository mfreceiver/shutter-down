// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 2026-11-05：
 *  1. [RemoteIdentity] 身份比较只含 fileId+version（sizeBytes/lastWriteEpochMs 是展示字段）——
 *     升级前入库的冲突行（老 Room 行读回 size=null）与新适配器刚读出的带 size 身份必须相等，
 *     否则首次"替换"必弹假"快照已变化"告警（UploadCommit.kt decide 的 stale 快照分支）。
 *  2. 单写者（docs/ARCHITECTURE.md「本地单写者」）：单个队列引擎（进程级唯一实例）在并发
 *     resumeAll + runJob 下，同一 item 恰好被推进一次——pump 互斥锁串行化两条入口，
 *     远端 createExclusiveAndWrite 恰一次、回执恰一条、终态 SUCCEEDED。
 */
class SingleWriterAndRemoteIdentityTest {

    private val snapshot = TargetSnapshot("srv-1", "photos", "shutter", 1)
    private val gesture = UnlockedUserGesture(0, Instant.EPOCH)
    private val clock = Clock.fixed(Instant.parse("2026-11-01T00:00:00Z"), ZoneOffset.UTC)

    // ------------------------------------------------------------ RemoteIdentity equality

    @Test fun `identity equality is fileId and version only - display fields do not participate`() {
        val base = RemoteIdentity(fileId = "smb:vsn=1:idx=2", version = "size=10;lwt=20")
        val withDisplay = base.copy(sizeBytes = 10L, lastWriteEpochMs = 20L)
        val otherDisplay = base.copy(sizeBytes = 999L, lastWriteEpochMs = 888L)
        assertEquals("persisted null-size row must equal freshly-read identity", base, withDisplay)
        assertEquals(base.hashCode(), withDisplay.hashCode())
        assertEquals("display-field drift must not change identity", base, otherDisplay)
        assertNotEquals("different fileId is a different object", base.copy(fileId = "smb:vsn=1:idx=3"), base)
        assertNotEquals("different version is a different object", base.copy(version = "size=11;lwt=20"), base)
    }

    @Test fun `replace decision survives null-size legacy conflict row without stale-snapshot banner`() = runTest {
        // 升级前持久化的冲突行：conflictSeen.sizeBytes == null（老 Room 行没有 size/lwt 列）。
        // 用户确认"替换"后，committer 会重新读取远端当前身份（新适配器带 size/lwt）并与
        // conflictSeen 比较——身份相等（仅 fileId+version）才允许进入替换，否则误报快照已变化。
        val store = InMemoryUploadQueueStore()
        store.targets["t-1"] = snapshot
        store.targetLabels["srv-1"] = "Fake NAS"
        store.seedPhoto("p1", planned = "2026-01-01 000000-1.jpg")
        val bytes = "jpeg-p1".toByteArray()
        var remote: FakeRemoteTarget? = null
        val queue = SingleWriterUploadQueue(
            store = store,
            remoteFactory = {
                FakeRemoteTarget(
                    capabilities = REQUIRED_CAPABILITIES + RemoteCapability.GUARDED_REPLACE,
                    bytesOf = { s -> store.stagedBytes(s.localName)!! },
                ).also {
                    it.seed("2026-01-01 000000-1.jpg", "someone-else".toByteArray())
                    remote = it
                }
            },
            renderUploadJpeg = { _, _ -> VaultResult.Success(bytes) },
            gestures = { true }, clock = clock,
        )
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId)
        val item = store.itemsOf(jobId).single()
        assertEquals(ItemState.CONFLICT_WAITING, item.state)
        // 模拟升级前入库的行：conflictSeen 读回时 size 字段缺失（null），而远端此刻的真实身份带 size。
        val legacySeen = item.conflictSeen!!.copy(sizeBytes = null, lastWriteEpochMs = null)
        val freshWithSize = item.conflictSeen!!.copy(sizeBytes = 5L, lastWriteEpochMs = 123L)
        assertEquals("legacy null-size row must equal the fresh sized identity", legacySeen, freshWithSize)
        // 用户确认的快照是 legacySeen；替换必须成功而非再次弹冲突（旧 equals 会 != → toConflict）。
        val decided = queue.decide(item.id, ConflictDecision.Replace(legacySeen), gesture)
        assertTrue("decide must succeed, got $decided", decided is VaultResult.Success)
        assertEquals(ItemState.SUCCEEDED, (decided as VaultResult.Success).value.state)
        assertTrue(remote!!.contains("2026-01-01 000000-1.jpg"))
        assertEquals(1, store.receipts.size)
    }

    // ------------------------------------------------------------ single-writer concurrency

    /** 计数远端：统计 createExclusiveAndWrite 调用次数——双推进的最直接证据就是创建超过一次。 */
    private class CountingRemoteTarget(
        private val delegate: FakeRemoteTarget,
        private val creates: AtomicInteger,
    ) : RemoteTargetPort by delegate {
        override val capabilities: Set<RemoteCapability> get() = delegate.capabilities
        override fun createExclusiveAndWrite(
            partName: String,
            staged: StagedJpeg,
            onProgress: (Double) -> Unit,
        ): RemoteIdentity =
            delegate.createExclusiveAndWrite(partName, staged).also { creates.incrementAndGet() }
    }

    @Test fun `concurrent resumeAll and runJob on the single engine advance the item exactly once`() {
        val store = InMemoryUploadQueueStore()
        store.targets["t-1"] = snapshot
        store.targetLabels["srv-1"] = "Fake NAS"
        store.seedPhoto("p1", planned = "2026-01-01 000000-1.jpg")
        val bytes = "jpeg-p1".toByteArray()
        val creates = AtomicInteger()
        val cold = SingleWriterUploadQueue(
            store = store,
            remoteFactory = { FakeRemoteTarget(bytesOf = { s -> store.stagedBytes(s.localName)!! }) },
            renderUploadJpeg = { _, _ -> VaultResult.Success(bytes) },
            gestures = { true }, clock = clock,
        )
        // 冷排队：createJob 返回时 item 停在 QUEUED 并持有 lease（死亡进程的持久化形态）。
        runBlocking {
            val jobId = (cold.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
            val item = store.itemsOf(jobId).single()
            val stageBytes = "jpeg-p1".toByteArray()
            val staged = StagedJpeg("staged-p1", Digests.fingerprint(stageBytes), Digests.crc32Hex(stageBytes))
            store.stagedFiles[staged.localName] = stageBytes
            // 造出 resumeAll 与 runJob 都会推进的形态：TRANSFERRING（恢复 sweep 与
            // 手动 runJob 同时指向同一 item）。
            store.save(item.copy(state = ItemState.TRANSFERRING, staged = staged, attemptTarget = snapshot, attempt = 1))

            val queue = SingleWriterUploadQueue(
                store = store,
                remoteFactory = { CountingRemoteTarget(FakeRemoteTarget(bytesOf = { s -> store.stagedBytes(s.localName)!! }), creates) },
                renderUploadJpeg = { _, _ -> VaultResult.Success(bytes) },
                gestures = { true }, clock = clock,
            )
            val pool: ExecutorService = Executors.newFixedThreadPool(2)
            try {
                val results = listOf(
                    async(Dispatchers.IO) { queue.resumeAll() },
                    async(Dispatchers.IO) { queue.runJob(jobId) },
                ).awaitAll()
                assertTrue(results.all { it is VaultResult.Success || it is VaultResult.Rejected })
                assertEquals("remote part must be created exactly once across both entry points", 1, creates.get())
                assertEquals(ItemState.SUCCEEDED, store.itemsOf(jobId).single().state)
                assertEquals("exactly one receipt", 1, store.receipts.size)
                assertEquals("no lease survives settlement", 0, store.leases.size)
            } finally {
                pool.shutdown()
            }
        }
    }

    @Test fun `a newer execution fences the old worker even if its remote create already started`() = runBlocking {
        val store = InMemoryUploadQueueStore().apply {
            targets["t-1"] = snapshot
            seedPhoto("p1", planned = "2026-01-01 000000-1.jpg")
        }
        val bytes = "jpeg-p1".toByteArray()
        val remote = FakeRemoteTarget(bytesOf = { store.stagedBytes(it.localName)!! })
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        fun engine(port: RemoteTargetPort) = SingleWriterUploadQueue(
            store = store,
            remoteFactory = { port },
            renderUploadJpeg = { _, _ -> VaultResult.Success(bytes) },
            gestures = { true }, clock = clock,
        )
        val old = engine(object : RemoteTargetPort by remote {
            override fun createExclusiveAndWrite(
                partName: String,
                staged: StagedJpeg,
                onProgress: (Double) -> Unit,
            ): RemoteIdentity {
                entered.countDown()
                check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                return remote.createExclusiveAndWrite(partName, staged)
            }
        })
        val jobId = (old.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        val oldRun = async(Dispatchers.IO) { old.runJob(jobId) }
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val first = store.itemsOf(jobId).single()
            assertTrue(engine(remote).runJob(jobId) is VaultResult.Success)
            val committed = store.itemsOf(jobId).single()
            assertTrue(committed.leaseEpoch > first.leaseEpoch)
            assertEquals(2, committed.attempt)
            release.countDown()
            oldRun.await()
            assertEquals(committed, store.itemsOf(jobId).single())
            assertEquals(1, store.receipts.size)
            assertEquals(listOf(first.partName), remote.orphanPartNames())
        } finally {
            release.countDown()
        }
    }
}
