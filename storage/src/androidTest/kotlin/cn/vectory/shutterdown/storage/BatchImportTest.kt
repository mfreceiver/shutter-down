// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.storage

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.vectory.shutterdown.core.*
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Batch-import per-item semantics, intra-second ordering and high-water invariants.
 * Single-connection in-memory DB scope only; no cross-process claim. Synthetic bytes, no device PoC.
 */
@RunWith(AndroidJUnit4::class)
class BatchImportTest {
    private lateinit var db: VaultDatabase
    private lateinit var files: PrivateVaultFiles
    private lateinit var vault: VaultRepository
    /** Synthetic per-item capture tags keyed by the first byte of the staged private copy. Same second for all. */
    private val subsecBySeed: Map<Int, String?> = mapOf(1 to null, 2 to "1", 3 to "9", 4 to "5", 5 to "5")
    private val inspector = PrivateAssetInspector { file ->
        val seed = file.readBytes().first().toInt()
        ImportedInspection("image/jpeg", 2, 3, 1, RawCaptureTags("2024:03:05 07:08:09", subsecBySeed[seed], null))
    }
    private val bucket = "2024-03-05 070809"
    /** Journal rows observed via the post-durability seam BEFORE cleanup settles them: id -> latest open snapshot. */
    private val journalSnapshots = LinkedHashMap<String, JournalRow>()

    @Before fun open() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, VaultDatabase::class.java)
            .addCallback(VaultDatabase.constraints).build()
        files = PrivateVaultFiles(File(context.cacheDir, "m0-batch-test-${UUID.randomUUID()}"))
        vault = VaultRepository(db, files)
        observeJournals()
    }
    @After fun close() = vault.close()

    /** Capture every journal's temp/asset paths while it is still open, before any cleanup can delete the evidence. */
    private fun observeJournals(extra: (String) -> Unit = {}) {
        vault.afterDurablePhase = { state ->
            db.dao().openJournals().forEach { journalSnapshots[it.id] = it }
            extra(state)
        }
    }

    private fun request(seed: Int) = ImportRequest("generated:batch-$seed", "fixture-$seed.jpg", "image/jpeg",
        { byteArrayOf(seed.toByte()).inputStream() })
    private fun <T> requireSuccess(result: VaultResult<T>): T = (result as VaultResult.Success).value
    private fun imported(outcome: BatchImportOutcome): BatchImportOutcome.Imported = outcome as BatchImportOutcome.Imported
    private fun seedOf(outcome: BatchImportOutcome.Imported) = outcome.photo.sourceIdentity.removePrefix("generated:batch-").toInt()
    private fun sha256Of(seed: Int): String =
        MessageDigest.getInstance("SHA-256").digest(byteArrayOf(seed.toByte()))
            .joinToString("") { "%02x".format(it) }
    private fun journalCount(): Int =
        db.openHelper.writableDatabase.compileStatement("SELECT COUNT(*) FROM asset_journal").simpleQueryForLong().toInt()
    /** Fires RAISE(ABORT) for every row matching [identityClause]. Identity targeting (not a DB one-shot marker)
     *  keeps the fault deterministic: a marker row written by the trigger itself would roll back together with
     *  the aborted per-item transaction and re-fire on every later item. [revokeInjectedAbort] disarms it. */
    private fun injectTargetedAbort(table: String, event: String, identityClause: String) {
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER inject_targeted_abort $event ON $table WHEN ($identityClause) " +
                "BEGIN SELECT RAISE(ABORT,'injected targeted failure'); END")
    }
    private fun revokeInjectedAbort() {
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS inject_targeted_abort")
    }

    /** Every observed journal is terminal, its files match its terminal state, and none stays open. */
    private fun assertAllJournalsSettled() {
        val dao = db.dao()
        assertTrue("no journal may stay open", dao.openJournals().isEmpty())
        assertEquals("every created journal must have been observed", journalCount(), journalSnapshots.size)
        journalSnapshots.values.forEach { snapshot ->
            val final = requireNotNull(dao.journal(snapshot.id)) { "journal ${snapshot.id} must be retained" }
            assertTrue("journal ${snapshot.id} not terminal: ${final.state}", final.state == "DONE" || final.state == "ABORTED")
            if (final.state == "ABORTED") {
                snapshot.tempName?.let { assertFalse("aborted temp must be deleted", files.tempFile(it).exists()) }
                snapshot.newAssetId?.let { assertFalse("aborted published original must be deleted", files.assetFile(it).exists()) }
                assertNull("aborted item must not be imported", dao.photo(final.photoId))
            } else {
                val photo = requireNotNull(dao.photo(final.photoId))
                assertTrue("committed original file must survive", files.assetFile(photo.originalAssetId).exists())
                snapshot.tempName?.let { assertFalse("committed temp must be cleaned", files.tempFile(it).exists()) }
            }
        }
    }

    @Test fun batchOrdersSameSecondBySubSecondThenBatchIndex() = runBlocking {
        // Arrival order 3,2,1,4,5; expected numbering: null subsec first, then "1", "5"(index order), "9".
        val outcomes = requireSuccess(vault.importBatch(listOf(request(3), request(2), request(1), request(4), request(5)), inspector))
        assertEquals(5, outcomes.size)
        // Observability fix: key by sourceIdentity (fingerprint.length collapsed every item to 1).
        val names = outcomes.map(::imported).associate { seedOf(it) to requireNotNull(it.photo.plannedUploadName) }
        assertEquals(mapOf(1 to "$bucket-1.jpg", 2 to "$bucket-2.jpg", 4 to "$bucket-3.jpg", 5 to "$bucket-4.jpg",
            3 to "$bucket-5.jpg"), names)
        assertEquals(5L, db.dao().highWater(bucket))
        assertTrue(outcomes.map(::imported).all { it.photo.needsUserTime.not() && db.dao().lease(it.photo.id) == null })
        assertAllJournalsSettled()
    }

    @Test fun assetInspectionFailuresKeepTheirTypedReasonPerItem() = runBlocking {
        // Each of the 6 AssetInspectionReason codes must survive per-item, mapped exactly as asVaultResult().
        val expected = AssetInspectionReason.entries.associateWith { reason ->
            AssetInspectionException(reason).asVaultResult()
        }
        val failing = PrivateAssetInspector { file ->
            val seed = file.readBytes().first().toInt()
            if (seed != 1) throw AssetInspectionException(AssetInspectionReason.entries[seed - 2])
            inspector.inspect(file)
        }
        val outcomes = requireSuccess(vault.importBatch(
            listOf(request(1)) + AssetInspectionReason.entries.indices.map { request(it + 2) }, failing))
        assertEquals(listOf(true) + List(AssetInspectionReason.entries.size) { false },
            outcomes.map { it is BatchImportOutcome.Imported })
        AssetInspectionReason.entries.forEachIndexed { index, reason ->
            val failedItem = outcomes[index + 1] as BatchImportOutcome.Failed
            assertEquals("generated:batch-${index + 2}", failedItem.sourceIdentity)
            assertEquals("per-item classification must match asVaultResult for $reason",
                expected[reason], failedItem.result)
            assertEquals("derived code must stay the stable reason name", reason.name, failedItem.code)
        }
        assertEquals("failed items must not be imported", 1, db.dao().photos().size)
        assertAllJournalsSettled()
    }

    @Test fun itemStagingFailureIsIndependentOfOtherItems() = runBlocking {
        val failing = PrivateAssetInspector { file ->
            if (file.readBytes().first() == 2.toByte()) throw java.io.IOException("injected second-item inspection failure")
            inspector.inspect(file)
        }
        val outcomes = requireSuccess(vault.importBatch(listOf(request(1), request(2), request(3)), failing))
        assertEquals(listOf(true, false, true), outcomes.map { it is BatchImportOutcome.Imported })
        val failedItem = outcomes[1] as BatchImportOutcome.Failed
        assertEquals("generated:batch-2", failedItem.sourceIdentity)
        assertEquals("fixture-2.jpg", failedItem.originalName)
        assertEquals("IOException", failedItem.code)
        assertEquals("failed item must not be imported", 2, db.dao().photos().size)
        assertEquals("only the two resolved items allocate names", 2L, db.dao().highWater(bucket))
        assertAllJournalsSettled()
        // A failed item never deletes or consumes anything: the same batch later succeeds completely.
        val retry = requireSuccess(vault.importBatch(listOf(request(1), request(2), request(3)), inspector))
        assertEquals(listOf(1, 2, 3), retry.map(::imported).map(::seedOf))
        assertEquals("$bucket-3.jpg", requireNotNull(imported(retry[1]).photo.plannedUploadName))
        assertEquals("duplicate re-import adds no photo", 3, db.dao().photos().size)
        assertAllJournalsSettled()
    }

    @Test fun midCommitConstraintFailureRollsBackOnlyThatItem() = runBlocking {
        // Real mid-transaction failure: the asset insert of item 2 aborts AFTER its photo row was inserted.
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER inject_mid_commit BEFORE INSERT ON asset WHEN NEW.sha256='${sha256Of(2)}' " +
                "BEGIN SELECT RAISE(ABORT,'injected mid-commit failure'); END")
        val outcomes = requireSuccess(vault.importBatch(listOf(request(1), request(2), request(3)), inspector))
        assertEquals(listOf(true, false, true), outcomes.map { it is BatchImportOutcome.Imported })
        val failedItem = outcomes[1] as BatchImportOutcome.Failed
        assertTrue("redacted code expected, got '${failedItem.code}'", failedItem.code.isNotEmpty())
        assertEquals("the rolled-back photo row must not survive", 2, db.dao().photos().size)
        assertAllJournalsSettled()
    }

    @Test fun lostCommitResponseStillReportsTheCommittedItem() = runBlocking {
        var loseOnce = true
        observeJournals { state ->
            if (state == "V2_DB_COMMITTED" && loseOnce) { loseOnce = false; throw java.io.IOException("lost commit response") }
        }
        val outcomes = requireSuccess(vault.importBatch(listOf(request(1), request(2)), inspector))
        assertEquals(listOf(1, 2), outcomes.map(::imported).map(::seedOf))
        assertEquals(listOf("$bucket-1.jpg", "$bucket-2.jpg"),
            outcomes.map(::imported).map { requireNotNull(it.photo.plannedUploadName) })
        assertEquals(2, db.dao().photos().size)
        assertAllJournalsSettled()
    }

    // 2026-11-04：缺 EXIF 拍摄时间的项以导入时刻为拍摄时间（IMPORT_TIME、导入即定名）。
    @Test fun missingCaptureTimeFallsBackToImportMomentAndNames() = runBlocking {
        val noCaptureTime = PrivateAssetInspector { file ->
            if (file.readBytes().first() == 7.toByte()) ImportedInspection("image/jpeg", 2, 3, 1, RawCaptureTags(null, null, null))
            else inspector.inspect(file)
        }
        val outcomes = requireSuccess(vault.importBatch(listOf(request(7), request(1)), noCaptureTime))
        assertEquals(2, outcomes.size)
        val fallback = imported(outcomes[0])
        assertFalse(fallback.photo.needsUserTime)
        assertEquals(TimeSource.IMPORT_TIME, requireNotNull(fallback.photo.captureTime).source)
        assertEquals("导入即定名（导入时刻兜底）", "${requireNotNull(fallback.photo.captureTime).wallClock.format(java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd HHmmss"))}-1.jpg",
            requireNotNull(fallback.photo.plannedUploadName))
        assertEquals("$bucket-1.jpg", requireNotNull(imported(outcomes[1]).photo.plannedUploadName))
        assertEquals(2, db.dao().photos().size)
        assertEquals(1L, db.dao().highWater(bucket))
        assertAllJournalsSettled()
    }

    @Test fun cancellationPropagatesAndSettlesUncommittedItems() = runBlocking {
        val cancelling = PrivateAssetInspector { file ->
            if (file.readBytes().first() == 2.toByte()) throw CancellationException("batch cancelled")
            inspector.inspect(file)
        }
        val outcome = runCatching { vault.importBatch(listOf(request(1), request(2), request(3)), cancelling) }
        assertTrue("CancellationException must not be swallowed by typed catches",
            outcome.exceptionOrNull() is CancellationException)
        assertEquals("nothing may survive a cancelled batch", 0, db.dao().photos().size)
        assertEquals(0L, db.dao().highWater(bucket))
        assertAllJournalsSettled()
        assertTrue(vault.recoverPrivateOperations() is VaultResult.Success)
    }

    @Test fun duplicateItemsWithinOneBatchReuseTheFirstCommit() = runBlocking {
        val outcomes = requireSuccess(vault.importBatch(listOf(request(1), request(1)), inspector))
        assertEquals(imported(outcomes[0]).photo.id, imported(outcomes[1]).photo.id)
        assertEquals(1, db.dao().photos().size)
        assertEquals(1L, db.dao().highWater(bucket))
        assertAllJournalsSettled()
    }

    @Test fun highWaterNeverRegressesOrReusesAcrossBatches() = runBlocking {
        val first = imported(requireSuccess(vault.importBatch(listOf(request(1)), inspector)).single())
        assertEquals("$bucket-1.jpg", first.photo.plannedUploadName)
        val second = requireSuccess(vault.importBatch(listOf(request(3), request(4)), inspector))
        // Late imports take the next numbers even though their sub-seconds are earlier or equal; nothing is reordered.
        assertEquals(setOf("$bucket-2.jpg", "$bucket-3.jpg"), second.map(::imported).map { requireNotNull(it.photo.plannedUploadName) }.toSet())
        assertEquals("$bucket-1.jpg", db.dao().name(first.photo.id)?.plannedName)
        val third = imported(requireSuccess(vault.importBatch(listOf(request(5)), inspector)).single())
        assertEquals("$bucket-4.jpg", third.photo.plannedUploadName)
        assertEquals(4L, db.dao().highWater(bucket))
        assertEquals(4, vault.photos.first().size)
        assertAllJournalsSettled()
    }

    @Test fun duplicateItemReusesExistingPhotoWithoutNewName() = runBlocking {
        val original = requireSuccess(vault.importBatch(listOf(request(1), request(2)), inspector)).map(::imported)
        // Re-importing the same source bytes must not allocate a new photo or a new name in the batch.
        val again = requireSuccess(vault.importBatch(listOf(request(9), request(1)), inspector)).map(::imported)
        assertEquals(original[0].photo.id, again[1].photo.id)
        assertEquals("$bucket-1.jpg", requireNotNull(again[1].photo.plannedUploadName))
        assertEquals("$bucket-3.jpg", requireNotNull(again[0].photo.plannedUploadName))
        assertEquals(3, db.dao().photos().size)
        assertEquals(3L, db.dao().highWater(bucket))
        assertAllJournalsSettled()
    }

    @Test fun midCommitAllocateNameFailureRollsBackItemNameAndHighWater() = runBlocking {
        // Item 1 (null sub-second, first in order) fails inside allocateName; its high-water increment
        // rolls back with the whole per-item transaction, so later items take the freed numbers.
        // Target item 1 by its committed photo identity (set inside the same transaction before the name insert),
        // so the fault follows the item across its own rollback instead of re-firing on later items.
        injectTargetedAbort("photo_upload_name", "BEFORE INSERT",
            "(SELECT sourceIdentity FROM photo WHERE id=NEW.photoId)='generated:batch-1'")
        val outcomes = requireSuccess(vault.importBatch(listOf(request(1), request(2), request(3)), inspector))
        assertEquals(listOf(false, true, true), outcomes.map { it is BatchImportOutcome.Imported })
        assertEquals(mapOf(2 to "$bucket-1.jpg", 3 to "$bucket-2.jpg"),
            outcomes.filterIsInstance<BatchImportOutcome.Imported>()
                .associate { seedOf(it) to requireNotNull(it.photo.plannedUploadName) })
        assertEquals("the rolled-back item allocates neither photo nor name", 2, db.dao().photos().size)
        assertEquals(2L, db.dao().highWater(bucket))
        assertAllJournalsSettled()
    }

    @Test fun midCommitUpdateJournalFailureRollsBackItemNameAndHighWater() = runBlocking {
        // The journal CAS of item 1 aborts after photo/asset/import/name were inserted in the same
        // transaction: everything, including the high-water increment, rolls back together.
        // The journal CAS of item 1 (identified by its durable sha256) aborts after photo/asset/import/name were
        // inserted in the same transaction: everything, including the high-water increment, rolls back together.
        injectTargetedAbort("asset_journal", "BEFORE UPDATE",
            "NEW.state='V2_DB_COMMITTED' AND NEW.sha256='${sha256Of(1)}'")
        val outcomes = requireSuccess(vault.importBatch(listOf(request(1), request(2), request(3)), inspector))
        assertEquals(listOf(false, true, true), outcomes.map { it is BatchImportOutcome.Imported })
        assertEquals(mapOf(2 to "$bucket-1.jpg", 3 to "$bucket-2.jpg"),
            outcomes.filterIsInstance<BatchImportOutcome.Imported>()
                .associate { seedOf(it) to requireNotNull(it.photo.plannedUploadName) })
        assertEquals(2, db.dao().photos().size)
        assertEquals(2L, db.dao().highWater(bucket))
        assertAllJournalsSettled()
    }

    @Test fun cleanupFailureAfterCommitKeepsJournalAndStillImports() = runBlocking {
        // The DONE transition of the committed item's journal aborts while armed: the item is still Imported,
        // the durable journal stays open, and disarming the fault lets startup recovery converge it.
        injectTargetedAbort("asset_journal", "BEFORE UPDATE",
            "NEW.state='DONE' AND NEW.sha256='${sha256Of(1)}'")
        val outcomes = requireSuccess(vault.importBatch(listOf(request(1)), inspector))
        val item = imported(outcomes.single())
        assertEquals("$bucket-1.jpg", requireNotNull(item.photo.plannedUploadName))
        assertTrue("durable journal must stay open for recovery", db.dao().openJournals().isNotEmpty())
        assertTrue("committed original must survive", files.assetFile(item.photo.original.id).exists())
        revokeInjectedAbort()
        assertTrue(vault.recoverPrivateOperations() is VaultResult.Success)
        assertAllJournalsSettled()
    }

    @Test fun duplicateLostResponseStillReportsTheExistingPhoto() = runBlocking {
        requireSuccess(vault.importBatch(listOf(request(1)), inspector))
        val existing = db.dao().photos().single()
        var loseOnce = true
        observeJournals { state ->
            if (state == "V2_DB_COMMITTED" && loseOnce) { loseOnce = false; throw java.io.IOException("lost duplicate response") }
        }
        val outcomes = requireSuccess(vault.importBatch(listOf(request(1)), inspector))
        val item = imported(outcomes.single())
        assertEquals("a lost duplicate response still reports the reused identity", existing.id, item.photo.id)
        assertEquals("$bucket-1.jpg", requireNotNull(item.photo.plannedUploadName))
        assertEquals("duplicate re-import adds no photo", 1, db.dao().photos().size)
        assertEquals(1L, db.dao().highWater(bucket))
        assertAllJournalsSettled()
    }

    @Test fun cancellationAtCommitResponseBoundaryKeepsCommittedItemAndSettlesRest() = runBlocking {
        var firstCommit = true
        observeJournals { state ->
            if (state == "V2_DB_COMMITTED" && firstCommit) { firstCommit = false; throw CancellationException("cancelled at response boundary") }
        }
        val outcome = runCatching { vault.importBatch(listOf(request(1), request(2), request(3)), inspector) }
        assertTrue("cancellation must propagate", outcome.exceptionOrNull() is CancellationException)
        val photo = db.dao().photos().single()
        assertEquals("$bucket-1.jpg", db.dao().name(photo.id)?.plannedName)
        assertEquals(1L, db.dao().highWater(bucket))
        assertTrue("the committed original survives cancellation", files.assetFile(photo.originalAssetId).exists())
        assertNull("no lease may survive cancellation", db.dao().lease(photo.id))
        assertAllJournalsSettled()
        assertTrue(vault.recoverPrivateOperations() is VaultResult.Success)
    }

    @Test fun realJobCancellationDuringStagingSettlesEverything() = runBlocking {
        // The batch runs on a worker dispatcher so the runBlocking event-loop thread stays free; the test
        // suspends (CompletableDeferred + withTimeout) instead of blocking while staging is held.
        val entered = CompletableDeferred<Unit>()
        lateinit var job: Job
        val cancelling = PrivateAssetInspector { file ->
            if (file.readBytes().first() == 2.toByte()) {
                entered.complete(Unit)
                while (job.isActive) Thread.sleep(20) // hold staging until the real cancel lands
            }
            inspector.inspect(file)
        }
        job = async(Dispatchers.Default) { vault.importBatch(listOf(request(1), request(2), request(3)), cancelling) }
        withTimeout(10_000) { entered.await() }
        job.cancel()
        val outcome = runCatching { job.await() }
        assertTrue("real job cancellation must propagate as CancellationException, got ${outcome.exceptionOrNull()}",
            outcome.exceptionOrNull() is CancellationException)
        assertEquals("nothing may survive a cancelled batch", 0, db.dao().photos().size)
        assertEquals(0L, db.dao().highWater(bucket))
        assertAllJournalsSettled()
        assertTrue(vault.recoverPrivateOperations() is VaultResult.Success)
    }

    // 2026-11-04：缺 EXIF 拍摄时间的单张同样以导入时刻定名，不再有“已入库未定名”项。
    @Test fun singleMissingCaptureTimeItemIsNamedFromImportMoment() = runBlocking {
        val noTime = PrivateAssetInspector { ImportedInspection("image/jpeg", 2, 3, 1, RawCaptureTags(null, null, null)) }
        val outcome = imported(requireSuccess(vault.importBatch(listOf(request(7)), noTime)).single())
        assertFalse(outcome.photo.needsUserTime)
        assertEquals(TimeSource.IMPORT_TIME, requireNotNull(outcome.photo.captureTime).source)
        assertNotNull("named at import with the import-moment bucket", outcome.photo.plannedUploadName)
        assertNotNull(db.dao().name(outcome.photo.id))
        assertEquals("a single untimed item still commits its original", 1, db.dao().photos().size)
        assertTrue(files.assetFile(outcome.photo.original.id).exists())
        assertAllJournalsSettled()
    }
}
