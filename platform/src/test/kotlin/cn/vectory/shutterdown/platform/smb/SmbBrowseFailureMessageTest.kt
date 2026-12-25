// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.smb

import cn.vectory.shutterdown.core.RemoteAuthFaultIOException
import cn.vectory.shutterdown.core.RemoteNetworkFaultIOException
import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import java.io.IOException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-11-02：目录选择器与路径测试的失败文案必须逐层具体，
 * 不得笼统“失败”。锁 browseFailureMessage 的分层口径。
 */
class SmbBrowseFailureMessageTest {

    @Test fun `auth fault maps to credential wording`() {
        // 2026-11-05（三要素）：阶段+状态码（缺省省略）+建议动作；无 STATUS 段时括号内只留阶段。
        assertEquals(
            "认证失败（会话建立）：请检查用户名或密码是否与 NAS 一致；此入口使用已保存密码，请到「服务器」设置中保存正确密码",
            browseFailureMessage(RemoteAuthFaultIOException()),
        )
    }

    @Test fun `auth fault with NTSTATUS detail carries status name`() {
        // 2026-11-05：SmbFaults.classify 的受控 message 含 "SMB status 0xC000006D
        // (STATUS_LOGON_FAILURE)" 时，文案必须带出 STATUS 短名且不泄露异常类名。
        val text = browseFailureMessage(
            RemoteAuthFaultIOException("SMB status 0xC000006D (STATUS_LOGON_FAILURE): no"),
        )
        assertTrue("text: $text", text.startsWith("认证失败（会话建立 · STATUS_LOGON_FAILURE）："))
        assertFalse("class leak: $text", text.contains("IOException"))
    }

    @Test fun `network fault maps to unreachable wording without class name`() {
        val text = browseFailureMessage(RemoteNetworkFaultIOException())
        assertTrue(text.startsWith("无法连接：网络不可达或超时"))
        assertFalse("class leak: $text", text.contains("IOException"))
    }

    @Test fun `guest session is refused with its own wording`() {
        assertEquals("认证被拒绝：NAS 以访客身份（guest）登录，请检查用户名与密码（此入口使用已保存密码，请到「服务器」设置中保存正确密码）", browseFailureMessage(SmbGuestSessionException()))
    }

    @Test fun `public address refusal keeps its message`() {
        assertEquals(
            "已拒绝：目标解析到公网地址",
            browseFailureMessage(SmbPublicAddressException("已拒绝：目标解析到公网地址")),
        )
    }

    @Test fun `plain io exception keeps its message without class name`() {
        // 2026-11-04 术语统一：用户可见文案不再泄露异常类名，保留原始 message。
        val text = browseFailureMessage(IOException("timeout"))
        assertTrue("prefix: $text", text.startsWith("连接或读取失败："))
        assertTrue("suffix: $text", text.endsWith("timeout"))
        assertFalse("class leak: $text", text.contains("IOException"))
    }

    @Test fun `unexpected exceptions and errors propagate even when wrapped by connection setup`() {
        val unexpected = IllegalStateException("boom")
        val wrapped = SmbConnectPhaseException(unexpected, SmbFailurePhase.AUTH)
        assertSame(unexpected, assertThrows(IllegalStateException::class.java) {
            browseOutcome(SmbBrowseOperation.LIST_DIRECTORY, { error("unexpected failure was logged") }) {
                throw wrapped
            }
        })
        val error = AssertionError("boom")
        assertSame(error, assertThrows(AssertionError::class.java) {
            browseOutcome(SmbBrowseOperation.TEST_DIRECTORY, { error("unexpected error was logged") }) {
                throw SmbConnectPhaseException(error, SmbFailurePhase.OPERATION)
            }
        })
    }

    @Test fun `directory browse and path test propagate direct and wrapped cancellation`() {
        for (operation in SmbBrowseOperation.entries) {
            val cancelled = CancellationException("cancelled")
            val wrapped = SmbConnectPhaseException(cancelled, SmbFailurePhase.AUTH)
            for (exception in listOf(cancelled, wrapped)) {
                assertSame(cancelled, assertThrows(CancellationException::class.java) {
                    browseOutcome(operation, { error("cancellation was logged") }) { throw exception }
                })
            }
        }
    }

    @Test fun `browse auth failure preserves advice and only logs approved fields`() {
        val log = mutableListOf<String>()
        val auth = SMBApiException(
            NtStatus.STATUS_LOGON_FAILURE.value,
            SMB2MessageCommandCode.SMB2_SESSION_SETUP,
            "authentication failed for 'test-nas-user'\r\nprivate path /share/secret",
            null,
        )
        val result = browseOutcome(SmbBrowseOperation.LIST_DIRECTORY, { log.add(it) }) {
            throw SmbConnectPhaseException(auth, SmbFailurePhase.AUTH)
        }

        assertEquals(
            SmbBrowseOutcome.Failure(
                "认证失败（会话建立 · STATUS_LOGON_FAILURE）：请检查用户名或密码是否与 NAS 一致；此入口使用已保存密码，请到「服务器」设置中保存正确密码",
            ),
            result,
        )
        assertEquals(listOf("stage=CONNECT_AUTH type=${SMBApiException::class.java.name} status=STATUS_LOGON_FAILURE"), log)
        assertFalse(log.single().contains("test-nas-user"))
        assertFalse(log.single().contains("/share/secret"))
        assertFalse(log.single().contains('\r'))
        assertFalse(log.single().contains('\n'))
    }

    @Test fun `browse log omits disallowed statuses and status-like text in messages`() {
        val unknown = rawSmb(NtStatus.STATUS_INVALID_PARAMETER)
        assertEquals(
            "stage=TEST_DIRECTORY type=${SMBApiException::class.java.name}",
            smbBrowseLogLine(SmbBrowseOperation.TEST_DIRECTORY, unknown),
        )
        assertEquals(
            "stage=LIST_DIRECTORY type=${IOException::class.java.name}",
            smbBrowseLogLine(SmbBrowseOperation.LIST_DIRECTORY, IOException("STATUS_LOGON_FAILURE")),
        )
    }

    // m1（2026-11-02）：真实链路（SmbConnectionManager.authenticate/connectShare）抛裸 SMBApiException，
    // 认证类 NTSTATUS 必须落"认证失败"文案，不再笼统"共享或目录不可访问"。与 FakeSmbShareSession
    // 构造 SMBApiException 的先例同款（status, SMB2_CREATE, null, null）。
    private fun rawSmb(status: NtStatus) =
        SMBApiException(status.value, SMB2MessageCommandCode.SMB2_CREATE, null, null)

    @Test fun `raw STATUS_LOGON_FAILURE maps to auth wording`() {
        val text = browseFailureMessage(rawSmb(NtStatus.STATUS_LOGON_FAILURE))
        assertTrue("text: $text", text.startsWith("认证失败（会话建立"))
        assertTrue("text: $text", text.contains("STATUS_LOGON_FAILURE"))
    }

    @Test fun `raw STATUS_PASSWORD_EXPIRED maps to auth wording`() {
        val text = browseFailureMessage(rawSmb(NtStatus.STATUS_PASSWORD_EXPIRED))
        assertTrue("text: $text", text.startsWith("认证失败（会话建立"))
    }

    @Test fun `raw STATUS_LOGON_TYPE_NOT_GRANTED maps to auth wording`() {
        val text = browseFailureMessage(rawSmb(NtStatus.STATUS_LOGON_TYPE_NOT_GRANTED))
        assertTrue("text: $text", text.startsWith("认证失败（会话建立"))
    }

    @Test fun `raw ACCESS_DENIED is phase-dependent`() {
        // M1（2026-11-03）：ACCESS_DENIED 不再无阶段归类——
        // 认证阶段（authenticate/connect）：凭据/账号问题 → 认证失败；
        // 操作阶段（connectShare/TREE_CONNECT、share.list、folderExists）：共享或目录 ACL 拒绝 → 权限不足。
        val authPhase = browseFailureMessage(rawSmb(NtStatus.STATUS_ACCESS_DENIED), SmbFailurePhase.AUTH)
        assertTrue("text: $authPhase", authPhase.startsWith("认证失败（会话建立"))
        val operationPhase = browseFailureMessage(rawSmb(NtStatus.STATUS_ACCESS_DENIED), SmbFailurePhase.OPERATION)
        assertTrue("text: $operationPhase", operationPhase.startsWith("权限不足："))
        assertTrue("text: $operationPhase", operationPhase.contains("STATUS_ACCESS_DENIED"))
    }

    @Test fun `auth-phase wrap keeps credential wording for ACCESS_DENIED`() {
        // withDiskShare 把 connect/authenticate 失败包成 AUTH 相位的 SmbConnectPhaseException；
        // 浏览调用点按 OPERATION 相位传入，包装必须按自身相位（AUTH）解读为凭据文案。
        val wrapped = SmbConnectPhaseException(rawSmb(NtStatus.STATUS_ACCESS_DENIED), SmbFailurePhase.AUTH)
        val text = browseFailureMessage(wrapped, SmbFailurePhase.OPERATION)
        assertTrue("text: $text", text.startsWith("认证失败（会话建立"))
        assertTrue("text: $text", text.contains("STATUS_ACCESS_DENIED"))
    }

    @Test fun `connectShare-phase ACCESS_DENIED after successful authenticate maps to share permission wording`() {
        // M1（2026-11-03）：TREE_CONNECT 的 Share.ConnectSecurity/共享加密策略可在
        // authenticate 成功后返回 ACCESS_DENIED——不是凭据问题，必须报"无权访问该共享"，
        // 不得误报"用户名或密码被 NAS 拒绝"。
        val wrapped = SmbConnectPhaseException(rawSmb(NtStatus.STATUS_ACCESS_DENIED), SmbFailurePhase.OPERATION)
        val text = browseFailureMessage(wrapped, SmbFailurePhase.OPERATION)
        assertTrue("text: $text", text.startsWith("权限不足：账号无权访问该共享或目录"))
        assertTrue("text: $text", text.contains("STATUS_ACCESS_DENIED"))
    }

    @Test fun `connectShare-phase LOGON_FAILURE still maps to credential wording`() {
        // 若 NAS 在 connectShare 阶段返回 LOGON_FAILURE（不分阶段都是凭据问题），仍走认证文案。
        val wrapped = SmbConnectPhaseException(rawSmb(NtStatus.STATUS_LOGON_FAILURE), SmbFailurePhase.OPERATION)
        val text = browseFailureMessage(wrapped, SmbFailurePhase.OPERATION)
        assertTrue("text: $text", text.startsWith("认证失败（会话建立"))
    }

    @Test fun `connectShare-phase non-disk target has a specific failure message`() {
        val wrapped = SmbConnectPhaseException(SmbNonDiskShareException(), SmbFailurePhase.OPERATION)
        val text = browseFailureMessage(wrapped, SmbFailurePhase.OPERATION)
        assertEquals("共享不可访问：目标不是磁盘共享", text)
    }

    @Test fun `other auth statuses stay credential wording in operation phase`() {
        // LOGON_FAILURE/PASSWORD_EXPIRED/LOGON_TYPE_NOT_GRANTED 不分阶段都算认证失败。
        for (status in listOf(NtStatus.STATUS_LOGON_FAILURE, NtStatus.STATUS_PASSWORD_EXPIRED, NtStatus.STATUS_LOGON_TYPE_NOT_GRANTED)) {
            val text = browseFailureMessage(rawSmb(status), SmbFailurePhase.OPERATION)
            assertTrue("status $status, text: $text", text.startsWith("认证失败（会话建立"))
        }
    }

    @Test fun `raw non-auth NTSTATUS keeps share-or-path wording`() {
        val text = browseFailureMessage(rawSmb(NtStatus.STATUS_BAD_NETWORK_NAME))
        assertTrue("text: $text", text.startsWith("共享不存在："))
    }

    @Test fun `SmbFaults isAuthStatus agrees with AUTH classification`() {
        assertTrue(SmbFaults.isAuthStatus(rawSmb(NtStatus.STATUS_LOGON_FAILURE)))
        assertTrue(SmbFaults.isAuthStatus(rawSmb(NtStatus.STATUS_LOGON_TYPE_NOT_GRANTED)))
        assertFalse(SmbFaults.isAuthStatus(rawSmb(NtStatus.STATUS_BAD_NETWORK_NAME)))
        assertFalse(SmbFaults.isAuthStatus(rawSmb(NtStatus.STATUS_OBJECT_PATH_NOT_FOUND)))
    }
}
