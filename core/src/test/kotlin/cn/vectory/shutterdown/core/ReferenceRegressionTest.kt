// SPDX-License-Identifier: GPL-3.0-only
// Repository reference regressions converted to JUnit; doubles stay test-only, not Android/NAS proof.
package cn.vectory.shutterdown.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import org.junit.Test
import org.junit.Assert.assertTrue

private fun expect(label: String, ok: Boolean) = assertTrue(label, ok)

private val T0: Instant = Instant.parse("2026-10-31T02:00:00Z")
private const val SEC = "2024:03:05 07:08:09"
private fun resolved(dto: String?, sub: String? = null, off: String? = null) =
    CaptureTimeParser.resolve(RawCaptureTags(dto, sub, off), null, T0)
private fun ct(dto: String, sub: String? = null, off: String? = null) =
    (resolved(dto, sub, off) as CaptureTimeResult.Resolved).time

class ReferenceRegressionTest {
    @Test fun captureTime() = captureTimeChecks()
    @Test fun retention() = retentionChecks()
    @Test fun cleanup() = cleanupChecks()
    @Test fun digest() = digestChecks()
    @Test fun journal() = journalChecks()
    @Test fun upload() = uploadChecks()
    @Test fun renderingContract() = contractChecks()
    @Test fun uiLock() = lockChecks()
    @Test fun journalUnknownAndLegacyPathsAreNeverClaimedByEqualHash() {
        val digest = FileDigest("same", 3)
        for (state in listOf(JournalState.STAGING, JournalState.STAGED_FSYNCED, JournalState.PUBLISHED,
            JournalState.V2_STAGING, JournalState.V2_PUBLISH_INTENT)) {
            val files = FakeFiles().apply { this.files["temp"] = digest; this.files["new"] = digest }
            val catalog = FakeCatalog(CommitMode.NORMAL)
            val entry = JournalEntry("j", "p1", 1, "temp", "new", null, digest, state)
            catalog.saveJournal(entry)
            ProcessedVersionWriter(files, catalog).recover()
            expect("unknown new retained: $state", files.files["new"] == digest)
            expect("unknown journal retained: $state", catalog.journals["j"]?.state == state)
            expect("unknown temp retained unless explicitly owned: $state", state.ownsTemp || files.files["temp"] == digest)
        }
        for (state in listOf(JournalState.V2_TEMP_OWNED, JournalState.V2_STAGED_FSYNCED, JournalState.V2_NEW_OWNED, JournalState.V2_PUBLISHED)) {
            val files = FakeFiles().apply { this.files["temp"] = digest; this.files["new"] = digest }
            val catalog = FakeCatalog(CommitMode.NORMAL)
            catalog.saveJournal(JournalEntry("j", "p1", 1, "temp", "new", null, digest, state))
            ProcessedVersionWriter(files, catalog).recover()
            expect("only owned temp removed: $state", "temp" !in files.files)
            expect("unattempted target canary untouched: $state", ("new" !in files.files) == state.ownsNew)
            expect("proven discard terminal: $state", catalog.journals["j"]?.state == JournalState.ABORTED)
        }
    }
    @Test fun journalOwnedTransitionResponseLossRereadsDurablePhase() {
        for (state in listOf(JournalState.V2_TEMP_OWNED, JournalState.V2_NEW_OWNED, JournalState.V2_PUBLISHED)) {
            val files = FakeFiles().apply { this.files["old-asset"] = FileDigest("old", 1) }
            val catalog = FakeCatalog(CommitMode.NORMAL).apply { throwAfterAdvance = state }
            val result = ProcessedVersionWriter(files, catalog).save(Lease("p1", "EDIT", "l", 1), { it.write(1) }) { true }
            expect("lost owned response fails without deleting current: $state", result == SaveResult.FAILED && files.files.keys == setOf("old-asset"))
            expect("durable owned rollback terminal: $state", catalog.journals.values.single().state == JournalState.ABORTED)
        }
    }
}

private fun captureTimeChecks() {
    val r = ct(SEC, "5", "+08:00")
    expect("stem: MM month, mm minute, HH 24h", CaptureTimeParser.nameStem(r) == "2024-03-05 070809")
    expect("subsec '5' = 0.5 s and '05' < '5'", r.subSecond?.nanos == 500_000_000 && SubSecond("05") < SubSecond("5"))
    val pm = ct("2024:03:05 19:08:09")
    expect("no offset stays unknown, 24h stem", pm.offset == null && CaptureTimeParser.nameStem(pm) == "2024-03-05 190809")
    val badOff = ct(SEC, null, "+25:00")
    expect("invalid offset -> warning, not invented", badOff.offset == null && badOff.warnings.isNotEmpty())
    for (bad in listOf("0000:00:00 00:00:00", "2023:02:29 10:00:00", "2024:03:05 07:08:60", "2024:03:05 24:00:00", "2024-03-05 07:08:09"))
        expect("needs user time: '$bad'", resolved(bad) is CaptureTimeResult.NeedsUserTime)
    val fb = CaptureTimeParser.resolve(RawCaptureTags(null, null, null, "2024:01:02 03:04:05"), Instant.EPOCH, T0)
    expect("digitized is only a candidate", fb is CaptureTimeResult.NeedsUserTime &&
        fb.candidates.first().source == TimeSource.EXIF_DATE_TIME_DIGITIZED)
}

private fun retentionChecks() {
    val up = Instant.parse("2026-10-01T00:00:00Z")
    fun v(now: Instant, from: Instant? = up, leased: Boolean = false) =
        retentionVerdict(ArchivedEntry("p", LibraryState.ARCHIVED, true, from, leased), now, null)
    expect("verified upload expires immediately", v(up) == RetentionVerdict.Expired)
    expect("unknown success time never auto-expires", v(up.plus(Duration.ofDays(365)), from = null) is RetentionVerdict.Keep)
    expect("negative age skipped", v(up.minusSeconds(1)) is RetentionVerdict.SkipClockSuspect)
    expect("leased photo kept", v(up.plus(Duration.ofDays(1)), leased = true) is RetentionVerdict.Keep)
    expect("backwards wall clock flagged", clockSuspect(ClockObservation(up, 0, "b1"),
        ClockObservation(up.minus(Duration.ofHours(1)), 1_000, "b1")) != null)
}

private class FakeCleanup(private val claimable: Boolean, var failOnce: CleanupStep?) : CleanupPort {
    val ran = ArrayList<CleanupStep>()
    private var pending: MutableSet<CleanupStep>? = null
    override fun claim(photoId: String, now: Instant): Boolean {
        if (claimable && pending == null) pending = LinkedHashSet(CleanupStep.entries.reversed())  // hostile order
        return claimable
    }
    override fun pendingSteps(photoId: String): Set<CleanupStep> = pending.orEmpty()
    override fun run(photoId: String, step: CleanupStep) {
        if (failOnce == step) { failOnce = null; throw IOException("busy") }
        ran += step
    }
    override fun markDone(photoId: String, step: CleanupStep) { pending?.remove(step) }
    override fun recordFailure(photoId: String, step: CleanupStep, error: String) {}
}

private fun cleanupChecks() {
    val lost = FakeCleanup(claimable = false, failOnce = null)
    expect("claim lost (e.g. restore won): no step runs", !cleanupOne(lost, "p", T0) && lost.ran.isEmpty())
    val port = FakeCleanup(claimable = true, failOnce = CleanupStep.PROCESSED)
    val first = cleanupOne(port, "p", T0)
    expect("failure stops before later steps; DB_ROWS not reached", !first && port.ran == listOf(CleanupStep.THUMBNAIL, CleanupStep.CACHE))
    expect("retry resumes in fixed order, DB_ROWS last", cleanupOne(port, "p", T0) && port.ran == CleanupStep.entries.toList())
}

private fun digestChecks() {
    val a = "plumless".toByteArray(Charsets.US_ASCII)
    val b = "buckeroo".toByteArray(Charsets.US_ASCII)
    expect("CRC32 collides (so it is naming only)", Digests.crc32Hex(a) == "4ddb0c25" && Digests.crc32Hex(b) == "4ddb0c25")
    expect("SHA-256 + length tells them apart", Digests.fingerprint(a) != Digests.fingerprint(b))
    expect("CRC name appended once to planned stem",
        UploadCommitter.crcName("2024-03-05 070809-1.jpg", "0000abcd") == "2024-03-05 070809-1-0000abcd.jpg")
}

// ---------------------------------------------------------------- asset journal fakes

private class FakeFiles : PrivateFilesPort {
    val files = HashMap<String, FileDigest>()
    var failDeleteOf: String? = null
    private var n = 0
    override fun newTempName() = "tmp-${n++}"
    override fun writeAndSync(tempName: String, writer: (OutputStream) -> Unit, onCreated: () -> Unit): FileDigest {
        if (tempName in files) throw FileAlreadyExistsException(tempName)
        files[tempName] = FileDigest("empty", 0); onCreated()
        val fp = Digests.fingerprint(ByteArrayOutputStream().also(writer).toByteArray())
        return FileDigest(fp.sha256, fp.length).also { files[tempName] = it }
    }
    override fun publishNoReplace(tempName: String, assetId: String, expected: FileDigest, onCreated: () -> Unit) {
        if (assetId in files) throw FileAlreadyExistsException(assetId)
        files[assetId] = FileDigest("empty", 0); onCreated()
        files[assetId] = files[tempName] ?: throw IOException("temp missing")
        check(files[assetId] == expected)
    }
    override fun digestOf(name: String) = files[name]
    override fun deleteIfExists(name: String) { if (name == failDeleteOf) throw IOException("busy"); files.remove(name) }
}

private enum class CommitMode { NORMAL, THROW_AFTER_COMMIT, LOSE_CAS }

private class FakeCatalog(val mode: CommitMode, current: String = "old-asset") : CatalogPort {
    val journals = LinkedHashMap<String, JournalEntry>()
    val pointer = hashMapOf<String, String?>("p1" to current)
    val originals = setOf("orig-asset")
    var throwAfterAdvance: JournalState? = null
    override fun saveJournal(e: JournalEntry) { journals[e.id] = e }
    override fun advanceJournal(expected: JournalEntry, next: JournalEntry): Boolean {
        if (journals[expected.id] != expected) return false
        journals[expected.id] = next
        if (next.state == throwAfterAdvance) throw IOException("durable transition response lost")
        return true
    }
    override fun safeToDeleteUncommitted(e: JournalEntry) = e.newAssetId !in originals && e.newAssetId !in pointer.values &&
        journals.values.none { it.id != e.id && it.state !in setOf(JournalState.DONE, JournalState.ABORTED) &&
            (it.newAssetId == e.newAssetId || it.oldAssetId == e.newAssetId || it.tempName == e.tempName) }
    override fun openJournals() = journals.values.filter { it.state != JournalState.DONE && it.state != JournalState.ABORTED }
    override fun currentProcessed(photoId: String) = pointer[photoId]
    override fun safeToDeleteOldProcessed(assetId: String) = assetId !in originals && assetId !in pointer.values
    override fun commitProcessedPointer(e: JournalEntry, lease: Lease): Boolean {
        if (mode == CommitMode.LOSE_CAS || pointer[e.photoId] != e.oldAssetId) return false   // revision/pointer moved
        pointer[e.photoId] = e.newAssetId
        journals[e.id] = e.copy(state = JournalState.V2_DB_COMMITTED)
        if (mode == CommitMode.THROW_AFTER_COMMIT) throw IOException("connection reset after commit")
        return true
    }
    override fun leaseStillHeld(lease: Lease) = true
}

private fun journalChecks() {
    val lease = Lease("p1", "EDIT", "edit-1", 1)
    val render: (OutputStream) -> Unit = { it.write("processed".toByteArray()) }
    fun setup(mode: CommitMode) = FakeFiles().apply { files["old-asset"] = FileDigest("0", 1) } to FakeCatalog(mode)

    run {
        val (files, cat) = setup(CommitMode.NORMAL)
        files.failDeleteOf = "old-asset"
        val w = ProcessedVersionWriter(files, cat)
        val r = w.save(lease, render) { true }
        val newId = cat.pointer["p1"]
        expect("old delete fails after commit: new kept, journal DB_COMMITTED", r == SaveResult.SAVED_OLD_CLEANUP_PENDING &&
            newId != "old-asset" && newId in files.files && cat.journals.values.single().state == JournalState.V2_DB_COMMITTED)
        files.failDeleteOf = null
        w.recover()
        expect("recover finishes old cleanup only", "old-asset" !in files.files && newId in files.files &&
            cat.journals.values.single().state == JournalState.DONE)
    }
    run {
        val (files, cat) = setup(CommitMode.THROW_AFTER_COMMIT)
        val r = ProcessedVersionWriter(files, cat).save(lease, render) { true }
        expect("commit threw but did commit: treated as committed, new kept", r == SaveResult.SAVED &&
            cat.pointer["p1"] in files.files && files.files.keys == setOf(cat.pointer["p1"]))
    }
    run {
        val (files, cat) = setup(CommitMode.LOSE_CAS)
        val r = ProcessedVersionWriter(files, cat).save(lease, render) { true }
        expect("lost CAS: new asset discarded, old pointer and file kept", r == SaveResult.REJECTED &&
            cat.pointer["p1"] == "old-asset" && files.files.keys == setOf("old-asset") &&
            cat.journals.values.single().state == JournalState.ABORTED)
    }
    run {
        val fs = FakeFiles()
        fs.files["orig-asset"] = FileDigest("1", 1)
        val cat = FakeCatalog(CommitMode.NORMAL, current = "orig-asset")     // corrupt row: pointer names an original
        val r = ProcessedVersionWriter(fs, cat).save(lease, render) { true }
        expect("an original is never deleted as 'old processed' and unproven cleanup remains journaled",
            r == SaveResult.SAVED_OLD_CLEANUP_PENDING && "orig-asset" in fs.files && cat.journals.values.single().state == JournalState.V2_DB_COMMITTED)
    }
}

// ---------------------------------------------------------------- upload fakes

/** In-memory "share" test double: not an SMB model. fileId survives rename, as STABLE_FILE_ID promises. */
private class FakeShare(override val capabilities: Set<RemoteCapability> = REQUIRED_CAPABILITIES) : RemoteTargetPort {
    data class Entry(val fileId: String, val fp: Fingerprint)
    val files = HashMap<String, Entry>()
    var loseRenameAck = false
    var loseReplaceAck = false
    /** Simulates a third party rewriting the part content between verification and the commit guards. */
    var flipPartContentInCommit = false
    /** Simulates the final object being renamed AWAY after the post-commit proof open resolved
     *  (proof passes on the handle's object — success contract; the path no longer holds it). */
    var renameFinalAwayInProof = false
    var cancelOnWrite = false
    var writes = 0
    private var n = 0
    var loseCreateResponse = false
    /** Emulates a weak identity (e.g. SMB indexNumber+size+lwt): content changes leave identity equal. */
    var identityIgnoresContent = false
    override fun createExclusiveAndWrite(partName: String, staged: StagedJpeg): RemoteIdentity {
        if (cancelOnWrite) throw CancellationException("job cancelled")
        if (partName in files) throw FileAlreadyExistsException(partName)
        writes++; files[partName] = Entry("fid-${n++}", staged.fingerprint)
        if (loseCreateResponse) { loseCreateResponse = false; throw IOException("create response lost") }
        return requireNotNull(identity(partName))                       // stands for "queried on the creating handle"
    }
    override fun readBack(name: String) = files[name]?.fp
    override fun identity(name: String) = files[name]?.let {
        if (identityIgnoresContent) RemoteIdentity(it.fileId, it.fileId) else RemoteIdentity(it.fileId, it.fileId + "/" + it.fp.sha256.take(8))
    }
    override fun proveIdentityAndFingerprint(name: String, fileId: String, fingerprint: Fingerprint): Boolean =
        files[name] == Entry(fileId, fingerprint)

    override fun renameNoReplace(from: String, to: String, expectedPartFileId: String, fingerprint: Fingerprint): RenameResult {
        if (!proveIdentityAndFingerprint(from, expectedPartFileId, fingerprint)) throw IOException("part proof failed")
        if (to in files) return RenameResult.TARGET_EXISTS
        files[to] = files.remove(from) ?: throw IOException("part missing")
        if (loseRenameAck) { loseRenameAck = false; throw IOException("ack lost") }     // done remotely, unknown locally
        return RenameResult.DONE
    }
    override fun replaceIfStill(part: String, expectedPartFileId: String, target: String, expected: RemoteIdentity,
        stagedFingerprint: Fingerprint): ReplaceResult {
        if (RemoteCapability.GUARDED_REPLACE !in capabilities) return ReplaceResult.UNSUPPORTED
        if (flipPartContentInCommit) {
            flipPartContentInCommit = false
            files[part] = files.getValue(part).let { it.copy(fp = Fingerprint("b".repeat(64), 7)) }
        }
        // Guard 1: part must still be our object with the frozen decided bytes (fp = content proxy).
        val own = files[part] ?: throw IOException("part missing")
        if (own.fileId != expectedPartFileId || own.fp != stagedFingerprint)
            throw IOException("guarded replace: part identity or content mismatch")
        // Guard 2: decision-window identity check.
        if (identity(target) != expected) return ReplaceResult.TARGET_CHANGED
        // Atomic commit: part object moves onto the target (fileId survives).
        files[target] = files.remove(part)!!
        if (renameFinalAwayInProof) files["moved-away.jpg"] = files.remove(target)!!   // after the proof open
        if (loseReplaceAck) { loseReplaceAck = false; throw IOException("replace ack lost") }
        return ReplaceResult.REPLACED
    }
    override fun deleteOwnPart(partName: String, expectedFileId: String) {
        if (files[partName]?.fileId == expectedFileId) files.remove(partName)
    }
}

private class FakeStore : UploadStorePort {
    val rows = HashMap<String, UploadItem>()
    val receipts = ArrayList<UploadReceipt>()
    val archived = ArrayList<String>()
    override fun save(item: UploadItem) = item.also { rows[item.id] = it }
    override fun load(itemId: String) = rows.getValue(itemId)
    override fun saveReceipt(item: UploadItem, receipt: UploadReceipt) = save(item).also { receipts += receipt }
    override fun archiveAfterReceipt(receipt: UploadReceipt) { check(receipt in receipts); archived += receipt.photoId }
    override fun photoStillFrozen(item: UploadItem) = item.photoRevision == 3L && item.photoId == "p-${item.id}"
    override fun stagedIntact(staged: StagedJpeg) = true
}

private fun uploadChecks() {
    val bytes = "final-jpeg-bytes".toByteArray(Charsets.US_ASCII)
    val staged = StagedJpeg("job/x-exif.jpg", Digests.fingerprint(bytes), Digests.crc32Hex(bytes))
    val clock = Clock.fixed(T0, ZoneOffset.UTC)
    val planned = "2024-03-05 070809-1.jpg"
    val other = FakeShare.Entry("foreign", Fingerprint("f".repeat(64), 9))
    fun item(id: String) = UploadItem(id, "p-$id", 3, TargetSnapshot("s1", "photos", "2024", 1), planned, planned, staged, ItemState.STAGED)
    val lock = AppLockContract().apply { onConfigLoaded(true); onForegrounded(); onAuthResult(true) }
    val gesture = requireNotNull(lock.gestureOrNull(T0))
    fun rig(share: FakeShare = FakeShare()) = FakeStore().let { st -> Triple(share, st, UploadCommitter(share, st, lock, clock)) }

    run {
        val (share, store, c) = rig()
        val done = c.advance(item("i1").also(store::save))
        expect("happy path: receipt (known time) then archive; no part left", done.state == ItemState.SUCCEEDED &&
            store.receipts.single().uploadedAt == T0 && store.archived == listOf("p-i1") && share.files.keys == setOf(planned))
    }
    run {
        val (share, store, c) = rig()
        share.files[planned] = other
        val w = c.advance(item("i2").also(store::save))
        expect("conflict waits, nothing written or archived", w.state == ItemState.CONFLICT_WAITING && share.writes == 0 && store.archived.isEmpty())
        val r = c.decide(w, ConflictDecision.Replace(requireNotNull(w.conflictSeen)), gesture)
        expect("replace without guarded capability refused; old remote intact",
            r.state == ItemState.CONFLICT_WAITING && r.replaceUnsupported && share.files[planned] == other)
        val crcName = "2024-03-05 070809-1-${staged.crc32}.jpg"
        share.files[crcName] = other
        val again = c.decide(r, ConflictDecision.RenameWithCrc32, gesture)
        expect("CRC name also taken -> asks again", again.state == ItemState.CONFLICT_WAITING && again.finalOutputName == crcName)
        val noStack = c.decide(again, ConflictDecision.RenameWithCrc32, gesture)
        expect("CRC suffix never stacks", noStack.finalOutputName == crcName && noStack.state == ItemState.CONFLICT_WAITING)
        val skipped = c.decide(noStack, ConflictDecision.Skip, gesture)
        expect("skip: not archived, remote untouched", skipped.state == ItemState.SKIPPED && store.archived.isEmpty() &&
            share.files.keys == setOf(planned, crcName) && share.files[planned] == other)
    }
    run {
        val (share, store, c) = rig(FakeShare(REQUIRED_CAPABILITIES + RemoteCapability.GUARDED_REPLACE))
        share.files[planned] = other
        val w = c.advance(item("i3").also(store::save))
        val stale = c.decide(w, ConflictDecision.Replace(RemoteIdentity("x", "y")), gesture)
        expect("replace with a snapshot the server does not match: asks again", stale.state == ItemState.CONFLICT_WAITING && share.files[planned] == other)
        share.files[planned] = FakeShare.Entry("changed", other.fp)            // changed after the user looked
        val changed = c.decide(stale, ConflictDecision.Replace(requireNotNull(stale.conflictSeen)), gesture)
        expect("guarded replace refuses a target changed after confirmation", changed.state == ItemState.CONFLICT_WAITING &&
            share.files[planned]?.fileId == "changed" && store.receipts.isEmpty())
        val ok = c.decide(changed, ConflictDecision.Replace(requireNotNull(changed.conflictSeen)), gesture)
        expect("guarded replace of the confirmed version succeeds", ok.state == ItemState.SUCCEEDED &&
            share.files[planned]?.fp == staged.fingerprint && store.archived == listOf("p-i3"))
    }
    run {
        // Decision-window fingerprint guard: content changed while identity stayed equal (weak
        // identity, e.g. SMB indexNumber+size+lwt with same size) — replace must re-confirm, never overwrite.
        // The weak mode is ON from the START so the conflict snapshot itself was taken under a weak identity
        // (proves the guard, not a strong identity, carries the decision window).
        val (share, store, c) = rig(FakeShare(REQUIRED_CAPABILITIES + RemoteCapability.GUARDED_REPLACE))
        share.files[planned] = other
        share.identityIgnoresContent = true                                   // weak from the first snapshot on
        val w = c.advance(item("i5").also(store::save))
        val snapshotId = requireNotNull(w.conflictSeen)
        val silentlyChanged = share.files.getValue(planned).let { FakeShare.Entry(it.fileId, Fingerprint("e".repeat(64), 9)) }
        share.files[planned] = silentlyChanged                                // same identity, different bytes
        expect("weak identity: snapshot identity still equals current identity (identity alone proves nothing)",
            share.identity(planned) == snapshotId)
        val asked = c.decide(w, ConflictDecision.Replace(snapshotId), gesture)
        expect("silent content change inside the decision window re-asks; nothing overwritten",
            asked.state == ItemState.CONFLICT_WAITING && share.files[planned] == silentlyChanged &&
                store.receipts.isEmpty() && asked.conflictFingerprint == silentlyChanged.fp)
        val retry = c.decide(asked, ConflictDecision.Replace(requireNotNull(asked.conflictSeen)), gesture)
        expect("re-confirmed fingerprint then replaces cleanly", retry.state == ItemState.SUCCEEDED &&
            share.files[planned]?.fp == staged.fingerprint && store.archived == listOf("p-i5"))
    }
    run {
        // The part content was rewritten upstream between verification and the commit —
        // replace must fail closed, never REPLACED, target intact, retryable.
        val (share, store, c) = rig(FakeShare(REQUIRED_CAPABILITIES + RemoteCapability.GUARDED_REPLACE))
        share.files[planned] = other
        val w = c.advance(item("i11").also(store::save))
        share.flipPartContentInCommit = true                                  // flips bytes inside the commit call
        val r = c.decide(w, ConflictDecision.Replace(requireNotNull(w.conflictSeen)), gesture)
        expect("swapped part content: FAILED (fail closed), never a receipt", r.state == ItemState.FAILED &&
            store.receipts.isEmpty() && store.archived.isEmpty())
        expect("target untouched by a swapped part", share.files[planned] == other)
        expect("the tampered part is NOT deleted (unknown content, manual review)",
            share.files[r.partName] != null)
    }
    run {
        // Crash recovery: the atomic replace-rename COMMITTED remotely but the ack was lost.
        // Recovery proves ownership via final fileId == part fileId + content; never re-conflicts.
        val (share, store, c) = rig(FakeShare(REQUIRED_CAPABILITIES + RemoteCapability.GUARDED_REPLACE))
        share.files[planned] = other
        val w = c.advance(item("i12").also(store::save))
        share.loseReplaceAck = true
        val first = c.decide(w, ConflictDecision.Replace(requireNotNull(w.conflictSeen)), gesture)
        expect("replace ack lost: FAILED with phase RENAME_ISSUED, no receipt",
            first.state == ItemState.FAILED && store.load("i12").phase == CommitPhase.RENAME_ISSUED &&
                store.receipts.isEmpty())
        expect("commit already landed: final name holds our staged bytes", share.files[planned]?.fp == staged.fingerprint)
        val rec = c.advance(store.load("i12"))
        expect("recovery proves the replace commit by part fileId -> COMMITTED_TIME_UNKNOWN, no re-conflict",
            rec.state == ItemState.COMMITTED_TIME_UNKNOWN && store.receipts.single().uploadedAt == null &&
                store.archived == listOf("p-i12") && share.writes == 1)
    }
    run {
        // schema-v7 legacy CONFLICT_WAITING row: conflictSeen present but conflictFingerprint NULL.
        // The snapshot is taken from share.identity(planned) — a CONSISTENT snapshot the server still
        // matches (asserted below) — so the first Replace reaches the NULL-fingerprint branch
        // (UploadCommit replace: decisionFingerprint == null), NOT the stale-identity branch. First
        // Replace re-confirms (captures the fingerprint); second Replace succeeds. Round-trip of
        // NULL -> re-confirm -> replace.
        val (share, store, c) = rig(FakeShare(REQUIRED_CAPABILITIES + RemoteCapability.GUARDED_REPLACE))
        share.files[planned] = other
        val snapshot = share.identity(planned)
        expect("setup: the persisted snapshot still equals the server identity", snapshot == share.identity(planned) &&
            snapshot != null)
        val legacy = item("i13").copy(state = ItemState.CONFLICT_WAITING, conflictSeen = snapshot,
            conflictFingerprint = null, attempt = 1, partFileId = null).also(store::save)
        val reconfirm = c.decide(legacy, ConflictDecision.Replace(requireNotNull(legacy.conflictSeen)), gesture)
        expect("v7 NULL fingerprint: replace re-confirms instead of overwriting",
            reconfirm.state == ItemState.CONFLICT_WAITING && reconfirm.conflictFingerprint == other.fp &&
                share.files[planned] == other)
        val ok = c.decide(reconfirm, ConflictDecision.Replace(requireNotNull(reconfirm.conflictSeen)), gesture)
        expect("after re-confirm the replace succeeds with a provable fingerprint",
            ok.state == ItemState.SUCCEEDED && share.files[planned]?.fp == staged.fingerprint &&
                store.archived == listOf("p-i13"))
    }
    run {
        // (success contract — proof bound to the object the proof handle opened):
        // the post-commit proof passes on the opened object, then a third party renames that object
        // AWAY from the final path. replaceIfStill still returns REPLACED (terminal success); the
        // committer receipts SUCCEEDED + archives IMMEDIATELY — a later advance() returns the
        // terminal row unchanged and NO path-based recovery ever fires (the old KDoc claim that the
        // RENAME_ISSUED recovery would catch this was false: only lost-ACK FAILED rows reach it).
        // The receipt is still provably ours: the displaced object's fileId == the part's fileId.
        val (share, store, c) = rig(FakeShare(REQUIRED_CAPABILITIES + RemoteCapability.GUARDED_REPLACE))
        share.files[planned] = other
        val w = c.advance(item("i14").also(store::save))
        share.renameFinalAwayInProof = true
        val done = c.decide(w, ConflictDecision.Replace(requireNotNull(w.conflictSeen)), gesture)
        expect("rename-away during proof: REPLACED -> terminal SUCCEEDED, receipt persisted",
            done.state == ItemState.SUCCEEDED && done.phase == CommitPhase.COMMITTED &&
                store.receipts.single().let { it.outputName == planned && it.fingerprint == staged.fingerprint &&
                    it.uploadedAt == T0 } && store.archived == listOf("p-i14"))
        expect("final path empty (object renamed away), displaced object carries the PART fileId",
            share.files[planned] == null &&
                share.identity("moved-away.jpg")?.fileId == done.partFileId &&
                share.readBack("moved-away.jpg") == staged.fingerprint)
        val again = c.advance(store.load("i14"))
        expect("a later advance returns the terminal row unchanged — no recovery ever runs",
            again == done && store.receipts.size == 1)
    }
    run {
        val (share, store, c) = rig()
        share.loseRenameAck = true
        val first = c.advance(item("i4").also(store::save))
        expect("lost rename ack: FAILED but phase stays RENAME_ISSUED, no receipt", first.state == ItemState.FAILED &&
            store.load("i4").phase == CommitPhase.RENAME_ISSUED && store.receipts.isEmpty())
        val rec = c.advance(store.load("i4"))
        expect("retry proves ownership by fileId+content -> COMMITTED_TIME_UNKNOWN, no now/mtime",
            rec.state == ItemState.COMMITTED_TIME_UNKNOWN && store.receipts.single().uploadedAt == null && share.writes == 1)
    }
    run {
        val (share, store, c) = rig()
        share.loseRenameAck = true
        c.advance(item("i5").also(store::save))
        share.files[planned] = FakeShare.Entry("someone-else", staged.fingerprint)   // same bytes, different file
        val rec = c.advance(store.load("i5"))
        expect("same content but foreign fileId -> RECONCILIATION_REQUIRED, not archived",
            rec.state == ItemState.RECONCILIATION_REQUIRED && store.receipts.isEmpty() && store.archived.isEmpty())
    }
    run {
        val (share, store, c) = rig()
        share.loseCreateResponse = true
        val first = c.advance(item("i10").also(store::save))
        val second = c.advance(store.load("i10"))
        expect("lost create response: unknown part never claimed or deleted; fresh attempt succeeds",
            first.state == ItemState.FAILED && first.partFileId == null && second.state == ItemState.SUCCEEDED &&
            share.files.keys == setOf(".sd-i10-1.part", planned))
    }
    run {
        val (share, store, c) = rig(FakeShare(REQUIRED_CAPABILITIES - RemoteCapability.STABLE_FILE_ID))
        val r = c.advance(item("i6").also(store::save))
        expect("missing required capability: FAILED before any remote write", r.state == ItemState.FAILED &&
            share.writes == 0 && share.files.isEmpty())
    }
    run {
        val (share, store, c) = rig()
        val r = c.advance(item("i7").copy(photoRevision = 4).also(store::save))
        expect("revision changed after freeze: FAILED, nothing written", r.state == ItemState.FAILED && share.writes == 0)
    }
    run {
        val (share, store, c) = rig()
        share.files[planned] = other
        val w = c.advance(item("i8").also(store::save))
        val staleLock = AppLockContract().apply { onConfigLoaded(true); onForegrounded(); onAuthResult(true) }
        val old = requireNotNull(staleLock.gestureOrNull(T0))
        staleLock.onBackgrounded(); staleLock.onForegrounded(); staleLock.onAuthResult(true)
        val c2 = UploadCommitter(share, store, staleLock, clock)
        expect("gesture from before a re-lock is ignored", c2.decide(w, ConflictDecision.Skip, old) == w && store.load("i8").state == ItemState.CONFLICT_WAITING)
    }
    run {
        val (share, store, c) = rig(FakeShare().apply { cancelOnWrite = true })
        val thrown = runCatching { c.advance(item("i9").also(store::save)) }.exceptionOrNull()
        expect("cancellation propagates, never success", thrown is CancellationException && store.receipts.isEmpty() && share.files.isEmpty())
    }
}

private fun contractChecks() {
    expect("8 orientations; 4 swap axes", ExifOrientation.entries.size == 8 &&
        ExifOrientation.entries.count { it.orientedSize(4000, 3000) == (3000 to 4000) } == 4)
    expect("unknown orientation rejected", runCatching { ExifOrientation.of(9) }.isFailure)
    expect("0° 16:9 crop of 4000x3000", maxCenteredCrop(4000, 3000, 0, 16, 9) == (4000 to 2250))
    expect("90° 16:9 crop of 4000x3000", maxCenteredCrop(4000, 3000, 90, 16, 9) == (3000 to 1687))
    val (cw, ch) = maxCenteredCrop(3000, 4000, 1, 16, 9)                 // portrait source, landscape ratio, 1°
    val t = Math.toRadians(1.0)
    expect("1° crop inside rotated frame", cw > 0 && cw * Math.cos(t) + ch * Math.sin(t) <= 3000.0 &&
        cw * Math.sin(t) + ch * Math.cos(t) <= 4000.0)
    expect("crop guards: bad degree / size / sub-pixel rejected", runCatching { maxCenteredCrop(10, 10, 360, 1, 1) }.isFailure &&
        runCatching { maxCenteredCrop(0, 10, 0, 1, 1) }.isFailure && runCatching { maxCenteredCrop(1, 1, 0, 16, 9) }.isFailure)
}

private fun lockChecks() {
    val lock = AppLockContract()
    expect("first frame masked, no gesture", lock.state == UiLock.MASKED_UNKNOWN && lock.gestureOrNull(T0) == null)
    lock.onConfigLoaded(true); lock.onForegrounded()
    expect("locked + foreground prompts", lock.shouldPromptAuth())
    lock.onAuthResult(false)
    expect("auth cancel stays locked", lock.state == UiLock.LOCKED && lock.gestureOrNull(T0) == null)
    lock.onAuthResult(true)
    val g1 = requireNotNull(lock.gestureOrNull(T0))
    expect("unlocked gesture is current", lock.isCurrent(g1))
    lock.beginExternalFlow("picker"); lock.onBackgrounded()
    expect("own picker trip still locks and invalidates gestures", lock.state == UiLock.LOCKED && !lock.isCurrent(g1))
    lock.onForegrounded()
    expect("prompt deferred while the external flow is open (no auth loop)", !lock.shouldPromptAuth())
    lock.endExternalFlow("picker")
    expect("one prompt after the flow returns", lock.shouldPromptAuth())
    lock.onAuthResult(true)
    val g2 = requireNotNull(lock.gestureOrNull(T0))
    expect("new epoch: old gesture stale, new current", !lock.isCurrent(g1) && lock.isCurrent(g2))
    val off = AppLockContract().apply { onConfigLoaded(false); onForegrounded() }
    val g3 = requireNotNull(off.gestureOrNull(T0))
    off.onBackgrounded(); off.onForegrounded()
    expect("lock disabled: still no prompt, but background invalidates old gestures", !off.shouldPromptAuth() && !off.isCurrent(g3))
}
