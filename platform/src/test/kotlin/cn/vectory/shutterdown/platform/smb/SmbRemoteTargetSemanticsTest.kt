// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.smb

import cn.vectory.shutterdown.core.Digests
import cn.vectory.shutterdown.core.Fingerprint
import cn.vectory.shutterdown.core.RemoteAuthFaultIOException
import cn.vectory.shutterdown.core.RemoteCapability
import cn.vectory.shutterdown.core.RemoteNetworkFaultIOException
import cn.vectory.shutterdown.core.RemoteSharingConflictIOException
import cn.vectory.shutterdown.core.RemoteIdentity
import cn.vectory.shutterdown.core.RemotePartAbsentIOException
import cn.vectory.shutterdown.core.RemotePartOwnershipMismatchException
import cn.vectory.shutterdown.core.RemoteQuotaFaultIOException
import cn.vectory.shutterdown.core.RemoteShareOrPathFaultIOException
import cn.vectory.shutterdown.core.ReplaceResult
import cn.vectory.shutterdown.core.RenameResult
import cn.vectory.shutterdown.core.StagedJpeg
import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.common.SMBRuntimeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/** JVM-level semantics of the real-adapter mapping: error classification, parameter validation,
 *  handle discipline. No network: SMBJ objects are replaced by [FakeSmbShareSession]. */
class SmbRemoteTargetSemanticsTest {

    private val bytes = "jpeg-bytes-0123456789".toByteArray()
    private fun staged(payload: ByteArray = bytes) =
        StagedJpeg("staged.tmp", Digests.fingerprint(payload), "abcd1234")

    private fun target(session: FakeSmbShareSession = FakeSmbShareSession(), payload: ByteArray = bytes) =
        Pair(session, SmbRemoteTarget(session, { staged(payload).let { _ -> payload } }))

    // ---- capabilities ----

    @Test fun `default capabilities empty keeps upload closed until per-NAS PoC`() {
        val (_, t) = target()
        assertTrue(t.capabilities.isEmpty())
    }

    @Test fun `guarded replace is offered when passed as verified`() {
        val t = SmbRemoteTarget(FakeSmbShareSession(), { bytes },
            setOf(RemoteCapability.GUARDED_REPLACE, RemoteCapability.READ_BACK))
        assertEquals(setOf(RemoteCapability.GUARDED_REPLACE, RemoteCapability.READ_BACK), t.capabilities)
    }

    @Test fun `capabilities outside SUPPORTED_CAPABILITIES are still dropped`() {
        val t = SmbRemoteTarget(FakeSmbShareSession(), { bytes }, RemoteCapability.entries.toSet())
        assertEquals(SmbRemoteTarget.SUPPORTED_CAPABILITIES, t.capabilities)
    }

    // ---- createExclusiveAndWrite ----

    @Test fun `create writes flushes and takes identity from the creating handle`() {
        val (s, t) = target()
        val id = t.createExclusiveAndWrite(".sd-x-1.part", staged())
        assertTrue(id.fileId.startsWith("smb:vsn=12345678:idx="))
        assertTrue(bytes.contentEquals(s.files.getValue(".sd-x-1.part").bytes))
    }

    @Test fun `create on existing part maps collision to plain already-exists IOException`() {
        val (s, t) = target()
        s.seed(".sd-x-1.part", bytes)
        try { t.createExclusiveAndWrite(".sd-x-1.part", staged()); fail("expected IOException") }
        catch (e: IOException) { assertEquals("exclusive create: part already exists", e.message) }
        // untouched: never overwritten
        assertTrue(bytes.contentEquals(s.files.getValue(".sd-x-1.part").bytes))
    }

    @Test fun `create auth failure maps to RemoteAuthFaultIOException`() {
        val (s, t) = target()
        s.failNext(SmbOpenPurpose.CREATE_EXCLUSIVE, s.smbStatus(NtStatus.STATUS_LOGON_FAILURE))
        assertThrows<RemoteAuthFaultIOException> { t.createExclusiveAndWrite(".sd-x-1.part", staged()) }
    }

    @Test fun `create bad share maps to ShareOrPath and disk full to Quota`() {
        val (s, t) = target()
        s.failNext(SmbOpenPurpose.CREATE_EXCLUSIVE, s.smbStatus(NtStatus.STATUS_BAD_NETWORK_NAME))
        assertThrows<RemoteShareOrPathFaultIOException> { t.createExclusiveAndWrite(".sd-x-1.part", staged()) }
        s.failNext(SmbOpenPurpose.CREATE_EXCLUSIVE, s.smbStatus(NtStatus.STATUS_DISK_FULL))
        assertThrows<RemoteQuotaFaultIOException> { t.createExclusiveAndWrite(".sd-x-1.part", staged()) }
    }

    @Test fun `unmapped SMB status and transport failure map to network fault`() {
        val (s, t) = target()
        s.failNext(SmbOpenPurpose.CREATE_EXCLUSIVE, s.smbStatus(NtStatus.STATUS_SHARING_VIOLATION))
        assertThrows<RemoteSharingConflictIOException> { t.createExclusiveAndWrite(".sd-x-1.part", staged()) }
        s.failNext(SmbOpenPurpose.CREATE_EXCLUSIVE, SMBRuntimeException("transport died"))
        assertThrows<RemoteNetworkFaultIOException> { t.createExclusiveAndWrite(".sd-x-1.part", staged()) }
    }

    @Test fun `names with separators or traversal are rejected before any open`() {
        val (s, t) = target()
        for (bad in listOf("../x", "a/b", "a\\b", "", "a:b", "a\u0000b", ".", "..")) {
            try { t.identity(bad); fail("expected rejection for <$bad>") }
            catch (e: IllegalArgumentException) { /* expected */ }
        }
        assertTrue(s.files.isEmpty() && s.closedHandles.isEmpty())
    }

    // ---- readBack / identity ----

    @Test fun `readBack streams full content and returns digest`() {
        val (s, t) = target()
        s.seed("2026.jpg", bytes)
        assertEquals(Digests.fingerprint(bytes), t.readBack("2026.jpg"))
    }

    @Test fun `readBack absent returns null but path fault stays a fault`() {
        val (s, t) = target()
        assertNull(t.readBack("missing.jpg"))
        s.openFailureFor = { s.smbStatus(NtStatus.STATUS_OBJECT_PATH_NOT_FOUND) }
        assertThrows<RemoteShareOrPathFaultIOException> { t.readBack("missing.jpg") }
    }

    @Test fun `identity opens attributes-only and never reads content`() {
        val (s, t) = target()
        s.seed("2026.jpg", bytes)
        val id = t.identity("2026.jpg")!!
        assertEquals("smb:vsn=12345678:idx=%016x".format(s.indexNumbers.getValue("2026.jpg")), id.fileId)
        assertNull(t.identity("missing.jpg"))
    }

    // ---- renameNoReplace ----

    @Test fun `rename moves identity when target free and reports conflict when taken`() {
        val (s, t) = target()
        s.seed(".sd-x-1.part", bytes)
        assertEquals(RenameResult.DONE, t.renameNoReplace(".sd-x-1.part", "2026.jpg", t.identity(".sd-x-1.part")!!.fileId, t.readBack(".sd-x-1.part")!!))
        assertTrue(bytes.contentEquals(s.files.getValue("2026.jpg").bytes))
        s.seed("other.part", "zz".toByteArray())
        assertEquals(RenameResult.TARGET_EXISTS, t.renameNoReplace("other.part", "2026.jpg", t.identity("other.part")!!.fileId, t.readBack("other.part")!!))
        assertTrue(bytes.contentEquals(s.files.getValue("2026.jpg").bytes))          // target untouched
        assertTrue("zz".toByteArray().contentEquals(s.files.getValue("other.part").bytes))  // source untouched
    }

    @Test fun `rename of missing source is a ShareOrPath fault`() {
        val (s, t) = target()
        assertThrows<RemoteShareOrPathFaultIOException> { t.renameNoReplace("gone.part", "2026.jpg", "absent", Digests.fingerprint(bytes)) }
    }

    // ---- directory semantics (2026-11-05 root-cause regression: rename must resolve share-root-relative) ----

    /** 工作目录 sub：create 落 sub\，commit rename 也必须落 sub\ 而不是共享根（修复前 DiskShareSession
     *  把裸名传 FileRenameInformation(RootDirectory=0)，服务器按共享根解析 → .part 被移到根）。 */
    @Test fun `with a working directory the commit rename stays inside that directory`() {
        val s = FakeSmbShareSession(directory = "sub")
        val t = SmbRemoteTarget(s, { bytes })
        t.createExclusiveAndWrite(".sd-x-1.part", staged())
        assertTrue("sub\\.sd-x-1.part" in s.files)
        assertEquals(RenameResult.DONE, t.renameNoReplace(".sd-x-1.part", "2026.jpg", t.identity(".sd-x-1.part")!!.fileId, t.readBack(".sd-x-1.part")!!))
        assertTrue("commit must land at sub\\2026.jpg", "sub\\2026.jpg" in s.files)
        assertTrue("commit must NOT land at the share root", "2026.jpg" !in s.files)
        assertTrue(".sd-x-1.part" !in s.files && "sub\\.sd-x-1.part" !in s.files)
    }

    /** 目录语义下身份/读回仍走工作目录（键 = dirPrefix+name）。 */
    @Test fun `identity and readBack resolve under the working directory`() {
        val s = FakeSmbShareSession(directory = "sub")
        val t = SmbRemoteTarget(s, { bytes })
        t.createExclusiveAndWrite(".sd-x-1.part", staged())
        assertEquals(Digests.fingerprint(bytes), t.readBack(".sd-x-1.part"))
        assertEquals(t.identity(".sd-x-1.part")!!.fileId,
            "smb:vsn=12345678:idx=%016x".format(s.indexNumbers.getValue("sub\\.sd-x-1.part")))
        assertNull(t.identity("2026.jpg"))
    }

    // ---- replaceIfStill (atomic replace-rename protocol) ----

    private fun guardedTarget(session: FakeSmbShareSession = FakeSmbShareSession()) =
        SmbRemoteTarget(session, { bytes }, RemoteCapability.entries.toSet())

    /** Standard guarded-replace setup: part holding [partPayload], old target [oldTarget],
     *  expected identities for both. Returns (session, target, partFileId, expectedTargetIdentity). */
    private class Guarded(val s: FakeSmbShareSession, val t: SmbRemoteTarget,
                          val partId: RemoteIdentity, val targetId: RemoteIdentity,
                          val fp: Fingerprint)

    private fun guarded(partPayload: ByteArray = bytes, oldTarget: ByteArray = "old-content".toByteArray()): Guarded {
        val s = FakeSmbShareSession()
        val t = guardedTarget(s)
        s.seed(".sd-x-1.part", partPayload)
        s.seed("2026.jpg", oldTarget)
        return Guarded(s, t, t.identity(".sd-x-1.part")!!, t.identity("2026.jpg")!!,
            Digests.fingerprint(partPayload))
    }

    @Test fun `replaceIfStill without GUARDED_REPLACE is unsupported and touches nothing`() {
        val (s, t) = target()
        s.seed(".sd-x-1.part", bytes); s.seed("2026.jpg", "old".toByteArray())
        assertEquals(ReplaceResult.UNSUPPORTED, t.replaceIfStill(".sd-x-1.part", t.identity(".sd-x-1.part")!!.fileId,
            "2026.jpg", t.identity("2026.jpg")!!, staged().fingerprint))
        assertTrue(s.files.containsKey(".sd-x-1.part"))
        assertTrue("old".toByteArray().contentEquals(s.files.getValue("2026.jpg").bytes))
    }

    @Test fun `replaceIfStill atomically commits the part object onto a matching target`() {
        val g = guarded(oldTarget = "old-content-much-longer-than-part".toByteArray())
        assertEquals(ReplaceResult.REPLACED, g.t.replaceIfStill(".sd-x-1.part", g.partId.fileId,
            "2026.jpg", g.targetId, g.fp))
        assertTrue(bytes.contentEquals(g.s.files.getValue("2026.jpg").bytes))            // new content
        assertTrue(".sd-x-1.part" !in g.s.files)                                        // name consumed by the commit
        // the final object IS the former part object: same index number, part id == final id
        assertEquals(g.partId.fileId.substringAfter("idx="),
            g.t.identity("2026.jpg")!!.fileId.substringAfter("idx="))
    }

    @Test fun `replaceIfStill refuses a part whose object was swapped since upload`() {
        val g = guarded()
        // another client deletes and re-creates the same part NAME with different content
        g.s.files.remove(".sd-x-1.part"); g.s.indexNumbers.remove(".sd-x-1.part")
        g.s.seed(".sd-x-1.part", "attacker-bytes".toByteArray())
        try {
            g.t.replaceIfStill(".sd-x-1.part", g.partId.fileId, "2026.jpg", g.targetId, g.fp)
            fail("expected part identity mismatch")
        } catch (e: IOException) { assertEquals("guarded replace: part identity mismatch", e.message) }
        assertTrue("old-content".toByteArray().contentEquals(g.s.files.getValue("2026.jpg").bytes))
    }

    @Test fun `replaceIfStill refuses a part whose content differs from the staged fingerprint`() {
        val g = guarded()
        // SAME object id (content rewritten in place via seed would re-index; simulate by direct map edit)
        g.s.files.getValue(".sd-x-1.part").bytes = "half-flipped-content".toByteArray()
        try {
            g.t.replaceIfStill(".sd-x-1.part", g.partId.fileId, "2026.jpg", g.targetId, g.fp)
            fail("expected part content mismatch")
        } catch (e: IOException) { assertEquals("guarded replace: part content mismatch", e.message) }
        assertTrue("old-content".toByteArray().contentEquals(g.s.files.getValue("2026.jpg").bytes))
    }

    @Test fun `replaceIfStill refuses a target changed in the decision window and touches nothing`() {
        val g = guarded()
        g.s.files.remove("2026.jpg"); g.s.indexNumbers.remove("2026.jpg")
        g.s.seed("2026.jpg", "someone-else-edited".toByteArray())   // new index number ⇒ new identity
        assertEquals(ReplaceResult.TARGET_CHANGED,
            g.t.replaceIfStill(".sd-x-1.part", g.partId.fileId, "2026.jpg", g.targetId, g.fp))
        assertTrue("someone-else-edited".toByteArray().contentEquals(g.s.files.getValue("2026.jpg").bytes))
        assertTrue(g.s.files.containsKey(".sd-x-1.part"))           // part retained for retry/review
    }

    @Test fun `replaceIfStill maps an absent target to TARGET_CHANGED`() {
        val g = guarded()
        g.s.files.remove("2026.jpg"); g.s.indexNumbers.remove("2026.jpg")
        assertEquals(ReplaceResult.TARGET_CHANGED,
            g.t.replaceIfStill(".sd-x-1.part", g.partId.fileId, "2026.jpg", g.targetId, g.fp))
    }

    @Test fun `replaceIfStill maps an absent part to TARGET_CHANGED (vanished upstream)`() {
        val g = guarded()
        g.s.files.remove(".sd-x-1.part"); g.s.indexNumbers.remove(".sd-x-1.part")
        assertEquals(ReplaceResult.TARGET_CHANGED,
            g.t.replaceIfStill(".sd-x-1.part", g.partId.fileId, "2026.jpg", g.targetId, g.fp))
        assertTrue("old-content".toByteArray().contentEquals(g.s.files.getValue("2026.jpg").bytes))
    }

    @Test fun `a commit-open failure leaves the old target intact and the part in place`() {
        val g = guarded()
        // the single READ_DELETE open (verify + commit on one handle) fails before any mutation
        g.s.failNext(SmbOpenPurpose.READ_DELETE, g.s.smbStatus(NtStatus.STATUS_SHARING_VIOLATION))
        assertThrows<RemoteSharingConflictIOException> {
            g.t.replaceIfStill(".sd-x-1.part", g.partId.fileId, "2026.jpg", g.targetId, g.fp)
        }
        assertTrue("old-content".toByteArray().contentEquals(g.s.files.getValue("2026.jpg").bytes))  // never truncated
        assertTrue(g.s.files.containsKey(".sd-x-1.part"))                                          // retryable
    }

    @Test fun `a SET_INFO rename that committed but lost its ACK never leaves a half-written target`() {
        val g = guarded()
        g.s.loseRenameReplaceAck = true          // rename reached the server, the ACK was lost
        try {
            g.t.replaceIfStill(".sd-x-1.part", g.partId.fileId, "2026.jpg", g.targetId, g.fp)
            fail("expected the lost-ACK error to surface")
        } catch (e: IOException) {
            assertEquals("SMB RENAME failed", e.message)
            assertEquals("replace ack lost (rename committed server-side)", e.cause?.message)
        }
        // honest recovery semantics: the target was ALREADY overwritten — with the COMPLETE staged bytes
        // (the single atomic rename never half-writes), the part name is consumed, and the caller-side
        // RENAME_ISSUED recovery re-proves ownership by final fileId == part fileId + content.
        assertTrue(bytes.contentEquals(g.s.files.getValue("2026.jpg").bytes))
        assertTrue(".sd-x-1.part" !in g.s.files)
        assertEquals(g.partId.fileId.substringAfter("idx="),
            g.t.identity("2026.jpg")!!.fileId.substringAfter("idx="))
    }

    @Test fun `a post-commit proof failure keeps the committed bytes but never reports REPLACED`() {
        val g = guarded()
        // after the atomic rename, another client rewrites the final object before our read-back
        g.s.onOpened = { name, purpose ->
            if (name == "2026.jpg" && purpose == SmbOpenPurpose.OPEN_READ) {
                g.s.files.getValue("2026.jpg").bytes = "rewritten-after-commit".toByteArray()
            }
        }
        try {
            g.t.replaceIfStill(".sd-x-1.part", g.partId.fileId, "2026.jpg", g.targetId, g.fp)
            fail("expected post-commit proof mismatch")
        } catch (e: IOException) { assertEquals("guarded replace: post-commit content mismatch", e.message) }
    }

    @Test fun `a post-commit rename-away of the final object still proves out on the open handle`() {
        val g = guarded()
        g.s.onOpened = { name, purpose ->
            if (name == "2026.jpg" && purpose == SmbOpenPurpose.OPEN_READ) {
                g.s.renameRaw("2026.jpg", "moved-away.jpg")
            }
        }
        // REAL handle semantics + SUCCESS CONTRACT (proof bound to the opened object — design premise,
        // same as the adjudicated residual window): the proof open RESOLVED on the final
        // object, then a third party renamed that object away. A real SMB handle binds the object it
        // opened, so id and hash still match and the call returns REPLACED — even though the final
        // PATH no longer holds our object. REPLACED is TERMINAL success: the caller (UploadCommitter)
        // receipts and archives immediately; no later path-based recovery runs for it. What REPLACED
        // attests is the OBJECT open at proof time — and that object is provably ours:
        val partIdx = g.partId.fileId.substringAfter("idx=")
        assertEquals(ReplaceResult.REPLACED,
            g.t.replaceIfStill(".sd-x-1.part", g.partId.fileId, "2026.jpg", g.targetId, g.fp))
        // the committed (ours) object lives on under the new name — its identity IS the part identity
        assertEquals(partIdx, g.t.identity("moved-away.jpg")!!.fileId.substringAfter("idx="))
        assertTrue(bytes.contentEquals(g.s.files.getValue("moved-away.jpg").bytes))
        assertTrue("2026.jpg" !in g.s.files)   // the final name is free again
    }

    @Test fun `adjudicated residual window - target rewrite between guard and commit is overwritten`() {
        val g = guarded()
        // ADJUDICATED RESIDUAL WINDOW (2026-11-03), now injected at the TRUE
        // post-Guard-2/pre-commit seam (FakeSmbShareSession.onBeforeRenameReplace — onOpened fires
        // BEFORE Guard 1 and cannot demonstrate this window). Guard 2 already re-read the target;
        // before the atomic rename lands, a third party rewrites the TARGET in place. That write is
        // NOT blocked: write exclusion protects the PART (see the in-place-mutation test below), and
        // the target-side window is exactly what the ruling ACCEPTED as a design premise. The
        // unconfirmed new version IS overwritten by our commit; this test asserts only that the
        // final state is the complete decided content — never a half-write.
        g.s.onBeforeRenameReplace = { newName ->
            check(newName == "2026.jpg")
            g.s.thirdPartyWrite("2026.jpg", "raced-write-on-target".toByteArray())
        }
        assertEquals(ReplaceResult.REPLACED, g.t.replaceIfStill(".sd-x-1.part", g.partId.fileId,
            "2026.jpg", g.targetId, g.fp))
        assertTrue(bytes.contentEquals(g.s.files.getValue("2026.jpg").bytes))   // final state = full decided content
    }

    @Test fun `in-place mutation of the verified part between guard and commit is blocked by write exclusion`() {
        val g = guarded()
        // After Guard 1 (id + SHA-256 verified on the READ_DELETE handle) and before
        // the commit rename, a third party tries to mutate the part object IN PLACE. The verify+commit
        // handle is opened WITHOUT FILE_SHARE_WRITE (DiskShareSession.shareAccessOf), so the server
        // rejects the concurrent write with STATUS_SHARING_VIOLATION — the verified object cannot be
        // swapped underneath the commit, and the attacker's bytes can NEVER replace the old target.
        var violation: SMBApiException? = null
        g.s.onBeforeRenameReplace = { _ ->
            violation = runCatching { g.s.thirdPartyWrite(".sd-x-1.part", "mutated-in-place".toByteArray()) }
                .exceptionOrNull() as? SMBApiException
        }
        assertEquals(ReplaceResult.REPLACED, g.t.replaceIfStill(".sd-x-1.part", g.partId.fileId,
            "2026.jpg", g.targetId, g.fp))
        assertEquals(NtStatus.STATUS_SHARING_VIOLATION, violation!!.status)   // the write was REJECTED
        assertTrue(bytes.contentEquals(g.s.files.getValue("2026.jpg").bytes))  // verified bytes committed
        assertTrue(".sd-x-1.part" !in g.s.files)                              // name consumed by OUR commit
        assertTrue(g.s.files.values.none { "mutated-in-place".toByteArray().contentEquals(it.bytes) })
    }

    @Test fun `verify and commit open write-excluding share modes`() {
        // Regression: the single verify+commit handle (READ_DELETE) and the post-commit proof /
        // read-back / preview open (OPEN_READ) must EXCLUDE FILE_SHARE_WRITE — that share mode is what
        // makes the in-place-mutation rejection above real on a live server (DiskShareSession).
        assertEquals(setOf(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_DELETE),
            DiskShareSession.shareAccessOf(SmbOpenPurpose.READ_DELETE))
        assertEquals(setOf(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_DELETE),
            DiskShareSession.shareAccessOf(SmbOpenPurpose.OPEN_READ))
        for (p in listOf(SmbOpenPurpose.CREATE_EXCLUSIVE, SmbOpenPurpose.OPEN_ATTRIBUTES, SmbOpenPurpose.OPEN_DELETE)) {
            assertEquals(setOf(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE,
                SMB2ShareAccess.FILE_SHARE_DELETE), DiskShareSession.shareAccessOf(p))
        }
    }

    @Test fun `part name swapped after open - handle commits the verified original object, not the attacker's`() {
        val g = guarded()
        // The OLD test hooked onOpened and remove+seed'd the part — the original
        // Entry then had NO mapping left, useOpen reported NOT_FOUND and the verification block never
        // ran, so a passing "TARGET_CHANGED is acceptable" assertion proved nothing. Real swap: the
        // attacker RENAMES our object away (it stays ALIVE under the alias — a live handle still owns
        // it) and re-creates the part NAME with attacker bytes. The open handle binds the ORIGINAL
        // object: identity + content verify, and the commit renames THAT object onto the target.
        g.s.onOpened = { name, purpose ->
            if (name == ".sd-x-1.part" && purpose == SmbOpenPurpose.READ_DELETE) {
                g.s.renameRaw(".sd-x-1.part", "attacker-held.part")
                g.s.seed(".sd-x-1.part", "attacker-part-bytes".toByteArray())
            }
        }
        assertEquals(ReplaceResult.REPLACED, g.t.replaceIfStill(".sd-x-1.part", g.partId.fileId,
            "2026.jpg", g.targetId, g.fp))
        // the committed object is the VERIFIED original: our bytes, our identity, on the target
        assertTrue(bytes.contentEquals(g.s.files.getValue("2026.jpg").bytes))
        assertEquals(g.partId.fileId.substringAfter("idx="),
            g.t.identity("2026.jpg")!!.fileId.substringAfter("idx="))
        // the attacker's object stays behind on the part NAME — untouched, never promoted
        assertTrue("attacker-part-bytes".toByteArray().contentEquals(g.s.files.getValue(".sd-x-1.part").bytes))
        assertTrue("attacker-held.part" !in g.s.files)   // the alias was consumed by our own rename
    }

    // ---- deleteOwnPart ----

    @Test fun `deleteOwnPart deletes only on exact fileId match`() {
        val (s, t) = target()
        s.seed(".sd-x-1.part", bytes)
        val id = t.identity(".sd-x-1.part")!!
        t.deleteOwnPart(".sd-x-1.part", id.fileId)
        assertTrue(".sd-x-1.part" !in s.files)
    }

    @Test fun `deleteOwnPart refuses a file whose identity differs`() {
        val (s, t) = target()
        s.seed(".sd-x-1.part", bytes)
        try { t.deleteOwnPart(".sd-x-1.part", "smb:vsn=12345678:idx=deadbeefdeadbeef"); fail("expected refusal") }
        catch (e: RemotePartOwnershipMismatchException) {
            assertEquals("not our part file", e.message)
            assertTrue("dedicated mismatch type stays an IllegalStateException for callers", IllegalStateException::class.java.isInstance(e))
        }
        assertTrue(s.files.containsKey(".sd-x-1.part"))   // nothing deleted
    }

    // 2026-11-03：确切的"名称不存在"必须以专用类型向上报告——队列侧只有这个
    // 类型可以当作"part 已不在"，路径/共享故障不可以（见下个用例）。
    @Test fun `deleteOwnPart of an absent part is the dedicated PartAbsent fault`() {
        val (_, t) = target()
        assertThrows<RemotePartAbsentIOException> { t.deleteOwnPart("gone.part", "smb:x") }
    }

    @Test fun `deleteOwnPart of an unreachable share or parent path stays a path fault`() {
        val s = FakeSmbShareSession()
        s.faultOnOpen[SmbOpenPurpose.OPEN_DELETE] = ArrayDeque(listOf(
            s.smbStatus(NtStatus.STATUS_OBJECT_PATH_NOT_FOUND), s.smbStatus(NtStatus.STATUS_BAD_NETWORK_NAME)))
        val t = SmbRemoteTarget(s, { bytes })
        assertThrows<RemoteShareOrPathFaultIOException> { t.deleteOwnPart(".sd-x-1.part", "smb:x") }
        assertThrows<RemoteShareOrPathFaultIOException> { t.deleteOwnPart(".sd-x-1.part", "smb:x") }
    }

    private inline fun <reified T : Throwable> assertThrows(block: () -> Unit) {
        try { block(); fail("expected ${T::class.simpleName}") }
        catch (e: Throwable) { if (e !is T) throw e }
    }
    @Test fun `ordinary rename refuses an in-place rewrite with the same id and length`() {
        val (s, target) = target()
        val part = ".sd-proof-1.part"
        val id = target.createExclusiveAndWrite(part, staged()).fileId
        val digest = target.readBack(part)!!
        s.thirdPartyWrite(part, bytes.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() })
        assertEquals(id, target.identity(part)?.fileId)
        assertThrows<java.io.IOException> { target.renameNoReplace(part, "proof.jpg", id, digest) }
        assertNull(target.identity("proof.jpg"))
        assertTrue(s.files.containsKey(part))
    }

    @Test fun `recovery proof cannot combine the old identity with identical bytes of a different object`() {
        val (s, target) = target()
        val name = "proof.jpg"
        s.seed(name, bytes)
        val old = target.identity(name)!!
        s.seed(name, bytes)
        assertEquals(Digests.fingerprint(bytes), target.readBack(name))
        assertFalse(target.proveIdentityAndFingerprint(name, old.fileId, Digests.fingerprint(bytes)))
    }

}
