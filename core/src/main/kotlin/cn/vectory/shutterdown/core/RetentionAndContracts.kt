// SPDX-License-Identifier: GPL-3.0-only
// Adapted from the reference algorithms under docs/reference-code; platform ports remain capability-gated.
package cn.vectory.shutterdown.core

import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CancellationException

// ---------------------------------------------------------------- retention

/**
 * Policy (2026-11-02, replaces the old 72h invariant): once an upload has succeeded AND
 * been fully verified (SHA-256 + length against the persisted receipt), the private copy may be
 * cleaned up immediately — no waiting period. Persisted `uploadedAt` remains the eligibility proof
 * (CommittedTimeUnknown still requires manual cleanup) and is kept for sorting/display.
 */
enum class LibraryState { ACTIVE, UPLOADING, ARCHIVED, DELETE_QUEUED }

/** retentionFrom = receipt.uploadedAt copied at archive time; null = not archived OR CommittedTimeUnknown. */
data class ArchivedEntry(val photoId: String, val state: LibraryState, val receiptPersisted: Boolean,
                         val retentionFrom: Instant?, val leased: Boolean)

sealed interface RetentionVerdict {
    data object Expired : RetentionVerdict
    data class Keep(val why: String) : RetentionVerdict
    data class SkipClockSuspect(val why: String) : RetentionVerdict
}

/** Persisted after every launch check. elapsedRealtime is monotonic only within one boot. */
data class ClockObservation(val wallClock: Instant, val elapsedRealtimeMs: Long, val bootId: String)

/**
 * Detects only what it can: wall clock earlier than the last observation, or wall/monotonic divergence within the
 * same boot. A forward jump across a reboot is NOT detectable from the wall clock alone; this is not a trusted clock.
 */
fun clockSuspect(prev: ClockObservation?, now: ClockObservation, tolerance: Duration = Duration.ofMinutes(10)): String? {
    if (prev == null) return null
    if (now.wallClock.isBefore(prev.wallClock.minus(tolerance))) return "wall clock moved backwards"
    if (prev.bootId != now.bootId) return null
    val wall = Duration.between(prev.wallClock, now.wallClock)
    val mono = Duration.ofMillis(now.elapsedRealtimeMs - prev.elapsedRealtimeMs)
    return if (wall.minus(mono).abs() > tolerance) "wall clock diverged from monotonic time" else null
}

/** Evaluated once per launch, only AFTER the UI lock was passed (or lock disabled). Advisory: claim() re-checks. */
fun retentionVerdict(e: ArchivedEntry, now: Instant, clockSuspect: String?): RetentionVerdict {
    val from = e.retentionFrom
    return when {
        e.state != LibraryState.ARCHIVED -> RetentionVerdict.Keep("not archived")
        !e.receiptPersisted -> RetentionVerdict.Keep("no persisted receipt")
        from == null -> RetentionVerdict.Keep("CommittedTimeUnknown: manual cleanup only")
        e.leased -> RetentionVerdict.Keep("leased (restore / edit / source-delete / upload)")
        clockSuspect != null -> RetentionVerdict.SkipClockSuspect(clockSuspect)
        now.isBefore(from) -> RetentionVerdict.SkipClockSuspect("negative age")
        else -> RetentionVerdict.Expired    // verified upload (receipt persisted + uploadedAt known) is immediately cleanable
    }
}

/** Executed in this declared order; DB_ROWS last removes photo/receipt/upload-name rows. name_high_water is
 *  never a step: the minimal counter ledger outlives the photo so names are never reused. */
enum class CleanupStep { THUMBNAIL, CACHE, PROCESSED, ORIGINAL, DB_ROWS }

/**
 * C1b physical sweep steps for DELETE_QUEUED rows（2026-11-03：成功即清除）：
 * a row only enters DELETE_QUEUED with a durable, fully verified receipt（SHA-256+length 回执持久化、
 * uploadedAt 已知），所以 [CleanupStep.ORIGINAL] 现在包含在内——私有原片字节随其余步骤一并清除，
 * 成功发送的照片不再在体系内留下副本。步骤顺序不变：THUMBNAIL → CACHE → PROCESSED → ORIGINAL
 * → DB_ROWS（name_high_water 永远保留，名字不复用）。
 */
fun conservativePhysicalSteps(): List<CleanupStep> = CleanupStep.entries.toList()

/** Outcome summary of one conservative cleanup pass; pure bookkeeping, the repository fills the counts. */
data class CleanupReport(
    val considered: Int, val claimed: Int, val kept: Int, val skipped: Int,
    /** Redacted per-photo keep/skip reasons (bounded by the caller), never full paths or credentials. */
    val reasons: List<String> = emptyList(),
) {
    companion object { val EMPTY = CleanupReport(0, 0, 0, 0) }
}

/**
 * Pure per-photo judgement for the S1 startup/manual cleanup pass: the repository maps DB rows to
 * [ArchivedEntry] and MUST re-verify every condition inside the claim transaction anyway; this only
 * decides which candidates are worth attempting. A clock-suspect pass skips everything.
 */
fun cleanupVerdicts(entries: List<ArchivedEntry>, now: Instant, clockSuspect: String?): Map<String, RetentionVerdict> =
    entries.associate { it.photoId to retentionVerdict(it, now, clockSuspect) }

/** NOT implemented (Room + files). */
interface CleanupPort {
    /** ONE tx: (state == ARCHIVED, receipt persisted, retention_from known, no other lease) ->
     *  take CLEANUP lease, state = DELETE_QUEUED, insert all steps as pending. Idempotent: true if this photo is already
     *  DELETE_QUEUED under our CLEANUP lease (resumed after a crash/failure). false = restore/edit/... won the race. */
    fun claim(photoId: String, now: Instant): Boolean
    fun pendingSteps(photoId: String): Set<CleanupStep>
    fun run(photoId: String, step: CleanupStep)                  // idempotent; IOException on failure
    fun markDone(photoId: String, step: CleanupStep)
    fun recordFailure(photoId: String, step: CleanupStep, error: String)
}

/** Returns true only when every step is done; a failed step and all later steps stay pending for the next launch. */
fun cleanupOne(port: CleanupPort, photoId: String, now: Instant): Boolean {
    if (!port.claim(photoId, now)) return false                    // never runs a step without the claim
    val pending = port.pendingSteps(photoId)
    for (step in CleanupStep.entries.filter { it in pending }) {    // fixed order, independent of the port's order
        try {
            port.run(photoId, step)
            port.markDone(photoId, step)
        } catch (c: CancellationException) {
            throw c
        } catch (io: IOException) {
            port.recordFailure(photoId, step, io.javaClass.simpleName)
            return false
        }
    }
    return true
}

// ---------------------------------------------------------------- render / export contract (D)

/** All 8 EXIF orientations as "rotate clockwise quarterTurns, then mirror horizontally". */
enum class ExifOrientation(val code: Int, val quarterTurnsCw: Int, val mirror: Boolean) {
    NORMAL(1, 0, false), MIRROR_H(2, 0, true), ROTATE_180(3, 2, false), MIRROR_V(4, 2, true),
    TRANSPOSE(5, 1, true), ROTATE_90(6, 1, false), TRANSVERSE(7, 3, true), ROTATE_270(8, 3, false);

    fun orientedSize(w: Int, h: Int): Pair<Int, Int> = if (quarterTurnsCw % 2 == 1) h to w else w to h

    companion object {
        /** Missing tag = NORMAL; any other value is rejected rather than guessed. */
        fun of(code: Int?): ExifOrientation =
            if (code == null) NORMAL else requireNotNull(entries.firstOrNull { it.code == code }) { "orientation $code" }
    }
}

enum class Aspect(val w: Int, val h: Int) { R16_9(16, 9), R9_16(9, 16), R4_3(4, 3), R3_4(3, 4), R3_2(3, 2), R2_3(2, 3) }

/** Pipeline order: EXIF orientation -> user rotation/flip -> crop. Aspect null = original oriented ratio. */
data class RenderSpec(val orientation: ExifOrientation, val rotationDeg: Int, val flipH: Boolean, val flipV: Boolean,
                      val aspect: Aspect?) {
    init { require(rotationDeg in 0..359) { "integer degrees 0..359" } }
}

/**
 * Largest centred crop of ratio a:b fully inside a w x h image rotated by deg (no blank corners).
 * Width is floored and height derived from it by integer division, so rounding never leaves the valid area.
 * The result keeps the ratio only up to that integer rounding; a crop below 1 px is rejected, not clamped.
 */
fun maxCenteredCrop(w: Int, h: Int, deg: Int, a: Int, b: Int): Pair<Int, Int> {
    require(w > 0 && h > 0 && a > 0 && b > 0) { "positive sizes and ratio" }
    require(deg in 0..359) { "integer degrees 0..359" }
    val t = Math.toRadians(deg.toDouble())
    val c = Math.abs(Math.cos(t)); val s = Math.abs(Math.sin(t)); val r = a.toDouble() / b
    val cw = minOf(w / (c + s / r), h / (s + c / r))
    val outW = Math.floor(cw + 1e-9).toInt()                        // epsilon only absorbs cos(90°) noise
    val outH = (outW.toLong() * b / a).toInt()
    require(outW >= 1 && outH >= 1) { "crop smaller than 1 px" }
    return outW to outH
}

sealed interface ExportResult {
    data class Ok(val staged: StagedJpeg, val width: Int, val height: Int) : ExportResult
    /** Fail-closed for renderer capabilities we truly lack, e.g. "needs tiled renderer", "HDR tone-map unavailable". Note: over-budget inputs are NOT Unsupported — the renderer downsamples instead (2026-11-05). */
    data class Unsupported(val why: String) : ExportResult
}

/**
 * NOT implemented. Contract: pixels transformed per RenderSpec, HDR / wide gamut converted to sRGB
 * 8-bit SDR by a real colour transform (not relabelling), alpha composited on white, JPEG quality 80,
 * EXIF limited to the capture time (DateTimeOriginal + SubSecTimeOriginal + OffsetTimeOriginal;
 * GPS, camera model, shooting parameters, XMP and thumbnails forbidden — 2026-12-13),
 * no resize beyond the crop — except that over-budget inputs are downsampled
 * (minimal power-of-two inSampleSize, logged) rather than rejected. Output bytes are hashed once and frozen.
 */
fun interface UploadJpegExporter { fun export(photoId: String, revision: Long): ExportResult }

// ---------------------------------------------------------------- UI lock contract (F)

enum class UiLock { MASKED_UNKNOWN, LOCKED, UNLOCKED }

/**
 * UI content lock only. Upload workers never consult it (they use the credential key, which is not bound to per-use
 * authentication); conflicts wait for a CURRENT gesture. Starts MASKED until the config is loaded (first frame).
 * Grace 0: every trip to the background locks (when enabled) and bumps the epoch, which invalidates every gesture
 * issued before. Our own system picker / delete dialog does NOT exempt the lock; it only DEFERS the auth prompt until
 * the flow returns, so the round trip cannot loop on biometrics. Its result is processed after unlock.
 * The ONLY exemption is the user-ruled share-sheet trip (2026-11-04, v0.1.6): see [beginExternalFlow] `exemptsRelock`.
 * It is time-limited to [SHARE_EXEMPTION_MS] from registration (2026-11-04option B): a return to the
 * foreground later than that locks BEFORE the first frame (see [onForegrounded]).
 */
class AppLockContract(
    /** Monotonic millisecond clock (the app passes SystemClock::elapsedRealtime; the JVM default is nanoTime-based). */
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : GestureValidator {
    private val sessionNonce = Any()

    companion object {
        /** Policy (2026-11-04): the share-sheet relock exemption lasts at most 60 s from registration. */
        const val SHARE_EXEMPTION_MS = 60_000L
    }

    private data class LockSnapshot(
        val state: UiLock = UiLock.MASKED_UNKNOWN,
        val epoch: Long = 0L,
        val foreground: Boolean = false,
    )

    // Lifecycle/auth callbacks write on the UI thread. Readers on upload workers see one complete transition.
    @Volatile private var snapshot = LockSnapshot()
    val state: UiLock get() = snapshot.state
    val epoch: Long get() = snapshot.epoch
    private var enabled = true
    private var externalFlow: String? = null
    private var relockExempt = false
    private var exemptRegisteredAt = 0L
    private var promptedEpoch = -1L

    fun onConfigLoaded(lockEnabled: Boolean) {
        enabled = lockEnabled
        val current = snapshot
        snapshot = current.copy(
            state = if (lockEnabled) UiLock.LOCKED else UiLock.UNLOCKED,
            epoch = current.epoch + 1,
        )
    }
    /**
     * [exemptsRelock] (v0.1.6：returning from the system share sheet must not relock): while THIS flow is
     * the open one and was begun in the unlocked foreground, a trip to the background still bumps the epoch (every gesture
     * issued before is stale, fail closed) but does not flip UNLOCKED → LOCKED. The exemption ends exactly with
     * [endExternalFlow] (the caller ends it on the next resume or on a failed launch), is cleared by [onDeviceLocked],
     * and expires [SHARE_EXEMPTION_MS] after registration (checked at [onForegrounded], no timer thread).
     * Every other flow keeps the original "defer prompt only" semantics.
     */
    fun beginExternalFlow(token: String, exemptsRelock: Boolean = false) {
        val current = snapshot
        externalFlow = token
        relockExempt = exemptsRelock && current.foreground && current.state == UiLock.UNLOCKED
        if (relockExempt) exemptRegisteredAt = nowMs()
    }
    fun endExternalFlow(token: String) { if (externalFlow == token) { externalFlow = null; relockExempt = false } }
    /**
     * Earliest foreground point (Activity.onStart, before the first frame and before the caller's onResume ends the
     * flow). If the relock exemption is still live but older than [SHARE_EXEMPTION_MS] (strictly), treat it exactly
     * like the background trip it skipped: drop the exemption, bump the epoch again, lock. The external flow token
     * stays open until the caller's own end, so the auto prompt fires on that resume (not before).
     */
    fun onForegrounded() {
        val current = snapshot
        val expired = relockExempt && externalFlow != null && nowMs() - exemptRegisteredAt > SHARE_EXEMPTION_MS
        if (expired) relockExempt = false
        snapshot = if (expired) current.invalidated(foreground = true)
        else current.copy(foreground = true)
    }

    fun onBackgrounded() {
        val current = snapshot
        snapshot = if (relockExempt && externalFlow != null) {
            current.copy(epoch = current.epoch + 1, foreground = false)
        } else current.invalidated(foreground = false)
    }

    /** Screen off / device locked: the relock exemption never survives it; locks immediately like a plain background. */
    fun onDeviceLocked() {
        relockExempt = false
        snapshot = snapshot.invalidated()
    }

    private fun LockSnapshot.invalidated(foreground: Boolean = this.foreground): LockSnapshot = copy(
        state = if (enabled && state != UiLock.MASKED_UNKNOWN) UiLock.LOCKED else state,
        epoch = epoch + 1,
        foreground = foreground,
    )

    fun shouldPromptAuth(): Boolean {
        val current = snapshot
        return enabled && current.state == UiLock.LOCKED && current.foreground && externalFlow == null
    }

    /**
     * ON_RESUME auto-prompt fires AT MOST ONCE per epoch (docs/design §2.3 rule 3): cancel/error leaves the
     * session locked with the manual unlock button; re-foreground bumps the epoch and allows one fresh prompt.
     * A configuration change (rotation, G6: no epoch bump) therefore never re-prompts on its own.
     */
    fun claimAutoPrompt(): Boolean {
        if (!shouldPromptAuth() || promptedEpoch == epoch) return false
        promptedEpoch = epoch
        return true
    }
    /** Cancel / error / success while not in the foreground = still locked (fail closed). The platform adapter must
     *  first verify the callback belongs to the CURRENT prompt/requestId; late or stale callbacks are dropped there. */
    fun onAuthResult(success: Boolean) {
        val current = snapshot
        if (enabled && current.state == UiLock.LOCKED && success && current.foreground) {
            snapshot = current.copy(state = UiLock.UNLOCKED)
        }
    }

    fun gestureOrNull(now: Instant): UnlockedUserGesture? {
        val current = snapshot
        return if (current.state == UiLock.UNLOCKED && current.foreground) {
            UnlockedUserGesture(current.epoch, now, sessionNonce)
        } else null
    }

    override fun isCurrent(g: UnlockedUserGesture): Boolean {
        val current = snapshot
        return g.sessionNonce === sessionNonce && current.state == UiLock.UNLOCKED &&
            current.foreground && g.lockEpoch == current.epoch
    }
}
