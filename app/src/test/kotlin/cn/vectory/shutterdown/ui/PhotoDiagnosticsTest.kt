// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.OpDebugLog
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PhotoDiagnosticsTest {
    @Test fun `a failed read exposes no copyable report and can be retried`() {
        val failed = readPhotoDiagnostics { throw IOException("private-file-path") }

        assertTrue(failed.isFailure)
        assertNull(failed.getOrNull())
        val log = OpDebugLog.snapshot().last()
        assertTrue(log.contains("IOException"))
        assertFalse(log.contains("private-file-path"))
        assertEquals("EXIF report", readPhotoDiagnostics { "EXIF report" }.getOrNull())
    }

    @Test fun `a cancelled read is propagated`() {
        val cancelled = CancellationException()
        assertSame(cancelled, assertThrows(CancellationException::class.java) {
            readPhotoDiagnostics { throw cancelled }
        })
    }
}
