// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

/** Production has exactly one policy: ALWAYS_SUFFIX (ADR-0001). No in-memory production ledger. */
data class NameRequest(val photoId: String, val captureTime: CaptureTime, val importOrdinal: Long)
data class AssignedName(val photoId: String, val bucket: String, val seq: Long, val plannedName: String)
interface NameLedgerTx {
    fun assigned(photoId: String): AssignedName?
    fun nextSeq(bucket: String): Long
    fun insert(assigned: AssignedName)
}
interface NameLedgerPort { fun <T> inTransaction(block: NameLedgerTx.() -> T): T }
class UploadNameAllocator(private val ledger: NameLedgerPort) {
    fun allocate(requests: List<NameRequest>): List<AssignedName> = ledger.inTransaction {
        requests.distinctBy { it.photoId }.sortedWith(compareBy<NameRequest>(
            { it.captureTime.wallClock }, { it.captureTime.subSecond }, { it.importOrdinal }
        )).map { request ->
            assigned(request.photoId) ?: run {
                require(request.captureTime.usableForNaming) { "capture time needs explicit confirmation" }
                val bucket = CaptureTimeParser.nameStem(request.captureTime)
                val seq = nextSeq(bucket)
                require(seq > 0) { "sequence exhausted" }
                AssignedName(request.photoId, bucket, seq, "$bucket-$seq.jpg").also(::insert)
            }
        }
    }
}
