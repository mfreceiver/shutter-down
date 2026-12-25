// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.imaging

import cn.vectory.shutterdown.core.ExifOrientation
import cn.vectory.shutterdown.core.maxCenteredCrop
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** The ORIGINAL presets always use the imported original's oriented dimensions, never the current crop. */
enum class CropPreset {
    ORIGINAL, ORIGINAL_RECIPROCAL, RATIO_16_9, RATIO_9_16, RATIO_4_3, RATIO_3_4, RATIO_3_2, RATIO_2_3;

    fun ratio(originalWidth: Int, originalHeight: Int): Pair<Int, Int> {
        require(originalWidth > 0 && originalHeight > 0)
        return when (this) {
            ORIGINAL -> originalWidth to originalHeight
            ORIGINAL_RECIPROCAL -> originalHeight to originalWidth
            RATIO_16_9 -> 16 to 9
            RATIO_9_16 -> 9 to 16
            RATIO_4_3 -> 4 to 3
            RATIO_3_4 -> 3 to 4
            RATIO_3_2 -> 3 to 2
            RATIO_2_3 -> 2 to 3
        }
    }
}

data class PixelSize(val width: Int, val height: Int) {
    init { require(width > 0 && height > 0) }
}

/** Crop in the centered, rotated coordinate space; positive y points down. Maps 1:1 onto decoded
 * pixels; the only rescaling happens at the sampling boundary (AndroidImageRenderer.scaleCropToActual). */
data class PixelCrop(val left: Double, val top: Double, val width: Int, val height: Int) {
    init { require(left.isFinite() && top.isFinite() && width > 0 && height > 0) }
}

/**
 * Requirement invariant 1 limits editing to 1° rotation and crops that switch the landscape/portrait
 * direction. Given the imported ORIGINAL's oriented dimensions, the selectable presets are ORIGINAL
 * (no crop) plus exactly the fixed-ratio presets whose orientation is opposite to the source's.
 * A square source has no switch direction, so both portrait and landscape ratios are offered.
 */
fun orientationSwitchingPresets(orientedWidth: Int, orientedHeight: Int): List<CropPreset> {
    require(orientedWidth > 0 && orientedHeight > 0)
    val portrait = listOf(CropPreset.RATIO_9_16, CropPreset.RATIO_3_4, CropPreset.RATIO_2_3)
    val landscape = listOf(CropPreset.RATIO_16_9, CropPreset.RATIO_4_3, CropPreset.RATIO_3_2)
    val reciprocal = listOf(CropPreset.ORIGINAL_RECIPROCAL)
    val switching = when {
        orientedWidth > orientedHeight -> reciprocal + portrait
        orientedWidth < orientedHeight -> reciprocal + landscape
        else -> reciprocal + portrait + landscape
    }
    return listOf(CropPreset.ORIGINAL) + switching
}

object CropGeometry {
    fun orientedSize(width: Int, height: Int, exifOrientation: Int): PixelSize {
        require(width > 0 && height > 0)
        val oriented = ExifOrientation.of(exifOrientation).orientedSize(width, height)
        return PixelSize(oriented.first, oriented.second)
    }

    /** Largest centered axis-aligned rectangle INSIDE the rotated source, not its bounding box. */
    fun centered(width: Int, height: Int, degrees: Int, ratioWidth: Int, ratioHeight: Int): PixelCrop {
        val (outWidth, outHeight) = maxCenteredCrop(width, height, degrees, ratioWidth, ratioHeight)
        return PixelCrop(-outWidth / 2.0, -outHeight / 2.0, outWidth, outHeight)
    }

    /** All four inverse-transformed corners must be inside valid source pixels: rejects rotation's blank corners. */
    fun isInside(crop: PixelCrop, source: PixelSize, degrees: Int): Boolean {
        require(degrees in 0..359)
        val radians = Math.toRadians(degrees.toDouble())
        val c = cos(radians)
        val s = sin(radians)
        return listOf(crop.left, crop.left + crop.width).all { x ->
            listOf(crop.top, crop.top + crop.height).all { y ->
                val originalX = c * x + s * y
                val originalY = -s * x + c * y
                abs(originalX) <= source.width / 2.0 + 1e-7 &&
                    abs(originalY) <= source.height / 2.0 + 1e-7
            }
        }
    }
}
