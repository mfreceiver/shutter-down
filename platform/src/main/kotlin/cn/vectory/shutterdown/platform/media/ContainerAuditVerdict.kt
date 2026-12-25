// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.media

import androidx.exifinterface.media.ExifInterface
import java.io.File

/**
 * Raw TAG_ORIENTATION attribute value for diagnostics: the literal EXIF value with
 * -1 = attribute absent. No policy, no audit — just what is on disk.
 */
fun rawOrientationValue(file: File): Int =
    ExifInterface(file).getAttributeInt(ExifInterface.TAG_ORIENTATION, -1)
