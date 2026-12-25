// SPDX-License-Identifier: GPL-3.0-only
// 目录浏览（2026-11-02 用户指令：目标表单"浏览"入口）：在已认证的共享内逐级列举子目录。
// 失败映射遵守"逐层具体错误"要求：连接失败 / 认证失败 / 共享不存在 /
// 路径不存在 / 权限不足分别给出可读文案并附 NTSTATUS 名称，绝不笼统"失败"。
// 注意：smbj 0.14 无共享枚举 API（无 RAP/SAMR），共享名不可自动列举——由调用方从表单
// 已填绝对路径取 share，或让用户手输共享名（诚实提示，不猜不谎报）。
package cn.vectory.shutterdown.platform.smb

import cn.vectory.shutterdown.core.RemoteAuthFaultIOException
import cn.vectory.shutterdown.core.RemoteNetworkFaultIOException
import cn.vectory.shutterdown.core.RemoteShareOrPathFaultIOException
import cn.vectory.shutterdown.core.TargetDriftIOException
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileDispositionInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mserref.NtStatus
import com.hierynomus.smbj.common.SMBRuntimeException
import com.hierynomus.smbj.share.DiskShare
import kotlinx.coroutines.CancellationException
import java.io.IOException

/** 一条目录项；目录可进入，文件仅展示（浏览只选目录）。 */
data class SmbDirectoryEntry(val name: String, val isDirectory: Boolean)

sealed interface SmbBrowseOutcome {
    /** 列举成功；entries 按名字排序，目录在前。 */
    data class Entries(val entries: List<SmbDirectoryEntry>) : SmbBrowseOutcome

    /** 目录存在性检查结果（路径测试用）。 */
    data class Exists(val exists: Boolean) : SmbBrowseOutcome

    /** 失败：[message] 已是可直接展示的逐层具体文案（含 NTSTATUS 名称）。 */
    data class Failure(val message: String) : SmbBrowseOutcome
}

/**
 * 失败阶段：ACCESS_DENIED 在"认证阶段"（connect/authenticate）
 * 是凭据/账号问题；在"connectShare（TREE_CONNECT）或操作阶段"（share.list / folderExists）则是
 * 认证成功后共享/目录 ACL 拒绝——两者文案必须区分，不能都报"用户名或密码被 NAS 拒绝"。
 */
internal enum class SmbFailurePhase { AUTH, OPERATION }

/**
 * 建连/认证/connectShare 阶段失败的阶段标记：[SmbConnectionManager.withDiskShare] 包装抛出；
 * [phase] 记录失败发生在哪一层——AUTH（connect/authenticate，凭据/账号口径）或 OPERATION
 * （connectShare/TREE_CONNECT，认证成功后共享 ACL/加密策略拒绝，走共享/权限文案口径）。
 * cause 永远非空。
 */
internal class SmbConnectPhaseException(cause: Throwable, val phase: SmbFailurePhase) : RuntimeException(cause)
internal class SmbGuestSessionException : SecurityException("SMB guest/anonymous authentication rejected")
internal class SmbNonDiskShareException : IOException("SMB target is not a disk share")

/** 异常 → 逐层具体中文文案（与 SmbConnectionTest.layerMessage 同口径，附 NTSTATUS 细节）。 */
internal fun browseFailureMessage(e: Throwable, phase: SmbFailurePhase = SmbFailurePhase.AUTH): String = when (e) {
    // 建连/认证阶段：AUTH 口径；connectShare 阶段：OPERATION 口径（authenticate 成功后共享拒绝）。
    is SmbConnectPhaseException -> browseFailureMessage(requireNotNull(e.cause), e.phase)
    is CancellationException -> throw e
    is TargetDriftIOException -> "服务器配置已变更，请刷新后重试。"
    is SmbPublicAddressException -> e.message ?: "已拒绝：目标解析到公网地址"
    is SmbGuestSessionException -> "认证被拒绝：NAS 以访客身份（guest）登录，请检查用户名与密码（此入口使用已保存密码，请到「服务器」设置中保存正确密码）"
    is RemoteAuthFaultIOException -> authFailureText(ntStatusNameOf(e.message))
    is RemoteNetworkFaultIOException -> "无法连接：网络不可达或超时"
    is RemoteShareOrPathFaultIOException -> shareOrPathMessage(e)
    // 修复（2026-11-03）：裸 SMBApiException 按阶段解读——
    //  - 认证阶段：AUTH 集合（LOGON_FAILURE/LOGON_TYPE_NOT_GRANTED/PASSWORD_EXPIRED/ACCESS_DENIED）
    //    都是凭据/账号问题；
    //  - 操作阶段：仅 ACCESS_DENIED 之外的认证类 NTSTATUS 才是凭据问题；此处的 ACCESS_DENIED
    //    是"认证成功后无权访问该共享/目录"，归"权限不足"（shareOrPathMessage 的可达分支）。
    //    LOGON_FAILURE/PASSWORD_EXPIRED/LOGON_TYPE_NOT_GRANTED 不分阶段都算认证失败。
    is SMBApiException -> {
        val credentialWorthy = SmbFaults.isAuthStatus(e) &&
            (phase == SmbFailurePhase.AUTH || e.status != NtStatus.STATUS_ACCESS_DENIED)
        if (credentialWorthy) {
            // 2026-11-05：统一"阶段+状态码+建议动作"三要素结构（不泄露异常类名）。
            authFailureText(e.status.name)
        } else {
            shareOrPathMessage(e)
        }
    }
    is SmbNonDiskShareException -> "共享不可访问：目标不是磁盘共享"
    is SMBRuntimeException -> "无法连接：网络不可达或 SMB 会话中断"
    is IOException -> "连接或读取失败：${e.message ?: "网络或读取错误"}"
    else -> throw e
}

/** 认证失败文案（2026-11-05，三要素：阶段+状态码+建议动作）：STATUS 名缺省时省略括号内段。 */
internal fun authFailureText(statusName: String?): String =
    "认证失败（会话建立${statusName?.let { " · $it" } ?: ""}）：请检查用户名或密码是否与 NAS 一致；此入口使用已保存密码，请到「服务器」设置中保存正确密码"

/** 从 fault IOException 的受控 message（"SMB status 0xC000006D (STATUS_LOGON_FAILURE): …"）提取
 *  STATUS 短名；无 STATUS 段（如空 message 或非 SMB API 失败）返回 null。 */
internal fun ntStatusNameOf(message: String?): String? {
    if (message == null) return null
    return Regex("""STATUS_[A-Z_]+""").find(message)?.value
}

internal enum class SmbBrowseOperation { LIST_DIRECTORY, TEST_DIRECTORY }

private val browseLogStatuses = setOf(
    NtStatus.STATUS_LOGON_FAILURE,
    NtStatus.STATUS_LOGON_TYPE_NOT_GRANTED,
    NtStatus.STATUS_PASSWORD_EXPIRED,
    NtStatus.STATUS_ACCESS_DENIED,
    NtStatus.STATUS_BAD_NETWORK_NAME,
    NtStatus.STATUS_BAD_NETWORK_PATH,
    NtStatus.STATUS_OBJECT_PATH_NOT_FOUND,
    NtStatus.STATUS_OBJECT_NAME_NOT_FOUND,
    NtStatus.STATUS_NO_SUCH_FILE,
    NtStatus.STATUS_NOT_A_DIRECTORY,
    NtStatus.STATUS_DISK_FULL,
    NtStatus.STATUS_SHARING_VIOLATION,
    NtStatus.STATUS_OBJECT_NAME_COLLISION,
)

/** Logcat receives structured fields only. SMB exception text may contain credentials or paths. */
internal fun smbBrowseLogLine(operation: SmbBrowseOperation, error: Exception): String {
    val connect = error as? SmbConnectPhaseException
    val cause = connect?.cause ?: error
    val stage = when (connect?.phase) {
        SmbFailurePhase.AUTH -> "CONNECT_AUTH"
        SmbFailurePhase.OPERATION -> "OPEN_SHARE"
        null -> operation.name
    }
    val status = (cause as? SMBApiException)?.status?.takeIf { it in browseLogStatuses }
    return "stage=$stage type=${cause.javaClass.name}" + (status?.let { " status=${it.name}" } ?: "")
}

internal fun browseOutcome(
    operation: SmbBrowseOperation,
    logFailure: (String) -> Unit = { android.util.Log.w("SmbBrowser", it) },
    block: () -> SmbBrowseOutcome,
): SmbBrowseOutcome = try {
    block()
} catch (e: Exception) {
    val message = browseFailureMessage(e, SmbFailurePhase.OPERATION)
    logFailure(smbBrowseLogLine(operation, e))
    SmbBrowseOutcome.Failure(message)
}

private fun shareOrPathMessage(e: Throwable): String {
    val status = (e as? SMBApiException)?.status
    return when (status) {
        NtStatus.STATUS_BAD_NETWORK_NAME -> "共享不存在：服务器上没有名为该共享的目录（NTSTATUS STATUS_BAD_NETWORK_NAME）"
        NtStatus.STATUS_OBJECT_PATH_NOT_FOUND -> "路径不存在：上级目录不存在（NTSTATUS STATUS_OBJECT_PATH_NOT_FOUND）"
        NtStatus.STATUS_OBJECT_NAME_NOT_FOUND -> "路径不存在：该目录不存在（NTSTATUS STATUS_OBJECT_NAME_NOT_FOUND）"
        NtStatus.STATUS_ACCESS_DENIED -> "权限不足：账号无权访问该共享或目录（NTSTATUS STATUS_ACCESS_DENIED）"
        NtStatus.STATUS_NOT_A_DIRECTORY -> "路径类型错误：目标不是目录（NTSTATUS STATUS_NOT_A_DIRECTORY）"
        else -> "共享或目录不可访问" + (status?.let { "（NTSTATUS $it）" } ?: "")
    }
}

/**
 * SMB 目录浏览器：基于 [SmbConnectionManager] 复用已保存的服务器版本和共享，逐级浏览
 * 复用一条已认证会话。所有方法为同步阻塞调用，调用方负责在 IO 调度器上执行。
 * 不同 NAS 的真实行为未逐一验证，由装包后的真机自测承载。
 */
class SmbBrowser(private val manager: SmbConnectionManager = SmbConnectionManager.process) {
    constructor(timeoutSeconds: Long) : this(SmbConnectionManager(timeoutSeconds))

    /**
     * 列举 [endpoint.directory]（"" = 共享根，"/" 分隔）下的目录与文件。
     * shareName 来自 [SmbEndpoint.shareName]；共享枚举不可行（smbj 0.14 无 RAP/SAMR），
     * 共享名由调用方提供。
     */
    fun listDirectory(endpoint: SmbEndpoint, password: CharArray): SmbBrowseOutcome {
        val path = endpoint.directory.trim('/').replace('/', '\\')
        return browseOutcome(SmbBrowseOperation.LIST_DIRECTORY) {
            manager.withDiskShare(endpoint, password) { share ->
                val entries = share.list(path)
                    .filter { it.fileName != "." && it.fileName != ".." }
                    .map {
                        SmbDirectoryEntry(
                            name = it.fileName,
                            isDirectory = (it.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue()) != 0L,
                        )
                    }
                    .sortedWith(compareByDescending<SmbDirectoryEntry> { it.isDirectory }.thenBy { it.name.lowercase() })
                SmbBrowseOutcome.Entries(entries)
            }
        }
    }

    /** 检查目录存在后，在同一已认证会话中创建、写入并删除一个探针文件。 */
    fun directoryExistsWithWriteProbe(endpoint: SmbEndpoint, password: CharArray): SmbBrowseOutcome {
        val path = endpoint.directory.trim('/').replace('/', '\\')
        return browseOutcome(SmbBrowseOperation.TEST_DIRECTORY) {
            manager.withDiskShare(endpoint, password) { share ->
                if (!share.folderExists(path)) {
                    SmbBrowseOutcome.Exists(exists = false)
                } else {
                    runWriteProbe(share, path)
                    SmbBrowseOutcome.Exists(exists = true)
                }
            }
        }
    }

    /** FILE_CREATE 独占创建探针，FILE_DELETE_ON_CLOSE 在失败时也负责清理该文件。 */
    private fun runWriteProbe(share: DiskShare, dir: String) {
        val name = "sd-pathprobe-${System.currentTimeMillis()}.part"
        val path = if (dir.isEmpty()) name else "$dir\\$name"
        share.openFile(
            path,
            setOf(AccessMask.FILE_WRITE_DATA, AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES),
            setOf(FileAttributes.FILE_ATTRIBUTE_NORMAL),
            setOf(
                SMB2ShareAccess.FILE_SHARE_READ,
                SMB2ShareAccess.FILE_SHARE_WRITE,
                SMB2ShareAccess.FILE_SHARE_DELETE,
            ),
            SMB2CreateDisposition.FILE_CREATE,
            // 2026-11-05：CREATE 时即声明 FILE_DELETE_ON_CLOSE——写/flush
            // 失败或 NAS 不支持 FileDispositionInformation 时，句柄关闭也由服务器删除探针，
            // 不再残留用户目录（此前仅靠 SET_INFO，失败路径必留垃圾）。
            setOf(
                SMB2CreateOptions.FILE_NON_DIRECTORY_FILE,
                SMB2CreateOptions.FILE_DELETE_ON_CLOSE,
            ),
        ).use { file ->
            try {
                file.write(PROBE_BYTES, 0L, 0, PROBE_BYTES.size)
                file.flush()
                file.setFileInformation(FileDispositionInformation(true))
            } finally {
                // Retry the delete marker before closing; CREATE also requested delete-on-close.
                try {
                    file.setFileInformation(FileDispositionInformation(true))
                } catch (_: SMBRuntimeException) {
                    // A server-side failure here leaves delete-on-close in effect.
                }
            }
        }
    }

    private companion object {
        /** 探针内容：固定小字节串（非图像、无个人数据）。 */
        private val PROBE_BYTES = "shutterdown path write probe".toByteArray(Charsets.US_ASCII)
    }
}
