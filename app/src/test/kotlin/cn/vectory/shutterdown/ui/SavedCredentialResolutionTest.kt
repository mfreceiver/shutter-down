// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.TargetDriftIOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-11-03：设置页三个网络入口（连接测试的 DNS 检测段、目标路径测试、
 * 目录浏览）复用已保存密码时改用**版本绑定取密**（serverPassword(id, 捕获 Server.configVersion)）。
 * 取密在解密边界被拒（TargetDriftIOException）必须映射为 [SavedCredentialResolution.Drifted]——
 * 调用方据此**不取密、不调远端**，直接提示刷新/重新发起；这是"漂移后 DNS/测试/浏览绝不拿
 * 新密码认证旧端点"的纯逻辑钉子（存储层的版本拒绝语义另见 ServerConfigVersionTest）。
 */
class SavedCredentialResolutionTest {

    @Test fun `drift at the decrypt boundary classifies as Drifted`() {
        var fetched = false
        val resolution = savedCredentialResolution {
            fetched = true
            throw TargetDriftIOException()
        }
        assertEquals(SavedCredentialResolution.Drifted, resolution)
        assertTrue("the refusal comes from the credential fetch itself", fetched)
    }

    @Test fun `null secret classifies as Missing`() {
        assertEquals(SavedCredentialResolution.Missing, savedCredentialResolution { null })
    }

    @Test fun `returned password is carried through`() {
        val password = "secret".toCharArray()
        val resolution = savedCredentialResolution { password }
        assertTrue(resolution is SavedCredentialResolution.Password)
        assertEquals(password, (resolution as SavedCredentialResolution.Password).password)
    }
}
