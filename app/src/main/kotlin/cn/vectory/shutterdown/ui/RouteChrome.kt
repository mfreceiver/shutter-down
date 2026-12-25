// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop

internal enum class PageChromeMode { LIBRARY_EDGE_TO_EDGE, IMMERSIVE_PHOTO, GLASS_UNDER_BAR, DOCUMENT }

internal fun pageChromeModeFor(route: String?): PageChromeMode = when {
    route == AppDestination.Library.route -> PageChromeMode.LIBRARY_EDGE_TO_EDGE
    route?.startsWith("photo/") == true -> PageChromeMode.IMMERSIVE_PHOTO
    route == AppDestination.Import.route -> PageChromeMode.GLASS_UNDER_BAR
    else -> PageChromeMode.DOCUMENT
}

/** The measured bottom already includes the top safe inset. */
internal fun effectiveFloatingBarBottom(safeTopInset: Dp, measuredBarBottom: Dp): Dp =
    maxOf(libraryGridTopInset(safeTopInset), measuredBarBottom)

internal fun documentContentTopPadding(safeTopInset: Dp, measuredBarBottom: Dp): Dp =
    effectiveFloatingBarBottom(safeTopInset, measuredBarBottom) + FloatingTopBarBottomGap

internal fun snackbarFloatingBarReserve(currentRoute: String?, importHasSelection: Boolean): Dp =
    if (currentRoute == AppDestination.Library.route ||
        (currentRoute == AppDestination.Import.route && importHasSelection)
    ) Dimens.FloatingBarReserve else 0.dp

internal fun statusBannerTopPadding(safeTopInset: Dp, documentTopPadding: Dp, chromeFraction: Float): Dp =
    safeTopInset + (documentTopPadding - safeTopInset) * chromeFraction

internal fun statusBannerHorizontalPadding(route: String?): Dp = when (route) {
    AppDestination.Settings.route, AppDestination.Tasks.route -> Dimens.PageHorizontal
    else -> 0.dp
}

internal data class ChromeRouteSnapshot(
    val route: String?,
    val serverId: String? = null,
    val targetId: String? = null,
)

internal fun chromeContentSnapshot(current: ChromeRouteSnapshot, lastStable: ChromeRouteSnapshot?): ChromeRouteSnapshot =
    if (pageChromeModeFor(current.route) == PageChromeMode.IMMERSIVE_PHOTO) {
        lastStable?.takeIf { it.route != null } ?: ChromeRouteSnapshot(AppDestination.Library.route)
    } else current

internal data class PageChrome(
    val topBarBottom: Dp,
    val documentContentPadding: Dp,
    val chromeVisible: Boolean,
    val chromeFraction: () -> Float,
)

@Composable
internal fun RoutePageContainer(
    mode: PageChromeMode,
    chrome: PageChrome,
    content: @Composable () -> Unit,
) {
    val contentInsets = WindowInsets.systemBars.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)
    when (mode) {
        PageChromeMode.IMMERSIVE_PHOTO -> Box(Modifier.fillMaxSize()) { content() }
        PageChromeMode.LIBRARY_EDGE_TO_EDGE -> Box(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().windowInsetsPadding(contentInsets)) { content() }
            if (chrome.chromeVisible) {
                StatusBarScrim(
                    MaterialTheme.colorScheme.background,
                    Modifier.align(Alignment.TopCenter).graphicsLayer { alpha = chrome.chromeFraction() },
                )
            }
        }
        PageChromeMode.GLASS_UNDER_BAR, PageChromeMode.DOCUMENT -> {
            val backdrop = if (mode == PageChromeMode.DOCUMENT) {
                Modifier.background(documentPageScrim(isSystemInDarkTheme(), MaterialTheme.colorScheme.background))
            } else Modifier
            Box(
                Modifier.fillMaxSize().then(backdrop).windowInsetsPadding(contentInsets)
                    .padding(top = chrome.documentContentPadding),
            ) { content() }
        }
    }
}

/** Routes coexist during navigation transitions. Disposal only clears the layer it registered. */
internal class PageBackdrops<T : Any> {
    private val byRoute = mutableStateMapOf<String, T>()

    operator fun get(route: String?): T? = route?.let(byRoute::get)

    fun register(route: String, backdrop: T) {
        byRoute[route] = backdrop
    }

    fun unregister(route: String, backdrop: T) {
        if (byRoute[route] === backdrop) byRoute.remove(route)
    }
}

internal inline fun drawScrollingPage(state: LazyListState, drawContent: () -> Unit) {
    // Observe scroll position in draw so fast-path lazy placement also refreshes the recording.
    state.firstVisibleItemIndex
    state.firstVisibleItemScrollOffset
    drawContent()
}

@Composable
internal fun SampledDocumentPage(
    route: String,
    chrome: PageChrome,
    backdrops: PageBackdrops<LayerBackdrop>,
    content: @Composable (LazyListState, Dp) -> Unit,
) {
    val listState = rememberLazyListState()
    val backdrop = rememberLayerBackdrop(onDraw = { drawScrollingPage(listState) { drawContent() } })
    DisposableEffect(route, backdrop, backdrops) {
        backdrops.register(route, backdrop)
        onDispose { backdrops.unregister(route, backdrop) }
    }
    val scrim = documentPageScrim(isSystemInDarkTheme(), MaterialTheme.colorScheme.background)
    val insets = WindowInsets.systemBars.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)
    // The top bar is outside the NavHost. Glass inside the page still samples the root wallpaper.
    Box(Modifier.fillMaxSize().layerBackdrop(backdrop)) {
        AppWallpaper(Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().background(scrim).windowInsetsPadding(insets)) {
            content(listState, chrome.documentContentPadding)
        }
    }
}
