// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.imaging

import cn.vectory.shutterdown.core.AssetInspectionException
import cn.vectory.shutterdown.core.AssetInspectionReason.IMAGE_DATA_INVALID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Canonical-missing policy (2026-11-02): a missing EXIF Orientation (reader sentinel -1) or an
 * explicit 0 with correct pixel direction is the user's normal camera output and resolves to
 * NORMAL (1) — never UNPROVEN, no container absence audit. Legal 1..8 pass through unchanged;
 * any other value is invalid data.
 */
class ExifOrientationPolicyTest {
    @Test fun allLegalValuesPassThrough() {
        for (value in 1..8) assertEquals(value, ExifOrientationPolicy.resolve(value))
    }

    @Test fun missingOrientationIsCanonicalNormal() {
        assertEquals(1, ExifOrientationPolicy.resolve(-1))
        assertEquals(1, ExifOrientationPolicy.resolve(0))
    }

    @Test fun malformedValuesAreInvalidDataNeverNormal() {
        for (value in listOf(-2, 9, Int.MIN_VALUE, Int.MAX_VALUE)) {
            assertEquals(IMAGE_DATA_INVALID,
                assertThrows(AssetInspectionException::class.java) { ExifOrientationPolicy.resolve(value) }.reason)
        }
    }

    @Test fun lenientMatchesStrictUnderCanonicalRuling() {
        for (value in 1..8) assertEquals(value, ExifOrientationPolicy.resolveLenient(value))
        assertEquals(1, ExifOrientationPolicy.resolveLenient(-1))
        assertEquals(1, ExifOrientationPolicy.resolveLenient(0))
        assertEquals(IMAGE_DATA_INVALID,
            assertThrows(AssetInspectionException::class.java) { ExifOrientationPolicy.resolveLenient(9) }.reason)
    }
}
