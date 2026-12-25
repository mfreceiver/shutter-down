// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import cn.vectory.shutterdown.core.Photo
import cn.vectory.shutterdown.core.Target
import com.kyant.backdrop.backdrops.LayerBackdrop

internal fun NavGraphBuilder.uploadNavRoutes(
    navController: NavHostController,
    model: LibraryViewModel,
    upload: UploadViewModel,
    isUnlocked: () -> Boolean,
    pageBackdrops: PageBackdrops<LayerBackdrop>,
    pageChromeState: State<PageChrome>,
    uiState: State<LibraryUiState>,
    photosState: State<List<Photo>>,
    targetsState: State<List<Target>?>,
    uploadUiState: State<UploadUiState>,
) {
    val latestPageChrome by pageChromeState
    val latestUi by uiState
    val latestPhotos by photosState
    val latestTargetsOrNull by targetsState
    val latestUploadUi by uploadUiState

    composable(AppDestination.Tasks.route) {
        SampledDocumentPage(
            route = AppDestination.Tasks.route,
            chrome = latestPageChrome,
            backdrops = pageBackdrops,
        ) { listState, topPadding ->
            // Task list stays readable during recovery; starting jobs is fenced elsewhere.
            // 上传页没有"新建上传"（发送走主界面面板），只按目标分组执行。
            TasksScreen(
                listState = listState,
                topPadding = topPadding,
                vm = upload,
                uploadUi = latestUploadUi,
                hasTarget = latestTargetsOrNull?.isNotEmpty(),
                onOpenJob = { navController.navigate(AppDestination.UploadJob.route(it)) },
                isUnlocked = isUnlocked,
                // 2026-11-05：无目标时的「去设置」入口。
                onOpenSettings = { navController.navigate(AppDestination.Settings.route) },
            )
        }
    }

    composable(
        AppDestination.UploadJob.route,
        arguments = listOf(navArgument(AppDestination.JOB_ID_ARG) { type = NavType.StringType }),
    ) { entry ->
        RoutePageContainer(
            mode = pageChromeModeFor(entry.destination.route),
            chrome = latestPageChrome,
        ) {
            val jobId = entry.arguments?.getString(AppDestination.JOB_ID_ARG) ?: return@RoutePageContainer
            StartupGate(latestUi, model) {
                UploadJobScreen(
                    vm = upload,
                    jobId = jobId,
                    onBack = { if (navController.currentBackStackEntry === entry) navController.popBackStack() },
                    // 栈顶守卫：退场动画期间/双击不得叠页。
                    onOpenConflict = { itemId ->
                        if (navController.currentBackStackEntry === entry) navController.navigate(AppDestination.Conflict.route(jobId, itemId))
                    },
                    onOpenReconcile = { itemId ->
                        if (navController.currentBackStackEntry === entry) navController.navigate(AppDestination.Reconcile.route(jobId, itemId))
                    },
                )
            }
        }
    }

    composable(
        AppDestination.Conflict.route,
        arguments = listOf(
            navArgument(AppDestination.JOB_ID_ARG) { type = NavType.StringType },
            navArgument(AppDestination.ITEM_ID_ARG) { type = NavType.StringType },
        ),
    ) { entry ->
        RoutePageContainer(
            mode = pageChromeModeFor(entry.destination.route),
            chrome = latestPageChrome,
        ) {
            val jobId = entry.arguments?.getString(AppDestination.JOB_ID_ARG) ?: return@RoutePageContainer
            val itemId = entry.arguments?.getString(AppDestination.ITEM_ID_ARG) ?: return@RoutePageContainer
            StartupGate(latestUi, model) {
                ConflictScreen(
                    vm = upload,
                    jobId = jobId,
                    itemId = itemId,
                    // 退场动画期间（最后一项结算 → 空任务被清理 → Missing）页面可能再次回调 onBack；
                    // 只在仍是栈顶时弹，否则会把下方的任务详情页一并弹掉。
                    onBack = { if (navController.currentBackStackEntry === entry) navController.popBackStack() },
                    onOpenItem = { next ->
                        // 2026-11-05：冲突页推进/上一张下一张改为 replace（popUpTo 当前冲突路由 inclusive），
                        // 不再层层压栈——返回一次即回任务详情页。
                        // 2026-11-28：只在仍是栈顶时推进，且 popUpTo 绑定本 entry 的目的地——退场动画期间
                        // currentDestination 可能已是下层任务页，按实时值弹会误弹任务页并把冲突页拉回来。
                        if (navController.currentBackStackEntry === entry) {
                            navController.navigate(AppDestination.Conflict.route(jobId, next)) {
                                popUpTo(entry.destination.id) { inclusive = true }
                            }
                        }
                    },
                    // 冲突对比读取应用私有原图。
                    localThumb = { photoId -> latestPhotos.firstOrNull { it.id == photoId }?.original?.file },
                )
            }
        }
    }

    composable(
        AppDestination.Reconcile.route,
        arguments = listOf(
            navArgument(AppDestination.JOB_ID_ARG) { type = NavType.StringType },
            navArgument(AppDestination.ITEM_ID_ARG) { type = NavType.StringType },
        ),
    ) { entry ->
        RoutePageContainer(
            mode = pageChromeModeFor(entry.destination.route),
            chrome = latestPageChrome,
        ) {
            val jobId = entry.arguments?.getString(AppDestination.JOB_ID_ARG) ?: return@RoutePageContainer
            val itemId = entry.arguments?.getString(AppDestination.ITEM_ID_ARG) ?: return@RoutePageContainer
            StartupGate(latestUi, model) {
                ReconcileScreen(
                    vm = upload,
                    jobId = jobId,
                    itemId = itemId,
                    onBack = { if (navController.currentBackStackEntry === entry) navController.popBackStack() },
                )
            }
        }
    }
}
