// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Ring buffer eviction, newest-first snapshot order and line format (incl. stack frames). */
class OpDebugLogTest {
    @Before fun reset() = OpDebugLog.clear()

    @Test fun `snapshot is newest first`() {
        OpDebugLog.record("操作", "a")
        OpDebugLog.record("操作", "b")
        OpDebugLog.record("网络", "c")
        val snap = OpDebugLog.snapshot()
        assertEquals(3, snap.size)
        assertTrue(snap[0].endsWith("[网络] c"))
        assertTrue(snap[1].endsWith("[操作] b"))
        assertTrue(snap[2].endsWith("[操作] a"))
    }

    @Test fun `ring evicts oldest beyond capacity`() {
        repeat(OpDebugLog.CAPACITY + 40) { i -> OpDebugLog.record("操作", "e$i") }
        val snap = OpDebugLog.snapshot()
        assertEquals(OpDebugLog.CAPACITY, snap.size)
        assertTrue(snap.first().endsWith("[操作] e${OpDebugLog.CAPACITY + 39}"))
        assertTrue(snap.last().endsWith("[操作] e40"))
    }

    @Test fun `format has timestamp category message and stack frames`() {
        OpDebugLog.record("网络", "SMB 连接失败 192.168.1.10:445",
            java.io.IOException("timed out").also { it.stackTrace = arrayOf(
                StackTraceElement("cn.vectory.Foo", "bar", "Foo.kt", 12)) })
        val line = OpDebugLog.snapshot().single()
        // MM-dd HH:mm:ss.SSS [网络] message · java.io.IOException: timed out
        assertTrue(Regex("""^\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3} \[网络\] SMB 连接失败 192\.168\.1\.10:445 · java\.io\.IOException: timed out""").containsMatchIn(line))
        assertTrue(line.contains("\n    at cn.vectory.Foo.bar(Foo.kt:12)"))
    }

    @Test fun `info records an ordinary errorless line under the given category`() {
        OpDebugLog.info(OpDebugCategory.IMPORT, "导入完成 新增=3 已有=0 失败=0")
        val line = OpDebugLog.snapshot().single()
        assertTrue(line.contains("[${OpDebugCategory.IMPORT}] 导入完成 新增=3 已有=0 失败=0"))
        assertTrue(!line.contains("\n"))
    }

    @Test fun `errorless record has no stack section`() {
        OpDebugLog.record("操作", "重试失败 job=job-1")
        val line = OpDebugLog.snapshot().single()
        assertTrue(line.contains("[操作] 重试失败 job=job-1"))
        assertTrue(!line.contains(" at "))
    }

    @Test fun `smbj auth failure username is redacted`() {
        OpDebugLog.record("网络", "SMB 认证失败 192.168.1.10:445",
            RuntimeException("STATUS_LOGON_FAILURE ... Authentication failed for 'alice' using NTLM"))
        val line = OpDebugLog.snapshot().single()
        assertTrue(line.contains("failed for '<redacted>"))
        assertTrue(!line.contains("alice"))
    }

    @Test fun `username containing single quotes is fully redacted`() {
        OpDebugLog.record("网络", "SMB 认证失败",
            RuntimeException("Authentication failed for 'o'connor' using NTLM"))
        val line = OpDebugLog.snapshot().single()
        assertTrue(line.contains("failed for '<redacted>"))
        assertTrue(!line.contains("connor"))
    }

    @Test fun `auth failure without mech suffix redacts to end of line`() {
        OpDebugLog.record("网络", "SMB 认证失败",
            RuntimeException("Authentication failed for 'alice'"))
        val line = OpDebugLog.snapshot().single()
        assertTrue(line.contains("failed for '<redacted>"))
        assertTrue(!line.contains("alice"))
    }

    /** 反例 A：用户名内含 `' using ` 子串，旧的惰性右边界停在其内部导致泄漏。 */
    @Test fun `username containing quote-using-substring is fully redacted`() {
        val redacted = OpDebugLog.redactLine(
            "Authentication failed for 'alpha' using private-suffix' using NTLM")
        assertTrue(redacted.contains("failed for '<redacted>"))
        assertTrue(!redacted.contains("alpha"))
        assertTrue(!redacted.contains("private-suffix"))
    }

    /** 反例 B：CRLF 行尾——Java `.` 不匹配 `\r`，旧正则整段失败导致未脱敏。 */
    @Test fun `auth failure terminated by crlf is still redacted after record`() {
        OpDebugLog.record("网络", "SMB 认证失败",
            RuntimeException("Authentication failed for 'alice'\r\nextra"))
        val line = OpDebugLog.snapshot().single()
        assertTrue(line.contains("failed for '<redacted>"))
        assertTrue(!line.contains("alice"))
        // 后续物理行非认证内容，原样保留（但不再拼在用户名所在行内）。
        assertTrue(line.contains("extra"))
    }

    @Test fun `non-auth lines pass through redactLine unchanged`() {
        val plain = "SMB status 0xC000006D (STATUS_LOGON_FAILURE): no credentials offered"
        assertEquals(plain, OpDebugLog.redactLine(plain))
        OpDebugLog.record("网络", plain)
        assertTrue(OpDebugLog.snapshot().single().contains("STATUS_LOGON_FAILURE"))
    }
}
