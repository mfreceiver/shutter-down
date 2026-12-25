// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.smb

import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * 公网 445 拦截（platform 层守卫）：拒绝连接到任何公网地址。所有由主机名解析出的地址
 * （InetAddress.getAllByName，含全部 A/AAAA 记录）必须为回环 / 链路本地 / 私网 / CGNAT：
 * IPv4 10/8、172.16/12、192.168/16、100.64/10、127/8、169.254/16；
 * IPv6 ::1、fc00::/7、fe80::/10。任何一条公网记录即整体拒绝（多 A 记录含公网即拒），
 * 防止 DNS 轮询把流量漏到公网地址。app 层 SettingsViewModel 的连接测试另有同语义前置
 * 检查（双保险），此处是实际 connect 前的强制守卫。
 */
class SmbPublicAddressException internal constructor(message: String) : IOException(message)

object SmbPrivateAddressPolicy {

    /**
     * 解析 [host] 并校验全部结果均为内网地址；返回首个通过校验的地址（调用方应固定使用
     * 该已校验地址建连，避免二次 hostname 解析产生 DNS 漂移）。
     *
     * @throws UnknownHostException DNS 解析失败或无结果
     * @throws SmbPublicAddressException 任一解析结果为公网地址
     */
    fun resolveAndValidate(host: String): InetAddress {
        require(host.isNotBlank()) { "invalid SMB host" }
        val addresses = InetAddress.getAllByName(host)   // DNS 失败 ⇒ UnknownHostException
        return checkAllPrivate(host, addresses.toList())
    }

    /** 多记录校验：任何公网地址即拒绝（internal 供单测直接构造地址列表）。 */
    internal fun checkAllPrivate(host: String, addresses: List<InetAddress>): InetAddress {
        require(addresses.isNotEmpty()) { "no addresses resolved" }
        val public = addresses.filterNot(::isPrivateNetwork)
        if (public.isNotEmpty()) {
            throw SmbPublicAddressException(
                "已拒绝连接：主机 $host 解析到公网地址 ${public.joinToString { it.hostAddress ?: "?" }}" +
                    "；SMB 仅允许访问回环/链路本地/私网/CGNAT 内网地址",
            )
        }
        return addresses.first()
    }

    /** 回环 / 链路本地 / 私网 / CGNAT 判定（IPv4: 10/8、172.16/12、192.168/16、100.64/10、127/8、169.254/16；IPv6: ::1、fc00::/7、fe80::/10）。 */
    fun isPrivateNetwork(address: InetAddress): Boolean {
        val b = address.address
        return when (b.size) {
            4 -> isPrivateIPv4(b)
            16 -> isPrivateIPv6(b)
            else -> false
        }
    }

    private fun isPrivateIPv4(b: ByteArray): Boolean {
        val o0 = b[0].toInt() and 0xff
        val o1 = b[1].toInt() and 0xff
        return when {
            o0 == 10 -> true                       // 10/8 私网
            o0 == 172 && o1 in 16..31 -> true      // 172.16/12 私网
            o0 == 192 && o1 == 168 -> true         // 192.168/16 私网
            o0 == 100 && o1 in 64..127 -> true     // 100.64/10 CGNAT
            o0 == 127 -> true                      // 127/8 回环
            o0 == 169 && o1 == 254 -> true         // 169.254/16 链路本地
            else -> false
        }
    }

    private fun isPrivateIPv6(b: ByteArray): Boolean {
        val h0 = b[0].toInt() and 0xff
        val h1 = b[1].toInt() and 0xff
        return when {
            h0 == 0xfe && h1 and 0xc0 == 0x80 -> true          // fe80::/10 链路本地
            h0 and 0xfe == 0xfc -> true                        // fc00::/7 ULA
            b.slice(0..14).all { it == 0.toByte() } && b[15] == 1.toByte() -> true  // ::1 回环
            else -> false
        }
    }
}
