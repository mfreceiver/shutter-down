// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.imaging

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.vectory.shutterdown.core.AssetInspectionException
import cn.vectory.shutterdown.core.AssetInspectionReason.IMAGE_DATA_INVALID
import cn.vectory.shutterdown.core.AssetInspectionReason.IMAGE_DECODE_UNPROVEN
import cn.vectory.shutterdown.core.CaptureTime
import cn.vectory.shutterdown.core.TimeConfidence
import cn.vectory.shutterdown.core.TimeSource
import cn.vectory.shutterdown.core.VaultResult
import cn.vectory.shutterdown.platform.media.PrivateExifReader
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.zip.CRC32

/**
 * Canonical-missing policy (2026-11-02,amends the old strict-absence policy):
 * a missing EXIF Orientation (-1) or an explicit 0 with correct pixel direction — with or without
 * ICC/XMP and other container segments — is the user's normal camera output and resolves to
 * NORMAL (1). Import/render must never block on it or report ORIENTATION_UNPROVEN; only illegal
 * values (e.g. 9) stay IMAGE_DATA_INVALID. New synthetic private fixtures; writing/compiling these
 * is NOT a real-device pass.
 */
@RunWith(AndroidJUnit4::class)
class ExifMissingOrientationDeviceTest {
    private val renderer = AndroidImageRenderer(64L * 1024 * 1024)
    private val captureTime = CaptureTime(
        LocalDateTime.of(2026, 12, 13, 9, 5, 7), null, ZoneOffset.UTC,
        TimeSource.EXIF_DATE_TIME_ORIGINAL, TimeConfidence.CAMERA_ORIGINAL,
    )

    @Test fun noExifBitmapPngAndJpegNormalizeWithoutChangingSourceBytes() = fixture { directory ->
        for ((extension, format) in listOf("png" to Bitmap.CompressFormat.PNG, "jpg" to Bitmap.CompressFormat.JPEG)) {
            val source = File(directory, "missing.$extension"); image(source, format)
            val hash = sha(source)
            val exif = ExifInterface(source)
            // Actual 1.4.1 compatibility insertion that the old null-only fallback rejected.
            assertEquals(0, exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, -1))
            assertTrue(source.inputStream().use { ImageContainerAudit.hasNoExif(it) })
            assertEquals(1, PrivateExifReader().inspect(source).orientation)
            val processed = File(directory, "processed-$extension.png")
            val edited = success(renderer.renderPng(source, processed,
                EditSpec(originalOrientedWidth = 80, originalOrientedHeight = 40)))
            assertEquals(80, edited.width); assertEquals(40, edited.height)
            assertEquals(1, PrivateExifReader().inspect(processed).orientation)
            val uploaded = File(directory, "upload-$extension.jpg")
            success(renderer.exportJpeg(processed, uploaded, captureTime))
            uploaded.inputStream().use { assertTrue(JpegInspector.requireUploadFormat(it, PixelSize(80, 40)).exif!!.conformsUploadAllowlist()) }
            val decoded = BitmapFactory.decodeFile(uploaded.path)!!
            try {
                assertTrue(Color.red(decoded.getPixel(10, 10)) > 220)
                assertTrue(Color.blue(decoded.getPixel(70, 30)) > 220)
            } finally { decoded.recycle() }
            assertEquals(hash, sha(source))
        }
    }

    /** Explicit 0 is the user's canonical camera style (direction baked into pixels), never a rejection. */
    @Test fun explicitZeroIsCanonicalNormalWhileNineStaysInvalid() = fixture { directory ->
        val zero = File(directory, "explicit-0.jpg"); image(zero, Bitmap.CompressFormat.JPEG)
        ExifInterface(zero).apply { setAttribute(ExifInterface.TAG_ORIENTATION, "0"); saveAttributes() }
        assertEquals(0, ExifInterface(zero).getAttributeInt(ExifInterface.TAG_ORIENTATION, -1))
        val hashZero = sha(zero)
        assertEquals(1, PrivateExifReader().inspect(zero).orientation)
        val output = File(directory, "rendered-0.png")
        success(renderer.renderPng(zero, output, EditSpec(originalOrientedWidth = 80, originalOrientedHeight = 40)))
        assertTrue(output.exists()); assertEquals(hashZero, sha(zero))

        val nine = File(directory, "explicit-9.jpg"); image(nine, Bitmap.CompressFormat.JPEG)
        ExifInterface(nine).apply { setAttribute(ExifInterface.TAG_ORIENTATION, "9"); saveAttributes() }
        assertEquals(9, ExifInterface(nine).getAttributeInt(ExifInterface.TAG_ORIENTATION, -1))
        val hashNine = sha(nine)
        issue(IMAGE_DATA_INVALID) { PrivateExifReader().inspect(nine) }
        val rejected = File(directory, "rejected-9.png")
        assertEquals(VaultResult.Rejected(IMAGE_DATA_INVALID.name),
            renderer.renderPng(nine, rejected, EditSpec(originalOrientedWidth = 80, originalOrientedHeight = 40)))
        assertFalse(rejected.exists()); assertEquals(hashNine, sha(nine))
    }

    /**
     * EXIF present but Orientation absent (or an unparseable/malformed direction field) used to be
     * IMAGE_ORIENTATION_UNPROVEN. Under the canonical-missing policy these are NORMAL (1): real
     * camera output frequently carries ICC/XMP/MPF segments and no usable Orientation tag.
     */
    @Test fun exifWithoutReadableDirectionIsCanonicalNormalAndStillExportsCleanJpeg() = fixture { directory ->
        val raw = File(directory, "base.jpg"); image(raw, Bitmap.CompressFormat.JPEG)
        val jpeg = raw.readBytes()
        val noOrientation = b(73, 73, 42, 0, 8, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        // TIFF Orientation type=13 is not a legal SHORT/ULONG direction field; ExifInterface may skip it.
        val malformed = b(73, 73, 42, 0, 8, 0, 0, 0, 1, 0, 18, 1, 13, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        for ((index, tiff) in listOf(noOrientation, malformed).withIndex()) {
            val source = File(directory, "present-exif-$index.jpg").apply {
                writeBytes(jpeg.copyOfRange(0, 2) + app1(b(69, 120, 105, 102, 0, 0) + tiff) + jpeg.copyOfRange(2, jpeg.size))
            }
            assertEquals(0, ExifInterface(source).getAttributeInt(ExifInterface.TAG_ORIENTATION, -1))
            assertFalse(source.inputStream().use { ImageContainerAudit.hasNoExif(it) })
            val hash = sha(source)
            assertEquals(1, PrivateExifReader().inspect(source).orientation)
            val output = File(directory, "export-$index.jpg")
            success(renderer.exportJpeg(source, output, captureTime))
            output.inputStream().use { assertTrue(JpegInspector.requireUploadFormat(it, PixelSize(80, 40)).exif!!.conformsUploadAllowlist()) }
            assertEquals(hash, sha(source))
        }
    }

    /**
     * Truncated container stays a structural-data problem: the raw audit itself still rejects it,
     * and the reader may only fail with DECODE_UNPROVEN (or succeed with NORMAL) — never an
     * orientation verdict. Verified upload output stays EXIF-free whenever an output exists.
     */
    @Test fun truncatedNoExifPngIsNeverAnOrientationVerdict() = fixture { directory ->
        val source = File(directory, "truncated.png"); image(source, Bitmap.CompressFormat.PNG)
        val bytes = source.readBytes()
        source.writeBytes(bytes.copyOf(bytes.size - 1)) // IEND CRC incomplete, not positive absence evidence.
        val hash = sha(source)
        issue(IMAGE_DATA_INVALID) { source.inputStream().use { ImageContainerAudit.hasNoExif(it) } }
        try {
            assertEquals(1, PrivateExifReader().inspect(source).orientation)
        } catch (error: AssetInspectionException) {
            assertEquals(IMAGE_DECODE_UNPROVEN, error.reason)
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true; BitmapFactory.decodeFile(source.path, this) }
        val output = File(directory, "maybe-written.jpg")
        val result = renderer.exportJpeg(source, output, captureTime)
        // 2026-11-05: non-sRGB colour spaces are CONVERTED by the renderer, never rejected —
        // only an undecodable header (no dimensions) remains Unsupported.
        val unsupportedHeader = bounds.outWidth <= 0 || bounds.outHeight <= 0
        when {
            unsupportedHeader -> assertTrue(result is VaultResult.Unsupported)
            result is VaultResult.Success -> output.inputStream().use {
                assertTrue(JpegInspector.requireUploadFormat(it, PixelSize(80, 40)).exif!!.conformsUploadAllowlist()) }
            else -> assertTrue(result is VaultResult.Unsupported)
        }
        assertFalse(result is VaultResult.NeedsValidation)
        if (result !is VaultResult.Success) assertFalse(output.exists())
        assertEquals(hash, sha(source))
    }

    /**
     * Unknown PNG carrier chunks used to be IMAGE_METADATA_UNPROVEN / IMAGE_FORMAT_UNSUPPORTED
     * import blockers (strict absence audit). Since 2026-11-05 the import audit is lenient too:
     * unexpected-but-decodable carriers simply cannot prove EXIF absence, so hasNoExif is false,
     * import resolves NORMAL (1) and rendering succeeds.
     */
    @Test fun unknownPngCarrierAndUnsupportedPngTextImportAsCanonicalNormal() {
        carrierFixture("abCD", b())
        carrierFixture("tEXt", "Comment\u0000fixture".toByteArray())
    }

    @Test fun privateInspectorDoesNotCallUndecodableBytesProvenInvalidImageData() = fixture { directory ->
        val source = File(directory, "undecodable.bin").apply { writeBytes(ByteArray(8)) }
        val hash = sha(source)
        issue(IMAGE_DECODE_UNPROVEN) { PrivateExifReader().inspect(source) }
        val output = File(directory, "not-decoded.jpg")
        assertEquals(VaultResult.Unsupported("image format not decodable"), renderer.exportJpeg(source, output, captureTime))
        assertFalse(output.exists()); assertEquals(hash, sha(source))
    }

    /** Container chunks irrelevant to orientation; the lenient audit cannot prove EXIF absence for them. */
    private fun carrierFixture(name: String, data: ByteArray) = fixture { directory ->
        val source = File(directory, "metadata.png"); image(source, Bitmap.CompressFormat.PNG)
        val original = source.readBytes()
        assertArrayEquals("IHDR".toByteArray(), original.copyOfRange(12, 16))
        source.writeBytes(original.copyOfRange(0, 33) + pngChunk(name, data) + original.copyOfRange(33, original.size))
        val hash = sha(source)
        val decoded = BitmapFactory.decodeFile(source.path) ?: error("fixture codec unavailable")
        try {
            assertEquals(80, decoded.width); assertEquals(40, decoded.height)
            assertTrue(Color.red(decoded.getPixel(10, 10)) > 220)
            assertTrue(Color.blue(decoded.getPixel(70, 30)) > 220)
        } finally { decoded.recycle() }
        // The standalone audit degrades unexpected carriers to "absence unproven" (false)…
        assertFalse(source.inputStream().use { ImageContainerAudit.hasNoExif(it) })
        // …but import and render no longer care: canonical NORMAL, no UNPROVEN verdict.
        assertEquals(1, PrivateExifReader().inspect(source).orientation)
        val output = File(directory, "rendered-carrier.png")
        success(renderer.renderPng(source, output, EditSpec(originalOrientedWidth = 80, originalOrientedHeight = 40)))
        assertTrue(output.exists()); assertEquals(hash, sha(source))
    }

    private fun issue(reason: cn.vectory.shutterdown.core.AssetInspectionReason, block: () -> Unit) {
        assertEquals(reason, assertThrows(AssetInspectionException::class.java) { block() }.reason)
    }
    private fun image(file: File, format: Bitmap.CompressFormat) {
        val bitmap = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.BLUE)
            for (y in 0..39) for (x in 0..39) bitmap.setPixel(x, y, Color.RED)
            file.outputStream().use { assertTrue(bitmap.compress(format, 95, it)) }
        } finally { bitmap.recycle() }
    }
    private fun b(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    private fun app1(data: ByteArray) = ByteArrayOutputStream().apply {
        DataOutputStream(this).apply { writeByte(255); writeByte(225); writeShort(data.size + 2); write(data) }
    }.toByteArray()
    private fun pngChunk(name: String, data: ByteArray) = ByteArrayOutputStream().apply {
        val type = name.toByteArray(Charsets.US_ASCII)
        DataOutputStream(this).apply {
            writeInt(data.size); write(type); write(data)
            writeInt(CRC32().apply { update(type); update(data) }.value.toInt())
        }
    }.toByteArray()
    private fun <T> success(result: VaultResult<T>): T = (result as? VaultResult.Success)?.value ?: error("Expected success, got $result")
    private fun sha(file: File) = file.inputStream().use { stream ->
        val digest = MessageDigest.getInstance("SHA-256"); val buffer = ByteArray(4096)
        while (true) { val count = stream.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        digest.digest().toList()
    }
    private inline fun fixture(block: (File) -> Unit) {
        val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "orientation-fixture-${UUID.randomUUID()}")
        check(directory.mkdir())
        try { block(directory) } finally { directory.walkBottomUp().forEach { it.delete() } }
    }
}
