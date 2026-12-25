// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ServerBasePathTest {
    private fun target(path: String, share: String = "MFs") =
        Target(id = "$share/$path", serverId = "mfs", shareName = share, relativePath = path, label = path)

    @Test fun `prefix needs at least two targets on the same share`() {
        assertNull(TargetPaths.commonBasePrefix(emptyList()))
        assertNull(TargetPaths.commonBasePrefix(listOf(target("Photo/Body"))))
        assertNull(TargetPaths.commonBasePrefix(listOf(target("Photo/Body"), target("Photo/Cute", "mfs"))))
        assertNull(TargetPaths.commonBasePrefix(listOf(target("a"), target("b"), target("c", "other"))))
    }

    @Test fun `infer the MFs Photo prefix for the five existing targets`() {
        val targets = listOf("Body", "Cute", "Feet", "New", "Person/健身房").map { target("Photo/$it") }
        assertEquals("MFs" to "Photo", TargetPaths.commonBasePrefix(targets))
    }

    @Test fun `prefix compares whole segments with exact case and preserves Unicode`() {
        assertEquals("MFs" to "", TargetPaths.commonBasePrefix(listOf(target("Photo2025/a"), target("Photo2026/b"))))
        assertEquals("MFs" to "", TargetPaths.commonBasePrefix(listOf(target("photo/a"), target("Photo/b"))))
        assertEquals("MFs" to "Photo", TargetPaths.commonBasePrefix(listOf(target("Photo"), target("Photo/Body"))))
        assertEquals("MFs" to "照片/健身房", TargetPaths.commonBasePrefix(listOf(target("照片/健身房/训练"), target("照片/健身房/教练"))))
        assertEquals("MFs" to "", TargetPaths.commonBasePrefix(listOf(target(""), target("Photo/Body"))))
    }

    @Test fun `strip and display preserve exact boundaries and fall back to the full path`() {
        assertEquals("Person/健身房", TargetPaths.stripBasePrefix("MFs", "Photo/Person/健身房", "MFs", "Photo"))
        assertEquals("", TargetPaths.stripBasePrefix("MFs", "Photo", "MFs", "Photo"))
        assertEquals("Photo/Body", TargetPaths.stripBasePrefix("MFs", "Photo/Body", "MFs", ""))
        assertEquals("Photo/Body", TargetPaths.stripBasePrefix("MFs", "Photo/Body", "MFs", null))
        assertNull(TargetPaths.stripBasePrefix("MFs", "Photo/Body", null, null))
        assertNull(TargetPaths.stripBasePrefix("mfs", "Photo/Body", "MFs", "Photo"))
        assertNull(TargetPaths.stripBasePrefix("MFs", "photo/Body", "MFs", "Photo"))
        assertNull(TargetPaths.stripBasePrefix("MFs", "Photo2026/Body", "MFs", "Photo"))
        assertNull(TargetPaths.stripBasePrefix("MFs", "Photo", "MFs", "Photo/Body"))

        assertEquals("Body", TargetPaths.displayTargetPath("MFs", "Photo/Body", "MFs", "Photo"))
        assertEquals("/", TargetPaths.displayTargetPath("MFs", "Photo", "MFs", "Photo"))
        assertEquals("/", TargetPaths.displayTargetPath("MFs", "", "MFs", null))
        assertEquals("MFs", TargetPaths.displayTargetPath("MFs", "", null, null))
        assertEquals("MFs / Photo2026/Body", TargetPaths.displayTargetPath("MFs", "Photo2026/Body", "MFs", "Photo"))
        assertEquals("Backup / Photo/Body", TargetPaths.displayTargetPath("Backup", "Photo/Body", "MFs", "Photo"))
    }

    @Test fun `join accepts an empty tail or share root and validates the complete input`() {
        assertEquals("MFs" to "Photo", TargetPaths.joinBaseAndTail("MFs", "Photo", ""))
        assertEquals("MFs" to "Photo/Person/健身房", TargetPaths.joinBaseAndTail("MFs", "Photo", "Person\\健身房"))
        assertEquals("MFs" to "Body", TargetPaths.joinBaseAndTail("MFs", "", "Body"))
        assertEquals("MFs" to "", TargetPaths.joinBaseAndTail("MFs", "", ""))
        for (tail in listOf("..", "x/../y", "C:\\Body", "x:y", "x\ny", "x\ry", "\\\\NAS\\Share", "//NAS/Share", "/Body", "\\Body")) {
            assertThrows(tail, IllegalArgumentException::class.java) {
                TargetPaths.joinBaseAndTail("MFs", "Photo", tail)
            }
        }
        assertThrows(IllegalArgumentException::class.java) { TargetPaths.joinBaseAndTail("MFs", "/Photo", "Body") }
        assertThrows(IllegalArgumentException::class.java) { TargetPaths.joinBaseAndTail("M/Fs", "Photo", "Body") }
    }

    @Test fun `server form validates the optional base share and directory`() {
        fun validate(share: String?, path: String?) =
            ServerConfigRules.validateServerForm("NAS", "nas.local", "user", share, path)

        assertNull(validate(null, null))
        assertNull(validate(null, ""))
        assertNull(validate("MFs", null))
        assertNull(validate("MFs", ""))
        assertNull(validate("MFs", "Photo/健身房"))
        assertNotNull(validate(null, "Photo"))
        assertNotNull(validate("", "Photo"))
        assertNotNull(validate("M/Fs", ""))
        assertNotNull(validate("MFs\nOther", ""))
        assertNotNull(validate("MFs", "Photo/../Body"))
        assertNotNull(validate("MFs", "\\\\NAS\\Share"))
        assertNotNull(validate("MFs", "Photo\nBody"))
    }
}
