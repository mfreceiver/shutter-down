// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.imaging

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.graphics.Paint
import androidx.core.graphics.createBitmap
import cn.vectory.shutterdown.platform.media.PrivateImageOrientation
import cn.vectory.shutterdown.core.AssetInspectionException
import cn.vectory.shutterdown.core.CaptureTime
import cn.vectory.shutterdown.core.OpDebugCategory
import cn.vectory.shutterdown.core.OpDebugLog
import cn.vectory.shutterdown.core.VaultResult
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CancellationException

/** A specification for ONE edit of the CURRENT effective input. It is not a replay recipe or a photo identity. */
data class EditSpec(
    val rotationDegrees: Int = 0,
    val flipHorizontal: Boolean = false,
    val flipVertical: Boolean = false,
    val preset: CropPreset = CropPreset.ORIGINAL,
    val originalOrientedWidth: Int,
    val originalOrientedHeight: Int,
    /** Optional user-selected rectangle in the rotated centered space; otherwise the maximum centered crop is used. */
    val crop: PixelCrop? = null,
) {
    init { require(rotationDegrees in 0..359); require(originalOrientedWidth > 0 && originalOrientedHeight > 0) }
}

data class RenderedImage(val file: File, val width: Int, val height: Int, val mime: String)

/**
 * SDR sRGB renderer: full-pixel within the working budget, power-of-two downsampled above it.
 * No original mutation, no DB/pointer changes.
 * Caller supplies a NEW private temporary output and commits it through core/storage's journal/CAS.
 *
 * 2026-11-05 — the processing layer handles inputs instead of failing closed:
 * - Colour: the source colour space is preserved on decode; the output bitmap is explicitly
 *   ARGB_8888 + [ColorSpace.Named.SRGB] and the conversion happens in [Canvas.drawBitmap].
 *   Wide-gamut out-of-range values are GAMUT-CLIPPED there, not perceptually tone-mapped
 *   (the HDR/colour PoC-6 is still pending; clipping is the accepted interim behaviour).
 * - Gainmap/HDR inputs render from their BASE layer only; the HDR enhancement layer is discarded.
 * - Over-budget inputs are downsampled with the minimal power-of-two inSampleSize that fits the
 *   working budget — downsample rather than reject. Crop/output geometry is recomputed from the
 *   actually decoded bitmap so the output is still the full frame (relative to the sampled input).
 * - If the decoder disagrees with the pre-decode bounds about resolution, the decoded bitmap wins.
 *
 * Default budget is conservative, not a claim that 50MP fits a given device's heap.
 */
class AndroidImageRenderer(private val workingByteBudget: Long = minOf(Runtime.getRuntime().maxMemory() / 3, 192L * 1024 * 1024)) {
    init { require(workingByteBudget > 0) }

    /** Sampled PREVIEW only. Never feed this bitmap to render/export or use its size as asset metadata. Caller recycles. */
    fun preview(input: File, maxEdge: Int = 1024): VaultResult<Bitmap> = safely {
        require(maxEdge in 1..4096)
        val bounds = bounds(input)
        val options = BitmapFactory.Options().apply {
            inSampleSize = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize > maxEdge) inSampleSize *= 2
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = false
        }
        val orientation = orientation(input)
        val bitmap = BitmapFactory.decodeFile(input.path, options) ?: throw UnsupportedImage("decoder unavailable")
        val oriented = CropGeometry.orientedSize(bitmap.width, bitmap.height, orientation)
        if (orientation == 1) bitmap else try {
            val transformed = createBitmap(oriented.width, oriented.height, Bitmap.Config.ARGB_8888)
            try { Canvas(transformed).drawBitmap(bitmap, exifMatrix(orientation, bitmap.width, bitmap.height), paint()) }
            catch (error: Throwable) { transformed.recycle(); throw error }
            transformed
        } finally { bitmap.recycle() }
    }

    /** Normalize EXIF -> horizontal/vertical flip -> integer-degree clockwise rotation -> crop -> lossless PNG. */
    fun renderPng(input: File, output: File, spec: EditSpec): VaultResult<RenderedImage> = render(input, output, spec, false, null)

    /** Current effective version only (downsampled when over budget); normalize direction, white alpha, JPEG quality exactly 80.
     *  2026-12-13：上传 JPG 保留拍摄时间 EXIF，其余元数据（GPS/机型/参数/XMP）一概不写。 */
    fun exportJpeg(input: File, output: File, captureTime: CaptureTime): VaultResult<RenderedImage> =
        render(input, output, null, true, captureTime)

    private fun render(input: File, output: File, edit: EditSpec?, jpeg: Boolean, captureTime: CaptureTime?): VaultResult<RenderedImage> = safely {
        require(input.canonicalFile != output.canonicalFile) { "output must differ from input" }
        val bounds = bounds(input)
        val orientation = orientation(input)
        val sample = budgetSampleSize(bounds.outWidth, bounds.outHeight, workingByteBudget)
        // The CURRENT input's oriented dimensions (pre-sampling) are the crop's coordinate space —
        // NOT edit.originalOriented*: that is the IMPORTED original, and the current effective
        // version may already be cropped (sample=1 would then mis-scale the crop).
        val inputOriented = CropGeometry.orientedSize(bounds.outWidth, bounds.outHeight, orientation)
        var source: Bitmap? = null
        var rendered: Bitmap? = null
        var createdOutput = false
        try {
            val decoded = decodeFull(input, sample)
            source = decoded
            if (sample > 1) OpDebugLog.record(OpDebugCategory.OP,
                "图片超出工作内存预算已降采样：源 ${bounds.outWidth}x${bounds.outHeight} → 解码 ${decoded.width}x${decoded.height}（inSampleSize=$sample），输出分辨率可能低于原图")
            // Geometry always follows the ACTUALLY decoded bitmap, never the pre-decode bounds:
            // a decoder that changes the resolution still gets correct crop/output recomputed here.
            val size = CropGeometry.orientedSize(decoded.width, decoded.height, orientation)
            val crop = if (edit == null) PixelCrop(-size.width / 2.0, -size.height / 2.0, size.width, size.height) else {
                val ratio = edit.preset.ratio(edit.originalOrientedWidth, edit.originalOrientedHeight)
                (edit.crop?.let {
                    // Decode at the input's own size ⇒ the crop is already in the right space.
                    if (decoded.width == bounds.outWidth && decoded.height == bounds.outHeight) it
                    else scaleCropToActual(it, size, inputOriented.width, inputOriented.height, edit.rotationDegrees)
                }
                    ?: CropGeometry.centered(size.width, size.height, edit.rotationDegrees, ratio.first, ratio.second)).also {
                    require(CropGeometry.isInside(it, size, edit.rotationDegrees)) { "crop contains blank/outside pixels" }
                    // Integer pixels may differ from the exact ratio by less than one output pixel.
                    require(kotlin.math.abs(it.height - it.width.toDouble() * ratio.second / ratio.first) < 1.000001) { "crop ratio mismatch" }
                }
            }
            val outputSize = PixelSize(crop.width, crop.height)
            val outputBitmap = createBitmap(
                crop.width, crop.height, Bitmap.Config.ARGB_8888, true, ColorSpace.get(ColorSpace.Named.SRGB),
            )
            rendered = outputBitmap
            val canvas = Canvas(outputBitmap)
            canvas.drawColor(if (jpeg) Color.WHITE else Color.TRANSPARENT)
            val matrix = exifMatrix(orientation, decoded.width, decoded.height).apply {
                postTranslate(-size.width / 2f, -size.height / 2f)
                postScale(if (edit?.flipHorizontal == true) -1f else 1f, if (edit?.flipVertical == true) -1f else 1f)
                postRotate((edit?.rotationDegrees ?: 0).toFloat())
                postTranslate(-crop.left.toFloat(), -crop.top.toFloat())
            }
            // Non-sRGB/gainmap inputs are converted here: the output bitmap is explicitly sRGB
            // ARGB_8888, so Canvas.drawBitmap performs the colour conversion (gamut clip, not a
            // perceptual tone-map) and a gainmap source contributes only its base layer.
            canvas.drawBitmap(decoded, matrix, paint())
            if (Thread.currentThread().isInterrupted) throw CancellationException("render cancelled")
            if (!output.createNewFile()) throw OutputAlreadyExists()
            createdOutput = true
            FileOutputStream(output).use { stream ->
                if (!outputBitmap.compress(if (jpeg) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG, if (jpeg) 80 else 100, stream))
                    throw IOException("image encoding failed")
                stream.flush()
                stream.fd.sync()
            }
            if (jpeg) {
                val time = requireNotNull(captureTime) { "capture time is required for an upload JPEG" }
                MinimalExifWriter.write(output, time)
            }
            decoded.recycle(); source = null
            outputBitmap.recycle(); rendered = null
            if (jpeg) try {
                output.inputStream().use { JpegInspector.requireUploadFormat(it, outputSize) }
            } catch (error: AssetInspectionException) {
                // This is our newly encoded output, not evidence that the caller's source is invalid.
                throw IOException("encoded image validation failed", error)
            } catch (error: IllegalArgumentException) {
                // Same boundary: upload-spec require() failures describe OUR output, never the caller's spec.
                throw IOException("encoded image validation failed", error)
            }
            val verified = decodeFull(output, 1)
            try {
                try {
                    require(verified.width == crop.width && verified.height == crop.height) { "output dimensions changed" }
                } catch (error: IllegalArgumentException) {
                    // Re-decode of our own output is an output-boundary failure, not a caller spec error.
                    throw IOException("encoded image validation failed", error)
                }
            } finally { verified.recycle() }
            RenderedImage(output, crop.width, crop.height, if (jpeg) "image/jpeg" else "image/png")
        } catch (error: Throwable) {
            // Only this invocation's newly-created temporary file is eligible for rollback, never the input/old processed file.
            if (createdOutput) output.delete()
            throw error
        } finally { source?.recycle(); rendered?.recycle() }
    }

    /**
     * Decodes the base layer at [sampleSize]. The source colour space is preserved (converted later
     * by the sRGB output canvas) and a gainmap, if any, is NOT rendered — the HDR enhancement layer
     * is deliberately discarded; only the SDR base layer reaches the output.
     */
    private fun decodeFull(input: File, sampleSize: Int): Bitmap =
        BitmapFactory.decodeFile(input.path, BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inScaled = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: throw UnsupportedImage("decoder unavailable")

    private fun bounds(input: File): BitmapFactory.Options = BitmapFactory.Options().apply {
        inJustDecodeBounds = true
        BitmapFactory.decodeFile(input.path, this)
        if (outWidth <= 0 || outHeight <= 0) throw UnsupportedImage("image format not decodable")
    }

    /** An unprovable direction renders as stored (1); explicitly illegal values (e.g. 9) stay IMAGE_DATA_INVALID. */
    private fun orientation(input: File): Int = PrivateImageOrientation.readLenient(input)

    private fun paint() = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private class UnsupportedImage(message: String) : Exception(message)
    private class OutputAlreadyExists : Exception()

    private inline fun <T> safely(block: () -> T): VaultResult<T> = try {
        VaultResult.Success(block())
    } catch (error: CancellationException) { throw error
    } catch (error: AssetInspectionException) { error.asVaultResult()
    } catch (error: OutOfMemoryError) { VaultResult.Unsupported("image allocation failed even after budget sampling")
    } catch (error: UnsupportedImage) { VaultResult.Unsupported(error.message ?: "unsupported image")
    } catch (error: OutputAlreadyExists) { VaultResult.Rejected("output already exists")
    } catch (error: IllegalArgumentException) { VaultResult.Rejected("invalid image/crop/output specification")
    } catch (error: Exception) { VaultResult.Failure("IMAGE_IO_OR_CODEC_FAILURE") }

    companion object {
        /**
         * Minimal power-of-two inSampleSize that brings the decoded input plus a full-frame output
         * under the budget (2026-11-05: downsample rather than reject — the old
         * "No fallback sampling" policy is obsolete). Assumes 4 bytes/pixel plus a fixed codec overhead.
         * Throws when even the smallest decodable resolution cannot fit (misconfigured budget).
         */
        internal fun budgetSampleSize(width: Int, height: Int, budget: Long): Int {
            require(width > 0 && height > 0 && budget > 0)
            val pixelBudget = (budget - CODEC_OVERHEAD_BYTES).coerceAtLeast(0) / 4L
            fun pixels(sample: Int) = (width.toLong() / sample) * (height.toLong() / sample) * 2L
            var sample = 1
            // Halve only while the smaller dimension still keeps at least one pixel.
            while (pixels(sample) > pixelBudget && width / (sample * 2L) >= 1 && height / (sample * 2L) >= 1) sample *= 2
            if (pixels(sample) > pixelBudget)
                throw UnsupportedImage("working budget too small for this image even at maximal downsampling")
            return sample
        }

        /**
         * Maps a crop from the CURRENT INPUT's oriented (pre-sampling) space onto the actually
         * decoded space. Width maps by one uniform scale; height is re-derived from the mapped
         * width (not by an independent vertical scale) so the crop aspect — and with it the preset
         * ratio — survives integer rounding. The crop stays centred on its original centre; the
         * crop coordinates live in the ROTATED space, so dimensions are not clamped to the
         * unrotated decoded bounds (at 90° the rotated valid area's height is the decoded width).
         * Instead the crop is shrunk (ratio- and centre-preserving) until every corner is inside
         * the rotated valid area, which is also the only edge guarantee for rotation = 0.
         */
        internal fun scaleCropToActual(crop: PixelCrop, actual: PixelSize, currentOrientedWidth: Int, currentOrientedHeight: Int, rotationDegrees: Int): PixelCrop {
            require(currentOrientedWidth > 0 && currentOrientedHeight > 0)
            val scale = actual.width.toDouble() / currentOrientedWidth
            var width = kotlin.math.max(1, kotlin.math.round(crop.width * scale).toInt())
            var height = kotlin.math.max(1, kotlin.math.round(width * crop.height / crop.width.toDouble()).toInt())
            fun centred(): PixelCrop {
                val centerX = (crop.left + crop.width / 2.0) * scale
                val centerY = (crop.top + crop.height / 2.0) * scale
                return PixelCrop(centerX - width / 2.0, centerY - height / 2.0, width, height)
            }
            // Rounding the dimensions up can push the crop's corners outside the rotated valid
            // area (at rotation = 0, half a pixel past the decoded bounds); shrink (re-deriving
            // height keeps the ratio, re-centring keeps the position) until it fits.
            var mapped = centred()
            while (!CropGeometry.isInside(mapped, actual, rotationDegrees) && width > 1) {
                width--
                height = kotlin.math.max(1, kotlin.math.round(width * crop.height / crop.width.toDouble()).toInt())
                mapped = centred()
            }
            return mapped
        }

        /** EXIF transforms all eight orientations using edge coordinates (no reliance on EXIF after export). */
        internal fun exifMatrix(orientation: Int, width: Int, height: Int): Matrix {
            val w = width.toFloat(); val h = height.toFloat()
            val values = when (orientation) {
                1 -> floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
                2 -> floatArrayOf(-1f, 0f, w, 0f, 1f, 0f, 0f, 0f, 1f)
                3 -> floatArrayOf(-1f, 0f, w, 0f, -1f, h, 0f, 0f, 1f)
                4 -> floatArrayOf(1f, 0f, 0f, 0f, -1f, h, 0f, 0f, 1f)
                5 -> floatArrayOf(0f, 1f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
                6 -> floatArrayOf(0f, -1f, h, 1f, 0f, 0f, 0f, 0f, 1f)
                7 -> floatArrayOf(0f, -1f, h, -1f, 0f, w, 0f, 0f, 1f)
                8 -> floatArrayOf(0f, 1f, 0f, -1f, 0f, w, 0f, 0f, 1f)
                else -> throw IllegalArgumentException("invalid EXIF orientation")
            }
            return Matrix().apply { setValues(values) }
        }

        private val CODEC_OVERHEAD_BYTES = 32L * 1024 * 1024
    }
}
