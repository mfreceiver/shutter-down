// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/** G8: candidate-codec round trip and malformed-line resilience (pure JVM logic). */
class TimeCandidatesCodecTest {

    @Test fun `round trips wall-clock and epoch candidates losslessly`() {
        val candidates = listOf(
            FallbackCandidate.WallClock(
                CaptureTime(
                    wallClock = LocalDateTime.of(2024, 3, 5, 7, 8, 9),
                    subSecond = SubSecond("250"),
                    offset = ZoneOffset.ofTotalSeconds(8 * 3600),
                    source = TimeSource.EXIF_DATE_TIME_DIGITIZED,
                    confidence = TimeConfidence.NEEDS_USER_CONFIRMATION,
                ),
            ),
            FallbackCandidate.EpochInstant(TimeSource.MEDIASTORE_DATE_TAKEN, Instant.ofEpochMilli(1709627289250L)),
            FallbackCandidate.EpochInstant(TimeSource.IMPORT_TIME, Instant.ofEpochMilli(0)),
        )
        val decoded = TimeCandidatesCodec.decode(TimeCandidatesCodec.encode(candidates))
        assertEquals(candidates.size, decoded.size)
        val wall = decoded[0] as FallbackCandidate.WallClock
        assertEquals(LocalDateTime.of(2024, 3, 5, 7, 8, 9), wall.time.wallClock)
        assertEquals("250", wall.time.subSecond!!.digits)
        assertEquals(ZoneOffset.ofTotalSeconds(8 * 3600), wall.time.offset)
        assertEquals(TimeSource.EXIF_DATE_TIME_DIGITIZED, wall.time.source)
        assertEquals((candidates[1] as FallbackCandidate.EpochInstant).instant,
            (decoded[1] as FallbackCandidate.EpochInstant).instant)
        assertEquals((candidates[2] as FallbackCandidate.EpochInstant).instant,
            (decoded[2] as FallbackCandidate.EpochInstant).instant)
    }

    @Test fun `optional subsecond and offset use dash placeholders`() {
        val candidate = FallbackCandidate.WallClock(
            CaptureTime(
                wallClock = LocalDateTime.of(2026, 1, 2, 3, 4, 5),
                subSecond = null, offset = null,
                source = TimeSource.EXIF_DATE_TIME_DIGITIZED,
                confidence = TimeConfidence.NEEDS_USER_CONFIRMATION,
            ),
        )
        val decoded = TimeCandidatesCodec.decode(TimeCandidatesCodec.encode(listOf(candidate)))
            .single() as FallbackCandidate.WallClock
        assertEquals(null, decoded.time.subSecond)
        assertEquals(null, decoded.time.offset)
    }

    @Test fun `drops malformed and unknown lines instead of failing`() {
        val payload = listOf(
            "W|NOT_A_SOURCE|2024-03-05T07:08:09|-|-",          // unknown enum
            "W|EXIF_DATE_TIME_DIGITIZED|not-a-date|-|-",       // unparsable clock
            "E|IMPORT_TIME|not-a-number",                       // unparsable epoch
            "X|garbage",                                         // unknown record kind
            TimeCandidatesCodec.encode(listOf(FallbackCandidate.EpochInstant(TimeSource.IMPORT_TIME, Instant.ofEpochMilli(5)))),
        ).joinToString("\n")
        val decoded = TimeCandidatesCodec.decode(payload)
        assertEquals(1, decoded.size)
        assertEquals(5L, (decoded.single() as FallbackCandidate.EpochInstant).instant.toEpochMilli())
    }

    @Test fun `empty input encodes and decodes to empty`() {
        assertTrue(TimeCandidatesCodec.decode(TimeCandidatesCodec.encode(emptyList())).isEmpty())
        assertTrue(TimeCandidatesCodec.decode("").isEmpty())
    }
}
