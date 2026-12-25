// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.navArgument
import cn.vectory.shutterdown.core.LibraryView
import cn.vectory.shutterdown.core.Photo
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.Target
import com.kyant.backdrop.backdrops.LayerBackdrop

internal fun NavGraphBuilder.libraryNavRoutes(
    navController: NavHostController,
    model: LibraryViewModel,
    importFlow: ImportFlowViewModel,
    sourceDelete: SourceDeleteViewModel,
    upload: UploadViewModel,
    feedback: FeedbackController,
    positions: UiPositionHolder,
    shareFlow: ShareFlowTracker?,
    isUnlocked: () -> Boolean,
    pageBackdrops: PageBackdrops<LayerBackdrop>,
    pageChromeState: State<PageChrome>,
    uiState: State<LibraryUiState>,
    photosState: State<List<Photo>>,
    photosLoadedState: State<Boolean>,
    serversState: State<List<Server>?>,
    targetsState: State<List<Target>?>,
) {
    val latestPageChrome by pageChromeState
    val latestUi by uiState
    val latestPhotos by photosState
    val latestPhotosLoaded by photosLoadedState
    val latestServersOrNull by serversState
    val latestTargetsOrNull by targetsState

    composable(AppDestination.Library.route) { entry ->
        RoutePageContainer(
            mode = pageChromeModeFor(entry.destination.route),
            chrome = latestPageChrome,
        ) {
            val library by model.library.collectAsStateWithLifecycle()
            val sendSession by upload.sendSession.collectAsStateWithLifecycle()
            val currentEntry by navController.currentBackStackEntryAsState()
            val success = sendSession?.success
            LaunchedEffect(success) {
                if (success != null && isUnlocked()) {
                    sendSession?.source?.let { model.clearSentSelection(success.ids, it) }
                    upload.consumeSendSuccess()
                    feedback.show(
                        "已将 ${success.ids.size} 张照片加入 ${success.label} 待上传",
                        duration = FeedbackDuration.LONG,
                        actionLabel = "去上传",
                        onAction = { navController.navigate(AppDestination.Tasks.route) },
                    )
                }
            }
            StartupGate(latestUi, model) {
                LibraryScreen(
                    photos = latestPhotos,
                    photosLoaded = latestPhotosLoaded,
                    library = library,
                    ui = latestUi,
                    model = model,
                    servers = latestServersOrNull.orEmpty(),
                    targets = latestTargetsOrNull.orEmpty(),
                    openPhoto = { navController.navigate(AppDestination.PhotoViewer.photoRoute(it)) },
                    onImport = { navController.navigate(AppDestination.Import.route) },
                    onUnsend = { ids -> upload.unsend(ids) { model.exitSelection() } },
                    feedback = feedback,
                    positions = positions,
                    canUploadAll = true,
                    onUploadAll = { navController.navigate(AppDestination.Tasks.route) },
                    onSend = { model.library.value.selection?.let { upload.openSend(it.selected, it) } },
                    topBarBottom = latestPageChrome.topBarBottom,
                    onBackdropAvailable = { pageBackdrops.register(AppDestination.Library.route, it) },
                    onBackdropDisposed = { pageBackdrops.unregister(AppDestination.Library.route, it) },
                )
                if (currentEntry === entry && sendSession != null && success == null) {
                    SendTargetScreen(
                        vm = upload,
                        session = sendSession!!,
                        photos = latestPhotos,
                        servers = latestServersOrNull.orEmpty(),
                        targets = latestTargetsOrNull.orEmpty(),
                        ui = latestUi,
                        dataLoaded = latestPhotosLoaded && latestServersOrNull != null && latestTargetsOrNull != null,
                        onAddTarget = {
                            if (navController.currentBackStackEntry === entry) {
                                navController.navigate(AppDestination.TargetEdit.route(null))
                            }
                        },
                    )
                }
                UploadExitGuard(upload, selecting = library.selection != null)
            }
        }
    }

    composable(
        AppDestination.PhotoViewer.route,
        arguments = listOf(navArgument(AppDestination.PHOTO_ID_ARG) { type = NavType.StringType }),
        // 照片路由显式声明四向转场（对称）：进入/离开（exit、popExit）都是 Long=350ms 的淡+缩放；
        // popEnter（从更上层页面回到查看器）与进入一致。路由级声明优先于 NavHost 全局默认，
        // 不依赖全局 lambda 的 isPhotoRoute 分支才能命中。
        enterTransition = { photoEnter() },
        exitTransition = { photoLeave() },
        popEnterTransition = { photoEnter() },
        popExitTransition = { photoLeave() },
    ) { entry ->
        RoutePageContainer(
            mode = pageChromeModeFor(entry.destination.route),
            chrome = latestPageChrome,
        ) {
            val servers = latestServersOrNull.orEmpty()
            val targets = latestTargetsOrNull.orEmpty()
            val photos = latestPhotos
            val ui = latestUi
            val photoId = entry.arguments?.getString(AppDestination.PHOTO_ID_ARG)
            val library by model.library.collectAsStateWithLifecycle()
            // 浏览数据集 = 当前图库列表按当前 tab 的分组/排序顺序展开（与网格所见一致）。
            // remember key 复核（2026-11-04）：viewerPhotoList 的全部入参——photos、
            // library.view、library.groupMode、ui.pendingSendIds、ui.pendingTargets、servers、
            // targets——逐一列入 key（ZoneId.systemDefault() 进程内恒定，无需入 key）；缺任何
            // 一个都会让浏览数据集与网格所见不一致。
            val viewerPhotos = remember(photos, library.view, library.groupMode, ui.pendingSendIds, ui.pendingTargets, servers, targets) {
                viewerPhotoList(photos, library.view, library.groupMode, ui.pendingSendIds, ui.pendingTargets, servers, targets, java.time.ZoneId.systemDefault())
            }
            // 三分支，消除"已加载但浏览数据集为空"时的空白死页窗口：
            // 数据未加载（photosLoaded=false，null 哨兵仍在）→ 只组合占位，不组合
            //    PhotoViewerScreen，也不触发其内部 onExit；
            // 已加载且浏览数据集为空（最后一张被删/照片消失）→ 轻量占位 + 确认当前栈顶
            //    确为该 entry 才 popBackStack（导航过渡期不误弹他人）；
            // 非空 → PhotoViewerScreen（删除落点/锚定/删空退出由其内部处理）。
            when {
                !latestPhotosLoaded -> StartupGate(ui, model) {
                    LoadingState("正在加载照片…", Modifier.fillMaxSize().padding(Dimens.xl24))
                }
                viewerPhotos.isEmpty() -> StartupGate(ui, model) {
                    Column(Modifier.fillMaxSize().padding(Dimens.xl24), verticalArrangement = Arrangement.Center) {
                        Text("照片已不在图库", style = MaterialTheme.typography.titleMedium)
                    }
                    // 数据集刚变空（如删完最后一张）时自动退出本页。先等导航过渡完成——
                    // 只有当前栈顶确为该 entry 才 pop，防止过渡期/返回途中误弹别人。
                    // 轮询上限 1_000ms 相对转场 Long=350ms 仍有余量（原默认转场 ~700ms 时同值）；
                    // 步进 50ms 无需随时长改动。
                    LaunchedEffect(entry) {
                        val becameTop = kotlinx.coroutines.withTimeoutOrNull(1_000) {
                            while (navController.currentBackStackEntry !== entry) kotlinx.coroutines.delay(50)
                            true
                        }
                        if (becameTop == true && navController.currentBackStackEntry === entry) {
                            navController.popBackStack()
                        }
                    }
                }
                else -> StartupGate(ui, model) {
                    PhotoViewerScreen(
                        photos = viewerPhotos,
                        // R08：同一路由内锁前所看的那张仍在列表 → 解锁后回到它；已不存在则回退路由 id。
                        // （只在首次组合取值：pager 初始页只读一次，后续由 PhotoViewerScreen 按 displayedId 锚定。）
                        initialPhotoId = remember(entry) { positions.viewerStartId(photoId ?: "", viewerPhotos.map { it.id }) },
                        ui = ui,
                        model = model,
                        feedback = feedback,
                        isUnlocked = isUnlocked,
                        onDisplayed = positions::saveViewerPage,
                        shareFlow = shareFlow,
                        // 自绘返回键在退出过渡期（现 ~350ms，原默认 ~700ms）仍可点，双击会连弹两次
                        // （第二次弹掉起始目的地）。与分支②同款守卫：仅当前栈顶确为该 entry 才 pop，
                        // 过渡开始后 currentBackStackEntry 已不是本 entry，第二次点击被吞掉。删空退出
                        // （PhotoViewerScreen 内部 onExit）走同一 lambda，同享此守卫。
                        onExit = { if (navController.currentBackStackEntry === entry) navController.popBackStack() },
                    )
                }
            }
        }
    }

    composable(AppDestination.Import.route) { entry ->
        RoutePageContainer(
            mode = pageChromeModeFor(entry.destination.route),
            chrome = latestPageChrome,
        ) {
            // 导入入口页（从整理页进入）：系统相册浏览；导入/会话流程逻辑不变，返回走整理页。
            SourceBrowserScreen(
                vm = importFlow,
                // 返回 / 取消都丢弃未提交选择；选择只在 confirmImport 固化成会话后才保留。
                onBack = {
                    if (navController.currentBackStackEntry === entry) {
                        importFlow.leaveBrowsing()
                        navController.popBackStack()
                    }
                },
                canSubmit = { navController.currentBackStackEntry === entry },
                onConfirmImport = { sessionId ->
                    if (navController.currentBackStackEntry === entry) {
                        navController.navigate(AppDestination.ImportSession.importRoute(sessionId))
                    }
                },
            )
        }
    }

    composable(
        AppDestination.ImportSession.route,
        arguments = listOf(navArgument(AppDestination.SESSION_ID_ARG) { type = NavType.IntType }),
    ) { entry ->
        RoutePageContainer(
            mode = pageChromeModeFor(entry.destination.route),
            chrome = latestPageChrome,
        ) {
            val sessionId = entry.arguments?.getInt(AppDestination.SESSION_ID_ARG) ?: return@RoutePageContainer
            ImportSessionScreen(
                vm = importFlow,
                sessionId = sessionId,
                feedback = feedback,
                onReselect = {
                    if (navController.currentBackStackEntry === entry) {
                        importFlow.leaveBrowsing()
                        if (!navController.popBackStack(AppDestination.Import.route, inclusive = false)) {
                            navController.navigate(AppDestination.Import.route) {
                                popUpTo(entry.destination.id) { inclusive = true }
                            }
                        }
                    }
                },
                // 2026-11-02：完成/确认导入后回到整理页，而不是停在上一步的导入入口页。
                // 导入会话已固化，浏览态里未提交的勾选一并丢弃。
                // 2026-11-02：原 navigate(Library){popUpTo(Library){saveState=true};
                // restoreState=true} 会把刚弹出的导入子栈先保存又立即恢复，最终仍停在导入页。
                // popBackStack(Library, false) 只弹出、不保存/恢复导入子栈，落在整理页；
                // 返回目标由 [importSessionDoneReturnRoute] 固定并受 ImportSessionDoneTest 保护。
                // 2026-11-04：收尾“返回”（含保留 / 取消 / 系统返回键）一律进入图库 tab——
                // 先选中图库 tab，再 popBackStack 到整理页（底部三 tab 在整理页内部，见 LibraryScreen）。
                onDone = {
                    // 同 onOpenSourceDelete：退出转场期间的重复点击不再二次导航。
                    if (navController.currentBackStackEntry === entry) {
                        importFlow.leaveBrowsing()
                        model.setView(LibraryView.LIBRARY)
                        // 导航参数集中在 [AppNavigateOps.importSessionDone]，由 JVM 测试锁契约。
                        performNavigateOp(navController, AppNavigateOps.importSessionDone())
                    }
                },
                // 全部成功时仍自动发起系统删源授权；有失败项时仅在用户明确选择删源后发起。
                // popUpTo(整理页) 清掉导入选择 / 会话页，删源页 返回 = 直接到整理页；图库 tab 此刻即选中，
                // 系统删除无论成功与否返回后，弹出的删源页只剩“返回”。
                // 退出转场期间（currentBackStackEntry 已不是本 entry）页面仍可点，「完成」/「返回」可重复触发
                // LaunchedEffect(deleteStep) → 二次进入删源叠出两次系统授权；按 entry 校验栈顶（同 SourceDelete onBack）只放行第一次。
                onOpenSourceDelete = { photoIds ->
                    if (navController.currentBackStackEntry === entry) {
                        importFlow.leaveBrowsing()
                        model.setView(LibraryView.LIBRARY)
                        performNavigateOp(navController, AppNavigateOps.importSessionToSourceDelete(photoIds))
                    }
                },
            )
        }
    }

    composable(
        AppDestination.SourceDelete.route,
        arguments = listOf(navArgument(AppDestination.PHOTO_ID_ARG) {
            type = NavType.StringType; nullable = true; defaultValue = null
        }),
    ) { entry ->
        RoutePageContainer(
            mode = pageChromeModeFor(entry.destination.route),
            chrome = latestPageChrome,
        ) {
            val photoId = entry.arguments?.getString(AppDestination.PHOTO_ID_ARG)
            StartupGate(latestUi, model) {
                // 返回 → 图库：删源页由 importSessionToSourceDelete 挂在整理页之上（popUpTo 清掉导入栈），
                // 这里再次选中图库 tab 以覆盖进程 / Activity 重建后 tab 状态丢失的情况。
                // v0.1.6（J）：系统删除框返回后本页自动调用这里回图库（沿用 popUpTo(整理页) 语义）；
                // 与手动返回共用本唯一出口，并按 entry 校验栈顶——自动退出与手动点击/返回键竞争时不会双 pop。
                SourceDeleteScreen(vm = sourceDelete, photoId = photoId, navEntry = entry, feedback = feedback, onBack = {
                    if (navController.currentBackStackEntry === entry) {
                        model.setView(LibraryView.LIBRARY)
                        navController.popBackStack(AppDestination.Library.route, inclusive = false)
                    }
                })
            }
        }
    }
}
