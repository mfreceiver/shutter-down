// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.media

import android.graphics.BitmapFactory
import androidx.exifinterface.media.ExifInterface
import cn.vectory.shutterdown.core.AssetInspectionException
import cn.vectory.shutterdown.core.AssetInspectionReason.IMAGE_DECODE_UNPROVEN
import cn.vectory.shutterdown.core.AssetInspectionReason.IMAGE_INSPECTION_RESOURCE_LIMIT
import cn.vectory.shutterdown.core.ImportedInspection
import cn.vectory.shutterdown.core.PrivateAssetInspector
import cn.vectory.shutterdown.core.RawCaptureTags
import java.io.File

/** Reads only the private byte-for-byte imported file. It does not fabricate time from ModifyDate or now. */
class PrivateExifReader : PrivateAssetInspector {
    override fun inspect(file: File): ImportedInspection = try { inspectImage(file) }
    catch (error: OutOfMemoryError) { throw AssetInspectionException(IMAGE_INSPECTION_RESOURCE_LIMIT) }

    private fun inspectImage(file: File): ImportedInspection {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true; BitmapFactory.decodeFile(file.path, this) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw AssetInspectionException(IMAGE_DECODE_UNPROVEN)
        // A sampled decode validates codec availability, not export resolution. Metadata remains encoded full dimensions.
        val options = BitmapFactory.Options().apply {
            inScaled = false
            inSampleSize = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize > 512) inSampleSize *= 2
        }
        val decoded = BitmapFactory.decodeFile(file.path, options) ?: throw AssetInspectionException(IMAGE_DECODE_UNPROVEN)
        decoded.recycle()
        // Canonical-missing policy (2026-11-02): real album JPEGs without EXIF Orientation (missing/0, direction
        // baked into pixels) are the user's normal camera output and resolve to NORMAL (1); import is never
        // blocked on orientation, and container segments such as ICC/XMP are irrelevant.
        return PrivateImageOrientation.withExif(file, lenient = true) { exif, orientation ->
            ImportedInspection(bounds.outMimeType ?: throw AssetInspectionException(IMAGE_DECODE_UNPROVEN),
                bounds.outWidth, bounds.outHeight, orientation, captureTags(exif))
        }
    }

    fun readCaptureTags(file: File): RawCaptureTags = captureTags(ExifInterface(file))

    private fun captureTags(exif: ExifInterface) = RawCaptureTags(
        dateTimeOriginal = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL),
        subSecTimeOriginal = exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL),
        offsetTimeOriginal = exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL),
        dateTimeDigitized = exif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED),
        subSecTimeDigitized = exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_DIGITIZED),
        offsetTimeDigitized = exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED),
    )
}
