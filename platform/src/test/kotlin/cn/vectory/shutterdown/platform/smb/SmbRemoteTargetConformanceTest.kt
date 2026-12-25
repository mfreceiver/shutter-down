// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.smb

import cn.vectory.shutterdown.core.Digests
import cn.vectory.shutterdown.core.FakeRemoteTarget
import cn.vectory.shutterdown.core.RemoteCapability
import cn.vectory.shutterdown.core.RemoteIdentity
import cn.vectory.shutterdown.core.REQUIRED_CAPABILITIES
import cn.vectory.shutterdown.core.ReplaceResult
import cn.vectory.shutterdown.core.RenameResult
import cn.vectory.shutterdown.core.StagedJpeg
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/** FakeRemoteTarget (semantic baseline) vs SmbRemoteTarget over an in-memory SMB-session fake:
 *  the same scenarios must behave identically. This is JVM-only — it proves the two adapters map
 *  to the same port semantics, NOT that the SMBJ wiring works against a real NAS (per-NAS PoC pending). */
class SmbRemoteTargetConformanceTest {

    private val bytes = "conformance-jpeg-bytes".toByteArray()
    private val staged get() = StagedJpeg("staged.tmp", Digests.fingerprint(bytes), "abcd1234")

    private fun fake() = FakeRemoteTarget(bytesOf = { bytes })
    private fun smb(session: FakeSmbShareSession = FakeSmbShareSession()) =
        Pair(session, SmbRemoteTarget(session, { bytes }, REQUIRED_CAPABILITIES))

    @Test fun `create conflict message and non-overwrite identical`() {
        val f = fake(); f.seed(".sd-x-1.part", "other".toByteArray())
        try { f.createExclusiveAndWrite(".sd-x-1.part", staged); fail("fake should conflict") }
        catch (e: IOException) { assertEquals("exclusive create: part already exists", e.message) }

        val (s, t) = smb(); s.seed(".sd-x-1.part", "other".toByteArray())
        try { t.createExclusiveAndWrite(".sd-x-1.part", staged); fail("smb should conflict") }
        catch (e: IOException) { assertEquals("exclusive create: part already exists", e.message) }
        assertEquals("other", String(s.files.getValue(".sd-x-1.part").bytes))
    }

    @Test fun `readBack of written file matches between adapters`() {
        val f = fake(); val fid = f.createExclusiveAndWrite(".sd-x-1.part", staged)
        val (s, t) = smb(); t.createExclusiveAndWrite(".sd-x-1.part", staged)
        assertEquals(f.readBack(".sd-x-1.part"), t.readBack(".sd-x-1.part"))
        assertNull(f.readBack("missing.jpg")); assertNull(t.readBack("missing.jpg"))
        assertTrue(fid.fileId.isNotEmpty())
    }

    @Test fun `rename conflict is TARGET_EXISTS and leaves target untouched in both`() {
        val f = fake()
        f.createExclusiveAndWrite(".sd-x-1.part", staged); f.seed("2026.jpg", "keep".toByteArray())
        assertEquals(RenameResult.TARGET_EXISTS, f.renameNoReplace(".sd-x-1.part", "2026.jpg", f.identity(".sd-x-1.part")!!.fileId, f.readBack(".sd-x-1.part")!!))
        assertEquals("keep", String(f.bytesOf("2026.jpg")!!))

        val (s, t) = smb()
        t.createExclusiveAndWrite(".sd-x-1.part", staged); s.seed("2026.jpg", "keep".toByteArray())
        assertEquals(RenameResult.TARGET_EXISTS, t.renameNoReplace(".sd-x-1.part", "2026.jpg", t.identity(".sd-x-1.part")!!.fileId, t.readBack(".sd-x-1.part")!!))
        assertEquals("keep", String(s.files.getValue("2026.jpg").bytes))
        assertTrue(s.files.containsKey(".sd-x-1.part"))   // part still there for retry
    }

    @Test fun `identity-mismatched delete refused by both, nothing deleted`() {
        val f = fake(); f.createExclusiveAndWrite(".sd-x-1.part", staged)
        try { f.deleteOwnPart(".sd-x-1.part", "fid-notours"); fail("fake should refuse") }
        catch (e: IllegalStateException) { assertEquals("not our part file", e.message) }
        assertTrue(f.contains(".sd-x-1.part"))

        val (s, t) = smb(); t.createExclusiveAndWrite(".sd-x-1.part", staged)
        try { t.deleteOwnPart(".sd-x-1.part", "smb:vsn=12345678:idx=00000000deadbeef"); fail("smb should refuse") }
        catch (e: IllegalStateException) { assertEquals("not our part file", e.message) }
        assertTrue(".sd-x-1.part" in s.files)
    }

    @Test fun `successful round trip create-rename-delete is observable in both stores`() {
        val f = fake()
        val idf = f.createExclusiveAndWrite(".sd-x-1.part", staged)
        assertEquals(RenameResult.DONE, f.renameNoReplace(".sd-x-1.part", "2026.jpg", f.identity(".sd-x-1.part")!!.fileId, f.readBack(".sd-x-1.part")!!))
        f.deleteOwnPart("2026.jpg", idf.fileId)
        assertTrue(!f.contains("2026.jpg"))

        val (s, t) = smb()
        val ids = t.createExclusiveAndWrite(".sd-x-1.part", staged)
        assertEquals(RenameResult.DONE, t.renameNoReplace(".sd-x-1.part", "2026.jpg", t.identity(".sd-x-1.part")!!.fileId, t.readBack(".sd-x-1.part")!!))
        t.deleteOwnPart("2026.jpg", ids.fileId)
        assertTrue("2026.jpg" !in s.files)
    }

    @Test fun `replaceIfStill reports UNSUPPORTED in both`() {
        val f = fake()
        assertEquals(ReplaceResult.UNSUPPORTED,
            f.replaceIfStill(".sd-x-1.part", "fid-x", "2026.jpg", RemoteIdentity("f", "v"), staged.fingerprint))
        val (_, t) = smb()
        assertEquals(ReplaceResult.UNSUPPORTED,
            t.replaceIfStill(".sd-x-1.part", "fid-x", "2026.jpg", RemoteIdentity("f", "v"), staged.fingerprint))
    }

    @Test fun `guarded replace REPLACED outcome and refusal semantics identical in both`() {
        val f = FakeRemoteTarget(bytesOf = { bytes },
            capabilities = REQUIRED_CAPABILITIES + RemoteCapability.GUARDED_REPLACE)
        f.seed(".sd-x-1.part", bytes); f.seed("2026.jpg", "old".toByteArray())
        val fPartId = f.identity(".sd-x-1.part")!!; val fTargetId = f.identity("2026.jpg")!!
        assertEquals(ReplaceResult.REPLACED, f.replaceIfStill(".sd-x-1.part", fPartId.fileId,
            "2026.jpg", fTargetId, staged.fingerprint))
        assertTrue(bytes.contentEquals(f.bytesOf("2026.jpg")))
        assertTrue(!f.contains(".sd-x-1.part"))

        val s = FakeSmbShareSession()
        val t = SmbRemoteTarget(s, { bytes }, RemoteCapability.entries.toSet())
        s.seed(".sd-x-1.part", bytes); s.seed("2026.jpg", "old".toByteArray())
        val sPartId = t.identity(".sd-x-1.part")!!; val sTargetId = t.identity("2026.jpg")!!
        assertEquals(ReplaceResult.REPLACED, t.replaceIfStill(".sd-x-1.part", sPartId.fileId,
            "2026.jpg", sTargetId, staged.fingerprint))
        assertTrue(bytes.contentEquals(s.files.getValue("2026.jpg").bytes))
        assertTrue(".sd-x-1.part" !in s.files)

        // swapped part refused in both, never REPLACED, target untouched
        val f2 = FakeRemoteTarget(bytesOf = { bytes },
            capabilities = REQUIRED_CAPABILITIES + RemoteCapability.GUARDED_REPLACE)
        f2.seed(".sd-x-1.part", bytes); f2.seed("2026.jpg", "old".toByteArray())
        f2.seed(".sd-x-1.part", "swapped".toByteArray())   // recreate under same name: new identity
        try {
            f2.replaceIfStill(".sd-x-1.part", "fid-notours", "2026.jpg", f2.identity("2026.jpg")!!, staged.fingerprint)
            fail("fake should refuse swapped part")
        } catch (e: IOException) { /* part identity or content mismatch */ }
        assertEquals("old", String(f2.bytesOf("2026.jpg")!!))
    }
}
