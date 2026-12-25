// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.imaging

import cn.vectory.shutterdown.core.AssetInspectionException
import cn.vectory.shutterdown.core.AssetInspectionReason.IMAGE_DATA_INVALID
import cn.vectory.shutterdown.core.CaptureTime
import cn.vectory.shutterdown.core.CaptureTimeParser
import cn.vectory.shutterdown.core.SubSecond
import cn.vectory.shutterdown.core.TimeConfidence
import cn.vectory.shutterdown.core.TimeSource
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.LocalDateTime
import java.time.ZoneOffset

/** Synthetic JPEG MARKER fixtures only. These do not claim that any Android codec or colour path passed. */
class JpegInspectorTest {
    private val allowed = ExifCaptureTime("2026:12:13 09:05:07", "123", "+08:00")
    private val allowedSegment = MinimalExifWriter.segment(allowed)

    @Test fun acceptsCaptureTimeOnlyExif() {
        val info = JpegInspector.requireUploadFormat(stream(jpeg()), PixelSize(40, 20))
        assertEquals(8, info.precision); assertEquals(3, info.components); assertTrue(info.hasExif)
        assertEquals(allowed, info.exif?.capture)
        assertTrue(info.exif!!.conformsUploadAllowlist())
    }

    @Test fun writerSegmentRoundTripsThroughTheAllowlistReader() {
        val tiff = allowedSegment.copyOfRange(10, allowedSegment.size)
        val structure = requireNotNull(ExifAllowlistReader.read(tiff))
        assertEquals(allowed, structure.capture)
        assertEquals(setOf(UploadExifTags.EXIF_IFD), structure.ifd0Tags)
        assertEquals(setOf(UploadExifTags.DATE_TIME_ORIGINAL, UploadExifTags.SUB_SEC_TIME_ORIGINAL,
            UploadExifTags.OFFSET_TIME_ORIGINAL), structure.exifIfdTags)
        assertTrue(structure.conformsUploadAllowlist())
    }

    @Test fun detectsExifBeforeAndAfterScan() {
        for (after in listOf(false, true)) {
            val bytes = jpeg(exifBefore = !after, exifAfter = after)
            assertTrue(JpegInspector.inspect(stream(bytes)).hasExif)
            assertEquals(allowed, JpegInspector.inspect(stream(bytes)).exif?.capture)
        }
    }

    @Test fun rejectsNonAllowlistedMetadataSegments() {
        // Non-EXIF APP1 (XMP) instead of the capture-time EXIF.
        val xmp = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
        rejected(jpeg(exif = xmp))
        // ICC profile APP2 anywhere in the file.
        rejected(jpeg(app2 = true))
        // A second APP1 segment.
        rejected(jpeg(exifBefore = true, exifAfter = true))
    }

    @Test fun rejectsExifWithGpsThumbnailOrForeignTags() {
        val payload = allowedSegment.copyOfRange(4, allowedSegment.size)
        // IFD0 tag rewritten to GPS IFD (0x8825): the pointer is gone and GPS presence must fail closed.
        rejected(jpeg(exif = payload.copyOf().also { it[16] = 0x88.toByte(); it[17] = 0x25.toByte() }))
        // IFD0 tag rewritten to Make (0x010F): camera model leakage.
        rejected(jpeg(exif = payload.copyOf().also { it[16] = 0x01.toByte(); it[17] = 0x0F.toByte() }))
        // IFD0 next-IFD pointer made non-zero: a thumbnail IFD is forbidden.
        rejected(jpeg(exif = payload.copyOf().also { it[31] = 1 }))
        // Exif IFD entry tag rewritten to DateTimeDigitized (0x9004): only DateTimeOriginal is allowed.
        rejected(jpeg(exif = payload.copyOf().also { it[34] = 0x90.toByte(); it[35] = 0x04.toByte() }))
    }

    @Test fun writerProducesIndependentExpectedBytes() {
        val segment = MinimalExifWriter.segment(ExifCaptureTime("2026:12:13 09:05:07", null, null))
        val expected = "FFE10048" + "457869660000" + "4D4D002A00000008" + "0001" +
            "87690004000000010000001A" + "00000000" + "0001" +
            "90030002000000140000002C" + "00000000" +
            "323032363A31323A31332030393A30353A303700"
        assertEquals(expected, segment.joinToString("") { "%02X".format(it) })
    }

    @Test fun writerStripsEncoderApp0App2AndCom() {
        val bytes = jpeg(exifBefore = false, exifAfter = true, app0 = true, app2 = true, com = true)
        val file = java.io.File.createTempFile("exif-writer", ".jpg").apply { deleteOnExit(); writeBytes(bytes) }
        MinimalExifWriter.write(file, CaptureTime(
            LocalDateTime.of(2026, 12, 13, 9, 5, 7), null, ZoneOffset.ofHours(8),
            TimeSource.EXIF_DATE_TIME_ORIGINAL, TimeConfidence.CAMERA_ORIGINAL,
        ))
        val info = file.inputStream().use { JpegInspector.requireUploadFormat(it, PixelSize(40, 20)) }
        assertEquals(0, info.app0Count)
        assertEquals(0, info.comCount)
        assertFalse(info.foreignApp)
        assertEquals("+08:00", info.exif?.capture?.offsetTimeOriginal)
    }

    @Test fun utcOffsetIsWrittenAsPlusZeroZeroZeroZero() {
        val time = CaptureTime(
            LocalDateTime.of(2026, 12, 13, 9, 5, 7), null, ZoneOffset.UTC,
            TimeSource.EXIF_DATE_TIME_ORIGINAL, TimeConfidence.CAMERA_ORIGINAL,
        )
        assertEquals("+00:00", CaptureTimeParser.exifOffsetTimeOriginal(time))
        val structure = requireNotNull(ExifAllowlistReader.read(
            MinimalExifWriter.segment(ExifCaptureTime.of(time)).copyOfRange(10, MinimalExifWriter.segment(ExifCaptureTime.of(time)).size),
        ))
        assertEquals("+00:00", structure.capture?.offsetTimeOriginal)
    }

    @Test fun acceptsLongSubSecondDigits() {
        val capture = ExifCaptureTime("2026:12:13 09:05:07", "1234567890123", "+08:00")
        val segment = MinimalExifWriter.segment(capture)
        val info = JpegInspector.requireUploadFormat(stream(jpeg(exif = segment.copyOfRange(4, segment.size))), PixelSize(40, 20))
        assertEquals("1234567890123", info.exif?.capture?.subSecTimeOriginal)
    }

    @Test fun rejectsUnconsumedTrailingBytesInsideExif() {
        val payload = allowedSegment.copyOfRange(4, allowedSegment.size)
        rejected(jpeg(exif = payload + byteArrayOf(0)))
    }

    @Test fun rejectsOverlappingExifValueArea() {
        val payload = allowedSegment.copyOfRange(4, allowedSegment.size)
        // DateTimeOriginal value offset (TIFF 44 ⇒ payload 50) pointed at the Exif IFD itself.
        rejected(jpeg(exif = payload.copyOf().also { it[50] = 0; it[51] = 0; it[52] = 0; it[53] = 0x1A }))
    }

    @Test fun rejectsUnreferencedHoleInsideTiffBlock() {
        val segment = MinimalExifWriter.segment(ExifCaptureTime("2026:12:13 09:05:07", null, null))
        val payload = segment.copyOfRange(4, segment.size)
        // Insert 8 zero bytes between IFD0 and the Exif IFD, then shift both pointers by 8.
        val holed = payload.copyOfRange(0, 36) + ByteArray(8) + payload.copyOfRange(36, payload.size)
        holed[30] = 0; holed[31] = 0; holed[32] = 0; holed[33] = 34          // IFD0 → Exif IFD (26 ⇒ 34)
        holed[50] = 0; holed[51] = 0; holed[52] = 0; holed[53] = 52          // DateTimeOriginal value (44 ⇒ 52)
        rejected(jpeg(exif = holed))
    }

    @Test fun writerTruncatesSubSecondDigitsToApp1Budget() {
        val time = CaptureTime(
            LocalDateTime.of(2026, 12, 13, 9, 5, 7), SubSecond("123456789012345678901234567890123"),
            ZoneOffset.UTC, TimeSource.EXIF_DATE_TIME_ORIGINAL, TimeConfidence.CAMERA_ORIGINAL,
        )
        val capture = ExifCaptureTime.of(time)
        assertEquals("12345678901234567890123456789012", capture.subSecTimeOriginal)
        val segment = MinimalExifWriter.segment(capture)
        val info = JpegInspector.requireUploadFormat(stream(jpeg(exif = segment.copyOfRange(4, segment.size))), PixelSize(40, 20))
        assertEquals(32, info.exif?.capture?.subSecTimeOriginal?.length)
    }

    @Test fun rejectsNonZeroInlineValuePadding() {
        val shortSubSec = MinimalExifWriter.segment(ExifCaptureTime("2026:12:13 09:05:07", "1", null))
        val payload = shortSubSec.copyOfRange(4, shortSubSec.size)
        // SubSecTimeOriginal count=2 inline at TIFF 48 ⇒ payload 54; bytes 56..57 are padding.
        rejected(jpeg(exif = payload.copyOf().also { it[56] = 1 }))
    }

    @Test fun rejectsApp0AndCommentSegments() {
        rejected(jpeg(app0 = true))
        rejected(jpeg(com = true))
    }

    @Test fun rejectsMissingOrMalformedExif() {
        rejected(jpeg(exif = null))
        // Header claims Exif but the TIFF block is truncated.
        rejected(jpeg(exif = allowedSegment.copyOfRange(4, 12)))
    }

    @Test fun rejectsChangedDimensions() {
        assertThrows(IllegalArgumentException::class.java) { JpegInspector.requireUploadFormat(stream(jpeg()), PixelSize(20, 40)) }
    }

    @Test fun rejectsHighPrecisionAndGrayscale() {
        for (bytes in listOf(jpeg(precision = 12), jpeg(components = 1)))
            assertThrows(IllegalArgumentException::class.java) { JpegInspector.requireUploadFormat(stream(bytes), PixelSize(40, 20)) }
    }

    @Test fun rejectsTruncationMissingScanAndTrailingBytes() {
        val valid = jpeg()
        invalid { JpegInspector.inspect(stream(valid.copyOf(valid.size - 1))) }
        invalid { JpegInspector.inspect(stream(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte()))) }
        invalid { JpegInspector.inspect(stream(valid + byteArrayOf(1))) }
    }

    @Test fun rejectsInvalidSegmentLengthAndNonJpeg() {
        invalid { JpegInspector.inspect(stream(byteArrayOf(0, 0))) }
        invalid { JpegInspector.inspect(stream(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe1.toByte(), 0, 1))) }
    }

    private fun rejected(bytes: ByteArray) {
        assertThrows(IllegalArgumentException::class.java) { JpegInspector.requireUploadFormat(stream(bytes), PixelSize(40, 20)) }
    }

    private fun invalid(block: () -> Unit) {
        assertEquals(IMAGE_DATA_INVALID, assertThrows(AssetInspectionException::class.java) { block() }.reason)
    }
    private fun stream(bytes: ByteArray) = ByteArrayInputStream(bytes)
    private fun jpeg(
        exifBefore: Boolean = false,
        exifAfter: Boolean = false,
        precision: Int = 8,
        components: Int = 3,
        /** APP1 payload without marker/length; null omits APP1 entirely. */
        exif: ByteArray? = allowedSegment.copyOfRange(4, allowedSegment.size),
        app2: Boolean = false,
        app0: Boolean = false,
        com: Boolean = false,
    ): ByteArray = ByteArrayOutputStream().apply {
        fun marker(value: Int) { write(0xff); write(value) }
        fun segment(value: Int, data: ByteArray) { marker(value); write((data.size + 2) ushr 8); write((data.size + 2) and 0xff); write(data) }
        marker(0xd8)
        if (app0) segment(0xe0, ByteArray(16))
        if (com) segment(0xfe, "note".toByteArray())
        if (exif != null && (exifBefore || !exifAfter)) segment(0xe1, exif)
        if (app2) segment(0xe2, ByteArray(32))
        val frame = ByteArrayOutputStream().apply {
            write(precision); write(0); write(20); write(0); write(40); write(components)
            repeat(components) { write(it + 1); write(0x11); write(0) }
        }.toByteArray()
        segment(0xc0, frame)
        segment(0xda, byteArrayOf(1, 1, 0, 0, 63, 0))
        // Valid marker escaping and a restart marker in the entropy region.
        write(byteArrayOf(1, 0xff.toByte(), 0, 2, 0xff.toByte(), 0xd0.toByte(), 3))
        if (exifAfter && exif != null) segment(0xe1, exif)
        marker(0xd9)
    }.toByteArray()
}
