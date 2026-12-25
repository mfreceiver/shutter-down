// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import kotlinx.coroutines.flow.MutableSharedFlow
import java.time.Instant

/** In-memory UploadQueueStore for JVM tests of the Fake engine. */
class InMemoryUploadQueueStore : UploadQueueStore {
    class SeedPhoto(var revision: Long, var active: Boolean = true)

    val photos = LinkedHashMap<String, SeedPhoto>()
    val plannedNames = HashMap<String, String>()
    val targets = HashMap<String, TargetSnapshot>()
    val targetLabels = HashMap<String, String>()
    var configVersion = 1L
    val jobs = LinkedHashMap<String, Pair<TargetSnapshot, Instant>>()
    /** job → 冻结 targetId（同目标合单测试用，镜像 Room store 的 job 行 targetId 列）。 */
    val jobTargetIds = HashMap<String, String>()
    val items = LinkedHashMap<String, UploadItem>()
    val itemJob = HashMap<String, String>()
    val receipts = ArrayList<UploadReceipt>()
    val archivedPhotos = ArrayList<String>()
    val stagedFiles = LinkedHashMap<String, ByteArray>()
    val leases = HashMap<String, String>() // photoId -> itemId (UPLOAD holder)
    val remoteOrphans = ArrayList<String>()
    val updates = MutableSharedFlow<Unit>(extraBufferCapacity = 64)
    /** Test seam: next createJobTxn throws like the Room store's in-transaction identity re-check. */
    var failNextCreateTxn = false
    /** Test seams: non-IOException faults simulating crash windows in the success transactions. */
    var failNextSaveReceipt: RuntimeException? = null
    var failNextArchive: RuntimeException? = null

    private fun changed() { updates.tryEmit(Unit) }

    @Synchronized
    fun seedPhoto(photoId: String, revision: Long = 1, planned: String): SeedPhoto {
        photos[photoId] = SeedPhoto(revision); plannedNames[photoId] = planned; return photos.getValue(photoId)
    }

    @Synchronized
    override fun targetSnapshot(targetId: String): TargetSnapshot? = targets[targetId]
    @Synchronized
    override fun targetLabel(snapshot: TargetSnapshot): String = targetLabels["${snapshot.serverId}"] ?: "Fake NAS"
    @Synchronized
    override fun targetChangedSince(snapshot: TargetSnapshot): Boolean = snapshot.configVersion != configVersion
    @Synchronized
    override fun validateCandidates(photoIds: List<String>): List<UploadCandidate>? {
        if (photoIds.isEmpty()) return null
        return photoIds.map { id ->
            val photo = photos[id]
            val planned = plannedNames[id]
            if (photo == null || !photo.active || planned == null || leases[id] != null) return null
            UploadCandidate(id, photo.revision, planned)
        }
    }

    @Synchronized
    override fun createJobTxn(jobId: String, targetId: String, snapshot: TargetSnapshot, createdAt: Instant, items: List<UploadItem>) {
        if (failNextCreateTxn) { failNextCreateTxn = false; throw IllegalArgumentException("target missing at enqueue") }
        jobs[jobId] = snapshot to createdAt
        jobTargetIds[jobId] = targetId
        items.forEach {
            this.items[it.id] = it; itemJob[it.id] = jobId; leases[it.photoId] = it.id
        }
        changed()
    }

    @Synchronized
    override fun jobTargetId(jobId: String): String? = jobTargetIds[jobId]

    /** 2026-11-05 当前目标解析：job 冻结 targetId → 当前 targets 映射（tests 可直接改/删该映射模拟
     *  目标编辑/删除）；targetId 缺失或映射已删返回 null（回退冻结快照）。 */
    @Synchronized
    override fun currentTargetSnapshot(jobId: String): TargetSnapshot? =
        jobTargetIds[jobId]?.let { targets[it] }

    /** 同目标合单（2026-11-05）：最新创建的、仍有未结项（[itemUnresolved]）的同 targetId 任务。 */
    @Synchronized
    override fun openJobIdForTarget(targetId: String): String? = jobTargetIds.entries
        .filter { it.value == targetId && items.values.any { item -> itemJob[item.id] == it.key && itemUnresolved(item) } }
        .maxByOrNull { jobs.getValue(it.key).second }?.key

    @Synchronized
    override fun appendToJobTxn(jobId: String, targetId: String, items: List<UploadItem>): Boolean {
        val job = jobs[jobId] ?: return false
        if (jobTargetIds[jobId] != targetId) return false
        if (this.items.values.none { itemJob[it.id] == jobId && itemUnresolved(it) }) return false
        items.forEach {
            check(leases[it.photoId] == null) { "photo already leased" }
            this.items[it.id] = it; itemJob[it.id] = jobId; leases[it.photoId] = it.id
        }
        changed()
        return true
    }

    @Synchronized
    override fun jobIds(): List<String> = jobs.keys.toList()
    @Synchronized
    override fun jobCreatedAt(jobId: String): Instant? = jobs[jobId]?.second
    @Synchronized
    override fun itemsOf(jobId: String): List<UploadItem> = items.values.filter { itemJob[it.id] == jobId }

    @Synchronized
    override fun claimUpload(item: UploadItem): UploadItem? {
        val row = items[item.id] ?: return null
        if (!matches(item, row) || row.phase == CommitPhase.COMMITTED ||
            (leases[item.photoId] != null && leases[item.photoId] != item.id)) return null
        leases[item.photoId] = item.id
        return row.copy(leaseEpoch = row.leaseEpoch + 1).also { items[item.id] = it }
    }

    private fun matches(item: UploadItem, row: UploadItem): Boolean =
        item.leaseEpoch == row.leaseEpoch && item.journalVersion == row.journalVersion && item.persistedPhase == row.phase

    @Synchronized
    override fun releaseUploadLease(item: UploadItem) {
        if (items[item.id]?.let { matches(item, it) } == true && leases[item.photoId] == item.id)
            leases.remove(item.photoId)
    }

    @Synchronized
    override fun writeStaged(localName: String, bytes: ByteArray): FileDigest {
        stagedFiles[localName] = bytes
        return FileDigest(Digests.fingerprint(bytes).sha256, bytes.size.toLong())
    }

    @Synchronized
    override fun deleteStaged(localName: String) { stagedFiles.remove(localName) }
    @Synchronized
    override fun stagedBytes(localName: String): ByteArray? = stagedFiles[localName]
    @Synchronized
    override fun remoteOrphanNames(): List<String> = remoteOrphans.toList()
    @Synchronized
    override fun sweepUnarchivedReceipts(): ReceiptSweepReport {
        var archived = 0
        var pending = 0
        for (receipt in receipts.toList()) {
            val photo = photos[receipt.photoId] ?: continue
            if (!photo.active || receipt.photoId in archivedPhotos) continue
            // same CAS rule as Room: the UPLOAD lease must still point at this item (holder_ref == itemId)
            if (leases[receipt.photoId] == receipt.itemId) { archiveAfterReceipt(receipt); archived++ } else pending++
        }
        return ReceiptSweepReport(archived, pending)
    }
    override fun jobUpdates(): MutableSharedFlow<Unit> = updates

    /** Builds persisted crash/legacy fixtures without exercising the worker write path. */
    @Synchronized
    fun seedJournal(item: UploadItem) {
        items[item.id] = item.copy(persistedPhase = item.phase)
    }

    @Synchronized
    override fun save(item: UploadItem): UploadItem {
        val row = items.getValue(item.id)
        if (!matches(item, row) || leases[item.photoId] != item.id) throw UploadFencedException()
        return item.copy(journalVersion = row.journalVersion + 1, persistedPhase = item.phase).also {
            items[item.id] = it
            changed()
        }
    }
    @Synchronized
    override fun load(itemId: String): UploadItem = items.getValue(itemId)
    @Synchronized
    override fun saveReceipt(item: UploadItem, receipt: UploadReceipt): UploadItem {
        failNextSaveReceipt?.let { throw it.also { failNextSaveReceipt = null } }
        val done = save(item)
        receipts += receipt
        return done
    }
    @Synchronized
    override fun archiveAfterReceipt(receipt: UploadReceipt) {
        failNextArchive?.let { throw it.also { failNextArchive = null } }
        archivedPhotos += receipt.photoId; leases.remove(receipt.photoId); changed()
    }
    @Synchronized
    override fun photoStillFrozen(item: UploadItem): Boolean =
        photos[item.photoId]?.revision == item.photoRevision && leases[item.photoId] == item.id &&
            items[item.id]?.let { matches(item, it) } == true
    @Synchronized
    override fun stagedIntact(staged: StagedJpeg): Boolean =
        stagedBytes(staged.localName)?.let { Digests.fingerprint(it) == staged.fingerprint } == true
}
