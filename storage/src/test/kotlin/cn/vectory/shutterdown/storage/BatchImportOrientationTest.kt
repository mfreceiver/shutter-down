// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.storage

import androidx.room.Room
import cn.vectory.shutterdown.core.FakeRemoteTarget
import cn.vectory.shutterdown.core.SingleWriterUploadQueue
import cn.vectory.shutterdown.core.ImportedInspection
import cn.vectory.shutterdown.core.ImportRequest
import cn.vectory.shutterdown.core.ItemState
import cn.vectory.shutterdown.core.PrivateAssetInspector
import cn.vectory.shutterdown.core.RawCaptureTags
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.SourceEvidence
import cn.vectory.shutterdown.core.Target
import cn.vectory.shutterdown.core.UnlockedUserGesture
import cn.vectory.shutterdown.core.VaultResult
import cn.vectory.shutterdown.core.Digests
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
 * Canonical-missing import flow (2026-11-02): a real-world JPEG without EXIF Orientation
 * (missing / 0, direction baked into pixels, container may carry ICC/XMP segments) is the user's
 * normal camera output. The platform resolves it to NORMAL (1) at import, the photo is vaulted
 * without any "unproven" state, and it uploads directly once the user sorts it in the 整理 tab.
 * The editor's confirmOrientation remains an optional tool (one-shot CAS). Storage semantics here;
 * the resolution itself is covered by platform ExifOrientationPolicyTest.
 */
@RunWith(RobolectricTestRunner::class)
class BatchImportOrientationTest {

    @get:Rule val tmp = TemporaryFolder()

    private val jpeg = ByteArray(64) { ('a' + it % 26).code.toByte() }
    private val fingerprint = Digests.fingerprint(jpeg)
    private val now = Instant.parse("2026-11-01T00:00:00Z")
    private val gesture = UnlockedUserGesture(0, Instant.EPOCH)

    /** Orientation 1 = what PrivateExifReader returns under the canonical-missing policy for a real XMP/ICC JPEG. */
    private val canonicalMissingInspector = PrivateAssetInspector {
        ImportedInspection("image/jpeg", 64, 48, 1, RawCaptureTags("2026:01:01 10:00:00", null, null))
    }

    private fun openRepo(): Pair<VaultDatabase, VaultRepository> {
        PrivateVaultFiles.directorySyncer = { }
        val filesDir = tmp.newFolder()
        val db = Room.inMemoryDatabaseBuilder(
            org.robolectric.RuntimeEnvironment.getApplication(), VaultDatabase::class.java,
        )
            .addMigrations(*VaultDatabase.ALL_MIGRATIONS.toTypedArray())
            .addCallback(VaultDatabase.constraints)
            .allowMainThreadQueries()
            .build()
        return db to VaultRepository(db, PrivateVaultFiles(filesDir))
    }

    private suspend fun importCanonicalMissing(repo: VaultRepository, id: String) =
        (repo.importCopy(
            ImportRequest(
                sourceIdentity = "content://media/$id", originalName = "IMG_$id.jpg", declaredMime = "image/jpeg",
                openStream = { jpeg.inputStream() },
                evidence = SourceEvidence.MEDIASTORE_ORIGINAL_VERIFIED, expectedSource = fingerprint,
            ),
            canonicalMissingInspector,
        ) as VaultResult.Success).value

    @Test fun `canonical-missing orientation imports as NORMAL and uploads directly`() = runTest {
        val (db, repo) = openRepo()
        assertTrue(repo.saveServer(Server("srv-1", "NAS", "nas.local", username = "u")) is VaultResult.Success)
        assertTrue(repo.saveTarget(Target("t-1", "srv-1", "photos", "shutter", "NAS photos")) is VaultResult.Success)
        val photo = importCanonicalMissing(repo, "p1")

        // Vaulted as a fully proven normal photo: asset.orientation == 1, nothing pending confirmation.
        assertEquals(1, db.dao().assetOrientation(photo.original.id))
        assertTrue(!photo.orientationUnproven)

        // Candidate validation succeeds and the photo uploads end-to-end without any direction gate.
        val candidates = repo.uploadStore.validateCandidates(listOf(photo.id))!!
        assertEquals(photo.id, candidates.single().photoId)
        val q = SingleWriterUploadQueue(
            store = repo.uploadStore,
            remoteFactory = { FakeRemoteTarget(bytesOf = { s -> repo.uploadStore.stagedBytes(s.localName)!! }) },
            renderUploadJpeg = { _, _ -> VaultResult.Success(jpeg) },
            gestures = { true }, clock = Clock.fixed(now, ZoneOffset.UTC),
            
        )
        val job = q.createJob(listOf(photo.id), "t-1", gesture)
        assertTrue(job.toString(), job is VaultResult.Success)
        q.runJob((job as VaultResult.Success).value) // Manual trigger pumps
        assertTrue(repo.uploadStore.itemsOf((job as VaultResult.Success).value).isEmpty())
        assertTrue(db.dao().photo(photo.id) == null)

        // Optional editor tool still works on a fresh import: one-shot CAS confirmation
        // (the immutable original asset row is never rewritten; only the photo-row mark changes).
        val photo2 = importCanonicalMissing(repo, "p2")
        val confirmed = repo.confirmOrientation(photo2.id, photo2.revision) as VaultResult.Success
        assertEquals(1, confirmed.value.orientationConfirmed)
        assertEquals(1, db.dao().assetOrientation(photo2.original.id))
        assertTrue(!confirmed.value.orientationUnproven)
        assertTrue(repo.confirmOrientation(photo2.id, photo2.revision) is VaultResult.Rejected)
        db.close()
    }
}
