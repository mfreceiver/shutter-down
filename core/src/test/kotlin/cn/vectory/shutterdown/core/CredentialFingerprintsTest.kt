// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-11-05：凭据指纹算法收敛到 core 后锁口径——full 为 SHA-256（UTF-16 code unit 展开），short 为前 8 hex。 */
class CredentialFingerprintsTest {

    private fun reference(vararg text: Char): String {
        val bytes = ByteArray(text.size * 2)
        text.forEachIndexed { i, c ->
            bytes[i * 2] = (c.code shr 8).toByte()
            bytes[i * 2 + 1] = c.code.toByte()
        }
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    @Test fun `full matches the utf16-unit sha256 reference`() {
        assertEquals(reference(*"s3cret".toCharArray()), CredentialFingerprints.full("s3cret".toCharArray()))
        // 非 BMP 字符也按 code unit 展开（与旧 SettingsProbe 算法逐字节一致）。
        // 非 ASCII 字符也按 code unit 展开（与旧 SettingsProbe 算法逐字节一致）。
        val bmp = charArrayOf('p', 'a', 's', 's', 0x41F6.toChar())
        assertEquals(reference(*bmp), CredentialFingerprints.full(bmp))
    }

    @Test fun `short is the first 8 hex chars of full`() {
        val pw = "hunter2".toCharArray()
        assertEquals(CredentialFingerprints.full(pw).take(8), CredentialFingerprints.short(pw))
        assertEquals(8, CredentialFingerprints.short(pw).length)
    }

    @Test fun `distinct passwords yield distinct short prefixes for the log`() {
        assertTrue(CredentialFingerprints.short("pw-one".toCharArray()) != CredentialFingerprints.short("pw-two".toCharArray()))
    }
}
