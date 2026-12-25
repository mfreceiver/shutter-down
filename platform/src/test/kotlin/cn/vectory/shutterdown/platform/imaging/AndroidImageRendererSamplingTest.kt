// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.imaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM-side budget sampling and crop rescaling contracts of [AndroidImageRenderer] (2026-11-05: handle, don't reject). */
class AndroidImageRendererSamplingTest {
    @Test fun smallImageAtDefaultBudgetUsesNoSampling() {
        assertEquals(1, AndroidImageRenderer.budgetSampleSize(80, 40, 64L * 1024 * 1024))
    }

    @Test fun largeImagePicksMinimalPowerOfTwoSample() {
        // pixelBudget = (256MiB - 32MiB) / 4 = 56Mi ≈ 58.7M pixels; the *2 in budgetSampleSize
        // counts source + full-frame output, so the effective source ceiling is ≈ 29.4M pixels.
        val budget = 256L * 1024 * 1024
        // 12000x9000: pixels(1)=108M, *2=216M > 58.7M; /2 → 27M*2=54M ≤ 58.7M ⇒ sample 2.
        assertEquals(2, AndroidImageRenderer.budgetSampleSize(12000, 9000, budget))
        // 30000x20000: 600M; /2 150M; /4 37.5M*2=75M > 58.7M; /8 18.75M*2=37.5M ⇒ sample 8.
        assertEquals(8, AndroidImageRenderer.budgetSampleSize(30000, 20000, budget))
        // Odd dimensions: sampled working set uses integer division, still must fit at minimal power of two.
        assertEquals(2, AndroidImageRenderer.budgetSampleSize(9999, 8887, budget))
    }

    @Test fun misconfiguredBudgetRejectsRatherThanLoopForever() {
        // Budget below the 32MiB codec overhead leaves zero pixel budget: even 1x1 cannot fit.
        assertThrows(Exception::class.java) { AndroidImageRenderer.budgetSampleSize(80, 40, 1024) }
        assertThrows(Exception::class.java) { AndroidImageRenderer.budgetSampleSize(80, 40, 32L * 1024 * 1024) }
        // Just above the overhead: pixelBudget ≈ 1M pixels ⇒ 80x40 (6400) fits without sampling.
        assertEquals(1, AndroidImageRenderer.budgetSampleSize(80, 40, 32L * 1024 * 1024 + 4 * 1024 * 1024))
    }

    @Test fun invalidArgumentsFailFast() {
        assertThrows(IllegalArgumentException::class.java) { AndroidImageRenderer.budgetSampleSize(0, 40, 1024) }
        assertThrows(IllegalArgumentException::class.java) { AndroidImageRenderer.budgetSampleSize(80, 0, 1024) }
        assertThrows(IllegalArgumentException::class.java) { AndroidImageRenderer.budgetSampleSize(80, 40, 0) }
    }

    @Test fun callerCropIsRescaledIntoTheActuallyDecodedSpace() {
        val crop = AndroidImageRenderer.scaleCropToActual(PixelCrop(-40.0, -20.0, 40, 20), PixelSize(40, 20), 80, 40, 0)
        assertEquals(-20.0, crop.left, 1e-9)
        assertEquals(-10.0, crop.top, 1e-9)
        assertEquals(20, crop.width)
        assertEquals(10, crop.height)
    }

    @Test fun tinyDecodedDimensionsKeepAtLeastOnePixel() {
        // A 1x1 decode target keeps every crop dimension ≥ 1 pixel instead of collapsing to zero.
        val crop = AndroidImageRenderer.scaleCropToActual(PixelCrop(-40.0, -20.0, 80, 40), PixelSize(1, 1), 80, 40, 0)
        assertEquals(1, crop.width)
        assertEquals(1, crop.height)
    }

    @Test fun uniformDownsampleKeepsCropCentredAndClampedInside() {
        // Real downsample (only ever smaller): 80x40 input decoded at inSampleSize=2 → 40x20.
        val crop = AndroidImageRenderer.scaleCropToActual(PixelCrop(-30.0, -10.0, 30, 10), PixelSize(40, 20), 80, 40, 0)
        // scale = 40/80 = 0.5: width 30→15, height re-derived from width keeps aspect (15*10/30=5),
        // centre maps (-15,-5)→(-7.5,-2.5) so the crop stays centred, well inside the decoded bounds.
        assertEquals(-15.0, crop.left, 1e-9)
        assertEquals(-5.0, crop.top, 1e-9)
        assertEquals(15, crop.width)
        assertEquals(5, crop.height)
        assertTrue(crop.left >= -20.0 && crop.top >= -10.0 && crop.left + crop.width <= 20.0 && crop.top + crop.height <= 10.0)
    }

    @Test fun flushCropIsClampedSoRoundingCannotLeaveTheDecodedBounds() {
        // A crop flush with the right/bottom edge (left+width == 40/2): half-pixel rounding must
        // not push it outside the actual space (the old independent-round path did exactly that).
        val crop = AndroidImageRenderer.scaleCropToActual(PixelCrop(-40.0, -20.0, 80, 40), PixelSize(41, 21), 80, 40, 0)
        assertTrue(crop.left + crop.width <= 41.0 / 2.0 + 1e-9)
        assertTrue(crop.top + crop.height <= 21.0 / 2.0 + 1e-9)
        assertTrue(crop.left >= -41.0 / 2.0 - 1e-9 && crop.top >= -21.0 / 2.0 - 1e-9)
    }

    @Test fun rotatedScaledCropShrinksUntilInsideTheRotatedValidArea() {
        // A 4000x3000 source cropped at centered(…, 1°, 3:4) and decoded at half size: the width
        // rounded up from the unrotated clamp can overhang the rotated valid area by half a pixel,
        // which isInside (rotated corners, 1e-7 tolerance) would reject. The shrink loop must fix it.
        val crop4000 = CropGeometry.centered(4000, 3000, 1, 3, 4)
        val crop = AndroidImageRenderer.scaleCropToActual(crop4000, PixelSize(2000, 1500), 4000, 3000, 1)
        assertTrue(CropGeometry.isInside(crop, PixelSize(2000, 1500), 1))
        assertTrue(crop.width >= 1 && crop.height >= 1)
    }

    @Test fun quarterTurnCropIsNotClampedToTheUnrotatedDecodedBounds() {
        // At 90° the rotated valid area's height is the decoded WIDTH (2000), so a portrait 3:4
        // crop's mapped height may legitimately exceed actual.height (1500). The old unrotated
        // clamp cut it down and broke the ratio; the shrink loop alone must decide the fit.
        val crop4000 = CropGeometry.centered(4000, 3000, 90, 3, 4)
        val crop = AndroidImageRenderer.scaleCropToActual(crop4000, PixelSize(2000, 1500), 4000, 3000, 90)
        assertTrue(CropGeometry.isInside(crop, PixelSize(2000, 1500), 90))
        assertTrue(crop.width >= 1 && crop.height >= 1)
        // Aspect survives: width/height ≈ 3/4 within one rounding step of the re-derived height.
        assertTrue(kotlin.math.abs(crop.width.toDouble() / crop.height - 3.0 / 4.0) <= 1.0 / crop.height + 1e-9)
    }
}
