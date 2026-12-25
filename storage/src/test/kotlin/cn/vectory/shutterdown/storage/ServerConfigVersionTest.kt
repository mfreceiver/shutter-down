// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.storage

import androidx.room.Room
import cn.vectory.shutterdown.core.RetestRules
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.Target
import cn.vectory.shutterdown.core.TargetSnapshot
import cn.vectory.shutterdown.core.VaultResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.fail
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * 2026-11-02 回归：保存服务器不能再无条件递增 `configVersion`。
 *
 * 根因：旧 `saveServer` 每次保存都 `configVersion + 1`，而编辑页"连接测试"通过时记录的是保存前的
 * 版本号；一保存就把刚通过的测试作废，列表永远显示"⚠ 需要重测连接"。现在只在连接相关参数
 * （host/port/username/domain，或新录入的密码）真的变化时递增，昵称类保存保持版本与测试戳。
 */
@RunWith(RobolectricTestRunner::class)
class ServerConfigVersionTest {

    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: VaultDatabase
    private lateinit var repo: VaultRepository
    private var previousSyncer: ((java.io.File) -> Unit)? = null

    @Before
    fun open() {
        previousSyncer = PrivateVaultFiles.directorySyncer
        PrivateVaultFiles.directorySyncer = { }
        val filesDir = tmp.newFolder()
        db = Room.inMemoryDatabaseBuilder(
            org.robolectric.RuntimeEnvironment.getApplication(), VaultDatabase::class.java,
        )
            .addMigrations(*VaultDatabase.ALL_MIGRATIONS.toTypedArray())
            .addCallback(VaultDatabase.constraints)
            .allowMainThreadQueries()
            .build()
        repo = VaultRepository(db, PrivateVaultFiles(filesDir))
    }

    @After
    fun close() {
        if (::repo.isInitialized) repo.close()
        previousSyncer?.let { PrivateVaultFiles.directorySyncer = it }
    }

    private suspend fun saved(server: Server): Server =
        (repo.saveServer(server) as VaultResult.Success).value

    private suspend fun current(id: String = "srv-1"): Server =
        repo.servers.first().single { it.id == id }

    @Test
    fun `saving an unchanged connection keeps the passing test`() = runTest {
        val created = saved(Server("srv-1", "NAS", "nas.local", username = "u"))
        assertEquals(1L, created.configVersion)
        assertNull("new server has never been tested", created.connTestedVersion)

        repo.markServerTested("srv-1")
        assertEquals(1L, current().connTestedVersion)

        // Re-save exactly the saved config (nickname-only edit): no bump, stamp survives.
        saved(Server("srv-1", "客厅 NAS", "nas.local", username = "u"))
        val afterNickname = current()
        assertEquals(1L, afterNickname.configVersion)
        assertEquals(1L, afterNickname.connTestedVersion)
        assertTrue(!RetestRules.needsRetest(afterNickname.configVersion, afterNickname.connTestedVersion))

        // Full edit-page save of the same form (host/username identical, no new password) also keeps it.
        saved(Server("srv-1", "客厅 NAS", "nas.local", username = "u"))
        assertEquals(1L, current().configVersion)
        assertEquals(1L, current().connTestedVersion)
    }

    @Test
    fun `connection edits bump the version and require a retest`() = runTest {
        saved(Server("srv-1", "NAS", "nas.local", username = "u"))
        repo.markServerTested("srv-1")

        saved(Server("srv-1", "NAS", "nas-2.local", username = "u"))
        val moved = current()
        assertEquals(2L, moved.configVersion)
        assertTrue(RetestRules.needsRetest(moved.configVersion, moved.connTestedVersion))

        saved(Server("srv-1", "NAS", "nas-2.local", username = "other"))
        assertEquals(3L, current().configVersion)
        saved(Server("srv-1", "NAS", "nas-2.local", 446, "other"))
        assertEquals(4L, current().configVersion)
    }

    @Test
    fun `saving a base path changes task display without drifting the frozen connection`() = runTest {
        val created = saved(Server("srv-1", "NAS", "nas.local", username = "u"))
        repo.markServerTested(created.id)
        val snapshot = TargetSnapshot(created.id, "MFs", "Photo/Body", created.configVersion)
        assertEquals("MFs / Photo/Body", repo.uploadStore.targetDisplayPath(snapshot))

        val updated = saved(created.copy(baseShare = "MFs", basePath = "./Photo"))
        assertEquals("MFs", updated.baseShare)
        assertEquals("Photo", updated.basePath)
        assertEquals(updated, current())
        assertEquals(1L, updated.configVersion)
        assertEquals(1L, updated.connTestedVersion)
        assertFalse(repo.uploadStore.targetChangedSince(snapshot))
        assertEquals("Body", repo.uploadStore.targetDisplayPath(snapshot))
        assertEquals("/", repo.uploadStore.targetDisplayPath(snapshot.copy(directory = "Photo")))

        assertTrue(repo.saveServer(created.copy(basePath = "Photo")) is VaultResult.Rejected)
        assertEquals(updated, current())
        val cleared = saved(updated.copy(baseShare = null, basePath = ""))
        assertNull(cleared.baseShare)
        assertNull(cleared.basePath)
        assertEquals(1L, cleared.configVersion)
        assertEquals(1L, cleared.connTestedVersion)
        assertEquals("MFs / Photo/Body", repo.uploadStore.targetDisplayPath(snapshot))
    }

    @Test
    fun `sync moves eligible targets while protecting active and unresolved uploads`() = runTest {
        val server = saved(Server("srv-1", "NAS", "nas.local", username = "u", baseShare = "New", basePath = "Albums"))
        val second = saved(Server("srv-2", "Other", "other.local", username = "u"))
        val dao = db.dao()
        suspend fun target(id: String, path: String = "Photo/$id", share: String = "MFs", serverId: String = server.id) {
            assertTrue(repo.saveTarget(Target(id, serverId, share, path, id)) is VaultResult.Success)
        }
        fun job(id: String, state: String, phase: String = "NONE", legacy: Boolean = false) {
            val photoId = "photo-$id"
            dao.insertPhoto(PhotoRow(
                id = photoId, originalAssetId = "asset-$id", originalName = "$id.jpg", sourceIdentity = photoId, importedAt = 0L,
            ))
            // A modern job's immutable ID remains the protection key even if its frozen path predates an edit.
            val snapshot = if (legacy) "${server.id}|MFs|Photo/$id|1" else "${server.id}|Before|Old/$id|1"
            dao.insertJob(JobRow("job-$id", snapshot, 0L, targetId = if (legacy) null else id))
            dao.insertUpload(UploadRow(
                id = "item-$id", jobId = "job-$id", photoId = photoId, revision = 0L, plannedName = "photo.jpg",
                finalName = "photo.jpg", state = state, phase = phase, epoch = 1L,
                stagedName = "stage-$id.jpg", sha256 = "a".repeat(64), length = 1L, crc32 = "01234567",
            ))
        }
        target("body", "Photo/Person/健身房")
        target("base", "Photo")
        target("out", "Photo2026/Body")
        target("case", "photo/Body")
        target("share", "Photo/Body", share = "Other")
        target("server", "Photo/Body", serverId = second.id)
        for ((id, state, phase) in listOf(
            Triple("rename", "FAILED", "RENAME_ISSUED"),
            Triple("transfer", "TRANSFERRING", "NONE"),
            Triple("conflict", "CONFLICT_WAITING", "NONE"),
            Triple("reconcile", "RECONCILIATION_REQUIRED", "NONE"),
            Triple("part", "FAILED", "PART_VERIFIED"),
            Triple("legacy", "SKIPPED", "RENAME_ISSUED"),
            Triple("queued", "QUEUED", "NONE"),
            Triple("finished", "SUCCEEDED", "COMMITTED"),
        )) {
            target(id)
            job(id, state, phase, legacy = id == "legacy")
        }
        val oldJobs = dao.jobRows().associateBy { it.id }
        val oldTargets = dao.targetsOfServer(server.id).associateBy { it.id }

        val result = repo.syncTargetsToBasePath(server.id, "MFs", "Photo", "New", "Albums")
        assertEquals(listOf("base", "body", "finished", "queued"), result.updated)
        val protected = setOf("rename", "transfer", "conflict", "reconcile", "part", "legacy")
        assertEquals(protected, result.skipped.map { it.targetId }.toSet())
        assertTrue(result.skipped.all { it.reason.isNotBlank() })
        assertEquals("Albums", dao.target("base")!!.relativePath)
        assertEquals("Albums/Person/健身房", dao.target("body")!!.relativePath)
        assertEquals("Albums/queued", dao.target("queued")!!.relativePath)
        assertEquals("Albums/finished", dao.target("finished")!!.relativePath)
        for (id in result.updated) assertEquals("New", dao.target(id)!!.shareName)
        for (id in protected + setOf("out", "case", "share")) assertEquals(oldTargets[id], dao.target(id))
        assertEquals("Photo/Body", dao.target("server")!!.relativePath)
        assertEquals(oldJobs, dao.jobRows().associateBy { it.id })
        assertEquals(server, current())
    }

    @Test
    fun `saving a base path re-emits job updates so task titles refresh`() = runTest {
        val created = saved(Server("srv-1", "NAS", "nas.local", username = "u"))
        assertTrue(repo.saveTarget(Target("t-1", created.id, "MFs", "Photo/Body", "Body")) is VaultResult.Success)
        // 订阅必须先于写操作建立：invalidationTracker.createFlow 只在收集期间观察表变化，
        // 且首次发射在初始查询之后异步投递。收集器在 IO 线程后台运行，主线程执行保存，等待第二次发射。
        val updates = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val collector = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            repo.uploadStore.jobUpdates().collect { updates.send(Unit) }
        }
        try {
            // Room emits on a real executor, so use a wall-clock timeout for the cross-thread handoff.
            suspend fun awaitUpdate() = withContext(Dispatchers.IO) {
                kotlinx.coroutines.withTimeout(5_000) { updates.receive() }
            }
            awaitUpdate()
            saved(created.copy(baseShare = "MFs", basePath = "Photo"))
            awaitUpdate()
            assertEquals(created.id, current().id)
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun `sync skips caller-blocked targets and a part file id without a verified phase`() = runTest {
        val server = saved(Server("srv-1", "NAS", "nas.local", username = "u", baseShare = "MFs", basePath = "Photo"))
        val dao = db.dao()
        suspend fun target(id: String) {
            assertTrue(repo.saveTarget(Target(id, server.id, "MFs", "Photo/$id", id)) is VaultResult.Success)
        }
        suspend fun item(id: String, state: String, phase: String = "NONE", partFileId: String? = null) {
            val photoId = "photo-$id"
            dao.insertPhoto(PhotoRow(
                id = photoId, originalAssetId = "asset-$id", originalName = "$id.jpg", sourceIdentity = photoId, importedAt = 0L,
            ))
            dao.insertJob(JobRow("job-$id", "${server.id}|MFs|Photo/$id|1", 0L, targetId = id))
            dao.insertUpload(UploadRow(
                id = "item-$id", jobId = "job-$id", photoId = photoId, revision = 0L, plannedName = "photo.jpg",
                finalName = "photo.jpg", state = state, phase = phase, epoch = 1L, partFileId = partFileId,
                stagedName = "stage-$id.jpg", sha256 = "a".repeat(64), length = 1L, crc32 = "01234567",
            ))
        }
        target("claimed")
        target("orphan")
        target("plain")
        // 远端临时文件只剩 fileId（没有 PART_VERIFIED 阶段）：仍属远端有残留，不能改路径。
        item("orphan", "FAILED", partFileId = "fid-1")

        val result = repo.syncTargetsToBasePath(
            server.id, "MFs", "Photo", "New", "Albums", blockedTargetIds = setOf("claimed"),
        )
        assertEquals(listOf("plain"), result.updated)
        assertEquals(setOf("claimed", "orphan"), result.skipped.map { it.targetId }.toSet())
        assertEquals("该目标正在上传中", result.skipped.single { it.targetId == "claimed" }.reason)
        assertEquals("有远端临时文件待处理", result.skipped.single { it.targetId == "orphan" }.reason)
        assertEquals("Photo/claimed", dao.target("claimed")!!.relativePath)
        assertEquals("Photo/orphan", dao.target("orphan")!!.relativePath)
        assertEquals("Albums/plain", dao.target("plain")!!.relativePath)
    }

    // 密码保存路径未在此处断言：存储层把密码交给 AndroidKeyStore 加密，Robolectric 宿主没有可用的
    // AndroidKeyStore（Failure(code=KeyStoreException)）。"新密码 = 连接配置变更" 由纯逻辑单测
    // core/src/test/kotlin/cn/vectory/shutterdown/core/RetestRulesTest.kt 覆盖（nextConfigVersion + TestedDraft）。

    // 2026-11-03：绑定冻结任务 configVersion 的取密。服务器行与密文行在同一事务内读取，
    // 行内 configVersion 不等于期望值 → 解密边界直接抛 TargetDriftIOException（在读密文/解密之前），
    // 消除 guard 一次性检查与每次远端操作取密之间的 TOCTOU。本测试不依赖 AndroidKeyStore：
    // 漂移拒绝发生在读取密文之前；无密文路径与单参版本一致返回 null。
    @Test
    fun `serverPassword with stale expected version refuses before touching the secret`() = runTest {
        val created = saved(Server("srv-1", "NAS", "nas.local", username = "u"))
        assertEquals(1L, created.configVersion)

        assertNull("no secret stored: null, not drift", repo.serverPassword("srv-1", 1L))
        assertNull("unknown server: null", repo.serverPassword("no-such", 1L))

        // host 变更 → configVersion=2：旧期望版本的取密必须在解密边界被拒。
        saved(Server("srv-1", "NAS", "nas-2.local", username = "u"))
        assertEquals(2L, current().configVersion)
        try {
            repo.serverPassword("srv-1", 1L)
            fail("stale expected version must refuse at the decrypt boundary")
        } catch (expected: cn.vectory.shutterdown.core.TargetDriftIOException) {
        }
        // 当前版本照常走读取路径（密文缺失 → null，由调用方按认证缺失处理）。
        assertNull(repo.serverPassword("srv-1", 2L))
    }
}
