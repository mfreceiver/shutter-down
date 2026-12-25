// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.OpDebugLog
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.ServerConfigRules
import cn.vectory.shutterdown.core.TargetDriftIOException
import cn.vectory.shutterdown.platform.smb.SmbBrowseOutcome
import cn.vectory.shutterdown.platform.smb.SmbConnectionTest
import java.net.InetAddress
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 2026-11-05 调试日志需求：SettingsProbe 三入口每次取密/用密记一条 OpDebugLog（网络类），
 * 字段=操作名/来源（草稿|已保存）/短指纹（8 hex）。只断言脱敏字段存在、绝无密码明文。
 */
class ProbeCredentialLogTest {

    private val server = Server(id = "srv-1", displayName = "NAS", host = "nas.local", username = "u", configVersion = 7)

    @Before fun resetLog() = OpDebugLog.clear()

    private fun privateAddress() =
        listOf(InetAddress.getByAddress("nas.local", byteArrayOf(192.toByte(), 168.toByte(), 1, 10)))

    private fun okConn() = SmbConnectionTest.ServerLevelResult(
        mapOf(ServerConfigRules.ConnLayer.NETWORK_AUTH to ServerConfigRules.ConnLayerStatus.Ok)
    )

    private fun probe() = SettingsProbe(
        resolveHost = { privateAddress() },
        runServerLevel = { _, _ -> okConn() },
        directoryExistsWithWriteProbe = { _, _ -> SmbBrowseOutcome.Exists(true) },
        listDirectory = { _, _ -> SmbBrowseOutcome.Entries(emptyList()) },
        fingerprint = { "abcdef1234567890" },
    )

    private fun lines() = OpDebugLog.snapshot()

    @Test fun `server test with explicit password logs draft source`() = runTest {
        probe().runServerTest(
            host = "nas.local", port = 445, username = "u", domain = null,
            existing = server, explicitPassword = "secret-pw".toCharArray(),
            fetchSavedPassword = { _, _ -> null },
        )
        val line = lines().first { "连接测试" in it }
        assertTrue("source missing: $line", "来源=草稿" in line)
        assertTrue("short fp missing: $line", "指纹=abcdef12" in line)
        assertTrue("plaintext leak: $line", "secret-pw" !in line)
    }

    @Test fun `server test with saved password logs saved source`() = runTest {
        probe().runServerTest(
            host = "nas.local", port = 445, username = "u", domain = null,
            existing = server, explicitPassword = null,
            fetchSavedPassword = { _, _ -> "saved-pw".toCharArray() },
        )
        val line = lines().first { "连接测试" in it }
        assertTrue("source missing: $line", "来源=已保存" in line)
        assertTrue("plaintext leak: $line", "saved-pw" !in line)
    }

    @Test fun `drifted fetch logs nothing`() = runTest {
        probe().runServerTest(
            host = "nas.local", port = 445, username = "u", domain = null,
            existing = server, explicitPassword = null,
            fetchSavedPassword = { _, _ -> throw TargetDriftIOException() },
        )
        assertTrue(lines().none { "取密" in it })
    }

    @Test fun `path test and browse log saved source with their op names`() = runTest {
        probe().runPathTest(server, "photos", "") { _, _ -> "saved-pw".toCharArray() }
        probe().runBrowse(server, "photos", emptyList(), { _, _ -> "saved-pw".toCharArray() }, { true })
        val all = lines()
        assertTrue(all.any { "路径测试" in it && "来源=已保存" in it })
        assertTrue(all.any { "目录浏览" in it && "来源=已保存" in it })
        assertTrue(all.none { "saved-pw" in it })
    }
}
