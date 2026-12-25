// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.Target
import com.kyant.backdrop.backdrops.LayerBackdrop

private const val ADDED_SERVER_ID = "addedServerId"

internal fun NavGraphBuilder.settingsNavRoutes(
    navController: NavHostController,
    settings: SettingsViewModel,
    feedback: FeedbackController,
    onDismissSettingsLaunchError: () -> Unit,
    onToggleLock: (Boolean) -> Unit,
    pageBackdrops: PageBackdrops<LayerBackdrop>,
    pageChromeState: State<PageChrome>,
    serversState: State<List<Server>?>,
    targetsState: State<List<Target>?>,
    settingsLaunchErrorState: State<String?>,
    lockEnabledState: State<Boolean>,
) {
    val latestPageChrome by pageChromeState
    val latestServersOrNull by serversState
    val latestTargetsOrNull by targetsState
    val latestSettingsLaunchError by settingsLaunchErrorState
    val latestLockEnabled by lockEnabledState

    composable(AppDestination.Settings.route) {
        SampledDocumentPage(
            route = AppDestination.Settings.route,
            chrome = latestPageChrome,
            backdrops = pageBackdrops,
        ) { listState, topPadding ->
            // Settings stays reachable during recovery (read-only info); writes are
            // still fenced by the repository/action-level ready guards, not by this gate.
            Settings(
                listState = listState,
                topPadding = topPadding,
                servers = latestServersOrNull,
                targets = latestTargetsOrNull,
                vm = settings,
                settingsLaunchError = latestSettingsLaunchError,
                onDismissSettingsLaunchError = onDismissSettingsLaunchError,
                onAddServer = { navController.navigate(AppDestination.ServerEdit.route(null)) },
                onEditServer = { navController.navigate(AppDestination.ServerEdit.route(it)) },
                onAddTarget = { navController.navigate(AppDestination.TargetEdit.route(null)) },
                onEditTarget = { navController.navigate(AppDestination.TargetEdit.route(it)) },
                onOpenLicenses = { navController.navigate(AppDestination.Licenses.route) },
                onOpenDebugLog = { navController.navigate(AppDestination.DebugLog.route) },
                lockEnabled = latestLockEnabled,
                onToggleLock = onToggleLock,
            )
        }
    }

    composable(
        AppDestination.ServerEdit.route,
        arguments = listOf(navArgument(AppDestination.SERVER_ID_ARG) {
            type = NavType.StringType; nullable = true; defaultValue = null
        }),
    ) { entry ->
        RoutePageContainer(
            mode = pageChromeModeFor(entry.destination.route),
            chrome = latestPageChrome,
        ) {
            val serverId = entry.arguments?.getString(AppDestination.SERVER_ID_ARG)
            val back = { if (navController.currentBackStackEntry === entry) navController.popBackStack(); Unit }
            ServerEditScreen(
                vm = settings,
                servers = latestServersOrNull,
                serverId = serverId,
                onBack = back,
                onSaved = { savedId ->
                    if (navController.currentBackStackEntry === entry) {
                        navController.previousBackStackEntry
                            ?.takeIf { serverId == null && it.destination.route == AppDestination.TargetEdit.route }
                            ?.savedStateHandle?.set(ADDED_SERVER_ID, savedId)
                        back()
                    }
                },
            )
        }
    }

    composable(
        AppDestination.TargetEdit.route,
        arguments = listOf(
            navArgument(AppDestination.TARGET_ID_ARG) {
                type = NavType.StringType; nullable = true; defaultValue = null
            },
            navArgument(AppDestination.SERVER_ID_ARG) {
                type = NavType.StringType; nullable = true; defaultValue = null
            },
        ),
    ) { entry ->
        RoutePageContainer(
            mode = pageChromeModeFor(entry.destination.route),
            chrome = latestPageChrome,
        ) {
            val targetId = entry.arguments?.getString(AppDestination.TARGET_ID_ARG)
            val preselected = entry.arguments?.getString(AppDestination.SERVER_ID_ARG)
            val addedServerId by entry.savedStateHandle.getStateFlow<String?>(ADDED_SERVER_ID, null)
                .collectAsStateWithLifecycle()
            TargetEditScreen(
                vm = settings,
                servers = latestServersOrNull,
                targets = latestTargetsOrNull,
                targetId = targetId,
                preselectedServerId = preselected,
                addedServerId = addedServerId,
                onAddedServerSelected = { entry.savedStateHandle[ADDED_SERVER_ID] = null },
                onAddServer = {
                    if (navController.currentBackStackEntry === entry) {
                        navController.navigate(AppDestination.ServerEdit.route(null))
                    }
                },
                onBack = { if (navController.currentBackStackEntry === entry) navController.popBackStack() },
            )
        }
    }

    composable(AppDestination.Licenses.route) { entry ->
        RoutePageContainer(
            mode = pageChromeModeFor(entry.destination.route),
            chrome = latestPageChrome,
        ) {
            LicenseScreen()
        }
    }

    composable(AppDestination.DebugLog.route) { entry ->
        RoutePageContainer(
            mode = pageChromeModeFor(entry.destination.route),
            chrome = latestPageChrome,
        ) {
            DebugLogScreen(feedback = feedback)
        }
    }
}
