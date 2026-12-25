// REFERENCE SAMPLE — not part of an app build. Pure Kotlin + JDK. Verified scope: see README.md.
// Difficulty B: planned upload names fixed at LOCAL management time; uploads never compute sequence numbers.
// Production uniqueness comes ONLY from the DB transaction + unique indexes + append-only high-water in schema.sql.
package shutterdown.reference

/** Production uses ALWAYS_SUFFIX only (confirmed, ADR-0001 Accepted). The other values are kept solely as the
 *  rejected alternatives exercised by ReferenceChecks for comparison; schema.sql cannot store them. */
enum class SuffixPolicy {
    /** CONFIRMED: every photo gets -n: first "-1", then "-2", ... Stable and satisfies "every photo has -n". */
    ALWAYS_SUFFIX,
    /** Rejected: first photo of a second is bare, later ones "-2", "-3". Stable, but the first photo has no -n. */
    FIRST_BARE,
    /** "Add -n only when a second has >1 photo": a later import would have to rename an already planned/uploaded
     *  bare name, contradicting stability. Not allocatable; always returns NeedsDecision. */
    ONLY_WHEN_MULTIPLE,
}

/** photoId = random UUID identity; private asset file names are separate UUIDs. Neither is ever renamed to plannedName. */
data class NameRequest(val photoId: String, val captureTime: CaptureTime, val importOrdinal: Long)

sealed interface NameOutcome {
    val photoId: String
    data class Assigned(
        override val photoId: String, val bucket: String, val seq: Long, val plannedName: String, val reused: Boolean,
    ) : NameOutcome
    data class NeedsDecision(override val photoId: String, val why: String) : NameOutcome
}

/** One real DB transaction (SQLite BEGIN IMMEDIATE / Room withTransaction). Not implemented here. */
interface NameLedgerPort {
    fun <T> inTransaction(block: NameLedgerTx.() -> T): T
}

interface NameLedgerTx {
    fun currentPolicy(): SuffixPolicy?
    fun fixPolicy(p: SuffixPolicy)                    // namespace policy is set once; changing it would rename/collide
    fun assigned(photoId: String): NameOutcome.Assigned?
    /** Upsert-increment of the bucket's high-water; returns the new value (first ever = 1). Never decreases and is
     *  never deleted with photos, so a deleted photo's number is never reused. */
    fun nextSeq(bucket: String): Long                 // Long = SQLite INTEGER (64-bit); no Int overflow
    /** Must hit unique indexes on photoId, (bucket, seq) and plannedName. */
    fun insert(a: NameOutcome.Assigned)
}

class UploadNameAllocator(private val ledger: NameLedgerPort) {

    /**
     * Allocates for one import batch. Within the batch, NEW photos of the same second are ordered by sub-second, then
     * import order; already-assigned photos keep their names (idempotent). A late import always gets high-water + 1,
     * even if its sub-second is earlier: existing names are never reordered. Result order = processing order.
     */
    fun allocate(requests: List<NameRequest>, policy: SuffixPolicy): List<NameOutcome> {
        if (policy == SuffixPolicy.ONLY_WHEN_MULTIPLE) {
            return requests.map { NameOutcome.NeedsDecision(it.photoId, "ONLY_WHEN_MULTIPLE is unstable; product decision needed") }
        }
        val order = compareBy<NameRequest>({ it.captureTime.wallClock }, { it.captureTime.subSecond }, { it.importOrdinal })
        return ledger.inTransaction {
            val fixed = currentPolicy() ?: policy.also { fixPolicy(it) }
            check(fixed == policy) { "namespace already uses $fixed" }
            requests.distinctBy { it.photoId }.sortedWith(order).map { allocateOne(this, it, policy) }
        }
    }

    private fun allocateOne(tx: NameLedgerTx, r: NameRequest, policy: SuffixPolicy): NameOutcome {
        tx.assigned(r.photoId)?.let { return it.copy(reused = true) }
        if (!r.captureTime.usableForNaming) return NameOutcome.NeedsDecision(r.photoId, "capture time needs user confirmation")
        val bucket = CaptureTimeParser.nameStem(r.captureTime)
        val seq = tx.nextSeq(bucket)
        return NameOutcome.Assigned(r.photoId, bucket, seq, format(policy, bucket, seq), reused = false).also { tx.insert(it) }
    }

    companion object {
        fun format(policy: SuffixPolicy, stem: String, seq: Long): String = when (policy) {
            SuffixPolicy.ALWAYS_SUFFIX -> "$stem-$seq.jpg"
            SuffixPolicy.FIRST_BARE -> if (seq == 1L) "$stem.jpg" else "$stem-$seq.jpg"
            SuffixPolicy.ONLY_WHEN_MULTIPLE -> error("not allocatable")
        }
    }
}

/**
 * DEMO ONLY for ReferenceChecks: a JVM-local monitor with copy-on-write rollback. It is NOT durable, NOT cross-process
 * and NOT a substitute for the SQLite transaction in schema.sql. Never ship this as the production ledger.
 */
class InMemoryNameLedger : NameLedgerPort {
    private val lock = Any()
    private var policy: SuffixPolicy? = null
    private var highWater = HashMap<String, Long>()
    private var byPhoto = HashMap<String, NameOutcome.Assigned>()

    override fun <T> inTransaction(block: NameLedgerTx.() -> T): T = synchronized(lock) {
        val savedPolicy = policy
        val savedHw = HashMap(highWater)
        val savedPhotos = HashMap(byPhoto)
        try {
            tx.block()
        } catch (t: Throwable) {
            policy = savedPolicy; highWater = savedHw; byPhoto = savedPhotos
            throw t
        }
    }

    private val tx = object : NameLedgerTx {
        override fun currentPolicy() = this@InMemoryNameLedger.policy
        override fun fixPolicy(p: SuffixPolicy) { this@InMemoryNameLedger.policy = p }
        override fun assigned(photoId: String) = byPhoto[photoId]
        override fun nextSeq(bucket: String): Long =
            Math.addExact(highWater.getOrDefault(bucket, 0L), 1L).also { highWater[bucket] = it }
        override fun insert(a: NameOutcome.Assigned) {
            check(byPhoto.values.none { it.plannedName == a.plannedName || (it.bucket == a.bucket && it.seq == a.seq) })
            check(byPhoto.putIfAbsent(a.photoId, a.copy(reused = false)) == null)
        }
    }

    /** Photo deletion removes the photo's name row; the high-water counter (bucket text + number only) stays. */
    fun deletePhoto(photoId: String): Unit = synchronized(lock) { byPhoto.remove(photoId) }
    fun highWater(bucket: String): Long = synchronized(lock) { highWater.getOrDefault(bucket, 0L) }
}
