// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import java.io.File
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** S5 source-delete pure logic: Review eligibility split 与直通警示文案（2026-11-04 方案 a：结果跟踪/recheck/结果文案已移除）。 */
class SourceDeleteFlowTest {

    private fun asset() = Asset("a", File("/x"), "image/jpeg", 1, 1, 1, Fingerprint("h", 1L))

    private fun photo(
        id: String = "p1",
        libraryState: LibraryState = LibraryState.ACTIVE,
        evidence: SourceEvidence = SourceEvidence.MEDIASTORE_ORIGINAL_VERIFIED,
        deleteState: SourceDeleteState = SourceDeleteState.NOT_ELIGIBLE,
        lease: LeaseKind? = null,
        sourceIdentity: String = "content://media/external/images/media/42",
        deletedAt: Instant? = null,
    ) = Photo(
        id = id, revision = 0, original = asset(), processed = null,
        originalName = "$id.jpg", sourceIdentity = sourceIdentity,
        captureTime = null, needsUserTime = false, plannedUploadName = null,
        libraryState = libraryState, sourceEvidence = evidence,
        sourceDeleteState = deleteState, importedAt = Instant.EPOCH,
        uploadedAt = null, deletedAt = deletedAt, activeLease = lease,
    )

    // ---- Review eligibility ---------------------------------------------------------------

    @Test
    fun verifiedActiveUnprotectedPhotoIsEligible() {
        val review = SourceDeleteFlow.reviewEligibility(listOf(photo()), emptySet())
        assertEquals(listOf("p1"), review.eligible.map { it.photoId })
        assertTrue(review.ineligible.isEmpty())
        assertNull(SourceDeleteFlow.ineligibilityOf(photo(), emptySet()))
    }

    /**
     * UNVERIFIED 导入证据不影响删源资格；删除前不做字节比对，仍保留系统能力和并发保护限制。
     */
    @Test
    fun unverifiedImportIsEligibleNow() {
        assertNull(SourceDeleteFlow.ineligibilityOf(photo(evidence = SourceEvidence.UNVERIFIED), emptySet()))
        assertEquals(
            listOf("p1"),
            SourceDeleteFlow.reviewEligibility(listOf(photo(evidence = SourceEvidence.UNVERIFIED)), emptySet())
                .eligible.map { it.photoId },
        )
    }

    /**
     * 2026-11-03：删除原片不再有任何"核实类"标注——UNVERIFIED/VERIFIED 行在 Review 中
     * 完全同权，无知情告知字段或文案。
     */
    @Test
    fun unverifiedRowsCarryNoInformedConsentFlag() {
        val review = SourceDeleteFlow.reviewEligibility(
            listOf(
                photo(id = "p-unverified", evidence = SourceEvidence.UNVERIFIED),
                photo(id = "p-verified", evidence = SourceEvidence.MEDIASTORE_ORIGINAL_VERIFIED),
            ),
            emptySet(),
        )
        assertEquals(listOf("p-unverified", "p-verified"), review.eligible.map { it.photoId })
    }

    @Test
    fun nonMediaStoreSourceIsNotAddressableByTheSystem() {
        assertEquals(
            SourceDeleteIneligibleReason.SOURCE_NOT_MEDIASTORE,
            SourceDeleteFlow.ineligibilityOf(
                photo(sourceIdentity = "content://com.android.providers.downloads.documents/document/42"), emptySet()),
        )
        assertTrue(SourceIdentityRules.isMediaStoreImage("content://media/external/images/media/42"))
        assertTrue(!SourceIdentityRules.isMediaStoreImage("content://media/external/images/media/0"))
        assertTrue(!SourceIdentityRules.isMediaStoreImage("content://media/external/images/media/42?x=1"))
        assertTrue(!SourceIdentityRules.isMediaStoreImage("file:///sdcard/DCIM/IMG_0001.jpg"))
    }

    @Test
    fun protectedInFlightPhotoIsIneligible() {
        assertEquals(
            SourceDeleteIneligibleReason.PROTECTED_IN_FLIGHT,
            SourceDeleteFlow.ineligibilityOf(photo(id = "p"), protectedIds = setOf("p")),
        )
        assertEquals(
            SourceDeleteIneligibleReason.PROTECTED_IN_FLIGHT,
            SourceDeleteFlow.ineligibilityOf(photo(lease = LeaseKind.UPLOAD), emptySet()),
        )
    }

    @Test
    fun pendingSourceDeleteRequestIsIneligibleButDeniedAndUnavailableMayRetry() {
        assertEquals(
            SourceDeleteIneligibleReason.DELETE_IN_FLIGHT,
            SourceDeleteFlow.ineligibilityOf(photo(deleteState = SourceDeleteState.PENDING_REQUEST), emptySet()),
        )
        assertNull(SourceDeleteFlow.ineligibilityOf(photo(deleteState = SourceDeleteState.DENIED), emptySet()))
        assertNull(SourceDeleteFlow.ineligibilityOf(photo(deleteState = SourceDeleteState.UNAVAILABLE), emptySet()))
        assertEquals(
            SourceDeleteIneligibleReason.DELETE_IN_FLIGHT,
            SourceDeleteFlow.ineligibilityOf(photo(lease = LeaseKind.SOURCE_DELETE_UI), emptySet()),
        )
    }

    @Test
    fun movedArchivedDeletedAndIdentitylessAreIneligible() {
        assertEquals(
            SourceDeleteIneligibleReason.ALREADY_MOVED,
            SourceDeleteFlow.ineligibilityOf(photo(deleteState = SourceDeleteState.MOVED), emptySet()),
        )
        assertEquals(
            SourceDeleteIneligibleReason.ARCHIVED,
            SourceDeleteFlow.ineligibilityOf(photo(libraryState = LibraryState.ARCHIVED), emptySet()),
        )
        assertEquals(
            SourceDeleteIneligibleReason.LOGICALLY_DELETED,
            SourceDeleteFlow.ineligibilityOf(photo(deletedAt = Instant.EPOCH), emptySet()),
        )
        assertEquals(
            SourceDeleteIneligibleReason.NO_SOURCE_IDENTITY,
            SourceDeleteFlow.ineligibilityOf(photo(sourceIdentity = ""), emptySet()),
        )
    }

    @Test
    fun unavailableStateCopyUsesNeutralWording() {
        assertEquals("此照片当前不可删除原片", SourceDeleteIneligibleReason.ARCHIVED.userText())
        assertEquals("此照片已从整理页移除", SourceDeleteIneligibleReason.LOGICALLY_DELETED.userText())
    }

    @Test
    fun reviewSplitsRowsAndKeepsStableOrder() {
        val review = SourceDeleteFlow.reviewEligibility(
            listOf(
                photo(id = "bad", sourceIdentity = "content://com.example.picker/item/7"),
                photo(id = "ok"),
            ),
            emptySet(),
        )
        assertEquals(listOf("ok"), review.eligible.map { it.photoId })
        assertEquals(listOf("bad"), review.ineligible.map { it.photoId })
        assertEquals(SourceDeleteIneligibleReason.SOURCE_NOT_MEDIASTORE, review.ineligible.single().reason)
    }

    @Test
    fun warningCopyCountsItemsAndIrreversible() {
        // 直通语义：警示只说明数量与不可恢复，无核实类措辞；私有副本不随删除。
        val warning = SourceDeleteFlow.reviewWarning(3)
        assertTrue(warning.contains("3 张"))
        assertTrue(warning.contains("不可恢复"))
        assertTrue(warning.contains("私有副本"))
    }

}
