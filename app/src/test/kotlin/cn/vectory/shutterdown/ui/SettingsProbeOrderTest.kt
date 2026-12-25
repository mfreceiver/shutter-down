// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.ServerConfigRules
import cn.vectory.shutterdown.core.TargetDriftIOException
import cn.vectory.shutterdown.platform.smb.SmbBrowseOutcome
import cn.vectory.shutterdown.platform.smb.SmbConnectionTest
import cn.vectory.shutterdown.platform.smb.SmbDirectoryEntry
import cn.vectory.shutterdown.platform.smb.SmbServerRevision
import java.net.InetAddress
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 调用方级确定性测试（2026-11-03）：SettingsViewModel 本体在 :app JVM
 * 不可构造（AndroidViewModel + :storage 内部构造器），其三个网络入口的顺序核心抽出在
 * [SettingsProbe]——这里直接对真实入口代码注入计数 seam，断言"漂移后不触网"：
 *
 * - 连接测试（复用已保存密码）：版本绑定取密先于任何网络动作（DNS 计数 0、连接测试计数 0），
 *   失败文案是"配置已变更请刷新"，不再被 DNS 失败的"主机名无法解析"永远掩盖；
 * - 显式草稿密码控制组：仍按草稿端点正常解析+测试（授权语义保留）；
 * - 路径测试 / 目录浏览：漂移后路径查询 / 目录列举计数 0；
 * - 浏览：取密后所有分支按 generation 发布（晚到作废），漂移失败统一清可选定状态。
 */
class SettingsProbeOrderTest {

    private class Counters {
        var dns = 0; var conn = 0; var dirExists = 0; var list = 0; var fetch = 0
    }

    private val server = Server(id = "srv-1", displayName = "NAS", host = "nas.local", username = "u", configVersion = 7)

    /** A private-address answer without any real DNS (name is attached to a literal address). */
    private fun privateAddress(host: String = "nas.local"): List<InetAddress> =
        listOf(InetAddress.getByAddress(host, byteArrayOf(192.toByte(), 168.toByte(), 1, 10)))

    private fun okConn() = SmbConnectionTest.ServerLevelResult(
        mapOf(ServerConfigRules.ConnLayer.NETWORK_AUTH to ServerConfigRules.ConnLayerStatus.Ok)
    )

    // ---------------------------------------------------------------- server test 

    @Test fun `server test rejects a drifted saved-password fetch before any DNS`() = runTest {
        val c = Counters()
        val probe = SettingsProbe(
            resolveHost = { c.dns++; privateAddress() },
            runServerLevel = { _, _ -> c.conn++; okConn() },
            fingerprint = { "fp-test" },
        )
        val outcome = probe.runServerTest(
            host = "nas.local", port = 445, username = "u", domain = null,
            existing = server, explicitPassword = null,
            fetchSavedPassword = { _, _ -> c.fetch++; throw TargetDriftIOException() },
        )
        assertEquals(1, c.fetch)          // 版本绑定取密恰好尝试一次（在解密边界被拒）
        assertEquals("no DNS after drift", 0, c.dns)
        assertEquals("no connection test after drift", 0, c.conn)
        assertTrue(outcome is SettingsProbe.ServerTestOutcome.Failed)
        assertTrue((outcome as SettingsProbe.ServerTestOutcome.Failed).message.contains("服务器配置已变更"))
    }

    @Test fun `server test with an explicit draft password still resolves DNS and tests by draft`() = runTest {
        val c = Counters()
        var seenHost: String? = null; var seenPassword: CharArray? = null
        val probe = SettingsProbe(
            resolveHost = { c.dns++; privateAddress(it) },
            runServerLevel = { endpoint, password ->
                assertNull(endpoint.revision)
                c.conn++; seenHost = endpoint.host; seenPassword = password.copyOf(); okConn()
            },
            fingerprint = { "fp-test" },
        )
        val outcome = probe.runServerTest(
            host = "draft.local", port = 445, username = "draft-user", domain = null,
            existing = server, explicitPassword = "draft-pw".toCharArray(),
            fetchSavedPassword = { _, _ -> c.fetch++; error("explicit password must not fetch the saved secret") },
        )
        assertEquals("explicit input wins, no saved-secret fetch", 0, c.fetch)
        assertEquals(1, c.dns)
        assertEquals(1, c.conn)
        assertEquals("draft.local", seenHost)
        assertEquals("draft-pw", String(seenPassword!!))
        assertEquals("fp-test", (outcome as SettingsProbe.ServerTestOutcome.Passed).usedFingerprint)
    }

    @Test fun `saved credential operations pass the fetched server revision to the SMB manager`() = runTest {
        val expected = SmbServerRevision(server.id, server.configVersion)
        val seen = mutableListOf<SmbServerRevision?>()
        val fetch: suspend (String, Long) -> CharArray? = { id, version ->
            assertEquals(expected, SmbServerRevision(id, version))
            "fixture-password".toCharArray()
        }
        val probe = SettingsProbe(
            resolveHost = { privateAddress(it) },
            runServerLevel = { endpoint, _ -> seen += endpoint.revision; okConn() },
            directoryExistsWithWriteProbe = { endpoint, _ ->
                seen += endpoint.revision
                SmbBrowseOutcome.Exists(true)
            },
            listDirectory = { endpoint, _ ->
                seen += endpoint.revision
                SmbBrowseOutcome.Entries(emptyList())
            },
        )

        probe.runServerTest(server.host, server.port, server.username, server.domain, server, null, fetch)
        probe.runPathTest(server, "photos", "year", fetch)
        probe.runBrowse(server, "photos", emptyList(), fetch) { true }

        assertEquals(listOf(expected, expected, expected), seen)
    }

    @Test fun `server test missing saved password fails without any network`() = runTest {
        val c = Counters()
        val probe = SettingsProbe(
            resolveHost = { c.dns++; privateAddress() },
            runServerLevel = { _, _ -> c.conn++; okConn() },
            fingerprint = { "fp-test" },
        )
        val outcome = probe.runServerTest(
            host = "nas.local", port = 445, username = "u", domain = null,
            existing = server, explicitPassword = null,
            fetchSavedPassword = { _, _ -> c.fetch++; null },
        )
        assertEquals(0, c.dns)
        assertEquals(0, c.conn)
        assertTrue((outcome as SettingsProbe.ServerTestOutcome.Failed).message.contains("没有已保存的密码"))
    }

    // ---------------------------------------------------------------- path test 

    @Test fun `path test rejects drift before any directory query`() = runTest {
        val c = Counters()
        val probe = SettingsProbe(
            directoryExistsWithWriteProbe = { _, _ -> c.dirExists++; SmbBrowseOutcome.Exists(true) },
        )
        val outcome = probe.runPathTest(server, "photos", "2026") { _, _ ->
            c.fetch++; throw TargetDriftIOException()
        }
        assertEquals(1, c.fetch)
        assertEquals("no path query after drift", 0, c.dirExists)
        assertTrue(outcome is SettingsProbe.PathTestOutcome.Failed)
        assertTrue((outcome as SettingsProbe.PathTestOutcome.Failed).message.contains("服务器配置已变更"))
    }

    // ------------------------------------------------- path write probe（2026-11-05）
    // 2026-11-05 路径测试单会话化：存在性检查与写探针合并为 directoryExistsWithWriteProbe
    //（同一 SMB 会话内"目录存在才探写"）；此处对 seam 断言顺序与语义透传。

    @Test fun `path test runs the combined single-session path probe exactly once`() = runTest {
        val c = Counters(); var seenCredential: CharArray? = null
        val probe = SettingsProbe(
            directoryExistsWithWriteProbe = { _, credential ->
                c.dirExists++; seenCredential = credential.copyOf(); SmbBrowseOutcome.Exists(exists = true)
            },
        )
        val outcome = probe.runPathTest(server, "photos", "2026") { _, _ -> "pw".toCharArray() }
        assertEquals("combined probe exactly once", 1, c.dirExists)
        // 2026-11-05 根因修复回归：seam 收到的必须是完整凭据（非全 NUL——此前 manager 误清零
        // 调用方数组导致第二次认证全 NUL、NAS 报 LOGON_FAILURE）。
        assertEquals("pw", String(seenCredential!!))
        assertTrue(outcome is SettingsProbe.PathTestOutcome.Done)
    }

    @Test fun `write-probe failure fails the path test instead of reporting the path writable`() = runTest {
        val probe = SettingsProbe(
            directoryExistsWithWriteProbe = { _, _ -> SmbBrowseOutcome.Failure("权限不足：账号无权写入该目录") },
        )
        val outcome = probe.runPathTest(server, "photos", "2026") { _, _ -> "pw".toCharArray() }
        val done = outcome as SettingsProbe.PathTestOutcome.Done
        assertTrue(done.outcome is SmbBrowseOutcome.Failure)
        assertEquals("权限不足：账号无权写入该目录", (done.outcome as SmbBrowseOutcome.Failure).message)
    }

    @Test fun `combined probe outcome for a missing directory is passed through unchanged`() = runTest {
        val probe = SettingsProbe(
            directoryExistsWithWriteProbe = { _, _ -> SmbBrowseOutcome.Exists(exists = false) },
        )
        val outcome = probe.runPathTest(server, "photos", "2026") { _, _ -> "pw".toCharArray() }
        val done = outcome as SettingsProbe.PathTestOutcome.Done
        assertTrue(done.outcome is SmbBrowseOutcome.Exists)
        assertEquals(false, (done.outcome as SmbBrowseOutcome.Exists).exists)
    }

    // ---------------------------------------------------------------- browse 

    @Test fun `browse rejects drift before any listing and the failure clears selectable state`() = runTest {
        val c = Counters()
        val probe = SettingsProbe(
            listDirectory = { _, _ -> c.list++; SmbBrowseOutcome.Entries(listOf(SmbDirectoryEntry("2026", isDirectory = true))) },
        )
        // 成功一步：listedOk 打上。
        val ok = probe.runBrowse(server, "photos", emptyList(), { _, _ -> c.fetch++; "pw".toCharArray() }) { true }
        assertTrue(ok is SmbBrowseOutcome.Entries)
        val afterOk = browseOutcomeState(SettingsViewModel.BrowseState(share = "photos"), "photos", emptyList(), ok!!)
        assertTrue(afterOk.listedOk)
        // 成功之后配置漂移：不列举，统一 Failure 收尾——listedOk 必须被清（成功后 Drifted）。
        val drifted = probe.runBrowse(server, "photos", listOf("2026"), { _, _ -> throw TargetDriftIOException() }) { true }
        assertEquals("no additional listing after drift", 1, c.list)
        assertTrue(drifted is SmbBrowseOutcome.Failure)
        assertEquals("服务器配置已变更，请刷新后重新浏览。", (drifted as SmbBrowseOutcome.Failure).message)
        val afterDrift = browseOutcomeState(afterOk, "photos", listOf("2026"), drifted)
        assertEquals("drift failure must clear the selectable marker", false, afterDrift.listedOk)
        assertTrue(afterDrift.entries.isEmpty())
        assertFalse(afterDrift.loading)
    }

    @Test fun `browse drops a late result when the generation moved on`() = runTest {
        // 两代请求交错：旧代数的列举进行中，新请求把 generation 推进——旧结果必须作废（不发布）。
        val c = Counters()
        var current = true
        val probe = SettingsProbe(
            listDirectory = { _, _ -> c.list++; current = false;   // 新一代请求在旧列举返回前到达
                SmbBrowseOutcome.Entries(listOf(SmbDirectoryEntry("x", isDirectory = true))) },
        )
        val outcome = probe.runBrowse(server, "photos", emptyList(), { _, _ -> "pw".toCharArray() }) { current }
        assertEquals(1, c.list)     // 列举已在途，允许发生
        assertNull("stale generation must not publish", outcome)
        // 漂移分支同样按 generation：晚到的 Drifted 不再写错到新浏览上。
        val driftedLate = probe.runBrowse(server, "photos", listOf("a"), { _, _ -> throw TargetDriftIOException() }) { false }
        assertNull(driftedLate)
    }
}
