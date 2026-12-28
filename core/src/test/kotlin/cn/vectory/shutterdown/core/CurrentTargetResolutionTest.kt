// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * 2026-11-05：上传时以当前保存的目标（Target）为准，而不是建任务时冻结的路径。
 * 引擎（SingleWriterUploadQueue.remoteFor）在构建远端前向 store 询问 currentTargetSnapshot(jobId)：
 * - 路径编辑（不推进 configVersion）→ 旧任务上传走**新** share/directory；
 * - Target 已删除 → 回退冻结快照（不静默）；
 * - 服务器连接配置漂移（configVersion 前进）→ guardEndpointFrozen 仍拒绝（防密码漂移语义不变）。
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CurrentTargetResolutionTest {

    private val frozen = TargetSnapshot("srv-1", "photos", "shutter", 1)
    private val gesture = UnlockedUserGesture(0, Instant.EPOCH)
    private val clock = Clock.fixed(Instant.parse("2026-11-01T00:00:00Z"), ZoneOffset.UTC)

    private fun storeWith(photoId: String): InMemoryUploadQueueStore = InMemoryUploadQueueStore().apply {
        targets["t-1"] = frozen
        seedPhoto(photoId, planned = "2026-01-01 000000-1.jpg")
    }

    private fun queue(
        store: InMemoryUploadQueueStore,
        seen: MutableList<TargetSnapshot>,
        scope: CoroutineScope,
    ) = SingleWriterUploadQueue(
        store = store,
        remoteFactory = { snapshot ->
            seen.add(snapshot)
            FakeRemoteTarget(bytesOf = { s -> store.stagedBytes(s.localName)!! })
        },
        renderUploadJpeg = { photoId, _ -> VaultResult.Success("jpeg-$photoId".toByteArray()) },
        gestures = { true }, clock = clock,
    )

    @Test fun `path edit after enqueue uploads to the CURRENT directory`() = runTest {
        val store = storeWith("p1")
        val seen = mutableListOf<TargetSnapshot>()
        val queue = queue(store, seen, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        // 用户改目标路径（saveTarget 路径编辑不推进 configVersion —— 已接受的行为）
        store.targets["t-1"] = frozen.copy(share = "media", directory = "2026/moved")
        queue.runJob(jobId)
        assertEquals(ItemState.SUCCEEDED, store.itemsOf(jobId).single().state)
        assertEquals(1, seen.size)
        assertEquals("media", seen.single().share)
        assertEquals("2026/moved", seen.single().directory)
    }

    @Test fun `deleted target falls back to the frozen path`() = runTest {
        val store = storeWith("p1")
        val seen = mutableListOf<TargetSnapshot>()
        val queue = queue(store, seen, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        store.targets.remove("t-1") // Target 已删除
        queue.runJob(jobId)
        assertEquals(ItemState.SUCCEEDED, store.itemsOf(jobId).single().state)
        assertEquals(listOf(frozen), seen) // 沿用任务创建时冻结的 share/directory
    }

    @Test fun `server config drift still fails the item before any remote call`() = runTest {
        val store = storeWith("p1")
        val seen = mutableListOf<TargetSnapshot>()
        val queue = queue(store, seen, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()))
        val jobId = (queue.createJob(listOf("p1"), "t-1", gesture) as VaultResult.Success).value
        store.configVersion = 2L // 服务器连接配置变更：防凭据漂移门禁语义保留
        queue.runJob(jobId)
        val item = store.itemsOf(jobId).single()
        assertEquals(ItemState.FAILED, item.state)
        assertEquals("服务器配置已变更，请重新发起上传", item.note)
        assertTrue(seen.isEmpty()) // 漂移项绝不动远端、不建 adapter
    }
}
