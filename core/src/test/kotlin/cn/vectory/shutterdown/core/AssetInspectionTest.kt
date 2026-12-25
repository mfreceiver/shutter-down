// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class AssetInspectionTest {
    @Test fun everyReasonMapsToItsExactPublicCategoryAndFixedCode() {
        val expected: Map<AssetInspectionReason, VaultResult<Nothing>> = linkedMapOf(
            AssetInspectionReason.IMAGE_FORMAT_UNSUPPORTED to VaultResult.Unsupported("IMAGE_FORMAT_UNSUPPORTED"),
            AssetInspectionReason.IMAGE_INSPECTION_RESOURCE_LIMIT to VaultResult.Unsupported("IMAGE_INSPECTION_RESOURCE_LIMIT"),
            AssetInspectionReason.IMAGE_ORIENTATION_UNPROVEN to VaultResult.NeedsValidation("IMAGE_ORIENTATION_UNPROVEN"),
            AssetInspectionReason.IMAGE_METADATA_UNPROVEN to VaultResult.NeedsValidation("IMAGE_METADATA_UNPROVEN"),
            AssetInspectionReason.IMAGE_DECODE_UNPROVEN to VaultResult.NeedsValidation("IMAGE_DECODE_UNPROVEN"),
            AssetInspectionReason.IMAGE_DATA_INVALID to VaultResult.Rejected("IMAGE_DATA_INVALID"),
        )
        assertEquals(AssetInspectionReason.entries.toSet(), expected.keys)
        expected.forEach { (reason, result) ->
            val error = AssetInspectionException(reason)
            assertEquals(reason.name, error.message)
            assertEquals(result, error.asVaultResult())
        }
    }

    @Test fun classificationIsNotAnIoOrArgumentWrapperAndDoesNotLeakAttachedDiagnostics() {
        assertEquals(Exception::class.java, AssetInspectionException::class.java.superclass)
        val error = AssetInspectionException(AssetInspectionReason.IMAGE_ORIENTATION_UNPROVEN)
        // Throwable permits attaching causes after construction; mapping still ignores every diagnostic string.
        error.initCause(IOException("synthetic private diagnostic must not become a reason"))
        error.addSuppressed(IllegalStateException("synthetic cleanup diagnostic must not become a reason"))
        assertEquals("IMAGE_ORIENTATION_UNPROVEN", error.message)
        assertEquals(VaultResult.NeedsValidation("IMAGE_ORIENTATION_UNPROVEN"), error.asVaultResult())
    }
}
