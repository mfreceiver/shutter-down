// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** v0.1.5 分享：扩展名/MIME 选择、文件名清洗与重名处理（无 Android 依赖）。 */
class ShareNamingTest {
    @Test fun `share output is always jpeg with jpg extension`() {
        assertEquals("image/jpeg", SHARE_JPEG_MIME)
        assertEquals("jpg", SHARE_JPEG_EXTENSION)
    }

    @Test fun `illegal characters are replaced and empty falls back`() {
        assertEquals("a_b_c_d_e_f_g_h_i", sanitizeShareBaseName("a/b\\c:d*e?f\"g<h>i"))
        assertEquals("x_y", sanitizeShareBaseName("x|y"))
        assertEquals("a_b", sanitizeShareBaseName("a\u0000b"))
        assertEquals("photo", sanitizeShareBaseName("  . "))
        assertEquals("fb", sanitizeShareBaseName("", fallback = "fb"))
        assertEquals("a b", sanitizeShareBaseName("  a b.. "))
        assertEquals(10, sanitizeShareBaseName("x".repeat(200), maxLength = 10).length)
    }

    @Test fun `base name prefers planned name without jpg extension else id prefix`() {
        assertEquals("2026-11-04 093000-1", shareBaseName("2026-11-04 093000-1.jpg", "12345678-aaaa"))
        assertEquals("2026-11-04 093000-1", shareBaseName("2026-11-04 093000-1.JPEG", "12345678-aaaa"))
        assertEquals("12345678", shareBaseName(null, "12345678-aaaa-bbbb"))
        assertEquals("12345678", shareBaseName("  ", "12345678-aaaa-bbbb"))
        assertEquals("12345678", shareBaseName(".jpg", "12345678-aaaa-bbbb"))
        assertFalse(shareBaseName("a/b.jpg", "id").contains('/'))
    }

    @Test fun `duplicate names get serial suffix case insensitively with jpg extension`() {
        val names = uniqueShareFileNames(listOf("pic", "pic", "PIC", "pic (2)"))
        assertEquals(listOf("pic.jpg", "pic (2).jpg", "PIC (3).jpg", "pic (2) (2).jpg"), names)
        assertEquals(names.size, names.map { it.lowercase() }.toSet().size)
    }

    @Test fun `every name ends with jpg extension`() {
        assertEquals(listOf("a.jpg"), uniqueShareFileNames(listOf("a")))
        assertEquals(emptyList<String>(), uniqueShareFileNames(emptyList()))
    }
}
