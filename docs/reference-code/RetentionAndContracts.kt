// REFERENCE SAMPLE — pure Kotlin + JDK.
// Difficulty F: 72 h retention from a KNOWN uploadedAt; claimed, ordered cleanup steps. Plus contract-only sketches
// for the render/export pipeline (D) and the UI lock (F); these define rules, not working Android implementations.
package shutterdown.reference

import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CancellationException

// ---------------------------------------------------------------- retention

val RETENTION: Duration = Duration.ofHours(72)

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
        Duration.between(from, now) >= RETENTION -> RetentionVerdict.Expired     // exactly 72 h expires
        else -> RetentionVerdict.Keep("younger than 72 h")
    }
}

/** Executed in this declared order; DB_ROWS last removes photo/tags/receipt/upload-name rows. name_high_water is
 *  never a step: the minimal counter ledger outlives the photo so names are never reused. */
enum class CleanupStep { THUMBNAIL, CACHE, PROCESSED, ORIGINAL, DB_ROWS }

/** NOT implemented (Room + files). */
interface CleanupPort {
    /** ONE tx: (state == ARCHIVED, receipt persisted, retention_from known and >= 72 h old, no other lease) ->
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
// Restore (contract): ONE tx: lease free AND state ARCHIVED -> ACTIVE, archived_at/retention_from = NULL. A later
// successful upload creates a new receipt and a new retention_from; the old receipt never restarts the clock.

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
    /** Fail-closed: e.g. "needs tiled renderer", "HDR tone-map unavailable", "decoder would subsample". Never degrade. */
    data class Unsupported(val why: String) : ExportResult
}

/**
 * NOT implemented. Contract: full-resolution decode (any sampling > 1 = Unsupported), pixels transformed per RenderSpec,
 * HDR / wide gamut converted to sRGB 8-bit SDR by a real colour transform (not relabelling), alpha composited on white,
 * JPEG quality 80, no EXIF segment written, no resize beyond the crop. Output bytes are hashed once and frozen.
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
 */
class AppLockContract : GestureValidator {
    var state = UiLock.MASKED_UNKNOWN
        private set
    var epoch = 0L
        private set
    private var enabled = true
    private var foreground = false
    private var externalFlow: String? = null

    fun onConfigLoaded(lockEnabled: Boolean) {
        enabled = lockEnabled; epoch++
        state = if (lockEnabled) UiLock.LOCKED else UiLock.UNLOCKED
    }
    fun beginExternalFlow(token: String) { externalFlow = token }
    fun endExternalFlow(token: String) { if (externalFlow == token) externalFlow = null }
    fun onForegrounded() { foreground = true }
    fun onBackgrounded() {
        foreground = false; epoch++
        if (enabled && state != UiLock.MASKED_UNKNOWN) state = UiLock.LOCKED
    }
    fun shouldPromptAuth(): Boolean = enabled && state == UiLock.LOCKED && foreground && externalFlow == null
    /** Cancel / error / success while not in the foreground = still locked (fail closed). The platform adapter must
     *  first verify the callback belongs to the CURRENT prompt/requestId; late or stale callbacks are dropped there. */
    fun onAuthResult(success: Boolean) {
        if (enabled && state == UiLock.LOCKED && success && foreground) state = UiLock.UNLOCKED
    }
    fun gestureOrNull(now: Instant): UnlockedUserGesture? =
        if (state == UiLock.UNLOCKED && foreground) UnlockedUserGesture(epoch, now) else null
    override fun isCurrent(g: UnlockedUserGesture): Boolean =
        state == UiLock.UNLOCKED && foreground && g.lockEpoch == epoch
}
