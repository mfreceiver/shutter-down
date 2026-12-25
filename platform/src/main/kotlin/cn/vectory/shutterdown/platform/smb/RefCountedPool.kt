// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.smb

import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * One current entry per key. A reservation counts as a borrower even during creation and health
 * checks. Only state transitions take the pool monitor; network calls serialize per entry.
 */
internal class RefCountedPool<K : Any, V : Any>(
    private val lingerMillis: Long = 0,
    private val schedule: (Long, () -> Unit) -> (() -> Unit) = ::schedulePoolExpiry,
    private val healthy: (V) -> Boolean = { true },
    private val doomedBy: (Throwable) -> Boolean = { true },
    private val validateKey: (K) -> Unit = {},
    private val close: (V) -> Unit,
) {
    private val entries = mutableMapOf<K, Entry<V>>()

    private class Entry<V> {
        var users = 0
        /** Written under the entry lock, read under the pool lock: volatile keeps that hand-off explicit. */
        @Volatile var value: V? = null
        var idle: Idle? = null
    }

    private class Idle {
        var cancel: () -> Unit = {}
    }

    private class Borrow<K, V>(val key: K, val entry: Entry<V>, val value: V)

    fun <T> withResource(key: K, createIfAbsent: (K) -> V, block: (V) -> T): T =
        useResource(key, createIfAbsent, block)

    suspend fun <T> withResourceSuspending(key: K, createIfAbsent: (K) -> V, block: suspend (V) -> T): T =
        useResource(key, createIfAbsent) { block(it) }

    /** Takes ownership of a resource built outside the pool, even when its key has been retired. */
    fun replace(key: K, value: V) {
        val entry = Entry<V>().apply {
            this.value = value
            users = 1
        }
        var failure: Throwable? = null
        try {
            val expired = synchronized(this) {
                validateKey(key)
                val previous = entries[key]
                if (previous != null) detach(key, previous)
                entries[key] = entry
                previous?.takeIf { it.users == 0 }?.value
            }
            if (expired != null) close(expired)
        } catch (t: Throwable) {
            failure = t
            throw t
        } finally {
            release(key, entry, failure)
        }
    }

    fun evictWhere(predicate: (K) -> Boolean) {
        val expired = synchronized(this) {
            val matches = entries.filterKeys(predicate)
            for ((key, entry) in matches) detach(key, entry)
            matches.values.filter { it.users == 0 }.mapNotNull { it.value }
        }
        expired.forEach(close)
    }

    private fun detach(key: K, entry: Entry<V>) {
        if (entries[key] !== entry) return
        entries.remove(key)
        entry.idle?.cancel?.invoke()
        entry.idle = null
    }

    private fun current(key: K, entry: Entry<V>): Boolean = synchronized(this) {
        validateKey(key)
        entries[key] === entry
    }

    private fun acquire(key: K, create: (K) -> V): Borrow<K, V> {
        while (true) {
            val entry = synchronized(this) {
                validateKey(key)
                entries.getOrPut(key, ::Entry).also {
                    it.idle?.cancel?.invoke()
                    it.idle = null
                    it.users++
                }
            }
            var borrowed = false
            var failure: Throwable? = null
            try {
                synchronized(entry) {
                    if (current(key, entry)) {
                        val existing = entry.value
                        val value = when {
                            existing == null -> create(key).also { entry.value = it }
                            healthy(existing) -> existing
                            else -> null
                        }
                        if (value == null) {
                            synchronized(this) { detach(key, entry) }
                        } else if (current(key, entry)) {
                            borrowed = true
                            return Borrow(key, entry, value)
                        }
                    }
                }
            } catch (t: Throwable) {
                failure = t
                synchronized(this) { detach(key, entry) }
                throw t
            } finally {
                if (!borrowed) release(key, entry, failure)
            }
        }
    }

    private inline fun <T> useResource(key: K, noinline create: (K) -> V, block: (V) -> T): T {
        val borrow = acquire(key, create)
        var failure: Throwable? = null
        try {
            return block(borrow.value)
        } catch (t: Throwable) {
            failure = t
            if (doomedBy(t)) synchronized(this) { detach(key, borrow.entry) }
            throw t
        } finally {
            release(borrow.key, borrow.entry, failure)
        }
    }

    private fun release(key: K, entry: Entry<V>, failure: Throwable?) {
        val expired = synchronized(this) {
            if (--entry.users != 0) return
            if (entries[key] !== entry || lingerMillis == 0L) {
                detach(key, entry)
                entry.value
            } else {
                val idle = Idle()
                entry.idle = idle
                idle.cancel = schedule(lingerMillis) { expire(key, entry, idle) }
                null
            }
        }
        if (expired != null) {
            try {
                close(expired)
            } catch (closing: Throwable) {
                if (failure == null) throw closing
                if (failure !== closing) failure.addSuppressed(closing)
            }
        }
    }

    private fun expire(key: K, entry: Entry<V>, idle: Idle) {
        val expired = synchronized(this) {
            if (entries[key] !== entry || entry.idle !== idle || entry.users != 0) return
            entries.remove(key)
            entry.idle = null
            entry.value
        }
        if (expired != null) close(expired)
    }
}

private val poolExpiryExecutor by lazy {
    ScheduledThreadPoolExecutor(2) { task ->
        Thread(task, "smb-pool-idle").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
}

internal fun schedulePoolExpiry(delayMillis: Long, expire: () -> Unit): () -> Unit {
    val task = poolExpiryExecutor.schedule(expire, delayMillis, TimeUnit.MILLISECONDS)
    return { task.cancel(false) }
}
