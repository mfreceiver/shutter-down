// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.storage

import androidx.room.Room
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Behavioral check of the upload_staged triggers against REAL SQLite, complementary to the
 * string-level assertions in [MigrationSchemaTest]. Defect being pinned down: FAILED/SKIPPED can be
 * reached BEFORE staging exists (render failure, pre-staging cancel); the old blanket "every
 * non-QUEUED state needs a staged digest" rule aborted those saves and leaked the UPLOAD lease forever.
 *
 * Robolectric provides the real android.database SQLite stack so trigger RAISE text surfaces in the
 * thrown exceptions; inserts/updates go through the Room DAO exactly like production code.
 */
@RunWith(RobolectricTestRunner::class)
class UploadStagedTriggerTest {

    private fun openDb(): VaultDatabase =
        Room.inMemoryDatabaseBuilder(
            org.robolectric.RuntimeEnvironment.getApplication(), VaultDatabase::class.java,
        )
            .addMigrations(*VaultDatabase.ALL_MIGRATIONS.toTypedArray())
            .addCallback(VaultDatabase.constraints) // installs the triggers on every open, like production
            .allowMainThreadQueries()
            .build()
            .also { db -> db.dao().insertJob(JobRow("j1", "snap", 0)) }

    private fun insertItem(db: VaultDatabase, id: String, state: String, staged: Boolean) {
        db.dao().insertPhoto(
            PhotoRow(id = id, originalAssetId = "a-$id", originalName = "IMG_$id.jpg", sourceIdentity = "content://$id", importedAt = 0),
        )
        db.dao().insertUpload(
            if (staged) UploadRow(id = id, jobId = "j1", photoId = id, revision = 1, plannedName = "n.jpg", finalName = "n.jpg",
                state = state, phase = "NONE", stagedName = "s-$id", sha256 = "a".repeat(64), length = 1L, crc32 = "0".repeat(8), epoch = 1L)
            else UploadRow(id = id, jobId = "j1", photoId = id, revision = 1, plannedName = "n.jpg", finalName = "n.jpg",
                state = state, phase = "NONE", epoch = 1L),
        )
    }

    private fun updateState(db: VaultDatabase, id: String, state: String, newSha: String? = null) {
        val row = db.dao().upload(id)!!
        db.dao().updateUpload(row.copy(state = state, sha256 = newSha ?: row.sha256))
    }

    private fun expectAbort(messagePart: String, block: () -> Unit) {
        try {
            block()
            fail("expected an ABORT containing '$messagePart'")
        } catch (e: RuntimeException) {
            // The trigger RAISE text surfaces somewhere in the Room→SQLite exception chain.
            val text = generateSequence<Throwable>(e) { it.cause }.joinToString(" | ") { "${it.javaClass.simpleName}: ${it.message}" }
            assertTrue("unexpected error text: $text", text.contains(messagePart))
        }
    }

    @Test fun triggersAreInstalledByTheOpenCallback() {
        val db = openDb()
        try { assertEquals("VaultDatabase.constraints must reinstall triggers on every open", 4, db.dao().uploadTriggerCount()) }
        finally { db.close() }
    }

    @Test fun failedAndSkippedMayPersistWithoutStagedBytes() {
        val db = openDb()
        try {
            insertItem(db, "f1", "FAILED", staged = false)  // render failed before staging
            insertItem(db, "s1", "SKIPPED", staged = false) // user cancelled before staging
            assertEquals("FAILED", db.dao().upload("f1")!!.state)
            assertEquals("SKIPPED", db.dao().upload("s1")!!.state)
        } finally { db.close() }
    }

    @Test fun statesImplyingStagedBytesStillRequireTheFullDigest() {
        val db = openDb()
        try {
            expectAbort("staged digest required") { insertItem(db, "x1", "SUCCEEDED", staged = false) }
            expectAbort("staged digest required") { insertItem(db, "x2", "TRANSFERRING", staged = false) }
            insertItem(db, "ok", "STAGED", staged = true)
        } finally { db.close() }
    }

    @Test fun stagedBytesAreFrozenForEveryStateIncludingFailed() {
        val db = openDb()
        try {
            insertItem(db, "f", "FAILED", staged = true) // staged fine, then the transfer failed
            expectAbort("frozen staged bytes required") { updateState(db, "f", "FAILED", newSha = "b".repeat(64)) }
            updateState(db, "f", "SKIPPED") // state may move on, bytes may not
            insertItem(db, "s", "STAGED", staged = true)
            updateState(db, "s", "TRANSFERRING") // same digest → allowed
            expectAbort("frozen staged bytes required") { updateState(db, "s", "TRANSFERRING", newSha = "b".repeat(64)) }
        } finally { db.close() }
    }
}
