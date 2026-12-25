// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.shutterdown.core.UserMessage
import cn.vectory.shutterdown.core.UserMessageSeverity

/**
 * S5 SourceDelete screen（2026-11-04）：用户确认后直接 Preparing →
 * AwaitingSystem（系统删除授权对话框，外部授权流程）→ 屏幕发出系统请求即 Done——
 * “触发系统相册的授权后，本应用的任务就完成了”：不再跟踪系统删除结果，没有应用内
 * 二次确认、没有结果总结、也没有 Unknown/恢复/跟进出口；系统回调不再被消费（lease 已
 * 在 onLaunched 收尾，launcher 回调为空实现）。
 */
@Composable
fun SourceDeleteScreen(
    vm: SourceDeleteViewModel,
    photoId: String?,
    /** 本页的 NavBackStackEntry：savedStateHandle 承载"已发起过系统请求"标记。 */
    navEntry: androidx.navigation.NavBackStackEntry,
    onBack: () -> Unit,
    /** 全局反馈通道（§8.3 统一）：发起失败等提示走全局 SnackbarHost，不再使用 Toast。 */
    feedback: FeedbackController,
) {
    // 把"本 back-stack entry 已为该 photoId 发起过系统删除请求"记入
    // NavBackStackEntry.savedStateHandle——锁屏解锁（LockGate 重组）/进程死恢复后，savedStateHandle
    // 都存活；已发起则只展示终态，不再 begin、不再重弹系统授权框。（选 savedStateHandle 而非
    // onLaunched 后自动 onBack：onBack 后路由虽消失，但 launch→onBack 窗口内进程死仍会重组本页
    // 并重新 begin/弹框；savedStateHandle 在 launch 之前写入，全程无重弹窗口。）
    val launchedKey = "sourceDeleteLaunched:$photoId"
    if (navEntry.savedStateHandle.get<Boolean>(launchedKey) == true) {
        // 终态占位：此时系统回调可能仍未到达，但本页 launcher 已随
        // composition unregister——unregister 后到达的系统回调会被丢弃。当前语义（方案 a，
        // 不跟踪系统结果、lease 已在 onLaunched 收尾）下无害，特此注明。
        // 2026-11-04：系统删除无论成功 / 拒绝 / 取消 / 异常返回，这里都只剩一个“返回”按钮，
        // 不再有任何结果文案、二次确认或重试。
        // v0.1.6（J）：恢复路径也不停留——直接自动回图库（唯一出口，见 [SingleExit] 与 AppNavHost 的 entry 校验）。
        val recoveredExit = remember { SingleExit() }
        LaunchedEffect(Unit) { if (recoveredExit.tryExit()) onBack() }
        ReturnOnly(onBack)
        return
    }
    // 系统返回键 / 顶栏返回与“返回”按钮一致：回图库（见 AppNavHost）。
    BackHandler(onBack = onBack)
    // 本次进入的代次由屏幕持有（owner）：begin 返回、onDispose 交回 leave——旧 composition
    // 延后到达的 onDispose 携带旧 entry，不会作废/取消新屏幕的管线。
    // Entry 用 rememberSaveable——activity 重建（配置变更）后不重开管线，
    // 也不触发 leave；重建后的首帧 entry 仍有效则跳过 begin（VM 侧 begin 不再跨组合去重复用，
    // 双击导航两次进入各领各的 entry，旧 composition 的 onDispose 只作废旧 entry，不殃及新屏幕）。
    val entry = rememberSaveable { mutableLongStateOf(-1L) }
    LaunchedEffect(photoId) {
        if (entry.longValue == -1L || vm.isEntryStale(entry.longValue)) entry.longValue = vm.begin(photoId)
    }
    // 离开 composition（手动返回）时作废本次进入的代次并取消在途 begin 工作（方案 a 语义）：
    // launch 前离页 → 本进程独占的 prepare lease 以 NOT_ELIGIBLE（视为从未发起）回滚释放；
    // 已 onLaunched 后离页 → lease 已在彼处以 UNAVAILABLE（结果未知）收尾，此处只关 session
    // external flow，不再触碰任何 lease。
    // 配置变更（旋转等）导致的重建不 leave——同一流程由重建后的 composition 接续持有。
    val context = LocalContext.current
    DisposableEffect(Unit) {
        onDispose {
            if (entry.longValue != -1L &&
                (context as? android.app.Activity)?.isChangingConfigurations != true) {
                vm.leave(entry.longValue)
            }
        }
    }
    val state by vm.state.collectAsStateWithLifecycle()
    val pendingIntent by vm.pendingIntent.collectAsStateWithLifecycle()

    // The screen (not the ViewModel) owns the actual system launch; the VM only builds it.
    // 系统结果不再跟踪（2026-11-04 方案 a）：回调为空——lease 在 onLaunched 已按「结果未知」
    // 语义收尾，这里只是启动器的必要契约。
    // v0.1.6（J）：系统删除框返回（无论同意/拒绝/取消/异常）= 本页任务结束，只把“已返回”记入 systemReturned，
    // 由下面的自动退出统一回图库；结果本身仍不被跟踪、不被解读。
    var systemReturned by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { systemReturned = true }
    LaunchedEffect(pendingIntent) {
        pendingIntent?.let { intent: android.app.PendingIntent ->
            // Launch 之前先落 savedStateHandle 标记——系统授权框期间进程死/锁屏，恢复后
            // 也不再重弹系统框，只展示"已发起删除请求"终态。
            navEntry.savedStateHandle[launchedKey] = true
            launcher.launch(IntentSenderRequest.Builder(intent.intentSender).build())
            vm.onLaunched(entry.longValue)
        }
    }

    // v0.1.6（J）：系统删除框返回后（或发起失败）自动回图库，不停留在只有“返回”的页面；失败原因用一条全局 snackbar 带出（§8.3）。
    // 退出口唯一：SingleExit 保证本页只调用一次 onBack，AppNavHost 的 onBack 再按 entry 校验栈顶，避免双 pop。
    val exitOnce = remember { SingleExit() }
    val autoExit = sourceDeleteAutoExit(state, alreadyLaunched = false, systemReturned = systemReturned)
    LaunchedEffect(autoExit) {
        if (autoExit is SourceDeleteAutoExit.Leave && exitOnce.tryExit()) {
            autoExit.notice?.let { feedback.show(it, FeedbackDuration.LONG) }
            onBack()
        }
    }

    // 终态：系统删除请求已发起（授权对话框交给系统），本应用任务完成——不显示任何结果文案；系统框返回后自动回图库
    // （上面的 autoExit）；此处仅在系统框仍在前台时作为占位。
    if (state is SourceDeleteUiState.Done) {
        ReturnOnly(onBack)
        return
    }

    val loadingText = when (state) {
        is SourceDeleteUiState.Loading -> "正在读取删除前状态…"
        is SourceDeleteUiState.Preparing -> "正在准备删除请求…"
        is SourceDeleteUiState.AwaitingSystem -> "正在发起系统删除请求…"
        else -> null
    }
    if (loadingText != null) {
        Column(
            Modifier.fillMaxSize().padding(Dimens.PageHorizontal),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val appear = remember { MutableTransitionState(false).apply { targetState = true } }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                androidx.compose.animation.AnimatedVisibility(visibleState = appear, enter = Motion.AppearEnter) {
                    LoadingState(loadingText, modifier = Modifier.fillMaxWidth())
                }
            }
            TextButton(onClick = onBack) { Text("返回") }
        }
        return
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Dimens.PageHorizontal),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        when (val s = state) {
            is SourceDeleteUiState.Failed -> {
                Text("未能发起删除请求", style = AppTypography.sectionTitle)
                MessageCard(s.message)
            }
            else -> Unit
        }
        TextButton(onClick = onBack) { Text("返回") }
    }
}

/** 终态页：居中的唯一“返回”按钮，无任何文案。 */
@Composable
private fun ReturnOnly(onBack: () -> Unit) {
    // 占位页也要接管系统返回键，保证所有返回路径都落到图库。
    BackHandler(onBack = onBack)
    Column(
        Modifier.fillMaxSize().padding(Dimens.PageHorizontal),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Button(onClick = onBack) { Text("返回") }
    }
}

/** ErrorPresenter output: title/body/preserved, diagnostic code collapsed into the body tail. */
@Composable
private fun MessageCard(message: UserMessage) {
    val container = if (message.severity == UserMessageSeverity.ERROR)
        MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer
    val content = if (message.severity == UserMessageSeverity.ERROR)
        MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer
    Surface(shape = MaterialTheme.shapes.medium, color = container) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(message.title, style = MaterialTheme.typography.titleSmall, color = content)
            Text(message.body, style = MaterialTheme.typography.bodyMedium, color = content)
            message.preserved?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = content) }
            message.diagnosticCode?.let { Text("诊断信息：$it", style = MaterialTheme.typography.labelSmall, color = content) }
        }
    }
}

/** 删源页自动退出决策（v0.1.6，J；纯函数可单测）。 */
internal sealed interface SourceDeleteAutoExit {
    data object None : SourceDeleteAutoExit

    /** 回图库；[notice] 非空 = 退出时用一条全局 snackbar 带出的失败原因（成功/取消/拒绝都不带文案）。 */
    data class Leave(val notice: String?) : SourceDeleteAutoExit
}

/**
 * - [alreadyLaunched]（恢复路径：本 entry 此前已发起过系统请求）→ 直接离开；
 * - [systemReturned]（系统删除框已返回，任何结果）→ 离开；
 * - 发起失败（Failed）→ 离开并带出原因（标题 + 正文），因为用户没有别处可看到这条信息；
 * - 其余（Loading/Preparing/AwaitingSystem/Done 但系统框仍在前台）→ 不动。
 */
internal fun sourceDeleteAutoExit(
    state: SourceDeleteUiState,
    alreadyLaunched: Boolean,
    systemReturned: Boolean,
): SourceDeleteAutoExit = when {
    alreadyLaunched || systemReturned -> SourceDeleteAutoExit.Leave(null)
    state is SourceDeleteUiState.Failed ->
        SourceDeleteAutoExit.Leave(listOf(state.message.title, state.message.body).filter { it.isNotBlank() }.joinToString("："))
    else -> SourceDeleteAutoExit.None
}

/** 唯一出口闸：[tryExit] 只有第一次返回 true（重组/重复触发不会再次退出）。 */
internal class SingleExit {
    private var exited = false
    fun tryExit(): Boolean { if (exited) return false; exited = true; return true }
}
