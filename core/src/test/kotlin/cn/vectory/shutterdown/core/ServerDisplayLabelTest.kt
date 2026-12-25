// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** Nickname (label) is the only name shown at every selection point; legacy blank nicknames fall back to host. */
class ServerDisplayLabelTest {

    private fun server(displayName: String, host: String = "192.168.1.9") =
        Server(id = "srv-1", displayName = displayName, host = host, username = "alice")

    @Test fun `saved nickname is shown as-is`() {
        assertEquals("卧室 NAS", server("卧室 NAS").displayLabel)
    }

    @Test fun `legacy blank nickname falls back to the host, never to a placeholder`() {
        assertEquals("192.168.1.9", server("").displayLabel)
        assertEquals("nas.local", server("   ", host = "nas.local").displayLabel)
    }
}
