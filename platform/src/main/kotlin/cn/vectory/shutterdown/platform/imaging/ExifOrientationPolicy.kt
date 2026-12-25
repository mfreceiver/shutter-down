// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.imaging

import cn.vectory.shutterdown.core.AssetInspectionException
import cn.vectory.shutterdown.core.AssetInspectionReason.IMAGE_DATA_INVALID

/**
 * Policy (2026-11-02): photos whose EXIF Orientation is missing (reader sentinel -1) or explicitly 0
 * with correct pixel direction are the user's canonical camera output — the direction is already baked
 * into the pixels. They resolve to NORMAL (1) and must never block import or be judged "unproven".
 * Container segments such as ICC/XMP are irrelevant to this decision.
 */
internal object ExifOrientationPolicy {
    /** Legal 1..8 pass through; missing (-1) and 0 mean "no rotation needed" (1); anything else is invalid data. */
    fun resolve(value: Int): Int = when {
        value in 1..8 -> value
        value == -1 || value == 0 -> 1
        else -> throw AssetInspectionException(IMAGE_DATA_INVALID)
    }

    /** Import-time resolution: identical to [resolve] under the canonical-missing policy (kept for source parity). */
    fun resolveLenient(value: Int): Int = resolve(value)
}
