// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.Asset
import cn.vectory.shutterdown.core.CaptureTime
import cn.vectory.shutterdown.core.Fingerprint
import cn.vectory.shutterdown.core.LibraryGroupMode
import cn.vectory.shutterdown.core.LibraryView
import cn.vectory.shutterdown.core.PendingSendTarget
import cn.vectory.shutterdown.core.Photo
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.SourceDeleteState
import cn.vectory.shutterdown.core.Target
import cn.vectory.shutterdown.core.SourceEvidence
import cn.vectory.shutterdown.core.TimeConfidence
import cn.vectory.shutterdown.core.TimeSource
import cn.vectory.shutterdown.core.UploadJobCounts
import cn.vectory.shutterdown.core.UploadJobSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/** 主界面（2026-11-03 底部双 tab 定稿）纯 UI 状态映射测试：FAB、上传聚合、顶栏标题、待上传分组。 */
class LibraryUiLogicTest {

    // ---- 顶栏动作映射（v0.1.4）----

    @Test fun `top bar actions never put settings or upload outside their tab and cancel is not a right-side action`() {
        for (view in LibraryView.values()) for (selecting in listOf(false, true)) {
            val actions = libraryTopBarActions(view, selecting)
            assertEquals("settings only on home idle", view == LibraryView.HOME && !selecting, LibraryTopBarAction.SETTINGS in actions)
            assertEquals("upload only on pending idle", view == LibraryView.PENDING_UPLOAD && !selecting, LibraryTopBarAction.UPLOAD in actions)
        }
    }

    // ---- 「送入待上传」右下角悬浮按钮三态（2026-11-08）----

    @Test fun `send fab is hidden unless library tab is selecting`() {
        assertEquals(SendFabState.HIDDEN, sendFabState(LibraryView.LIBRARY, null))
        for (view in listOf(LibraryView.HOME, LibraryView.PENDING_UPLOAD)) {
            assertEquals(SendFabState.HIDDEN, sendFabState(view, null))
            assertEquals(SendFabState.HIDDEN, sendFabState(view, 3))
        }
    }

    @Test fun `send fab is disabled with zero selected and enabled with one or more`() {
        assertEquals(SendFabState.DISABLED, sendFabState(LibraryView.LIBRARY, 0))
        assertEquals(SendFabState.ENABLED, sendFabState(LibraryView.LIBRARY, 1))
        assertEquals(SendFabState.ENABLED, sendFabState(LibraryView.LIBRARY, 42))
    }

    @Test fun `send fab keeps last visible look while hiding but click needs current enabled`() {
        // 退出动画期间（current=HIDDEN）外观沿用最后可见态，避免先变灰再淡出……
        assertEquals(SendFabState.ENABLED, sendFabDisplayState(SendFabState.HIDDEN, SendFabState.ENABLED))
        assertEquals(SendFabState.DISABLED, sendFabDisplayState(SendFabState.DISABLED, SendFabState.ENABLED))
        assertEquals(SendFabState.ENABLED, sendFabDisplayState(SendFabState.ENABLED, SendFabState.DISABLED))
        // ……但点击只认当前态：HIDDEN / DISABLED 都不得触发发送。
        assertTrue(sendFabClickAllowed(SendFabState.ENABLED))
        assertFalse(sendFabClickAllowed(SendFabState.HIDDEN))
        assertFalse(sendFabClickAllowed(SendFabState.DISABLED))
    }

    // ---- 窄屏 tab 条与 FAB 避让（2026-11-08）----

    @Test fun `tab bar is centered on wide screens and start aligned on narrow ones`() {
        assertEquals(356f, FloatingBarGeometry.MIN_CENTERED_WIDTH_DP, 0f)
        assertEquals(TabBarPlacement.CENTER, tabBarPlacement(360f))
        assertEquals(TabBarPlacement.CENTER, tabBarPlacement(412f))
        assertEquals(TabBarPlacement.CENTER, tabBarPlacement(356f))
        assertEquals(TabBarPlacement.START, tabBarPlacement(355f))
        assertEquals(TabBarPlacement.START, tabBarPlacement(320f))
    }

    @Test fun `centered tab bar never overlaps the fab and start aligned one fits down to 292dp`() {
        val g = FloatingBarGeometry
        var w = 300f
        while (w <= 1000f) {
            val fabLeft = w - g.FAB_END_DP - g.FAB_SIZE_DP
            when (tabBarPlacement(w)) {
                TabBarPlacement.CENTER -> assertTrue("w=$w", (w + g.TAB_BAR_WIDTH_DP) / 2f + g.MIN_GAP_DP <= fabLeft + 1e-3f)
                TabBarPlacement.START -> assertTrue("w=$w", g.FAB_END_DP + g.TAB_BAR_WIDTH_DP + g.MIN_GAP_DP <= fabLeft)
            }
            w += 1f
        }
    }

    // ---- 拖选范围泛型（导入源浏览页用 Long mediaId）----

    @Test fun `drag select range works on long ids in both directions`() {
        val order = listOf(10L, 20L, 30L, 40L, 50L)
        assertEquals(listOf(20L, 30L, 40L), dragSelectRange(order, 20L, 40L))
        assertEquals(listOf(20L, 30L, 40L), dragSelectRange(order, 40L, 20L))
        assertEquals(listOf(30L), dragSelectRange(order, 30L, 30L))
        assertEquals(setOf(10L, 20L, 30L), applyDragRange(setOf(10L), listOf(20L, 30L), add = true))
        assertEquals(setOf(10L), applyDragRange(setOf(10L, 20L, 30L), listOf(20L, 30L), add = false))
    }

    // ---- 上传聚合：可推进（startable）任务判定与排序 ----

    private fun job(id: String, unresolved: Int, startable: Int = unresolved, createdAt: Instant = Instant.EPOCH) =
        UploadJobSummary(id, "目标$id", UploadJobCounts(total = unresolved, needsYou = 0, running = 0, failed = 0, done = 0, skipped = 0, unresolved = unresolved, startable = startable), createdAt)

    @Test fun `only jobs with startable items are startable`() {
        val jobs = listOf(
            job("settled", unresolved = 0),
            job("pending", unresolved = 3),
        )
        assertEquals(listOf("pending"), pendingUploadJobIds(jobs))
    }

    // 2026-11-03：unresolved>0 但无可推进项（全部 FAILED/待核对/冲突/时间未知）的任务
    // 不得让 FAB 误亮——runJob 对这些状态无动作，点了只会报"没有待上传"。
    @Test fun `unresolved but not startable jobs never light the upload fab`() {
        val jobs = listOf(
            job("blocked", unresolved = 2, startable = 0), // e.g. FAILED + RECONCILIATION_REQUIRED
        )
        assertEquals(2, jobs[0].counts.unresolved) // presentation still reports it
        assertEquals(emptyList<String>(), pendingUploadJobIds(jobs))
    }

    // 2026-11-04 "失败后直接重新上传"：仅剩失败项的任务也让聚合上传入口覆盖到
    // （runJobIds 会先经 queue.retry 重新入队失败项再 runJob）。
    @Test fun `jobs with only settled failures are covered by upload`() {
        val failedOnly = UploadJobSummary("failed", "目标failed",
            UploadJobCounts(total = 1, needsYou = 0, running = 0, failed = 1, done = 0, skipped = 0, unresolved = 1, startable = 0, failedSettled = 1, failedAutoRetryable = 1),
            Instant.EPOCH)
        assertEquals(listOf("failed"), pendingUploadJobIds(listOf(failedOnly)))
    }

    // 2026-11-04：FAILED+RENAME_ISSUED（未决提交）也纳入「上传」入口自动恢复——
    // failedAutoRetryable>0 即覆盖（引擎 recoverAfterRenameIssued，证明不了归属转人工核对）。
    @Test fun `jobs with only rename issued failures are covered by upload`() {
        val riOnly = UploadJobSummary("ri", "目标ri",
            UploadJobCounts(total = 1, needsYou = 0, running = 0, failed = 1, done = 0, skipped = 0, unresolved = 1, startable = 0, failedSettled = 0, failedAutoRetryable = 1),
            Instant.EPOCH)
        assertEquals(listOf("ri"), pendingUploadJobIds(listOf(riOnly)))
    }

    @Test fun `all settled means nothing to start`() {
        val jobs = listOf(job("a", unresolved = 0), job("b", unresolved = 0))
        assertEquals(emptyList<String>(), pendingUploadJobIds(jobs))
    }

    @Test fun `pending job ids order newest first`() {
        val jobs = listOf(
            job("old", unresolved = 1, createdAt = Instant.ofEpochSecond(1)),
            job("new", unresolved = 2, createdAt = Instant.ofEpochSecond(99)),
            job("mid", unresolved = 1, createdAt = Instant.ofEpochSecond(50)),
        )
        assertEquals(listOf("new", "mid", "old"), pendingUploadJobIds(jobs))
    }

    // ---- 切 tab 退出选取态（2026-11-03） ----

    @Test fun `switching tab clears selection but same-tab setView keeps it`() {
        val state = LibraryBrowserState(view = LibraryView.LIBRARY, selection = SelectionState(listOf("a"), setOf("a")))
        val switched = onSwitchView(state, LibraryView.PENDING_UPLOAD)
        assertEquals(LibraryView.PENDING_UPLOAD, switched.view)
        assertEquals("cross-tab residue must be cleared", null, switched.selection)
        val same = onSwitchView(switched, LibraryView.PENDING_UPLOAD)
        assertEquals("same-tab setView must not touch selection", switched, same)
    }

    @Test fun `launch lands on home and home has no photo bucket`() {
        assertEquals(LibraryView.HOME, LibraryBrowserState().view)
        val home = onSwitchView(LibraryBrowserState(view = LibraryView.LIBRARY, selection = SelectionState(listOf("a"), setOf("a"))), LibraryView.HOME)
        assertEquals(null, home.selection)
        assertEquals(emptyList<Photo>(), viewerPhotoList(listOf(pendingPhoto("x")), LibraryView.HOME, LibraryGroupMode.CAPTURE_TIME,
            emptySet(), emptyMap(), emptyList(), emptyList(), java.time.ZoneId.systemDefault()))
    }

    // ---- 滑动连续选择（2026-11-04）----

    private val dragOrder = listOf("a", "b", "c", "d", "e")

    @Test fun `dragSelectRange is inclusive and direction independent`() {
        assertEquals(listOf("b", "c", "d"), dragSelectRange(dragOrder, "b", "d"))
        assertEquals(listOf("b", "c", "d"), dragSelectRange(dragOrder, "d", "b"))
        assertEquals(listOf("c"), dragSelectRange(dragOrder, "c", "c"))
    }

    @Test fun `dragSelectRange is empty when either end is not a photo cell`() {
        assertEquals(emptyList<String>(), dragSelectRange(dragOrder, "b", "header:x"))
        assertEquals(emptyList<String>(), dragSelectRange(dragOrder, "zz", "b"))
    }

    @Test fun `applyDragRange adds to or removes from the drag-start base`() {
        val base = setOf("a", "c")
        assertEquals(setOf("a", "c", "b", "d"), applyDragRange(base, listOf("b", "c", "d"), add = true))
        assertEquals(setOf("a"), applyDragRange(base, listOf("b", "c", "d"), add = false))
    }

    @Test fun `reversing a drag restores cells that left the range`() {
        val base = setOf("a")
        val forward = applyDragRange(base, dragSelectRange(dragOrder, "b", "e"), add = true)
        assertEquals(setOf("a", "b", "c", "d", "e"), forward)
        val back = applyDragRange(base, dragSelectRange(dragOrder, "b", "c"), add = true)
        assertEquals(setOf("a", "b", "c"), back)
    }

    @Test fun `dragAutoScrollStep scrolls only near the edges and speeds up closer`() {
        assertEquals(0f, dragAutoScrollStep(500f, 1000f, 100f, 20f), 0.001f)
        assertEquals(-20f, dragAutoScrollStep(0f, 1000f, 100f, 20f), 0.001f)
        assertEquals(-10f, dragAutoScrollStep(50f, 1000f, 100f, 20f), 0.001f)
        assertEquals(10f, dragAutoScrollStep(950f, 1000f, 100f, 20f), 0.001f)
        assertEquals(20f, dragAutoScrollStep(1200f, 1000f, 100f, 20f), 0.001f)
        assertEquals(0f, dragAutoScrollStep(10f, 0f, 100f, 20f), 0.001f)
    }

    // ---- 返回键两次退出判定（2026-11-03 修复 Long.MIN_VALUE 溢出） ----

    @Test fun `back press awaiting window uses null sentinel`() {
        val now = 1_000_000L
        assertFalse("first press (null sentinel) must not exit", awaitingSecondBackPress(null, now))
        assertTrue(awaitingSecondBackPress(now - BACK_PRESS_WINDOW_MS, now))
        assertFalse(awaitingSecondBackPress(now - BACK_PRESS_WINDOW_MS - 1, now))
        assertFalse(awaitingSecondBackPress(now + 1, now)) // clock skew: never treat as in-window
    }

    // ---- 选取态顶栏标题 ----

    @Test fun `selection title shows selected count, tabs show semantic names`() {
        assertEquals("已选 2 张", selectionTopBarTitle(SelectionState(listOf("a", "b", "c"), setOf("a", "b")), LibraryView.LIBRARY))
        assertEquals("已选 0 张", selectionTopBarTitle(SelectionState(listOf("a"), emptySet()), LibraryView.PENDING_UPLOAD))
        assertEquals("ShutterDown", selectionTopBarTitle(null, LibraryView.HOME))
        assertEquals("图库", selectionTopBarTitle(null, LibraryView.LIBRARY))
        assertEquals("待上传", selectionTopBarTitle(null, LibraryView.PENDING_UPLOAD))
    }

    // ---- 待上传分组 ----

    private fun photo(id: String, captureDay: LocalDate? = null): Photo {
        val asset = Asset(id, File("/tmp/$id"), "image/png", 4, 3, 1, Fingerprint("sha-$id", 1))
        val time = captureDay?.let {
            CaptureTime(LocalDateTime.of(it, LocalTime.NOON), null, null, TimeSource.EXIF_DATE_TIME_ORIGINAL, TimeConfidence.CAMERA_ORIGINAL)
        }
        return Photo(id, 0, asset, null, "$id.png", "identity-$id", time, false, "$id.jpg",
            cn.vectory.shutterdown.core.LibraryState.ACTIVE, SourceEvidence.UNVERIFIED, SourceDeleteState.NOT_ELIGIBLE,
            Instant.EPOCH, null)
    }

    @Test fun `pending groups by target label newest capture first and unknown target honest`() {
        val photos = listOf(
            photo("old-nas", LocalDate.of(2026, 11, 1)),
            photo("new-nas", LocalDate.of(2026, 11, 3)),
            photo("no-time-nas"),
            photo("other"),
        )
        val targets = mapOf(
            "old-nas" to PendingSendTarget("old-nas", "srv-1|photos|shutter", "书房 NAS"),
            "new-nas" to PendingSendTarget("new-nas", "srv-1|photos|shutter", "书房 NAS"),
            "no-time-nas" to PendingSendTarget("no-time-nas", "srv-1|photos|shutter", "书房 NAS"),
        )
        val groups = pendingUploadGroups(photos, targets)
        assertEquals(listOf("书房 NAS", "未知目标"), groups.map { it.label })
        // 组内拍摄倒序、缺时间最后
        assertEquals(listOf("new-nas", "old-nas", "no-time-nas"), groups[0].photos.map { it.id })
        assertEquals(listOf("other"), groups[1].photos.map { it.id })
    }

    // 2026-11-03：同 NAS、同 displayName 但不同 share/directory 是不同目标——
    // 分组键必须是稳定身份 key（serverId|share|directory），displayName 相同不得合组。
    @Test fun `same display label but different target identity never merges`() {
        val photos = listOf(
            photo("a", LocalDate.of(2026, 11, 1)),
            photo("b", LocalDate.of(2026, 11, 2)),
            photo("c", LocalDate.of(2026, 11, 3)),
        )
        val targets = mapOf(
            "a" to PendingSendTarget("a", "srv-1|photos|shutter", "书房 NAS"),
            "b" to PendingSendTarget("b", "srv-1|photos|holiday", "书房 NAS"),
            "c" to PendingSendTarget("c", "srv-2|photos|shutter", "书房 NAS"),
        )
        val groups = pendingUploadGroups(photos, targets)
        assertEquals(3, groups.size)
        // 组间顺序 = 拍摄日期倒序后的首次出现顺序（c→b→a）
        assertEquals(listOf("c"), groups[0].photos.map { it.id })
        assertEquals(listOf("b"), groups[1].photos.map { it.id })
        assertEquals(listOf("a"), groups[2].photos.map { it.id })
    }

    // 2026-11-03：同 label 多组（同 NAS 两目录 / 同昵称两 NAS）时，组头 LazyGrid key
    // 必须互异——组携带的稳定身份 key 互异而 label 相同，就是这条回归钉住的形状。
    @Test fun `groups with the same label carry distinct identity keys`() {
        val photos = listOf(
            photo("a", LocalDate.of(2026, 11, 1)),
            photo("b", LocalDate.of(2026, 11, 2)),
            photo("c", LocalDate.of(2026, 11, 3)),
        )
        val targets = mapOf(
            "a" to PendingSendTarget("a", "srv-1|photos|shutter|v1|h1|445", "书房 NAS"),
            "b" to PendingSendTarget("b", "srv-1|photos|holiday|v1|h1|445", "书房 NAS"),
            "c" to PendingSendTarget("c", "srv-2|photos|shutter|v1|h2|445", "书房 NAS"),
        )
        val groups = pendingUploadGroups(photos, targets)
        assertEquals(listOf("书房 NAS", "书房 NAS", "书房 NAS"), groups.map { it.label })
        val headerKeys = groups.map { "header:${it.key}" }
        assertEquals("same-label groups must still have unique LazyGrid header keys",
            headerKeys.size, headerKeys.toSet().size)
        assertEquals("srv-1|photos|shutter|v1|h1|445", groups.first { g -> g.photos.any { it.id == "a" } }.key)
    }
}

// 顶层共享测试工厂：同文件多个测试类（LibraryUiLogicTest / PendingUploadServerGroupsTest /
// PhotoViewerLogicTest）都需要最小 Photo。
private fun pendingPhoto(id: String, captureDay: LocalDate? = null): Photo {
    val asset = Asset(id, File("/tmp/$id"), "image/png", 4, 3, 1, Fingerprint("sha-$id", 1))
    val time = captureDay?.let {
        CaptureTime(LocalDateTime.of(it, LocalTime.NOON), null, null, TimeSource.EXIF_DATE_TIME_ORIGINAL, TimeConfidence.CAMERA_ORIGINAL)
    }
    return Photo(id, 0, asset, null, "$id.png", "identity-$id", time, false, "$id.jpg",
        cn.vectory.shutterdown.core.LibraryState.ACTIVE, SourceEvidence.UNVERIFIED, SourceDeleteState.NOT_ELIGIBLE,
        Instant.EPOCH, null)
}

// ---- 待上传双层分组（2026-11-04）：先按服务器、组内再按目标，内层 `目标昵称@服务器昵称` ----

private fun server(id: String, name: String) = Server(id, name, "host-$id", 445, "u")
private fun targetDef(id: String, serverId: String, share: String, dir: String, label: String) =
    Target(id, serverId, share, dir, label)

class PendingUploadServerGroupsTest {

    @Test fun `outer groups by server, inner headers read target@server`() {
        val photos = listOf(pendingPhoto("a", LocalDate.of(2026, 11, 1)), pendingPhoto("b", LocalDate.of(2026, 11, 2)))
        val pending = mapOf(
            "a" to PendingSendTarget("a", "srv-1|photos|shutter|v1|h1|445", "旧书房"),
            "b" to PendingSendTarget("b", "srv-1|photos|holiday|v1|h1|445", "旧书房"),
        )
        val servers = listOf(server("srv-1", "书房 NAS"))
        val targets = listOf(
            targetDef("t1", "srv-1", "photos", "shutter", "家庭相册"),
            targetDef("t2", "srv-1", "photos", "holiday", "假期"),
        )
        val groups = pendingUploadServerGroups(photos, pending, servers, targets)
        assertEquals(1, groups.size)
        assertEquals("srv-1", groups[0].serverKey)
        assertEquals("书房 NAS", groups[0].serverLabel)
        assertEquals(listOf("假期@书房 NAS", "家庭相册@书房 NAS"), groups[0].targets.map { it.label })
        assertEquals(listOf("b"), groups[0].targets[0].photos.map { it.id })
        assertEquals(listOf("a"), groups[0].targets[1].photos.map { it.id })
        // 2026-11-05：目标标题栏显示该目标下未结项照片总数（按组内照片数：中性文案「共 N 张」）。
        assertEquals(listOf("共 1 张", "共 1 张"), groups[0].targets.map { it.countText })
    }

    @Test fun `target header count text is the number of photos in the group`() {
        val photos = (1..12).map { pendingPhoto("p$it", LocalDate.of(2026, 11, 1)) } + pendingPhoto("q", LocalDate.of(2026, 11, 2))
        val pending = photos.associate {
            it.id to PendingSendTarget(it.id, if (it.id == "q") "srv-1|photos|b|v1|h|445" else "srv-1|photos|a|v1|h|445", "NAS")
        }
        val groups = pendingUploadServerGroups(photos, pending, listOf(server("srv-1", "NAS")), emptyList())
        assertEquals(setOf("共 12 张", "共 1 张"), groups.single().targets.map { it.countText }.toSet())
        assertEquals("共 1 张", pendingUploadGroups(listOf(pendingPhoto("u")), emptyMap()).single().countText)
    }

    @Test fun `different servers split outer groups in first-appearance order`() {
        val photos = listOf(pendingPhoto("a", LocalDate.of(2026, 11, 1)), pendingPhoto("b", LocalDate.of(2026, 11, 2)))
        val pending = mapOf(
            "a" to PendingSendTarget("a", "srv-1|photos|s|v1|h1|445", "NAS1"),
            "b" to PendingSendTarget("b", "srv-2|photos|s|v1|h2|445", "NAS2"),
        )
        val groups = pendingUploadServerGroups(photos, pending,
            listOf(server("srv-1", "一号"), server("srv-2", "二号")), emptyList())
        assertEquals(listOf("二号", "一号"), groups.map { it.serverLabel })
        // 目标定义缺失（已删/改路径）→ 目标昵称诚实回退「未知目标」，不冒认归属
        assertEquals("未知目标@二号", groups[0].targets[0].label)
    }

    @Test fun `deleted server falls back to frozen snapshot label, unknown stays unknown`() {
        val photos = listOf(pendingPhoto("a"), pendingPhoto("u"))
        val pending = mapOf("a" to PendingSendTarget("a", "srv-x|photos|s|v1|h|445", "快照 NAS"))
        val groups = pendingUploadServerGroups(photos, pending, emptyList(), emptyList())
        assertEquals(listOf("快照 NAS", "未知目标"), groups.map { it.serverLabel })
        assertEquals("未知目标@快照 NAS", groups[0].targets[0].label)
        assertEquals("未知目标", groups[1].targets[0].label)
    }

    // 同一目标的 v1/v2（configVersion 推进）产出两个身份组但栏目名会相同——
    // 展示层以 configVersion 段追加区分，不合并组（两代任务的照片不混装），组 key 仍互异。
    @Test fun `same target v1 and v2 columns are disambiguated by config version`() {
        val photos = listOf(pendingPhoto("old", LocalDate.of(2026, 11, 1)), pendingPhoto("new", LocalDate.of(2026, 11, 2)))
        val pending = mapOf(
            "old" to PendingSendTarget("old", "srv-1|photos|shutter|v3|h1|445", "书房 NAS"),
            "new" to PendingSendTarget("new", "srv-1|photos|shutter|v7|h1|445", "书房 NAS"),
        )
        val servers = listOf(server("srv-1", "书房 NAS"))
        val targets = listOf(targetDef("t1", "srv-1", "photos", "shutter", "家庭相册"))
        val groups = pendingUploadServerGroups(photos, pending, servers, targets)
        assertEquals(1, groups.size)
        assertEquals(listOf("家庭相册@书房 NAS（v7）", "家庭相册@书房 NAS（v3）"), groups[0].targets.map { it.label })
        assertEquals(2, groups[0].targets.map { it.key }.toSet().size)
    }

    // 快照彻底无法解析（服务器已删且无冻结主机名，占位=未知目标）时，
    // 栏目名不再拼“未知目标@未知目标/未知服务器”，直接单行「未知目标」。
    @Test fun `unresolvable snapshot collapses to single unknown target line`() {
        val photos = listOf(pendingPhoto("u"))
        val pending = mapOf("u" to PendingSendTarget("u", "srv-gone|photos|s|v1||", "未知目标"))
        val groups = pendingUploadServerGroups(photos, pending, emptyList(), emptyList())
        assertEquals("未知目标", groups[0].targets[0].label)
    }
}

/** 沉浸式全屏浏览（2026-11-04）纯逻辑：标题与删除落点。 */
class PhotoViewerLogicTest {

    @Test fun `title prefers planned upload name and falls back to original`() {
        assertEquals("a.jpg", viewerTitleText(pendingPhoto("a")))
        assertEquals("noname.png", viewerTitleText(pendingPhoto("noname").copy(plannedUploadName = null)))
        assertEquals("", viewerTitleText(null))
    }

    @Test fun `delete landing clamps to adjacent page or exits when empty`() {
        assertEquals(null, viewerDeleteLanding(currentPage = 0, remainingCount = 0))
        assertEquals(0, viewerDeleteLanding(currentPage = 0, remainingCount = 2))  // 右侧顶上
        assertEquals(1, viewerDeleteLanding(currentPage = 2, remainingCount = 2))  // 末张回退左侧相邻
    }
}

/** 文件列表格子的统一竖版比例（2026-12-14：9:16 竖直版）。 */
class PhotoCellAspectRatioTest {

    @Test fun `photo cell aspect ratio is unified vertical 9 to 16`() {
        assertEquals(9f / 16f, PHOTO_CELL_ASPECT_RATIO)
        assertTrue(PHOTO_CELL_ASPECT_RATIO < 1f)
    }
}

/** 全屏查看数据集（2026-11-04）：与网格所见顺序完全一致。 */
class ViewerPhotoListTest {

    @Test fun `library view flattens group order exactly as the grid shows`() {
        val photos = listOf(
            pendingPhoto("older", LocalDate.of(2026, 11, 1)),
            pendingPhoto("newer", LocalDate.of(2026, 11, 3)),
            pendingPhoto("mid", LocalDate.of(2026, 11, 2)),
        )
        val flat = viewerPhotoList(photos, LibraryView.LIBRARY, LibraryGroupMode.CAPTURE_TIME,
            emptySet(), emptyMap(), emptyList(), emptyList(), java.time.ZoneId.systemDefault())
        assertEquals(listOf("newer", "mid", "older"), flat.map { it.id })
    }

    @Test fun `pending view flattens server then target double-layer order`() {
        val photos = listOf(
            pendingPhoto("a", LocalDate.of(2026, 11, 1)),
            pendingPhoto("b", LocalDate.of(2026, 11, 2)),
        )
        val pending = mapOf(
            "a" to PendingSendTarget("a", "srv-1|photos|shutter|v1|h1|445", "书房"),
            "b" to PendingSendTarget("b", "srv-1|photos|holiday|v1|h1|445", "书房"),
        )
        val targets = listOf(
            targetDef("t1", "srv-1", "photos", "shutter", "家庭相册"),
            targetDef("t2", "srv-1", "photos", "holiday", "假期"),
        )
        val flat = viewerPhotoList(photos, LibraryView.PENDING_UPLOAD, LibraryGroupMode.CAPTURE_TIME,
            setOf("a", "b"), pending, listOf(server("srv-1", "书房 NAS")), targets,
            java.time.ZoneId.systemDefault())
        assertEquals(listOf("b", "a"), flat.map { it.id })
    }

    @Test fun `pending view drops photos not in the pending set`() {
        val photos = listOf(pendingPhoto("in"), pendingPhoto("out"))
        val pending = mapOf("in" to PendingSendTarget("in", "srv-1|photos|s|v1|h1|445", "书房"))
        val flat = viewerPhotoList(photos, LibraryView.PENDING_UPLOAD, LibraryGroupMode.CAPTURE_TIME,
            setOf("in"), pending, listOf(server("srv-1", "书房 NAS")), emptyList(),
            java.time.ZoneId.systemDefault())
        assertEquals(listOf("in"), flat.map { it.id })
    }
}
