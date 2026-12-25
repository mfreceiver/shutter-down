// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.imaging

import cn.vectory.shutterdown.core.AssetInspectionException
import cn.vectory.shutterdown.core.AssetInspectionReason
import cn.vectory.shutterdown.core.AssetInspectionReason.IMAGE_DATA_INVALID
import cn.vectory.shutterdown.core.AssetInspectionReason.IMAGE_FORMAT_UNSUPPORTED
import cn.vectory.shutterdown.core.AssetInspectionReason.IMAGE_INSPECTION_RESOURCE_LIMIT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream

/** Container framing fixtures, NOT evidence that a real Android codec/render/device passed. */
class ImageContainerAuditTest {
    @Test fun completeNoExifJpegAndPngAreAcceptedWithShortReads() {
        for (bytes in listOf(jpeg(), png("IHDR" to header(), "IDAT" to pixels(), "IEND" to b()))) {
            val shortReads = object : FilterInputStream(ByteArrayInputStream(bytes)) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int = super.read(buffer, offset, minOf(length, 3))
            }
            assertTrue(ImageContainerAudit.hasNoExif(shortReads))
        }
    }

    @Test fun exifApp1BeforeAndAfterScanNeverProvesAbsence() {
        val exif = segment(0xe1, b(69, 120, 105, 102, 0, 0, 1))
        assertFalse(audit(jpeg(before = exif)))
        assertFalse(audit(jpeg(after = exif)))
        assertFalse(audit(jpeg(before = exif, after = exif)))
    }

    @Test fun anyUnknownApp1IncludingXmpIsUnprovenAndThusNotMissing() {
        for (data in listOf(b(), "http://ns.adobe.com/xap/1.0/".toByteArray(), b(69, 120, 105, 102, 0))) {
            assertFalse(audit(jpeg(before = segment(0xe1, data))))
            assertFalse(audit(jpeg(after = segment(0xe1, data))))
        }
    }

    @Test fun structuralCorruptionStillRejectsWhileUnsupportedFramingDegrades() {
        // Original scanner counterexample: short SOF missing all component descriptors, empty SOS.
        reject(b(255, 216, 255, 192, 0, 8, 8, 0, 1, 0, 1, 3, 255, 218, 0, 2, 255, 217))
        reject(jpeg(frame = b(8, 0, 1, 0, 1, 3)))
        reject(jpeg(scan = b()))
        reject(jpeg(scan = b(1, 9, 0, 0, 63, 0)))
        // 2026-11-05: unexpected-but-decodable structures degrade to "absence unproven" (false).
        assertFalse(audit(jpeg(before = b(255, 0))))
        assertFalse(audit(jpeg(frameMarker = 0xc2)))
    }

    @Test fun jpegMustHaveUniqueEndAndNoConcatenationOrTruncation() {
        val good = jpeg()
        reject(good + b(0))
        reject(good + good)
        reject(good.copyOf(good.size - 1))
        reject(good.copyOf(good.size - 2))
        reject(b(255, 216, 255, 217))
    }

    @Test fun incompleteScanCoverageWithExifIsFalseNotRejectedButOverlapStillRejects() {
        // 2026-11-05 semantics: a scan set that never covers every frame component is no longer a
        // rejection at EOI — incomplete coverage only matters for absence proofs; when an EXIF APP1
        // exists the answer is false (hasExif=true ⇒ absence unproven), never DATA_INVALID.
        // Overlapping scans (same component id twice) are still DATA_INVALID.
        val exif = segment(0xe1, b(69, 120, 105, 102, 0, 0, 1))
        assertFalse(audit(jpeg(before = exif, scan = b(1, 1, 0, 0, 63, 0))))
        // Without EXIF the incomplete-but-otherwise-well-formed file is a positive absence verdict:
        // the traversal covered the whole file, so coverage completeness is the decoder's problem.
        assertTrue(audit(jpeg(scan = b(1, 1, 0, 0, 63, 0))))
        // Overlap stays strict even with EXIF present: the same component scanned twice.
        reject(jpeg(before = exif, scan = b(1, 1, 0, 0, 63, 0), scans = 2))
    }

    @Test fun pngExifAnywhereOrMalformedExifCannotBecomeMissing() {
        val ihdr = "IHDR" to header(); val idat = "IDAT" to pixels(); val end = "IEND" to b()
        assertFalse(audit(png(ihdr, "eXIf" to b(), idat, end)))
        assertFalse(audit(png(ihdr, idat, "eXIf" to b(0, 1, 2), end)))
        assertFalse(audit(png(ihdr, "eXIf" to b(), idat, "eXIf" to b(), end)))
    }

    @Test fun pngCrcTruncationTrailingAndConcatenationFailClosed() {
        val good = png("IHDR" to header(), "IDAT" to pixels(), "IEND" to b())
        val badCrc = good.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        reject(badCrc)
        reject(good.copyOf(good.size - 1))
        reject(good + b(0))
        reject(good + good)
    }

    @Test fun pngHeaderDataOrderAndPaletteRelationsAreValidated() {
        val ihdr = "IHDR" to header(); val idat = "IDAT" to pixels(); val end = "IEND" to b()
        reject(png(idat, ihdr, end))
        reject(png(ihdr, ihdr, idat, end))
        reject(png("IHDR" to header(width = 0), idat, end))
        reject(png("IHDR" to header(depth = 3), idat, end))
        reject(png(ihdr, end))
        reject(png(ihdr, "IDAT" to b(), end))
        reject(png(ihdr, idat, "eXIf" to b(), idat, end))
        reject(png("IHDR" to header(color = 3), idat, end))
        reject(png(ihdr, idat, "PLTE" to b(0, 0, 0), end))
    }

    @Test fun pngUnknownCriticalAncillaryAnimationAndReservedBitRejected() {
        // Reserved-bit corruption stays IMAGE_DATA_INVALID; every unknown-but-well-formed carrier
        // is unexpected-not-invalid, so absence is unproven (2026-11-05 leniency).
        reject(png("IHDR" to header(), "a1Ca" to b(), "IDAT" to pixels(), "IEND" to b()), IMAGE_DATA_INVALID)
        for (name in listOf("ABCD", "abCD", "abca", "acTL", "fcTL", "fdAT", "iCCP", "tEXt", "exIf"))
            assertFalse(audit(png("IHDR" to header(), name to b(), "IDAT" to pixels(), "IEND" to b())))
        assertTrue(audit(png("IHDR" to header(), "sBIT" to b(8, 8, 8, 8), "sRGB" to b(0), "IDAT" to pixels(), "IEND" to b())))
    }

    @Test fun byteChunkMarkerAndScanLimitsRejectWithoutUnboundedAllocation() {
        val good = jpeg()
        issue(IMAGE_INSPECTION_RESOURCE_LIMIT) { ImageContainerAudit.hasNoExif(good.inputStream(), (good.size - 1).toLong()) }
        val hugeChunkHeader = b(137, 80, 78, 71, 13, 10, 26, 10) + ByteBuffer.allocate(4).putInt(64 * 1024 * 1024 + 1).array() + "IDAT".toByteArray()
        reject(hugeChunkHeader, IMAGE_INSPECTION_RESOURCE_LIMIT)
        val comments = ByteArrayOutputStream().apply { repeat(ImageContainerAudit.MAX_ELEMENTS) { write(segment(0xfe, b())) } }.toByteArray()
        reject(jpeg(before = comments), IMAGE_INSPECTION_RESOURCE_LIMIT)
        issue(IMAGE_INSPECTION_RESOURCE_LIMIT) { JpegInspector.inspect(jpeg(scans = 1025).inputStream()) }
    }

    @Test fun unknownIoAndCancellationAreNeverPositiveEvidence() {
        reject(ByteArray(8), IMAGE_FORMAT_UNSUPPORTED)
        val io = IOException("synthetic fixture I/O")
        assertSame(io, assertThrows(IOException::class.java) { ImageContainerAudit.hasNoExif(object : InputStream() {
            override fun read(): Int = throw io
        }) })
        try {
            Thread.currentThread().interrupt()
            assertThrows(CancellationException::class.java) { audit(jpeg()) }
        } finally { Thread.interrupted() }
    }

    @Test fun callerLimitAndAllocationParametersAreNotImageRefusals() {
        for (limit in listOf(0L, 7L, ImageContainerAudit.MAX_BYTES + 1))
            assertThrows(IllegalArgumentException::class.java) { ImageContainerAudit.hasNoExif(jpeg().inputStream(), limit) }
        assertThrows(IllegalArgumentException::class.java) { BoundedImageInput(b().inputStream(), 0) }
        for (length in listOf(-1, 65_534)) assertThrows(IllegalArgumentException::class.java) {
            BoundedImageInput(b().inputStream(), 8).bytes(length)
        }
    }

    @Test fun underlyingEofExceptionIsIoButReturnedEofIsInvalidData() {
        val eof = EOFException("underlying fixture I/O")
        assertSame(eof, assertThrows(EOFException::class.java) { ImageContainerAudit.hasNoExif(object : InputStream() {
            override fun read(): Int = throw eof
        }) })
        assertSame(eof, assertThrows(EOFException::class.java) { BoundedImageInput(object : InputStream() {
            override fun read(): Int = throw eof
        }, 8).consume(1, CRC32()) })
        reject(b(137, 80, 78, 71, 13, 10, 26))
        issue(IMAGE_DATA_INVALID) { BoundedImageInput(b().inputStream(), 8).byte() }
        issue(IMAGE_DATA_INVALID) { BoundedImageInput(b().inputStream(), 8).consume(1, CRC32()) }
    }

    @Test fun unsupportedPrecisionAndDnlDegradeWhileZeroComponentsStaysInvalid() {
        val fiveComponents = b(8, 0, 1, 0, 1, 5, 1, 17, 0, 2, 17, 0, 3, 17, 0, 4, 17, 0, 5, 17, 0)
        assertFalse(audit(jpeg(frame = fiveComponents)))
        assertFalse(audit(jpeg(frame = b(8, 0, 0, 0, 1, 1, 1, 17, 0))))
        assertFalse(audit(jpeg(frame = b(12, 0, 1, 0, 1, 1, 1, 17, 0))))
        reject(jpeg(frame = b(8, 0, 1, 0, 0, 1, 1, 17, 0)))
    }

    @Test fun duplicateKnownAncillaryIsDistinctFromUnknownCarrier() {
        val ihdr = "IHDR" to header(); val idat = "IDAT" to pixels(); val end = "IEND" to b()
        reject(png(ihdr, "sRGB" to b(0), "sRGB" to b(0), idat, end))
        assertFalse(audit(png(ihdr, "abCD" to b(), idat, end)))
    }

    private fun audit(bytes: ByteArray) = ImageContainerAudit.hasNoExif(bytes.inputStream())
    private fun issue(reason: AssetInspectionReason, block: () -> Unit) {
        assertEquals(reason, assertThrows(AssetInspectionException::class.java) { block() }.reason)
    }
    private fun reject(bytes: ByteArray, reason: AssetInspectionReason = IMAGE_DATA_INVALID) { issue(reason) { audit(bytes) } }
    private fun b(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    private fun segment(marker: Int, bytes: ByteArray) = ByteArrayOutputStream().apply {
        DataOutputStream(this).apply { writeByte(255); writeByte(marker); writeShort(bytes.size + 2); write(bytes) }
    }.toByteArray()
    private fun jpeg(before: ByteArray = b(), after: ByteArray = b(), frame: ByteArray = b(8, 0, 1, 0, 1, 3, 1, 17, 0, 2, 17, 0, 3, 17, 0),
                     scan: ByteArray = b(3, 1, 0, 2, 0, 3, 0, 0, 63, 0), frameMarker: Int = 0xc0, scans: Int = 1) = ByteArrayOutputStream().apply {
        write(b(255, 216)); write(before); write(segment(frameMarker, frame))
        repeat(scans) { write(segment(0xda, scan)); write(b(1, 255, 0, 2)) }
        write(after); write(b(255, 217))
    }.toByteArray()
    private fun header(width: Int = 1, depth: Int = 8, color: Int = 6) = ByteBuffer.allocate(13)
        .putInt(width).putInt(1).put(depth.toByte()).put(color.toByte()).put(0.toByte()).put(0.toByte()).put(0.toByte()).array()
    private fun pixels() = ByteArrayOutputStream().apply { DeflaterOutputStream(this).use { it.write(b(0, 255, 255, 255, 255)) } }.toByteArray()
    private fun png(vararg chunks: Pair<String, ByteArray>) = ByteArrayOutputStream().apply {
        write(b(137, 80, 78, 71, 13, 10, 26, 10))
        val output = DataOutputStream(this)
        for ((name, data) in chunks) {
            val type = name.toByteArray(Charsets.US_ASCII)
            output.writeInt(data.size); output.write(type); output.write(data)
            output.writeInt(CRC32().apply { update(type); update(data) }.value.toInt())
        }
    }.toByteArray()
}
