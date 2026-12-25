// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import cn.vectory.shutterdown.core.ServerConfigRules.ConnLayer
import cn.vectory.shutterdown.core.ServerConfigRules.ConnLayerStatus
import cn.vectory.shutterdown.core.ServerConfigRules.HostCheck
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class ServerConfigRulesTest {

    private fun checkHost(host: String) = ServerConfigRules.checkServerHost(host)

    @Test fun `private IPv4 literals are allowed`() {
        listOf("192.168.1.10", "10.0.0.1", "172.16.0.1", "172.31.255.255", "100.64.0.1",
            "100.127.255.255", "127.0.0.1").forEach {
            assertEquals(it, HostCheck.Ok, checkHost(it))
        }
    }

    @Test fun `public IPv4 literals are blocked with the explicit message`() {
        listOf("8.8.8.8", "1.2.3.4", "100.128.0.1", "172.32.0.1", "0.0.0.1").forEach {
            assertEquals(it, HostCheck.PublicAddressBlocked, checkHost(it))
        }
        assertTrue(ServerConfigRules.publicAddressBlockedMessage().contains("禁止直连公网 445"))
    }

    @Test fun `IPv6 literal privacy classes`() {
        assertEquals(HostCheck.Ok, checkHost("::1"))
        assertEquals(HostCheck.Ok, checkHost("fe80::1"))
        assertEquals(HostCheck.Ok, checkHost("fd00::1"))
        assertEquals(HostCheck.Ok, checkHost("fc00::5"))
        assertEquals(HostCheck.PublicAddressBlocked, checkHost("2001:db8::1"))
    }

    @Test fun `hostnames pass save-time check, malformed literals are rejected`() {
        assertEquals(HostCheck.Ok, checkHost("nas.local"))
        assertEquals(HostCheck.Ok, checkHost("my-nas_1.example.lan"))
        assertEquals(HostCheck.Blank, checkHost("  "))
        assertEquals(HostCheck.Malformed, checkHost("999.1.1.1"))
        assertEquals(HostCheck.Malformed, checkHost("1.2.3"))
    }

    @Test fun `resolved addresses reject when any result is public`() {
        val priv = InetAddress.getByName("192.168.1.2")
        val pub = InetAddress.getByName("8.8.4.4")
        assertEquals(HostCheck.Ok, ServerConfigRules.checkResolvedAddresses(listOf(priv)))
        assertEquals(HostCheck.PublicAddressBlocked, ServerConfigRules.checkResolvedAddresses(listOf(priv, pub)))
        assertEquals(HostCheck.Malformed, ServerConfigRules.checkResolvedAddresses(emptyList()))
    }

    @Test fun `server form validation covers nickname address and host policy`() {
        assertNull(ServerConfigRules.validateServerForm("NAS", "192.168.1.9", "alice"))
        assertNull(ServerConfigRules.validateServerForm("NAS", "nas.local:1445", "alice"))
        assertEquals("昵称不能为空", ServerConfigRules.validateServerForm("", "nas.local", "alice"))
        assertEquals("用户名不能为空", ServerConfigRules.validateServerForm("NAS", "nas.local", " "))
        assertEquals("端口须为 1–65535", ServerConfigRules.validateServerForm("NAS", "nas.local:0", "alice"))
        assertEquals("端口须为 1–65535", ServerConfigRules.validateServerForm("NAS", "nas.local:abc", "alice"))
        assertEquals("服务器地址不能为空", ServerConfigRules.validateServerForm("NAS", "  ", "alice"))
        assertEquals(ServerConfigRules.ADDRESS_FORMAT_MESSAGE, ServerConfigRules.validateServerForm("NAS", "[fd00::1", "alice"))
        assertEquals(
            ServerConfigRules.publicAddressBlockedMessage(),
            ServerConfigRules.validateServerForm("NAS", "8.8.8.8:445", "alice"),
        )
    }

    @Test fun `address field parses host with optional port`() {
        assertEquals(ServerConfigRules.AddressParse.Ok("nas.local", 445), ServerConfigRules.parseAddress(" nas.local "))
        assertEquals(ServerConfigRules.AddressParse.Ok("nas.local", 1445), ServerConfigRules.parseAddress("nas.local:1445"))
        assertEquals(ServerConfigRules.AddressParse.Ok("192.168.1.9", 445), ServerConfigRules.parseAddress("192.168.1.9"))
        assertEquals(ServerConfigRules.AddressParse.Ok("fd00::1", 445), ServerConfigRules.parseAddress("fd00::1"))
        assertEquals(ServerConfigRules.AddressParse.Ok("fd00::1", 1445), ServerConfigRules.parseAddress("[fd00::1]:1445"))
        assertEquals(ServerConfigRules.AddressParse.Ok("fd00::1", 445), ServerConfigRules.parseAddress("[fd00::1]"))
        assertTrue(ServerConfigRules.parseAddress("nas.local:") is ServerConfigRules.AddressParse.Invalid)
        assertTrue(ServerConfigRules.parseAddress(":445") is ServerConfigRules.AddressParse.Invalid)
        assertTrue(ServerConfigRules.parseAddress("nas.local:70000") is ServerConfigRules.AddressParse.Invalid)
        assertTrue(ServerConfigRules.parseAddress("") is ServerConfigRules.AddressParse.Invalid)
    }

    @Test fun `address display and edit form round-trip through the parser`() {
        assertEquals("nas.local:445", ServerConfigRules.displayAddress("nas.local", 445))
        assertEquals("[fd00::1]:1445", ServerConfigRules.displayAddress("fd00::1", 1445))
        assertEquals("nas.local", ServerConfigRules.editableAddress("nas.local", 445))
        assertEquals("nas.local:1445", ServerConfigRules.editableAddress("nas.local", 1445))
        assertEquals(
            ServerConfigRules.AddressParse.Ok("nas.local", 1445),
            ServerConfigRules.parseAddress(ServerConfigRules.editableAddress("nas.local", 1445)),
        )
        assertEquals(
            ServerConfigRules.AddressParse.Ok("nas.local", 445),
            ServerConfigRules.parseAddress(ServerConfigRules.editableAddress("nas.local", 445)),
        )
    }

    @Test fun `target absolute form parses UNC and share-rooted paths`() {
        assertNull(ServerConfigRules.validateTargetAbsoluteForm("srv-1", "\\\\nas\\photos\\shutter\\2026", "我的 NAS"))
        assertNull(ServerConfigRules.validateTargetAbsoluteForm("srv-1", "//nas/photos/shutter", "我的 NAS"))
        assertNull(ServerConfigRules.validateTargetAbsoluteForm("srv-1", "/photos", "我的 NAS"))
        assertEquals("必须选择一个服务器", ServerConfigRules.validateTargetAbsoluteForm(null, "/photos/shutter", "x"))
        assertEquals("目标昵称不能为空", ServerConfigRules.validateTargetAbsoluteForm("srv-1", "/photos/shutter", ""))
        assertEquals("绝对路径不能为空", ServerConfigRules.validateTargetAbsoluteForm("srv-1", "  ", "x"))
        // 相对写法被明确拒绝，并给出可照抄的格式提示。
        assertEquals(
            "绝对路径格式应为「\\\\服务器\\共享名\\文件夹」或「/共享名/文件夹」",
            ServerConfigRules.validateTargetAbsoluteForm("srv-1", "photos/shutter", "x"),
        )
        assertEquals(
            "路径不能包含 ..",
            ServerConfigRules.validateTargetAbsoluteForm("srv-1", "/photos/../etc", "x"),
        )
        assertEquals(
            "路径不能包含冒号",
            ServerConfigRules.validateTargetAbsoluteForm("srv-1", "/pho:to/shutter", "x"),
        )
        assertEquals(
            "绝对路径不能是盘符路径，请用 \\\\服务器\\共享名\\文件夹 或 /共享名/文件夹",
            ServerConfigRules.validateTargetAbsoluteForm("srv-1", "C:\\photos\\shutter", "x"),
        )
        assertEquals("shutter/2026", ServerConfigRules.normalizedRelativePath("shutter\\2026"))
        assertNull(ServerConfigRules.normalizedRelativePath("../escape"))
    }

    @Test fun `target absolute parse keeps share and relative path and round-trips`() {
        assertEquals(
            TargetPaths.AbsoluteParse.Ok("nas", "photos", "shutter/2026"),
            TargetPaths.parseAbsolute("\\\\nas\\photos\\shutter\\2026\\"),
        )
        assertEquals(
            TargetPaths.AbsoluteParse.Ok(null, "photos", "shutter"),
            TargetPaths.parseAbsolute("/photos/shutter"),
        )
        assertEquals(
            TargetPaths.AbsoluteParse.Invalid("绝对路径至少需要包含共享名，例如 \\\\nas\\photos\\shutter 或 /photos/shutter"),
            TargetPaths.parseAbsolute("\\\\nas"),
        )
        assertEquals("\\\\nas\\photos\\shutter", TargetPaths.displayAbsolute("nas", "photos", "shutter"))
        assertEquals("/photos/shutter", TargetPaths.displayAbsolute("", "photos", "shutter"))
        assertEquals("/photos", TargetPaths.displayAbsolute("", "photos", ""))
        val shown = TargetPaths.displayAbsolute("nas", "photos", "shutter/2026")
        assertEquals(
            TargetPaths.AbsoluteParse.Ok("nas", "photos", "shutter/2026"),
            TargetPaths.parseAbsolute(shown),
        )
    }

    @Test fun `displaySharePath collapses empty segments and stray whitespace`() {
        // 2026-11-03：relativePath 为空/空白时不得渲染成 "photos / "（尾随空格）。
        assertEquals("photos", TargetPaths.displaySharePath("photos", ""))
        assertEquals("photos", TargetPaths.displaySharePath("photos", "  "))
        assertEquals("photos / shutter", TargetPaths.displaySharePath("photos", "shutter"))
        assertEquals("photos / shutter", TargetPaths.displaySharePath(" photos ", " shutter "))
        // 反斜杠/多余分隔符收敛为单层 " / "。
        assertEquals("photos / shutter/2026", TargetPaths.displaySharePath("photos", "\\shutter\\2026\\"))
    }

    @Test fun `IPv6 host display falls back to server-absolute form and roundtrips`() {
        // UNC 不允许冒号，`\\fd00::1\photos` 造出来也解析不回去。
        // IPv6 主机回填必须用 `/share/...` 写法（主机取所选服务器），保证 display→parse 往返一致，
        // 老 IPv6 Target 打开即原样保存（不改动）成为可能。
        assertEquals("/photos/shutter", TargetPaths.displayAbsolute("fd00::1", "photos", "shutter"))
        assertEquals("/photos", TargetPaths.displayAbsolute("fd00::1", "photos", ""))
        // 普通 IPv4/主机名仍用 UNC 且能往返。
        assertEquals("\\\\10.0.0.9\\photos", TargetPaths.displayAbsolute("10.0.0.9", "photos", ""))
        val shown = TargetPaths.displayAbsolute("fd00::1", "photos", "shutter/2026")
        assertEquals(
            TargetPaths.AbsoluteParse.Ok(null, "photos", "shutter/2026"),
            TargetPaths.parseAbsolute(shown),
        )
    }

    @Test fun `connection layers skip after the first failure`() {
        val sequenced = ServerConfigRules.sequenceConnLayers(
            mapOf(
                ConnLayer.NETWORK_AUTH to ConnLayerStatus.Ok,
                ConnLayer.SHARE to ConnLayerStatus.Failed("share 不存在"),
            ),
        )
        assertEquals(ConnLayerStatus.Ok, sequenced.getValue(ConnLayer.NETWORK_AUTH))
        assertEquals(ConnLayerStatus.Failed("share 不存在"), sequenced.getValue(ConnLayer.SHARE))
        assertEquals(ConnLayerStatus.Skipped, sequenced.getValue(ConnLayer.PATH_RW))

        val allPending = ServerConfigRules.sequenceConnLayers(emptyMap())
        assertEquals(3, allPending.values.count { it == ConnLayerStatus.Pending })
    }
}
