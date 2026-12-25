// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class NamingAndInputTest {
    /** A transactional TEST double, never part of production. Real SQL concurrency is a storage instrumentation test. */
    private class Ledger : NameLedgerPort {
        val rows = linkedMapOf<String, AssignedName>()
        val water = mutableMapOf<String, Long>()
        @Synchronized override fun <T> inTransaction(block: NameLedgerTx.() -> T): T {
            val oldRows = rows.toMap(); val oldWater = water.toMap()
            return try {
                block(object : NameLedgerTx {
                    override fun assigned(photoId: String) = rows[photoId]
                    override fun nextSeq(bucket: String): Long = Math.addExact(water[bucket] ?: 0, 1).also { water[bucket] = it }
                    override fun insert(assigned: AssignedName) { check(rows.putIfAbsent(assigned.photoId, assigned) == null) }
                })
            } catch (e: Exception) { rows.clear(); rows.putAll(oldRows); water.clear(); water.putAll(oldWater); throw e }
        }
    }
    private fun time(sub: String? = null) = (CaptureTimeParser.resolve(
        RawCaptureTags("2024:03:05 07:08:09", sub, null), null, Instant.EPOCH) as CaptureTimeResult.Resolved).time

    @Test fun batchOrderLateAppendIdempotentAndDeletionNeverReuse() {
        val ledger = Ledger(); val allocator = UploadNameAllocator(ledger)
        val names = allocator.allocate(listOf(NameRequest("a", time("9"), 1), NameRequest("b", time("1"), 2), NameRequest("c", time(), 3)))
        assertEquals(listOf("c", "b", "a"), names.map { it.photoId })
        assertEquals(listOf(1L, 2L, 3L), names.map { it.seq })
        assertEquals(names.last(), allocator.allocate(listOf(NameRequest("a", time("0"), 9))).single())
        ledger.rows.remove("c")
        assertEquals("2024-03-05 070809-4.jpg", allocator.allocate(listOf(NameRequest("late", time("0"), 4))).single().plannedName)
    }
    @Test fun offsetFormattingIsLocaleIndependent() {
        val previous = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ar-EG"))
            val utc = time().copy(offset = java.time.ZoneOffset.UTC)
            assertEquals("+00:00", CaptureTimeParser.exifOffsetTimeOriginal(utc))
            val negative = utc.copy(offset = java.time.ZoneOffset.ofHoursMinutes(-5, -30))
            assertEquals("-05:30", CaptureTimeParser.exifOffsetTimeOriginal(negative))
        } finally {
            java.util.Locale.setDefault(previous)
        }
    }

    @Test fun rejectedTimeRollsBackWholeAllocation() {
        val ledger = Ledger(); val allocator = UploadNameAllocator(ledger)
        val unconfirmed = time("9").copy(confidence = TimeConfidence.NEEDS_USER_CONFIRMATION)
        assertThrows(IllegalArgumentException::class.java) { allocator.allocate(listOf(NameRequest("a", time("1"), 1), NameRequest("b", unconfirmed, 2))) }
        assertTrue(ledger.rows.isEmpty()); assertTrue(ledger.water.isEmpty())
    }
    @Test fun pathTraversalIsRejectedRatherThanNormalizedOutsideShare() {
        assertEquals("a/b", TargetPaths.normalize("a//./b"))
        listOf("../x", "a/../b", "/absolute", "\\server\\share", "C:\\x", "a\u0000b").forEach {
            assertThrows(IllegalArgumentException::class.java) { TargetPaths.normalize(it) }
        }
    }
    @Test fun strictCameraCalendarUnknownOffsetAndFraction() {
        listOf("2024:02:30 01:02:03", "2024:01:01 24:00:00", "0000:00:00 00:00:00", "2024:01:01 01:02:60").forEach {
            assertTrue(CaptureTimeParser.resolve(RawCaptureTags(it, null, null), null, Instant.EPOCH) is CaptureTimeResult.NeedsUserTime)
        }
        assertNull(time().offset)
        assertTrue(SubSecond("05") < SubSecond("5"))
        assertEquals(SubSecond("5"), SubSecond("5"))
    }
}
