// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.RetestRules
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-11-05（认证误导性）：密码框留空保存时的阻止判定——存在"连接配置一致但凭据指纹
 * 不同"的 passedDraft（刚用另一个密码测试成功但没保存）→ 阻止，避免"测过 P2、存着 P1"的静默脱节。
 */
class DraftPasswordKeptSilentlyTest {

    private fun draft(fp: String, serverId: String? = "srv-1") = RetestRules.TestedDraft(
        serverId = serverId, host = "nas.local", port = 445, username = "u", credentialFingerprint = fp,
    )

    @Test fun `same config but different fingerprint blocks the blank-password save`() {
        assertTrue(
            draftPasswordKeptSilently(
                passedDraft = draft("fp-new"),
                serverId = "srv-1", host = "nas.local", port = 445, username = "u",
                savedFingerprint = "fp-old",
            ),
        )
    }

    @Test fun `matching fingerprint means the tested password is the saved one`() {
        assertFalse(
            draftPasswordKeptSilently(
                passedDraft = draft("fp-same"),
                serverId = "srv-1", host = "nas.local", port = 445, username = "u",
                savedFingerprint = "fp-same",
            ),
        )
    }

    @Test fun `no draft or no saved credential never blocks`() {
        val args: (RetestRules.TestedDraft?, String?) -> Boolean = { d, fp ->
            draftPasswordKeptSilently(d, "srv-1", "nas.local", 445, "u", fp)
        }
        assertFalse(args(null, "fp-old"))
        assertFalse(args(draft("fp-new"), null))   // 新服务器/无密文：没有"旧密码"可保留
    }

    @Test fun `draft describing a different connection config does not block`() {
        // 连接配置不同 = 草稿不是"这套将保存的行"的测试结果，指纹差异不构成误导。
        assertFalse(
            draftPasswordKeptSilently(
                passedDraft = draft("fp-new").copy(host = "other.local"),
                serverId = "srv-1", host = "nas.local", port = 445, username = "u",
                savedFingerprint = "fp-old",
            ),
        )
        assertFalse(
            draftPasswordKeptSilently(
                passedDraft = draft("fp-new").copy(serverId = "srv-other"),
                serverId = "srv-1", host = "nas.local", port = 445, username = "u",
                savedFingerprint = "fp-old",
            ),
        )
    }

    @Test fun `pre-first-save draft may match the row being created`() {
        // serverId==null 的草稿可以匹配新建行——但没有旧密文时（savedFingerprint null）仍不阻止，
        // 该形态只在此锁定语义。
        assertTrue(
            draftPasswordKeptSilently(
                passedDraft = draft("fp-new", serverId = null),
                serverId = "srv-1", host = "nas.local", port = 445, username = "u",
                savedFingerprint = "fp-old",
            ),
        )
    }
}
