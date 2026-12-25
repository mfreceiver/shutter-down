// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.storage

import androidx.room.Room
import cn.vectory.shutterdown.core.CommitPhase
import cn.vectory.shutterdown.core.ImportRequest
import cn.vectory.shutterdown.core.ImportedInspection
import cn.vectory.shutterdown.core.ItemState
import cn.vectory.shutterdown.core.PrivateAssetInspector
import cn.vectory.shutterdown.core.RawCaptureTags
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.Target
import cn.vectory.shutterdown.core.TargetSnapshot
import cn.vectory.shutterdown.core.UploadCandidate
import cn.vectory.shutterdown.core.UploadItem
import cn.vectory.shutterdown.core.VaultResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EnqueueConcurrencyTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: VaultDatabase
    private lateinit var repo: VaultRepository
    private lateinit var previousSyncer: (File) -> Unit
    private val dao get() = db.dao()
    private val store get() = repo.uploadStore
    private val server = Server("server", "NAS", "nas.local", username = "u")
    private val target = Target("target", server.id, "photos", "before", "Photos")
    private val inspector = PrivateAssetInspector {
        ImportedInspection("image/jpeg", 32, 24, 0, RawCaptureTags("2026:01:01 10:00:00", null, null))
    }

    @Before fun open() {
        previousSyncer = PrivateVaultFiles.directorySyncer
        PrivateVaultFiles.directorySyncer = { }
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), VaultDatabase::class.java)
            .addCallback(VaultDatabase.constraints)
            .allowMainThreadQueries()
            .build()
        repo = VaultRepository(db, PrivateVaultFiles(tmp.newFolder()))
    }

    @After fun close() {
        if (::db.isInitialized) db.close()
        if (::previousSyncer.isInitialized) PrivateVaultFiles.directorySyncer = previousSyncer
    }

    @Test fun `create rolls back when a photo revision changes`() = rejectedBatch(append = false) { edit(it) }
    @Test fun `append rolls back when a photo revision changes`() = rejectedBatch(append = true) { edit(it) }
    @Test fun `create rolls back when a photo becomes inactive`() = rejectedBatch(append = false) { deactivate(it) }
    @Test fun `append rolls back when a photo becomes inactive`() = rejectedBatch(append = true) { deactivate(it) }
    @Test fun `create rejects a target path changed after validation`() = rejectedBatch(append = false) { moveTarget() }
    @Test fun `append rejects a target path changed after validation`() = rejectedBatch(append = true) { moveTarget() }
    @Test fun `create rejects a newer server config after validation`() = rejectedBatch(append = false) { editServer() }
    @Test fun `append rejects a newer server config after validation`() = rejectedBatch(append = true) { editServer() }
    @Test fun `create rolls back when a competing writer takes a lease`() = rejectedBatch(append = false) { lease(it) }
    @Test fun `append rolls back when a competing writer takes a lease`() = rejectedBatch(append = true) { lease(it) }

    private fun rejectedBatch(append: Boolean, concurrentWrite: suspend (UploadCandidate) -> Unit) = runBlocking {
        assertTrue(repo.saveServer(server) is VaultResult.Success)
        assertTrue(repo.saveTarget(target) is VaultResult.Success)
        val snapshot = requireNotNull(store.targetSnapshot(target.id))
        val jobId = "job"
        if (append) {
            val existing = requireNotNull(store.validateCandidates(listOf(importPhoto("existing")))).single()
            store.createJobTxn(jobId, target.id, snapshot, Instant.EPOCH, listOf(item(existing, snapshot)))
            assertEquals(jobId, store.openJobIdForTarget(target.id))
        }
        val ids = listOf(importPhoto("first"), importPhoto("second"))
        val candidates = requireNotNull(store.validateCandidates(ids))
        val items = candidates.map { item(it, snapshot) }
        val originalJob = dao.job(jobId)
        val originalItems = dao.uploadsOfJob(jobId)
        val originalLeases = originalItems.map { dao.lease(it.photoId) }

        // A separate writer commits after candidate validation and before the enqueue transaction starts.
        // Put the affected photo last so checking it can force rollback of a previously inserted item.
        withContext(Dispatchers.IO) { concurrentWrite(candidates.last()) }
        val photosAfterWrite = ids.map(dao::photo)
        val leasesAfterWrite = ids.map(dao::lease)
        assertThrows(IllegalStateException::class.java) {
            if (append) store.appendToJobTxn(jobId, target.id, items)
            else store.createJobTxn(jobId, target.id, snapshot, Instant.EPOCH, items)
        }

        assertEquals(originalJob, dao.job(jobId))
        assertEquals(originalItems, dao.uploadsOfJob(jobId))
        assertEquals(originalLeases, originalItems.map { dao.lease(it.photoId) })
        items.forEach { assertNull(dao.upload(it.id)) }
        assertEquals(photosAfterWrite, ids.map(dao::photo))
        assertEquals(leasesAfterWrite, ids.map(dao::lease))
    }

    private suspend fun importPhoto(name: String): String =
        (repo.importCopy(ImportRequest("content://fixture/$name", "$name.jpg", "image/jpeg",
            openStream = { name.byteInputStream() }), inspector) as VaultResult.Success).value.id

    private suspend fun edit(candidate: UploadCandidate) {
        assertTrue(repo.confirmOrientation(candidate.photoId, candidate.revision) is VaultResult.Success)
    }

    private fun deactivate(candidate: UploadCandidate) {
        db.runInTransaction {
            val photo = requireNotNull(dao.photo(candidate.photoId))
            assertEquals(1, dao.updatePhoto(photo.copy(libraryState = "DELETE_QUEUED", deletedAt = 1)))
        }
    }

    private suspend fun moveTarget() {
        assertTrue(repo.saveTarget(target.copy(relativePath = "after")) is VaultResult.Success)
    }

    private suspend fun editServer() {
        assertTrue(repo.saveServer(server.copy(host = "moved.local")) is VaultResult.Success)
    }

    private fun lease(candidate: UploadCandidate) {
        db.runInTransaction {
            val photo = requireNotNull(dao.photo(candidate.photoId))
            val epoch = photo.leaseEpoch + 1
            assertEquals(1, dao.updatePhoto(photo.copy(leaseEpoch = epoch)))
            dao.insertLease(LeaseRow(photo.id, "EDIT", "competing-editor", epoch, 1))
        }
        assertNotNull(dao.lease(candidate.photoId))
    }

    private fun item(candidate: UploadCandidate, snapshot: TargetSnapshot) = UploadItem(
        id = "item-${candidate.photoId}", photoId = candidate.photoId,
        photoRevision = candidate.revision, target = snapshot, plannedName = candidate.plannedName,
        finalOutputName = candidate.plannedName, staged = null, state = ItemState.QUEUED,
        phase = CommitPhase.NONE, attempt = 0, partFileId = null, crcRenamed = false,
        conflictSeen = null, replaceUnsupported = false, note = null,
    )
}
