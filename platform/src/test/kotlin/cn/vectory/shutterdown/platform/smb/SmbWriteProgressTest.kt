// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.smb

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SmbWriteProgressTest {
    @Test fun shortWritesAdvanceByAcknowledgedBytesUntilTheEntireBufferIsWritten() {
        val writes = mutableListOf<Pair<Int, Int>>()
        val progress = mutableListOf<Double>()
        val size = 96 * 1024
        writeSmbChunks(size, progress::add) { offset, length ->
            writes += offset to length
            minOf(length, 32 * 1024).toLong()
        }
        assertEquals(listOf(0 to 65536, 32768 to 65536, 65536 to 32768), writes)
        assertEquals(listOf(1.0 / 3, 2.0 / 3, 1.0), progress)
    }

    @Test fun noProgressIsReportedForAFailedChunk() {
        val progress = mutableListOf<Double>()
        assertThrows(IOException::class.java) {
            writeSmbChunks(100, progress::add) { offset, _ -> if (offset == 0) 20L else 0L }
        }
        assertEquals(listOf(0.2), progress)
    }
}
