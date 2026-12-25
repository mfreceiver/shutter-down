// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.smb

import cn.vectory.shutterdown.core.ServerConfigRules.ConnLayer
import cn.vectory.shutterdown.core.ServerConfigRules.ConnLayerStatus
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Server-level connection test copy (2026-11-05 三要素文案 / 2026-11-02 访客专属提示) survives the pooled
 * authentication path: the manager wraps AUTH faults, so the test must look through the wrapper for the
 * guest/anonymous downgrade (2026-12-01 regression).
 */
class SmbConnectionTestMessageTest {
    private val endpoint = SmbServerEndpoint("nas.invalid", 445, "user", null)
    private val password = "pw".toCharArray()
    private val address = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    private fun manager(openSession: () -> Nothing) = SmbConnectionManager(
        resolve = { address },
        openSession = { _, _, _ -> openSession() },
        schedule = { _, _ -> {} },
    )

    @Test fun `guest downgrade keeps its dedicated hint through the pooled auth wrapper`() {
        val result = SmbConnectionTest(manager { throw SmbGuestSessionException() })
            .runServerLevel(endpoint, password)
        assertFalse(result.authenticated)
        assertEquals(
            ConnLayerStatus.Failed("认证被拒绝：NAS 以访客身份（guest）登录，请检查用户名与密码"),
            result.layers[ConnLayer.NETWORK_AUTH],
        )
    }

    @Test fun `other auth faults keep the three-part status copy`() {
        val result = SmbConnectionTest(manager { throw java.io.IOException("dial refused") })
            .runServerLevel(endpoint, password)
        assertFalse(result.authenticated)
        assertEquals(ConnLayerStatus.Failed("无法连接：网络不可达或超时"), result.layers[ConnLayer.NETWORK_AUTH])
    }
}
