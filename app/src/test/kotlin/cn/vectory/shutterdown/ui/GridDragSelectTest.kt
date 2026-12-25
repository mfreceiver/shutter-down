// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GridDragSelectTest {
    private val padding = PaddingValues(start = 12.dp, top = 96.dp, end = 20.dp, bottom = 88.dp)
    private val density = Density(1f)
    private val items = listOf(
        Item("header", IntOffset.Zero, IntSize(208, 32)),
        Item("first", IntOffset(0, 40), IntSize(100, 100)),
        Item("second", IntOffset(108, 40), IntSize(100, 100)),
    )
    private val photoKeys = setOf("first", "second")

    @Test fun `LTR hits both columns and excludes the left and right padding`() {
        assertEquals("first", hitAt(12f, 146f))
        assertEquals("second", hitAt(219f, 146f))
        assertNull(hitAt(11f, 146f))
        assertNull(hitAt(220f, 146f))
    }

    @Test fun `library top padding is subtracted before hitting the first photo row`() {
        assertEquals(Offset(8f, 40f), gridItemPosition(Offset(20f, 136f), padding, LayoutDirection.Ltr, density))
        assertNull(hitAt(20f, 95f))
        assertEquals("first", hitAt(20f, 136f))
    }

    @Test fun `RTL uses physical left padding and item positions already mirrored by Compose`() {
        val rtlItems = listOf(
            Item("first", IntOffset(108, 40), IntSize(100, 100)),
            Item("second", IntOffset(0, 40), IntSize(100, 100)),
        )
        fun rtlHit(x: Float): String? {
            val position = gridItemPosition(Offset(x, 146f), padding, LayoutDirection.Rtl, density)
            return rtlItems.firstNotNullOfOrNull { itemKeyAt(position, it.offset, it.size, it.key, photoKeys) }
        }
        assertEquals("second", rtlHit(20f))
        assertEquals("first", rtlHit(227f))
        assertNull(rtlHit(19f))
        assertNull(rtlHit(228f))
    }

    @Test fun `column gap row gap and group header are not selectable`() {
        assertNull(hitAt(112f, 146f))
        assertNull(hitAt(20f, 128f))
        assertNull(hitAt(20f, 116f))
    }

    @Test fun `scrolled item offsets may be negative and need no extra scroll correction`() {
        val photo = Item("first", IntOffset(0, -70), IntSize(100, 100))
        val position = gridItemPosition(Offset(20f, 40f), padding, LayoutDirection.Ltr, density)
        assertEquals("first", itemKeyAt(position, photo.offset, photo.size, photo.key, photoKeys))
    }

    @Test fun `padding is rounded to whole pixels like Compose measurement`() {
        val fractionalPadding = PaddingValues(start = 9.dp, top = 73.dp)
        val position = gridItemPosition(Offset(12f, 95f), fractionalPadding, LayoutDirection.Ltr, Density(1.3f))
        assertEquals(Offset.Zero, position)
    }

    private fun hitAt(x: Float, y: Float): String? {
        val position = gridItemPosition(Offset(x, y), padding, LayoutDirection.Ltr, density)
        return items.firstNotNullOfOrNull { itemKeyAt(position, it.offset, it.size, it.key, photoKeys) }
    }

    private data class Item(
        val key: String,
        val offset: IntOffset,
        val size: IntSize,
    )
}
