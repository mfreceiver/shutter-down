// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PreviewOwnerTest {
    @Rule @JvmField val temporary = TemporaryFolder()

    @Test fun closeBeforePublicationRejectsLateWorkerAndUiWrites() {
        val events = mutableListOf<String?>()
        val owner = PreviewOwner<String> { events.add(it) }
        val ticket = owner.allocate(temporary.root)
        ticket.file.writeText("generated")
        owner.close()
        assertFalse(owner.publish(ticket, "late") { true })
        owner.finish(ticket, cancelled = false)
        assertFalse(owner.whileOpen { events.add("late UI write") })
        assertEquals(listOf<String?>(null), events)
        assertFalse(ticket.file.exists())
        assertFalse(ticket.directory.exists())
    }

    @Test fun retiringOldTicketCannotClearOrDeleteNewerPreview() {
        val events = mutableListOf<String?>()
        val owner = PreviewOwner<String> { events.add(it) }
        val old = owner.allocate(temporary.root).also { it.file.writeText("old") }
        val newer = owner.allocate(temporary.root).also { it.file.writeText("new") }
        val canary = File(temporary.root, "unowned-canary").apply { writeText("keep") }
        assertTrue(owner.publish(old, "old") { true })
        assertTrue(owner.publish(newer, "new") { true })
        owner.cancel(old)
        owner.finish(old, cancelled = true)
        assertEquals(listOf("old", "new"), events)
        assertEquals("new", newer.file.readText())
        assertEquals("keep", canary.readText())
        assertFalse(old.file.exists())
        owner.close()
        assertFalse(newer.file.exists())
        assertEquals("keep", canary.readText())
    }

    @Test fun leaseDefersCloseCleanupUntilConsumerHasExited() {
        val owner = PreviewOwner<String> { }
        val ticket = owner.allocate(temporary.root).also { it.file.writeText("preview bytes") }
        assertTrue(owner.publish(ticket, "preview") { true })
        val lease = requireNotNull(owner.borrow { it == "preview" })
        owner.close()
        assertNull(owner.borrow { true })
        assertEquals("preview bytes", lease.file.readText())
        assertTrue(ticket.directory.exists())
        lease.close()
        lease.close()
        assertFalse(ticket.file.exists())
        assertFalse(ticket.directory.exists())
    }

    @Test fun cancelledAtPublicationGateDoesNotReplaceExistingPreview() {
        val events = mutableListOf<String?>()
        val owner = PreviewOwner<String> { events.add(it) }
        val original = owner.allocate(temporary.root).also { it.file.writeText("current") }
        val rejected = owner.allocate(temporary.root).also { it.file.writeText("cancelled") }
        assertTrue(owner.publish(original, "current") { true })
        assertFalse(owner.publish(rejected, "cancelled") { false })
        owner.finish(rejected, cancelled = true)
        assertEquals(listOf("current"), events)
        assertTrue(original.file.exists())
        assertFalse(rejected.file.exists())
        owner.close()
    }

    @Test fun publicationAndCloseAreSerializedAndCloseLeavesNoPreview() {
        val enteredPublication = CountDownLatch(1)
        val releasePublication = CountDownLatch(1)
        val closeAttempted = CountDownLatch(1)
        val events = Collections.synchronizedList(mutableListOf<String?>())
        val owner = PreviewOwner<String> { value ->
            events.add(value)
            if (value != null) {
                enteredPublication.countDown()
                check(releasePublication.await(5, TimeUnit.SECONDS))
            }
        }
        val ticket = owner.allocate(temporary.root).also { it.file.writeText("generated") }
        val executor = Executors.newFixedThreadPool(2)
        try {
            val publish = executor.submit<Boolean> { owner.publish(ticket, "published") { true } }
            assertTrue(enteredPublication.await(5, TimeUnit.SECONDS))
            val close = executor.submit {
                closeAttempted.countDown()
                owner.close()
            }
            assertTrue(closeAttempted.await(5, TimeUnit.SECONDS))
            releasePublication.countDown()
            assertTrue(publish.get(5, TimeUnit.SECONDS))
            close.get(5, TimeUnit.SECONDS)
            owner.finish(ticket, cancelled = false)
            assertTrue(owner.isClosed)
            assertNull(owner.borrow { true })
            assertEquals(listOf("published", null), events.toList())
            assertFalse(ticket.file.exists())
            assertFalse(owner.whileOpen { events.add("after close") })
        } finally {
            releasePublication.countDown()
            owner.close()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun retireCurrentClearsPreviewButKeepsOwnerUsableForReRender() {
        val events = mutableListOf<String?>()
        val owner = PreviewOwner<String> { events.add(it) }
        val first = owner.allocate(temporary.root).also { it.file.writeText("first") }
        assertTrue(owner.publish(first, "first") { true })
        owner.retireCurrent { true }
        // Retiring publishes the null change and cleans the ticket, but does NOT close the owner.
        assertEquals(listOf("first", null), events.toList())
        assertFalse(first.file.exists())
        assertFalse(owner.isClosed)
        val second = owner.allocate(temporary.root).also { it.file.writeText("second") }
        assertTrue(owner.publish(second, "second") { true })
        // A predicate mismatch leaves the current preview alone.
        owner.retireCurrent { false }
        assertEquals(listOf("first", null, "second"), events.toList())
        assertTrue(second.file.exists())
        owner.close()
        assertFalse(second.file.exists())
    }
}
