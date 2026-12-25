// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.smb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

class SmbPrivateAddressPolicyTest {

    private fun ip(literal: String): InetAddress = InetAddress.getByName(literal)

    private fun assertPrivate(literal: String) {
        assertTrue("$literal should be private", SmbPrivateAddressPolicy.isPrivateNetwork(ip(literal)))
    }

    private fun assertPublic(literal: String) {
        assertTrue("$literal should be public", !SmbPrivateAddressPolicy.isPrivateNetwork(ip(literal)))
    }

    @Test fun privateAndLoopbackIpv4Accepted() {
        assertPrivate("10.1.2.3")
        assertPrivate("172.16.0.1")
        assertPrivate("172.31.255.254")
        assertPrivate("192.168.1.31")
        assertPrivate("100.64.0.1")     // CGNAT start
        assertPrivate("100.127.255.254") // CGNAT end
        assertPrivate("127.0.0.1")
        assertPrivate("169.254.7.7")
    }

    @Test fun publicIpv4Rejected() {
        assertPublic("8.8.8.8")
        assertPublic("1.1.1.1")
        assertPublic("172.32.0.1")      // just outside 172.16/12
        assertPublic("172.15.255.255")
        assertPublic("100.63.0.1")      // just outside CGNAT
        assertPublic("100.128.0.1")
        assertPublic("0.0.0.0")
        assertPublic("203.0.113.5")
    }

    @Test fun ipv6Ranges() {
        assertPrivate("::1")
        assertPrivate("fd12:3456::1")   // fc00::/7 ULA
        assertPrivate("fc00::1")
        assertPrivate("fe80::1")        // link-local
        assertPublic("2001:db8::1")
        assertPublic("240c::1")
        assertPublic("::")
    }

    @Test fun resolveLiteralPrivateAddress() {
        val a = SmbPrivateAddressPolicy.resolveAndValidate("192.168.1.31")
        assertEquals("192.168.1.31", a.hostAddress)
    }

    @Test fun resolveLiteralPublicAddressBlocked() {
        val e = assertThrows(SmbPublicAddressException::class.java) {
            SmbPrivateAddressPolicy.resolveAndValidate("8.8.8.8")
        }
        assertTrue("message must name the host and be user-facing Chinese", "8.8.8.8" in (e.message ?: ""))
        assertTrue(e.message.orEmpty().contains("公网"))
    }

    @Test fun multiRecordWithAnyPublicIsRejected() {
        val e = assertThrows(SmbPublicAddressException::class.java) {
            SmbPrivateAddressPolicy.checkAllPrivate("nas.example", listOf(ip("10.0.0.5"), ip("8.8.8.8")))
        }
        assertTrue("8.8.8.8" in (e.message ?: ""))
    }

    @Test fun multiRecordAllPrivatePasses() {
        val a = SmbPrivateAddressPolicy.checkAllPrivate("nas.example", listOf(ip("10.0.0.5"), ip("fd00::1")))
        assertEquals("10.0.0.5", a.hostAddress)
    }

    @Test fun dnsFailureThrowsUnknownHost() {
        assertThrows(UnknownHostException::class.java) {
            SmbPrivateAddressPolicy.resolveAndValidate("sd-nonexistent-host.invalid")
        }
    }

    @Test fun blankHostRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            SmbPrivateAddressPolicy.resolveAndValidate(" ")
        }
    }
}
