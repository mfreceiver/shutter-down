// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import java.io.File
import java.io.InputStream
import java.time.Instant

/** Holder kinds surfaced for badges/disable rules (G7); maps 1:1 to photo_lease.holder strings. */
enum class LeaseKind { UPLOAD, SOURCE_DELETE_UI, EDIT, CLEANUP, RESTORE }

/** Persistent identity and display metadata never determine the UUID asset path. */
data class Photo(
    val id: String, val revision: Long, val original: Asset, val processed: Asset?,
    val originalName: String, val sourceIdentity: String,
    val captureTime: CaptureTime?, val needsUserTime: Boolean, val plannedUploadName: String?,
    val libraryState: LibraryState,
    val sourceEvidence: SourceEvidence, val sourceDeleteState: SourceDeleteState,
    val importedAt: Instant, val uploadedAt: Instant?,
    /** G11 logical delete mark; never a physical deletion. NULL on all legacy rows. */
    val deletedAt: Instant? = null,
    /** G7: current lease holder, if any; drives "上传中/删源确认中/处理中" badges and disabling. */
    val activeLease: LeaseKind? = null,
    /** User-confirmed orientation (1..8) for photos whose inspection could not prove one (original.orientation == 0).
     *  Confirmation is a user act on the ORIGINAL asset (its row is immutable), so it lives on the photo. */
    val orientationConfirmed: Int? = null,
) {
    /** processed 存在则用之，否则导入原片。注意：当前 app 不调用 saveProcessed，实际 effectiveAsset 都是导入原片（原字节，含 EXIF/GPS，可能 HEIC）。 */
    val effectiveAsset: Asset get() = processed ?: original
    /** Direction usable for upload rendering: a proven asset orientation, else the user confirmation; 0 = unknown/pending. */
    fun effectiveOrientation(): Int =
        processed?.orientation?.takeIf { it in 1..8 }
            ?: original.orientation.takeIf { it in 1..8 }
            ?: orientationConfirmed?.takeIf { it in 1..8 }
            ?: 0
    val orientationUnproven: Boolean get() = effectiveOrientation() == 0
}

data class Asset(val id: String, val file: File, val mime: String, val width: Int, val height: Int,
                 val orientation: Int, val fingerprint: Fingerprint) {
    /** 0 = inspection could not prove the direction (common for real album JPEGs with XMP/ICC/progressive). */
    val orientationProven: Boolean get() = orientation in 1..8
}
enum class SourceDeleteState { NOT_ELIGIBLE, PENDING_REQUEST, MOVED, DENIED, UNAVAILABLE }

/** The platform must inspect the PRIVATE copy; a provider's claimed metadata is not proof of original bytes. */
data class ImportedInspection(val mime: String, val width: Int, val height: Int, val orientation: Int,
                              val captureTags: RawCaptureTags) {
    init { require(width > 0 && height > 0); require(orientation in 0..8) }
}
fun interface PrivateAssetInspector { fun inspect(file: File): ImportedInspection }
data class ImportRequest(val sourceIdentity: String, val originalName: String, val declaredMime: String,
                         val openStream: () -> InputStream,
                         val evidence: SourceEvidence = SourceEvidence.UNVERIFIED,
                         val expectedSource: Fingerprint? = null, val mediaStoreDateTaken: Instant? = null)

data class Server(val id: String, val displayName: String, val host: String, val port: Int = 445,
                  val username: String, val domain: String? = null, val secretRef: String? = null,
                  val configVersion: Long = 1,
                  /** configVersion stamped by the last passing connection test; null = never passed. See [RetestRules]. */
                  val connTestedVersion: Long? = null,
                  /** Optional presentation prefix. An empty or null basePath with a share means the share root. */
                  val baseShare: String? = null,
                  val basePath: String? = null)

/**
 * 昵称（label）是服务器在列表/单选等一切选点处唯一展示的名字（2026-11-02）。
 * 昵称保存时必填；历史条目昵称为空时回退到主机，绝不回退成“未命名”，也不回退到凭证/路径。
 */
val Server.displayLabel: String get() = displayName.ifBlank { host }

data class Target(val id: String, val serverId: String, val shareName: String,
                  val relativePath: String, val label: String)
enum class M0Check { SOURCE_DELETE, ORIGINAL_BYTES, FULL_RES_RENDER, SMB_COMMIT, BIOMETRIC_LOCK, HDR_COLOR }
enum class ValidationState { NEEDS_VALIDATION, PASSED, UNSUPPORTED }
data class Diagnostic(val check: M0Check, val state: ValidationState, val detail: String)

sealed interface VaultResult<out T> {
    data class Success<T>(val value: T) : VaultResult<T>
    data class Unsupported(val reason: String) : VaultResult<Nothing>
    data class NeedsValidation(val reason: String) : VaultResult<Nothing>
    data class Rejected(val reason: String) : VaultResult<Nothing>
    /** Redacted diagnostic; never includes credentials, URI or a full host/path. */
    data class Failure(val code: String) : VaultResult<Nothing>
}

/** Reject traversal, absolute paths, Windows drive/UNC paths. Unicode segments are preserved verbatim. */
object TargetPaths {
    fun normalize(relativePath: String): String {
        require(!relativePath.startsWith('/') && !relativePath.startsWith('\\')) { "relative path required" }
        require(relativePath.none { it in ":\u0000\r\n" }) { "invalid path" }
        val parts = relativePath.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        require(parts.none { it == ".." }) { "path traversal" }
        return parts.joinToString("/")
    }
    fun checkShare(share: String) {
        require(share.isNotBlank() && share != "." && share != ".." && share.none { it in "/\\:\u0000\r\n" }) { "invalid share" }
    }

    fun commonBasePrefix(targets: List<Target>): Pair<String, String>? {
        if (targets.size < 2) return null
        val first = targets.first()
        val prefix = pathSegments(first.relativePath)
        var commonLength = prefix.size
        for (target in targets.drop(1)) {
            if (target.shareName != first.shareName) return null
            val segments = pathSegments(target.relativePath)
            val limit = minOf(commonLength, segments.size)
            commonLength = (0 until limit).firstOrNull { prefix[it] != segments[it] } ?: limit
        }
        return first.shareName to prefix.take(commonLength).joinToString("/")
    }

    fun stripBasePrefix(share: String, relativePath: String, baseShare: String?, basePath: String?): String? {
        if (baseShare == null || share != baseShare) return null
        val base = pathSegments(basePath.orEmpty())
        val path = pathSegments(relativePath)
        return if (path.take(base.size) == base) path.drop(base.size).joinToString("/") else null
    }

    fun joinBaseAndTail(baseShare: String, basePath: String, tail: String): Pair<String, String> {
        checkShare(baseShare)
        val path = listOf(normalize(basePath), normalize(tail)).filter { it.isNotEmpty() }.joinToString("/")
        return baseShare to path
    }

    fun displayTargetPath(share: String, relativePath: String, baseShare: String?, basePath: String?): String =
        stripBasePrefix(share, relativePath, baseShare, basePath)?.ifEmpty { "/" }
            ?: displaySharePath(share, relativePath)

    fun validateServerBasePath(baseShare: String?, basePath: String?): String? {
        if (baseShare.isNullOrBlank() && !basePath.isNullOrEmpty()) return "填写基础路径时必须指定共享名"
        if (baseShare == null) return null
        try {
            checkShare(baseShare)
        } catch (_: IllegalArgumentException) {
            return "基础路径的共享名无效"
        }
        try {
            normalize(basePath.orEmpty())
        } catch (_: IllegalArgumentException) {
            return "基础路径的目录无效"
        }
        return null
    }

    private fun pathSegments(path: String): List<String> =
        if (path.isEmpty()) emptyList() else path.split('/')

    /**
     * 目标编辑页的「绝对路径」（2026-11-02）：用户按 UNC（`\\nas\photos\shutter`）或
     * 服务器内绝对路径（`/photos/shutter`）填写，内部拆成 share + 相对路径；数据层仍存 share/path。
     */
    sealed interface AbsoluteParse {
        /** host 可以为空（用户只写了 `/share/sub`，此时主机取所选服务器）。 */
        data class Ok(val host: String?, val share: String, val relativePath: String) : AbsoluteParse
        data class Invalid(val message: String) : AbsoluteParse
    }

    const val ABSOLUTE_PATH_EXAMPLE = "\\\\nas\\photos\\shutter"

    fun parseAbsolute(input: String): AbsoluteParse {
        val raw = input.trim()
        if (raw.isEmpty()) return AbsoluteParse.Invalid("绝对路径不能为空")
        if ('\u0000' in raw) return AbsoluteParse.Invalid("绝对路径包含非法字符")
        // 表单输入框已 singleLine；校验层兜底拒绝换行（粘贴内容可能带换行）。
        if ('\n' in raw || '\r' in raw) return AbsoluteParse.Invalid("绝对路径不能包含换行")
        val unc = raw.startsWith("\\\\") || raw.startsWith("//")
        val rooted = unc || raw.startsWith('\\') || raw.startsWith('/')
        if (!rooted) {
            // `C:\photos` 这类盘符写法最容易误填，单独说明，避免和"相对路径"共用一个泛化提示。
            return AbsoluteParse.Invalid(
                if (raw.length > 1 && raw[1] == ':') "绝对路径不能是盘符路径，请用 \\\\服务器\\共享名\\文件夹 或 /共享名/文件夹"
                else "绝对路径格式应为「\\\\服务器\\共享名\\文件夹」或「/共享名/文件夹」",
            )
        }
        val body = when {
            raw.startsWith("\\\\") -> raw.removePrefix("\\\\")
            raw.startsWith("//") -> raw.removePrefix("//")
            else -> raw.substring(1)
        }
        val parts = body.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty()) return AbsoluteParse.Invalid("绝对路径不能为空")
        if (parts.any { it == ".." }) return AbsoluteParse.Invalid("路径不能包含 ..")
        if (parts.any { ':' in it }) return AbsoluteParse.Invalid("路径不能包含冒号")
        val shareIndex = if (unc) 1 else 0
        if (parts.size <= shareIndex) {
            return AbsoluteParse.Invalid("绝对路径至少需要包含共享名，例如 \\\\nas\\photos\\shutter 或 /photos/shutter")
        }
        val host = if (unc) parts[0] else null
        if (host != null && host.any { it in " \t" }) return AbsoluteParse.Invalid("服务器名无效")
        val share = parts[shareIndex]
        runCatching { checkShare(share) }.onFailure { return AbsoluteParse.Invalid("共享名无效") }
        val relativePath = parts.drop(shareIndex + 1).joinToString("/")
        return AbsoluteParse.Ok(host, share, relativePath)
    }

    /**
     * 设置/发送等列表行的紧凑路径文本：`share / relative`，两侧空段与多余空白全部收敛
     * （2026-11-03：relativePath 为空时不得渲染成 `"photos / "` 的尾随空格）。
     * 纯函数，JVM 可测。
     */
    fun displaySharePath(share: String, relativePath: String): String {
        val s = share.trim()
        val r = relativePath.trim('/', ' ', '\\').replace('\\', '/').trim('/', ' ')
        return if (r.isEmpty()) s else "$s / $r"
    }

    /**
     * 把数据层的 share + 相对路径拼回编辑页展示的绝对路径（老数据回填），分隔符与写法保持一致。
     * IPv6 字面主机（如 `fd00::1`）含冒号，而 [parseAbsolute] 把冒号当非法字符拒绝，拼成
     * `\\fd00::1\photos` 只会造出一条"打不开也原样存不回去"的回填——此时回退到服务器内
     * 绝对路径写法（`/share/...`，主机取所选服务器），保证 display/parse 往返一致。
     */
    fun displayAbsolute(host: String, share: String, relativePath: String): String {
        val path = relativePath.trim('/').replace('\\', '/')
        val uncHost = if (host.isBlank() || ':' in host) null else host
        return if (uncHost == null) {
            if (path.isEmpty()) "/$share" else "/$share/$path"
        } else {
            if (path.isEmpty()) "\\\\$uncHost\\$share" else "\\\\$uncHost\\$share\\${path.replace('/', '\\')}"
        }
    }
}

/**
 * 用户选中、但被逐张判定排除在本次系统请求之外的照片。[text] 直接面向结果页，说明为什么这张
 * 没有发起删除（2026-11-02：一张不可删的照片不能拖住整批，但用户必须知道原因）。
 * 这些照片从未被加锁、从未被改写状态，也从未进入系统删除对话框。
 */
data class SkippedSourceDelete(val photoId: String, val text: String)

/**
 * A request remains protected across process death; no expiry-based release is permitted.
 * [skipped] lists photos the user selected that were individually excluded from THIS request
 * (2026-11-02 user feedback: one ineligible photo must never block the others); they were never
 * leased, never mutated, and were never shown to the system dialog.
 */
data class SourceDeleteRequest(
    val token: String,
    val photoIds: List<String>,
    val createdAt: Instant,
    val skipped: List<SkippedSourceDelete> = emptyList(),
)
