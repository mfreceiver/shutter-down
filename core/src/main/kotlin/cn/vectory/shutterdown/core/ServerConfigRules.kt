// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import java.net.InetAddress

/**
 * S14 服务器/目标表单与连接测试的纯校验规则。
 *
 * 安全基线：SMB 只在受信局域网/VPN 内使用，禁止直连
 * 公网 445。保存时对字面 IP 直接判定；主机名在连接测试解析后再判定（[checkResolvedAddresses]，
 * 任一解析结果为公网即拒绝）。本轮真实 SMB 路径保持关闭，规则先行落地。
 */
object ServerConfigRules {

    const val DEFAULT_SMB_PORT = 445

    sealed interface HostCheck {
        data object Ok : HostCheck
        data object Blank : HostCheck
        /** 非字面 IP 也放行（主机名在解析时再判）；字面 IP 语法非法则拒绝。 */
        data object Malformed : HostCheck
        data object PublicAddressBlocked : HostCheck
    }

    private val ipv4Regex = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")
    private val ipv6LiteralRegex = Regex("""^[0-9A-Fa-f:.]+$""")

    /** 只解析字面地址，绝不触发 DNS。返回 null 表示不是字面 IP（可能是主机名）。 */
    fun parseLiteralAddress(host: String): InetAddress? {
        val raw = host.trim().removePrefix("[").removeSuffix("]")
        ipv4Regex.matchEntire(raw)?.let { m ->
            val parts = m.groupValues.drop(1).map { it.toInt() }
            if (parts.any { it > 255 }) return null
            val bytes = parts.map { it.toByte() }.toByteArray()
            return InetAddress.getByAddress(bytes)
        }
        if (raw.contains(':') && ipv6LiteralRegex.matches(raw)) {
            return try {
                InetAddress.getByName(raw)   // literal-only charset: no DNS lookup can occur
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: java.net.UnknownHostException) {
                null
            }
        }
        return null
    }

    /** 私网/链路本地：loopback、link-local、site-local（RFC1918）、ULA fc00::/7、CGNAT 100.64.0.0/10。 */
    fun isPrivateNetworkAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress ||
            address.isLinkLocalAddress || address.isSiteLocalAddress
        ) return true
        val b = address.address
        if (b.size == 4) {
            val cgNat = b[0] == 100.toByte() && b[1] >= 64.toByte() && b[1] <= 127.toByte()
            return cgNat
        }
        if (b.size == 16) {
            val ula = b[0] == 0xfc.toByte() || b[0] == 0xfd.toByte()
            return ula
        }
        return false
    }

    /** 保存时校验：公网字面 IP 拒绝；主机名放行（解析时再判）；形如 IP 但残缺/越界的输入按 Malformed。 */
    fun checkServerHost(host: String): HostCheck = when {
        host.isBlank() -> HostCheck.Blank
        else -> when (val literal = parseLiteralAddress(host)) {
            null ->
                when {
                    // "999.1.1.1" / "1.2.3": looks like a dotted quad attempt, never a hostname
                    host.matches(Regex("""^[\d.]+$""")) -> HostCheck.Malformed
                    isValidHostname(host) -> HostCheck.Ok
                    else -> HostCheck.Malformed
                }
            else ->
                if (isPrivateNetworkAddress(literal)) HostCheck.Ok else HostCheck.PublicAddressBlocked
        }
    }

    private fun isValidHostname(host: String): Boolean =
        host.length <= 253 &&
            host.matches(Regex("""^[A-Za-z0-9]([A-Za-z0-9._-]*[A-Za-z0-9])?$""")) &&
            !host.contains("..")

    /** 连接测试时校验解析结果：任一地址为公网即拒绝。空列表视为失败。 */
    fun checkResolvedAddresses(addresses: List<InetAddress>): HostCheck = when {
        addresses.isEmpty() -> HostCheck.Malformed
        addresses.all { isPrivateNetworkAddress(it) } -> HostCheck.Ok
        else -> HostCheck.PublicAddressBlocked
    }

    fun publicAddressBlockedMessage(): String = "禁止直连公网 445；请通过可信局域网或 VPN 访问 NAS"

    /**
     * 地址栏 = 「主机」或「主机:端口」（2026-11-02：端口不再单独一栏）。
     * 省略端口时用 [DEFAULT_SMB_PORT]。IPv6 字面量必须加方括号才能带端口（`[fd00::1]:445`），
     * 裸 IPv6（含 ≥2 个冒号）整体按主机解析、端口取默认值。
     */
    sealed interface AddressParse {
        data class Ok(val host: String, val port: Int) : AddressParse
        data class Invalid(val message: String) : AddressParse
    }

    const val ADDRESS_FORMAT_MESSAGE = "服务器地址格式应为「主机」或「主机:端口」"

    fun parseAddress(address: String): AddressParse {
        val raw = address.trim()
        if (raw.isEmpty()) return AddressParse.Invalid("服务器地址不能为空")
        if (raw.startsWith("[")) {
            val close = raw.indexOf(']')
            if (close <= 1) return AddressParse.Invalid(ADDRESS_FORMAT_MESSAGE)
            val host = raw.substring(1, close).trim()
            val rest = raw.substring(close + 1)
            return when {
                rest.isEmpty() -> AddressParse.Ok(host, DEFAULT_SMB_PORT)
                rest.startsWith(":") -> portOf(host, rest.drop(1))
                else -> AddressParse.Invalid(ADDRESS_FORMAT_MESSAGE)
            }
        }
        val colonCount = raw.count { it == ':' }
        if (colonCount == 1) {
            val host = raw.substringBefore(':').trim()
            if (host.isEmpty()) return AddressParse.Invalid(ADDRESS_FORMAT_MESSAGE)
            return portOf(host, raw.substringAfter(':'))
        }
        // No colon: bare host. Two or more colons: bare IPv6 literal (its port needs brackets).
        return AddressParse.Ok(raw, DEFAULT_SMB_PORT)
    }

    private fun portOf(host: String, portText: String): AddressParse {
        val port = portText.trim().toIntOrNull() ?: return AddressParse.Invalid("端口须为 1–65535")
        if (port !in 1..65535) return AddressParse.Invalid("端口须为 1–65535")
        return AddressParse.Ok(host, port)
    }

    /** Display form for lists: always `host:port`, IPv6 in brackets (`[fd00::1]:445`). */
    fun displayAddress(host: String, port: Int): String {
        val bare = host.trim().removePrefix("[").removeSuffix("]")
        return if (bare.contains(':')) "[$bare]:$port" else "$bare:$port"
    }

    /** Edit-field prefill: omit the default port so the value round-trips through [parseAddress]. */
    fun editableAddress(host: String, port: Int): String {
        val bare = host.trim().removePrefix("[").removeSuffix("]")
        return if (port == DEFAULT_SMB_PORT) bare else displayAddress(bare, port)
    }

    /** 昵称/用户名等单行字段的换行兜底（输入框已 singleLine，粘贴仍可能带换行）。 */
    private fun hasLineBreak(s: String): Boolean = '\n' in s || '\r' in s

    /** ServerEdit 表单校验（地址栏合并端口，昵称必填）；返回 null 表示通过。 */
    fun validateServerForm(
        displayName: String,
        address: String,
        username: String,
        baseShare: String? = null,
        basePath: String? = null,
    ): String? = when {
        displayName.isBlank() -> "昵称不能为空"
        hasLineBreak(displayName) -> "昵称不能包含换行"
        username.isBlank() -> "用户名不能为空"
        hasLineBreak(username) -> "用户名不能包含换行"
        else -> when (val parsed = parseAddress(address)) {
            is AddressParse.Invalid -> parsed.message
            is AddressParse.Ok -> when (checkServerHost(parsed.host)) {
                HostCheck.PublicAddressBlocked -> publicAddressBlockedMessage()
                HostCheck.Malformed -> "主机不是合法的 IP 或主机名"
                HostCheck.Blank -> "服务器地址不能为空"
                HostCheck.Ok -> TargetPaths.validateServerBasePath(baseShare, basePath)
            }
        }
    }

    /**
     * 对已合法化的目标再取归一化相对路径（供保存使用）。
     * 2026-11-02 后目标表单改用绝对路径，保留此函数兼容既有调用/测试。
     */
    fun normalizedRelativePath(relativePath: String): String? =
        runCatching { TargetPaths.normalize(relativePath) }.getOrNull()

    /**
     * TargetEdit 表单校验（2026-11-02：两栏 = 目标昵称 + 绝对路径）。
     * 绝对路径按 UNC（`\\host\share\dir`）或 `/share/dir` 解析，失败时返回具体原因。
     */
    fun validateTargetAbsoluteForm(serverId: String?, absolutePath: String, label: String): String? = when {
        serverId.isNullOrBlank() -> "必须选择一个服务器"
        label.isBlank() -> "目标昵称不能为空"
        hasLineBreak(label) -> "目标昵称不能包含换行"
        else -> when (val parsed = TargetPaths.parseAbsolute(absolutePath)) {
            is TargetPaths.AbsoluteParse.Invalid -> parsed.message
            is TargetPaths.AbsoluteParse.Ok -> null
        }
    }

    /** 连接测试三层；首层失败后，后续层标 Skipped（不再执行）。 */
    enum class ConnLayer { NETWORK_AUTH, SHARE, PATH_RW }

    sealed interface ConnLayerStatus {
        data object Pending : ConnLayerStatus
        data object Ok : ConnLayerStatus
        data class Failed(val message: String) : ConnLayerStatus
        data object Skipped : ConnLayerStatus
    }

    fun sequenceConnLayers(
        results: Map<ConnLayer, ConnLayerStatus>,
    ): Map<ConnLayer, ConnLayerStatus> {
        val ordered = linkedMapOf<ConnLayer, ConnLayerStatus>()
        var failed = false
        for (layer in ConnLayer.entries) {
            val status = results[layer] ?: ConnLayerStatus.Pending
            ordered[layer] =
                if (failed) ConnLayerStatus.Skipped else status
            if (status is ConnLayerStatus.Failed) failed = true
        }
        return ordered
    }
}
