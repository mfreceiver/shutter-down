// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

/** Reads job views and their presentation metadata from local state. */
internal class UploadQueueQueries(
    private val store: UploadQueueStore,
    private val remotePresentation: (TargetSnapshot) -> UploadRemotePresentation,
) {
    fun summaryOf(jobId: String): UploadJobSummary? {
        val items = store.itemsOf(jobId)
        val header = store.jobHeader(jobId) ?: return null
        if (items.isEmpty()) return null
        val target = items.first().target
        return UploadJobSummary(
            jobId, store.targetLabel(target), summarizeJob(items), header.createdAt, header.targetId,
            targetPath = store.targetDisplayPath(target),
            targetName = header.targetName.orEmpty(),
        )
    }

    fun detailOf(jobId: String): UploadJobDetail? {
        val items = store.itemsOf(jobId)
        val createdAt = store.jobCreatedAt(jobId) ?: return null
        val head = items.firstOrNull() ?: return null
        val target = head.target
        val presentation = remotePresentation(head.attemptTarget ?: store.effectiveTarget(jobId, target))
        val locatedOrphans = items.flatMap { item -> item.unownedParts.map { RemoteOrphan(it.name, it.target) } }
        val legacyOrphans = store.remoteOrphanNames().map { RemoteOrphan(it) }
        return UploadJobDetail(
            jobId, target, store.targetLabel(target), store.targetDisplayPath(target),
            store.targetChangedSince(target), items,
            (locatedOrphans + legacyOrphans).distinct(), createdAt,
            replaceSupported = presentation.replaceSupported,
            debugRemote = presentation.debugRemote,
        )
    }

    fun stateCounts(items: List<UploadItem>): String =
        items.groupingBy { it.state }.eachCount().entries.joinToString(" ") { "${it.key}=${it.value}" }
}

internal fun UploadQueueStore.itemsOrNull(itemId: String): UploadItem? = try {
    load(itemId)
} catch (_: NoSuchElementException) {
    null
} catch (_: IllegalArgumentException) {
    null
}
