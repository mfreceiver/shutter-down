// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.imaging

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Paint
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.vectory.shutterdown.core.CaptureTime
import cn.vectory.shutterdown.core.SubSecond
import cn.vectory.shutterdown.core.TimeConfidence
import cn.vectory.shutterdown.core.TimeSource
import cn.vectory.shutterdown.core.VaultResult
import cn.vectory.shutterdown.platform.media.PrivateExifReader
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Real Bitmap/Canvas/Exif/codec fixtures. Not executed by writing/compiling them; needs separately authorized device. */
@RunWith(AndroidJUnit4::class)
class AndroidImageRendererDeviceTest {
    /** 2026-12-13 后的上传拍摄时间 fixture：整秒墙钟 + 亚秒 + 相机时区偏移。 */
    private val captureTime = CaptureTime(
        LocalDateTime.of(2026, 12, 13, 9, 5, 7), SubSecond("123"), ZoneOffset.ofHours(8),
        TimeSource.EXIF_DATE_TIME_ORIGINAL, TimeConfidence.CAMERA_ORIGINAL,
    )
    private val renderer = AndroidImageRenderer(64L * 1024 * 1024)

    @Test fun alphaIsWhiteJpegCarriesOnlyCaptureTimeExifAndNoResize() = fixture { directory ->
        val source = File(directory, "alpha.png")
        val bitmap = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.TRANSPARENT)
            Canvas(bitmap).drawRect(0f, 0f, 40f, 40f, Paint().apply { color = Color.RED })
            source.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
        val before = sha(source)
        val jpeg = File(directory, "upload.jpg")
        val result = success(renderer.exportJpeg(source, jpeg, captureTime))
        assertEquals(80, result.width); assertEquals(40, result.height)
        jpeg.inputStream().use {
            val info = JpegInspector.requireUploadFormat(it, PixelSize(80, 40))
            assertTrue(info.exif!!.conformsUploadAllowlist())
            assertEquals("2026:12:13 09:05:07", info.exif!!.capture?.dateTimeOriginal)
            assertEquals("123", info.exif!!.capture?.subSecTimeOriginal)
            assertEquals("+08:00", info.exif!!.capture?.offsetTimeOriginal)
        }
        val decoded = BitmapFactory.decodeFile(jpeg.path)!!
        try { near(Color.RED, decoded.getPixel(10, 20)); near(Color.WHITE, decoded.getPixel(70, 20)) }
        finally { decoded.recycle() }
        assertEquals(before, sha(source))
    }

    @Test fun allEightExifOrientationsAreReallyWrittenIntoPngPixels() = fixture { directory ->
        val expected = listOf(
            listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW),
            listOf(Color.GREEN, Color.RED, Color.YELLOW, Color.BLUE),
            listOf(Color.YELLOW, Color.BLUE, Color.GREEN, Color.RED),
            listOf(Color.BLUE, Color.YELLOW, Color.RED, Color.GREEN),
            listOf(Color.RED, Color.BLUE, Color.GREEN, Color.YELLOW),
            listOf(Color.BLUE, Color.RED, Color.YELLOW, Color.GREEN),
            listOf(Color.YELLOW, Color.GREEN, Color.BLUE, Color.RED),
            listOf(Color.GREEN, Color.YELLOW, Color.RED, Color.BLUE),
        )
        for (orientation in 1..8) {
            val source = File(directory, "source-$orientation.jpg")
            quadrants(source)
            ExifInterface(source).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
                setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2025:06:07 08:09:10")
                setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, "+08:00")
                saveAttributes()
            }
            val originalHash = sha(source)
            val inspected = PrivateExifReader().inspect(source)
            assertEquals(80, inspected.width); assertEquals(40, inspected.height); assertEquals(orientation, inspected.orientation)
            assertEquals("2025:06:07 08:09:10", inspected.captureTags.dateTimeOriginal)
            val size = CropGeometry.orientedSize(80, 40, orientation)
            val output = File(directory, "normalized-$orientation.png")
            success(renderer.renderPng(source, output, EditSpec(originalOrientedWidth = size.width, originalOrientedHeight = size.height)))
            val normalized = BitmapFactory.decodeFile(output.path)!!
            try {
                assertEquals(size.width, normalized.width); assertEquals(size.height, normalized.height)
                val points = listOf(size.width / 4 to size.height / 4, size.width * 3 / 4 to size.height / 4,
                    size.width / 4 to size.height * 3 / 4, size.width * 3 / 4 to size.height * 3 / 4)
                points.forEachIndexed { index, point -> near(expected[orientation - 1][index], normalized.getPixel(point.first, point.second)) }
            } finally { normalized.recycle() }
            assertEquals(1, PrivateExifReader().inspect(output).orientation)
            assertEquals(originalHash, sha(source))
        }
    }

    @Test fun editChainsFromCurrentProcessedVersionAndOneDegreeIsNotResized() = fixture { directory ->
        val source = File(directory, "original.jpg"); quadrants(source)
        val originalHash = sha(source)
        val first = File(directory, "first.png")
        val second = File(directory, "second.png")
        val spec = EditSpec(flipHorizontal = true, originalOrientedWidth = 80, originalOrientedHeight = 40)
        success(renderer.renderPng(source, first, spec))
        success(renderer.renderPng(first, second, spec))
        val restored = BitmapFactory.decodeFile(second.path)!!
        try { near(Color.RED, restored.getPixel(10, 10)); near(Color.GREEN, restored.getPixel(70, 10)) }
        finally { restored.recycle() }
        val rotated = File(directory, "one-degree.png")
        val result = success(renderer.renderPng(second, rotated, spec.copy(rotationDegrees = 1, flipHorizontal = false)))
        val expected = CropGeometry.centered(80, 40, 1, 80, 40)
        assertEquals(expected.width, result.width); assertEquals(expected.height, result.height)
        val jpeg = success(renderer.exportJpeg(rotated, File(directory, "rotated-upload.jpg"), captureTime))
        assertEquals(result.width, jpeg.width); assertEquals(result.height, jpeg.height)
        assertEquals(originalHash, sha(source))
    }

    @Test fun existingOutputAndDegenerateBudgetFailWithoutOverwriting() = fixture { directory ->
        val source = File(directory, "source.jpg"); quadrants(source)
        val protected = File(directory, "existing.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        assertEquals(VaultResult.Rejected("output already exists"), renderer.exportJpeg(source, protected, captureTime))
        assertArrayEquals(byteArrayOf(1, 2, 3), protected.readBytes())
        val output = File(directory, "too-large.jpg")
        // A budget below the fixed codec overhead cannot decode anything at all — still Unsupported,
        // but that is a misconfigured budget, not an image property (2026-11-05).
        assertEquals(VaultResult.Unsupported("working budget too small for this image even at maximal downsampling"),
            AndroidImageRenderer(1).exportJpeg(source, output, captureTime))
        assertFalse(output.exists())
    }

    @Test fun overBudgetImageIsDownsampledToFullFrameInsteadOfRejected() = fixture { directory ->
        // A 320x160 source: larger quadrants keep the sample points well away from the colour
        // boundaries, so chroma bleed + quantization ringing on a real device cannot creep into
        // the near() threshold the way an 80x40 fixture's 2px-margin points could.
        val source = File(directory, "source.jpg"); quadrants(source, 320, 160)
        // 32MiB overhead + 40KiB ⇒ 10240-pixel working budget ⇒ 320x160 decodes at inSampleSize 4
        // (80x40), and the output is still the full sampled frame — never a rejection.
        val renderer = AndroidImageRenderer(32L * 1024 * 1024 + 40 * 1024)
        val output = File(directory, "downsampled.jpg")
        val result = success(renderer.exportJpeg(source, output, captureTime))
        assertEquals(80, result.width); assertEquals(40, result.height)
        assertTrue(output.exists())
        // The downsample keeps the full frame AND its colour layout: all four quadrants survive.
        val decoded = BitmapFactory.decodeFile(output.path)!!
        try {
            near(Color.RED, decoded.getPixel(20, 10))
            near(Color.GREEN, decoded.getPixel(60, 10))
            near(Color.BLUE, decoded.getPixel(20, 30))
            near(Color.YELLOW, decoded.getPixel(60, 30))
        } finally { decoded.recycle() }
    }

    @Test fun wideGamutRendersIntoSrgbOutputViaGamutClip() = fixture { directory ->
        val source = File(directory, "display-p3.png")
        // A P3-tagged colour: after conversion to sRGB it lands OUTSIDE sRGB primaries, so identical
        // ARGB numbers would mean a label swap, not a conversion — assert against ColorSpace
        // connect(P3→SRGB) and AWAY from the raw numbers. The source coordinates (0.8, 0.3, 0.2)
        // are P3-only, but converted they stay inside sRGB gamut — which is exactly why this case
        // is valid: the value MOVES without being masked by a gamut clip.
        val p3 = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
        val srgb = ColorSpace.get(ColorSpace.Named.SRGB)
        val sourceColor = Color.pack(0.8f, 0.3f, 0.2f, 1f, p3)
        val expected = Color.toArgb(Color.convert(sourceColor, srgb))
        val labelOnly = Color.toArgb(Color.pack(0.8f, 0.3f, 0.2f, 1f, srgb))
        val bitmap = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888, false, p3)
        try { bitmap.eraseColor(sourceColor); source.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bitmap.recycle() }
        val output = File(directory, "srgb.jpg")
        val result = success(renderer.exportJpeg(source, output, captureTime))
        assertEquals(80, result.width); assertEquals(40, result.height)
        val decoded = BitmapFactory.decodeFile(output.path, BitmapFactory.Options().apply { inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB) })!!
        try {
            assertTrue(decoded.colorSpace?.isSrgb == true)
            val pixel = decoded.getPixel(40, 20)
            near(expected, pixel)
            // The conversion must have MOVED the value, not just retagged it.
            assertTrue(kotlin.math.abs(Color.red(pixel) - Color.red(labelOnly)) >= 5 ||
                kotlin.math.abs(Color.green(pixel) - Color.green(labelOnly)) >= 5 ||
                kotlin.math.abs(Color.blue(pixel) - Color.blue(labelOnly)) >= 5)
        } finally { decoded.recycle() }
    }

    private fun quadrants(file: File, width: Int = 80, height: Int = 40) {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val halfW = width / 2f; val halfH = height / 2f
            val canvas = Canvas(bitmap); val paint = Paint()
            for ((rect, color) in listOf(floatArrayOf(0f, 0f, halfW, halfH) to Color.RED, floatArrayOf(halfW, 0f, width.toFloat(), halfH) to Color.GREEN,
                floatArrayOf(0f, halfH, halfW, height.toFloat()) to Color.BLUE, floatArrayOf(halfW, halfH, width.toFloat(), height.toFloat()) to Color.YELLOW)) {
                paint.color = color; canvas.drawRect(rect[0], rect[1], rect[2], rect[3], paint)
            }
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
        } finally { bitmap.recycle() }
    }
    private fun near(expected: Int, actual: Int) {
        assertTrue("red", kotlin.math.abs(Color.red(expected) - Color.red(actual)) < 35)
        assertTrue("green", kotlin.math.abs(Color.green(expected) - Color.green(actual)) < 35)
        assertTrue("blue", kotlin.math.abs(Color.blue(expected) - Color.blue(actual)) < 35)
    }
    private fun <T> success(result: VaultResult<T>): T = (result as? VaultResult.Success)?.value ?: error("Expected success, got $result")
    private fun sha(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toList()
    private inline fun fixture(block: (File) -> Unit) {
        val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "platform-fixture-${UUID.randomUUID()}")
        check(directory.mkdir())
        try { block(directory) } finally { directory.walkBottomUp().forEach { it.delete() } }
    }
}
