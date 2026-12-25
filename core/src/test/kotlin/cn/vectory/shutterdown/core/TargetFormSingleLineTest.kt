// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-11-02 表单强化：单行字段在数据层拒绝换行，
 * 以及目录选择器回填（browsePick → displayAbsolute）与 parseAbsolute 的 roundtrip（含 IPv6 回退规则）。
 */
class TargetFormSingleLineTest {

    // ---- 换行拒绝（输入框已 singleLine，粘贴仍可能带换行 → 校验层兜底）----

    @Test fun `server form rejects line breaks in nickname and username`() {
        assertNotNull(ServerConfigRules.validateServerForm("我的\nNAS", "nas.local", "user"))
        assertNotNull(ServerConfigRules.validateServerForm("NAS", "nas.local", "us\rer"))
        assertEquals(null, ServerConfigRules.validateServerForm("NAS", "nas.local", "user"))
    }

    @Test fun `target form rejects line breaks in label`() {
        val ok = ServerConfigRules.validateTargetAbsoluteForm("srv-1", "\\\\nas\\photos\\shutter", "NAS 相册")
        assertEquals(null, ok)
        assertNotNull(ServerConfigRules.validateTargetAbsoluteForm("srv-1", "\\\\nas\\photos\\shutter", "NAS\n相册"))
    }

    @Test fun `parseAbsolute rejects line breaks anywhere in path`() {
        assertTrue(TargetPaths.parseAbsolute("\\\\nas\n\\photos") is TargetPaths.AbsoluteParse.Invalid)
        assertTrue(TargetPaths.parseAbsolute("/photos\r/shutter") is TargetPaths.AbsoluteParse.Invalid)
    }

    // ---- 浏览回填 roundtrip（displayAbsolute → parseAbsolute）----

    @Test fun `picker fill-in roundtrips through parseAbsolute for plain host`() {
        // browsePick 语义：displayAbsolute(host, share, path.joinToString("/"))
        val filled = TargetPaths.displayAbsolute("nas.local", "photos", "2026/11")
        assertEquals("\\\\nas.local\\photos\\2026\\11", filled)
        val parsed = TargetPaths.parseAbsolute(filled) as TargetPaths.AbsoluteParse.Ok
        assertEquals("nas.local", parsed.host)
        assertEquals("photos", parsed.share)
        assertEquals("2026/11", parsed.relativePath)
    }

    @Test fun `picker fill-in falls back to slash form for ipv6 host and still parses`() {
        // IPv6 host 含冒号 → displayAbsolute 回退 "/share/..." 写法；parse 回来 host=null，share/rel 不变。
        val filled = TargetPaths.displayAbsolute("fe80::1", "photos", "shutter")
        assertEquals("/photos/shutter", filled)
        val ok = TargetPaths.parseAbsolute(filled) as TargetPaths.AbsoluteParse.Ok
        assertEquals(null, ok.host)
        assertEquals("photos", ok.share)
        assertEquals("shutter", ok.relativePath)
    }

    @Test fun `picker fill-in at share root roundtrips`() {
        val filled = TargetPaths.displayAbsolute("nas.local", "photos", "")
        val ok = TargetPaths.parseAbsolute(filled) as TargetPaths.AbsoluteParse.Ok
        assertEquals("photos", ok.share)
        assertTrue(ok.relativePath.isBlank())
    }
}
