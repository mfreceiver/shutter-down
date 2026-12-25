// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.ServerConfigRules
import cn.vectory.shutterdown.platform.smb.SmbBrowseOutcome
import cn.vectory.shutterdown.platform.smb.SmbBrowser
import cn.vectory.shutterdown.platform.smb.SmbConnectionTest
import cn.vectory.shutterdown.platform.smb.SmbEndpoint
import cn.vectory.shutterdown.platform.smb.SmbServerEndpoint
import cn.vectory.shutterdown.platform.smb.SmbServerRevision
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetAddress

/**
 * 设置页三个网络入口（连接测试 / 路径测试 / 目录浏览）的**顺序与门禁核心**，2026-11-03 起
 * SettingsViewModel（AndroidViewModel，:app JVM 测试不可构造）把网络
 * 依赖通过构造参数注入本类，调用方级测试据此对"漂移后不触网"做确定性断言（DNS/连接测试/
 * 路径查询/目录列举调用计数）。生产默认实现即真实行为；三类顺序不变量：
 *
 * 1. 复用已保存密码时，**版本绑定取密必须先于任何网络动作**（含 DNS 解析）——漂移后在
 *    解密边界拒绝，用户看到"配置已变更请刷新"，而不是永远卡在"主机名无法解析"；
 * 2. 显式输入的密码是用户对草稿端点的明确授权，保持草稿语义、不做版本绑定（先行测试）；
 * 3. 浏览的所有取密后分支按 generation 发布（晚到请求作废），失败走统一的 Failure 收尾。
 */
internal class SettingsProbe(
    private val resolveHost: suspend (String) -> List<InetAddress> = { host ->
        withContext(Dispatchers.IO) {
            runCatching { InetAddress.getAllByName(host).toList() }.getOrDefault(emptyList())
        }
    },
    private val runServerLevel: suspend (SmbServerEndpoint, CharArray) -> SmbConnectionTest.ServerLevelResult =
        { endpoint, credential -> SmbConnectionTest().runServerLevel(endpoint, credential) },
    // 2026-11-05（路径测试单会话化）：存在性检查与写探针合并为一次远端调用（同一 pool 持有
    // /同一 DiskShare 会话内先 folderExists、目录存在才写探针）——此前两次各自 acquire 之间
    // refcount 归零导致连接关闭重建，正是 NAS "~100ms 内新会话建立被误报 LOGON_FAILURE" 的
    // 竞态触发点。语义保持：目录不存在 → Exists(exists=false) 不探写。
    private val directoryExistsWithWriteProbe: suspend (SmbEndpoint, CharArray) -> SmbBrowseOutcome =
        { endpoint, credential -> SmbBrowser().directoryExistsWithWriteProbe(endpoint, credential) },
    private val listDirectory: suspend (SmbEndpoint, CharArray) -> SmbBrowseOutcome =
        { endpoint, credential -> SmbBrowser().listDirectory(endpoint, credential) },
    private val fingerprint: (CharArray) -> String = ::credentialFingerprint,
) {

    /** 连接测试结果：[Passed] 携带测试真正使用的凭据指纹（保存时"测的就是存的"比对）。 */
    internal sealed interface ServerTestOutcome {
        data class Passed(val usedFingerprint: String) : ServerTestOutcome
        data class Failed(val message: String) : ServerTestOutcome
    }

    /**
     * L1 连接测试核心（表单校验已由调用方完成）。顺序：复用已保存密码时先做版本绑定取密
     * （漂移→[ServerTestOutcome.Failed]，绝不 DNS）→ DNS 解析与私网地址判定 → 连接测试。
     * [explicitPassword] 非空 = 用户显式授权按草稿测试，跳过取密直接测草稿端点。
     */
    suspend fun runServerTest(
        host: String,
        port: Int,
        username: String,
        domain: String?,
        existing: Server?,
        explicitPassword: CharArray?,
        fetchSavedPassword: suspend (serverId: String, configVersion: Long) -> CharArray?,
    ): ServerTestOutcome {
        var decrypted: CharArray? = null
        try {
            val credential: CharArray = if (explicitPassword != null) {
                explicitPassword
            } else {
                val existingServer = existing
                    ?: return ServerTestOutcome.Failed("该服务器没有已保存的密码，请填写密码后再测试。")
                when (val resolution = savedCredentialResolution {
                    fetchSavedPassword(existingServer.id, existingServer.configVersion)
                }) {
                    is SavedCredentialResolution.Password -> resolution.password.also { decrypted = it }
                    SavedCredentialResolution.Drifted ->
                        return ServerTestOutcome.Failed("服务器配置已变更（可能刚保存了新的连接配置），请重新发起测试。")
                    SavedCredentialResolution.Missing ->
                        return ServerTestOutcome.Failed("该服务器没有已保存的密码，请填写密码后再测试。")
                }
            }
            // 保存时只判字面 IP；主机名必须解析后再判，避免经 DNS 直连公网 445。
            val addresses = resolveHost(host)
            when (ServerConfigRules.checkResolvedAddresses(addresses)) {
                ServerConfigRules.HostCheck.Ok -> Unit
                ServerConfigRules.HostCheck.PublicAddressBlocked ->
                    return ServerTestOutcome.Failed(ServerConfigRules.publicAddressBlockedMessage())
                else -> return ServerTestOutcome.Failed("主机名无法解析为私网地址")
            }
            // 指纹在凭证使用前就算好：测试真正用过的密码是什么，之后保存时可比对。
            logCredentialUse("连接测试", if (explicitPassword != null) "草稿" else "已保存", fingerprint(credential).take(8))
            val usedFingerprint = fingerprint(credential)
            val revision = existing?.takeIf { explicitPassword == null }
                ?.let { SmbServerRevision(it.id, it.configVersion) }
            val result = runServerLevel(SmbServerEndpoint(host, port, username, domain, revision), credential)
            return if (result.authenticated) {
                ServerTestOutcome.Passed(usedFingerprint)
            } else {
                ServerTestOutcome.Failed(result.message ?: "连接测试未通过。")
            }
        } finally {
            decrypted?.fill('\u0000')   // 显式 override 由 ViewModel act() 的 finally 清零
        }
    }

    /** 路径测试结果：[Done] 携带 [SmbBrowser.directoryExistsWithWriteProbe] 的原样结果。 */
    internal sealed interface PathTestOutcome {
        data class Done(val outcome: SmbBrowseOutcome) : PathTestOutcome
        data class Failed(val message: String) : PathTestOutcome
    }

    /** 路径存在性测试核心：版本绑定取密先于任何远端查询（漂移→不查询，提示刷新）。 */
    suspend fun runPathTest(
        server: Server,
        share: String,
        relativePath: String,
        fetchSavedPassword: suspend (serverId: String, configVersion: Long) -> CharArray?,
    ): PathTestOutcome {
        var decrypted: CharArray? = null
        try {
            val credential = when (val resolution = savedCredentialResolution {
                fetchSavedPassword(server.id, server.configVersion)
            }) {
                is SavedCredentialResolution.Password -> resolution.password.also { decrypted = it }
                SavedCredentialResolution.Drifted -> return PathTestOutcome.Failed("服务器配置已变更，请刷新后重新测试。")
                SavedCredentialResolution.Missing ->
                    return PathTestOutcome.Failed("该服务器没有已保存的密码，请先保存凭证后再测试。")
            }
            logCredentialUse("路径测试", "已保存", fingerprint(credential).take(8))
            val endpoint = SmbEndpoint(
                server.host, server.port, server.username, server.domain, share, relativePath,
                SmbServerRevision(server.id, server.configVersion),
            )
            // 2026-11-05（单会话化）：单次调用完成"目录存在则写探针"
            //（同一 SMB 会话内），写权限问题在测试阶段暴露。
            val outcome = directoryExistsWithWriteProbe(endpoint, credential)
            return PathTestOutcome.Done(outcome)
        } finally {
            decrypted?.fill('\u0000')
        }
    }

    /**
     * 目录浏览核心：取密前后都过 generation——[isCurrent] 为 false 表示已有更新的
     * 浏览请求，本次结果作废，返回 null（调用方不发布）。漂移/缺密不再各自 copy 写错，而是
     * 统一返回 [SmbBrowseOutcome.Failure]，由调用方走 browseOutcomeState 的统一失败收尾
     * （清 entries、清 listedOk），与列举失败一致。
     */
    suspend fun runBrowse(
        server: Server,
        share: String,
        path: List<String>,
        fetchSavedPassword: suspend (serverId: String, configVersion: Long) -> CharArray?,
        isCurrent: () -> Boolean,
    ): SmbBrowseOutcome? {
        var decrypted: CharArray? = null
        try {
            val credential = when (val resolution = savedCredentialResolution {
                fetchSavedPassword(server.id, server.configVersion)
            }) {
                is SavedCredentialResolution.Password -> resolution.password.also { decrypted = it }
                SavedCredentialResolution.Drifted ->
                    return if (isCurrent()) SmbBrowseOutcome.Failure("服务器配置已变更，请刷新后重新浏览。") else null
                SavedCredentialResolution.Missing ->
                    return if (isCurrent()) SmbBrowseOutcome.Failure("该服务器没有已保存的密码，请先保存凭证后再浏览。") else null
            }
            logCredentialUse("目录浏览", "已保存", fingerprint(credential).take(8))
            val outcome = listDirectory(
                SmbEndpoint(
                    server.host, server.port, server.username, server.domain, share, path.joinToString("/"),
                    SmbServerRevision(server.id, server.configVersion),
                ),
                credential,
            )
            return if (isCurrent()) outcome else null
        } finally {
            decrypted?.fill('\u0000')
        }
    }
}

/**
 * 凭据指纹：算法已上移 core（[cn.vectory.shutterdown.core.CredentialFingerprints]，
 * 与上传/调试日志共用同一口径）；此别名保留给测试注入签名兼容。只用于相等性
 * 比对（"测的就是存的"），不落库、不展示。
 */
internal fun credentialFingerprint(password: CharArray): String =
    cn.vectory.shutterdown.core.CredentialFingerprints.full(password)

/**
 * 取密调试日志（2026-11-05）：每次 SMB 操作实际使用的密码以短指纹（SHA-256 前 8 hex，
 * 截断取舍见 CredentialFingerprints）记入 OpDebugLog，只记 操作名/来源/指纹，不记密码本身。
 */
private fun logCredentialUse(op: String, source: String, fingerprintShort: String) {
    cn.vectory.shutterdown.core.OpDebugLog.info(
        cn.vectory.shutterdown.core.OpDebugCategory.NETWORK,
        "$op 取密 来源=$source 指纹=$fingerprintShort",
    )
}
