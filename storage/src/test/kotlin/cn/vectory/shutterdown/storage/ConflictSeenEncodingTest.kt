// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.storage

import cn.vectory.shutterdown.core.RemoteIdentity
import org.junit.Assert.assertEquals
import org.junit.Test

class ConflictSeenEncodingTest {
    @Test fun `last-write time without size is rejected before it can shift columns`() {
        val error = runCatching {
            encodeConflictSeen(RemoteIdentity("id", "v", lastWriteEpochMs = 123))
        }.exceptionOrNull()

        assertEquals(IllegalArgumentException::class.java, error?.javaClass)
    }

    @Test fun `valid identities preserve the existing field order`() {
        assertEquals("id|v", encodeConflictSeen(RemoteIdentity("id", "v")))
        assertEquals("id|v|42", encodeConflictSeen(RemoteIdentity("id", "v", sizeBytes = 42)))
        assertEquals("id|v|42|123", encodeConflictSeen(RemoteIdentity("id", "v", 42, 123)))
    }
}
