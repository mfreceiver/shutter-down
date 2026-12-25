// SPDX-License-Identifier: GPL-3.0-only
// Real-SMB upload adapter for the queue engine (2026-11: real path enabled; per-NAS PoC-4 verification
// relies on manual real-device trials). Each port operation re-enters the
// refcounted [SmbConnectionManager] share and re-decrypts the password for that single call.
// The adapter clears the decrypted array, and the manager clears its own authentication copy.
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.Fingerprint
import cn.vectory.shutterdown.core.RemoteCapability
import cn.vectory.shutterdown.core.RemoteIdentity
import cn.vectory.shutterdown.core.RemotePreviewState
import cn.vectory.shutterdown.core.RemotePreviewSupport
import cn.vectory.shutterdown.core.RenameResult
import cn.vectory.shutterdown.core.ReplaceResult
import cn.vectory.shutterdown.core.StagedJpeg
import cn.vectory.shutterdown.core.StatelessRemoteTarget
import cn.vectory.shutterdown.platform.smb.SmbConnectionManager
import cn.vectory.shutterdown.platform.smb.SmbEndpoint
import cn.vectory.shutterdown.platform.smb.SmbRemoteTarget

/**
 * Per-job real SMB remote. All five adapter-offered capabilities (EXCLUSIVE_CREATE,
 * NO_REPLACE_RENAME, READ_BACK, STABLE_FILE_ID, GUARDED_REPLACE) are advertised per the 2026-11
 * "全部全功能启用" decision: conflict Replace is open on real SMB too, committed by the adapter's
 * atomic replace-rename protocol (part identity + staged-fingerprint guards, decision-window target
 * guard, post-commit identity+content proof — see SmbRemoteTarget.replaceIfStill), plus the committer's
 * decision-window fingerprint re-check. The fileId semantics
 * (volumeSerial+IndexNumber surviving close/reopen/rename) are a design premise of the recovery
 * paths; per-NAS confirmation is carried by the user's own trial — see SmbRemoteTarget's KDoc.
 */
internal class RealSmbRemoteTarget(
    private val manager: SmbConnectionManager,
    private val endpoint: SmbEndpoint,
    /** Decrypts the stored credential ONCE per network operation; result is zeroed after use. */
    private val password: () -> CharArray,
    private val stagedBytes: (StagedJpeg) -> ByteArray,
) : StatelessRemoteTarget, RemotePreviewSupport {

    override val capabilities: Set<RemoteCapability> = SmbRemoteTarget.SUPPORTED_CAPABILITIES

    private fun <T> withTarget(op: String, block: (SmbRemoteTarget) -> T): T {
        val pw = password()
        // 2026-11-05 调试日志需求：每个 SMB 操作真正用密处记短指纹（前 8 hex，截断取舍见
        // CredentialFingerprints）——与取密（UploadQueueHost）/测试（SettingsProbe）日志同算法可对照。
        cn.vectory.shutterdown.core.OpDebugLog.info(
            cn.vectory.shutterdown.core.OpDebugCategory.NETWORK,
            "SMB 操作用密 op=$op 指纹=${cn.vectory.shutterdown.core.CredentialFingerprints.short(pw)}",
        )
        try {
            return manager.withShare(endpoint, pw) { session ->
                block(SmbRemoteTarget(session, stagedBytes, SmbRemoteTarget.SUPPORTED_CAPABILITIES))
            }
        } finally {
            pw.fill(0.toChar())
        }
    }

    override fun createExclusiveAndWrite(partName: String, staged: StagedJpeg): RemoteIdentity =
        createExclusiveAndWrite(partName, staged) {}

    override fun createExclusiveAndWrite(
        partName: String,
        staged: StagedJpeg,
        onProgress: (Double) -> Unit,
    ): RemoteIdentity =
        withTarget("createExclusiveAndWrite") { it.createExclusiveAndWrite(partName, staged, onProgress) }

    override fun readBack(name: String): Fingerprint? = withTarget("readBack") { it.readBack(name) }

    override fun readBack(name: String, checkpoint: () -> Unit): Fingerprint? =
        withTarget("readBack") { it.readBack(name, checkpoint) }

    override fun proveIdentityAndFingerprint(name: String, fileId: String, fingerprint: Fingerprint): Boolean =
        withTarget("proveIdentityAndFingerprint") { it.proveIdentityAndFingerprint(name, fileId, fingerprint) }

    override fun identity(name: String): RemoteIdentity? = withTarget("identity") { it.identity(name) }

    override fun renameNoReplace(from: String, to: String, expectedPartFileId: String, fingerprint: Fingerprint): RenameResult =
        withTarget("renameNoReplace") { it.renameNoReplace(from, to, expectedPartFileId, fingerprint) }

    override fun replaceIfStill(part: String, expectedPartFileId: String, target: String, expected: RemoteIdentity,
        stagedFingerprint: Fingerprint): ReplaceResult =
        withTarget("replaceIfStill") { it.replaceIfStill(part, expectedPartFileId, target, expected, stagedFingerprint) }

    override fun deleteOwnPart(partName: String, expectedFileId: String) =
        withTarget("deleteOwnPart") { it.deleteOwnPart(partName, expectedFileId) }

    /** The share remains borrowed until preview finishes or the caller cancels. */
    override suspend fun readPreview(name: String, identity: RemoteIdentity, maxBytes: Long): RemotePreviewState {
        val pw = password()
        cn.vectory.shutterdown.core.OpDebugLog.info(
            cn.vectory.shutterdown.core.OpDebugCategory.NETWORK,
            "SMB 操作用密 op=readPreview 指纹=${cn.vectory.shutterdown.core.CredentialFingerprints.short(pw)}",
        )
        try {
            // manager.preview: session-broken faults doom the pooled session but surface as
            // NotAvailable — the conflict page collector must never die on a lost NAS link.
            return manager.preview(endpoint, pw) { session ->
                val target = SmbRemoteTarget(session, stagedBytes, SmbRemoteTarget.SUPPORTED_CAPABILITIES)
                target.readPreview(name, identity, maxBytes)
            }
        } finally {
            pw.fill(0.toChar())
        }
    }
}

/** Server row deleted while a job still references its snapshot: empty capabilities make the
 *  committer's preflight fail the item cleanly instead of touching any remote. */
internal class MissingServerRemoteTarget : StatelessRemoteTarget {
    override val capabilities: Set<RemoteCapability> = emptySet()
    override fun createExclusiveAndWrite(partName: String, staged: StagedJpeg): RemoteIdentity =
        throw java.io.IOException("server configuration missing")
    override fun readBack(name: String): Fingerprint? = throw java.io.IOException("server configuration missing")
    override fun proveIdentityAndFingerprint(name: String, fileId: String, fingerprint: Fingerprint): Boolean = false
    override fun identity(name: String): RemoteIdentity? = throw java.io.IOException("server configuration missing")
    override fun renameNoReplace(from: String, to: String, expectedPartFileId: String, fingerprint: Fingerprint): RenameResult = throw java.io.IOException("server configuration missing")
    override fun replaceIfStill(part: String, expectedPartFileId: String, target: String, expected: RemoteIdentity,
        stagedFingerprint: Fingerprint): ReplaceResult = ReplaceResult.UNSUPPORTED
    override fun deleteOwnPart(partName: String, expectedFileId: String) = Unit
}
