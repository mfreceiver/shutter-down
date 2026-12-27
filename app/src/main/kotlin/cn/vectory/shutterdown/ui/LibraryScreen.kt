// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.lazy.grid.GridCells

import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Home
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import cn.vectory.shutterdown.R
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import cn.vectory.shutterdown.BuildConfig
import androidx.compose.foundation.shape.CircleShape
import cn.vectory.shutterdown.core.*
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.Target
import coil3.compose.AsyncImage
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop

/**
 * 主界面（2026-11-03 定稿；2026-11-04 增加主页）：底部玻璃胶囊三 tab——主页（HOME：应用标志+
 * 导入入口，启动落地页）、图库（LIBRARY：导入排序+分组）与待上传（PENDING_UPLOAD：未终态上传
 * 任务引用的照片按目标分组）。选取模式顶栏动作在
 * [ShutterDownApp]；底部状态条已删除（动作移入顶栏）。选取=冻结快照，长按只选锚点。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryScreen(
    photos: List<Photo>,
    photosLoaded: Boolean,
    library: LibraryBrowserState,
    ui: LibraryUiState,
    model: LibraryViewModel,
    servers: List<Server>,
    targets: List<Target>,
    openPhoto: (String) -> Unit,
    onImport: () -> Unit = {},
    onUnsend: (Set<String>) -> Unit = {},
    /** 全局反馈通道（§8.3 统一）：「再按一次退出」等瞬时提示走全局 SnackbarHost，不再使用 Toast。 */
    feedback: FeedbackController,
    positions: UiPositionHolder = remember { UiPositionHolder() },
    // 2026-11-28：上传运行时的退出确认统一由 AppNavHost 挂在根路由后的 UploadExitGuard 负责
    //（它直接订阅 UploadRunHost.runState，无 stateIn 派生滞后）；本页不再维护第二套 confirmExit 对话框。
    /** 2026-11-08：首页「上传」按钮 = 跳转到上传任务页（[onUploadAll] 仅导航，不触发上传；
     *  参数名沿用旧名以免大范围改动共享文件）。[canUploadAll] 为 false 时置灰。 */
    canUploadAll: Boolean = false,
    onUploadAll: () -> Unit = {},
    /** 2026-11-08：右下角悬浮圆形「送入待上传」按钮的点击（打开发送面板；三态见 [sendFabState]）。 */
    onSend: () -> Unit = {},
    topBarBottom: Dp? = null,
    /** 提供本页录制层给全局顶栏，销毁时按同一实例注销。 */
    onBackdropAvailable: (LayerBackdrop) -> Unit = {},
    onBackdropDisposed: (LayerBackdrop) -> Unit = {},
) {
    val context = LocalContext.current
    // v0.1.6（R05）：进程级单例，解锁/重组/回到图库都不重建（内存缓存因此保留，缩略图不再闪白）。
    val loader = remember { Thumbnails.imageLoader(context) }
    // v0.1.6（R13 + R08）：两个网格的 state 提升到本层——切 tab 时分支被换出组合也不丢滚动；初值取自进程内存
    // holder（锁后内容树重建时恢复锁前滚动位置），并实时写回 holder。LazyGridState 本身不持有照片内容。
    val libraryGridState = rememberLazyGridState(positions.libraryScroll.index, positions.libraryScroll.offset)
    val pendingGridState = rememberLazyGridState(positions.pendingScroll.index, positions.pendingScroll.offset)
    LaunchedEffect(libraryGridState) {
        snapshotFlow { libraryGridState.firstVisibleItemIndex to libraryGridState.firstVisibleItemScrollOffset }
            .collect { (index, offset) -> positions.saveLibraryScroll(index, offset) }
    }
    LaunchedEffect(pendingGridState) {
        snapshotFlow { pendingGridState.firstVisibleItemIndex to pendingGridState.firstVisibleItemScrollOffset }
            .collect { (index, offset) -> positions.savePendingScroll(index, offset) }
    }
    val selection = library.selection
    // 网格底部只避让底部胶囊（胶囊底留白 16 + 高 56 + 间距 16 = 88dp）；右下角按钮已移除（v0.1.4：
    // 发送在选取顶栏右端，上传在待上传顶栏）。
    val gridBottomPadding = Dimens.FloatingBarReserve

    // 2026-11-03 第 6 项：根目的地返回键——有选中先取消选中；无选中时两次退出，
    // 第一次 toast「再按一次退出」，2 秒内再按才 exit（纯决策在 [libraryBackAction]，可单测）。
    val activity = context as? android.app.Activity
    // 2026-11-03：null 哨兵代替 Long.MIN_VALUE——`now - Long.MIN_VALUE` 会溢出为负，
    // 导致首次按返回即 EXIT_APP。判定纯函数 awaitingSecondBackPress（可单测）。
    var lastBackAt by remember { mutableStateOf<Long?>(null) }
    BackHandler(enabled = true) {
        when (libraryBackAction(selection != null, awaitingSecondBackPress(lastBackAt, System.currentTimeMillis()))) {
            LibraryBackAction.CANCEL_SELECTION -> model.exitSelection()
            LibraryBackAction.EXIT_APP -> activity?.finish()
            LibraryBackAction.PRESS_AGAIN_TO_EXIT -> {
                lastBackAt = System.currentTimeMillis()
                // 反馈通道统一（§8.3）：Toast 改全局 snackbar；2 秒双击退出窗口逻辑（lastBackAt/awaitingSecondBackPress）不变。
                feedback.show("再按一次退出")
            }
        }
    }

    // 2026-11-05 横向滑动换 tab：三页（主页｜图库｜待上传）放进 HorizontalPager，pager 页码与
    // library.view 双向同步（纯映射/决策见 LibraryPager.kt）。PagerState 用 remember（不存档）而非
    // rememberPagerState——初始页永远取自当前 library.view，避免存档页码与 ViewModel 中 view 不一致
    //（例如导入完成后 AppNavHost 把 view 设为图库，返回时不能被旧页码盖回）。
    val pagerState = remember { PagerState(libraryViewToPage(library.view)) { LIBRARY_PAGES.size } }
    // 程序化滚动（点 tab / 外部 setView）进行中的目标页；非 null 时 pager→view 回写被抑制，
    // 否则 主页→待上传 的动画经过图库页会把 view 临时改成图库（并误清选取态）。
    var programmaticTarget by remember { mutableStateOf<Int?>(null) }
    // view → pager：点 tab / 外部 setView（如"前往主页"、导入完成回图库）→ 用 Motion.medium 平滑滚动过去。
    LaunchedEffect(library.view) {
        // 同时看页内偏移：上一次程序化滚动被新 tab 点击取消时，pager 可能已 currentPage==目标页却停在两页之间，
        // 仍须 animateScrollToPage 吸附；用户拖动/惯性中（isScrollInProgress）则不介入。
        val target = libraryPagerSyncTarget(
            library.view,
            pagerState.currentPage,
            pagerState.currentPageOffsetFraction,
            pagerState.isScrollInProgress,
        ) ?: return@LaunchedEffect
        programmaticTarget = target
        try {
            pagerState.animateScrollToPage(target, animationSpec = Motion.medium())
        } finally {
            // 被用户手势打断（animateScrollToPage 被抢占取消）或正常结束都在此放开抑制；
            // 放开后下方 collector 会以 pager 实际停留页重新对账 view。
            if (programmaticTarget == target) programmaticTarget = null
        }
    }
    // pager → view：用户滑动时 currentPage 越过半页即写回，顶栏标题/动作同步更新，底栏高亮直接读取连续偏移。
    val currentView by rememberUpdatedState(library.view)
    LaunchedEffect(pagerState) {
        snapshotFlow { (programmaticTarget != null) to pagerState.currentPage }.collect { (suppressed, page) ->
            libraryViewFromPager(suppressed, page, currentView)?.let { model.setView(it) }
        }
    }

    Box(Modifier.fillMaxSize()) {
        // 2026-11-16 液态玻璃：把「pager + 不透明页面底色」录制成背景层，供 GlassSurface
        // 做真实 backdrop blur。layerBackdrop 必须挂在背景内容本身（挂公共祖先会把玻璃组件自身录进层，
        // 采到的是自身的模糊，背景透不出来）；tab 条/FAB 是其兄弟节点，不受录制，二者均读取该层。
        // pager 内 Hero 只继承根壁纸层，不能消费本地 glassBackdrop，避免录制层自采样。
        // v0.3.5 起全局顶栏也消费该层（经 onBackdropAvailable 桥接）：顶栏在本组合之外、层外消费者，
        // 同样无自采样；实测根级层外消费页面层稳定（对比：把"壁纸+整棵内容"录成根层会 hwui 崩溃）。
        // 2026-11-16 v0.3.2 修复：此前只把透明的 pager 录进层——Scaffold 的不透明底色画在本组合
        // 之外，网格间隙/无照片区域采到的是透明像素，模糊后透出空洞、玻璃难辨。做法与 SourceBrowserScreen /
        // PhotoViewerScreen 对齐：把同色不透明底色（Scaffold 默认 containerColor = colorScheme.background）
        // 挂在 layerBackdrop 同一节点上一起录制，保证层内处处是实色。
        val glassBackdrop = rememberLayerBackdrop()
        val disposeBackdrop by rememberUpdatedState(onBackdropDisposed)
        DisposableEffect(glassBackdrop) {
            onBackdropAvailable(glassBackdrop)
            onDispose { disposeBackdrop(glassBackdrop) }
        }
        // 手势冲突处理：网格纵向滚动、主页纵向 verticalScroll 与 pager 横向正交，嵌套滚动互不抢；
        // 网格长按+滑动连续选择在 Initial 通道只有长按触发后才消费事件，长按前未移动 → pager 无拖动可抢；
        // 选取态下进一步禁用滑动换页（见 libraryPagerUserScrollEnabled）。
        Box(
            Modifier
                .fillMaxSize()
                .layerBackdrop(glassBackdrop)
                // 底色必须是实心且与 pager 同层录制（见上）：2026-11-17 起底色 = 应用壁纸（与根壁纸层
                // 同一渐变、同 fillMaxSize，尺寸对齐无缝）——tab 条/FAB 的玻璃模糊采到
                // "壁纸 + 缩略图"，壁纸纹理从网格间隙透出，不再是纯色底。
        ) {
        AppWallpaper(Modifier.fillMaxSize())
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
            userScrollEnabled = libraryPagerUserScrollEnabled(selecting = selection != null),
            key = { LIBRARY_PAGES[it] },
            beyondViewportPageCount = 1,
        ) { page ->
            val pageView = LIBRARY_PAGES[page]
            Box(
                Modifier.fillMaxSize().graphicsLayer {
                    // 轻微淡入 + 视差；读 pager 状态发生在绘制阶段，不触发重组。
                    val effect = libraryPageEffect((pagerState.currentPage - page) + pagerState.currentPageOffsetFraction)
                    alpha = effect.alpha
                    translationX = effect.translationFraction * size.width
                },
            ) {
                LibraryPageContent(
                    pageView = pageView,
                    photos = photos,
                    photosLoaded = photosLoaded,
                    library = library,
                    ui = ui,
                    model = model,
                    servers = servers,
                    targets = targets,
                    loader = loader,
                    libraryGridState = libraryGridState,
                    pendingGridState = pendingGridState,
                    gridBottomPadding = gridBottomPadding,
                    topBarBottom = topBarBottom,
                    openPhoto = openPhoto,
                    onImport = onImport,
                    canUploadAll = canUploadAll,
                    onUploadAll = onUploadAll,
                )
            }
        }
        }
        // 底部三 tab 玻璃胶囊（2026-11-04）：主页｜图库｜待上传。icon-only，无障碍语义由 icon 的
        // contentDescription（tab 名）提供；选中高亮为胶囊形（GlassTab）。浮在 pager 之上，不随页滑动。
        // 窄屏（居中的 196dp tab 条会撞上右下角 56dp FAB，见 [tabBarPlacement]）时 tab 条改为左对齐；
        // 宽屏保持居中。两者同为 bottom=16dp，与 FAB 同高同基线不变。
        val width = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }
        val tabBarAlignment = when (tabBarPlacement(width.value)) {
            TabBarPlacement.CENTER -> Alignment.BottomCenter
            TabBarPlacement.START -> Alignment.BottomStart
        }
        val tabBarStartPadding = if (tabBarAlignment == Alignment.BottomStart) FloatingBarGeometry.FAB_END_DP.dp else 0.dp
        // 玻璃组件（tab 条与 FAB）都是 pager 的兄弟节点：真实 blur 只能通过本 Provider 拿到背景层。
        // 2026-11-16 把 Provider 范围从 tab 条扩到 FAB——GlassFab 不经过 GlassSurface、自带 drawBackdrop，
        // 读不到背景层时仍回退为原来的半透明实色（视觉与旧版一致），读到才做真实 backdrop blur。
        fun highlight(view: LibraryView) = libraryTabHighlight(
            libraryViewToPage(view), pagerState.currentPage, pagerState.currentPageOffsetFraction,
        )
        CompositionLocalProvider(LocalGlassBackdrop provides glassBackdrop) {
            GlassTabBar(Modifier.align(tabBarAlignment).padding(start = tabBarStartPadding, bottom = 16.dp)) {
                GlassTab(
                    selected = library.view == LibraryView.HOME,
                    highlight = { highlight(LibraryView.HOME) },
                    label = "主页",
                    icon = Icons.Filled.Home,
                    onClick = { model.setView(LibraryView.HOME) },
                )
                GlassTab(
                    selected = library.view == LibraryView.LIBRARY,
                    highlight = { highlight(LibraryView.LIBRARY) },
                    label = "图库",
                    icon = Icons.AutoMirrored.Filled.List,
                    onClick = { model.setView(LibraryView.LIBRARY) },
                )
                GlassTab(
                    selected = library.view == LibraryView.PENDING_UPLOAD,
                    highlight = { highlight(LibraryView.PENDING_UPLOAD) },
                    label = "待上传",
                    icon = Icons.Filled.CloudUpload,
                    onClick = { model.setView(LibraryView.PENDING_UPLOAD) },
                )
            }
            // 2026-11-08：「送入待上传」右下角悬浮圆形按钮（原在顶栏右上角，难以触摸）。
            // 与底部 tab 条同一水平行：同样 bottom=16dp、直径 56dp = tab 条高度（tab minHeight 48 + 垂直 padding 4×2），
            // 因而垂直居中对齐；end=16dp。外层 Scaffold 已消费系统栏 insets（导航栏/手势区），横屏同样适用
            // （横屏下 tab 条居中、按钮靠右，宽度足够不重叠）。三态：未进入选取 → 隐藏；选取但 0 张 → 灰色不可点；≥1 → 可点。
            val fabState = sendFabState(library.view, selection?.selected?.size)
            // 退出动画期间保持最后一个可见态（否则 selection 变 null 的一帧里按钮会先变灰再淡出）：
            // 显示态 = 当前可见态，否则取「最后一个可见态」；后者在 SideEffect（组合提交后）更新，组合期不写任何状态。
            var lastVisibleFab by remember { mutableStateOf(SendFabState.DISABLED) }
            SideEffect { if (fabState != SendFabState.HIDDEN) lastVisibleFab = fabState }
            val displayedFab = sendFabDisplayState(fabState, lastVisibleFab)
            // 点击时复核**当前**状态：退出动画期间（已 HIDDEN）沿用 displayedFab 的外观，但点击不得再打开发送面板。
            val currentFab by rememberUpdatedState(fabState)
            AnimatedVisibility(
                visible = fabState != SendFabState.HIDDEN,
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 16.dp),
                enter = fadeIn(Motion.enter()) + scaleIn(Motion.enter(), initialScale = 0.8f),
                exit = fadeOut(Motion.exit(Motion.Medium)) + scaleOut(Motion.exit(Motion.Medium), targetScale = 0.8f),
            ) {
                GlassFab(
                    onClick = { if (sendFabClickAllowed(currentFab)) onSend() },
                    enabled = displayedFab == SendFabState.ENABLED,
                    icon = Icons.AutoMirrored.Filled.Send,
                    contentDescription = "送入待上传",
                    shape = CircleShape,
                )
            }
        }
    }
}

/**
 * 单页内容（[pageView] 指明这是哪一页，而不是当前选中 tab）：每页自己按 [pageView] 过滤照片并决定
 * 内容种类，滑动中相邻两页可同时显示各自正确内容。页内 Crossfade 只在骨架→内容、空态→网格等
 * "同一页内容种类变化"时生效（150ms）。两个网格的 LazyGridState 在 [LibraryScreen] 提升，页被换出组合不丢滚动。
 * 注意：这是解锁后的内容内部切换，与 LockGate 的锁内容切换（永不动画，不变量 6）无关。
 */
@Composable
private fun LibraryPageContent(
    pageView: LibraryView,
    photos: List<Photo>,
    photosLoaded: Boolean,
    library: LibraryBrowserState,
    ui: LibraryUiState,
    model: LibraryViewModel,
    servers: List<Server>,
    targets: List<Target>,
    loader: coil3.ImageLoader,
    libraryGridState: LazyGridState,
    pendingGridState: LazyGridState,
    gridBottomPadding: Dp,
    topBarBottom: Dp?,
    openPhoto: (String) -> Unit,
    onImport: () -> Unit,
    canUploadAll: Boolean,
    onUploadAll: () -> Unit,
) {
    val selection = library.selection
    val filtered = remember(photos, pageView, ui.pendingSendIds) {
        filterByView(photos, pageView, ui.pendingSendIds)
    }
    val contentKind = when {
        // 主页（2026-11-04）：不依赖照片加载/是否为空，始终可达（首次启动落地页，含导入入口）。
        pageView == LibraryView.HOME -> LibraryContentKind.HOME
        // 加载中显示骨架，不显示“空图库”文案（参照 ShutterDownApp 现有原则）。
        !photosLoaded -> LibraryContentKind.SKELETON
        photos.isEmpty() -> LibraryContentKind.EMPTY_ALL
        filtered.isEmpty() -> LibraryContentKind.EMPTY_FILTERED
        pageView == LibraryView.PENDING_UPLOAD -> LibraryContentKind.PENDING_GRID
        else -> LibraryContentKind.LIBRARY_GRID
    }
    val gridTopInset = topBarBottom ?: libraryGridTopInset(WindowInsets.statusBars.asPaddingValues().calculateTopPadding())
    Crossfade(targetState = contentKind, animationSpec = Motion.short(), label = "libraryContent") { kind ->
        when (kind) {
            LibraryContentKind.HOME -> HomePage(onImport = onImport, canUploadAll = canUploadAll, onUploadAll = onUploadAll)
            LibraryContentKind.SKELETON -> LibrarySkeleton(gridTopInset)
            LibraryContentKind.EMPTY_ALL -> EmptyState(
                // PhotoLibrary is extended-only; core's List is the nearest collection/library icon.
                icon = Icons.AutoMirrored.Filled.List,
                title = "还没有照片",
                body = "从系统相册添加照片。",
                modifier = Modifier.fillMaxSize(),
                action = EmptyStateAction(stringResource(R.string.action_import), onImport, leadingIcon = Icons.Filled.Download),
            )
            LibraryContentKind.EMPTY_FILTERED -> EmptyState(
                icon = Icons.AutoMirrored.Filled.List,
                title = if (pageView == LibraryView.PENDING_UPLOAD) "暂无待上传的照片" else "图库暂无照片",
                body = if (pageView == LibraryView.PENDING_UPLOAD) "发送后的照片会出现在这里。"
                else "已发送的照片在「待上传」。",
                modifier = Modifier.fillMaxSize(),
            )
            LibraryContentKind.LIBRARY_GRID -> LibraryGrid(
                groups = libraryGroups(filtered, library.groupMode, java.time.ZoneId.systemDefault()),
                gridState = libraryGridState,
                loader = loader,
                selection = selection,
                model = model,
                openPhoto = openPhoto,
                topInset = gridTopInset,
                bottomPadding = gridBottomPadding,
            )
            LibraryContentKind.PENDING_GRID -> PendingUploadGrid(
                groups = pendingUploadServerGroups(filtered, ui.pendingTargets, servers, targets),
                gridState = pendingGridState,
                loader = loader,
                selection = selection,
                model = model,
                openPhoto = openPhoto,
                topInset = gridTopInset,
                bottomPadding = gridBottomPadding,
            )
        }
    }
}

/**
 * 主页（2026-11-04；v0.1.4 版式改为与锁屏一致）：顶部标题「ShutterDown」在顶栏，正文不重复应用名。
 * 上块（≈38% 屏高居中）：圆底应用标志 + slogan「照片整理分发专家」+ 版本号；底部「导入」按钮
 * （左侧导入图标）几何与锁屏解锁键相同（[HeroLayout]：半宽 ≤200dp、高 56dp、底距 160dp，高于底部胶囊）。
 */
@Composable
private fun HomePage(onImport: () -> Unit, canUploadAll: Boolean, onUploadAll: () -> Unit) {
    // 整页版式与三页空态共用 [HeroPage]（2026-11-05：空态以主页为基准）。
    // 2026-11-05：主按钮上方新增次级「上传」按钮；2026-11-08 改为
    // 「跳转到上传任务页」，不再立即触发上传。入口位置恒定。主按钮（导入）几何不动。
    HeroPage(
        button = {
            HeroSecondaryButton(onClick = onUploadAll, text = "上传", enabled = canUploadAll, leadingIcon = Icons.AutoMirrored.Filled.Send)
            HeroPrimaryButton(onClick = onImport, text = stringResource(R.string.action_import), leadingIcon = Icons.Filled.Download)
        },
    ) {
        AppEmblem()
        Text(
            "照片整理分发专家",
            style = AppTypography.pageTitle, // 2026-11-05：对齐锁屏观感，slogan 提一档（titleLarge）
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "版本 ${BuildConfig.VERSION_NAME}",
            style = AppTypography.body,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 网格滚过玻璃条下方，首行从条底起算，再由网格补上自己的间距。 */
internal fun libraryGridTopInset(statusBarInset: Dp): Dp =
    statusBarInset + FloatingTopBarTopGap + FloatingTopBarMinHeight

/** 图库 tab 网格：分组全宽 header 行 + 照片格（[libraryGroups] 纯函数决定分组与顺序）。 */
@Composable
private fun LibraryGrid(
    groups: List<LibraryPhotoGroup>,
    gridState: LazyGridState,
    loader: coil3.ImageLoader,
    selection: SelectionState?,
    model: LibraryViewModel,
    openPhoto: (String) -> Unit,
    topInset: Dp,
    bottomPadding: Dp,
) {
    val order = remember(groups) { groups.flatMap { g -> g.photos.map { it.id } } }
    val contentPadding = PaddingValues(
        start = Dimens.GridEdge, end = Dimens.GridEdge,
        top = LIBRARY_GRID_TOP_GAP_DP.dp + topInset, bottom = bottomPadding,
    ) // 顶部间距与待上传共用同一常量；底部留白避让胶囊（及右下角按钮）
    LazyVerticalGrid(
        columns = GridCells.Adaptive(104.dp),
        state = gridState,
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(Dimens.GridGutter),
        horizontalArrangement = Arrangement.spacedBy(Dimens.GridGutter),
        modifier = Modifier.fillMaxSize().dragSelectGrid(gridState, contentPadding, order, selection, model),
    ) {
        groups.forEachIndexed { groupIndex, group ->
            if (group.showHeader) {
                item(key = group.key, span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        group.title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.motionItem(this).padding(top = sectionHeaderTopPaddingDp(groupIndex == 0, 8).dp),
                    )
                }
            }
            items(group.photos, key = { it.id }) { photo ->
                PhotoCell(photo, loader, selectionMode = selection != null,
                    checked = selection?.selected?.contains(photo.id) == true,
                    modifier = Modifier.motionItem(this),
                    onClick = {
                        if (selection != null) model.toggleSelected(photo.id)
                        else openPhoto(photo.id)
                    },
                    onLongClick = {
                        // 无障碍长按动作；触摸长按/滑动选择由 dragSelectGrid 处理（只选长按锚点，universe 冻结）。
                        if (selection == null) model.enterSelection(order, photo.id)
                    })
            }
        }
    }
}

/**
 * 待上传 tab 网格（2026-11-04）：双层分组——先按目标服务器、组内再按目标（Target）；
 * 内层栏目名 `目标昵称@服务器昵称`（[pendingUploadServerGroups] 纯函数）。
 */
@Composable
private fun PendingUploadGrid(
    groups: List<PendingUploadServerGroup>,
    gridState: LazyGridState,
    loader: coil3.ImageLoader,
    selection: SelectionState?,
    model: LibraryViewModel,
    openPhoto: (String) -> Unit,
    topInset: Dp,
    bottomPadding: Dp,
) {
    val order = remember(groups) { groups.flatMap { s -> s.targets.flatMap { g -> g.photos.map { it.id } } } }
    val contentPadding = PaddingValues(
        start = Dimens.GridEdge, end = Dimens.GridEdge,
        top = LIBRARY_GRID_TOP_GAP_DP.dp + topInset, bottom = bottomPadding,
    ) // 顶部间距与图库共用同一常量；底部留白避让胶囊与右下角按钮
    LazyVerticalGrid(
        columns = GridCells.Adaptive(104.dp),
        state = gridState,
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(Dimens.GridGutter),
        horizontalArrangement = Arrangement.spacedBy(Dimens.GridGutter),
        modifier = Modifier.fillMaxSize().dragSelectGrid(gridState, contentPadding, order, selection, model),
    ) {
        groups.forEachIndexed { serverIndex, server ->
            // 外层服务器组头（2026-11-04）：键带层级前缀，与内层目标组头 key 互斥。
            item(key = "server:${server.serverKey}", span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    server.serverLabel,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.motionItem(this).padding(top = sectionHeaderTopPaddingDp(serverIndex == 0, 12).dp),
                )
            }
            server.targets.forEachIndexed { targetIndex, group ->
                // 内层目标组头：`目标昵称@服务器昵称`；key 仍是稳定目标身份。
                item(key = "header:${group.key}", span = { GridItemSpan(maxLineSpan) }) {
                    // 2026-11-05：标题栏右侧显示该目标下未结项的照片总数（「共 12 张」，口径见 [PendingUploadGroup.countText]；
                    // 含冲突/待核对与失败项，与任务页「待上传 N 张」口径不同，故用中性文案）。
                    Row(
                        modifier = Modifier.motionItem(this).fillMaxWidth()
                            .padding(top = sectionHeaderTopPaddingDp(targetIndex == 0, 8).dp, start = 4.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            group.label,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(end = Dimens.s8),
                        )
                        Text(
                            group.countText,
                            style = AppTypography.supporting,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
                items(group.photos, key = { it.id }) { photo ->
                    PhotoCell(photo, loader, selectionMode = selection != null,
                        checked = selection?.selected?.contains(photo.id) == true,
                        modifier = Modifier.motionItem(this),
                        onClick = {
                            if (selection != null) model.toggleSelected(photo.id)
                            else openPhoto(photo.id)
                        },
                        onLongClick = {
                            if (selection == null) model.enterSelection(order, photo.id)
                        })
                }
            }
        }
    }
}

/** 图库主体区的"内容种类"：作为 Crossfade 的 key（同种类内数据变化不交叉淡入）。 */
private enum class LibraryContentKind { HOME, SKELETON, EMPTY_ALL, EMPTY_FILTERED, LIBRARY_GRID, PENDING_GRID }

/** 加载骨架：与真实网格同样的 Adaptive(104dp) 列宽/边距，画 2–3 行占位格（不可滚动）。 */
@Composable
internal fun LibrarySkeleton(
    gridTopInset: Dp,
    gridState: LazyGridState = rememberLazyGridState(),
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(104.dp),
        state = gridState,
        contentPadding = PaddingValues(start = Dimens.GridEdge, end = Dimens.GridEdge, top = LIBRARY_GRID_TOP_GAP_DP.dp + gridTopInset),
        verticalArrangement = Arrangement.spacedBy(Dimens.GridGutter),
        horizontalArrangement = Arrangement.spacedBy(Dimens.GridGutter),
        userScrollEnabled = false,
        modifier = Modifier.fillMaxSize(),
    ) {
        // 9 格：3 列 → 3 行，4 列 → 2 行多一格；与 PhotoCell 共用 9:16 竖版比例避免加载完跳动。
        items(9) {
            Box(Modifier.fillMaxWidth().aspectRatio(PHOTO_CELL_ASPECT_RATIO).thumbnailCell())
        }
    }
}

/** 整理页（唯一根目的地）返回键决策（2026-11-03）。 */
internal enum class LibraryBackAction {
    /** 有选中：先取消选中，不退出。 */
    CANCEL_SELECTION,
    /** 无选中、2 秒窗口内的第二次返回：真正退出。 */
    EXIT_APP,
    /** 无选中、第一次返回：提示"再按一次退出"并开启 2 秒窗口。 */
    PRESS_AGAIN_TO_EXIT,
}

/**
 * 纯函数返回状态机（可单测）：hasSelection → 永远先取消选中；
 * awaitingSecondPress（2 秒窗口内已按过一次）→ 退出；否则进入"再按一次"窗口。
 */
internal fun libraryBackAction(hasSelection: Boolean, awaitingSecondPress: Boolean): LibraryBackAction = when {
    hasSelection -> LibraryBackAction.CANCEL_SELECTION
    awaitingSecondPress -> LibraryBackAction.EXIT_APP
    else -> LibraryBackAction.PRESS_AGAIN_TO_EXIT
}

@Composable
internal fun PhotoCell(
    photo: Photo,
    loader: coil3.ImageLoader,
    selectionMode: Boolean,
    checked: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val request = remember(photo.id, photo.effectiveAsset.file.path, photo.effectiveAsset.file.lastModified()) {
        Thumbnails.thumbnailRequest(context, photo.effectiveAsset.file, 256)
    }
    // 2026-11-04：缩略图不裁方形——保留原始宽高比（ContentScale.Fit，不裁剪不拉伸）。
    // 2026-12-14：列表格子统一 9:16 竖版比例（PHOTO_CELL_ASPECT_RATIO），所有格子等高，
    // 消除同行横/竖图混排时 LazyVerticalGrid 顶对齐导致的图片偏上问题；Coil 加载前即确定格子尺寸，
    // 无首帧跳动。选择标记跟随格子尺寸，不参与测量。
    // 触摸/语义（N）：选取模式下整格是一个 Role.Checkbox 的 toggleable 单节点（内部 SelectionMark 仅视觉，
    // 不带点击语义），读屏只读一次「名称 + 已选中/未选中」；非选取模式保持普通点击打开。
    val tapModifier = if (selectionMode) {
        Modifier.toggleable(value = checked, role = Role.Checkbox, onValueChange = { onClick() })
    } else {
        Modifier.clickable(onClick = onClick)
    }
    Box(
        modifier
            .fillMaxWidth()
            .aspectRatio(PHOTO_CELL_ASPECT_RATIO)
            // 触摸长按交给网格级 dragSelectGrid（长按+滑动连续选择）；这里只保留点击，
            // 长按仅作为无障碍动作暴露（semantics），避免格子自带长按与网格拖选抢事件。
            .semantics {
                onLongClick(label = "选择") { onLongClick(); true }
                if (selectionMode) stateDescription = if (checked) "已选中" else "未选中"
            }
            .then(tapModifier),
        contentAlignment = Alignment.Center,
    ) {
        // 内容层：选中缩到 0.92 + 主色半透明遮罩（150ms）；小圆角裁剪 + surfaceContainerLow 占位底色（缩略图未就绪时不显示成空洞）。
        Box(Modifier.fillMaxSize().selectionScale(checked).thumbnailCell(), contentAlignment = Alignment.Center) {
            // 固定 9:16 格子内水平+竖直居中，Fit 保留照片原始宽高比（不裁剪、不拉伸）。
            AsyncImage(model = request, imageLoader = loader, contentDescription = photo.originalName,
                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                alignment = Alignment.Center,
                modifier = Modifier.fillMaxSize().padding(2.dp))
            // 2026-11-04 取消编辑功能：「已编辑」角标随之移除（无界面路径产生处理版）。
            // 2026-11-05（EXIF 缺失以导入时刻为拍摄时间）：
            // “缺时间”角标不再有语义（captureTime 不会再为 null 的业务状态），整块移除。
            SelectionScrim(checked = checked)
            SelectionMark(selectionMode = selectionMode, checked = checked)
        }
    }
}
// CellBadge 已随“缺时间”角标一并移除（2026-11-05；它没有其他使用点）。
