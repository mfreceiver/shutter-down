// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.storage

import cn.vectory.shutterdown.core.FakeRemoteTarget
import cn.vectory.shutterdown.core.SingleWriterUploadQueue
import cn.vectory.shutterdown.core.ImportRequest
import cn.vectory.shutterdown.core.ImportedInspection
import cn.vectory.shutterdown.core.ItemState
import cn.vectory.shutterdown.core.PrivateAssetInspector
import cn.vectory.shutterdown.core.RawCaptureTags
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.SourceEvidence
import cn.vectory.shutterdown.core.Target
import cn.vectory.shutterdown.core.TargetSnapshot
import cn.vectory.shutterdown.core.UnlockedUserGesture
import cn.vectory.shutterdown.core.VaultResult
import cn.vectory.shutterdown.core.Digests
import androidx.room.Room
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * 2026-11-05（上传以当前保存的目标为准）：Room store 的 currentTargetSnapshot(jobId) seam
 * 按 job 冻结 targetId 解析当前 Target/Server 行——路径编辑后旧任务拿到新路径；Target 删除（行级）
 * 后返回 null（引擎回退冻结快照）。同 [VaultUploadIntegrationTest] 的 Robolectric 理由：
 * withTransaction 需要 legacy open path。
 */
@RunWith(RobolectricTestRunner::class)
class CurrentTargetSnapshotRoomTest {

    @get:Rule val tmp = TemporaryFolder()

    private val jpeg = ByteArray(64) { ('a' + it % 26).code.toByte() }
    private val fingerprint = Digests.fingerprint(jpeg)
    private val inspector = PrivateAssetInspector {
        ImportedInspection("image/jpeg", 64, 48, 1, RawCaptureTags("2026:01:01 10:00:00", null, null))
    }
    private val gesture = UnlockedUserGesture(0, Instant.EPOCH)
    private val clock = Clock.fixed(Instant.parse("2026-11-01T00:00:00Z"), ZoneOffset.UTC)

    private fun openRepo(): Pair<VaultDatabase, VaultRepository> {
        PrivateVaultFiles.directorySyncer = { }
        val db = Room.inMemoryDatabaseBuilder(
            org.robolectric.RuntimeEnvironment.getApplication(), VaultDatabase::class.java,
        )
            .addMigrations(*VaultDatabase.ALL_MIGRATIONS.toTypedArray())
            .addCallback(VaultDatabase.constraints)
            .allowMainThreadQueries()
            .build()
        return db to VaultRepository(db, PrivateVaultFiles(tmp.newFolder()))
    }

    private suspend fun seed(repo: VaultRepository): String {
        assertTrue(repo.saveServer(Server("srv-1", "NAS", "nas.local", username = "u")) is VaultResult.Success)
        assertTrue(repo.saveTarget(Target("t-1", "srv-1", "photos", "shutter", "NAS photos")) is VaultResult.Success)
        val photo = (repo.importCopy(
            ImportRequest(
                sourceIdentity = "content://media/p1", originalName = "IMG_p1.jpg", declaredMime = "image/jpeg",
                openStream = { jpeg.inputStream() },
                evidence = SourceEvidence.MEDIASTORE_ORIGINAL_VERIFIED, expectedSource = fingerprint,
            ),
            inspector,
        ) as VaultResult.Success).value
        return photo.id
    }

    @Test fun `path edit resolves to the CURRENT target row`() = runTest {
        val (db, repo) = openRepo(); val photoId = seed(repo)
        val seen = mutableListOf<TargetSnapshot>()
        val queue = SingleWriterUploadQueue(
            store = repo.uploadStore,
            remoteFactory = { snapshot ->
                seen.add(snapshot)
                FakeRemoteTarget(bytesOf = { s -> repo.uploadStore.stagedBytes(s.localName)!! })
            },
            renderUploadJpeg = { _, _ -> VaultResult.Success(jpeg) },
            gestures = { true }, clock = clock,
        )
        val jobId = (queue.createJob(listOf(photoId), "t-1", gesture) as VaultResult.Success).value
        // 用户修正目标路径（configVersion 不推进 —— 已接受的行为）
        assertTrue(repo.saveTarget(Target("t-1", "srv-1", "photos", "2026/moved", "NAS photos")) is VaultResult.Success)
        queue.runJob(jobId)
        // 成功项的 job/item 行随即清理（成功即清理语义），以工厂实际收到的快照为准
        assertEquals(1, seen.size)
        assertEquals("2026/moved", seen.single().directory)
        assertEquals("photos", seen.single().share)
        assertEquals("nas.local", seen.single().endpoint?.host)
        db.close()
    }

    @Test fun `deleted target row returns null for the frozen job`() = runTest {
        val (db, repo) = openRepo(); val photoId = seed(repo)
        // 渲染失败让 item 落 FAILED（phase NONE，不持 config 引用）→ target 可删
        val queue = SingleWriterUploadQueue(
            store = repo.uploadStore,
            remoteFactory = { FakeRemoteTarget(bytesOf = { s -> repo.uploadStore.stagedBytes(s.localName)!! }) },
            renderUploadJpeg = { _, _ -> VaultResult.Failure("RENDER_MISSING") },
            gestures = { true }, clock = clock,
        )
        val jobId = (queue.createJob(listOf(photoId), "t-1", gesture) as VaultResult.Success).value
        queue.runJob(jobId)
        assertEquals(ItemState.FAILED, repo.uploadStore.itemsOf(jobId).single().state)
        assertTrue("deleteTarget", repo.deleteTarget("t-1") is VaultResult.Success)
        assertNull(repo.uploadStore.currentTargetSnapshot(jobId))
        db.close()
    }
}
