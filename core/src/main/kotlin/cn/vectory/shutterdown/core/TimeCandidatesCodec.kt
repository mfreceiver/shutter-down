// SPDX-License-Identifier: GPL-3.0-only
// G8: lossless text codec for the capture-time fallback candidates persisted at import so TimeEntrySheet
// can offer one-tap fills. Pure logic (JVM-tested); the storage layer stores the encoded payload verbatim.
package cn.vectory.shutterdown.core

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * Encodes [FallbackCandidate] lists as newline-separated records:
 * `W|<source>|<ISO LocalDateTime>|<subsec digits or ->|<offset totalSeconds or ->` for wall-clock
 * candidates, `E|<source>|<epochMilli>` for epoch-instant candidates. Unknown/malformed lines are
 * dropped on decode — persisted candidates are a convenience, never a correctness dependency.
 */
object TimeCandidatesCodec {

    fun encode(candidates: List<FallbackCandidate>): String = candidates.joinToString("\n") { c ->
        when (c) {
            is FallbackCandidate.WallClock -> buildString {
                append("W|").append(c.time.source.name).append('|').append(c.time.wallClock)
                append('|').append(c.time.subSecond?.digits ?: "-")
                append('|').append(c.time.offset?.totalSeconds?.toString() ?: "-")
            }
            is FallbackCandidate.EpochInstant -> "E|${c.source.name}|${c.instant.toEpochMilli()}"
        }
    }

    fun decode(payload: String): List<FallbackCandidate> = payload.lines().mapNotNull { line ->
        val parts = line.split('|')
        try {
            when (parts.getOrNull(0)) {
                "W" -> {
                    val source = TimeSource.valueOf(parts[1])
                    FallbackCandidate.WallClock(
                        CaptureTime(
                            wallClock = LocalDateTime.parse(parts[2]),
                            subSecond = parts[3].takeUnless { it.isEmpty() || it == "-" }?.let(::SubSecond),
                            offset = parts[4].takeUnless { it.isEmpty() || it == "-" }?.toInt()
                                ?.let(ZoneOffset::ofTotalSeconds),
                            source = source,
                            confidence = TimeConfidence.NEEDS_USER_CONFIRMATION,
                        )
                    )
                }
                "E" -> FallbackCandidate.EpochInstant(TimeSource.valueOf(parts[1]), Instant.ofEpochMilli(parts[2].toLong()))
                else -> null
            }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: java.time.format.DateTimeParseException) {
            null
        }
    }
}
