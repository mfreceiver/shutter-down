// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.storage

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** Real Android SQLite/Room tests. Not run by a JVM unit-test task and NOT a device PoC claim. */
@RunWith(AndroidJUnit4::class)
class VaultDatabaseTest {
    private lateinit var db: VaultDatabase
    private val bucket = "2024-03-05 070809"
    @Before fun open() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), VaultDatabase::class.java)
            .addCallback(VaultDatabase.constraints).build()
    }
    @After fun close() = db.close()
    private fun photo(id: String) = PhotoRow(id, originalAssetId = UUID.randomUUID().toString(), originalName = "camera.heic", sourceIdentity = "test:$id", importedAt = 0)
    private fun allocate(id: String): Long {
        var seq = 0L
        db.runInTransaction {
            val dao = db.dao(); dao.insertPhoto(photo(id)); dao.initializeNamespace(NamespaceRow())
            dao.incrementHighWater(bucket); seq = dao.highWater(bucket)
            dao.insertName(NameRow(id, bucket, seq, "$bucket-$seq.jpg"))
        }
        return seq
    }
    @Test fun concurrentTransactionsAreUniqueAndDeletedNamesAreNeverReused() {
        val pool = Executors.newFixedThreadPool(8)
        val values = try { pool.invokeAll((0 until 80).map { n -> Callable { allocate("p$n") } }).map { it.get() } }
        finally { pool.shutdown() }
        assertEquals((1L..80L).toSet(), values.toSet())
        db.openHelper.writableDatabase.execSQL("DELETE FROM photo WHERE id='p0'")
        assertEquals(81L, allocate("late"))
        assertThrows(Exception::class.java) { db.openHelper.writableDatabase.execSQL("DELETE FROM name_high_water") }
        assertThrows(Exception::class.java) { db.openHelper.writableDatabase.execSQL("UPDATE name_high_water SET highWater=1") }
        assertThrows(Exception::class.java) { db.openHelper.writableDatabase.execSQL("INSERT OR REPLACE INTO name_high_water VALUES(?,1)", arrayOf(bucket)) }
    }
    @Test fun transactionFailureRollsBackCounterAndName() {
        allocate("first")
        assertThrows(IllegalStateException::class.java) {
            db.runInTransaction {
                db.dao().incrementHighWater(bucket)
                db.dao().insertPhoto(photo("rollback"))
                db.dao().insertName(NameRow("rollback", bucket, 2, "$bucket-2.jpg"))
                error("fault before commit")
            }
        }
        assertNull(db.dao().photo("rollback")); assertEquals(1L, db.dao().highWater(bucket))
        assertEquals(2L, allocate("next"))
    }
    @Test fun sourceUiLeaseCannotExpireOrBeReleasedWhileInFlight() {
        val dao = db.dao(); val p = photo("protected").copy(leaseEpoch = 1)
        db.runInTransaction {
            dao.insertPhoto(p)
            dao.insertLease(LeaseRow(p.id, "SOURCE_DELETE_UI", "durable-token", 1, 1))
            dao.insertImport(ImportRow(p.id, p.sourceIdentity, "MEDIASTORE_ORIGINAL_VERIFIED", "0".repeat(64), 1,
                "PENDING_REQUEST", "durable-token", true, 1))
        }
        assertThrows(Exception::class.java) { dao.releaseLease(p.id, "durable-token", 1) }
        assertThrows(Exception::class.java) { db.openHelper.writableDatabase.execSQL("DELETE FROM photo WHERE id='protected'") }
        assertEquals("durable-token", dao.imported(p.id)?.requestToken)
        assertNull(dao.lease(p.id)?.expiresAt)
        db.runInTransaction {
            dao.updateImport(requireNotNull(dao.imported(p.id)).copy(requestInFlight = false, deleteState = "DENIED"))
            assertEquals(1, dao.releaseLease(p.id, "durable-token", 1))
        }
    }
    @Test fun nullAndMalformedStagedDigestsAreRejectedForInsertAndUpdate() {
        val dao = db.dao(); dao.insertPhoto(photo("digest")); dao.insertJob(JobRow("job", "frozen-test-target", 1))
        val queued = UploadRow("item", "job", "digest", 0, "$bucket-1.jpg", "$bucket-1.jpg", epoch = 1)
        assertThrows(Exception::class.java) { dao.insertUpload(queued.copy(state = "STAGED", stagedName = "owned")) }
        dao.insertUpload(queued)
        assertThrows(Exception::class.java) { dao.updateUpload(queued.copy(state = "STAGED", stagedName = "owned")) }
        assertThrows(Exception::class.java) { dao.updateUpload(queued.copy(state = "STAGED", stagedName = "owned", sha256 = "x".repeat(64), length = 1, crc32 = "12345678")) }
        assertThrows(Exception::class.java) { dao.updateUpload(queued.copy(state = "STAGED", stagedName = "owned", sha256 = "0".repeat(64), length = 1, crc32 = "xxxxxxxx")) }
        assertEquals("QUEUED", dao.upload("item")?.state)
    }
    @Test fun repairReplacesOldSameNamedTriggerWithoutRemovingLedger() {
        allocate("first")
        val sql = db.openHelper.writableDatabase
        sql.execSQL("DROP TRIGGER upload_staged_insert")
        sql.execSQL("CREATE TRIGGER upload_staged_insert BEFORE INSERT ON upload_item WHEN 0 BEGIN SELECT RAISE(ABORT,'old ineffective trigger'); END")
        VaultConstraints.install(sql)
        assertEquals(1L, db.dao().highWater(bucket))
        assertEquals("$bucket-1.jpg", db.dao().name("first")?.plannedName)
        db.dao().insertJob(JobRow("job", "target", 1))
        assertThrows(Exception::class.java) { db.dao().insertUpload(UploadRow("bad", "job", "first", 0, "$bucket-1.jpg", "$bucket-1.jpg", state = "STAGED", stagedName = "owned", epoch = 1)) }
    }
    @Test fun pointerRolesAndLeaseEpochAreSqlEnforced() {
        val dao = db.dao(); val p = photo("p").copy(leaseEpoch = 2)
        db.runInTransaction {
            dao.insertPhoto(p)
            dao.insertAsset(AssetRow(p.originalAssetId, p.id, "ORIGINAL", "image/heic", 2, 3, 6, "0".repeat(64), 4))
        }
        assertThrows(Exception::class.java) { dao.updatePhoto(p.copy(processedAssetId = p.originalAssetId, revision = 1)) }
        assertThrows(Exception::class.java) { dao.deleteAssetRow(p.originalAssetId) }
        assertThrows(Exception::class.java) { dao.insertLease(LeaseRow(p.id, "EDIT", "stale", 1, 1)) }
        assertEquals(p.originalAssetId, dao.photo(p.id)?.originalAssetId)
    }
}
