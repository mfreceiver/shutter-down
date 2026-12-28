// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.graphics.Bitmap
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import cn.vectory.shutterdown.R
import cn.vectory.shutterdown.core.Photo
import cn.vectory.shutterdown.core.UiLock
import cn.vectory.shutterdown.core.VaultResult
import cn.vectory.shutterdown.platform.imaging.AndroidImageRenderer
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShutterDownApp(
    model: LibraryViewModel,
    session: SessionViewModel,
    importFlow: ImportFlowViewModel,
    sourceDelete: SourceDeleteViewModel,
    upload: UploadViewModel,
    settings: SettingsViewModel,
    onUnlockRequest: () -> Unit,
    onOpenSecuritySettings: () -> Unit,
    /** Disabling the app lock requires a fresh authentication confirmation (enabled stays ON if it fails/unavailable). */
    onDisableLockRequest: () -> Unit = {},
    // 2026-11-05：开启锁不再直接 setLockEnabled(true)，走预检+一次验证（见 MainActivity.requestEnableLock）。
    onEnableLockRequest: () -> Unit = {},
) {
    // Null 哨兵派生——null = 首次加载未完成；非 null（含空表）= 已加载。
    // 消除旧 photosLoaded 的"已加载但列表仍空"窗口。
    val photosOrNull by model.photos.collectAsStateWithLifecycle()
    val photos = photosOrNull ?: emptyList<Photo>()
    val photosLoaded = photosOrNull != null
    val serversOrNull by model.servers.collectAsStateWithLifecycle()
    val targetsOrNull by model.targets.collectAsStateWithLifecycle()
    val ui by model.ui.collectAsStateWithLifecycle()
    val library by model.library.collectAsStateWithLifecycle()
    // 来源浏览页的选集：决定导入 FAB 是否出现，进而决定 Snackbar 是否要为它预留底部空间。
    val sourceUi by importFlow.sourceUi.collectAsStateWithLifecycle()
    val lockUi by session.lockUi.collectAsStateWithLifecycle()
    val authProblem by session.authProblem.collectAsStateWithLifecycle()
    val settingsLaunchError by session.settingsLaunchError.collectAsStateWithLifecycle()
    val lockEnabled by session.lockEnabled.collectAsStateWithLifecycle()
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    // v0.1.6（R08）：把“当前处于哪个查看器路由”同步给进程内存的位置 holder。本 composable 在 LockGate 之外，
    // 锁定期间也存活——查看器内容树被拆掉后仍记得路由 id 与锁前所看的那张，解锁后 NavHost 重新组合时据此恢复。
    LaunchedEffect(backStackEntry) {
        val route = backStackEntry?.destination?.route
        session.positions.onRoute(
            if (route?.startsWith("photo/") == true) backStackEntry?.arguments?.getString(AppDestination.PHOTO_ID_ARG) else null,
        )
    }
    // 2026-11-02 用户指令：无底栏单主界面——整理页是唯一 root，其余页面（含设置/上传任务/发送）
    // 都是子页，顶栏一律显示返回；导入子页返回时仍要清掉未提交的相册勾选。
    val currentChrome = ChromeRouteSnapshot(
        currentRoute,
        serverId = backStackEntry?.arguments?.getString(AppDestination.SERVER_ID_ARG),
        targetId = backStackEntry?.arguments?.getString(AppDestination.TARGET_ID_ARG),
    )
    val lastStableChrome = remember { arrayOfNulls<ChromeRouteSnapshot>(1) }
    val immersivePhotoViewer = pageChromeModeFor(currentRoute) == PageChromeMode.IMMERSIVE_PHOTO
    SideEffect {
        if (!immersivePhotoViewer && currentRoute != null) lastStableChrome[0] = currentChrome
    }
    val chromeSnapshot = chromeContentSnapshot(currentChrome, lastStableChrome[0])
    val chromeRoute = chromeSnapshot.route
    val showBack = chromeRoute != null && chromeRoute != AppDestination.Library.route
    // 2026-11-05 方向策略：主界面（主页/图库/待上传 三 tab）未选取时允许随系统旋转；选取状态与其余
    // 子路由保持竖屏。manifest 已不再静态锁定；此处按纯函数结果动态设置 requestedOrientation。
    // runCatching：多窗口等极端场景下系统可能拒绝设置，方向保持现状即可，不该让应用崩溃。
    val freeRotation = allowsFreeRotation(currentRoute, library.selection != null)
    val orientationContext = LocalContext.current
    LaunchedEffect(freeRotation) {
        (orientationContext as? android.app.Activity)?.let { activity ->
            val _ = runCatching {
                activity.requestedOrientation =
                    if (freeRotation) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
        }
    }
    val pageTitle = when (chromeRoute) {
        AppDestination.Library.route -> selectionTopBarTitle(library.selection, library.view) ?: "ShutterDown"
        AppDestination.Import.route -> sourceBrowserTitle(sourceUi)
        else -> pageTitleFor(chromeRoute, serverId = chromeSnapshot.serverId, targetId = chromeSnapshot.targetId)
    }
    val snackbar = remember { SnackbarHostState() }
    // 分享失败提示用：挂在 ShutterDownApp 上，不随选取模式退出/锁定而取消。
    val snackbarScope = rememberCoroutineScope()
    // 反馈通道统一（§8.3）：全局唯一反馈入口——同一 scope 上串行 show、新消息替换旧消息、
    // 同文案去重窗口；AppNavHost/LibraryScreen/PhotoViewerScreen 的瞬时反馈都经它走本 Scaffold
    // 的 SnackbarHost（全应用不再使用 Toast）。
    val feedback = remember { FeedbackController(snackbarScope, snackbar) }
    // 反馈控制器在 LockGate 外接收事件，锁定期间关闭现有 Snackbar 并丢弃新反馈。
    SideEffect { feedback.setLocked(lockUi != UiLock.UNLOCKED) }
    val uploadUi by upload.ui.collectAsStateWithLifecycle()
    val onUploadFeedbackRoute = currentRoute == AppDestination.Library.route || currentRoute == AppDestination.Tasks.route
    LaunchedEffect(onUploadFeedbackRoute, uploadUi.error, uploadUi.message) {
        if (onUploadFeedbackRoute) {
            uploadUi.error?.let { feedback.show(it, FeedbackDuration.LONG); upload.clearError() }
            uploadUi.message?.let { feedback.show(it); upload.clearMessage() }
        }
    }
    val canShowRunFeedback by rememberUpdatedState(onUploadFeedbackRoute && lockUi == UiLock.UNLOCKED)
    LaunchedEffect(snackbar) {
        UploadRunHost.feedback.consumeWhen(snapshotFlow { canShowRunFeedback }) { result ->
            // Complete each run's Snackbar before advancing the queue, including identical messages.
            snackbar.showSnackbar(
                message = result.text,
                duration = if (result.isError) SnackbarDuration.Long else SnackbarDuration.Short,
            )
        }
    }
    LaunchedEffect(ui.message) {
        ui.message?.let { feedback.show(it); model.clearMessage() }
    }
    // 2026-11-28：设置操作的瞬时结果（目标路径同步结果 / 因未决上传跳过 / 同步失败）经同一全局
    // Snackbar 入口展示；这些消息在保存成功、页面已返回列表后才落地，只能由根级消费者承接。
    // 放在 LockGate 之外：锁定期间由 FeedbackController 丢弃，不在锁屏上泄露任何信息。
    val settingsMessage by settings.ui.collectAsStateWithLifecycle()
    LaunchedEffect(settingsMessage.message) {
        settingsMessage.message?.let { feedback.show(it, FeedbackDuration.LONG); settings.clearMessage() }
    }
    // 【安全边界·不变量 6】LockGate 的内容切换（LOCKED / MASKED_UNKNOWN / UNLOCKED）永不加退出、交叉淡入淡出或任何
    // 过渡动画：回前台首帧之前必须已上锁，不能让解锁态内容在动画里多留一帧。Motion.kt 的动效仅用于解锁后的内容内部。
    LockGate(
        lockUi,
        onUnlockRequest = onUnlockRequest,
        problemText = authProblem,
        onOpenSecuritySettings = onOpenSecuritySettings,
        settingsLaunchError = settingsLaunchError,
        onDismissSettingsLaunchError = session::clearSettingsLaunchError,
    ) {
        // 选取模式批量删除的简洁确认（2026-11-04）；删除本身直接走仓库路径，
        // 结果只以既有 snackbar 反馈，不再有额外结果界面。
        // 2026-11-04：确认框与确认态都放在 LockGate 保护的 composition 内——
        // 锁定时整棵内容树（含本 Dialog 与其 remember 状态）不再组合，确认框随之消失、
        // 确认态随组合销毁而重置，不可能在锁定状态下确认不可恢复删除；确认执行前再按
        // 会话锁状态把关一次（参照 LockGate/SessionViewModel 既有契约）。
        var pendingDeleteSelection by remember { mutableStateOf<Set<String>?>(null) }
        pendingDeleteSelection?.let { selectedIds ->
            DeletePhotosDialog(
                photoCount = selectedIds.size,
                onDismiss = { pendingDeleteSelection = null },
                onConfirm = {
                    pendingDeleteSelection = null
                    if (session.lockUi.value == UiLock.UNLOCKED) model.hardDeleteSelected(selectedIds)
                },
            )
        }
        // 查看器转场仅改变悬浮顶栏的位置和透明度。各路由始终在全屏 NavHost 内按自己的 inset 布局。
        val chromeFractionState = animateFloatAsState(
            targetValue = if (immersivePhotoViewer) 0f else 1f,
            animationSpec = Motion.chrome(toImmersive = immersivePhotoViewer),
            label = "chromeFraction",
        )
        val chromeVisible by remember { derivedStateOf { chromeFractionState.value > 0f } }
        val chromeFraction = remember(chromeFractionState) { { chromeFractionState.value } }
        var measuredTopBarBottomPx by remember { mutableIntStateOf(0) }
        val safeTopInset = WindowInsets.safeDrawing.only(WindowInsetsSides.Top).asPaddingValues().calculateTopPadding()
        val measuredBarBottom = with(LocalDensity.current) { measuredTopBarBottomPx.toDp() }
        val documentTopPadding = documentContentTopPadding(safeTopInset, measuredBarBottom)

        val rootBackdrop = rememberLayerBackdrop()
        val pageBackdrops = remember { PageBackdrops<LayerBackdrop>() }
        val topBarBackdrop = pageBackdrops[chromeRoute] ?: rootBackdrop
        val importHasSelection = sourceUi.selectedIds.isNotEmpty() && !sourceUi.importSubmitted
        val snackbarReserve by animateDpAsState(
            snackbarFloatingBarReserve(currentRoute, importHasSelection), Motion.medium(), label = "snackbarReserve",
        )
        val bannerMargin by animateDpAsState(
            statusBannerHorizontalPadding(currentRoute), Motion.medium(), label = "bannerMargin",
        )
        Box(Modifier.fillMaxSize()) {
            // 根录制层只包含壁纸。将 Scaffold 或其消费端录入会在 HWUI 形成渲染树环。
            AppWallpaper(Modifier.fillMaxSize().layerBackdrop(rootBackdrop))
            Scaffold(
                containerColor = Color.Transparent,
                contentColor = MaterialTheme.colorScheme.onBackground,
                contentWindowInsets = WindowInsets(0),
                snackbarHost = {
                    SnackbarHost(
                        snackbar,
                        modifier = Modifier
                            .windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                            .padding(bottom = snackbarReserve),
                    )
                },
            ) { scaffoldPadding ->
                // Scaffold 没有内置应用栏且 inset 为零，导航视口由各路由自行布局。
                StatusBannerContainer(
                    ui = ui,
                    onClearError = model::clearError,
                    documentTopPadding = documentTopPadding,
                    modifier = Modifier.consumeWindowInsets(scaffoldPadding),
                    bannerModifier = Modifier
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                        .offset {
                            val top = statusBannerTopPadding(safeTopInset, documentTopPadding, chromeFraction())
                            IntOffset(0, top.roundToPx())
                        }
                        .padding(horizontal = bannerMargin),
                ) { documentContentPadding ->
                    val pageChrome = PageChrome(
                        topBarBottom = effectiveFloatingBarBottom(safeTopInset, measuredBarBottom),
                        documentContentPadding = documentContentPadding,
                        chromeVisible = chromeVisible,
                        chromeFraction = chromeFraction,
                    )
                    // 图库 pager 内的 Hero 仅采样根壁纸，避免采到自身所在的图库录制层。
                    CompositionLocalProvider(LocalGlassBackdrop provides rootBackdrop) {
                        AppNavHost(
                            navController = navController,
                            pageChrome = pageChrome,
                            model = model,
                            ui = ui,
                            photos = photos,
                            photosLoaded = photosLoaded,
                            serversOrNull = serversOrNull,
                            targetsOrNull = targetsOrNull,
                            settingsLaunchError = settingsLaunchError,
                            onDismissSettingsLaunchError = session::clearSettingsLaunchError,
                            importFlow = importFlow,
                            sourceDelete = sourceDelete,
                            upload = upload,
                            uploadUi = uploadUi,
                            settings = settings,
                            feedback = feedback,
                            lockEnabled = lockEnabled,
                            onToggleLock = { enabled ->
                                // Enabling now goes through the availability precheck + one confirmation
                                // (2026-11-05：167/:170 — no fake enable, guide to system settings when
                                // no lock-screen credential is enrolled); disabling only after a fresh auth
                                // confirmation. Lock strictness is unchanged (0-grace instant relock).
                                if (enabled) onEnableLockRequest() else onDisableLockRequest()
                            },
                            // 破坏性确认的执行前复核：读会话锁的实时状态（对话框本身已在 LockGate content 内）。
                            isUnlocked = { session.lockUi.value == UiLock.UNLOCKED },
                            positions = session.positions,
                            // 全屏查看器顶栏分享入口（2026-11-05 需求）：与主界面分享走同一 ShareFiles 路径，
                            // 经同一 SHARE 外部流程登记（不变量 6 的 60 秒豁免只认这条路径）。
                            shareFlow = session.shareFlow,
                            pageBackdrops = pageBackdrops,
                        )
                    }
                }
            }
            // 内容路由用 chromeRoute（沉浸时冻结为进入前的路由）；收起中（immersive）整条顶栏不可交互，
            // 避免在查看器已显示后还点到正在淡出的旧顶栏动作。
            if (chromeVisible) CollapsibleChrome(chromeFraction, interactive = !immersivePhotoViewer) {
                CompositionLocalProvider(LocalGlassBackdrop provides topBarBackdrop) {
                    GlassSurface(
                        modifier = Modifier
                            .onSizeChanged { if (it.height > 0) measuredTopBarBottomPx = it.height }
                            .fillMaxWidth()
                            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                            .padding(
                                start = FloatingTopBarHorizontalMargin,
                                end = FloatingTopBarHorizontalMargin,
                                top = FloatingTopBarTopGap,
                            ),
                        shape = RoundedCornerShape(28.dp),
                        shadowElevation = 4.dp,
                        role = GlassRole.Float,
                    ) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = FloatingTopBarMinHeight).padding(horizontal = 4.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
                            val inSelection = chromeRoute == AppDestination.Library.route && library.selection != null
                            val navKind = if (showBack) 1 else if (inSelection) 2 else 0
                            AnimatedContent(targetState = navKind, transitionSpec = { Motion.fadeThrough() }, label = "topBarNav") { kind ->
                                // 淡出中的旧图标吞掉指针事件，点击回调也重新检查当前页面。
                                val settled = isSettled()
                                when (kind) {
                                    1 -> IconButton(modifier = Modifier.blockPointerUnless(settled), onClick = {
                                        if (!isSettled()) return@IconButton
                                        if (chromeRoute == AppDestination.Import.route) importFlow.leaveBrowsing()
                                        if (backDispatcher != null && (isImportTailRoute(chromeRoute) ||
                                            chromeRoute == AppDestination.ServerEdit.route || chromeRoute == AppDestination.TargetEdit.route)) {
                                            // 交给页面的 BackHandler，与系统返回键共用出口。
                                            backDispatcher.onBackPressed()
                                        } else if (navController.previousBackStackEntry != null) {
                                            navController.popBackStack()
                                        }
                                    }) {
                                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                                    }
                                    2 -> IconButton(
                                        modifier = Modifier.blockPointerUnless(settled),
                                        onClick = { if (isSettled()) model.exitSelection() },
                                    ) { Icon(Icons.Default.Close, contentDescription = "取消选取") }
                                    else -> Spacer(Modifier.width(12.dp))
                                }
                            }
                            // 无权重的动作先测量，长动作标签保留宽度，标题在剩余空间内省略。
                            Box(Modifier.weight(1f)) {
                                // 勾选数量及来源相册名的变化更新同一标题槽。
                                val titleKey = when {
                                    inSelection -> "\u0000selection"
                                    chromeRoute == AppDestination.Import.route -> chromeRoute
                                    else -> pageTitle
                                }
                                AnimatedContent(
                                    targetState = titleKey to pageTitle,
                                    transitionSpec = { Motion.fadeThrough() },
                                    contentKey = { it.first },
                                    label = "topBarTitle",
                                ) { (_, title) ->
                                    Text(title, style = AppTypography.pageTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            val actionRoute = when (chromeRoute) {
                                AppDestination.Library.route, AppDestination.Tasks.route, AppDestination.Import.route -> chromeRoute
                                else -> null
                            }
                            val libraryActions = library.takeIf { actionRoute == AppDestination.Library.route }
                            val importAllSelected = if (actionRoute == AppDestination.Import.route && sourceUi.selectedIds.isNotEmpty()) {
                                SourceSelectionTransitions.isActiveBucketAllSelected(sourceUi)
                            } else null
                            AnimatedContent(
                                targetState = Triple(actionRoute, libraryActions, importAllSelected),
                                transitionSpec = { Motion.fadeThrough() },
                                contentKey = { (route, state, _) -> route to state?.let { (it.selection != null) to it.view } },
                                label = "topBarActions",
                            ) { (route, libState, allSelected) ->
                                val settled = isSettled()
                                val interaction = if (settled) Modifier else {
                                    Modifier.blockPointerUnless(false).clearAndSetSemantics {}
                                }
                                Row(interaction, verticalAlignment = Alignment.CenterVertically) {
                                    when (route) {
                                        AppDestination.Tasks.route -> TasksTopBarActions(upload, uploadUi, canAct = { isSettled() })
                                        AppDestination.Import.route -> if (allSelected != null) {
                                            SourceBrowserTopBarActions(allSelected) { if (isSettled()) importFlow.toggleSelectAll() }
                                        }
                                    }
                                    if (libState != null) {
                                        val selection = libState.selection
                                        val barActions = libraryTopBarActions(libState.view, selection != null)
                                        if (selection != null) {
                                            // 2026-11-04：分享所选到微信等第三方应用；分享内容与上传同路径处理——
                                            // 渲染成上传同款 JPG（q80、无 EXIF/无位置、方向落实到像素、sRGB、白底、不缩放），原片不外泄；
                                            // 经 FileProvider 授权（单张 ACTION_SEND，多张 ACTION_SEND_MULTIPLE）。
                                            val shareContext = LocalContext.current
                                            val shareScope = rememberCoroutineScope()
                                            // 纯 UI 状态：渲染期间换成转圈并禁用按钮（ShareFiles 内部的重入保护仍是权威）。
                                            var sharing by remember { mutableStateOf(false) }
                                            MotionIconButton(
                                                onClick = {
                                                    if (!isSettled()) return@MotionIconButton
                                                    // 渲染在 IO 线程逐张串行，回主线程再弹分享面板；准备期间的重复点击被 ShareFiles 忽略。
                                                    val picked = selection.selected
                                                    sharing = true
                                                    shareScope.launch {
                                                        try {
                                                            val outcome = ShareFiles.share(shareContext, picked, photos, session.shareFlow)
                                                            if (outcome.launchFailed) {
                                                                feedback.show("分享失败，请重试", FeedbackDuration.LONG)
                                                            } else if (outcome.failed > 0) {
                                                                // 不吞失败原因：以全局反馈通道提示处理失败张数（严重错误用 Long 时长）。
                                                                feedback.show("${outcome.failed} 张处理失败", FeedbackDuration.LONG)
                                                            }
                                                        } finally {
                                                            sharing = false
                                                        }
                                                    }
                                                },
                                                enabled = selection.selected.isNotEmpty() && !sharing,
                                            ) {
                                                // 2026-11-08：分享图标 ↔ 进度圈 淡入淡出（Short 150ms）。
                                                Crossfade(targetState = sharing, animationSpec = Motion.short(), label = "shareBusy") { busy ->
                                                    if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                                    else Icon(Icons.Filled.Share, contentDescription = "分享所选")
                                                }
                                            }
                                            // 2026-11-04：选取模式顶栏新增“删除”——把选中照片从本应用完全移除
                                            // （记录 + 私有副本，走既有仓库删除路径）；仅一个简洁确认对话框，无结果总结界面。
                                            MotionIconButton(
                                                onClick = { if (isSettled()) pendingDeleteSelection = selection.selected.toSet().takeIf { it.isNotEmpty() } },
                                                enabled = selection.selected.isNotEmpty(),
                                            ) { Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.delete_selected_photos)) }
                                            if (LibraryTopBarAction.UNSEND in barActions) {
                                                // 2026-11-04：原 ArrowBack 与顶栏"返回"同形、含义不清，换 Undo 撤销语义。
                                                MotionIconButton(
                                                    onClick = { if (isSettled()) upload.unsend(selection.selected) { model.exitSelection() } },
                                                    enabled = selection.selected.isNotEmpty(),
                                                ) { Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = "撤回") }
                                            }
                                            // 2026-11-08：「送入待上传」已从顶栏右上角移到图库右下角悬浮圆形按钮
                                            // （LibraryScreen，三态见 sendFabState），此处不再有发送入口。
                                        } else {
                                            // v0.1.6：待上传 tab 顶栏的上传按钮只导航到「上传任务」页，不再 runAllPending、
                                            // 不自动触发上传——进入后由各目标组头的「上传」按钮触发（runningCount>0 才可用）。
                                            // 任务页在恢复完成前仍可达（只读视图；写操作由仓库层就绪守卫拦截）。
                                            if (LibraryTopBarAction.UPLOAD in barActions) {
                                                IconButton(onClick = { if (isSettled()) navController.navigate(AppDestination.Tasks.route) }) {
                                                    Icon(Icons.Filled.CloudUpload, contentDescription = "上传任务")
                                                }
                                            }
                                            if (LibraryTopBarAction.SORT in barActions) {
                                                LibraryGroupMenu(
                                                    mode = libState.groupMode,
                                                    available = settled && !immersivePhotoViewer,
                                                    onSelect = { if (isSettled()) model.setGroupMode(it) },
                                                )
                                            }
                                            // v0.1.4：设置按钮只留在主页顶栏。
                                            if (LibraryTopBarAction.SETTINGS in barActions) {
                                                IconButton(onClick = { if (isSettled()) navController.navigate(AppDestination.Settings.route) }) {
                                                    Icon(Icons.Default.Settings, contentDescription = "设置")
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 导入收尾页（导入会话 / 删源页）：它们自带 BackHandler，所有返回路径（系统返回键、顶栏返回、
 * 页面“返回”按钮）统一落到图库（2026-11-04），顶栏返回因此走返回分发器而不是直接 popBackStack。
 */
internal fun isImportTailRoute(route: String?): Boolean =
    route != null && (route.startsWith("importSession/") || route.startsWith("sourceDelete"))

/**
 * 全局顶栏内容应对应的路由：沉浸式查看器路由（photo/…）下冻结为进入前的稳定路由 [lastStableRoute]
 * （无则回退图库路由——photo 路由唯一的来源；进程恢复直落 photo 时无稳定路由，回退当前 photo 路由会让顶栏
 * 仍显示「照片」），使顶栏收起期间不出现「照片」标题层；其余路由即当前路由。
 */
internal fun chromeContentRoute(currentRoute: String?, lastStableRoute: String?): String? =
    chromeContentSnapshot(
        ChromeRouteSnapshot(currentRoute),
        lastStableRoute?.let { ChromeRouteSnapshot(it) },
    ).route

/**
 * 页面语义标题：按当前 route 解析（带参数的 route 用前缀匹配），供全局顶栏使用。
 * serverId/targetId 为编辑页导航实参：缺失 = 新增（顶栏显示「添加…」），存在 = 编辑。
 * 注意 targetEdit 的 serverId 只是新增目标时的预选，不决定新增/编辑，故目标页只看 targetId。
 */
internal fun pageTitleFor(route: String?, serverId: String? = null, targetId: String? = null): String = when {
    route == null -> "ShutterDown"
    route.startsWith("photo/") -> "照片"
    route.startsWith("importSession/") -> "导入进行中"
    route.startsWith("uploadJob/") -> "任务详情"
    route.startsWith("conflict/") -> "处理冲突"
    route.startsWith("reconcile/") -> "核对归属"
    route.startsWith("serverEdit") -> if (serverId == null) "添加服务器" else "编辑服务器"
    route.startsWith("targetEdit") -> if (targetId == null) "添加目标" else "编辑目标"
    route.startsWith("sourceDelete") -> "从相册删除原片"
    route == AppDestination.Import.route -> "导入"
    // 2026-11-03：整理界面即主界面——主界面标题显示应用名，不再显示"整理"；
    // 其余子页仍显示各自语义标题。
    route == AppDestination.Library.route -> "ShutterDown"
    route == AppDestination.Tasks.route -> "上传任务"
    route == AppDestination.Settings.route -> "设置"
    route == AppDestination.DebugLog.route -> "日志"
    route == AppDestination.Licenses.route -> "开源许可"
    else -> "ShutterDown"
}

/** Collapsed-by-default technical detail lines (revision / evidence / engine fields) kept out of the main view. */
@Composable
internal fun DiagnosticsSection(lines: List<String>) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "隐藏诊断信息" else "诊断信息") }
        // 展开/收起：fadeIn + expandVertically（Medium 250ms）。
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn(Motion.enter()) + expandVertically(Motion.enter()),
            exit = fadeOut(Motion.exit(Motion.Medium)) + shrinkVertically(Motion.exit(Motion.Medium)),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                lines.forEach { line -> Text(line, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}

private data class PreviewLoad(val bitmap: Bitmap? = null, val problem: String? = null)

@Composable
internal fun AssetPreview(file: File, orientation: Int, modifier: Modifier, zoomable: Boolean = false) {
    val preview by produceState(PreviewLoad(), file.path, file.lastModified(), orientation) {
        value = PreviewLoad()
        var ownedBitmap: Bitmap? = null
        try {
            value = withContext(Dispatchers.IO) {
                when (val result = AndroidImageRenderer().preview(file, maxEdge = 1600)) {
                    is VaultResult.Success -> { ownedBitmap = result.value; PreviewLoad(bitmap = result.value) }
                    is VaultResult.Unsupported -> PreviewLoad(problem = "无法预览此照片")
                    is VaultResult.NeedsValidation -> PreviewLoad(problem = "无法预览此照片")
                    is VaultResult.Rejected -> PreviewLoad(problem = "无法预览此照片")
                    is VaultResult.Failure -> PreviewLoad(problem = "解码失败")
                }
            }
            awaitCancellation()
        } finally { ownedBitmap?.recycle() }
    }
    var scale by remember(file.path) { mutableFloatStateOf(1f) }
    var x by remember(file.path) { mutableFloatStateOf(0f) }; var y by remember(file.path) { mutableFloatStateOf(0f) }
    // 「重置缩放」动画：Animatable 进度 0→1，缩放/平移按起点线性插值回 1×/0（Medium 250ms）。
    // 用户再次手势（detectTransformGestures）时取消动画，避免与手指抢状态。
    val resetScope = rememberCoroutineScope()
    var resetJob by remember(file.path) { mutableStateOf<Job?>(null) }
    Column {
        Box(modifier.clipToBounds().background(MaterialTheme.colorScheme.surfaceContainerHighest), contentAlignment = Alignment.Center) {
            val image = preview.bitmap
            val problem = preview.problem
            if (image == null) {
                if (problem != null) Text(problem, style = MaterialTheme.typography.bodySmall)
                else LoadingState("正在加载预览…")
            }
            else Image(image.asImageBitmap(), "照片预览", Modifier.fillMaxSize()
                .then(if (zoomable) Modifier.pointerInput(file.path) { detectTransformGestures { _, pan, zoom, _ ->
                    resetJob?.cancel()
                    scale = (scale * zoom).coerceIn(1f, 6f); x += pan.x; y += pan.y
                } } else Modifier)
                .graphicsLayer(scaleX = scale, scaleY = scale, translationX = x, translationY = y), contentScale = ContentScale.Fit)
        }
        if (zoomable) TextButton(onClick = {
            val s0 = scale; val x0 = x; val y0 = y
            resetJob?.cancel()
            resetJob = resetScope.launch {
                Animatable(0f).animateTo(1f, Motion.medium()) {
                    scale = s0 + (1f - s0) * value; x = x0 * (1f - value); y = y0 * (1f - value)
                }
                scale = 1f; x = 0f; y = 0f
            }
        }) { Text("重置缩放") }
    }
}

/**
 * 顶栏随 [fraction]（0=收起，1=完整）上滑并淡出。保持测量尺寸，让阴影越过玻璃条底缘。
 * 用于进入/退出全屏查看器时与路由转场同步（见 [ShutterDownApp] 的 chromeFraction 说明）。
 * 仅作用于已解锁内容内部，与 LockGate 的锁内容切换（永不动画，不变量 6）无关。
 */
@Composable
private fun CollapsibleChrome(fraction: () -> Float, interactive: Boolean = true, content: @Composable () -> Unit) {
    Box(
        Modifier
            .blockPointerUnless(interactive)
            .then(if (interactive) Modifier else Modifier.clearAndSetSemantics {})
            .graphicsLayer {
                val progress = fraction()
                alpha = progress
                translationY = -size.height * (1f - progress)
            },
    ) { content() }
}
