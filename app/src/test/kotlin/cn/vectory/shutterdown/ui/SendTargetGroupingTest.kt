// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.Target
import org.junit.Assert.assertEquals
import org.junit.Test

class SendTargetGroupingTest {
    @Test fun groupsByServerIdentityAndKeepsMissingServers() {
        val servers = listOf(Server("a", "NAS", "a", username = "u"), Server("b", "NAS", "b", username = "u"))
        val targets = listOf(Target("1", "a", "share", "one", "照片"), Target("2", "b", "share", "two", "照片"), Target("3", "missing", "s", "", "旧目标"), Target("4", "a", "s", "", "其他"))
        val groups = groupSendTargets(targets, servers)
        assertEquals(listOf("a", "b", "missing"), groups.map { it.serverId })
        assertEquals(listOf("1", "4"), groups[0].targets.map { it.id })
        assertEquals(null, groups[2].server)
    }
}

class SendTargetRecentTest {
    @Test fun recentTargetsAreUniqueKnownAndNewestFirst() {
        val targets = listOf(Target("1", "a", "s", "", "一"), Target("2", "a", "s", "", "二"))
        assertEquals(listOf("2", "1"), recentSendTargetIds(targets, listOf("missing", "2", "2", "1")))
    }

    @Test fun recentTargetsAreLimited() {
        val targets = (1..4).map { Target("$it", "a", "s", "", "$it") }
        assertEquals(listOf("4", "3", "2"), recentSendTargetIds(targets, listOf("4", "3", "2", "1")))
    }
}
