// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.security

/** Main-thread confined prompt protocol, independently testable without an Android prompt or a second UI lock. */
class BiometricRequestFence {
    data class Ticket(val requestId: Long, val lockEpoch: Long)
    var pending: Ticket? = null
        private set
    private var sequence = 0L
    private var valid = false

    /** A cancelled request remains pending until its terminal callback; no overlapping prompts. */
    fun begin(lockEpoch: Long): Ticket? {
        if (pending != null) return null
        check(sequence != Long.MAX_VALUE) { "authentication request sequence exhausted" }
        return Ticket(++sequence, lockEpoch).also { pending = it; valid = true }
    }

    fun invalidate() { valid = false }

    fun isCurrent(ticket: Ticket, lockEpoch: Long): Boolean = valid && pending == ticket && ticket.lockEpoch == lockEpoch

    /** Old/duplicate callbacks cannot consume a newer pending ticket or grant its authority. */
    fun complete(ticket: Ticket, lockEpoch: Long): Boolean {
        if (pending != ticket) return false
        val accepted = isCurrent(ticket, lockEpoch)
        pending = null
        valid = false
        return accepted
    }
}
