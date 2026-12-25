// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SendSelectionTest {
    @Test fun `a new selection of the same photo survives an old completion`() {
        val old = SelectionState(listOf("a"), setOf("a"))
        val current = LibraryBrowserState(selection = old.copy())
        assertEquals(current, selectionAfterSend(current, setOf("a"), old))
    }

    @Test fun `success removes only sent ids and preserves later selection`() {
        val state = LibraryBrowserState(selection = SelectionState(listOf("a", "b", "c"), setOf("a", "b", "c")))
        assertEquals(setOf("b", "c"), selectionAfterSend(state, setOf("a", "missing")).selection?.selected)
    }

    @Test fun `success exits selection only when no selected ids remain`() {
        val state = LibraryBrowserState(selection = SelectionState(listOf("a"), setOf("a")))
        assertNull(selectionAfterSend(state, setOf("a")).selection)
        assertEquals(LibraryBrowserState(), selectionAfterSend(LibraryBrowserState(), setOf("a")))
    }
}
