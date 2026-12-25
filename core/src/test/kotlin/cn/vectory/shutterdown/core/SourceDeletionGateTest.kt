// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import org.junit.Assert.assertTrue
import org.junit.Test

class SourceDeletionGateTest {
    private val imported = FileDigest("a".repeat(64), 10L)
    private fun record(evidence: SourceEvidence) =
        ImportRecord("p1", "content://media/external/images/media/7", evidence, imported, "p1.orig.jpg")

    private fun source(canDelete: Boolean) = object : SourcePort {
        override fun probe(uri: String) = SourceProbe.UNKNOWN
        override fun canDelete(uri: String) = canDelete
    }

    @Test fun `both verified and unverified addressable sources are offered`() {
        for (evidence in SourceEvidence.entries) {
            val verdicts = SourceDeletionGate.check(listOf(record(evidence)), source(canDelete = true))
            assertTrue(verdicts.single() is DeleteGate.MayRequest)
        }
    }

    @Test fun `a source the system delete API cannot address is refused`() {
        val verdicts = SourceDeletionGate.check(listOf(record(SourceEvidence.UNVERIFIED)), source(canDelete = false))
        assertTrue(verdicts.single() is DeleteGate.Refused)
    }
}
