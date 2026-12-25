// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.imaging

import cn.vectory.shutterdown.core.maxCenteredCrop
import org.junit.Assert.*
import org.junit.Test

/** Pure geometry only, NOT a full-resolution Android rendering PoC. */
class CropGeometryTest {
    @Test fun everyDegreeAndPresetStaysInsideTheSource() {
        for ((width, height) in listOf(600 to 400, 400 to 600, 500 to 500)) {
            for (preset in CropPreset.entries) {
                val ratio = preset.ratio(width, height)
                for (degree in 0..359) {
                    val crop = CropGeometry.centered(width, height, degree, ratio.first, ratio.second)
                    assertTrue("$width x $height $preset $degree", CropGeometry.isInside(crop, PixelSize(width, height), degree))
                    assertEquals(maxCenteredCrop(width, height, degree, ratio.first, ratio.second), crop.width to crop.height)
                }
            }
        }
    }

    @Test fun originalRatioAndReciprocalUseImportedOriginalNotCurrentCrop() {
        assertEquals(6000 to 4000, CropPreset.ORIGINAL.ratio(6000, 4000))
        assertEquals(4000 to 6000, CropPreset.ORIGINAL_RECIPROCAL.ratio(6000, 4000))
    }

    @Test fun allExifOrientationsHaveCorrectDimensions() {
        for (orientation in 1..8)
            assertEquals(if (orientation >= 5) PixelSize(20, 40) else PixelSize(40, 20), CropGeometry.orientedSize(40, 20, orientation))
    }

    @Test fun fullSizeAtZeroAndQuarterTurnDoNotInventBorderPixels() {
        assertEquals(PixelCrop(-300.0, -200.0, 600, 400), CropGeometry.centered(600, 400, 0, 3, 2))
        assertEquals(PixelCrop(-200.0, -300.0, 400, 600), CropGeometry.centered(600, 400, 90, 2, 3))
        assertFalse(CropGeometry.isInside(PixelCrop(-301.0, -200.0, 600, 400), PixelSize(600, 400), 0))
        assertFalse(CropGeometry.isInside(PixelCrop(-300.0, -200.0, 600, 400), PixelSize(600, 400), 1))
    }

    @Test fun invalidInputsFailClosed() {
        assertThrows(IllegalArgumentException::class.java) { CropGeometry.orientedSize(10, 10, 0) }
        assertThrows(IllegalArgumentException::class.java) { CropGeometry.centered(10, 10, 360, 1, 1) }
        assertThrows(IllegalArgumentException::class.java) { CropGeometry.centered(1, 1, 1, 16, 9) }
        assertThrows(IllegalArgumentException::class.java) { PixelCrop(Double.NaN, 0.0, 10, 10) }
    }

    @Test fun orientationSwitchingPresetsFollowSourceOrientation() {
        // Landscape source keeps ORIGINAL plus portrait ratios only (requirement invariant 1).
        assertEquals(
            listOf(CropPreset.ORIGINAL, CropPreset.ORIGINAL_RECIPROCAL, CropPreset.RATIO_9_16, CropPreset.RATIO_3_4, CropPreset.RATIO_2_3),
            orientationSwitchingPresets(600, 400))
        // Portrait source keeps landscape ratios only.
        assertEquals(
            listOf(CropPreset.ORIGINAL, CropPreset.ORIGINAL_RECIPROCAL, CropPreset.RATIO_16_9, CropPreset.RATIO_4_3, CropPreset.RATIO_3_2),
            orientationSwitchingPresets(400, 600))
        // Square source offers both directions (ORIGINAL first, everything offered).
        val square = orientationSwitchingPresets(500, 500)
        assertEquals(CropPreset.ORIGINAL, square.first())
        assertEquals(CropPreset.entries.toSet(), square.toSet())
    }
}
