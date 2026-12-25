// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

/** Stable, redacted reason codes. They describe a refusal, never evidence of original bytes or safe deletion. */
enum class AssetInspectionReason {
    IMAGE_FORMAT_UNSUPPORTED,
    IMAGE_INSPECTION_RESOURCE_LIMIT,
    IMAGE_ORIENTATION_UNPROVEN,
    IMAGE_METADATA_UNPROVEN,
    IMAGE_DECODE_UNPROVEN,
    IMAGE_DATA_INVALID,
}

/**
 * A trusted inspector's explicit policy refusal, not a general IO/codec exception classifier.
 * No free-form message or cause is accepted: neither may supply a user-visible reason.
 * Keep this separate from IOException so file adapters cannot wrap away the classification.
 */
class AssetInspectionException(val reason: AssetInspectionReason) : Exception(reason.name) {
    fun asVaultResult(): VaultResult<Nothing> = when (reason) {
        AssetInspectionReason.IMAGE_FORMAT_UNSUPPORTED,
        AssetInspectionReason.IMAGE_INSPECTION_RESOURCE_LIMIT -> VaultResult.Unsupported(reason.name)
        AssetInspectionReason.IMAGE_ORIENTATION_UNPROVEN,
        AssetInspectionReason.IMAGE_METADATA_UNPROVEN,
        AssetInspectionReason.IMAGE_DECODE_UNPROVEN -> VaultResult.NeedsValidation(reason.name)
        AssetInspectionReason.IMAGE_DATA_INVALID -> VaultResult.Rejected(reason.name)
    }
}
