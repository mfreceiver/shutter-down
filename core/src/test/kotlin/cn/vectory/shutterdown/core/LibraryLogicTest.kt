// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

class LibraryLogicTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private fun photo(
        id: String,
        state: LibraryState = LibraryState.ACTIVE,
        captureTime: CaptureTime? = null,
        importedAt: Instant = Instant.EPOCH,
    ): Photo {
        val asset = Asset(id, File("/tmp/$id"), "image/png", 4, 3, 1, Fingerprint("sha-$id", 1))
        return Photo(id, 0, asset, null, "$id.png", "identity-$id", captureTime, true, null,
            state, SourceEvidence.UNVERIFIED, SourceDeleteState.NOT_ELIGIBLE, importedAt, null)
    }

    private fun capture(date: LocalDate, hour: Int = 12, subSecond: SubSecond? = null) =
        CaptureTime(LocalDateTime.of(date, LocalTime.of(hour, 0)), subSecond, null,
            TimeSource.EXIF_DATE_TIME_ORIGINAL, TimeConfidence.CAMERA_ORIGINAL)

    @Test fun `selection snapshot freezes ids and drops vanished photos`() {
        val snapshot = SelectionSnapshot(listOf("a", "b", "c"))
        val photos = listOf(photo("a"), photo("c"), photo("new"))
        assertEquals(setOf("a", "c"), snapshot.existingIn(photos).toSet())
    }

    // ---- 底部双 tab（2026-11-03）：图库 / 待上传 ----

    @Test fun `two-state view maps by pending send membership`() {
        val a = photo("a") // 在库、未被未终态任务引用 → 图库
        val b = photo("b") // 被未终态上传任务引用 → 待上传
        val pending = setOf("b")
        assertEquals(LibraryView.LIBRARY, viewOf(a, pending))
        assertEquals(LibraryView.PENDING_UPLOAD, viewOf(b, pending))
    }

    @Test fun `two-state view hides deleted and non-active photos`() {
        assertNull("逻辑删除的照片两态都不可见", viewOf(photo("d").copy(deletedAt = Instant.EPOCH), emptySet()))
        assertNull("非 ACTIVE（如成功待清除）的照片两态都不可见", viewOf(photo("e", state = LibraryState.DELETE_QUEUED), emptySet()))
        assertNull(viewOf(photo("f", state = LibraryState.ARCHIVED), emptySet()))
    }

    @Test fun `filterByView splits the two tabs`() {
        val photos = listOf(photo("a"), photo("b"), photo("c").copy(deletedAt = Instant.EPOCH))
        val pending = setOf("b")
        assertEquals(listOf("a"), filterByView(photos, LibraryView.LIBRARY, pending).map { it.id })
        assertEquals(listOf("b"), filterByView(photos, LibraryView.PENDING_UPLOAD, pending).map { it.id })
    }

    // ---- 图库排序：拍摄日期倒序，缺时间最底 ----

    @Test fun `sortLibraryPhotos orders capture time descending with missing last`() {
        val d1 = photo("d1", captureTime = capture(LocalDate.of(2026, 11, 1)))
        val d3 = photo("d3", captureTime = capture(LocalDate.of(2026, 11, 3)))
        val d2 = photo("d2", captureTime = capture(LocalDate.of(2026, 11, 2)))
        val none = photo("none")
        val ordered = sortLibraryPhotos(listOf(d1, none, d3, d2))
        assertEquals(listOf("d3", "d2", "d1", "none"), ordered.map { it.id })
    }

    @Test fun `sortLibraryPhotos breaks ties by subsecond then import time then id`() {
        val day = LocalDate.of(2026, 11, 1)
        val late = photo("late", captureTime = capture(day, subSecond = SubSecond("9000")),
            importedAt = Instant.EPOCH)
        val early = photo("early", captureTime = capture(day, subSecond = SubSecond("1000")),
            importedAt = Instant.ofEpochSecond(999))
        assertEquals(listOf("late", "early"), sortLibraryPhotos(listOf(early, late)).map { it.id })
        // 同拍摄时间：导入新的在前
        val oldImport = photo("a", captureTime = capture(day), importedAt = Instant.EPOCH)
        val newImport = photo("b", captureTime = capture(day), importedAt = Instant.ofEpochSecond(50))
        assertEquals(listOf("b", "a"), sortLibraryPhotos(listOf(oldImport, newImport)).map { it.id })
    }

    // ---- 图库分组（2026-11-03）：默认导入时间（组新在上），可选拍摄日期/不分组 ----

    private fun at(date: LocalDate, hour: Int): Instant = date.atTime(hour, 0).atZone(zone).toInstant()

    @Test fun `import groups order newest first regardless of capture order`() {
        val photos = listOf(
            photo("newCap", captureTime = capture(LocalDate.of(2026, 10, 1)), importedAt = at(LocalDate.of(2026, 11, 3), 9)),
            photo("oldImport", captureTime = capture(LocalDate.of(2026, 11, 2)), importedAt = at(LocalDate.of(2026, 11, 1), 9)),
        )
        val groups = libraryGroups(photos, LibraryGroupMode.IMPORT_TIME, zone)
        assertEquals(2, groups.size)
        assertEquals("2026-11-03 导入", groups[0].title)
        assertEquals("2026-11-01 导入", groups[1].title)
        assertEquals(listOf("newCap"), groups[0].photos.map { it.id })
    }

    @Test fun `capture groups order newest first and missing time goes last as its own group`() {
        val photos = listOf(
            photo("nov1", captureTime = capture(LocalDate.of(2026, 11, 1)), importedAt = at(LocalDate.of(2026, 10, 1), 9)),
            photo("nov2", captureTime = capture(LocalDate.of(2026, 11, 2)), importedAt = at(LocalDate.of(2026, 10, 1), 9)),
            photo("none"),
        )
        val groups = libraryGroups(photos, LibraryGroupMode.CAPTURE_TIME, zone)
        assertEquals(listOf("2026-11-02", "2026-11-01", "缺时间"), groups.map { it.title })
        assertEquals(listOf("none"), groups.last().photos.map { it.id })
        assertTrue(groups.all { it.showHeader })
    }

    @Test fun `none mode is a single headerless group preserving sort order`() {
        val photos = listOf(
            photo("new", captureTime = capture(LocalDate.of(2026, 11, 2))),
            photo("old", captureTime = capture(LocalDate.of(2026, 11, 1))),
        )
        val groups = libraryGroups(photos, LibraryGroupMode.NONE, zone)
        assertEquals(1, groups.size)
        assertEquals(false, groups[0].showHeader)
        assertEquals(listOf("new", "old"), groups[0].photos.map { it.id })
    }
}
