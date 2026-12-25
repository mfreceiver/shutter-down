// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.FrozenEndpoint
import cn.vectory.shutterdown.core.ItemState
import cn.vectory.shutterdown.core.RemoteOrphan
import cn.vectory.shutterdown.core.TargetSnapshot
import cn.vectory.shutterdown.core.UploadItem
import cn.vectory.shutterdown.core.UploadJobDetail
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UploadDestinationTest {
    @Test fun `share root uses the list formatter without a trailing separator`() {
        val target = TargetSnapshot("server", "photos", "", 1)
        val item = UploadItem("i", "p", 0, target, "p.jpg", "p.jpg", null, ItemState.QUEUED)
        val job = UploadJobDetail(
            "job", target, "NAS", "photos / ", false, listOf(item), emptyList(), Instant.EPOCH, false,
        )
        assertEquals("建任务路径：photos", job.destinationLine(item))
        assertEquals("实际落点：photos", job.destinationLine(item.copy(attemptTarget = target)))
    }

    @Test fun `completed item uses B while manual cleanup lines use A and flag unknown locations`() {
        val original = TargetSnapshot("server-a", "photos", "root/A", 1, FrozenEndpoint("nas.example", 1445, "user", null))
        val moved = original.copy(directory = "root/B")
        val completed = UploadItem("item", "photo", 0, original, "photo.jpg", "photo.jpg", null,
            ItemState.SUCCEEDED, attemptTarget = moved)
        val job = UploadJobDetail(
            "job", original, "NAS", "photos / root/A", false, listOf(completed),
            listOf(RemoteOrphan(".sd-1.part", original), RemoteOrphan(".sd-legacy.part")), Instant.EPOCH, false,
        )

        assertEquals("实际落点：photos / root/B", job.sharedDestinationLine())
        assertEquals(
            listOf("nas.example:1445 / photos / root/A / .sd-1.part", ".sd-legacy.part（落点未知）"),
            job.remoteOrphanLines(),
        )
    }

    @Test fun `detail and reconciliation destination lines use each item's persisted location`() {
        val original = TargetSnapshot("server", "photos", "original", 1)
        val legacy = UploadItem("legacy", "p1", 0, original, "a.jpg", "a.jpg", null, ItemState.RECONCILIATION_REQUIRED)
        val attempted = legacy.copy(id = "located", attemptTarget = original.copy(share = "vault", directory = "changed"))
        val other = legacy.copy(id = "other", attemptTarget = original.copy(directory = "different"))
        val job = UploadJobDetail(
            "job", original, "NAS", "photos / original", false, listOf(legacy, attempted, other),
            emptyList(), Instant.EPOCH, false,
        )

        assertEquals("实际落点：vault / changed", job.destinationLine(attempted))
        assertEquals("实际落点：vault / changed", job.copy(items = listOf(attempted)).sharedDestinationLine())
        assertEquals("建任务路径：photos / original", job.copy(items = listOf(legacy)).sharedDestinationLine())
        assertNull(job.sharedDestinationLine())
        assertEquals(
            listOf("建任务路径：photos / original", "实际落点：vault / changed", "实际落点：photos / different"),
            job.items.map { job.destinationLine(it) },
        )
    }
}
