// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.storage

import cn.vectory.shutterdown.core.CommitPhase
import cn.vectory.shutterdown.core.FakeRemoteTarget
import cn.vectory.shutterdown.core.SingleWriterUploadQueue
import cn.vectory.shutterdown.core.ImportedInspection
import cn.vectory.shutterdown.core.ImportRequest
import cn.vectory.shutterdown.core.ItemState
import cn.vectory.shutterdown.core.LibraryState
import cn.vectory.shutterdown.core.PrivateAssetInspector
import cn.vectory.shutterdown.core.RawCaptureTags
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.SourceEvidence
import cn.vectory.shutterdown.core.SourcePort
import cn.vectory.shutterdown.core.SourceProbe
import cn.vectory.shutterdown.core.Target
import cn.vectory.shutterdown.core.TargetSnapshot
import cn.vectory.shutterdown.core.TimeSource
import cn.vectory.shutterdown.core.UploadItem
import cn.vectory.shutterdown.core.UploadQueueStore
import cn.vectory.shutterdown.core.RemoteTargetPort
import cn.vectory.shutterdown.core.RenameResult
import cn.vectory.shutterdown.core.StagedJpeg
import cn.vectory.shutterdown.core.Fingerprint
import cn.vectory.shutterdown.core.UnlockedUserGesture
import cn.vectory.shutterdown.core.VaultResult
import cn.vectory.shutterdown.core.Digests
import cn.vectory.shutterdown.core.FileDigest
import cn.vectory.shutterdown.core.FrozenEndpoint
import cn.vectory.shutterdown.core.ReceiptSweepReport
import cn.vectory.shutterdown.core.RemotePartResidue
import androidx.room.Room
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS

/**
 * End-to-end host contract test: the REAL SingleWriterUploadQueue pumping against the REAL VaultRepository
 * (Room + the SQL triggers, in-memory) over a temp vault directory. Purpose: stop the two components from
 * being green in isolation while their persistence contracts contradict — the pre-staging FAILED/SKIPPED
 * trigger defect only ever reproduced when both sides ran together.
 *
 * Robolectric: VaultRepository's suspend db.withTransaction only works on Room's legacy open path
 * (the android artifact's driver path has no SupportSQLiteOpenHelper for it), so the JVM run needs
 * Robolectric's real android.database SQLite shadows rather than the BundledSQLiteDriver shortcut
 * used by [UploadStagedTriggerTest].
 */
@RunWith(RobolectricTestRunner::class)
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class VaultUploadIntegrationTest {

    @get:Rule val tmp = TemporaryFolder()

    @After fun restoreGlobalSyncer() {
        previousSyncer?.let { PrivateVaultFiles.directorySyncer = it }
        previousSyncer = null
    }

    private val jpeg = ByteArray(64) { ('a' + it % 26).code.toByte() }
    private val fingerprint = Digests.fingerprint(jpeg)
    private val inspector = PrivateAssetInspector {
        ImportedInspection("image/jpeg", 64, 48, 1, RawCaptureTags("2026:01:01 10:00:00", null, null))
    }
    /** Source stand-in: rehash always proves the imported bytes; probe reports the gallery item gone. */
    private val matchingSource = object : SourcePort {
        override fun canDelete(uri: String) = true
        override fun probe(uri: String) = SourceProbe.GONE
    }

    // 测试隔离（2026-11-03）：openRepo 把全局 PrivateVaultFiles.directorySyncer 换成 no-op，
    // 原实现从不恢复——同 JVM 里后续（非 Robolectric 注入路径的）使用者会继承这个 no-op。记录旧值，
    // @After 恢复。
    private var previousSyncer: ((File) -> Unit)? = null

    private fun openRepo(makeFiles: (File) -> PrivateVaultFiles = ::PrivateVaultFiles): Triple<VaultDatabase, VaultRepository, File> {
        // Robolectric implements android.system.Os, but the fsync here is durability-only; keep it inert
        // so a shadow gap cannot flake the test, and note it in the report-level honesty statement.
        if (previousSyncer == null) previousSyncer = PrivateVaultFiles.directorySyncer
        PrivateVaultFiles.directorySyncer = { }
        val filesDir = tmp.newFolder()
        val db = Room.inMemoryDatabaseBuilder(
            org.robolectric.RuntimeEnvironment.getApplication(), VaultDatabase::class.java,
        )
            .addMigrations(*VaultDatabase.ALL_MIGRATIONS.toTypedArray())
            .addCallback(VaultDatabase.constraints) // installs the triggers on every open, like production
            .allowMainThreadQueries() // test dispatcher is not the Robolectric main looper thread
            .build()
        return Triple(db, VaultRepository(db, makeFiles(filesDir)), filesDir)
    }

    private suspend fun import(repo: VaultRepository, id: String) =
        (repo.importCopy(
            ImportRequest(
                sourceIdentity = "content://media/$id", originalName = "IMG_$id.jpg", declaredMime = "image/jpeg",
                openStream = { jpeg.inputStream() },
                evidence = SourceEvidence.MEDIASTORE_ORIGINAL_VERIFIED, expectedSource = fingerprint,
            ),
            inspector,
        ) as VaultResult.Success).value

    private suspend fun seedTarget(repo: VaultRepository) {
        val r1 = repo.saveServer(Server("srv-1", "NAS", "nas.local", username = "u"))
        assertTrue("saveServer: $r1", r1 is VaultResult.Success)
        val r2 = repo.saveTarget(Target("t-1", "srv-1", "photos", "shutter", "NAS photos"))
        assertTrue("saveTarget: $r2", r2 is VaultResult.Success)
    }

    private fun queue(
        repo: VaultRepository,
        scope: CoroutineScope,
        clock: Clock,
        renderFailures: MutableSet<String> = mutableSetOf(),
        immediateCleanup: Boolean = false,
    ) = SingleWriterUploadQueue(
        store = if (immediateCleanup) repo.uploadStore else object : cn.vectory.shutterdown.core.UploadQueueStore by repo.uploadStore {
            override suspend fun cleanupSettledPhoto(photoId: String): Boolean = false
        },
        remoteFactory = { FakeRemoteTarget(bytesOf = { s -> repo.uploadStore.stagedBytes(s.localName)!! }) },
        renderUploadJpeg = { photoId, _ ->
            if (photoId in renderFailures) VaultResult.Failure("RENDER_MISSING") else VaultResult.Success(jpeg)
        },
        gestures = { true }, clock = clock, 
    )

    private val now = Instant.parse("2026-11-01T00:00:00Z")
    private val gesture = UnlockedUserGesture(0, Instant.EPOCH)
    private val oldClock = Clock.fixed(Instant.parse("2026-08-01T00:00:00Z"), ZoneOffset.UTC) // well before `now`

    @Test fun `upload render input selects the effective asset at the frozen revision`() = runBlocking {
        val (db, repo, _) = openRepo()
        repo.use {
            val original = import(repo, "render-input")
            val other = import(repo, "unrelated")
            val originalInput = requireNotNull(repo.uploadRenderInput(original.id, original.revision))
            assertEquals(original.original, originalInput.asset)
            assertNotNull(originalInput.captureTime)
            assertEquals(original.captureTime, originalInput.captureTime)
            val otherInput = requireNotNull(repo.uploadRenderInput(other.id, other.revision))
            assertEquals(other.original, otherInput.asset)
            assertNull(repo.uploadRenderInput("missing", original.revision))

            val editedBytes = jpeg.reversedArray()
            val edited = (repo.saveProcessed(original.id, original.revision, { it.write(editedBytes) }, inspector)
                as VaultResult.Success).value
            assertNull(repo.uploadRenderInput(original.id, original.revision))
            val editedInput = requireNotNull(repo.uploadRenderInput(edited.id, edited.revision))
            assertEquals(edited.processed, editedInput.asset)
            assertEquals(edited.captureTime, editedInput.captureTime)

            seedTarget(repo)
            val store = repo.uploadStore
            val remote = FakeRemoteTarget(bytesOf = { staged -> requireNotNull(store.stagedBytes(staged.localName)) })
            val queue = SingleWriterUploadQueue(
                store = store,
                remoteFactory = { remote },
                renderUploadJpeg = { photoId, expectedRevision ->
                    assertEquals(edited.id, photoId)
                    assertEquals(edited.revision, expectedRevision)
                    val input = requireNotNull(repo.uploadRenderInput(photoId, expectedRevision))
                    VaultResult.Success(input.asset.file.readBytes())
                },
                gestures = { true },
                clock = oldClock,
            )
            val job = (queue.createJob(listOf(edited.id), "t-1", gesture) as VaultResult.Success).value
            val item = store.itemsOf(job).single()
            assertTrue(queue.runJob(job) is VaultResult.Success)
            val uploaded = requireNotNull(remote.bytesOf(item.finalOutputName))
            assertTrue(editedBytes.contentEquals(uploaded))
            assertEquals("SUCCESS", db.dao().historyOutcome(item.id))
        }
    }

    @Test fun `parallel renames persist independent journals and leases before receipts and cleanup`() = runBlocking {
        val (db, repo, _) = openRepo()
        val atRename = CountDownLatch(3)
        val release = CountDownLatch(1)
        try {
            seedTarget(repo)
            val photos = (1..3).map { import(repo, "parallel-$it") }
            val cleaned = ConcurrentLinkedQueue<String>()
            val store = object : UploadQueueStore by repo.uploadStore {
                override suspend fun cleanupSettledPhoto(photoId: String): Boolean {
                    val receipt = db.dao().receiptsForPhoto(photoId).single()
                    assertEquals(now.toEpochMilli(), receipt.uploadedAt)
                    assertEquals(fingerprint.sha256, receipt.sha256)
                    assertEquals(fingerprint.length, receipt.length)
                    assertEquals("DELETE_QUEUED", db.dao().photo(photoId)?.libraryState)
                    assertNull(db.dao().lease(photoId))
                    cleaned += photoId
                    return repo.uploadStore.cleanupSettledPhoto(photoId)
                }
            }
            val remote = FakeRemoteTarget(bytesOf = { store.stagedBytes(it.localName)!! })
            val queue = SingleWriterUploadQueue(
                store = store,
                remoteFactory = {
                    object : RemoteTargetPort by remote {
                        override fun renameNoReplace(from: String, to: String, expectedPartFileId: String, fingerprint: Fingerprint): RenameResult {
                            atRename.countDown()
                            check(release.await(15, SECONDS))
                            return remote.renameNoReplace(from, to, expectedPartFileId, fingerprint)
                        }
                    }
                },
                renderUploadJpeg = { _, _ -> VaultResult.Success(jpeg) },
                gestures = { true },
                clock = Clock.fixed(now, ZoneOffset.UTC),
            )
            val jobId = (queue.createJob(photos.map { it.id }, "t-1", gesture) as VaultResult.Success).value
            val run = async { queue.runJob(jobId) }
            try {
                assertTrue("all three renames never reached the barrier", withContext(Dispatchers.IO) { atRename.await(15, SECONDS) })
                val items = store.itemsOf(jobId)
                assertEquals(3, items.map { it.partFileId }.filterNotNull().toSet().size)
                for (item in items) {
                    assertEquals(CommitPhase.RENAME_ISSUED, item.phase)
                    assertEquals(item.id, db.dao().lease(item.photoId)?.holderRef)
                    assertTrue(db.dao().receiptsForPhoto(item.photoId).isEmpty())
                    assertEquals("ACTIVE", db.dao().photo(item.photoId)?.libraryState)
                }
                assertTrue(photos.all { it.original.file.exists() })
            } finally {
                release.countDown()
            }
            assertTrue(run.await() is VaultResult.Success)
            assertEquals(photos.map { it.id }.toSet(), cleaned.toSet())
            assertTrue(photos.none { it.original.file.exists() })
            assertEquals(3, store.uploadHistory().single().succeeded)
        } finally {
            db.close()
        }
    }

    @Test fun `legacy fake receipts restore originals while real receipts still clean`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        assertTrue(repo.saveServer(Server("fake", "legacy", "fake.local", username = "u")) is VaultResult.Success)
        assertTrue(repo.saveTarget(Target("fake-target", "fake", "photos", "", "legacy")) is VaultResult.Success)
        val fake = import(repo, "fake-legacy"); val real = import(repo, "real-legacy")
        val q = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), oldClock)
        val fakeJob = (q.createJob(listOf(fake.id), "fake-target", gesture) as VaultResult.Success).value
        val realJob = (q.createJob(listOf(real.id), "t-1", gesture) as VaultResult.Success).value
        assertTrue(q.runJob(fakeJob) is VaultResult.Success); assertTrue(q.runJob(realJob) is VaultResult.Success)
        for (p in listOf(fake, real)) {
            val row = db.dao().photo(p.id)!!
            db.dao().updatePhoto(row.copy(libraryState = "ARCHIVED"))
        }
        repeat(2) {
            assertTrue(repo.cleanupExpired(now) is VaultResult.Success)
            assertTrue(repo.sweepDeleteQueued() is VaultResult.Success)
            val row = db.dao().photo(fake.id)!!
            assertEquals("ACTIVE", row.libraryState); assertNull(row.deletedAt); assertNull(row.archivedAt)
            assertNotNull(row.uploadedAt); assertEquals(1, db.dao().receiptsForPhoto(fake.id).size)
            assertTrue(fake.original.file.exists()); assertNull(db.dao().photo(real.id)); assertFalse(real.original.file.exists())
            assertFalse(fake.id in repo.pendingSendPhotoIds())
        }
        val resend = (q.createJob(listOf(fake.id), "t-1", gesture) as VaultResult.Success).value
        assertTrue(q.unsend(setOf(fake.id), gesture) is VaultResult.Success)
        assertTrue(repo.sweepDeleteQueued() is VaultResult.Success)
        assertNull(db.dao().job(resend))
        val restored = db.dao().photo(fake.id)!!
        assertTrue(repo.hardDeletePhoto(fake.id, restored.revision) is VaultResult.Success)
        assertNull(db.dao().photo(fake.id)); assertFalse(fake.original.file.exists())
        db.close()
    }

    @Test fun `legacy staged JPEG without capture-time marker is discarded and re-rendered`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val photo = import(repo, "legacy-stage")
        val q = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), oldClock)
        val job = (q.createJob(listOf(photo.id), "t-1", gesture) as VaultResult.Success).value
        val item = repo.uploadStore.itemsOf(job).single()
        val legacyBytes = byteArrayOf(1, 2, 3)
        val legacyName = "up-${item.id}.jpg"
        repo.uploadStore.writeStaged(legacyName, legacyBytes)
        val legacy = StagedJpeg(legacyName, Digests.fingerprint(legacyBytes), Digests.crc32Hex(legacyBytes))
        repo.uploadStore.save(item.copy(state = ItemState.STAGED, staged = legacy))
        assertTrue(q.runJob(job) is VaultResult.Success)
        val settled = repo.uploadStore.load(item.id)
        assertEquals(ItemState.SUCCEEDED, settled.state)
        assertTrue(settled.staged!!.hasCaptureTimeFormat)
        assertEquals(fingerprint, settled.staged!!.fingerprint)
        assertNull(repo.uploadStore.stagedBytes(legacyName))
        db.close()
    }

    @Test fun `interrupted legacy migration recovers from staged row with missing bytes`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val photo = import(repo, "legacy-interrupted")
        val q = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), oldClock)
        val job = (q.createJob(listOf(photo.id), "t-1", gesture) as VaultResult.Success).value
        val item = repo.uploadStore.itemsOf(job).single()
        // Crash point: the legacy staged file was deleted but the row was not yet moved to QUEUED.
        val legacyName = "up-${item.id}.jpg"
        val legacy = StagedJpeg(legacyName, fingerprint, Digests.crc32Hex(jpeg))
        repo.uploadStore.save(item.copy(state = ItemState.STAGED, staged = legacy))
        assertNull(repo.uploadStore.stagedBytes(legacyName))
        assertTrue(q.runJob(job) is VaultResult.Success)
        val settled = repo.uploadStore.load(item.id)
        assertEquals(ItemState.SUCCEEDED, settled.state)
        assertEquals(fingerprint, settled.staged!!.fingerprint)
        db.close()
    }

    @Test fun `legacy re-render drops a CRC32 name confirmed for the retired bytes`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val photo = import(repo, "legacy-crc")
        val q = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), oldClock)
        val job = (q.createJob(listOf(photo.id), "t-1", gesture) as VaultResult.Success).value
        val item = repo.uploadStore.itemsOf(job).single()
        val legacyBytes = byteArrayOf(1, 2, 3)
        val legacyName = "up-${item.id}.jpg"
        repo.uploadStore.writeStaged(legacyName, legacyBytes)
        val legacy = StagedJpeg(legacyName, Digests.fingerprint(legacyBytes), Digests.crc32Hex(legacyBytes))
        repo.uploadStore.save(item.copy(
            state = ItemState.STAGED, staged = legacy, crcRenamed = true,
            finalOutputName = "legacy-CRC.jpg", note = "旧改名",
        ))
        assertTrue(q.runJob(job) is VaultResult.Success)
        val settled = repo.uploadStore.load(item.id)
        assertEquals(ItemState.SUCCEEDED, settled.state)
        assertFalse(settled.crcRenamed)
        assertEquals(settled.plannedName, settled.finalOutputName)
        assertNull(repo.uploadStore.stagedBytes(legacyName))
        db.close()
    }

    @Test fun `skipped jobs are reclaimed without deleting their photos`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val photo = import(repo, "skipped")
        db.dao().insertJournal(JournalRow("open-journal", photo.id, "EDIT", photo.revision, null, null, null))
        assertTrue(repo.hardDeletePhoto(photo.id, photo.revision) is VaultResult.Rejected)
        db.dao().updateJournal(db.dao().journal("open-journal")!!.copy(state = "ABORTED"))
        val q = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), oldClock)
        val job = (q.createJob(listOf(photo.id), "t-1", gesture) as VaultResult.Success).value
        assertTrue(q.unsend(setOf(photo.id), gesture) is VaultResult.Success)
        assertTrue(repo.sweepDeleteQueued() is VaultResult.Success)
        assertNull(db.dao().job(job)); assertNotNull(db.dao().photo(photo.id)); assertTrue(photo.original.file.exists())
        db.close()
    }

    // 2026-11-03：同服务器、同 displayName、不同 share/directory 是不同目标身份——
    // pendingSendTargets 必须给出互异的稳定 key（身份含 configVersion+endpoint）而展示
    // label 相同，供待上传分组按身份分组、按 label 展示（不再按 displayName 合并不同目标）。
    @Test fun `pending send targets carry stable identity keys distinct from display labels`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        assertTrue(repo.saveTarget(Target("t-2", "srv-1", "photos", "holiday", "NAS photos")) is VaultResult.Success)
        val a = import(repo, "p-a"); val b = import(repo, "p-b")
        // cold dispatcher: createJob returns with items QUEUED (persisted pending-send shape)
        val q = queue(repo, CoroutineScope(StandardTestDispatcher(testScheduler) + Job()), oldClock)
        assertTrue(q.createJob(listOf(a.id), "t-1", gesture) is VaultResult.Success)
        assertTrue(q.createJob(listOf(b.id), "t-2", gesture) is VaultResult.Success)
        val targets = repo.pendingSendTargets()
        assertEquals(setOf(a.id, b.id), targets.keys)
        val ta = targets.getValue(a.id); val tb = targets.getValue(b.id)
        assertEquals("srv-1|photos|shutter|v1|nas.local|445", ta.key)
        assertEquals("srv-1|photos|holiday|v1|nas.local|445", tb.key)
        assertFalse("different directories must never share an identity key", ta.key == tb.key)
        assertEquals("same displayName is fine as the display label", ta.label, tb.label)
        db.close()
    }

    // 2026-11-03：同 serverId、同 share/directory，但服务器连接配置已编辑（host 变更
    // 推进 configVersion）——旧任务（A 主机）与新任务（B 主机）是不同目的地，身份 key 必须拆组；
    // 只按 serverId|share|directory 分组会把它们错误合组。
    @Test fun `same server and path but changed config version or endpoint splits identity keys`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val a = import(repo, "p-a"); val b = import(repo, "p-b")
        val q = queue(repo, CoroutineScope(StandardTestDispatcher(testScheduler) + Job()), oldClock)
        assertTrue(q.createJob(listOf(a.id), "t-1", gesture) is VaultResult.Success) // frozen at v1 / nas.local
        // connection edit advances configVersion and changes the host (nickname-only saves do not)
        assertTrue(repo.saveServer(Server("srv-1", "NAS", "nas-b.local", username = "u")) is VaultResult.Success)
        // 2026-11-05 同目标合单：同一 targetId 的未结任务会合入既有 job（沿用 v1 快照），测"冻结身份
        // 分裂"必须用另一个指向同 server+路径的目标建第二个任务，才能冻结到 v2 / nas-b.local。
        assertTrue(repo.saveTarget(Target("t-2", "srv-1", "photos", "shutter", "NAS photos 2")) is VaultResult.Success)
        assertTrue(q.createJob(listOf(b.id), "t-2", gesture) is VaultResult.Success) // frozen at v2 / nas-b.local
        val targets = repo.pendingSendTargets()
        val ta = targets.getValue(a.id); val tb = targets.getValue(b.id)
        assertEquals("srv-1|photos|shutter|v1|nas.local|445", ta.key)
        assertEquals("srv-1|photos|shutter|v2|nas-b.local|445", tb.key)
        assertFalse("a connection edit must split the identity key (old host A vs new host B)", ta.key == tb.key)
        assertEquals("label still resolves from the live server row", "NAS", ta.label)
        db.close()
    }

    @Test fun `explicit permanent delete removes private bytes and rejects pending uploads`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val deleted = import(repo, "delete"); val pending = import(repo, "pending")
        val q = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), oldClock)
        val job = (q.createJob(listOf(pending.id), "t-1", gesture) as VaultResult.Success).value
        assertTrue(repo.hardDeletePhoto(pending.id, pending.revision) is VaultResult.Rejected)
        assertTrue(pending.original.file.exists())
        assertTrue(repo.hardDeletePhoto(deleted.id, deleted.revision) is VaultResult.Success)
        assertNull(db.dao().photo(deleted.id))
        assertNull(db.dao().asset(deleted.original.id))
        assertFalse(deleted.original.file.exists())
        assertNotNull(db.dao().job(job))
        db.close()
    }

    @Test fun `startup migrates legacy deleted rows but preserves protected pending upload`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val old = import(repo, "old"); val pending = import(repo, "pending")
        val q = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), oldClock)
        val job = (q.createJob(listOf(pending.id), "t-1", gesture) as VaultResult.Success).value
        for (p in listOf(old, pending)) {
            val row = db.dao().photo(p.id)!!
            db.dao().updatePhoto(row.copy(deletedAt = now.toEpochMilli(), revision = row.revision + 1))
        }
        assertTrue(repo.cleanupExpired(now) is VaultResult.Success)
        assertNull(db.dao().photo(old.id)); assertFalse(old.original.file.exists())
        assertNotNull(db.dao().photo(pending.id)); assertTrue(pending.original.file.exists())
        assertNotNull(db.dao().job(job))
        assertTrue(repo.cleanupExpired(now) is VaultResult.Success)
        db.close()
    }

    @Test fun `hard delete retries interrupted processed cleanup from its durable asset row`() = runTest {
        val (db, repo, _) = openRepo()
        val original = import(repo, "processed")
        val edited = (repo.saveProcessed(original.id, original.revision, { it.write(jpeg) }, inspector) as VaultResult.Success).value
        val processed = edited.processed!!
        PrivateVaultFiles.directorySyncer = { dir -> if (dir.name == "assets") throw java.io.IOException("injected cleanup sync failure") }
        assertTrue(repo.hardDeletePhoto(edited.id, edited.revision) is VaultResult.Failure)
        assertEquals("DELETE_QUEUED", db.dao().photo(edited.id)!!.libraryState)
        assertNotNull("processed row is retained as retry work", db.dao().asset(processed.id))
        PrivateVaultFiles.directorySyncer = { }
        assertTrue(repo.sweepDeleteQueued() is VaultResult.Success)
        assertNull(db.dao().photo(edited.id))
        assertFalse(original.original.file.exists()); assertFalse(processed.file.exists())
        assertTrue(repo.sweepDeleteQueued() is VaultResult.Success)
        db.close()
    }

    @Test fun `source delete in flight blocks legacy and explicit permanent deletion`() = runTest {
        val (db, repo, _) = openRepo()
        val photo = import(repo, "source")
        val request = repo.prepareSourceDelete(setOf(photo.id), matchingSource) as VaultResult.Success
        assertEquals(listOf(photo.id), request.value.photoIds)
        assertTrue(repo.hardDeletePhoto(photo.id, photo.revision) is VaultResult.Rejected)
        val row = db.dao().photo(photo.id)!!
        db.dao().updatePhoto(row.copy(deletedAt = now.toEpochMilli()))
        assertTrue(repo.cleanupExpired(now) is VaultResult.Success)
        assertNotNull(db.dao().photo(photo.id)); assertTrue(photo.original.file.exists())
        assertEquals("SOURCE_DELETE_UI", db.dao().lease(photo.id)!!.holder)
        db.close()
    }

    @Test fun `successful upload immediately cleans photo and job while pending job remains`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val done = import(repo, "done"); val pending = import(repo, "pending")
        val q = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), oldClock, immediateCleanup = true)
        val job = (q.createJob(listOf(done.id), "t-1", gesture) as VaultResult.Success).value
        assertTrue(done.original.file.exists())
        assertTrue(q.runJob(job) is VaultResult.Success)
        // 2026-11-05 同目标合单：待上传任务必须在首个任务结清（成功即清）之后再建，否则会合入同一 job。
        val pendingJob = (q.createJob(listOf(pending.id), "t-1", gesture) as VaultResult.Success).value
        assertTrue(pendingJob != job)
        assertNull(db.dao().photo(done.id)); assertFalse(done.original.file.exists())
        assertNull(db.dao().job(job)); assertTrue(repo.uploadStore.itemsOf(job).isEmpty())
        assertNotNull(db.dao().photo(pending.id)); assertNotNull(db.dao().job(pendingJob))
        assertEquals(ItemState.QUEUED, repo.uploadStore.itemsOf(pendingJob).single().state)
        assertTrue(repo.sweepDeleteQueued() is VaultResult.Success)
        db.close()
    }

    @Test fun `pre-staging render failure persists FAILED releases lease and batch continues`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "p1"); val p2 = import(repo, "p2")
        val q = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), Clock.fixed(now, ZoneOffset.UTC), renderFailures = mutableSetOf(p1.id))
        val jobId = (q.createJob(listOf(p1.id, p2.id), "t-1", gesture) as VaultResult.Success).value
        q.runJob(jobId) // Manual trigger pumps
        val items = repo.uploadStore.itemsOf(jobId)
        val failed = items.first { it.photoId == p1.id }
        assertEquals(ItemState.FAILED, failed.state)
        assertNull("FAILED before staging must persist with staged=null", failed.staged)
        assertNotNull(failed.note)
        assertNull("UPLOAD lease of the failed photo must be released", db.dao().lease(p1.id))
        assertEquals(LibraryState.ACTIVE, db.dao().photo(p1.id)!!.let { LibraryState.valueOf(it.libraryState) })
        assertEquals(ItemState.SUCCEEDED, items.first { it.photoId == p2.id }.state)
        assertEquals(LibraryState.DELETE_QUEUED, LibraryState.valueOf(db.dao().photo(p2.id)!!.libraryState))
        assertNotNull("upload success logically deletes the photo for purge", db.dao().photo(p2.id)!!.deletedAt)
        db.close()
    }

    @Test fun `known-time success purges the photo but a pending task keeps its photo`() = runTest {
        val (db, repo, filesDir) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "p1"); val p2 = import(repo, "p2")
        // Old queue clock → receipts carry a persisted uploadedAt（确定性成功即清除）。
        val q = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), oldClock)
        // p1 uploaded to completion; p2 stays in an unfinished (never pumped) job — pending must NOT clear.
        val jobId = (q.createJob(listOf(p1.id), "t-1", gesture) as VaultResult.Success).value
        q.runJob(jobId) // Manual trigger pumps only the first job
        // 2026-11-05 同目标合单：首个任务结清后再建 p2 的任务（否则会合入同一 job）。
        val pendingJobId = (q.createJob(listOf(p2.id), "t-1", gesture) as VaultResult.Success).value
        assertTrue(pendingJobId != jobId)
        assertEquals(ItemState.SUCCEEDED, repo.uploadStore.itemsOf(jobId).single().state)
        assertEquals(ItemState.QUEUED, repo.uploadStore.itemsOf(pendingJobId).single().state)
        // Known-time success: the photo is queued for full purge (records + private bytes), not archived.
        val succeededRow = db.dao().photo(p1.id)!!
        assertEquals(LibraryState.DELETE_QUEUED, LibraryState.valueOf(succeededRow.libraryState))
        assertNotNull("success logically deletes before the physical sweep", succeededRow.deletedAt)
        val originalPath = File(File(File(filesDir, "vault-v1"), "assets"), succeededRow.originalAssetId)
        assertTrue("precondition: private original exists", originalPath.exists())

        // The cleanup pass physically purges the succeeded photo — records AND original bytes.
        val report = (repo.cleanupExpired(now) as VaultResult.Success).value
        assertNull("succeeded photo row must be purged", db.dao().photo(p1.id))
        assertNull("asset row cascades with the photo", db.dao().asset(succeededRow.originalAssetId))
        assertFalse("private original bytes must be deleted on success", originalPath.exists())
        assertTrue("sweep must report at least one cleaned photo", report.reasons.any { it.startsWith("sweep:cleaned") && !it.contains("0/") })

        // Counterexample: a photo with an unfinished task is never cleared by the success purge.
        assertNotNull("pending photo must survive the sweep", db.dao().photo(p2.id))
        assertEquals(ItemState.QUEUED, repo.uploadStore.itemsOf(pendingJobId).single().state)
        db.close()
    }

    // ---------------------------------------------------------------- receipt back-fill sweep

    @Test fun `sweep back-fills receipt archive after the crash window`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "p1")
        val q = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), oldClock)
        val jobId = (q.createJob(listOf(p1.id), "t-1", gesture) as VaultResult.Success).value
        q.runJob(jobId) // Manual trigger pumps
        val itemId = repo.uploadStore.itemsOf(jobId).single().id
        val archived = db.dao().photo(p1.id)!!
        assertEquals(LibraryState.DELETE_QUEUED, LibraryState.valueOf(archived.libraryState))
        assertNotNull(archived.deletedAt)
        // Re-wind to the crash-window shape: receipt persisted, photo still ACTIVE and un-deleted, UPLOAD lease re-held.
        val epoch = archived.leaseEpoch
        db.dao().updatePhoto(archived.copy(libraryState = "ACTIVE", archivedAt = null, uploadedAt = null, deletedAt = null, leaseEpoch = epoch))
        db.dao().insertLease(LeaseRow(p1.id, "UPLOAD", itemId, epoch, System.currentTimeMillis()))
        val report = repo.uploadStore.sweepUnarchivedReceipts()
        assertEquals(ReceiptSweepReport(archived = 1, pending = 0), report)
        val photo = db.dao().photo(p1.id)!!
        assertEquals("DELETE_QUEUED", photo.libraryState)
        assertNotNull("sweep must also logically delete (2026-11 decision)", photo.deletedAt)
        assertNotNull("uploadedAt must be restored from the KNOWN receipt", photo.uploadedAt)
        assertNull("sweep must release the UPLOAD lease", db.dao().lease(p1.id))
        // idempotent re-run finds nothing
        assertEquals(ReceiptSweepReport(0, 0), repo.uploadStore.sweepUnarchivedReceipts())
        db.close()
    }

    @Test fun `resume backfills receipt then immediately cleans even after startup sweep`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val photo = import(repo, "backfill")
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job())
        val producer = queue(repo, scope, oldClock)
        val job = (producer.createJob(listOf(photo.id), "t-1", gesture) as VaultResult.Success).value
        producer.runJob(job)
        val item = repo.uploadStore.itemsOf(job).single()
        val row = db.dao().photo(photo.id)!!
        val epoch = row.leaseEpoch
        db.dao().updatePhoto(row.copy(libraryState = "ACTIVE", archivedAt = null, uploadedAt = null, deletedAt = null, leaseEpoch = epoch))
        db.dao().insertLease(LeaseRow(photo.id, "UPLOAD", item.id, epoch, System.currentTimeMillis()))
        // Model the startup sweep winning the race against receipt back-fill.
        assertTrue(repo.cleanupExpired(now) is VaultResult.Success)
        assertNotNull(db.dao().photo(photo.id))
        val recovery = queue(repo, scope, oldClock, immediateCleanup = true)
        assertTrue(recovery.resumeAll() is VaultResult.Success)
        assertNull(db.dao().photo(photo.id)); assertFalse(photo.original.file.exists())
        assertNull(db.dao().job(job))
        db.close()
    }

    @Test fun `sweep keeps lease-conflict receipts pending and never force-archives`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "p1")
        val q = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), oldClock)
        val jobId = (q.createJob(listOf(p1.id), "t-1", gesture) as VaultResult.Success).value
        q.runJob(jobId) // Manual trigger pumps
        val itemId = repo.uploadStore.itemsOf(jobId).single().id
        val archived = db.dao().photo(p1.id)!!
        val epoch = archived.leaseEpoch + 1
        db.dao().updatePhoto(archived.copy(libraryState = "ACTIVE", archivedAt = null, uploadedAt = null, deletedAt = null, leaseEpoch = epoch))
        // Foreign holder (different item ref): cannot prove the receipt is actionable — stays pending.
        db.dao().insertLease(LeaseRow(p1.id, "UPLOAD", "someone-else", epoch, System.currentTimeMillis()))
        val report = repo.uploadStore.sweepUnarchivedReceipts()
        assertEquals(ReceiptSweepReport(archived = 0, pending = 1), report)
        assertEquals("ACTIVE", db.dao().photo(p1.id)!!.libraryState)
        assertEquals("someone-else", db.dao().lease(p1.id)!!.holderRef)
        db.close()
    }

    // ---------------------------------------------------------------- source deletion is per-photo

    /**
     * 2026-11-02：一张不可删的照片不得让整批失败。非 MediaStore 条目（系统删不到）只从本次请求
     * 剔除，返回在 skipped 里，既不加锁也不改状态；其余照片照常请求。
     */
    @Test fun `one undeletable photo is skipped instead of blocking the batch`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val canonical = (repo.importCopy(
            ImportRequest(
                sourceIdentity = "content://media/external/images/media/42", originalName = "ok.jpg",
                declaredMime = "image/jpeg", openStream = { jpeg.inputStream() },
                evidence = SourceEvidence.MEDIASTORE_ORIGINAL_VERIFIED, expectedSource = fingerprint,
            ),
            inspector,
        ) as VaultResult.Success).value
        val notAddressable = import(repo, "p2") // "content://media/p2" is not a MediaStore image item
        val source = object : SourcePort {
            override fun canDelete(uri: String) = uri == "content://media/external/images/media/42"
            override fun probe(uri: String) = SourceProbe.UNKNOWN
        }
        val request = (repo.prepareSourceDelete(setOf(canonical.id, notAddressable.id), source) as VaultResult.Success).value
        assertEquals(listOf(canonical.id), request.photoIds)
        assertEquals(listOf(notAddressable.id), request.skipped.map { it.photoId })
        assertTrue(request.skipped.single().text.isNotBlank())
        assertEquals("PENDING_REQUEST", db.dao().imported(canonical.id)!!.deleteState)
        assertEquals("NOT_ELIGIBLE", db.dao().imported(notAddressable.id)!!.deleteState)
        assertNull("skipped photo must hold no lease", db.dao().lease(notAddressable.id))
        db.close()
    }

    /**
     * 2026-11-02：导入时未核验原始字节（UNVERIFIED，例如没给媒体位置权限）不再阻止删除。
     * 私有副本完好且来源是系统可寻址的相册条目即可；此时不做 rehash（也无从做强校验）。
     */
    @Test fun `unverified evidence source still enters the delete request`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val unverified = (repo.importCopy(
            ImportRequest(
                sourceIdentity = "content://media/external/images/media/43", originalName = "picked.jpg",
                declaredMime = "image/jpeg", openStream = { jpeg.inputStream() },
                evidence = SourceEvidence.UNVERIFIED, expectedSource = null,
            ),
            inspector,
        ) as VaultResult.Success).value
        val source = object : SourcePort {
            override fun canDelete(uri: String) = true
            override fun probe(uri: String) = SourceProbe.UNKNOWN
        }
        val request = (repo.prepareSourceDelete(setOf(unverified.id), source) as VaultResult.Success).value
        assertEquals(listOf(unverified.id), request.photoIds)
        assertTrue(request.skipped.isEmpty())
        db.close()
    }

    // ---------------------------------------------------------------- endpoint freeze

    @Test fun `jobs freeze the endpoint and fail with a hint after server config change`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "p1")
        try {
            // Paused dispatcher: createJob freezes the snapshot without the pump ever running.
            // 测试隔离（2026-11-03）：creator 的 StandardTestDispatcher 与 runTest 共享
            // testScheduler 且 scope 从不 cancel——saveServer 的挂起点会让旧泵抢先执行至 SUCCEEDED，
            // revived.resumeAll 跳过终态导致断言偶发失败。快照断言完成后、改配置前显式
            // cancelAndJoin creator scope，保证改配置时只有 revived 泵存在。
            val creatorJob = Job()
            val creatorScope = CoroutineScope(StandardTestDispatcher(testScheduler) + creatorJob)
            val q = queue(repo, creatorScope, Clock.fixed(now, ZoneOffset.UTC))
            val jobId = (q.createJob(listOf(p1.id), "t-1", gesture) as VaultResult.Success).value
            assertEquals(ItemState.QUEUED, repo.uploadStore.itemsOf(jobId).single().state)
            val snapshot = repo.uploadStore.itemsOf(jobId).single().target
            assertEquals(FrozenEndpoint("nas.local", 445, "u", null), snapshot.endpoint)
            // M2 immutable reference: the frozen targetId is persisted on the job row itself.
            assertEquals("t-1", db.dao().job(jobId)!!.targetId)
            creatorJob.cancelAndJoin()
            // Editing the server bumps configVersion past the frozen value.
            assertTrue(repo.saveServer(Server("srv-1", "NAS", "nas-2.local", username = "u")) is VaultResult.Success)
            // A revived process (resumeAll) must refuse to retarget: FAILED with re-create hint, lease released.
            val revived = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), Clock.fixed(now, ZoneOffset.UTC))
            assertTrue(revived.runJob(jobId) is VaultResult.Success) // Manual trigger
            val item = repo.uploadStore.itemsOf(jobId).single()
            assertEquals(ItemState.FAILED, item.state)
            assertTrue(item.note.orEmpty().contains("服务器配置已变更"))
            assertNull("guard failure must release the UPLOAD lease", db.dao().lease(p1.id))
        } finally {
            db.close()
        }
    }

    // ---- M2 任务→配置引用（2026-11-05 后的删除语义）----
    // 旧语义"有活动引用即拒绝"被取代：删除目标时，引用它的未完成任务自动回退"导入后未整理"，
    // 任务随之消失；不可自动回退项（RENAME_ISSUED 未决、TRANSFERRING、待核对、冲突、远端 part
    // 未清）仍拒绝并给中文原因。回执不再阻止删除（自描述冻结快照保留历史可归因性）。

    @Test fun `deleting a target reverts queued and staged items to unsorted and removes the job`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "p1"); val p2 = import(repo, "p2")
        // Direct store-level job (no pump): items stay exactly "QUEUED / STAGED, holds the config
        // reference" for as long as the test wants.
        val jobId = "job-m2a"
        val snapA = repo.uploadStore.targetSnapshot("t-1")!!
        repo.uploadStore.createJobTxn(jobId, "t-1", snapA, now,
            listOf(newItem("ui-m2a-q", p1.id, repo, frozen = snapA), newItem("ui-m2a-s", p2.id, repo, frozen = snapA)))
        // STAGED upgrade goes through save() (createJobTxn drops staged columns; same as the drift tests).
        val digest = repo.uploadStore.writeStaged("up-m2a.jpg", jpeg)
        repo.uploadStore.save(repo.uploadStore.itemsOf(jobId).single { it.id == "ui-m2a-s" }.copy(
            state = ItemState.STAGED,
            staged = StagedJpeg("up-m2a.jpg", Fingerprint(digest.sha256, digest.length), Digests.crc32Hex(jpeg)),
        ))
        assertEquals(ItemState.QUEUED, repo.uploadStore.itemsOf(jobId).single { it.id == "ui-m2a-q" }.state)
        assertNotNull("staged bytes exist before the delete", repo.uploadStore.stagedBytes("up-m2a.jpg"))
        assertNotNull("UPLOAD lease held before the delete", db.dao().lease(p1.id))
        // The reference follows the frozen targetId, not the edited row (M2 identity, unchanged).
        assertTrue(repo.saveTarget(Target("t-1", "srv-1", "photos", "moved", "NAS photos")) is VaultResult.Success)
        // New ruling: delete succeeds and reverts the items — no rejection.
        assertTrue("queued/staged items revert to unsorted instead of blocking the delete",
            repo.deleteTarget("t-1") is VaultResult.Success)
        // The job (all items SKIPPED) disappears, items cascade away.
        assertNull("all-SKIPPED job must be removed (deleteEmptyJobs)", db.dao().job(jobId))
        assertNull(db.dao().upload("ui-m2a-q"))
        assertNull(db.dao().upload("ui-m2a-s"))
        assertTrue(repo.uploadStore.itemsOf(jobId).isEmpty())
        assertNull("target row gone", db.dao().target("t-1"))
        // Photos return to "导入后未整理": no pending-send rows remain for them.
        assertTrue("photos must leave the pending-send (unsorted) upload view",
            setOf(p1.id, p2.id).intersect(repo.pendingSendPhotoIds().toSet()).isEmpty())
        assertEquals("ACTIVE", db.dao().photo(p1.id)!!.libraryState)
        // Staged bytes are cleaned after the transaction commits.
        assertNull("staged file must be deleted after the revert", repo.uploadStore.stagedBytes("up-m2a.jpg"))
        assertNull("UPLOAD leases must be released by the revert", db.dao().lease(p1.id))
        assertNull(db.dao().lease(p2.id))
        // Unsorted photos are ready to enqueue again against another target.
        assertTrue(repo.saveTarget(Target("t-2", "srv-1", "photos", "shutter", "NAS photos")) is VaultResult.Success)
        assertNotNull("reverted photo must be a valid enqueue candidate again",
            repo.uploadStore.validateCandidates(listOf(p1.id)))
        db.close()
    }

    @Test fun `deleting a target keeps a job alive that still holds a terminal item`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "p1"); val p2 = import(repo, "p2")
        val jobId = "job-m2t"
        val snapA = repo.uploadStore.targetSnapshot("t-1")!!
        repo.uploadStore.createJobTxn(jobId, "t-1", snapA, now,
            listOf(newItem("ui-m2t-q", p1.id, repo, frozen = snapA)))
        // A terminal FAILED+NONE item in a second job referencing the same target: not a config
        // reference at all → untouched by the revert; its job survives deleteEmptyJobs.
        repo.uploadStore.createJobTxn("job-m2t2", "t-1", snapA, now,
            listOf(newItem("ui-m2t-f", p2.id, repo, frozen = snapA)))
        repo.uploadStore.save(repo.uploadStore.itemsOf("job-m2t2").single().copy(state = ItemState.FAILED))
        assertTrue(repo.deleteTarget("t-1") is VaultResult.Success)
        assertNull("referencing job reverted and removed", db.dao().job(jobId))
        assertNotNull("job with a terminal (non-reference) item survives untouched", db.dao().job("job-m2t2"))
        assertEquals(ItemState.FAILED, repo.uploadStore.itemsOf("job-m2t2").single().state)
        db.close()
    }

    @Test fun `re-pointing target to another server does not free the old server until the job is terminal`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "p1")
        val jobId = "job-m2b"
        val cand = repo.uploadStore.validateCandidates(listOf(p1.id))!!.single()
        val snapshot = repo.uploadStore.targetSnapshot("t-1")!!
        repo.uploadStore.createJobTxn(jobId, "t-1", snapshot, now,
            listOf(UploadItem(
                id = "ui-m2b", photoId = p1.id, photoRevision = cand.revision, target = snapshot,
                plannedName = cand.plannedName, finalOutputName = cand.plannedName, staged = null,
                state = ItemState.QUEUED, phase = CommitPhase.NONE, attempt = 0, partFileId = null,
                crcRenamed = false, conflictSeen = null, replaceUnsupported = false, note = null,
            )))
        assertEquals(ItemState.QUEUED, repo.uploadStore.itemsOf(jobId).single().state)
        // The bypass under fix: after moving t-1 to srv-2, srv-1 has no target row pointing at it,
        // but the ACTIVE job's frozen snapshot still resolves credentials through srv-1.
        assertTrue(repo.saveServer(Server("srv-2", "NAS2", "nas2.local", username = "u")) is VaultResult.Success)
        assertTrue(repo.saveTarget(Target("t-1", "srv-2", "photos", "shutter", "NAS photos")) is VaultResult.Success)
        assertTrue("active job pins the old server via its frozen snapshot serverId", repo.deleteServer("srv-1") is VaultResult.Rejected)
        val item = repo.uploadStore.itemsOf(jobId).single()
        repo.uploadStore.save(item.copy(state = ItemState.FAILED))
        assertEquals(ItemState.FAILED, repo.uploadStore.itemsOf(jobId).single().state)
        assertTrue(repo.deleteServer("srv-1") is VaultResult.Success)
        db.close()
    }

    @Test fun `server with a live target row is still rejected regardless of jobs`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        // Pre-existing semantics unchanged: targetCount check fires even with no job at all.
        assertTrue(repo.deleteServer("srv-1") is VaultResult.Rejected)
        db.close()
    }

    // ---- FAILED 不是安全终态：RENAME_ISSUED 未决提交仍占用配置引用 ----

    @Test fun `FAILED with RENAME_ISSUED pending blocks deletes but plain FAILED does not`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "p1"); val p2 = import(repo, "p2")
        fun item(jobId: String) = repo.uploadStore.itemsOf(jobId).single()
        repo.uploadStore.createJobTxn("job-p12a", "t-1", repo.uploadStore.targetSnapshot("t-1")!!, now,
            listOf(newItem("ui-p12a", p1.id, repo)))
        repo.uploadStore.createJobTxn("job-p12b", "t-1", repo.uploadStore.targetSnapshot("t-1")!!, now,
            listOf(newItem("ui-p12b", p2.id, repo)))
        // Both FAILED, but the first still has a rename in flight (ACK lost — recovery re-compares fileId).
        repo.uploadStore.save(item("job-p12a").copy(state = ItemState.FAILED, phase = CommitPhase.RENAME_ISSUED))
        repo.uploadStore.save(item("job-p12b").copy(state = ItemState.FAILED, phase = CommitPhase.NONE))
        assertTrue("FAILED+RENAME_ISSUED must hold the target reference", repo.deleteTarget("t-1") is VaultResult.Rejected)
        assertTrue("FAILED+RENAME_ISSUED must hold the server reference",
            repo.saveServer(Server("srv-2", "NAS2", "nas2.local", username = "u")) is VaultResult.Success &&
                repo.saveTarget(Target("t-1", "srv-2", "photos", "shutter", "NAS photos")) is VaultResult.Success &&
                repo.deleteServer("srv-1") is VaultResult.Rejected)
        // Resolve the pending rename → both jobs terminal → the (re-pointed) target and old server delete fine.
        // NOTE: this manual phase-clear only verifies the DELETE PREDICATE (FAILED+RENAME_ISSUED holds the
        // config reference; NONE releases it). It is NOT a real recovery — the full lost-ACK closure
        // (retry → remote fileId+fingerprint proof → saveReceipt → COMMITTED → deletable) is covered by
        // `lost-ACK rename retry proves ownership and lands COMMITTED_TIME_UNKNOWN` below.
        repo.uploadStore.save(item("job-p12a").copy(phase = CommitPhase.NONE))
        assertTrue(repo.deleteTarget("t-1") is VaultResult.Success)
        assertTrue(repo.deleteServer("srv-1") is VaultResult.Success)
        db.close()
    }

    // ---- 2026-12-01：v12 远端残留记录（partCreationPending / unownedParts）
    // 不得被删目标静默抹除——旧判定只看 partFileId != null，这两种形态（partFileId==null）会漏过。----

    @Test fun `target holding remote residue records blocks delete and path change until withdrawn`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "p1")
        repo.uploadStore.createJobTxn("job-i01", "t-1", repo.uploadStore.targetSnapshot("t-1")!!, now,
            listOf(newItem("ui-i01", p1.id, repo)))
        val prefix = "srv-1|photos|shutter|"
        fun blocker() = db.dao().targetPathChangeBlocker("t-1", prefix)
        fun item() = repo.uploadStore.itemsOf("job-i01").single()

        // 形态一：CREATE_NEW 响应丢失（partCreationPending=true，partFileId 仍为空）。
        repo.uploadStore.save(item().copy(partCreationPending = true))
        assertTrue("residue record must hold the target reference", repo.deleteTarget("t-1") is VaultResult.Rejected)
        assertNotNull("the path-change blocker must see partCreationPending", blocker())
        // 形态二：历史无归属远端残留清单（unownedParts 非空）。
        repo.uploadStore.save(item().copy(partCreationPending = false,
            unownedParts = listOf(RemotePartResidue(".sd-ui-i01-0.part", repo.uploadStore.targetSnapshot("t-1")!!))))
        assertTrue("unowned-part residue must hold the target reference too",
            repo.deleteTarget("t-1") is VaultResult.Rejected)
        assertNotNull(blocker())
        // 撤回形态（清空残留记录）后引用释放，目标可删。
        repo.uploadStore.save(item().copy(partCreationPending = false, unownedParts = emptyList()))
        assertNull("cleared residue releases the blocker", blocker())
        assertTrue(repo.deleteTarget("t-1") is VaultResult.Success)
        db.close()
    }

    /** 真实恢复闭环：lost rename ACK → FAILED+RENAME_ISSUED → retry 重取 lease →
     *  UploadCommitter.recoverAfterRenameIssued 用远端 fileId+readBack fingerprint 证明归属 → saveReceipt
     *  落 COMMITTED_TIME_UNKNOWN（uploadedAt 不可证，永不自动清理）→ 终态后 target 可删。 */
    @Test fun `lost-ACK rename retry proves ownership and lands COMMITTED_TIME_UNKNOWN`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "p1")
        val q = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), Clock.fixed(now, ZoneOffset.UTC))
        val jobId = (q.createJob(listOf(p1.id), "t-1", gesture) as VaultResult.Success).value
        q.runJob(jobId) // Manual trigger pumps
        val itemId = repo.uploadStore.itemsOf(jobId).single().id
        val succeeded = repo.uploadStore.itemsOf(jobId).single()
        assertEquals(ItemState.SUCCEEDED, succeeded.state)

        // Re-wind to the crash shape: the remote rename HAS happened (the fake per-job remote keeps the
        // final name with our part's fileId), but the ack/receipt write was lost — item FAILED+RENAME_ISSUED
        // with staged bytes and partFileId intact, receipt gone, photo back to ACTIVE, lease released.
        db.dao().deleteReceipt(itemId)
        val archived = db.dao().photo(p1.id)!!
        db.dao().updatePhoto(archived.copy(libraryState = "ACTIVE", archivedAt = null, uploadedAt = null, deletedAt = null))
        db.dao().updateUpload(db.dao().upload(itemId)!!.copy(state = "FAILED", phase = "RENAME_ISSUED"))
        assertNull(db.dao().receipt(itemId))
        assertTrue(repo.hardDeletePhoto(p1.id, db.dao().photo(p1.id)!!.revision) is VaultResult.Rejected)

        // Real retry: re-acquire the lease, re-run the ownership proof against the SAME per-job remote.
        assertTrue(q.retry(listOf(itemId)) is VaultResult.Success)
        val after = repo.uploadStore.itemsOf(jobId).single()
        assertEquals("ownership proven by fileId+content, but the success instant is unprovable",
            ItemState.COMMITTED_TIME_UNKNOWN, after.state)
        assertEquals(CommitPhase.COMMITTED, after.phase)
        val receipt = db.dao().receipt(itemId)
        assertNotNull("saveReceipt must have landed the durable success record", receipt)
        assertNull("UNKNOWN time state: no auto cleanup", receipt!!.uploadedAt)
        assertEquals("UNKNOWN", receipt.timeState)
        assertEquals("ARCHIVED", db.dao().photo(p1.id)!!.libraryState)
        assertNotNull("upload success logically deletes (2026-11 decision)", db.dao().photo(p1.id)!!.deletedAt)
        assertNull("terminal item releases the UPLOAD lease", db.dao().lease(p1.id))
        assertTrue(repo.hardDeletePhoto(p1.id, db.dao().photo(p1.id)!!.revision) is VaultResult.Rejected)
        assertTrue(repo.cleanupExpired(now) is VaultResult.Success)
        assertEquals("ARCHIVED", db.dao().photo(p1.id)!!.libraryState)
        assertTrue(p1.original.file.exists())

        // Full receipt + terminal job → the target delete protection lifts for real (not by a manual phase write).
        assertTrue(repo.deleteTarget("t-1") is VaultResult.Success)
        db.close()
    }

    // ---- 入队/删除 TOCTOU：createJobTxn 事务内重验 ----

    @Test fun `createJobTxn rejects a snapshot whose target was deleted meanwhile`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "p1"); val p2 = import(repo, "p2")
        val snapshot = repo.uploadStore.targetSnapshot("t-1")!!
        // Interleave: the job's rows go terminal and the target is deleted BEFORE the txn re-check.
        repo.uploadStore.createJobTxn("job-t1", "t-1", snapshot, now, listOf(newItem("ui-t1", p1.id, repo)))
        repo.uploadStore.save(repo.uploadStore.itemsOf("job-t1").single().copy(state = ItemState.FAILED))
        assertTrue(repo.deleteTarget("t-1") is VaultResult.Success)
        var rejected = false
        try { repo.uploadStore.createJobTxn("job-t2", "t-1", snapshot, now, listOf(newItem("ui-t2", p2.id, repo, frozen = snapshot))) }
        catch (e: IllegalArgumentException) { rejected = true }
        assertTrue("enqueue after target delete must be rejected inside the txn", rejected)
        assertNull("no orphan job row may be persisted", db.dao().job("job-t2"))
        db.close()
    }

    @Test fun `createJobTxn rejects a snapshot whose target identity was edited meanwhile`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "p1")
        val snapshot = repo.uploadStore.targetSnapshot("t-1")!! // frozen against "photos/shutter"
        assertTrue(repo.saveTarget(Target("t-1", "srv-1", "photos", "moved", "NAS photos")) is VaultResult.Success)
        var rejected = false
        try { repo.uploadStore.createJobTxn("job-t3", "t-1", snapshot, now, listOf(newItem("ui-t3", p1.id, repo, frozen = snapshot))) }
        catch (e: IllegalStateException) { rejected = true }
        assertTrue("stale frozen identity must be rejected inside the txn", rejected)
        assertNull(db.dao().job("job-t3"))
        db.close()
    }

    // ---- 旧格式回执（无端点）保守阻删 server；完整回执不阻 ----

    // ---- 2026-11-05 同目标合单：同一 targetId 有未结任务时追加，不新建 job ----

    @Test fun `queue createJob appends to the existing open job of the same target`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "p1"); val p2 = import(repo, "p2")
        val q = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), oldClock)
        val first = (q.createJob(listOf(p1.id), "t-1", gesture) as VaultResult.Success).value
        // 未结（QUEUED）→ 第二次入队必须合入同一 job，且沿用该 job 的冻结快照。
        val second = (q.createJob(listOf(p2.id), "t-1", gesture) as VaultResult.Success).value
        assertEquals("同目标未完成任务应追加而非新建", first, second)
        val items = repo.uploadStore.itemsOf(first)
        // upload_item 行按 id 排序（UUID），顺序不作断言，只断言成员与冻结快照。
        assertEquals(setOf(p1.id, p2.id), items.map { it.photoId }.toSet())
        assertEquals(repo.uploadStore.targetSnapshot("t-1"), items.last().target)
        assertEquals(1, db.dao().jobRows().size)
        db.close()
    }

    @Test fun `queue createJob builds a new job after the previous one fully settled`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "p1"); val p2 = import(repo, "p2")
        val q = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), oldClock)
        val first = (q.createJob(listOf(p1.id), "t-1", gesture) as VaultResult.Success).value
        // 全部结清（SKIPPED 允许 staged=null，SUCCEEDED 会触发 staged digest 约束）→ appendToJobTxn
        // 拒绝，openJobIdForTarget 为空，必须新建 job。
        repo.uploadStore.save(repo.uploadStore.itemsOf(first).single().copy(state = ItemState.SKIPPED))
        assertNull(repo.uploadStore.openJobIdForTarget("t-1"))
        assertFalse(repo.uploadStore.appendToJobTxn(first, "t-1", listOf(newItem("ui-app", p2.id, repo))))
        assertNull("结清后的追加不得落任何行", db.dao().upload("ui-app"))
        val second = (q.createJob(listOf(p2.id), "t-1", gesture) as VaultResult.Success).value
        assertTrue("结清后应新建任务", first != second)
        db.close()
    }

    @Test fun `legacy endpoint-less receipt blocks server delete while a full receipt does not`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "p1")
        val q = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), oldClock)
        val jobId = (q.createJob(listOf(p1.id), "t-1", gesture) as VaultResult.Success).value
        q.runJob(jobId) // Manual trigger pumps
        assertEquals(ItemState.SUCCEEDED, repo.uploadStore.itemsOf(jobId).single().state)
        val receipt = db.dao().receipts().single()
        assertEquals("modern receipt must be endpoint-frozen (8 fields)", 8, receipt.targetSnapshot.split("|").size)
        // Job terminal, target deleted → the full self-describing receipt does NOT block the server delete.
        assertTrue(repo.deleteTarget("t-1") is VaultResult.Success)
        assertTrue("full receipt must not block deleteServer", repo.deleteServer("srv-1") is VaultResult.Success)
        db.close()
    }

    @Test fun `rewriting the receipt snapshot to the legacy form blocks server delete`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "p1")
        val q = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), oldClock)
        val jobId = (q.createJob(listOf(p1.id), "t-1", gesture) as VaultResult.Success).value
        q.runJob(jobId) // Manual trigger pumps
        val itemId = repo.uploadStore.itemsOf(jobId).single().id
        assertTrue(repo.deleteTarget("t-1") is VaultResult.Success)
        // Force the legacy 4-field shape (endpoint lost): the server row is the only id→endpoint mapping.
        // Receipts are trigger-immutable, so the rewrite goes delete + re-insert (proof fields unchanged).
        val receipt = db.dao().receipt(itemId)!!
        db.dao().deleteReceipt(itemId)
        db.dao().insertReceipt(receipt.copy(targetSnapshot = "srv-1|photos|shutter|3"))
        assertTrue("legacy endpoint-less receipt must conservatively block deleteServer",
            repo.deleteServer("srv-1") is VaultResult.Rejected)
        db.close()
    }

    // ---- 2026-11-03：漂移的 RECONCILIATION_REQUIRED 直接"跳过" = 显式人工决议收尾 ----
    // 旧缺陷形状：漂移分支只 copy(state=SKIPPED, note=…) 不复位 phase、不删 staged → SKIPPED+
    // RENAME_ISSUED 死行：hardDeletePhoto 被 phase 闸挡死（照片永远不可删）、新出口只收 FAILED、
    // retry 不收 SKIPPED。修复后跳过与 abandonDriftedRenameIssued 同语义：删 staged、phase 复位
    // NONE、释放 lease、不调远端。staged 走真实 writeStaged（VaultConstraints 触发器要求
    // RECONCILIATION_REQUIRED 行携带完整 digest：64-hex sha256 + length>=1 + 8-hex crc32）。

    @Test fun `drifted abandonReconcile settles the row SKIPPED with phase NONE and unblocks the photo`() = runTest {
        val (db, repo, filesDir) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "p1")
        val q = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), Clock.fixed(now, ZoneOffset.UTC))
        val jobId = "job-p13"
        repo.uploadStore.createJobTxn(jobId, "t-1", repo.uploadStore.targetSnapshot("t-1")!!, now,
            listOf(newItem("ui-p13", p1.id, repo)))
        // Crash shape: verified part, rename issued, reconciliation pending, staged bytes + partFileId intact.
        val digest = repo.uploadStore.writeStaged("up-ui-p13.jpg", jpeg)
        val queued = repo.uploadStore.itemsOf(jobId).single()
        val reconciling = queued.copy(
            attemptTarget = queued.target,
            state = ItemState.RECONCILIATION_REQUIRED, phase = CommitPhase.RENAME_ISSUED,
            attempt = 1, partFileId = "fid-p13", staged = StagedJpeg("up-ui-p13.jpg", Fingerprint(digest.sha256, digest.length), Digests.crc32Hex(jpeg)),
        )
        repo.uploadStore.save(reconciling)
        assertNotNull("staged file must exist before the abandon", repo.uploadStore.stagedBytes("up-ui-p13.jpg"))

        // Config drift AFTER the frozen snapshot (host edit bumps configVersion 1→2).
        assertTrue(repo.saveServer(Server("srv-1", "NAS", "nas-b.local", username = "u")) is VaultResult.Success)

        // The dead-row shape the old implementation left behind must not be creatable via the button:
        // pre-fix this was SKIPPED+RENAME_ISSUED which both gates below reject forever.
        assertTrue("RECONCILIATION_REQUIRED+RENAME_ISSUED must block the photo delete",
            repo.hardDeletePhoto(p1.id, db.dao().photo(p1.id)!!.revision) is VaultResult.Rejected)
        assertTrue("active item must hold the target reference", repo.deleteTarget("t-1") is VaultResult.Rejected)

        val outcome = q.abandonReconcile("ui-p13", gesture)
        assertTrue("abandonReconcile: $outcome", outcome is VaultResult.Success)
        val settled = repo.uploadStore.itemsOf(jobId).single()
        assertEquals(ItemState.SKIPPED, settled.state)
        assertEquals("manual resolution must reset the phase so no dead RENAME_ISSUED row survives",
            CommitPhase.NONE, settled.phase)
        assertTrue("the note must tell the user about the possible remote residue",
            settled.note.orEmpty().contains("远端可能残留"))
        assertNull("staged bytes must be deleted by the manual resolution", repo.uploadStore.stagedBytes("up-ui-p13.jpg"))
        assertNull("the UPLOAD lease must be released", db.dao().lease(p1.id))

        // Real unblock: the photo delete gate (state+phase predicate over uploadsOfPhoto) now passes.
        assertTrue("SKIPPED+NONE must lift the photo delete block",
            repo.hardDeletePhoto(p1.id, db.dao().photo(p1.id)!!.revision) is VaultResult.Success)
        assertNull(db.dao().photo(p1.id)); assertFalse(p1.original.file.exists())
        assertTrue("terminal item releases the config reference", repo.deleteTarget("t-1") is VaultResult.Success)
        db.close()
    }

    /** **未漂移**（配置保持不变）的历史 SKIPPED+RENAME_ISSUED 死行——出口同样收尾
     *  并解锁照片删除；不编辑服务器配置。先释放 lease，证明删除被拒的成因是 phase 谓词本身。 */
    @Test fun `undrifted historical SKIPPED plus RENAME_ISSUED row settles via the outlet`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "p1")
        val q = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), Clock.fixed(now, ZoneOffset.UTC))
        val jobId = "job-p13u"
        repo.uploadStore.createJobTxn(jobId, "t-1", repo.uploadStore.targetSnapshot("t-1")!!, now,
            listOf(newItem("ui-p13u", p1.id, repo)))
        val digest = repo.uploadStore.writeStaged("up-ui-p13u.jpg", jpeg)
        repo.uploadStore.save(repo.uploadStore.itemsOf(jobId).single().copy(
            state = ItemState.SKIPPED, phase = CommitPhase.RENAME_ISSUED, attempt = 1,
            partFileId = "fid-p13u", staged = StagedJpeg("up-ui-p13u.jpg", Fingerprint(digest.sha256, digest.length), Digests.crc32Hex(jpeg)),
        ))
        repo.uploadStore.releaseUploadLease(repo.uploadStore.load("ui-p13u")) // lease-free dead row: any remaining block must be the phase
        assertTrue("undrifted historical dead row still blocks the photo delete (phase predicate)",
            repo.hardDeletePhoto(p1.id, db.dao().photo(p1.id)!!.revision) is VaultResult.Rejected)

        val outcome = q.abandonDriftedRenameIssued("ui-p13u", gesture)
        assertTrue("undrifted SKIPPED+RENAME_ISSUED must settle: $outcome", outcome is VaultResult.Success)
        val settled = repo.uploadStore.itemsOf(jobId).single()
        assertEquals(ItemState.SKIPPED, settled.state)
        assertEquals(CommitPhase.NONE, settled.phase)
        assertTrue("manual-check warning stays", settled.note.orEmpty().contains("人工核对"))
        assertFalse("undrifted row must not be told the config changed", settled.note.orEmpty().contains("配置已变更"))
        assertNull(repo.uploadStore.stagedBytes("up-ui-p13u.jpg"))
        assertTrue("settled undrifted row must lift the photo delete block",
            repo.hardDeletePhoto(p1.id, db.dao().photo(p1.id)!!.revision) is VaultResult.Success)
        db.close()
    }

    /** 历史遗留：修复前生成的 SKIPPED+RENAME_ISSUED 死行（漂移）由放宽后的
     *  abandonDriftedRenameIssued 出口收尾——同一行不靠重装/手改数据库即可结案。 */
    @Test fun `historical drifted SKIPPED plus RENAME_ISSUED row settles via abandonDriftedRenameIssued`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "p1")
        val q = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), Clock.fixed(now, ZoneOffset.UTC))
        val jobId = "job-p13h"
        repo.uploadStore.createJobTxn(jobId, "t-1", repo.uploadStore.targetSnapshot("t-1")!!, now,
            listOf(newItem("ui-p13h", p1.id, repo)))
        // The exact shape the pre-fix abandonReconcile used to write: SKIPPED but phase never reset.
        val digest = repo.uploadStore.writeStaged("up-ui-p13h.jpg", jpeg)
        repo.uploadStore.save(repo.uploadStore.itemsOf(jobId).single().copy(
            state = ItemState.SKIPPED, phase = CommitPhase.RENAME_ISSUED, attempt = 1,
            partFileId = "fid-p13h", staged = StagedJpeg("up-ui-p13h.jpg", Fingerprint(digest.sha256, digest.length), Digests.crc32Hex(jpeg)),
        ))
        assertTrue(repo.saveServer(Server("srv-1", "NAS", "nas-b.local", username = "u")) is VaultResult.Success)
        assertTrue("historical dead row still blocks the photo delete",
            repo.hardDeletePhoto(p1.id, db.dao().photo(p1.id)!!.revision) is VaultResult.Rejected)

        val outcome = q.abandonDriftedRenameIssued("ui-p13h", gesture)
        assertTrue("abandonDriftedRenameIssued: $outcome", outcome is VaultResult.Success)
        val settled = repo.uploadStore.itemsOf(jobId).single()
        assertEquals(ItemState.SKIPPED, settled.state)
        assertEquals(CommitPhase.NONE, settled.phase)
        assertNull(repo.uploadStore.stagedBytes("up-ui-p13h.jpg"))
        assertNull(db.dao().lease(p1.id))
        assertTrue("settled historical row must lift the photo delete block",
            repo.hardDeletePhoto(p1.id, db.dao().photo(p1.id)!!.revision) is VaultResult.Success)
        db.close()
    }

    /** Store-level single-item helper for the delete-protection tests (no pump involved). The item's
     *  target snapshot is the CURRENT t-1 row — pass [frozen] to reuse an earlier frozen snapshot. */
    private fun newItem(id: String, photoId: String, repo: VaultRepository, frozen: TargetSnapshot? = null): UploadItem {
        val cand = repo.uploadStore.validateCandidates(listOf(photoId))!!.single()
        val snapshot = frozen ?: repo.uploadStore.targetSnapshot("t-1")!!
        return UploadItem(
            id = id, photoId = photoId, photoRevision = cand.revision, target = snapshot,
            plannedName = cand.plannedName, finalOutputName = cand.plannedName, staged = null,
            state = ItemState.QUEUED, phase = CommitPhase.NONE, attempt = 0, partFileId = null,
            crcRenamed = false, conflictSeen = null, replaceUnsupported = false, note = null,
        )
    }

    // ---- 2026-11-04：settleInFlightSourceDeletesOnStartup（方案 a 启动静默收尾）----

    /** 在途 + 自有 SOURCE_DELETE_UI lease（prepare 后进程死的形状）：终态 UNAVAILABLE、
     *  requestInFlight 清除、lease 经 token+holder CAS 释放。 */
    @Test fun `startup settle releases own in-flight lease and books UNAVAILABLE`() = runTest {
        val (db, repo, _) = openRepo()
        val photo = import(repo, "settle-a")
        // Prepare 独占 lease 即可——settle 走自己的收尾路径，token 无需引用。
        repo.prepareSourceDelete(setOf(photo.id), matchingSource)
        repo.settleInFlightSourceDeletesOnStartup()
        val row = db.dao().imported(photo.id)!!
        assertEquals("UNAVAILABLE", row.deleteState)
        assertFalse(row.requestInFlight)
        assertNull("own SOURCE_DELETE_UI lease must be released via the checked path", db.dao().lease(photo.id))
        db.close()
    }

    /** 防御分支测试：requestInFlight=true 但 lease 已不在——真实
     *  onLaunched 收尾（releaseSourceRequest）会同事务清 requestInFlight 并落 UNAVAILABLE，
     *  不产生这种形状；本用例手工造出该状态只验证 settle 对它的防御行为（只补终态、不崩溃）。 */
    @Test fun `startup settle back-fills terminal state when the lease is already gone`() = runTest {
        val (db, repo, _) = openRepo()
        val photo = import(repo, "settle-b")
        val token = (repo.prepareSourceDelete(setOf(photo.id), matchingSource) as VaultResult.Success).value.token
        // Model post-launch process death: onLaunched already released the lease, requestInFlight residue only.
        leaveInFlightResidue(db, photo.id, token)
        repo.settleInFlightSourceDeletesOnStartup()
        val row = db.dao().imported(photo.id)!!
        assertEquals("UNAVAILABLE", row.deleteState)
        assertFalse(row.requestInFlight)
        db.close()
    }

    /** 他人持有 lease（holder 不同）：不动 lease，但 requestInFlight 残留仍补终态。 */
    @Test fun `startup settle never touches a foreign holder lease`() = runTest {
        val (db, repo, _) = openRepo()
        val photo = import(repo, "settle-c")
        val token = (repo.prepareSourceDelete(setOf(photo.id), matchingSource) as VaultResult.Success).value.token
        // Swap the holder to a foreign one (clear in-flight first: source_lease_protect forbids releasing mid-flight).
        val row = db.dao().imported(photo.id)!!
        db.dao().updateImport(row.copy(requestInFlight = false))
        val epoch = db.dao().lease(photo.id)!!.epoch
        db.dao().releaseLease(photo.id, token, epoch)
        db.dao().insertLease(LeaseRow(photo.id, "SOURCE_DELETE_UI", "someone-else", epoch, System.currentTimeMillis()))
        db.dao().updateImport(row.copy(requestInFlight = true))
        repo.settleInFlightSourceDeletesOnStartup()
        val settled = db.dao().imported(photo.id)!!
        assertEquals("UNAVAILABLE", settled.deleteState)
        assertFalse(settled.requestInFlight)
        assertEquals("someone-else", db.dao().lease(photo.id)!!.holderRef)
        db.close()
    }

    /** 旧 completeSourceDelete 残留：PENDING_REQUEST 且 requestInFlight=false、
     *  无 lease 的行在新流程下无任何出口——settle 一并终态记 UNAVAILABLE。 */
    @Test fun `startup settle finishes stale PENDING_REQUEST rows with requestInFlight false`() = runTest {
        val (db, repo, _) = openRepo()
        val photo = import(repo, "settle-stale")
        val row = db.dao().imported(photo.id)!!
        db.dao().updateImport(row.copy(deleteState = "PENDING_REQUEST", requestInFlight = false))
        repo.settleInFlightSourceDeletesOnStartup()
        assertEquals("UNAVAILABLE", db.dao().imported(photo.id)!!.deleteState)
        assertFalse(db.dao().imported(photo.id)!!.requestInFlight)
        db.close()
    }

    /** 幂等：收尾后再跑一次无任何变化（无在途行）。 */
    @Test fun `startup settle is idempotent`() = runTest {
        val (db, repo, _) = openRepo()
        val photo = import(repo, "settle-d")
        repo.prepareSourceDelete(setOf(photo.id), matchingSource)
        repo.settleInFlightSourceDeletesOnStartup()
        val afterFirst = db.dao().imported(photo.id)!!
        repo.settleInFlightSourceDeletesOnStartup()
        assertEquals(afterFirst, db.dao().imported(photo.id))
        assertNull(db.dao().lease(photo.id))
        db.close()
    }

    // ---- 2026-11-04：backfillImportTimeOnStartup（导入时刻回填旧数据）----

    /** 直接造一张 NeedsUserTime 时代的旧照片（captureWall=null、未定名），不经过 importCopy。 */
    private fun seedLegacyPhoto(db: VaultDatabase, id: String, importedAtMillis: Long, libraryState: String = "ACTIVE") {
        // asset_valid trigger: ORIGINAL kind, 64-hex sha256, positive dims/length, orientation 1..8.
        val sha = "ab".repeat(32)
        val photo = PhotoRow(id = id, originalAssetId = "asset-$id", originalName = "IMG_$id.jpg",
            sourceIdentity = "content://media/legacy-$id", importedAt = importedAtMillis, libraryState = libraryState)
        db.dao().insertPhoto(photo)
        db.dao().insertAsset(AssetRow("asset-$id", id, "ORIGINAL", "image/jpeg", 64, 48, 1, sha, 64))
        db.dao().insertImport(ImportRow(id, "content://media/legacy-$id", SourceEvidence.UNVERIFIED.name, sha, 64))
    }

    /** source_lease_protect 触发器禁止在 requestInFlight 时释放 lease——经"先清 in-flight 再
     *  恢复残留"的顺序手工造出崩溃残留形状（lease 已释放、requestInFlight 仍为 true）。 */
    private fun leaveInFlightResidue(db: VaultDatabase, photoId: String, token: String) {
        val row = db.dao().imported(photoId)!!
        db.dao().updateImport(row.copy(requestInFlight = false))
        db.dao().releaseLease(photoId, token, db.dao().lease(photoId)!!.epoch)
        db.dao().updateImport(row.copy(requestInFlight = true))
    }

    @Test fun `startup backfill books import time and allocates the name for legacy un-named photos`() = runTest {
        val (db, repo, _) = openRepo()
        seedLegacyPhoto(db, "legacy-1", Instant.parse("2026-10-01T00:00:00.500Z").toEpochMilli())
        repo.backfillImportTimeOnStartup()
        val row = db.dao().photo("legacy-1")!!
        assertNotNull("capture time must be back-filled", row.captureWall)
        assertEquals(TimeSource.IMPORT_TIME.name, row.captureSource)
        // whole-seconds contract: the sub-second .500 tail is truncated away
        assertEquals(0, java.time.LocalDateTime.parse(row.captureWall!!).nano)
        assertEquals(java.time.LocalDateTime.ofInstant(Instant.parse("2026-10-01T00:00:00Z"), java.time.ZoneId.systemDefault()), java.time.LocalDateTime.parse(row.captureWall))
        val name = db.dao().name("legacy-1")
        assertNotNull("the legacy photo must be named in the same sweep", name)
        assertEquals(1L, name!!.seq)
        // idempotent: second run changes nothing (no more captureWall==null rows)
        val before = db.dao().photo("legacy-1")!!
        repo.backfillImportTimeOnStartup()
        assertEquals(before, db.dao().photo("legacy-1"))
        assertEquals(name, db.dao().name("legacy-1"))
        db.close()
    }

    @Test fun `startup backfill skips archived photos open journals and already-timed photos`() = runTest {
        val (db, repo, _) = openRepo()
        seedLegacyPhoto(db, "legacy-arch", 1000L, libraryState = "ARCHIVED")
        seedLegacyPhoto(db, "legacy-open", 2000L)
        db.dao().insertJournal(JournalRow("legacy-journal", "legacy-open", "EDIT", 0, null, null, null))
        seedLegacyPhoto(db, "legacy-named", 3000L)
        val timedRow = db.dao().photo("legacy-named")!!
        db.dao().updatePhoto(timedRow.copy(captureWall = "2026-05-05T08:00", captureSource = TimeSource.EXIF_DATE_TIME_ORIGINAL.name))
        repo.backfillImportTimeOnStartup()
        assertNull("ARCHIVED rows are out of scope", db.dao().photo("legacy-arch")!!.captureWall)
        assertNull("open-journal rows belong to recovery, not the back-fill", db.dao().photo("legacy-open")!!.captureWall)
        assertNull(db.dao().name("legacy-open"))
        assertEquals("2026-05-05T08:00", db.dao().photo("legacy-named")!!.captureWall)
        db.close()
    }

    private fun highWaters(db: VaultDatabase): List<Pair<String, Long>> =
        db.openHelper.writableDatabase.query("SELECT bucket, highWater FROM name_high_water ORDER BY bucket").use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0) to c.getLong(1)) }
        }

    // 2026-11-04：成功上传后 job/item/回执被立即清除，历史展示行是唯一留痕；清除历史只删展示行。
    @Test fun `upload history records verified success survives cleanup and clear never touches core rows`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val done = import(repo, "hist-done"); val pending = import(repo, "hist-pending")
        val q = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), oldClock, immediateCleanup = true)
        val job = (q.createJob(listOf(done.id), "t-1", gesture) as VaultResult.Success).value
        assertTrue(repo.uploadStore.uploadHistory().isEmpty())
        assertTrue(q.runJob(job) is VaultResult.Success)
        // 2026-11-05 同目标合单：首个任务结清（成功即清）之后再建待上传任务，避免合入同一 job。
        val pendingJob = (q.createJob(listOf(pending.id), "t-1", gesture) as VaultResult.Success).value
        assertTrue(pendingJob != job)
        assertNull("job rows are physically cleaned after verified success", db.dao().job(job))
        val history = repo.uploadStore.uploadHistory()
        val entry = history.single()
        assertEquals(job, entry.jobId); assertEquals("NAS", entry.targetLabel)
        assertEquals("photos / shutter", entry.targetPath)
        assertEquals(1, entry.succeeded); assertEquals(1, entry.total); assertTrue(entry.allSucceeded)
        // 幂等：重复归档/sweep 不会重复计数。
        assertTrue(repo.sweepDeleteQueued() is VaultResult.Success)
        assertEquals(1, repo.uploadStore.uploadHistory().single().succeeded)

        val waterBefore = highWaters(db)
        assertTrue(waterBefore.isNotEmpty())
        repo.uploadStore.clearUploadHistory(listOf("no-such-job", job))
        assertTrue(repo.uploadStore.uploadHistory().isEmpty())
        assertEquals(0, db.dao().historyRowCount())
        // 清除既不动命名高水位，也不动未完成 job / item / lease / 其它照片。
        assertEquals(waterBefore, highWaters(db))
        assertNotNull(db.dao().job(pendingJob))
        assertEquals(ItemState.QUEUED, repo.uploadStore.itemsOf(pendingJob).single().state)
        assertNotNull(db.dao().lease(pending.id)); assertNotNull(db.dao().photo(pending.id))
        db.close()
    }

    @Test fun `upload history reports partial success and clearing a live job id is harmless`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "hist-p1"); val p2 = import(repo, "hist-p2")
        val q = queue(
            repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), Clock.fixed(now, ZoneOffset.UTC),
            renderFailures = mutableSetOf(p1.id), immediateCleanup = true,
        )
        val jobId = (q.createJob(listOf(p1.id, p2.id), "t-1", gesture) as VaultResult.Success).value
        q.runJob(jobId)
        val entry = repo.uploadStore.uploadHistory().single()
        assertEquals(jobId, entry.jobId); assertEquals(1, entry.succeeded); assertEquals(2, entry.total)
        assertFalse(entry.allSucceeded)
        assertEquals("v0.1.4: the render-failed item is recorded as a failed history row", 1, entry.failed)
        // 任务仍有失败项未决：job/item 行还在，且清除历史行不影响它。
        repo.uploadStore.clearUploadHistory(listOf(jobId))
        assertTrue(repo.uploadStore.uploadHistory().isEmpty())
        assertNotNull(db.dao().job(jobId))
        assertEquals(ItemState.FAILED, repo.uploadStore.itemsOf(jobId).single().state)
        db.close()
    }

    // v0.1.4：失败（无未决提交的 FAILED 终态）进历史；重试成功覆盖为成功；清除历史不影响队列里的失败项。
    @Test fun `failed upload enters history then retry success overwrites it and clear keeps the failed item`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "hist-f1")
        val failures = mutableSetOf(p1.id)
        val q = queue(
            repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), Clock.fixed(now, ZoneOffset.UTC),
            renderFailures = failures, immediateCleanup = true,
        )
        val jobId = (q.createJob(listOf(p1.id), "t-1", gesture) as VaultResult.Success).value
        q.runJob(jobId)
        val failedEntry = repo.uploadStore.uploadHistory().single()
        assertEquals(jobId, failedEntry.jobId); assertEquals(0, failedEntry.succeeded)
        assertEquals(1, failedEntry.failed); assertEquals(1, failedEntry.total)
        assertTrue(failedEntry.allFailed); assertFalse(failedEntry.allSucceeded)
        assertEquals("photos / shutter", failedEntry.targetPath)
        assertEquals("FAILED", db.dao().historyOutcome(repo.uploadStore.itemsOf(jobId).single().id))

        // 清除历史不影响队列里的失败项 / job / 命名高水位。
        val waterBefore = highWaters(db)
        repo.uploadStore.clearUploadHistory(listOf(jobId))
        assertTrue(repo.uploadStore.uploadHistory().isEmpty())
        assertEquals(ItemState.FAILED, repo.uploadStore.itemsOf(jobId).single().state)
        assertNotNull(db.dao().job(jobId)); assertEquals(waterBefore, highWaters(db))

        // 再次失败（重试仍失败）会重新记录；随后重试成功覆盖为成功，且成功行不被后续写入降级。
        val itemId = repo.uploadStore.itemsOf(jobId).single().id
        assertTrue(q.retry(listOf(itemId)) is VaultResult.Success)
        assertEquals(1, repo.uploadStore.uploadHistory().single().failed)
        failures.clear()
        assertTrue(q.retry(listOf(itemId)) is VaultResult.Success)
        val ok = repo.uploadStore.uploadHistory().single()
        assertEquals(1, ok.succeeded); assertEquals(0, ok.failed); assertTrue(ok.allSucceeded)
        assertEquals("photos / shutter", ok.targetPath)
        assertEquals("SUCCESS", db.dao().historyOutcome(itemId))
        assertEquals(1, db.dao().historyRowCount())
        db.close()
    }

    @Test fun `failed history row never overwrites a success row and unsend removes the failed row`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "hist-g1")
        val q = queue(
            repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), Clock.fixed(now, ZoneOffset.UTC),
            renderFailures = mutableSetOf(p1.id), immediateCleanup = true,
        )
        val jobId = (q.createJob(listOf(p1.id), "t-1", gesture) as VaultResult.Success).value
        q.runJob(jobId)
        val item = repo.uploadStore.itemsOf(jobId).single()
        assertEquals("FAILED", db.dao().historyOutcome(item.id))
        // 拆回（SKIPPED）撤销该项的失败历史行。
        assertTrue(q.unsend(listOf(p1.id), gesture) is VaultResult.Success)
        assertNull(db.dao().historyOutcome(item.id))
        val claimed = repo.uploadStore.claimUpload(repo.uploadStore.load(item.id))!!
        // 成功行存在时，再次 FAILED 保存不得覆盖。
        db.dao().upsertSuccessHistory(HistoryRow(item.id, jobId, "NAS", 0L, 1, 5L))
        val failed = repo.uploadStore.save(claimed.copy(state = ItemState.FAILED))
        assertEquals("SUCCESS", db.dao().historyOutcome(item.id))
        // FAILED+RENAME_ISSUED 是未决提交，不记失败历史。
        db.dao().deleteHistoryOfJobs(listOf(jobId))
        repo.uploadStore.save(failed.copy(state = ItemState.FAILED, phase = CommitPhase.RENAME_ISSUED))
        assertNull(db.dao().historyOutcome(item.id))
        db.close()
    }

    // v0.1.4：离开"已定论失败"（→ RENAME_ISSUED 未决 / 重试后 COMMITTED_TIME_UNKNOWN）必须清除旧失败行；
    // COMMITTED_TIME_UNKNOWN 无 uploadedAt、不写成功行，否则旧失败行会残留。成功行（outcome=SUCCESS）不被误删。
    @Test fun `leaving FAILED via RENAME_ISSUED or COMMITTED_TIME_UNKNOWN clears the stale failed history row`() = runTest {
        val (db, repo, _) = openRepo(); seedTarget(repo)
        val p1 = import(repo, "hist-h1")
        val q = queue(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), Clock.fixed(now, ZoneOffset.UTC))
        val jobId = (q.createJob(listOf(p1.id), "t-1", gesture) as VaultResult.Success).value
        q.runJob(jobId)
        val itemId = repo.uploadStore.itemsOf(jobId).single().id
        assertEquals(ItemState.SUCCEEDED, repo.uploadStore.itemsOf(jobId).single().state)
        assertEquals("SUCCESS", db.dao().historyOutcome(itemId))

        // 倒回崩溃形态（同 lost-ACK 用例）：回执丢失、照片回 ACTIVE、历史清空，再制造一条已定论的失败行。
        db.dao().deleteReceipt(itemId)
        db.dao().updatePhoto(db.dao().photo(p1.id)!!.copy(libraryState = "ACTIVE", archivedAt = null, uploadedAt = null, deletedAt = null))
        db.dao().deleteHistoryOfJobs(listOf(jobId))
        db.dao().updateUpload(db.dao().upload(itemId)!!.copy(state = "FAILED", phase = "NONE"))
        val claimed = repo.uploadStore.claimUpload(repo.uploadStore.load(itemId))!!
        val failed = repo.uploadStore.save(claimed)
        assertEquals("FAILED", db.dao().historyOutcome(itemId))

        // FAILED → FAILED+RENAME_ISSUED（提交未决）：失败行消失。
        repo.uploadStore.save(repo.uploadStore.load(failed.id).copy(phase = CommitPhase.RENAME_ISSUED))
        assertNull(db.dao().historyOutcome(itemId))

        // 成功行不被这条路径误删：同 itemId 有 SUCCESS 行时再保存 FAILED+RENAME_ISSUED，成功行仍在。
        db.dao().upsertSuccessHistory(HistoryRow(itemId, jobId, "NAS", 0L, 1, 5L))
        repo.uploadStore.save(repo.uploadStore.load(failed.id).copy(phase = CommitPhase.RENAME_ISSUED))
        assertEquals("SUCCESS", db.dao().historyOutcome(itemId))
        db.dao().deleteHistoryOfJobs(listOf(jobId))

        // 重新种一条旧失败行，再走真实 retry → 所有权证明 → COMMITTED_TIME_UNKNOWN（uploadedAt 未知，不写成功行）。
        db.dao().insertHistory(HistoryRow(itemId, jobId, "NAS", 0L, 1, 5L, "FAILED"))
        assertEquals("FAILED", db.dao().historyOutcome(itemId))
        assertTrue(q.retry(listOf(itemId)) is VaultResult.Success)
        assertEquals(ItemState.COMMITTED_TIME_UNKNOWN, repo.uploadStore.itemsOf(jobId).single().state)
        assertNull("stale FAILED row must be gone; no success row for unknown time", db.dao().historyOutcome(itemId))
        assertTrue(repo.uploadStore.uploadHistory().isEmpty())
        db.close()
    }

    @Test fun `startup backfill numbers same-second imports by ascending importedAt`() = runTest {
        val (db, repo, _) = openRepo()
        // Same whole second (differing millis), later row imported second → seq order follows importedAt.
        seedLegacyPhoto(db, "legacy-late", Instant.parse("2026-10-01T00:00:00.900Z").toEpochMilli())
        seedLegacyPhoto(db, "legacy-early", Instant.parse("2026-10-01T00:00:00.100Z").toEpochMilli())
        repo.backfillImportTimeOnStartup()
        val early = db.dao().name("legacy-early")!!
        val late = db.dao().name("legacy-late")!!
        assertEquals(1L, early.seq)
        assertEquals(2L, late.seq)
        assertEquals(early.bucket, late.bucket)
        db.close()
    }
    private suspend fun withDatabase(db: VaultDatabase, block: suspend (VaultDatabase) -> Unit) {
        try { block(db) } finally { db.close() }
    }

    @Test fun `short stage writes finish and a stalled write keeps the original and issues no receipt`() = runTest {
        var stall = true
        var chunks = 0
        val (db, repo, _) = openRepo { dir ->
            object : PrivateVaultFiles(dir) {
                override fun writeUploadChunk(channel: java.nio.channels.FileChannel, buffer: java.nio.ByteBuffer): Int {
                    chunks++
                    if (stall && chunks > 1) return 0
                    val limit = buffer.limit()
                    buffer.limit(minOf(limit, buffer.position() + 3))
                    return try { super.writeUploadChunk(channel, buffer) } finally { buffer.limit(limit) }
                }
            }
        }
        withDatabase(db) { _ ->
            seedTarget(repo)
            val photo = import(repo, "short")
            val queue = queue(repo, this, oldClock)
            val job = (queue.createJob(listOf(photo.id), "t-1", gesture) as VaultResult.Success).value
            queue.runJob(job)
            val failed = repo.uploadStore.itemsOf(job).single()
            assertEquals(ItemState.FAILED, failed.state)
            assertTrue(failed.stagePending)
            assertEquals(2, chunks)
            assertNull(db.dao().receipt(failed.id))
            assertTrue(photo.original.file.readBytes().contentEquals(jpeg))
            stall = false
            queue.retry(listOf(failed.id))
            val receipt = db.dao().receipt(failed.id)!!
            assertEquals(fingerprint.sha256, receipt.sha256)
            assertEquals(fingerprint.length, receipt.length)
            assertNull(repo.uploadStore.stagedBytes(failed.staged!!.localName))
            assertTrue(chunks > 2)
        }
    }

    private enum class StageCrashPoint { CREATED, WRITING, SYNCED, PUBLISHING }
    private class StageCrash : Error("simulated process death")

    @Test fun `four staging crash points recover with a durable intent and no orphan files`() = runTest {
        for (point in StageCrashPoint.entries) {
            var crash = false
            val (db, repo, _) = openRepo { dir ->
                object : PrivateVaultFiles(dir) {
                    override fun beforeStep(step: PrivateFileStep) {
                        if (crash && ((point == StageCrashPoint.CREATED && step == PrivateFileStep.TEMP_WRITE) ||
                                (point == StageCrashPoint.SYNCED && step == PrivateFileStep.TEMP_HASH))) throw StageCrash()
                    }

                    override fun writeUploadChunk(channel: java.nio.channels.FileChannel, buffer: java.nio.ByteBuffer): Int {
                        if (crash && point == StageCrashPoint.WRITING) {
                            buffer.limit(buffer.position() + 3)
                            super.writeUploadChunk(channel, buffer)
                            throw StageCrash()
                        }
                        return super.writeUploadChunk(channel, buffer)
                    }
                }
            }
            withDatabase(db) { _ ->
                seedTarget(repo)
                val photo = import(repo, "stage-$point")
                val store = object : UploadQueueStore by repo.uploadStore {
                    override suspend fun cleanupSettledPhoto(photoId: String): Boolean = false
                    override fun save(item: UploadItem): UploadItem {
                        if (crash && point == StageCrashPoint.PUBLISHING && item.state == ItemState.STAGED &&
                            !item.stagePending) throw StageCrash()
                        return repo.uploadStore.save(item)
                    }
                }
                var renders = 0
                val remote = FakeRemoteTarget(bytesOf = { store.stagedBytes(it.localName)!! })
                fun engine() = SingleWriterUploadQueue(store, { remote },
                    { _, _ -> renders++; VaultResult.Success(jpeg) }, { true }, oldClock)
                val job = (engine().createJob(listOf(photo.id), "t-1", gesture) as VaultResult.Success).value
                crash = true
                assertTrue(runCatching { engine().runJob(job) }.exceptionOrNull() is StageCrash)
                val interrupted = store.itemsOf(job).single()
                assertTrue(interrupted.stagePending)
                val name = interrupted.staged!!.localName
                assertEquals(fingerprint, interrupted.staged!!.fingerprint)
                assertNull(db.dao().receipt(interrupted.id))
                assertTrue(photo.original.file.exists())
                crash = false
                assertTrue(engine().resumeAll() is VaultResult.Success)
                val settled = store.load(interrupted.id)
                val incomplete = point == StageCrashPoint.CREATED || point == StageCrashPoint.WRITING
                assertEquals(ItemState.SUCCEEDED, settled.state)
                assertFalse(settled.stagePending)
                assertEquals(if (incomplete) 2 else 1, renders)
                if (incomplete) {
                    assertTrue(name != settled.staged!!.localName)
                    assertNull(store.stagedBytes(name))
                } else assertEquals(name, settled.staged!!.localName)
                assertEquals(fingerprint.sha256, db.dao().receipt(settled.id)?.sha256)
            }
        }
    }

    @Test fun `Room fences stale phase and epoch writes and keeps mismatched receipt revisions out of cleanup`() = runTest {
        val (db, repo, _) = openRepo()
        withDatabase(db) { _ ->
            seedTarget(repo)
            val photo = import(repo, "epoch")
            val store = repo.uploadStore
            val deferredArchive = object : UploadQueueStore by store {
                override fun archiveAfterReceipt(receipt: cn.vectory.shutterdown.core.UploadReceipt) = Unit
            }
            val queue = SingleWriterUploadQueue(deferredArchive, {
                FakeRemoteTarget(bytesOf = { store.stagedBytes(it.localName)!! })
            }, { _, _ -> VaultResult.Success(jpeg) }, { true }, oldClock)
            val job = (queue.createJob(listOf(photo.id), "t-1", gesture) as VaultResult.Success).value
            val old = store.claimUpload(store.itemsOf(job).single())!!
            val newer = store.claimUpload(old)!!
            assertTrue(newer.leaseEpoch > old.leaseEpoch)
            assertTrue(runCatching { store.save(old.copy(state = ItemState.FAILED)) }.exceptionOrNull()
                is cn.vectory.shutterdown.core.UploadFencedException)
            store.releaseUploadLease(old)
            assertEquals(newer.leaseEpoch, db.dao().lease(photo.id)?.epoch)
            val updated = store.save(newer.copy(note = "journal advanced"))
            assertTrue(runCatching { store.save(newer.copy(note = "stale journal")) }.exceptionOrNull()
                is cn.vectory.shutterdown.core.UploadFencedException)
            assertTrue(runCatching { store.save(updated.copy(persistedPhase = CommitPhase.RENAME_ISSUED)) }.exceptionOrNull()
                is cn.vectory.shutterdown.core.UploadFencedException)
            queue.runJob(job)
            val committed = store.itemsOf(job).single()
            assertEquals(ItemState.SUCCEEDED, committed.state)
            val receipt = db.dao().receipt(committed.id)!!
            val row = db.dao().photo(photo.id)!!
            // Preserve the lease that would survive a process death between receipt and archive.
            val replacedEpoch = committed.leaseEpoch + 1
            db.dao().updatePhoto(row.copy(leaseEpoch = replacedEpoch))
            db.dao().insertLease(LeaseRow(photo.id, "UPLOAD", committed.id, replacedEpoch, now.toEpochMilli()))
            assertEquals(ReceiptSweepReport(0, 1), store.sweepUnarchivedReceipts())
            assertEquals("ACTIVE", db.dao().photo(photo.id)?.libraryState)
            db.dao().releaseLease(photo.id, committed.id, replacedEpoch)
            db.dao().updateUpload(db.dao().upload(committed.id)!!.copy(epoch = replacedEpoch))
            db.dao().insertLease(LeaseRow(photo.id, "UPLOAD", committed.id, replacedEpoch, now.toEpochMilli()))
            db.dao().updatePhoto(db.dao().photo(photo.id)!!.copy(revision = row.revision + 1))
            store.archiveAfterReceipt(cn.vectory.shutterdown.core.UploadReceipt(
                committed.id, photo.id, committed.photoRevision, committed.attemptTarget!!, receipt.outputName,
                fingerprint, Instant.ofEpochMilli(receipt.uploadedAt!!), replacedEpoch,
            ))
            assertEquals(ReceiptSweepReport(0, 1), store.sweepUnarchivedReceipts())
            assertEquals("ACTIVE", db.dao().photo(photo.id)?.libraryState)
            assertTrue(photo.original.file.readBytes().contentEquals(jpeg))
        }
    }

    @Test fun `actual attempt destination is durable across Room reopen and cleanup keeps legacy uncertainty`() = runTest {
        if (previousSyncer == null) previousSyncer = PrivateVaultFiles.directorySyncer
        PrivateVaultFiles.directorySyncer = {}
        val filesDir = tmp.newFolder()
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val path = File(filesDir, "attempt-location.db")
        fun open() = Room.databaseBuilder(context, VaultDatabase::class.java, path.path)
            .addMigrations(*VaultDatabase.ALL_MIGRATIONS.toTypedArray())
            .addCallback(VaultDatabase.constraints).allowMainThreadQueries().build()
        val files = PrivateVaultFiles(filesDir)
        val a = FakeRemoteTarget(bytesOf = { files.uploadStageBytes(it.localName)!! })
        val b = FakeRemoteTarget(bytesOf = { files.uploadStageBytes(it.localName)!! })
        val third = FakeRemoteTarget(bytesOf = { files.uploadStageBytes(it.localName)!! })
        var loseAck = false
        fun queue(repo: VaultRepository) = SingleWriterUploadQueue(
            object : UploadQueueStore by repo.uploadStore {
                override suspend fun cleanupSettledPhoto(photoId: String): Boolean = false
            }, {
                when (it.directory) {
                    "shutter" -> a
                    "changed" -> object : RemoteTargetPort by b {
                        override fun renameNoReplace(from: String, to: String, expectedPartFileId: String,
                            fingerprint: Fingerprint): RenameResult {
                            val result = b.renameNoReplace(from, to, expectedPartFileId, fingerprint)
                            if (loseAck && result == RenameResult.DONE) {
                                loseAck = false
                                throw java.io.IOException("lost acknowledgement")
                            }
                            return result
                        }
                    }
                    else -> third
                }
            },
            { _, _ -> VaultResult.Success(jpeg) }, { true }, oldClock,
        )
        lateinit var uploaded: UploadItem
        lateinit var lostAck: UploadItem
        lateinit var oldPart: UploadItem
        lateinit var legacyPart: UploadItem
        withDatabase(open()) { db ->
            val repo = VaultRepository(db, files)
            seedTarget(repo)
            val photo = import(repo, "destination")
            val q = queue(repo)
            val job = (q.createJob(listOf(photo.id), "t-1", gesture) as VaultResult.Success).value
            val original = db.dao().target("t-1")!!
            db.dao().updateTarget(original.copy(relativePath = "changed"))
            q.runJob(job)
            uploaded = repo.uploadStore.itemsOf(job).single()
            assertTrue(b.contains(uploaded.finalOutputName))
            assertFalse(a.contains(uploaded.finalOutputName))
            val second = import(repo, "ack-at-b")
            val secondJob = (q.createJob(listOf(second.id), "t-1", gesture) as VaultResult.Success).value
            loseAck = true
            q.runJob(secondJob)
            lostAck = repo.uploadStore.itemsOf(secondJob).single()
            assertEquals(CommitPhase.RENAME_ISSUED, lostAck.phase)
            assertNull(db.dao().receipt(lostAck.id))
            assertTrue(b.contains(lostAck.finalOutputName))
            db.dao().updateTarget(original)
            val photos = listOf(import(repo, "part-a"), import(repo, "legacy-a"))
            val cleanupJob = (q.createJob(photos.map { it.id }, "t-1", gesture) as VaultResult.Success).value
            val entries = repo.uploadStore.itemsOf(cleanupJob).associateBy { it.photoId }
            fun seedPart(item: UploadItem, located: Boolean): UploadItem {
                val name = "up-${item.id}.jpg"
                files.writeUploadStage(name, jpeg)
                val staged = StagedJpeg(name, fingerprint, Digests.crc32Hex(jpeg))
                val attempt = item.copy(attempt = 1, staged = staged, state = ItemState.FAILED,
                    phase = CommitPhase.PART_VERIFIED, attemptTarget = if (located) item.target else null)
                val remoteId = a.createExclusiveAndWrite(attempt.partName, staged)
                return repo.uploadStore.save(attempt.copy(partFileId = remoteId.fileId))
            }
            oldPart = seedPart(entries.getValue(photos[0].id), true)
            legacyPart = seedPart(entries.getValue(photos[1].id), false)
            db.dao().updateTarget(original.copy(relativePath = "third"))
        }
        withDatabase(open()) { db ->
            val repo = VaultRepository(db, files)
            assertEquals("changed", repo.uploadStore.load(uploaded.id).attemptTarget?.directory)
            assertEquals("changed", db.dao().receipt(uploaded.id)?.targetSnapshot?.split('|')?.get(2))
            val q = queue(repo)
            assertTrue(q.retry(listOf(lostAck.id)) is VaultResult.Success)
            assertEquals(ItemState.COMMITTED_TIME_UNKNOWN, repo.uploadStore.load(lostAck.id).state)
            assertEquals("changed", db.dao().receipt(lostAck.id)?.targetSnapshot?.split('|')?.get(2))
            assertFalse(third.contains(lostAck.finalOutputName))
            third.seed(oldPart.partName, jpeg)
            val result = q.unsend(listOf(oldPart.photoId, legacyPart.photoId), gesture) as VaultResult.Success
            assertFalse(a.contains(oldPart.partName))
            assertTrue(third.contains(oldPart.partName))
            assertTrue(a.contains(legacyPart.partName))
            assertEquals(listOf(legacyPart.partName), result.value.manualCleanupParts)
        }
    }

}
