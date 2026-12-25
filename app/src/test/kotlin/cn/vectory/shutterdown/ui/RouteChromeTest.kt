// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import com.kyant.backdrop.backdrops.LayerBackdrop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

class RouteChromeTest {
    private val modes = mapOf(
        AppDestination.Library to PageChromeMode.LIBRARY_EDGE_TO_EDGE,
        AppDestination.PhotoViewer to PageChromeMode.IMMERSIVE_PHOTO,
        AppDestination.Import to PageChromeMode.GLASS_UNDER_BAR,
        AppDestination.Tasks to PageChromeMode.DOCUMENT,
        AppDestination.Settings to PageChromeMode.DOCUMENT,
        AppDestination.UploadJob to PageChromeMode.DOCUMENT,
        AppDestination.Conflict to PageChromeMode.DOCUMENT,
        AppDestination.Reconcile to PageChromeMode.DOCUMENT,
        AppDestination.ServerEdit to PageChromeMode.DOCUMENT,
        AppDestination.TargetEdit to PageChromeMode.DOCUMENT,
        AppDestination.Licenses to PageChromeMode.DOCUMENT,
        AppDestination.DebugLog to PageChromeMode.DOCUMENT,
        AppDestination.ImportSession to PageChromeMode.DOCUMENT,
        AppDestination.SourceDelete to PageChromeMode.DOCUMENT,
    )

    @Test fun `each destination has its own chrome mode`() {
        assertEquals(
            AppDestination::class.java.permittedSubclasses.orEmpty().toSet(),
            modes.keys.map { it.javaClass }.toSet(),
        )
        for ((destination, mode) in modes) {
            assertEquals(destination.route, mode, pageChromeModeFor(destination.route))
        }
        assertEquals(PageChromeMode.IMMERSIVE_PHOTO, pageChromeModeFor("photo/p1"))
        assertEquals(PageChromeMode.DOCUMENT, pageChromeModeFor(null))
    }

    @Test fun `top bar can select each page layer while routes overlap`() {
        val backdrops = PageBackdrops<Any>()
        val routes = listOf(AppDestination.Library, AppDestination.Tasks, AppDestination.Settings)
        val layers = routes.associate { it.route to Any() }
        layers.forEach(backdrops::register)
        for ((route, layer) in layers) assertSame(layer, backdrops[route])
        assertNull(backdrops[AppDestination.UploadJob.route])

        val settings = AppDestination.Settings.route
        val replacement = Any()
        backdrops.register(settings, replacement)
        backdrops.unregister(settings, layers.getValue(settings))
        assertSame(replacement, backdrops[settings])
        backdrops.unregister(settings, replacement)
        assertNull(backdrops[settings])
        assertSame(layers.getValue(AppDestination.Tasks.route), backdrops[AppDestination.Tasks.route])
    }

    @Test fun `lazy list offset and index changes invalidate the recorder draw`() {
        val state = LazyListState()
        val observer = SnapshotStateObserver { it() }
        val record = Any()
        var invalidations = 0
        var recordings = 0
        val invalidate: (Any) -> Unit = { invalidations++ }
        fun draw() = observer.observeReads(record, invalidate) {
            drawScrollingPage(state) { recordings++ }
        }
        observer.start()
        try {
            draw()
            state.requestScrollToItem(0, 10)
            Snapshot.sendApplyNotifications()
            assertEquals(1, invalidations)

            draw()
            state.requestScrollToItem(20, 10)
            Snapshot.sendApplyNotifications()
            assertEquals(2, invalidations)
            assertEquals(2, recordings)
        } finally {
            observer.stop()
            observer.clear()
        }
    }

    @Test fun `viewer banner moves with the chrome between safe top and document top`() {
        val safeTop = 24.dp
        val documentTop = 96.dp
        assertEquals(safeTop, statusBannerTopPadding(safeTop, documentTop, 0f))
        assertEquals(60.dp, statusBannerTopPadding(safeTop, documentTop, 0.5f))
        assertEquals(documentTop, statusBannerTopPadding(safeTop, documentTop, 1f))
    }

    @Test fun `bar bottom uses fallback until measured height includes more than minimum`() {
        assertEquals(64.dp, effectiveFloatingBarBottom(0.dp, 0.dp))
        assertEquals(88.dp, effectiveFloatingBarBottom(24.dp, 0.dp))
        assertEquals(88.dp, effectiveFloatingBarBottom(24.dp, 88.dp))
        assertEquals(110.dp, effectiveFloatingBarBottom(24.dp, 110.dp))
        assertEquals(112.dp, effectiveFloatingBarBottom(48.dp, 88.dp))
    }

    @Test fun `document padding counts the top safe area once and adds the bottom gap`() {
        assertEquals(96.dp, documentContentTopPadding(24.dp, 0.dp))
        assertEquals(96.dp, documentContentTopPadding(24.dp, 88.dp))
        assertEquals(118.dp, documentContentTopPadding(24.dp, 110.dp))
        assertEquals(120.dp, documentContentTopPadding(48.dp, 112.dp))
        assertEquals(144.dp, documentContentTopPadding(48.dp, 136.dp))
    }

    @Test fun `chrome reads current edit arguments outside the viewer`() {
        val previous = ChromeRouteSnapshot(AppDestination.TargetEdit.route, "old-server", "old-target")
        val current = ChromeRouteSnapshot(AppDestination.TargetEdit.route, "new-server")
        assertSame(current, chromeContentSnapshot(current, previous))
        assertEquals("添加目标", pageTitleFor(current.route, current.serverId, current.targetId))
        assertEquals(ChromeRouteSnapshot(null), chromeContentSnapshot(ChromeRouteSnapshot(null), previous))
    }

    @Test fun `viewer freezes title route and both navigation arguments`() {
        val viewer = ChromeRouteSnapshot(AppDestination.PhotoViewer.route)
        val server = ChromeRouteSnapshot(AppDestination.ServerEdit.route, serverId = "server")
        val target = ChromeRouteSnapshot(AppDestination.TargetEdit.route, "server", "target")
        for ((snapshot, title) in listOf(server to "编辑服务器", target to "编辑目标")) {
            val chrome = chromeContentSnapshot(viewer, snapshot)
            assertSame(snapshot, chrome)
            assertEquals(title, pageTitleFor(chrome.route, chrome.serverId, chrome.targetId))
        }
    }

    @Test fun `viewer restored directly falls back to library chrome`() {
        val viewer = ChromeRouteSnapshot("photo/restored")
        val library = ChromeRouteSnapshot(AppDestination.Library.route)
        assertEquals(library, chromeContentSnapshot(viewer, null))
        assertEquals(library, chromeContentSnapshot(viewer, ChromeRouteSnapshot(null)))
    }

    @Test fun `overlay window policy explicitly follows the app lock toggle`() {
        assertEquals(SecureFlagPolicy.SecureOn, secureWindowPolicy(true))
        assertEquals(SecureFlagPolicy.SecureOff, secureWindowPolicy(false))
    }

    @Test fun `snackbar reserves bottom space for library and selected import only`() {
        for (route in modes.keys.map { it.route } + listOf(null, "photo/p1", "unknown")) {
            for (selected in listOf(false, true)) {
                val expected = when (route) {
                    AppDestination.Library.route -> Dimens.FloatingBarReserve
                    AppDestination.Import.route -> if (selected) Dimens.FloatingBarReserve else 0.dp
                    else -> 0.dp
                }
                assertEquals("route=$route, selected=$selected", expected, snackbarFloatingBarReserve(route, selected))
            }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RouteChromeUiTest {
    private val compose = createComposeRule()

    @get:Rule
    val rule = withComposeTestActivity(compose)

    @Test fun `banner actions and measured height update the sampled document`() {
        val basePadding = 64.dp
        val errorText = "照片列表加载失败，请重试"
        val pendingText = "有 3 项照片操作待核对"
        var ui by mutableStateOf(LibraryUiState(startup = StartupState.Ready))
        var clears = 0
        compose.setContent {
            ShutterDownTheme {
                val backdrops = remember { PageBackdrops<LayerBackdrop>() }
                StatusBannerContainer(
                    ui = ui,
                    onClearError = {
                        clears++
                        ui = ui.copy(error = null)
                    },
                    documentTopPadding = basePadding,
                    bannerModifier = Modifier.testTag("status-banners"),
                ) { documentContentPadding ->
                    SampledDocumentPage(
                        AppDestination.Settings.route,
                        PageChrome(basePadding, documentContentPadding, chromeVisible = true, chromeFraction = { 1f }),
                        backdrops,
                    ) { listState, topPadding ->
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            state = listState,
                            contentPadding = PaddingValues(top = topPadding),
                        ) { item { Text("文档内容") } }
                    }
                }
            }
        }

        val document = compose.onNodeWithText("文档内容")
        val banners = compose.onNodeWithTag("status-banners")
        val baseline = document.getUnclippedBoundsInRoot().top
        assertEquals(basePadding.value, baseline.value, 1f)
        fun assertBannerPushesDocumentDown() {
            val bounds = banners.getUnclippedBoundsInRoot()
            val height = bounds.bottom - bounds.top
            assertTrue(height > 0.dp)
            val top = document.getUnclippedBoundsInRoot().top
            assertEquals((baseline + height).value, top.value, 1f)
        }

        compose.runOnIdle { ui = ui.copy(error = errorText) }
        compose.onNodeWithText(errorText).assertIsDisplayed()
        assertBannerPushesDocumentDown()
        compose.onNodeWithText("关闭").performClick()
        compose.onNodeWithText(errorText).assertDoesNotExist()
        compose.onNodeWithText("关闭").assertDoesNotExist()
        assertEquals(baseline, document.getUnclippedBoundsInRoot().top)
        compose.runOnIdle { assertEquals(1, clears) }

        compose.runOnIdle { ui = ui.copy(startup = StartupState.ReadyWithProtectedItems(3)) }
        val pending = compose.onNodeWithText(pendingText, substring = true)
        pending.assertIsDisplayed().assertHasNoClickAction()
        assertBannerPushesDocumentDown()
        pending.performTouchInput { click() }
        pending.assertIsDisplayed()
        document.assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(1, clears)
            ui = ui.copy(startup = StartupState.ReadyWithProtectedItems(0))
        }

        compose.onNodeWithText("项照片操作待核对", substring = true).assertDoesNotExist()
        assertEquals(baseline, document.getUnclippedBoundsInRoot().top)
    }
}
