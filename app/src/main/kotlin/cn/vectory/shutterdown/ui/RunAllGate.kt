// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import java.util.concurrent.atomic.AtomicBoolean

/**
 * 聚合级防重入门闩（2026-11-03）：CAS 进入、[leave] 释放。
 * 使用模式必须是把工作包在 `try { … } finally { leave() }` 里——**异常/取消后门闩必须能再次触发**，
 * 否则一次异常就永久熄灭待上传 FAB。抽出为独立纯 JVM 类型是因为 [UploadViewModel] 依赖
 * Android 运行时无法在 :app JVM 单测实例化；[RunAllGateTest] 以 host 回归钉住该语义。
 */
internal class RunAllGate {
    private val inFlight = AtomicBoolean(false)

    /** CAS 进入：false = 已有聚合在执行。 */
    fun tryEnter(): Boolean = inFlight.compareAndSet(false, true)

    /** 释放（幂等）。必须放在使用方的 finally。 */
    fun leave() { inFlight.set(false) }
}

/**
 * 聚合运行的进入协议（2026-11-05）：把 runAllPending 的全部拒绝路径收进一个
 * 纯函数，保证**每条不启动运行的路径都释放 gate**——tryEnter 失败（已有聚合）直接拒绝；
 * 无可做工作 leave 后拒绝；start 被拒（单场已在进行/FGS 启动失败返回 false）leave 后由调用方
 * 的 reject 反馈。只有 start 返回 true（运行已交给宿主）时 gate 保持占用，由运行块的
 * finally leave() 释放。
 */
internal fun beginAggregateRun(
    gate: RunAllGate,
    hasWork: () -> Boolean,
    start: () -> Boolean,
    reject: (String) -> Unit,
) {
    if (!gate.tryEnter()) {
        reject("上传已在进行，请勿重复触发")
        return
    }
    if (!hasWork()) {
        gate.leave()
        reject("没有可开始的上传任务")
        return
    }
    if (!start()) {
        gate.leave()
    }
}
