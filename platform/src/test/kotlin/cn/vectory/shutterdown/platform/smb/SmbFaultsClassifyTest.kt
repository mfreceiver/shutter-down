// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.smb

import cn.vectory.shutterdown.core.RemoteAuthFaultIOException
import cn.vectory.shutterdown.core.RemoteNetworkFaultIOException
import cn.vectory.shutterdown.core.RemoteQuotaFaultIOException
import cn.vectory.shutterdown.core.RemoteShareOrPathFaultIOException
import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.common.SMBRuntimeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-11-04 修复：SmbFaults.classify 包装 SMBJ 异常时必须保留 NTSTATUS（status 名 + 0x 状态码）
 * 与原始 message，并把原异常作为 cause——否则失败详情链路（NTSTATUS → typed exception → note →
 * 详情页）只剩类名。
 */
class SmbFaultsClassifyTest {

    private fun api(status: NtStatus, message: String? = null) =
        SMBApiException(status.value, SMB2MessageCommandCode.SMB2_CREATE, message, null)

    @Test fun `auth status maps to auth fault carrying NTSTATUS message and cause`() {
        val original = api(NtStatus.STATUS_ACCESS_DENIED, "denied by NAS")
        val out = SmbFaults.classify(original) as RemoteAuthFaultIOException
        assertEquals(original, out.cause)
        assertTrue(out.message!!.contains("0xC0000022"))
        assertTrue(out.message!!.contains("STATUS_ACCESS_DENIED"))
        assertTrue(out.message!!.contains("denied by NAS"))
    }

    @Test fun `share path quota and network statuses map with preserved detail`() {
        assertTrue(SmbFaults.classify(api(NtStatus.STATUS_OBJECT_PATH_NOT_FOUND, "p")) is RemoteShareOrPathFaultIOException)
        assertTrue(SmbFaults.classify(api(NtStatus.STATUS_DISK_FULL, "full")) is RemoteQuotaFaultIOException)
        val net = SmbFaults.classify(api(NtStatus.STATUS_IO_TIMEOUT, "timeout")) as RemoteNetworkFaultIOException
        assertTrue(net.message!!.contains("STATUS_IO_TIMEOUT"))
        assertTrue(SmbFaults.classify(SMBRuntimeException("transport died")) is RemoteNetworkFaultIOException)
    }

    @Test fun `null SMB message still yields a usable note`() {
        // smbj 在 message=null 时 getMessage() 返回默认状态文案；classify 的 detail 仍包含状态码与状态名。
        val out = SmbFaults.classify(api(NtStatus.STATUS_ACCESS_DENIED, null)) as RemoteAuthFaultIOException
        assertTrue(out.message!!.contains("0xC0000022"))
        assertTrue(out.message!!.contains("STATUS_ACCESS_DENIED"))
    }
    @Test fun `access denial sharing conflict and server rejection preserve the operation`() {
        val denied = api(NtStatus.STATUS_ACCESS_DENIED)
        assertTrue(SmbFaults.classify(denied, SmbOperation.AUTH) is RemoteAuthFaultIOException)
        for (operation in listOf(SmbOperation.SHARE, SmbOperation.OPEN, SmbOperation.WRITE, SmbOperation.RENAME)) {
            val fault = SmbFaults.classify(denied, operation)
            assertTrue(fault is RemoteShareOrPathFaultIOException)
            assertTrue(fault.message!!.contains(operation.name))
        }
        assertTrue(SmbFaults.classify(api(NtStatus.STATUS_SHARING_VIOLATION), SmbOperation.RENAME)
            is cn.vectory.shutterdown.core.RemoteSharingConflictIOException)
        assertTrue(SmbFaults.classify(api(NtStatus.STATUS_NOT_SUPPORTED), SmbOperation.WRITE)
            is cn.vectory.shutterdown.core.RemoteServerRejectionIOException)
    }

}
