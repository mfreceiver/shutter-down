// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.Target
import cn.vectory.shutterdown.core.TargetPaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class TargetEditModeTest {
    private val server = Server(id = "server", displayName = "NAS", host = "nas.local", username = "user", baseShare = "MFs", basePath = "Photo")
    private val target = Target("target", server.id, "MFs", "Photo/Person/健身房", "相册")

    @Test
    fun missingBaseUsesFullPath() {
        val noBase = server.copy(baseShare = null, basePath = null)
        val expected = TargetEditPlan(TargetEditMode.FullPath, "", false)
        assertEquals(expected, targetEditPlan(noBase, target))
        assertEquals(expected, targetEditPlan(null, null))
    }

    @Test
    fun newTargetUnderBaseStartsWithEmptyTail() {
        assertEquals(TargetEditPlan(TargetEditMode.Tail, "", false), targetEditPlan(server, null))
    }

    @Test
    fun matchingTargetStartsWithItsRelativeTail() {
        assertEquals(TargetEditPlan(TargetEditMode.Tail, "Person/健身房", false), targetEditPlan(server, target))
    }

    @Test
    fun otherSharesAndPartialDirectoryNamesUseFullPath() {
        val expected = TargetEditPlan(TargetEditMode.FullPath, "", true)
        assertEquals(expected, targetEditPlan(server, target.copy(shareName = "Other")))
        assertEquals(expected, targetEditPlan(server, target.copy(relativePath = "Photos/Person")))
    }

    @Test
    fun matchingBaseDirectoryHasAnEmptyTail() {
        assertEquals(TargetEditPlan(TargetEditMode.Tail, "", false), targetEditPlan(server, target.copy(relativePath = "Photo")))
    }

    @Test
    fun tailRejectsTraversalAbsolutePathsAndInvalidCharacters() {
        listOf("Person/../Body", "C:\\photos", "name:part", "line\nbreak", "line\rbreak", "\\\\nas\\photos", "/photos", "bad\u0000path")
            .forEach { assertNotNull(it, validateTargetTail(it)) }
    }

    @Test
    fun tailAllowsEmptyAndNormalizesRelativeSeparators() {
        assertNull(validateTargetTail(""))
        assertNull(validateTargetTail("Person/健身房"))
        assertEquals(TargetPaths.AbsoluteParse.Ok(server.host, "MFs", "Photo"), targetTailPath(server, ""))
        assertEquals(
            TargetPaths.AbsoluteParse.Ok(server.host, "MFs", "Photo/Person/健身房"),
            targetTailPath(server, "Person\\.\\健身房"),
        )
    }

    @Test
    fun tailBrowseBeginsAtTheResolvedPathAndPicksAnInBaseTail() {
        val start = targetTailPath(server, "Person/健身房")
        assertEquals("MFs", start.share)
        assertEquals("Photo/Person/健身房", start.relativePath)
        val picked = targetBrowsePick(server, TargetEditMode.Tail, start.share, start.relativePath.split('/'))
        assertEquals(TargetEditPlan(TargetEditMode.Tail, "Person/健身房", false), picked.plan)
        val basePicked = targetBrowsePick(server, TargetEditMode.Tail, start.share, listOf("Photo"))
        assertEquals(TargetEditPlan(TargetEditMode.Tail, "", false), basePicked.plan)
    }

    @Test
    fun pickingInFullPathModeKeepsFullPathEvenUnderTheBase() {
        // FullPath 模式（服务器未配基础路径，或目标本就在基础路径之外）浏览时不做尾段换算：
        // 选到基础路径之下也保持 FullPath、不标记越界，完整路径按所选目录回填。
        val underBase = targetBrowsePick(server, TargetEditMode.FullPath, "MFs", listOf("Photo", "Body"))
        assertEquals(TargetEditPlan(TargetEditMode.FullPath, "", false), underBase.plan)
        assertEquals(TargetPaths.AbsoluteParse.Ok(server.host, "MFs", "Photo/Body"), TargetPaths.parseAbsolute(underBase.fullPath))
        val outside = targetBrowsePick(server, TargetEditMode.FullPath, "Other", listOf("Dir"))
        assertEquals(TargetEditPlan(TargetEditMode.FullPath, "", false), outside.plan)
        assertEquals(TargetPaths.AbsoluteParse.Ok(server.host, "Other", "Dir"), TargetPaths.parseAbsolute(outside.fullPath))
    }

    @Test
    fun pickingOutsideTheBaseSwitchesToFullPath() {
        val picked = targetBrowsePick(server, TargetEditMode.Tail, "MFs", emptyList())
        assertEquals(TargetEditPlan(TargetEditMode.FullPath, "", true), picked.plan)
        assertEquals(TargetPaths.AbsoluteParse.Ok(server.host, "MFs", ""), TargetPaths.parseAbsolute(picked.fullPath))
    }

    @Test
    fun serverBaseSupportsBlankAndShareRootAndChecksUncHostAgainstAddress() {
        assertNull(parseServerBaseDraft("", "nas.local"))
        assertEquals(TargetPaths.AbsoluteParse.Ok(null, "MFs", ""), parseServerBaseDraft("/MFs", "nas.local"))
        assertEquals(
            TargetPaths.AbsoluteParse.Ok("NAS.LOCAL", "MFs", "Photo"),
            parseServerBaseDraft("\\\\NAS.LOCAL\\MFs\\Photo", "nas.local:1445"),
        )
        assertEquals(
            TargetPaths.AbsoluteParse.Invalid("基础路径里的服务器「elsewhere」与服务器地址「nas.local」不同。"),
            parseServerBaseDraft("\\\\elsewhere\\MFs\\Photo", "nas.local"),
        )
    }
}
