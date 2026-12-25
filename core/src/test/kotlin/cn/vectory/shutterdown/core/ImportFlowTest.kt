// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant

/** JVM tests for the pure S3a/S4 import-flow logic in ImportFlow.kt. */
class ImportFlowTest {

    private fun row(
        id: Long,
        bucket: Long = 1,
        bucketName: String = "Camera",
        name: String = "IMG_$id.jpg",
        taken: Long? = null,
    ) = SourceCandidateRow(id, bucket, bucketName, name, "content://media/external/images/media/$id", taken)

    private fun photo(identity: String): Photo {
        val asset = Asset(identity, File("/tmp/$identity"), "image/jpeg", 4, 3, 1, Fingerprint("sha-$identity", 1))
        return Photo(identity, 0, asset, null, "$identity.jpg", identity, null, true, null,
            LibraryState.ACTIVE, SourceEvidence.UNVERIFIED, SourceDeleteState.NOT_ELIGIBLE, Instant.EPOCH, null)
    }

    private val failedMessage = UserMessage("导入失败", "读取或解码失败，可重试。", "未导入，相册原片未改动",
        UserMessageSeverity.ERROR, retryable = true, diagnosticCode = "IMAGE_IO_OR_CODEC_FAILURE")

    @Test fun `groups by bucket newest first and names blank buckets`() {
        val buckets = groupSourceByBucket(
            listOf(
                row(1, bucket = 10, bucketName = "Screenshots", taken = 100),
                row(2, bucket = 20, bucketName = "", taken = 300),
                row(3, bucket = 10, bucketName = "Screenshots", taken = 200),
                row(4, bucket = 20, bucketName = "", taken = 250),
            ),
        )
        assertEquals(listOf(20L, 10L), buckets.map { it.bucketId })
        assertEquals("未命名相册", buckets[0].bucketName)
        assertEquals(listOf(300L, 250L), buckets[0].items.mapNotNull { it.dateTakenMs })
        // Items inside a bucket stay newest-first; null dates sort last.
        assertEquals(listOf(2L, 4L), buckets[0].items.map { it.mediaId })
        assertEquals(listOf(3L, 1L), buckets[1].items.map { it.mediaId })
    }

    private fun bucket(id: Long, name: String) = SourceBucket(id, name, emptyList())
    private fun ids(list: List<SourceBucket>) = list.map { it.bucketId }

    @Test fun `prioritizeBuckets puts Up first and Camera second keeping the rest in order`() {
        val input = listOf(bucket(1, "Screenshots"), bucket(2, "Camera"), bucket(3, "Download"), bucket(4, "Up"), bucket(5, "Pictures"))
        assertEquals(listOf(4L, 2L, 1L, 3L, 5L), ids(prioritizeBuckets(input)))
    }

    @Test fun `prioritizeBuckets with only Camera or only Up`() {
        assertEquals(listOf(3L, 1L, 2L), ids(prioritizeBuckets(listOf(bucket(1, "A"), bucket(2, "B"), bucket(3, "Camera")))))
        assertEquals(listOf(2L, 1L, 3L), ids(prioritizeBuckets(listOf(bucket(1, "A"), bucket(2, "Up"), bucket(3, "B")))))
    }

    @Test fun `prioritizeBuckets leaves order untouched when neither exists`() {
        val input = listOf(bucket(1, "A"), bucket(2, "Upload"), bucket(3, "DCIM/Camera"), bucket(4, "My Up"))
        assertEquals(ids(input), ids(prioritizeBuckets(input))) // equality only: no fuzzy / path / substring match
        assertEquals(emptyList<SourceBucket>(), prioritizeBuckets(emptyList()))
    }

    @Test fun `prioritizeBuckets trims and ignores case`() {
        val input = listOf(bucket(1, "x"), bucket(2, " camera "), bucket(3, "UP"))
        assertEquals(listOf(3L, 2L, 1L), ids(prioritizeBuckets(input)))
    }

    @Test fun `prioritizeBuckets keeps duplicate priority names together and stable`() {
        val input = listOf(bucket(1, "x"), bucket(2, "Camera"), bucket(3, "up"), bucket(4, "Camera"), bucket(5, "Up"), bucket(6, "y"))
        assertEquals(listOf(3L, 5L, 2L, 4L, 1L, 6L), ids(prioritizeBuckets(input)))
        assertEquals(ids(prioritizeBuckets(input)), ids(prioritizeBuckets(prioritizeBuckets(input)))) // idempotent
    }

    @Test fun `null taken dates sort after dated items`() {
        val buckets = groupSourceByBucket(listOf(row(1, taken = null), row(2, taken = 5)))
        assertEquals(listOf(2L, 1L), buckets.single().items.map { it.mediaId })
    }

    @Test fun `already imported identities come from photo sourceIdentity`() {
        val set = alreadyImportedSourceIdentities(listOf(photo("a"), photo("b")))
        assertEquals(setOf("a", "b"), set)
    }

    @Test fun `summary counts all stages and totals`() {
        val rows = listOf(
            ImportRow(0, "a", "ia", ImportRowStage.IMPORTED),
            ImportRow(1, "b", "ib", ImportRowStage.REUSED),
            ImportRow(2, "c", "ic", ImportRowStage.FAILED, failedMessage),
            ImportRow(3, "d", "id", ImportRowStage.WAITING),
        )
        val summary = summarizeImportRows(rows)
        assertEquals(ImportSummary(1, 1, 1, 1), summary)
        assertEquals(4, summary.total)
        assertEquals(3, summary.done)
    }

    @Test fun `failedRowIndexes lists only failed rows in order`() {
        val rows = listOf(
            ImportRow(0, "a", "ia", ImportRowStage.IMPORTED),
            ImportRow(1, "b", "ib", ImportRowStage.FAILED, failedMessage),
            ImportRow(2, "c", "ic", ImportRowStage.WAITING),
            ImportRow(3, "d", "id", ImportRowStage.FAILED, failedMessage),
        )
        assertEquals(listOf(1, 3), failedRowIndexes(rows))
    }

    @Test fun `importRowFor maps success and pre-existing identity to REUSED`() {
        val imported = importRowFor(0, "a", "ia", BatchOutcome.Imported("p1"), emptySet())
        assertEquals(ImportRowStage.IMPORTED, imported.stage)
        assertEquals("p1", imported.photoId)
        assertNull(imported.failurePreservedNote)

        val reused = importRowFor(1, "b", "ib", BatchOutcome.Imported("p2"), setOf("ib"))
        assertEquals(ImportRowStage.REUSED, reused.stage)
    }

    @Test fun `importRowFor failure carries message and preserved note`() {
        val failed = importRowFor(2, "c", "ic", BatchOutcome.Failed(failedMessage), emptySet())
        assertEquals(ImportRowStage.FAILED, failed.stage)
        assertEquals(failedMessage, failed.message)
        assertEquals("未导入，相册原片未改动", failed.failurePreservedNote)
        assertNotNull(failedMessage.preserved)
        assertNull(ImportRow(3, "d", "id", ImportRowStage.WAITING).failurePreservedNote)
    }
}
