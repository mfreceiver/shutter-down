// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import cn.vectory.shutterdown.core.Photo
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.Target
import com.kyant.backdrop.backdrops.LayerBackdrop

/** Typed navigation destinations; 整理 (Library) is the single main screen (2026-11-02 用户指令：拆除 3-root 底栏), 设置/上传任务为子路由。 */
sealed class AppDestination(val route: String, val label: String) {
    /** S3a self-built MediaStore browse entry — reached from 整理 (empty-state button / active-segment FAB); no longer a bottom tab. */
    data object Import : AppDestination("sourceBrowser", "导入")
    data object Library : AppDestination("library", "整理")
    /** 子页（非 root）：整理页右上角齿轮入口（2026-11-02 用户指令）。 */
    data object Settings : AppDestination("settings", "设置")
    /** 子页（非 root）：上传任务列表，从整理页顶栏入口进入，保证任务状态仍可见。 */
    data object Tasks : AppDestination("tasks", "上传任务")
    data object Licenses : AppDestination("licenses", "开源许可")

    /** 子页：设置→调试→日志（2026-11-04 需求）：环形缓冲的操作/网络/流程日志查看与复制。 */
    data object DebugLog : AppDestination("debugLog", "日志")

    /** 沉浸式全屏照片浏览（2026-11-04）：点击图库照片直接进入，取代原照片详情子页。 */
    data object PhotoViewer : AppDestination("photo/{$PHOTO_ID_ARG}", "照片") {
        fun photoRoute(photoId: String) = "photo/$photoId"
    }

    /** S4 import-in-progress screen; the sessionId gates starting the batch exactly once. */
    data object ImportSession : AppDestination("importSession/{$SESSION_ID_ARG}", "导入进行中") {
        fun importRoute(sessionId: Int) = "importSession/$sessionId"
    }

    /** S10 job detail: per-item state, failure-code copy, retry / conflict handling. */
    data object UploadJob : AppDestination("uploadJob/{$JOB_ID_ARG}", "任务详情") {
        fun route(jobId: String) = "uploadJob/$jobId"
    }

    /** S5 source delete; photoId 为要删除原片的照片 id（逗号分隔批量）。无跟进/恢复入口
     *  （2026-11-04：发起系统授权请求后本应用任务即完成）。 */
    data object SourceDelete : AppDestination("sourceDelete?photoId={$PHOTO_ID_ARG}", "删除相册原片") {
        fun route(photoId: String) = "sourceDelete?photoId=$photoId"
    }

    /** S11 per-item conflict handling; replace is confirmed here, never batched. */
    data object Conflict : AppDestination("conflict/{$JOB_ID_ARG}/{$ITEM_ID_ARG}", "处理冲突") {
        fun route(jobId: String, itemId: String) = "conflict/$jobId/$itemId"
    }

    /** S12 ownership reconciliation; recheck/skip only, no claim action. */
    data object Reconcile : AppDestination("reconcile/{$JOB_ID_ARG}/{$ITEM_ID_ARG}", "核对归属") {
        fun route(jobId: String, itemId: String) = "reconcile/$jobId/$itemId"
    }

    /** S14 server form; serverId == null means create. */
    data object ServerEdit : AppDestination("serverEdit?serverId={$SERVER_ID_ARG}", "编辑服务器") {
        fun route(serverId: String?) = if (serverId == null) "serverEdit" else "serverEdit?serverId=$serverId"
    }

    /** S14 target form; targetId == null means create (serverId optional preselect). */
    data object TargetEdit : AppDestination("targetEdit?targetId={$TARGET_ID_ARG}&serverId={$SERVER_ID_ARG}", "编辑目标") {
        fun route(targetId: String?, serverId: String? = null): String =
            buildString {
                append("targetEdit")
                var q = false
                if (targetId != null) { append("?targetId=$targetId"); q = true }
                if (serverId != null) { append(if (q) "&" else "?"); append("serverId=$serverId") }
            }
    }

    companion object {
        const val PHOTO_ID_ARG = "photoId"
        const val SESSION_ID_ARG = "sessionId"
        const val JOB_ID_ARG = "jobId"
        const val ITEM_ID_ARG = "itemId"
        const val SERVER_ID_ARG = "serverId"
        const val TARGET_ID_ARG = "targetId"
        /** 单主界面（2026-11-02 用户指令：拆除 3-root 底栏）：整理页是唯一 root；设置/上传任务为子路由。 */
        fun rootDestination(): AppDestination = Library

        /**
         * 导入会话完成/取消后的返回目标：固定为整理页。ImportSession 的 onDone
         * 用 popBackStack(该路由, inclusive=false) 返回——只弹出、不保存/恢复导入子栈（popBackStack
         * 不带 saveState，这是与 tab 切换 popUpTo{saveState=true} 的关键区别）。集中成函数是让
         * ImportSessionDoneTest 能在 JVM 里锁住"完成即回整理页"这一行为意图。
         */
        fun importSessionDoneReturnRoute(): String = Library.route
    }
}

/**
 * [NavigateOp] 的唯一执行点——把纯模型翻译成 NavController 调用。行为参数全部来自模型
 * 字段（AppNavHost 不再自造 popUpTo/inclusive/saveState 值），因此测试断言模型即等于断言
 * 实际导航契约。
 */
fun performNavigateOp(navController: NavHostController, op: NavigateOp) {
    when (op) {
        is NavigateOp.Navigate -> navController.navigate(op.route) {
            op.popUpTo?.let { popUpTo(it) { inclusive = op.inclusive; saveState = op.saveState } }
            restoreState = op.restoreState
        }
        is NavigateOp.PopBackTo -> navController.popBackStack(op.route, inclusive = op.inclusive)
    }
}

/** Starts on the Library screen once startup recovery is ready. */
@Composable
internal fun AppNavHost(
    navController: NavHostController,
    pageChrome: PageChrome,
    model: LibraryViewModel,
    ui: LibraryUiState,
    photos: List<Photo>,
    /** 照片流是否已完成首次加载（由 [ShutterDownApp] 从 null 哨兵 StateFlow 派生）。 */
    photosLoaded: Boolean,
    serversOrNull: List<Server>?,
    targetsOrNull: List<Target>?,
    settingsLaunchError: String?,
    onDismissSettingsLaunchError: () -> Unit,
    importFlow: ImportFlowViewModel,
    sourceDelete: SourceDeleteViewModel,
    upload: UploadViewModel,
    uploadUi: UploadUiState,
    settings: SettingsViewModel,
    /** 全局反馈通道（§8.3 统一）：瞬时反馈一律经此走全局 SnackbarHost，不再使用 Toast。 */
    feedback: FeedbackController,
    lockEnabled: Boolean,
    onToggleLock: (Boolean) -> Unit,
    /** 实时读会话锁：破坏性确认执行前复核（默认 fail closed）。 */
    isUnlocked: () -> Boolean = { false },
    /** 锁后恢复位置（R08）：纯内存 holder，默认空实例（不恢复）。 */
    positions: UiPositionHolder = remember { UiPositionHolder() },
    /** 全屏查看器分享入口用：同一 ShareFlowTracker（begin/end ExternalKind.SHARE），默认 null = 不发起。 */
    shareFlow: ShareFlowTracker? = null,
    pageBackdrops: PageBackdrops<LayerBackdrop>,
) {
    // 转场：前进 = 新页 fadeIn(Long)+右移 1/10 宽滑入、旧页 fadeOut(Short)；返回反向；
    // 照片浏览路由单独 fadeIn+scaleIn(0.92→1)。时长由默认 ~700ms 降到 Long=350ms（见 photo 路由的 auto-pop 轮询）。
    // 安全边界（不变量 6）：锁不是 NavHost 路由——LockGate 包在 NavHost 外层（ShutterDownApp），锁内容的
    // 切换永不带转场；这里的转场只作用于已解锁的内容页之间。StartupGate 的恢复占位同理不加退出/交叉动画。
    // NavHost retains the destination lambdas. Keep live data behind state reads in those lambdas.
    val pageChromeState = rememberUpdatedState(pageChrome)
    val uiState = rememberUpdatedState(ui)
    val photosState = rememberUpdatedState(photos)
    val photosLoadedState = rememberUpdatedState(photosLoaded)
    val serversState = rememberUpdatedState(serversOrNull)
    val targetsState = rememberUpdatedState(targetsOrNull)
    val uploadUiState = rememberUpdatedState(uploadUi)
    val settingsLaunchErrorState = rememberUpdatedState(settingsLaunchError)
    val lockEnabledState = rememberUpdatedState(lockEnabled)
    NavHost(
        modifier = Modifier.fillMaxSize(),
        navController = navController,
        startDestination = AppDestination.Library.route,
        enterTransition = { navEnter() },
        exitTransition = { navExit() },
        popEnterTransition = { navPopEnter() },
        popExitTransition = { navPopExit() },
    ) {
        libraryNavRoutes(
            navController = navController,
            model = model,
            importFlow = importFlow,
            sourceDelete = sourceDelete,
            upload = upload,
            feedback = feedback,
            positions = positions,
            shareFlow = shareFlow,
            isUnlocked = isUnlocked,
            pageBackdrops = pageBackdrops,
            pageChromeState = pageChromeState,
            uiState = uiState,
            photosState = photosState,
            photosLoadedState = photosLoadedState,
            serversState = serversState,
            targetsState = targetsState,
        )
        uploadNavRoutes(
            navController = navController,
            model = model,
            upload = upload,
            isUnlocked = isUnlocked,
            pageBackdrops = pageBackdrops,
            pageChromeState = pageChromeState,
            uiState = uiState,
            photosState = photosState,
            targetsState = targetsState,
            uploadUiState = uploadUiState,
        )
        settingsNavRoutes(
            navController = navController,
            settings = settings,
            feedback = feedback,
            onDismissSettingsLaunchError = onDismissSettingsLaunchError,
            onToggleLock = onToggleLock,
            pageBackdrops = pageBackdrops,
            pageChromeState = pageChromeState,
            serversState = serversState,
            targetsState = targetsState,
            settingsLaunchErrorState = settingsLaunchErrorState,
            lockEnabledState = lockEnabledState,
        )
    }
}

/** 照片浏览路由：用 fadeIn+scaleIn 而非水平滑动。 */
private fun String?.isPhotoRoute(): Boolean = this == AppDestination.PhotoViewer.route

/** 照片浏览路由进入：淡入 + 0.92→1 放大，Long=350ms。 */
internal fun photoEnter(): EnterTransition =
    fadeIn(Motion.chrome(toImmersive = true)) + scaleIn(Motion.chrome(toImmersive = true), initialScale = 0.92f)

/** 照片浏览路由离开（返回 pop 与前进 exit 共用，与 [photoEnter] 对称）：淡出 + 1→0.92 缩小，同为 Long=350ms +
 *  EmphasizedAccelerate。2026-11-05 修复：原 popExit 用 Medium=250ms，与进入的 350ms 不对称，且下层图库
 *  同时在做 350ms 淡入，两段动画时长/曲线错位。 */
internal fun photoLeave(): ExitTransition =
    fadeOut(Motion.chrome(toImmersive = false)) + scaleOut(Motion.chrome(toImmersive = false), targetScale = 0.92f)

private fun AnimatedContentTransitionScope<NavBackStackEntry>.navEnter(): EnterTransition =
    if (targetState.destination.route.isPhotoRoute()) {
        photoEnter()
    } else {
        fadeIn(Motion.enter(Motion.Long)) + slideInHorizontally(Motion.enter(Motion.Long)) { it / 10 }
    }

private fun AnimatedContentTransitionScope<NavBackStackEntry>.navExit(): ExitTransition =
    when {
        // 进入照片浏览：下层页面原地不动，由上层照片淡入/放大盖住（与返回时的 popEnter=None 对称，
        // 避免"下层先淡出露底、上层再淡入"的双重透明度叠加）。
        targetState.destination.route.isPhotoRoute() -> ExitTransition.None
        // 照片浏览路由自身被前进离开（目前无此路径）：与返回同一离场动画。
        initialState.destination.route.isPhotoRoute() -> photoLeave()
        else -> fadeOut(Motion.exit(Motion.Short))
    }

private fun AnimatedContentTransitionScope<NavBackStackEntry>.navPopEnter(): EnterTransition =
    // 从照片浏览返回：下层图库不做任何入场（不淡入、不滑动），保持完整可见，由上层照片的 photoLeave 缩小淡出
    // 到它之上——只有一段连贯动画（原先图库自己淡入 350ms + 照片 250ms 退场，叠成"先出现再缩小"）。
    if (initialState.destination.route.isPhotoRoute()) {
        EnterTransition.None
    } else {
        fadeIn(Motion.enter(Motion.Long)) + slideInHorizontally(Motion.enter(Motion.Long)) { -it / 10 }
    }

private fun AnimatedContentTransitionScope<NavBackStackEntry>.navPopExit(): ExitTransition =
    if (initialState.destination.route.isPhotoRoute()) {
        photoLeave()
    } else {
        fadeOut(Motion.exit(Motion.Medium)) + slideOutHorizontally(Motion.exit(Motion.Medium)) { it / 10 }
    }

/**
 * G5: before recovery resolves (or after failure), only the recovery notice and explicit retry are composed.
 *
 * 安全边界（不变量 6）：本门与 LockGate 同属"锁/启动门"内容——占位与真实内容之间的切换永不加
 * 退出/交叉/淡入淡出动画，门一旦应当关闭，下一帧就只能合成占位。
 */
@Composable
internal fun StartupGate(ui: LibraryUiState, model: LibraryViewModel, content: @Composable () -> Unit) {
    if (ui.startup is StartupState.Initial || ui.startup is StartupState.Failed) {
        Column(Modifier.fillMaxSize().padding(Dimens.xl24), verticalArrangement = Arrangement.spacedBy(Dimens.l16)) {
            // A failed recovery must not keep claiming it is still recovering.
            if (ui.startup is StartupState.Failed) {
                Text("恢复失败，请重试", style = MaterialTheme.typography.titleMedium)
            } else {
                LoadingState("正在恢复上次未完成的操作…")
            }
            if (!ui.busy) Button(onClick = model::initialize) { Text("重试") }
        }
    } else content()
}
