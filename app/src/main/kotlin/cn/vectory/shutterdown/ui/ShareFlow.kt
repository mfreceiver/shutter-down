// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

/**
 * 分享面板往返的外部流程生命周期（v0.1.6：分享回来不重新锁）。纯逻辑，无 Android 依赖，可 JVM 单测。
 *
 * 流程：[launching] 先 begin（SessionViewModel.beginExternal(SHARE)，内核把该 token 登记为“豁免重锁”流程），
 * 再执行 startActivity(chooser)；启动抛任何异常（ActivityNotFoundException 等）→ 立即 end 并原样重抛，
 * 不遗留“外部流程中”状态；启动成功 → token 保留，直到 [onResumed]（MainActivity.onResume，回前台）end。
 * 不引入新的宽限窗口或定时器：豁免仅在 begin..end 之间，end 后回到 0 宽限即时锁；
 * 屏幕熄灭/设备上锁走 [drop] + 内核 onDeviceLocked，豁免立即作废。
 * 锁定本身从不依赖它：后台任务与锁分离、锁屏不自动回答冲突都不变（豁免只影响 UNLOCKED→LOCKED 的翻转，
 * epoch 照常 +1，回前台前签发的手势全部失效）。
 */
class ShareFlowTracker(private val begin: () -> String, private val end: (String) -> Unit) {
    private var token: String? = null

    /** 当前是否有分享往返在进行（测试/诊断用）。 */
    val isActive: Boolean get() = token != null

    /** 在 [start]（必须就是发起 startActivity 的那一步）之前 begin；[start] 抛异常则立刻 end 后重抛。 */
    fun <T> launching(start: () -> T): T {
        onResumed() // 上一次若尚未结束（极端重入），先收尾，保持单 token
        val t = begin()
        token = t
        try {
            return start()
        } catch (e: Throwable) {
            if (token == t) { token = null; end(t) }
            throw e
        }
    }

    /** 回前台：结束分享往返（幂等）。MainActivity.onResume 在 maybePromptAuth 之前调用。 */
    fun onResumed() {
        val t = token ?: return
        token = null
        end(t)
    }

    /** 设备上锁等强制作废：等同结束。 */
    fun drop() = onResumed()
}
