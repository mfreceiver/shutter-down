// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import java.io.InputStream
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UploadFingerprintTest {
    private class SyntheticStream(private var remaining: Long) : InputStream() {
        var reads = 0
            private set
        override fun read(): Int = error("expected bounded bulk reads")
        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            check(target.size <= 64 * 1024)
            if (remaining == 0L) return -1
            val count = minOf(length.toLong(), remaining).toInt()
            target.fill(0, offset, offset + count)
            remaining -= count
            reads++
            return count
        }
    }

    @Test fun `conflict digest reads a 520 MiB stream with a bounded buffer and checks cancellation per chunk`() {
        val length = 520L * 1024 * 1024
        val cancelled = SyntheticStream(length)
        val stop = runCatching {
            Digests.fingerprint(cancelled) { if (cancelled.reads == 2) throw CancellationException() }
        }
        assertTrue(stop.exceptionOrNull() is CancellationException)
        assertEquals(2, cancelled.reads)
        assertEquals(Fingerprint("abf51ad954b246009dfe5a50ecd582fd5b8f1b8b27f30393853c3ef721e7fa6e", length),
            Digests.fingerprint(SyntheticStream(length)) {})
    }
}
