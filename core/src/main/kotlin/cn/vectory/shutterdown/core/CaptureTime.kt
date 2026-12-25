// SPDX-License-Identifier: GPL-3.0-only
// Adapted from the reference algorithms under docs/reference-code; platform ports remain capability-gated.
package cn.vectory.shutterdown.core

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.DecimalStyle
import java.time.format.ResolverStyle
import java.util.Locale

enum class TimeSource { EXIF_DATE_TIME_ORIGINAL, EXIF_DATE_TIME_DIGITIZED, MEDIASTORE_DATE_TAKEN, IMPORT_TIME, USER_ENTERED }
enum class TimeConfidence { CAMERA_ORIGINAL, NEEDS_USER_CONFIRMATION, USER_CONFIRMED }

/**
 * Raw tag strings read from the IMPORTED private original (not the provider stream, not the upload JPEG).
 * ModifyDate / DateTime (0x0132) is deliberately absent: it is the last-edit time, never the capture time.
 */
data class RawCaptureTags(
    val dateTimeOriginal: String?, val subSecTimeOriginal: String?, val offsetTimeOriginal: String?,
    val dateTimeDigitized: String? = null, val subSecTimeDigitized: String? = null, val offsetTimeDigitized: String? = null,
)

/** Port, NOT implemented. Android adapter idea: androidx.exifinterface ExifInterface(File) on the private original. */
fun interface ImportedMetadataPort { fun readCaptureTags(originalAssetId: String): RawCaptureTags }

/** Fraction digits exactly as written: "5" = 0.5 s, "05" = 0.05 s, "123" = 0.123 s. Compared as a decimal fraction. */
data class SubSecond(val digits: String) : Comparable<SubSecond> {
    init { require(digits.isNotEmpty() && digits.all { it in '0'..'9' }) }
    val nanos: Int get() = digits.take(9).padEnd(9, '0').toInt()
    override fun compareTo(other: SubSecond): Int {
        val n = maxOf(digits.length, other.digits.length)
        return digits.padEnd(n, '0').compareTo(other.digits.padEnd(n, '0'))
    }
}

data class CaptureTime(
    val wallClock: LocalDateTime,   // as written by the camera, whole seconds
    val subSecond: SubSecond?,
    val offset: ZoneOffset?,        // null = unknown; never assumed UTC, never filled with the phone's current zone
    val source: TimeSource,
    val confidence: TimeConfidence,
    val warnings: List<String> = emptyList(),
) {
    val usableForNaming: Boolean get() = confidence != TimeConfidence.NEEDS_USER_CONFIRMATION
}

sealed interface FallbackCandidate {
    val source: TimeSource
    data class WallClock(val time: CaptureTime) : FallbackCandidate {
        override val source: TimeSource get() = time.source
    }
    /** Epoch instants (MediaStore DATE_TAKEN, import time) become a wall clock with a zone the
     *  caller picks（2026-11-04：EXIF 缺失时由存储层以系统时区 promote IMPORT_TIME 兜底，
     *  见 ADR-0001；本类型仅承载候选，不选择时区）。 */
    data class EpochInstant(override val source: TimeSource, val instant: Instant) : FallbackCandidate
}

sealed interface CaptureTimeResult {
    data class Resolved(val time: CaptureTime) : CaptureTimeResult
    /** Default for missing/invalid DateTimeOriginal: 本层绝不静默取 now / 静默取任何候选——
     *  兜底提升（2026-11-04：IMPORT_TIME + 系统时区）由存储层在导入时完成。 */
    data class NeedsUserTime(val reason: String, val candidates: List<FallbackCandidate>) : CaptureTimeResult
}

object CaptureTimeParser {
    private val EXIF_SHAPE = Regex("[0-9]{4}:[0-9]{2}:[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}")
    private val OFFSET_SHAPE = Regex("[+-][0-9]{2}:[0-9]{2}")
    private val EXIF_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT).withDecimalStyle(DecimalStyle.STANDARD)
    /** Upload stem. MM = month, mm = minute, HH = 0-23. No ':' (SMB/Windows-safe). Example "2024-03-05 070809". */
    private val NAME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HHmmss", Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT).withDecimalStyle(DecimalStyle.STANDARD)

    sealed interface Field {
        data class Ok(val value: LocalDateTime) : Field
        data class Bad(val why: String) : Field
        data object Absent : Field
    }

    fun parseDateTime(raw: String?): Field {
        val s = raw?.trimEnd('\u0000', ' ') ?: return Field.Absent
        if (s.all { it == ' ' || it == ':' }) return Field.Absent            // EXIF "unknown" is blank-filled
        if (!EXIF_SHAPE.matches(s)) return Field.Bad("not 'YYYY:MM:DD HH:MM:SS': '$s'")
        if (s.startsWith("0000:00:00")) return Field.Bad("zero date")
        if (s.endsWith(":60")) return Field.Bad("second 60 unsupported (not normalised to next minute)")
        return try {
            val t = LocalDateTime.parse(s, EXIF_FMT)                             // STRICT: no 02-30, no hour 24
            if (t.year < 1) Field.Bad("year 0 outside 1..9999") else Field.Ok(t)
        } catch (e: DateTimeParseException) {
            Field.Bad("invalid calendar value '$s'")
        }
    }

    fun parseSubSec(raw: String?, warnings: MutableList<String>): SubSecond? {
        val s = raw?.trim('\u0000', ' ') ?: return null
        if (s.isEmpty()) return null
        if (!s.all { it in '0'..'9' }) { warnings += "SubSecTime ignored (non-digit) '$s'"; return null }
        if (s.length > 9) warnings += "SubSecTime finer than 1 ns; digits kept, nanos truncated"
        return SubSecond(s)
    }

    fun parseOffset(raw: String?, warnings: MutableList<String>): ZoneOffset? {
        val s = raw?.trim('\u0000', ' ') ?: return null
        if (s.isEmpty() || s == ":") return null                              // blank-filled = unknown
        if (!OFFSET_SHAPE.matches(s)) { warnings += "OffsetTime invalid, kept unknown '$s'"; return null }
        return try { ZoneOffset.of(s) } catch (e: DateTimeException) {
            warnings += "OffsetTime out of range, kept unknown '$s'"; null
        }
    }

    fun resolve(tags: RawCaptureTags, mediaStoreDateTaken: Instant?, importedAt: Instant): CaptureTimeResult {
        val candidates = buildList {
            digitizedCandidate(tags)?.let { add(it) }
            mediaStoreDateTaken?.let { add(FallbackCandidate.EpochInstant(TimeSource.MEDIASTORE_DATE_TAKEN, it)) }
            add(FallbackCandidate.EpochInstant(TimeSource.IMPORT_TIME, importedAt))
        }
        return when (val f = parseDateTime(tags.dateTimeOriginal)) {
            is Field.Ok -> {
                val w = mutableListOf<String>()
                val sub = parseSubSec(tags.subSecTimeOriginal, w)
                val off = parseOffset(tags.offsetTimeOriginal, w)
                CaptureTimeResult.Resolved(
                    CaptureTime(f.value, sub, off, TimeSource.EXIF_DATE_TIME_ORIGINAL, TimeConfidence.CAMERA_ORIGINAL, w))
            }
            is Field.Bad -> CaptureTimeResult.NeedsUserTime("DateTimeOriginal invalid: ${f.why}", candidates)
            Field.Absent -> CaptureTimeResult.NeedsUserTime("DateTimeOriginal missing", candidates)
        }
    }

    private fun digitizedCandidate(tags: RawCaptureTags): FallbackCandidate? {
        val f = parseDateTime(tags.dateTimeDigitized) as? Field.Ok ?: return null
        val w = mutableListOf<String>()
        val sub = parseSubSec(tags.subSecTimeDigitized, w)
        val off = parseOffset(tags.offsetTimeDigitized, w)
        return FallbackCandidate.WallClock(
            CaptureTime(f.value, sub, off, TimeSource.EXIF_DATE_TIME_DIGITIZED, TimeConfidence.NEEDS_USER_CONFIRMATION, w))
    }

    /** An explicit user action promotes a candidate（2026-11-04 后，存储层也会以
     *  IMPORT_TIME + 系统时区兜底 promote，见 VaultRepository.resolvedCaptureTime）。 */
    fun confirm(c: FallbackCandidate.WallClock): CaptureTime = c.time.copy(confidence = TimeConfidence.USER_CONFIRMED)

    fun confirm(c: FallbackCandidate.EpochInstant, userChosenOffset: ZoneOffset): CaptureTime =
        CaptureTime(LocalDateTime.ofInstant(c.instant, userChosenOffset), null, userChosenOffset, c.source, TimeConfidence.USER_CONFIRMED)

    /** The bucket text. Offsets are NOT applied: same visible text = same bucket, whatever the offset. */
    fun nameStem(t: CaptureTime): String {
        require(t.usableForNaming) { "capture time not confirmed" }
        return t.wallClock.format(NAME_FMT)
    }

    // ---------------------------------------------------------------- upload EXIF allowlist (2026-12-13)
    // The upload/share JPEG carries ONLY the capture time as EXIF (DateTimeOriginal + SubSecTimeOriginal +
    // OffsetTimeOriginal). GPS, Make/Model/Lens, exposure parameters, Orientation, thumbnails and XMP are forbidden.

    /** EXIF `DateTimeOriginal` text: the camera wall clock, never converted to another zone. */
    fun exifDateTimeOriginal(t: CaptureTime): String = t.wallClock.format(EXIF_FMT)

    /** EXIF `SubSecTimeOriginal` digits exactly as written by the source; null when unknown. */
    fun exifSubSecTimeOriginal(t: CaptureTime): String? = t.subSecond?.digits

    /** EXIF `OffsetTimeOriginal` (`+08:00`); null when the zone is unknown — never filled with the phone's zone. */
    fun exifOffsetTimeOriginal(t: CaptureTime): String? {
        val offset = t.offset ?: return null
        // EXIF OffsetTimeOriginal is ±HH:mm only: UTC is "+00:00", never "Z"; sub-minute offsets are unrepresentable.
        if (offset.totalSeconds % 60 != 0) return null
        val total = offset.totalSeconds
        val sign = if (total < 0) '-' else '+'
        val absolute = kotlin.math.abs(total)
        return String.format(java.util.Locale.ROOT, "%c%02d:%02d", sign, absolute / 3600, (absolute % 3600) / 60)
    }
}
