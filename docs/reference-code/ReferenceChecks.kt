// REFERENCE SELF-CHECK — pure Kotlin + JDK. Build/run (see README for the verified scope):
//   kotlinc docs/reference-code/*.kt -include-runtime -d /tmp/ref.jar && java -cp /tmp/ref.jar shutterdown.reference.ReferenceChecksKt
// Fakes below are test doubles for pure logic with fault injection. They model neither SMB nor SQLite nor Android.
package shutterdown.reference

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
import kotlin.system.exitProcess

private var failures = 0
private fun expect(label: String, ok: Boolean) {
    println((if (ok) "PASS " else "FAIL ") + label)
    if (!ok) failures++
}

private val T0: Instant = Instant.parse("2026-10-31T02:00:00Z")
private const val SEC = "2024:03:05 07:08:09"
private fun resolved(dto: String?, sub: String? = null, off: String? = null) =
    CaptureTimeParser.resolve(RawCaptureTags(dto, sub, off), null, T0)
private fun ct(dto: String, sub: String? = null, off: String? = null) =
    (resolved(dto, sub, off) as CaptureTimeResult.Resolved).time

fun main() {
    captureTimeChecks(); namingChecks(); retentionChecks(); cleanupChecks(); digestChecks()
    journalChecks(); uploadChecks(); contractChecks(); lockChecks()
    println(if (failures == 0) "ALL PASS" else "$failures FAILED")
    if (failures != 0) exitProcess(1)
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

private fun namingChecks() {
    val ledger = InMemoryNameLedger()
    val alloc = UploadNameAllocator(ledger)
    val batch = listOf(NameRequest("a", ct(SEC, "9"), 1), NameRequest("b", ct(SEC, "1"), 2), NameRequest("c", ct(SEC, null, "-05:00"), 3))
    val names = alloc.allocate(batch, SuffixPolicy.ALWAYS_SUFFIX).associate { it.photoId to (it as NameOutcome.Assigned).plannedName }
    expect("batch ordered by subsec; offset ignored for bucket", names == mapOf(
        "c" to "2024-03-05 070809-1.jpg", "b" to "2024-03-05 070809-2.jpg", "a" to "2024-03-05 070809-3.jpg"))
    val again = alloc.allocate(listOf(batch[0]), SuffixPolicy.ALWAYS_SUFFIX).single() as NameOutcome.Assigned
    expect("idempotent re-allocation", again.reused && again.plannedName == names["a"])
    ledger.deletePhoto("c")
    val late = alloc.allocate(listOf(NameRequest("d", ct(SEC, "0"), 4)), SuffixPolicy.ALWAYS_SUFFIX).single() as NameOutcome.Assigned
    expect("deleted -1 not reused; late import not reordered", late.plannedName == "2024-03-05 070809-4.jpg" && ledger.highWater("2024-03-05 070809") == 4L)
    expect("policy switch refused", runCatching { alloc.allocate(listOf(NameRequest("e", ct(SEC), 5)), SuffixPolicy.FIRST_BARE) }.isFailure)

    val bare = UploadNameAllocator(InMemoryNameLedger())
    val two = bare.allocate(listOf(NameRequest("x", ct(SEC, "1"), 1), NameRequest("y", ct(SEC, "2"), 2)), SuffixPolicy.FIRST_BARE)
    expect("FIRST_BARE: bare then -2", two.map { (it as NameOutcome.Assigned).plannedName } ==
        listOf("2024-03-05 070809.jpg", "2024-03-05 070809-2.jpg"))
    expect("ONLY_WHEN_MULTIPLE -> NeedsDecision", UploadNameAllocator(InMemoryNameLedger())
        .allocate(listOf(NameRequest("z", ct(SEC), 1)), SuffixPolicy.ONLY_WHEN_MULTIPLE).all { it is NameOutcome.NeedsDecision })

    val shared = UploadNameAllocator(InMemoryNameLedger())
    val pool = Executors.newFixedThreadPool(8)
    val futures = (0 until 200).map { i ->
        pool.submit(Callable { shared.allocate(listOf(NameRequest("p$i", ct(SEC), i.toLong())), SuffixPolicy.ALWAYS_SUFFIX).single() })
    }
    val got = futures.map { (it.get() as NameOutcome.Assigned).plannedName }.toSet()
    pool.shutdown()
    expect("200 concurrent allocations unique (IN-PROCESS DEMO ONLY, not proof of DB safety)", got.size == 200)
}

private fun retentionChecks() {
    val up = Instant.parse("2026-10-01T00:00:00Z")
    fun v(now: Instant, from: Instant? = up, leased: Boolean = false) =
        retentionVerdict(ArchivedEntry("p", LibraryState.ARCHIVED, true, from, leased), now, null)
    expect("72h - 1ms keeps", v(up.plus(RETENTION).minusMillis(1)) is RetentionVerdict.Keep)
    expect("exactly 72h expires", v(up.plus(RETENTION)) == RetentionVerdict.Expired)
    expect("unknown success time never auto-expires", v(up.plus(Duration.ofDays(365)), from = null) is RetentionVerdict.Keep)
    expect("negative age skipped", v(up.minusSeconds(1)) is RetentionVerdict.SkipClockSuspect)
    expect("leased photo kept", v(up.plus(RETENTION), leased = true) is RetentionVerdict.Keep)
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
    override fun writeAndSync(tempName: String, writer: (OutputStream) -> Unit): FileDigest {
        if (tempName in files) throw FileAlreadyExistsException(tempName)
        val fp = Digests.fingerprint(ByteArrayOutputStream().also(writer).toByteArray())
        return FileDigest(fp.sha256, fp.length).also { files[tempName] = it }
    }
    override fun publishNoReplace(tempName: String, assetId: String) {
        if (assetId in files) throw FileAlreadyExistsException(assetId)
        files[assetId] = files.remove(tempName) ?: throw IOException("temp missing")
    }
    override fun digestOf(name: String) = files[name]
    override fun deleteIfExists(name: String) { if (name == failDeleteOf) throw IOException("busy"); files.remove(name) }
}

private enum class CommitMode { NORMAL, THROW_AFTER_COMMIT, LOSE_CAS }

private class FakeCatalog(val mode: CommitMode, current: String = "old-asset") : CatalogPort {
    val journals = LinkedHashMap<String, JournalEntry>()
    val pointer = hashMapOf<String, String?>("p1" to current)
    val originals = setOf("orig-asset")
    override fun saveJournal(e: JournalEntry) { journals[e.id] = e }
    override fun openJournals() = journals.values.filter { it.state != JournalState.DONE && it.state != JournalState.ABORTED }
    override fun currentProcessed(photoId: String) = pointer[photoId]
    override fun safeToDeleteOldProcessed(assetId: String) = assetId !in originals && assetId !in pointer.values
    override fun commitProcessedPointer(e: JournalEntry, lease: Lease): Boolean {
        if (mode == CommitMode.LOSE_CAS || pointer[e.photoId] != e.oldAssetId) return false   // revision/pointer moved
        pointer[e.photoId] = e.newAssetId
        journals[e.id] = e.copy(state = JournalState.DB_COMMITTED)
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
            newId != "old-asset" && newId in files.files && cat.journals.values.single().state == JournalState.DB_COMMITTED)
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
        expect("an original is never deleted as 'old processed'", r == SaveResult.SAVED && "orig-asset" in fs.files)
    }
}

// ---------------------------------------------------------------- upload fakes

/** In-memory "share" test double: not an SMB model. fileId survives rename, as STABLE_FILE_ID promises. */
private class FakeShare(override val capabilities: Set<RemoteCapability> = REQUIRED_CAPABILITIES) : RemoteTargetPort {
    data class Entry(val fileId: String, val fp: Fingerprint)
    val files = HashMap<String, Entry>()
    var loseRenameAck = false
    var cancelOnWrite = false
    var writes = 0
    private var n = 0
    var loseCreateResponse = false
    override fun createExclusiveAndWrite(partName: String, staged: StagedJpeg): RemoteIdentity {
        if (cancelOnWrite) throw CancellationException("job cancelled")
        if (partName in files) throw FileAlreadyExistsException(partName)
        writes++; files[partName] = Entry("fid-${n++}", staged.fingerprint)
        if (loseCreateResponse) { loseCreateResponse = false; throw IOException("create response lost") }
        return requireNotNull(identity(partName))                       // stands for "queried on the creating handle"
    }
    override fun readBack(name: String) = files[name]?.fp
    override fun identity(name: String) = files[name]?.let { RemoteIdentity(it.fileId, it.fileId + "/" + it.fp.sha256.take(8)) }
    override fun renameNoReplace(from: String, to: String): RenameResult {
        if (to in files) return RenameResult.TARGET_EXISTS
        files[to] = files.remove(from) ?: throw IOException("part missing")
        if (loseRenameAck) { loseRenameAck = false; throw IOException("ack lost") }     // done remotely, unknown locally
        return RenameResult.DONE
    }
    override fun replaceIfStill(part: String, target: String, expected: RemoteIdentity): ReplaceResult {
        if (RemoteCapability.GUARDED_REPLACE !in capabilities) return ReplaceResult.UNSUPPORTED
        if (identity(target) != expected) return ReplaceResult.TARGET_CHANGED
        files[target] = files.remove(part) ?: throw IOException("part missing")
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
    override fun save(item: UploadItem) { rows[item.id] = item }
    override fun load(itemId: String) = rows.getValue(itemId)
    override fun saveReceipt(item: UploadItem, receipt: UploadReceipt) { rows[item.id] = item; receipts += receipt }
    override fun archiveAfterReceipt(receipt: UploadReceipt) { check(receipt in receipts); archived += receipt.photoId }
    override fun photoStillFrozen(itemId: String, photoId: String, revision: Long) = revision == 3L && photoId == "p-$itemId"
    override fun stagedIntact(staged: StagedJpeg) = true
}

private fun uploadChecks() {
    val bytes = "final-jpeg-bytes".toByteArray(Charsets.US_ASCII)
    val staged = StagedJpeg("job/x.jpg", Digests.fingerprint(bytes), Digests.crc32Hex(bytes))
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
