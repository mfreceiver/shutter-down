// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 反馈通道统一（2026-11-04，§8.3）：全应用瞬时反馈只走 ShutterDownApp Scaffold 的全局 SnackbarHost。
 * 严重错误用 [FeedbackDuration.LONG]，普通提示 [FeedbackDuration.SHORT]；新消息替换旧消息（先
 * dismiss 当前再显示），同一文案在去重窗口内不重复弹。
 */
enum class FeedbackDuration { SHORT, LONG }

/** [FeedbackQueue.submit] 的判定结果，纯逻辑、可 JVM 单测。 */
internal sealed interface FeedbackDecision {
    data object SHOW : FeedbackDecision
    data object IGNORED_DUPLICATE : FeedbackDecision

    /** 应用处于锁定态：全局 SnackbarHost 在 LockGate 之外，锁屏上不得泄露任何反馈文案——直接丢弃、解锁后不补发。 */
    data object DROPPED_LOCKED : FeedbackDecision
}

/**
 * 消息→snackbar 的串行/替换/去重判定（纯逻辑，时钟可注入，供 FeedbackQueueTest 单测）：
 * - 同一文案在 [dedupWindowMs] 窗口内再次提交 → [FeedbackDecision.IGNORED_DUPLICATE]（消费但不重弹）；
 * - 不同文案或窗口已过 → [FeedbackDecision.SHOW]（新消息替换旧消息由 [FeedbackController] 负责）。
 */
internal class FeedbackQueue(
    private val dedupWindowMs: Long = 2_000L,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private var lastText: String? = null
    private var lastShownAt: Long? = null

    /** 锁定态（lockUi != UNLOCKED）；由 [FeedbackController.setLocked] 在主线程更新。 */
    @Volatile var locked: Boolean = false

    fun submit(text: String): FeedbackDecision {
        if (locked) return FeedbackDecision.DROPPED_LOCKED // 不记入去重状态
        val now = clock()
        val shownAt = lastShownAt
        if (text == lastText && shownAt != null && now - shownAt < dedupWindowMs) {
            return FeedbackDecision.IGNORED_DUPLICATE
        }
        lastText = text
        lastShownAt = now
        return FeedbackDecision.SHOW
    }
}

/**
 * 全局反馈入口：内部在同一个（主线程）scope 上逐条 launch——新的 show 会先 dismiss 当前
 * snackbar（上一个挂起中的 showSnackbar 随即返回 Dismissed），再显示自己，实现"替换不堆叠"；
 * scope 协程按提交顺序执行，保证串行。actionLabel/onAction 支持可撤销操作（当前未用，预留）。
 */
class FeedbackController internal constructor(
    private val scope: CoroutineScope,
    private val host: SnackbarHostState,
    private val queue: FeedbackQueue = FeedbackQueue(),
) {
    /**
     * 锁定态切换（ShutterDownApp 随 lockUi 同步调用）：锁定时立即 dismiss 当前 snackbar，此后新消息
     * （含已排队但尚未显示的）一律丢弃，解锁后不补发——避免锁屏上泄露“已加入 <目标名> 待上传”等弱信息。
     */
    fun setLocked(locked: Boolean) {
        queue.locked = locked
        if (locked) host.currentSnackbarData?.dismiss()
    }

    fun show(
        text: String,
        duration: FeedbackDuration = FeedbackDuration.SHORT,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
    ) {
        if (queue.submit(text) != FeedbackDecision.SHOW) return
        scope.launch {
            if (queue.locked) return@launch
            host.currentSnackbarData?.dismiss()
            val result = host.showSnackbar(
                message = text,
                actionLabel = actionLabel,
                duration = if (duration == FeedbackDuration.LONG) SnackbarDuration.Long else SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed) onAction?.invoke()
        }
    }
}
