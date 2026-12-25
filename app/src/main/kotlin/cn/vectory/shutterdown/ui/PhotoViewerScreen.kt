// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import cn.vectory.shutterdown.R
import cn.vectory.shutterdown.core.Photo
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 沉浸式全屏照片浏览（2026-11-04）：点击图库照片直接进入本界面（原照片详情界面整体移除）。
 * - 顶栏（紧凑 48dp，自绘，紧贴状态栏下沿）：返回 + 照片名（计划名，缺计划名回退原文件名）；右侧 信息（EXIF 弹窗，一键复制整段）与
 *   删除（先确认应用私有副本，确认后才 hardDelete）。
 * - 左右滑动 = 当前图库列表（调用方按当前 tab 的分组/排序顺序展开后传入）。
 * - 应用常规背景色、保留系统状态栏、无底部导航；照片水平垂直居中（Fit）铺满整屏，顶栏是浮在照片之上的
 *   玻璃圆角条（2026-11-16：经 io.github.kyant0:backdrop 对照片做真实 backdrop blur）；单页查看复用 [PhotoViewer]
 *   （捏合 1–6×、双击、长按按需解码原图）。
 * - 删除收尾（纯决策 [viewerDeleteLanding]，可单测）：删当前照片跳相邻（优先右侧，末张回退左侧），
 *   删完最后一张退出。
 */
@Composable
internal fun PhotoViewerScreen(
    /** 当前图库列表按现有分组/排序展开后的有序照片集。 */
    photos: List<Photo>,
    initialPhotoId: String,
    ui: LibraryUiState,
    model: LibraryViewModel,
    onExit: () -> Unit,
    /** 全局反馈通道（§8.3 统一）：低版本「已复制」提示走全局 SnackbarHost，不再使用 Toast。 */
    feedback: FeedbackController,
    /** 实时读会话锁（确认删除前复核）；默认 false = fail closed。 */
    isUnlocked: () -> Boolean = { false },
    /** 当前正在看的照片 id 变化（初次定位与翻页稳定后）：写入进程内存的位置 holder，供锁后恢复（R08）。 */
    onDisplayed: (String) -> Unit = {},
    /**
     * 顶栏分享入口（2026-11-05 需求）：分享当前照片，走既有 [ShareFiles.share]（与上传同路径渲染的
     * JPG、FileProvider 授权、processed-if-present 有效版本），并经同一 [ShareFlowTracker] 登记
     * ExternalKind.SHARE 豁免（不变量 6：分享面板往返 60 秒内回前台不重锁）。null = 不显示分享入口。
     */
    shareFlow: ShareFlowTracker? = null,
) {
    // 删除成功（onDeleted 回调）后本地即刻移除，Room 流随后的更新与之收敛。
    var deletedIds by remember { mutableStateOf(setOf<String>()) }
    val visible = remember(photos, deletedIds) { photos.filter { it.id !in deletedIds } }
    val visibleIds = remember(visible) { visible.map { it.id } }
    val pagerState = rememberPagerState(initialPage = visibleIds.indexOf(initialPhotoId).takeIf { it >= 0 } ?: 0) { visible.size }
    // 删除后列表收缩：按纯函数落点夹取；删空退出。
    LaunchedEffect(visible.size) {
        viewerDeleteLanding(pagerState.currentPage, visible.size)?.let { landing ->
            // 删除后的落点用动画滚动（视觉上相邻页滑入而不是瞬跳）；数据集重定位（下方）仍瞬时。
            if (landing != pagerState.currentPage) pagerState.animateScrollToPage(landing)
        } ?: onExit()
    }
    // 数据集变化（上游 Room 重算/重排序）时按当前照片 id 重新定位——页码
    // 锚定照片身份而不是数组下标，列表前后插入/删除不会让当前页悄悄显示成别的照片。
    // displayedId 记录"用户正在看的那张"：翻页（settledPage）跟随更新；数据集变化时优先滚回
    // 该照片的新下标，照片已不在集合则夹取当前页（与删除落点语义一致）。
    var displayedId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(visibleIds) {
        if (visibleIds.isEmpty()) return@LaunchedEffect
        if (displayedId == null) {
            displayedId = visibleIds.getOrNull(pagerState.currentPage)
            return@LaunchedEffect
        }
        val target = displayedId?.let { id -> visibleIds.indexOf(id).takeIf { it >= 0 } }
            ?: pagerState.currentPage.coerceAtMost(visibleIds.lastIndex)
        if (target != pagerState.currentPage) pagerState.scrollToPage(target)
        displayedId = visibleIds.getOrNull(target)
    }
    // LaunchedEffect 的 key 是 pagerState（进程内恒定），collect 闭包
    // 若直接捕获 visible 会一直是首次组合时的旧列表（删 B 滑 D 后 displayedId 锚到过期集合、
    // 上游数据变化也拽不动）。rememberUpdatedState 让 collect 每次读最新列表。
    val currentVisible by androidx.compose.runtime.rememberUpdatedState(visible)
    // R08：displayedId 一变就同步进位置 holder（查看器随锁定被拆掉，onDispose 时已来不及记录）。
    val latestOnDisplayed by androidx.compose.runtime.rememberUpdatedState(onDisplayed)
    LaunchedEffect(displayedId) { displayedId?.let { latestOnDisplayed(it) } }
    LaunchedEffect(pagerState) {
        androidx.compose.runtime.snapshotFlow { pagerState.settledPage }.collect { page ->
            currentVisible.getOrNull(page)?.id?.let { displayedId = it }
        }
    }

    // 2026-11-16 隐藏 chrome 模式：单击照片切换顶栏+状态栏 scrim 显隐；首次进入默认显示。
    // 单击检测挂在 PhotoViewer 内部与双击缩放同一个 detectTapGestures（onDoubleTap 非空时单击自动等待
    // 双击窗口超时才回调），捏合/长按在各自独立 pointerInput，互不干扰。
    var chromeVisible by remember { mutableStateOf(true) }
    // 2026-11-16 分享生命周期：shareScope/sharing 原先声明在下方 AnimatedVisibility 内的
    // 工具条子树里——隐藏 chrome 时该子树（含 rememberCoroutineScope 与 sharing 状态）被销毁，
    // 导出中的分享协程随 scope 取消且无任何提示。提升到查看器组合层（AnimatedVisibility 之外、仍在
    // LockGate 解锁内容树内）：隐藏 chrome 只是不显示按钮，导出协程继续跑完并正常给反馈。
    val shareContext = LocalContext.current
    val shareScope = rememberCoroutineScope()
    var sharing by remember { mutableStateOf(false) }
    // EXIF 弹窗（信息 icon）：懒加载整段事实性报告（仅客观字段，不变量 2），一键复制到剪贴板。
    var showInfo by remember { mutableStateOf(false) }
    val current = visible.getOrNull(pagerState.currentPage)
    var pendingDelete by remember { mutableStateOf<PendingViewerDelete?>(null) }
    // 2026-11-04：查看器背景用应用常规背景色（保留系统状态栏，图标颜色随主题），顶栏紧贴
    // 状态栏下沿。此前 Scaffold 与 TopAppBar 各避让一次 statusBars → 双倍空隙；现在 Scaffold 在查看器
    // 路由不消费 inset（ShutterDownApp contentWindowInsets），由下面的自绘紧凑顶栏唯一处理一次。
    // 2026-11-16 液态玻璃（追加任务）：Column 改 Box 叠层——照片铺满整屏（含顶栏后方），顶栏作为浮动玻璃栏
    // 叠在照片之上，经 GlassSurface 采样照片层做真实 backdrop blur。
    // 接线规则：layerBackdrop 挂在「照片 + 不透明页面底色」这个背景节点上，玻璃顶栏必须是它的**兄弟节点**
    // （挂在公共 Box 上再把顶栏包进同一棵树，会把玻璃栏自身也录进背景层 → 自采样糊成一片）。
    // 两个 AlertDialog（删除确认、EXIF 长文）仍在玻璃树之外，保持普通 Material 对话框：危险操作与长文本
    // 要有最高对比度，不玻璃化。
    val viewerBackdrop = rememberLayerBackdrop()
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Box(
            Modifier
                .fillMaxSize()
                .layerBackdrop(viewerBackdrop)
                // 底色改壁纸（2026-11-17，与根层共用渐变）：照片按 Fit 显示，四周留白处显壁纸，
                // 玻璃顶栏模糊采到"壁纸 + 照片"；壁纸与 pager 同层录制，层内处处实心。
        ) {
            AppWallpaper(Modifier.fillMaxSize())
            // 页身份 = 照片 id——数据集变化（删除/插入）时 Pager 按内容 key 复用/滑动，
            // 不按下标错配页面。
            HorizontalPager(
                state = pagerState,
                // 照片区域不再让出 48dp 顶栏高度（顶栏浮在照片上），只保留系统栏避让（底部导航/手势区；横屏侧边）。
                modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)),
                key = { visibleIds.getOrNull(it) ?: it },
                // v0.1.5：相邻页预先组合/解码，滑动时不再出现"正在加载…"空白闪动（只多保留左右各 1 页）。
                beyondViewportPageCount = 1,
            ) { page ->
                val photo = visible.getOrNull(page) ?: return@HorizontalPager
                // 无障碍动作：TalkBack 用户给照片节点一个显式的「显示/隐藏工具栏」自定义动作
                // （label 随 chromeVisible 状态化），激活走与单击同一个 chromeVisible 翻转（同一
                // detectTapGestures 语义，不新增 tap 检测器、不影响双击缩放等待窗口）。
                val toggleChrome = { chromeVisible = !chromeVisible }
                PhotoViewer(
                    photo.effectiveAsset.file,
                    photo.original.file,
                    Modifier.fillMaxSize(),
                    toolbarActionLabel = if (chromeVisible) "隐藏工具栏" else "显示工具栏",
                    onSingleTap = toggleChrome,
                )
            }
        }
        // 工具条隐藏时状态栏图标仍可见，所以底色保护留在工具条动画之外。
        StatusBarScrim(MaterialTheme.colorScheme.background, Modifier.align(Alignment.TopCenter))
        // 玻璃顶栏随 chromeVisible 收放。
        // 动画用 Motion 体系既有 token：chrome(toImmersive)（EmphasizedDecelerate/Accelerate + Long/Short），
        // 与全局 CollapsibleChrome 顶栏收放的观感一致；AnimatedVisibility 退场完成后内容移出组合树，
        // TalkBack 不会聚焦到已隐藏的返回/删除按钮（比"仅视觉隐藏"更稳妥，无可聚焦的隐形控件）。
        AnimatedVisibility(
            visible = chromeVisible,
            modifier = Modifier.align(Alignment.TopCenter),
            enter = fadeIn(Motion.enter()) + slideInVertically(Motion.enter()) { -it },
            exit = fadeOut(Motion.exit()) + slideOutVertically(Motion.exit()) { -it },
        ) {
            CompositionLocalProvider(LocalGlassBackdrop provides viewerBackdrop) {
                // 浮动工具条：insets 与四周留白都在玻璃外形之外（padding 在 shadow/clip/drawBackdrop 之前），
                // 状态栏区域保持干净；Viewer 角色底色与前景随主题（与全局顶栏同一材质），
                // 仅把模糊填充下限提高一档，保证压在任意亮度的照片上时图标仍可辨识。
                GlassSurface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                        .padding(start = Dimens.m12, end = Dimens.m12, top = Dimens.s8),
                    shape = RoundedCornerShape(Dimens.xl24),
                    role = GlassRole.Viewer,
                ) {
                    val toolbarTint = LocalContentColor.current
                    Row(
                        Modifier.fillMaxWidth().height(48.dp).padding(horizontal = Dimens.xs4),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                    IconButton(onClick = onExit) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = toolbarTint)
                    }
                    Text(
                        viewerTitleText(current),
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        // 排版规范化（2026-11-05）：查看器顶栏标题刻意用 titleMedium（浮在照片上，比页标题小一档），不并入 AppTypography.pageTitle。
                        style = MaterialTheme.typography.titleMedium,
                        color = toolbarTint,
                    )
                    MotionIconButton(onClick = { showInfo = true }, enabled = current != null) { // 2026-11-08：置灰过渡
                        Icon(Icons.Filled.Info, contentDescription = stringResource(R.string.photo_info_action), tint = toolbarTint)
                    }
                    // 2026-11-05 需求：全屏浏览期间分享当前照片——与主界面分享完全同路径（ShareFiles 渲染上传同款
                    // JPG、FileProvider 授权、同一 ShareFlowTracker 的 ExternalKind.SHARE 豁免登记），不绕过不变量 6。
                    // 准备期间（IO 渲染中）的重复点击由 ShareFiles 内部 ShareReentryGuard 忽略（outcome.ignored）。
                    if (shareFlow != null) {
                        // shareScope/sharing 已提升到查看器层（见上方无障碍动作注释），隐藏 chrome 不再中断分享。
                        MotionIconButton(
                            onClick = {
                                val photo = current ?: return@MotionIconButton
                                sharing = true
                                shareScope.launch {
                                    try {
                                        val outcome = ShareFiles.share(shareContext, listOf(photo.id), photos, shareFlow)
                                        if (outcome.launchFailed) feedback.show("分享失败，请重试", FeedbackDuration.LONG)
                                        else if (outcome.failed > 0) feedback.show("${outcome.failed} 张处理失败", FeedbackDuration.LONG)
                                    } finally { sharing = false }
                                }
                            },
                            enabled = current != null && !sharing,
                        ) {
                            // 2026-11-08：分享图标 ↔ 进度圈 淡入淡出（Short 150ms）。
                            androidx.compose.animation.Crossfade(targetState = sharing, animationSpec = Motion.short(), label = "shareBusy") { busy ->
                                if (busy) CircularProgressIndicator(Modifier.size(20.dp), color = toolbarTint, strokeWidth = 2.dp)
                                else Icon(Icons.Filled.Share, contentDescription = "分享", tint = toolbarTint)
                            }
                        }
                    }
                    // v0.1.6（R01）：删除在最右端且与「信息」之间留 8dp，避免误触；点击只打开确认对话框，
                    // 不调用 hardDelete（确认后才删，见 [runConfirmedViewerDelete]）。
                    Spacer(Modifier.width(8.dp))
                    MotionIconButton(
                        onClick = { pendingDelete = requestViewerDelete(current, ui.busy) },
                        enabled = current != null && !ui.busy,
                    ) { Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.action_delete), tint = toolbarTint) }
                    Spacer(Modifier.width(4.dp))
                }
                }
            }
        }
    }

    // v0.1.6（R01）：确认对话框与待删状态都在 LockGate 的 content 组合内——锁定时整棵内容树（含本对话框与
    // pendingDelete）不再组合，对话框随之消失、状态随组合销毁重置；确认执行前再按会话锁状态把关一次。
    pendingDelete?.let { request ->
        DeletePhotosDialog(
            photoCount = 1,
            onDismiss = { pendingDelete = null },
            onConfirm = {
                pendingDelete = null
                runConfirmedViewerDelete(
                    request = request,
                    unlocked = isUnlocked(),
                    presentIds = visibleIds.toSet(),
                    hardDelete = { id, revision ->
                        model.hardDelete(id, revision) { deletedIds = deletedIds + id }
                    },
                )
            },
        )
    }

    if (showInfo && current != null) {
        PhotoInfoDialog(current, onDismiss = { showInfo = false })
    }
}

@Composable
private fun PhotoInfoDialog(photo: Photo, onDismiss: () -> Unit) {
    var diagnostics by remember(photo.id, photo.revision) { mutableStateOf<Result<String>?>(null) }
    var attempt by remember(photo.id, photo.revision) { mutableIntStateOf(0) }
    LaunchedEffect(photo.id, photo.revision, attempt) {
        diagnostics = withContext(Dispatchers.IO) { readPhotoDiagnostics { buildPhotoDiagnostics(photo) } }
    }
    val report = diagnostics?.getOrNull()
    val failed = diagnostics?.isFailure == true
    val clipboard = LocalClipboard.current
    val copyScope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = LocalSecureWindowPolicy.current),
        title = { Text(stringResource(R.string.photo_info_title)) },
        text = {
            if (report != null) {
                LazyColumn {
                    item { Text(report, style = AppTypography.supporting, fontFamily = FontFamily.Monospace) }
                }
            } else {
                Column {
                    Text(stringResource(if (failed) R.string.photo_info_unavailable else R.string.photo_info_loading))
                    if (failed) {
                        TextButton(onClick = {
                            diagnostics = null
                            attempt++
                        }) { Text(stringResource(R.string.action_retry)) }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    report?.let { text ->
                        copyScope.launch { clipboard.copyPlainText(text) }
                    }
                },
                enabled = report != null,
            ) { Text(stringResource(R.string.action_copy)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) } },
    )
}

/** 待确认的查看器删除请求：点击删除时冻结“要删的那一张”（id + revision），确认前不触碰仓库。 */
internal data class PendingViewerDelete(val photoId: String, val revision: Long)

/** 点击删除按钮：只产生待确认请求（无照片或正忙 → null），**不**调用 hardDelete。 */
internal fun requestViewerDelete(current: Photo?, busy: Boolean): PendingViewerDelete? =
    if (current == null || busy) null else PendingViewerDelete(current.id, current.revision)

/**
 * 用户点「删除」确认后才调用 [hardDelete]；返回是否真正发起。锁定（[unlocked]=false，复核会话锁）、
 * 照片已不在当前集合（[presentIds]）时不删。取消 = 根本不调用本函数，因此取消不删。
 */
internal fun runConfirmedViewerDelete(
    request: PendingViewerDelete,
    unlocked: Boolean,
    presentIds: Set<String>,
    hardDelete: (id: String, revision: Long) -> Unit,
): Boolean {
    if (!unlocked || request.photoId !in presentIds) return false
    hardDelete(request.photoId, request.revision)
    return true
}

/** 顶栏照片名：计划名优先（上传命名 yyyy-MM-dd HHmmss-n.jpg），缺计划名回退原文件名。 */
internal fun viewerTitleText(photo: Photo?): String = photo?.plannedUploadName ?: photo?.originalName ?: ""

/**
 * 删除当前页后的落点（纯函数，可单测）：列表删空 → null（退出）；否则夹取到合法相邻页——
 * 当前页仍在范围内停原位语义（右侧照片顶上来），删的是末页则回退到新的末页（左侧相邻）。
 */
internal fun viewerDeleteLanding(currentPage: Int, remainingCount: Int): Int? =
    if (remainingCount <= 0) null else currentPage.coerceAtMost(remainingCount - 1)
