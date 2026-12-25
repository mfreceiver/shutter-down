// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.media

import android.system.Os
import android.system.StructStat
import androidx.exifinterface.media.ExifInterface
import cn.vectory.shutterdown.platform.imaging.ExifOrientationPolicy
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/**
 * Fresh ExifInterface over the SAME open private file. The caller/storage must keep the private asset
 * immutable and leased for the whole inspect/render. fstat/path checks detect some changes; they are
 * NOT a source CAS, snapshot, or protection against same-inode same-timestamp writes. Later Bitmap
 * decodes still require that caller-owned immutability. Legal 1..8 are preserved; missing (-1) and 0
 * resolve to NORMAL (1) per the user's canonical-missing policy (2026-11-02) — no absence audit, no UNPROVEN.
 */
internal object PrivateImageOrientation {
    fun read(file: File): Int = withExif(file) { _, orientation -> orientation }

    /** Import-time read; identical to [read] under the canonical-missing policy. */
    fun readLenient(file: File): Int = withExif(file, lenient = true) { _, orientation -> orientation }

    fun <T> withExif(file: File, lenient: Boolean = false, block: (ExifInterface, Int) -> T): T = FileInputStream(file).use { input ->
        val before = Os.fstat(input.fd)
        val exif = ExifInterface(input.fd)
        val value = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, -1)
        val orientation = if (lenient) ExifOrientationPolicy.resolveLenient(value) else ExifOrientationPolicy.resolve(value)
        val result = block(exif, orientation)
        if (!same(before, Os.fstat(input.fd)) || !same(before, Os.stat(file.path)))
            throw IOException("PRIVATE_IMAGE_CHANGED_WHILE_READING")
        result
    }

    private fun same(a: StructStat, b: StructStat): Boolean = a.st_dev == b.st_dev && a.st_ino == b.st_ino &&
        a.st_size == b.st_size && a.st_mtime == b.st_mtime && a.st_ctime == b.st_ctime
}
