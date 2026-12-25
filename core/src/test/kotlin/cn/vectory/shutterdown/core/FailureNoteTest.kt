// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * 2026-11-04 修复：FAILED note 保留异常 message（单行化、200 字符截断）。
 * 2026-11-05：note 格式 `prefix: SimpleClass | message`，message 先单行化、
 * 再经 OpDebugLog.redactLine 保守脱敏（认证行截到 `failed for '` 前缀 + `<redacted>`，行内
 * 其余丢弃）最后截断；分类只取 " | " 前的受控段，message 自由文本不参与。
 */
class FailureNoteTest {

    @Test fun `failure note keeps class name and message`() {
        val note = UploadCommitter.failureNote("io", RemoteAuthFaultIOException("SMB status 0xC0000022 (STATUS_ACCESS_DENIED): denied"))
        assertEquals("io: RemoteAuthFaultIOException | SMB status 0xC0000022 (STATUS_ACCESS_DENIED): denied", note)
    }

    @Test fun `failure note single-lines and truncates to 200 chars`() {
        val e = IOException("line1\nline2\r\nline3")
        val note = UploadCommitter.failureNote("pump error", e)
        assertTrue(note.contains("line1 line2 line3"))
        assertTrue(!note.contains('\n'))
        val long = UploadCommitter.failureNote("io", IOException("x".repeat(500)))
        assertTrue(long.length <= 200)
    }

    @Test fun `failure note without message has no delimiter and still classifies`() {
        val note = UploadCommitter.failureNote("io", IOException())
        assertEquals("io: IOException", note)
    }

    @Test fun `smbj auth failure message is redacted before persistence`() {
        // smbj 真实格式：Authentication failed for '<user>' using <mech>。
        val note = UploadCommitter.failureNote("io",
            IOException("Authentication failed for 'alice' using NTLM: 0xC000006D"))
        assertTrue(note.contains("<redacted>"))
        assertTrue(!note.contains("alice"))
    }

    @Test fun `username containing single quotes is fully redacted`() {
        val note = UploadCommitter.failureNote("io",
            IOException("Authentication failed for 'o'connor' using NTLM"))
        assertTrue(note.contains("failed for '<redacted>"))
        assertTrue(!note.contains("o'connor"))
        assertTrue(!note.contains("connor"))
    }

    /** 反例 A：用户名内含 `' using ` 子串，保守策略丢弃认证行剩余内容，不泄漏。 */
    @Test fun `username containing quote-using-substring is fully redacted`() {
        val note = UploadCommitter.failureNote("io",
            IOException("Authentication failed for 'alpha' using private-suffix' using NTLM"))
        assertTrue(note.contains("failed for '<redacted>"))
        assertTrue(!note.contains("alpha"))
        assertTrue(!note.contains("private-suffix"))
    }

    @Test fun `empty and backslash usernames are redacted`() {
        assertEquals("io: IOException | Authentication failed for '<redacted>",
            UploadCommitter.failureNote("io", IOException("Authentication failed for '' using NTLM")))
        val bs = UploadCommitter.failureNote("io",
            IOException("Authentication failed for 'do\\main\\\\user' using SPNEGO"))
        assertTrue(bs.contains("failed for '<redacted>"))
        assertTrue(!bs.contains("do\\main"))
        // 无 mech 后缀（截断/变体格式）：同样吞到行尾。
        val tail = UploadCommitter.failureNote("io", IOException("Authentication failed for 'alice'"))
        assertEquals("io: IOException | Authentication failed for '<redacted>", tail)
    }

    @Test fun `redaction happens before truncation so partial username never leaks`() {
        val msg = "Authentication failed for '" + "u".repeat(400) + "' using NTLM"
        val note = UploadCommitter.failureNote("io", IOException(msg))
        assertTrue(note.length <= 200)
        assertTrue(!note.contains("uuu"))
    }

    @Test fun `classification ignores free-text message part`() {
        fun item(note: String?) = UploadItem(
            id = "ui-1", photoId = "p1", photoRevision = 1, target = TargetSnapshot("s1", "share", "dir", 1),
            plannedName = "2026-01-01 000000-1.jpg", finalOutputName = "2026-01-01 000000-1.jpg",
            staged = null, state = ItemState.FAILED, phase = CommitPhase.NONE, attempt = 0, partFileId = null,
            crcRenamed = false, conflictSeen = null, replaceUnsupported = false, note = note,
        )
        // 反例：QuotaFault 的 message 里出现 "AuthFault" 必须仍判 QUOTA。
        assertEquals(UploadFailureCode.QUOTA,
            classifyUploadFailure(item(UploadCommitter.failureNote("io", RemoteQuotaFaultIOException("Create failed for 'AuthFault' quota")))))
        // message 含 "adapter lacks" 不得触发 CAPABILITY，必须 NETWORK。
        assertEquals(UploadFailureCode.NETWORK,
            classifyUploadFailure(item(UploadCommitter.failureNote("io", RemoteNetworkFaultIOException("adapter lacks permission")))))
        assertEquals(UploadFailureCode.AUTH,
            classifyUploadFailure(item(UploadCommitter.failureNote("io", RemoteAuthFaultIOException("SMB status 0xC000006D (STATUS_LOGON_FAILURE): no")))))
        assertEquals(UploadFailureCode.QUOTA,
            classifyUploadFailure(item(UploadCommitter.failureNote("io", RemoteQuotaFaultIOException("SMB status 0xC000007F (STATUS_DISK_FULL): full")))))
        assertEquals(UploadFailureCode.NETWORK,
            classifyUploadFailure(item(UploadCommitter.failureNote("io", IOException("connection reset")))))
        // pump error 分支原就落 UNKNOWN；保留 message 后分类不变，且 note 含具体原因。
        assertEquals(UploadFailureCode.UNKNOWN,
            classifyUploadFailure(item(UploadCommitter.failureNote("pump error", IllegalStateException("boom")))))
        // 旧受控 note（无分隔符）整条为受控段，分类不变。
        assertEquals(UploadFailureCode.READBACK_MISMATCH, classifyUploadFailure(item("read-back mismatch")))
        assertEquals(UploadFailureCode.TARGET_CHANGED, classifyUploadFailure(item("服务器配置已变更，请重新发起上传")))
        assertEquals(UploadFailureCode.CAPABILITY, classifyUploadFailure(item("adapter lacks partUpload")))
        // 2026-12-01：NAS 占用冲突（STATUS_SHARING_VIOLATION）不再误报「网络中断」。
        assertEquals(UploadFailureCode.REMOTE_BUSY,
            classifyUploadFailure(item(UploadCommitter.failureNote("io",
                RemoteSharingConflictIOException("SMB status 0xC0000203 (STATUS_SHARING_VIOLATION): busy", IOException("underlying"))))))
        // 反例：受控段为普通 IOException、自由文本里出现 "SharingConflict" 不得触发 REMOTE_BUSY。
        assertEquals(UploadFailureCode.NETWORK,
            classifyUploadFailure(item(UploadCommitter.failureNote("io", IOException("SharingConflict in free text")))))
    }

    @Test fun `typed faults accept message and cause while default constructor keeps legacy text`() {
        val cause = IOException("root")
        val withBoth = RemoteNetworkFaultIOException("detail", cause)
        assertEquals("detail", withBoth.message)
        assertEquals(cause, withBoth.cause)
        assertEquals("fake remote: network dropped", RemoteNetworkFaultIOException().message)
        assertEquals("fake remote: auth rejected", RemoteAuthFaultIOException().message)
        assertEquals("fake remote: share or path missing", RemoteShareOrPathFaultIOException().message)
        assertEquals("fake remote: quota exceeded", RemoteQuotaFaultIOException().message)
    }
}
