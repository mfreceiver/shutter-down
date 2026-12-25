// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.security

import org.junit.Assert.*
import org.junit.Test

/** Protocol tests only: not a BiometricPrompt/device-credential lifecycle PoC. */
class BiometricRequestFenceTest {
    @Test fun onlyOneRequestMayBePending() {
        val fence = BiometricRequestFence()
        val ticket = fence.begin(7)!!
        assertNull(fence.begin(7)); assertTrue(fence.isCurrent(ticket, 7)); assertFalse(fence.isCurrent(ticket, 8))
    }

    @Test fun cancelledPromptBlocksANewPromptUntilTerminalCallback() {
        val fence = BiometricRequestFence()
        val old = fence.begin(1)!!
        fence.invalidate()
        assertNull(fence.begin(2)); assertFalse(fence.complete(old, 2))
        assertNotNull(fence.begin(2))
    }

    @Test fun oldOrDuplicateCallbackCannotConsumeNewerRequest() {
        val fence = BiometricRequestFence()
        val old = fence.begin(1)!!
        assertTrue(fence.complete(old, 1))
        val newer = fence.begin(1)!!
        assertFalse(fence.complete(old, 1)); assertTrue(fence.isCurrent(newer, 1)); assertTrue(fence.complete(newer, 1))
        assertFalse(fence.complete(newer, 1))
    }

    @Test fun epochChangeFailsClosedEvenWithoutExplicitCancellation() {
        val fence = BiometricRequestFence()
        val old = fence.begin(20)!!
        assertFalse(fence.complete(old, 21)); assertNull(fence.pending)
    }

    @Test fun unknownTicketCannotCompleteAnActivePrompt() {
        val fence = BiometricRequestFence()
        val actual = fence.begin(2)!!
        assertFalse(fence.complete(BiometricRequestFence.Ticket(actual.requestId + 1, 2), 2))
        assertTrue(fence.complete(actual, 2))
    }
}
