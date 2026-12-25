// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.imaging

import cn.vectory.shutterdown.core.CaptureTime
import cn.vectory.shutterdown.core.CaptureTimeParser
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 2026-12-13：上传/分享 JPG 保留拍摄时间，但禁止 GPS、机型、拍摄参数等泄露。
 *
 * The ONLY metadata an upload JPEG may carry is the capture time, as these three EXIF tags:
 * `DateTimeOriginal` (0x9003), `SubSecTimeOriginal` (0x9291) and `OffsetTimeOriginal` (0x9011).
 * Everything else — GPS IFD, Make/Model/LensModel/Software/Artist/Copyright/UserComment,
 * exposure/aperture/ISO/focal parameters, Orientation, DateTimeDigitized/ModifyDate, thumbnails,
 * XMP — is forbidden. The bytes below are generated from scratch by this file; no source metadata
 * is ever copied. Filenames keep the same capture time independently.
 */
data class ExifCaptureTime(
    val dateTimeOriginal: String,
    val subSecTimeOriginal: String?,
    val offsetTimeOriginal: String?,
) {
    init {
        require(DATE_TIME_TEXT.matches(dateTimeOriginal)) { "DateTimeOriginal must be yyyy:MM:dd HH:mm:ss" }
        subSecTimeOriginal?.let { require(SUB_SEC_TEXT.matches(it)) { "SubSecTimeOriginal must be digits" } }
        offsetTimeOriginal?.let { require(OFFSET_TEXT.matches(it)) { "OffsetTimeOriginal must be +HH:mm" } }
    }

    companion object {
        internal val DATE_TIME_TEXT = Regex("[0-9]{4}:[0-9]{2}:[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}")
        internal val SUB_SEC_TEXT = Regex("[0-9]{1,32}")
        internal val OFFSET_TEXT = Regex("[+-][0-9]{2}:[0-9]{2}")

        fun of(time: CaptureTime) = ExifCaptureTime(
            CaptureTimeParser.exifDateTimeOriginal(time),
            // APP1 budget: at most 32 sub-second digits (source EXIF may carry more; keep the most significant ones).
            CaptureTimeParser.exifSubSecTimeOriginal(time)?.take(32),
            CaptureTimeParser.exifOffsetTimeOriginal(time),
        )
    }
}

internal object UploadExifTags {
    const val EXIF_IFD = 0x8769
    const val GPS_IFD = 0x8825
    const val DATE_TIME_ORIGINAL = 0x9003
    const val OFFSET_TIME_ORIGINAL = 0x9011
    const val SUB_SEC_TIME_ORIGINAL = 0x9291
    const val TYPE_ASCII = 2
    const val TYPE_LONG = 4
}

/** Writes the allowlisted EXIF APP1 segment into a freshly compressed JPEG (big-endian TIFF, IFD0 → Exif IFD). */
internal object MinimalExifWriter {
    /**
     * Rewrites [file] in place through a sibling temporary file: every APPn (JFIF APP0, ICC APP2, XMP...) and
     * COM segment is dropped — including any ICC profile the platform encoder attached — and exactly one APP1
     * with the capture-time allowlist is inserted right after SOI. The file is never held in memory as a whole.
     */
    fun write(file: File, capture: CaptureTime) {
        val app1 = segment(ExifCaptureTime.of(capture))
        val temp = File(file.parentFile, "${file.name}.exif-tmp")
        try {
            BufferedInputStream(FileInputStream(file)).use { input ->
                FileOutputStream(temp).use { output ->
                    if (input.read() != 0xFF || input.read() != 0xD8) throw IOException("not a JPEG")
                    output.write(0xFF)
                    output.write(0xD8)
                    output.write(app1)
                    rewrite(input, output)
                    output.flush()
                    output.fd.sync()
                }
            }
            moveAtomically(temp, file)
        } finally {
            temp.delete()
        }
    }

    /** Full APP1 marker segment (`FF E1`, length, `Exif\0\0`, TIFF header + IFD0 + Exif IFD + values). */
    fun segment(capture: ExifCaptureTime): ByteArray {
        val values = buildList {
            add(UploadExifTags.DATE_TIME_ORIGINAL to asciiZ(capture.dateTimeOriginal))
            capture.subSecTimeOriginal?.let { add(UploadExifTags.SUB_SEC_TIME_ORIGINAL to asciiZ(it)) }
            capture.offsetTimeOriginal?.let { add(UploadExifTags.OFFSET_TIME_ORIGINAL to asciiZ(it)) }
        }.sortedBy { it.first }

        val ifd0Offset = 8
        val exifIfdOffset = ifd0Offset + 2 + 12 + 4
        val exifIfdSize = 2 + 12 * values.size + 4
        val dataStart = exifIfdOffset + exifIfdSize
        var dataCursor = dataStart
        // TIFF recommends word-aligned value offsets; pad only BETWEEN values so the last value ends the block.
        val offsets = values.map { (_, bytes) ->
            if (bytes.size <= 4) -1 else {
                if (dataCursor % 2 != 0) dataCursor++
                val at = dataCursor
                dataCursor += bytes.size
                at
            }
        }
        val tiff = ByteArray(dataCursor)

        tiff[0] = 'M'.code.toByte()
        tiff[1] = 'M'.code.toByte()
        putU16(tiff, 2, 42)
        putU32(tiff, 4, ifd0Offset.toLong())

        putU16(tiff, ifd0Offset, 1)
        putEntry(tiff, ifd0Offset + 2, UploadExifTags.EXIF_IFD, UploadExifTags.TYPE_LONG, 1, exifIfdOffset.toLong())
        putU32(tiff, ifd0Offset + 2 + 12, 0)

        putU16(tiff, exifIfdOffset, values.size)
        values.forEachIndexed { index, (tag, bytes) ->
            val entry = exifIfdOffset + 2 + index * 12
            val value = if (bytes.size <= 4) {
                bytes.copyInto(tiff, entry + 8)
                inlineValue(bytes)
            } else {
                val at = offsets[index]
                bytes.copyInto(tiff, at)
                at.toLong()
            }
            putEntry(tiff, entry, tag, UploadExifTags.TYPE_ASCII, bytes.size, value)
        }
        putU32(tiff, exifIfdOffset + 2 + 12 * values.size, 0)

        val payload = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + tiff
        val length = payload.size + 2
        require(length <= 0xFFFF) { "EXIF segment too large" }
        return ByteArray(4 + payload.size).also { out ->
            out[0] = 0xFF.toByte()
            out[1] = 0xE1.toByte()
            out[2] = (length shr 8).toByte()
            out[3] = length.toByte()
            payload.copyInto(out, 4)
        }
    }

    private fun moveAtomically(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /** Streams marker segments, dropping APP0..APP15 and COM; entropy-coded scan data is copied verbatim. */
    private fun rewrite(input: InputStream, output: OutputStream) {
        var pending = -1
        while (true) {
            val marker = if (pending >= 0) pending.also { pending = -1 } else readMarker(input) ?: throw IOException("JPEG ended before EOI")
            if (marker == 0xD9) {
                output.write(0xFF)
                output.write(marker)
                input.copyTo(output) // Trailing bytes are preserved here; the inspector rejects them.
                return
            }
            if (marker == 0xD8) throw IOException("duplicate SOI")
            val length = readU16(input)
            if (length < 2) throw IOException("bad JPEG segment length")
            val payload = ByteArray(length - 2).also { readFully(input, it) }
            if (marker in 0xE0..0xEF || marker == 0xFE) continue
            output.write(0xFF)
            output.write(marker)
            output.write((length shr 8) and 0xFF)
            output.write(length and 0xFF)
            output.write(payload)
            if (marker == 0xDA) pending = copyEntropy(input, output)
        }
    }

    private fun readMarker(input: InputStream): Int? {
        var value = input.read()
        if (value < 0) return null
        if (value != 0xFF) throw IOException("expected JPEG marker")
        do { value = input.read() } while (value == 0xFF)
        if (value < 0) throw IOException("truncated JPEG marker")
        return value
    }

    private fun readU16(input: InputStream): Int {
        val high = input.read()
        val low = input.read()
        if (high < 0 || low < 0) throw IOException("truncated JPEG segment")
        return (high shl 8) or low
    }

    private fun readFully(input: InputStream, buffer: ByteArray) {
        var read = 0
        while (read < buffer.size) {
            val count = input.read(buffer, read, buffer.size - read)
            if (count < 0) throw IOException("truncated JPEG segment")
            read += count
        }
    }

    /** Copies entropy data through the next non-restart marker and returns that marker. */
    private fun copyEntropy(input: InputStream, output: OutputStream): Int {
        while (true) {
            val value = input.read()
            if (value < 0) throw IOException("JPEG ended inside a scan")
            if (value != 0xFF) {
                output.write(value)
                continue
            }
            var marker = input.read()
            while (marker == 0xFF) marker = input.read()
            if (marker < 0) throw IOException("truncated JPEG scan")
            when {
                marker == 0x00 -> {
                    output.write(0xFF)
                    output.write(0x00)
                }
                marker in 0xD0..0xD7 -> {
                    output.write(0xFF)
                    output.write(marker)
                }
                else -> return marker
            }
        }
    }

    private fun asciiZ(value: String): ByteArray = value.toByteArray(Charsets.US_ASCII) + 0.toByte()

    /** Inline (≤4 byte) TIFF values are left-aligned inside the 4-byte field; pad on the right. */
    private fun inlineValue(bytes: ByteArray): Long {
        var value = 0L
        bytes.forEachIndexed { index, byte -> value = value or ((byte.toLong() and 0xFF) shl (8 * (3 - index))) }
        return value
    }

    private fun putEntry(buffer: ByteArray, at: Int, tag: Int, type: Int, count: Int, value: Long) {
        putU16(buffer, at, tag)
        putU16(buffer, at + 2, type)
        putU32(buffer, at + 4, count.toLong())
        putU32(buffer, at + 8, value)
    }

    private fun putU16(buffer: ByteArray, at: Int, value: Int) {
        buffer[at] = (value shr 8).toByte()
        buffer[at + 1] = value.toByte()
    }

    private fun putU32(buffer: ByteArray, at: Int, value: Long) {
        buffer[at] = (value shr 24).toByte()
        buffer[at + 1] = (value shr 16).toByte()
        buffer[at + 2] = (value shr 8).toByte()
        buffer[at + 3] = value.toByte()
    }
}

/** Facts extracted from an EXIF APP1 TIFF block. [capture] is non-null only when all three allowed tags parse. */
class ExifStructure(
    val ifd0Tags: Set<Int>,
    val exifIfdTags: Set<Int>,
    val capture: ExifCaptureTime?,
    val gpsIfdPresent: Boolean,
    val thumbnailIfdPresent: Boolean,
) {
    /** True only for the exact upload allowlist: IFD0 → Exif IFD with DateTimeOriginal (+ optional sub-second/offset). */
    fun conformsUploadAllowlist(): Boolean {
        val time = capture ?: return false
        val expected = buildSet {
            add(UploadExifTags.DATE_TIME_ORIGINAL)
            if (time.subSecTimeOriginal != null) add(UploadExifTags.SUB_SEC_TIME_ORIGINAL)
            if (time.offsetTimeOriginal != null) add(UploadExifTags.OFFSET_TIME_ORIGINAL)
        }
        return !gpsIfdPresent && !thumbnailIfdPresent &&
            ifd0Tags == setOf(UploadExifTags.EXIF_IFD) && exifIfdTags == expected
    }
}

/**
 * Defensive reader for the upload EXIF segment. Returns null for anything malformed or ambiguous
 * (unknown IFD layout, duplicate tags, non-ASCII values, out-of-range pointers, overlapping
 * directories/values, non-zero inline padding, unconsumed trailing bytes); callers must fail closed.
 */
internal object ExifAllowlistReader {
    fun read(tiff: ByteArray): ExifStructure? = try {
        parse(Tiff(tiff))
    } catch (_: RuntimeException) {
        null
    }

    private fun parse(tiff: Tiff): ExifStructure? {
        val ifd0 = tiff.ifd(tiff.u32(4)) ?: return null
        val ifd0Tags = ifd0.entries.map { it.tag }.toSet()
        if (ifd0Tags.size != ifd0.entries.size) return null
        val gps = ifd0Tags.contains(UploadExifTags.GPS_IFD)
        val exifPointer = ifd0.entries.singleOrNull { it.tag == UploadExifTags.EXIF_IFD } ?: return null
        val exifIfd = tiff.ifd(tiff.pointer(exifPointer)) ?: return null
        val exifTags = exifIfd.entries.map { it.tag }.toSet()
        if (exifTags.size != exifIfd.entries.size) return null

        val dateEntry = exifIfd.entries.singleOrNull { it.tag == UploadExifTags.DATE_TIME_ORIGINAL } ?: return null
        val date = tiff.ascii(dateEntry, 20)?.takeIf { ExifCaptureTime.DATE_TIME_TEXT.matches(it) } ?: return null
        val subSec = exifIfd.entries.singleOrNull { it.tag == UploadExifTags.SUB_SEC_TIME_ORIGINAL }?.let { entry ->
            tiff.ascii(entry, 2, 33)?.takeIf { it.all(Char::isDigit) } ?: return null
        }
        val offset = exifIfd.entries.singleOrNull { it.tag == UploadExifTags.OFFSET_TIME_ORIGINAL }?.let { entry ->
            tiff.ascii(entry, 7)?.takeIf { ExifCaptureTime.OFFSET_TEXT.matches(it) } ?: return null
        }

        val ranges = mutableListOf(0..7, ifd0.range, exifIfd.range)
        val external = mutableListOf<IntRange>()
        for (entry in ifd0.entries + exifIfd.entries) {
            val size = tiff.valueSize(entry) ?: return null
            if (size <= 4) {
                if (!tiff.inlinePaddingZero(entry, size)) return null
            } else {
                val range = tiff.externalRange(entry, size) ?: return null
                external += range
            }
        }
        ranges += external
        for (i in ranges.indices) for (j in i + 1 until ranges.size) {
            if (ranges[i].first <= ranges[j].last && ranges[j].first <= ranges[i].last) return null
        }
        val lastEnd = external.maxOfOrNull { it.last + 1 } ?: return null
        if (lastEnd != tiff.size) return null
        // No unreferenced holes: every byte must belong to the header, an IFD or a value, except the writer's
        // single zero alignment pad between word-aligned values.
        val covered = BooleanArray(tiff.size)
        for (range in ranges) for (index in range) covered[index] = true
        var index = 0
        while (index < tiff.size) {
            if (covered[index]) { index++; continue }
            val start = index
            while (index < tiff.size && !covered[index]) index++
            if (index - start != 1 || !tiff.isZero(start)) return null
        }

        return ExifStructure(
            ifd0Tags = ifd0Tags,
            exifIfdTags = exifTags,
            capture = ExifCaptureTime(date, subSec, offset),
            gpsIfdPresent = gps,
            thumbnailIfdPresent = ifd0.next != 0L || exifIfd.next != 0L,
        )
    }

    private class Ifd(val entries: List<Entry>, val range: IntRange, val next: Long)

    private class Tiff(private val bytes: ByteArray) {
        private val little = when {
            bytes.size >= 8 && bytes[0] == 'I'.code.toByte() && bytes[1] == 'I'.code.toByte() -> true
            bytes.size >= 8 && bytes[0] == 'M'.code.toByte() && bytes[1] == 'M'.code.toByte() -> false
            else -> throw IllegalArgumentException("bad TIFF byte order")
        }

        val size: Int get() = bytes.size
        fun isZero(at: Int): Boolean = bytes[at] == 0.toByte()

        init {
            if (bytes.size < 8) throw IllegalArgumentException("TIFF header truncated")
            if (u16(2) != 42) throw IllegalArgumentException("bad TIFF magic")
        }

        fun u16(at: Int): Int {
            require(at >= 0 && at + 2 <= bytes.size)
            return if (little) (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)
            else ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)
        }

        fun u32(at: Int): Long {
            require(at >= 0 && at + 4 <= bytes.size)
            var value = 0L
            for (i in 0..3) {
                val shift = if (little) 8 * i else 8 * (3 - i)
                value = value or ((bytes[at + i].toLong() and 0xFF) shl shift)
            }
            return value
        }

        fun pointer(entry: Entry): Long {
            require(entry.type == UploadExifTags.TYPE_LONG && entry.count == 1)
            return u32(entry.valueField)
        }

        fun ifd(offset: Long): Ifd? {
            val at = checked(offset)
            val count = u16(at)
            if (count > 0x1000) return null
            val entriesEnd = at + 2 + count * 12
            if (entriesEnd + 4 > bytes.size) return null
            val entries = (0 until count).map { index ->
                val entry = at + 2 + index * 12
                Entry(u16(entry), u16(entry + 2), u32(entry + 4).toInt(), entry + 8)
            }
            return Ifd(entries, at..entriesEnd + 3, u32(entriesEnd))
        }

        /** TIFF type sizes; null for unknown types or counts that cannot fit the block. */
        fun valueSize(entry: Entry): Int? {
            val unit = when (entry.type) {
                1, 2, 6, 7 -> 1
                3, 8 -> 2
                4, 9, 11 -> 4
                5, 10, 12 -> 8
                else -> return null
            }
            if (entry.count < 0) return null
            val size = entry.count.toLong() * unit
            return if (size in 1..bytes.size.toLong()) size.toInt() else null
        }

        fun inlinePaddingZero(entry: Entry, size: Int): Boolean =
            (size until 4).all { bytes[entry.valueField + it] == 0.toByte() }

        fun externalRange(entry: Entry, size: Int): IntRange? {
            val at = checked(u32(entry.valueField))
            if (at.toLong() + size > bytes.size) return null
            return at until at + size
        }

        /** ASCII value with a mandatory trailing NUL; inline when count ≤ 4, else dereferenced. */
        fun ascii(entry: Entry, minCount: Int, maxCount: Int = minCount): String? {
            if (entry.type != UploadExifTags.TYPE_ASCII || entry.count !in minCount..maxCount) return null
            val size = entry.count
            val at = if (size <= 4) entry.valueField else checked(u32(entry.valueField))
            require(at + size <= bytes.size)
            if (bytes[at + size - 1] != 0.toByte()) return null
            val text = String(bytes, at, size - 1, Charsets.US_ASCII)
            return text.takeIf { chars -> chars.all { it.code in 0x20..0x7E } }
        }

        private fun checked(offset: Long): Int {
            require(offset in 0..Int.MAX_VALUE.toLong())
            val at = offset.toInt()
            require(at + 2 <= bytes.size)
            return at
        }
    }

    private class Entry(val tag: Int, val type: Int, val count: Int, val valueField: Int)
}
