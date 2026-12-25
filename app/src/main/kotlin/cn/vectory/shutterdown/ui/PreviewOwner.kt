// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runInterruptible
import java.io.File
import java.io.IOException
import java.util.UUID

/** App-cache ownership only. No vault asset, source URI, database, or Android lifecycle dependency. */
internal class PreviewOwner<T>(private val onChange: (T?) -> Unit) {
    private val monitor = Any()
    private var closed = false
    private var current: Ticket<T>? = null

    internal class Ticket<T> internal constructor(
        internal val owner: PreviewOwner<T>,
        internal val directory: File,
        val file: File,
    ) {
        internal var value: T? = null
        internal var published = false
        internal var retired = false
        internal var readers = 0
        internal var cleanupClaimed = false
    }

    internal class Lease<T> internal constructor(
        internal val ticket: Ticket<T>,
        val value: T,
    ) : AutoCloseable {
        val file: File get() = ticket.file
        internal var released = false
        override fun close() = ticket.owner.release(this)
    }

    val isClosed: Boolean get() = synchronized(monitor) { closed }

    /** The UI transition and close share this lock. Closing itself emits one final null preview. */
    fun whileOpen(action: () -> Unit): Boolean = synchronized(monitor) {
        if (closed) false else { action(); true }
    }

    fun allocate(cacheDir: File): Ticket<T> = synchronized(monitor) {
        check(!closed) { "preview owner is closed" }
        // mkdir success proves this invocation owns this UUID namespace. Never reuse an existing path.
        val directory = File(cacheDir, "m0-render-${UUID.randomUUID()}")
        if (!directory.mkdir()) throw IOException("private preview workspace allocation failed")
        Ticket(this, directory, File(directory, "preview.png"))
    }

    /**
     * The active check is the publication linearization point under the close lock.
     * Cancellation racing after this check may admit publication, but finish/completion retires only
     * that ticket. It does not promise rollback of a database commit or immediate native interruption.
     */
    fun publish(ticket: Ticket<T>, value: T, active: () -> Boolean): Boolean {
        var retired: Ticket<T>? = null
        val accepted = synchronized(monitor) {
            require(ticket.owner === this)
            if (closed || ticket.retired || ticket.published || !active()) false else {
                retired = current?.also { it.retired = true }
                ticket.value = value
                ticket.published = true
                current = ticket
                onChange(value)
                true
            }
        }
        retired?.let(::cleanup)
        return accepted
    }

    /** A save holds a lease until its stream consumer exits; close cannot unlink its input early. */
    fun borrow(predicate: (T) -> Boolean): Lease<T>? = synchronized(monitor) {
        if (closed) return@synchronized null
        val ticket = current ?: return@synchronized null
        val value = ticket.value ?: return@synchronized null
        if (ticket.retired || !predicate(value)) return@synchronized null
        ticket.readers++
        Lease(ticket, value)
    }

    fun discard(lease: Lease<T>) = retire(lease.ticket)

    /**
     * S7 Review→Adjusting: retires the currently published preview through the normal cleanup path
     * (publishing a null change). Unlike close(), the owner stays usable for a later re-render.
     */
    fun retireCurrent(predicate: (T) -> Boolean) {
        var target: Ticket<T>? = null
        synchronized(monitor) {
            if (closed) return
            val ticket = current ?: return
            val value = ticket.value ?: return
            if (ticket.retired || !predicate(value)) return
            target = ticket
        }
        target?.let(::retire)
    }

    fun finish(ticket: Ticket<T>, cancelled: Boolean) {
        val shouldRetire = synchronized(monitor) {
            require(ticket.owner === this)
            cancelled || closed || !ticket.published
        }
        if (shouldRetire) retire(ticket)
    }

    fun cancel(ticket: Ticket<T>) = retire(ticket)

    private fun retire(ticket: Ticket<T>) {
        synchronized(monitor) {
            require(ticket.owner === this)
            ticket.retired = true
            if (current === ticket) {
                current = null
                if (!closed) onChange(null)
            }
        }
        cleanup(ticket)
    }

    private fun release(lease: Lease<T>) {
        synchronized(monitor) {
            require(lease.ticket.owner === this)
            if (lease.released) return
            lease.released = true
            check(lease.ticket.readers > 0)
            lease.ticket.readers--
        }
        cleanup(lease.ticket)
    }

    fun close() {
        val retired = synchronized(monitor) {
            if (closed) return
            closed = true
            val old = current
            current = null
            old?.retired = true
            onChange(null)
            old
        }
        retired?.let(::cleanup)
        // Unpublished workers still own their namespaces. Their finally runs after codec return.
    }

    private fun cleanup(ticket: Ticket<T>) {
        val claimed = synchronized(monitor) {
            if (!ticket.retired || ticket.readers != 0 || ticket.cleanupClaimed) false else {
                ticket.cleanupClaimed = true
                true
            }
        }
        if (!claimed) return
        // No recursive deletion and no global/current preview lookup. Only this proven UUID's file
        // and now-empty directory are eligible. A filesystem refusal is not a process-death guarantee.
        ticket.file.delete()
        ticket.directory.delete()
    }
}

/** Structured cancellation bridges to the blocking codec; native code may return only much later. */
internal suspend fun <T> renderOwnedPreview(
    owner: PreviewOwner<T>,
    cacheDir: File,
    render: (File) -> T?,
): Boolean {
    val context = currentCoroutineContext()
    context.ensureActive()
    val ticket = owner.allocate(cacheDir)
    val job = context.job
    // Public completion hook covers cancellation after finally's last active check. It cannot touch
    // a later ticket and runs only after this structured worker has stopped using its output.
    job.invokeOnCompletion { if (job.isCancelled) owner.cancel(ticket) }
    try {
        context.ensureActive()
        val value = runInterruptible { render(ticket.file) }
        context.ensureActive()
        return value != null && owner.publish(ticket, value) { job.isActive }
    } finally {
        owner.finish(ticket, cancelled = job.isCancelled || !job.isActive)
    }
}
