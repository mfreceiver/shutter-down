// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 分享缓存目录与防重入的纯逻辑（v0.1.5；无 Android 依赖，可用临时目录单测）。
 *
 * 目录策略：cacheDir/share/ 下每次分享一个独立子目录 `<毫秒时间戳>-<随机串>/`；
 * 准备新一次分享时只清理“非本次”且超过 [SHARE_STALE_MILLIS] 的旧子目录，绝不碰本次目录，
 * 也不碰其它仍新鲜的目录（它们的 URI 可能还在分享面板/目标应用手里）。应用启动时由
 * MainActivity 整体清空 share/（进程重启后旧授权本就失效）。
 */
internal const val SHARE_STALE_MILLIS: Long = 10L * 60 * 1000

/** 在 [root] 下建立本次分享的独立子目录；创建失败返回 null。 */
internal fun createShareSessionDir(root: File, nowMillis: Long, randomSuffix: String): File? {
    val dir = File(root, "$nowMillis-$randomSuffix")
    return if (dir.isDirectory || dir.mkdirs()) dir else null
}

/**
 * 清理 [root] 下除 [keep] 之外、最后修改时间距 [nowMillis] 超过 [maxAgeMillis] 的子项（目录递归删除）。
 * 返回实际删除的条目数；单项失败静默跳过——仅是缓存副本。
 */
internal fun pruneStaleShareEntries(root: File, keep: File?, nowMillis: Long, maxAgeMillis: Long = SHARE_STALE_MILLIS): Int {
    val keepPath = keep?.let { runCatching { it.canonicalPath }.getOrNull() }
    var deleted = 0
    root.listFiles()?.forEach { entry ->
        if (keepPath != null && runCatching { entry.canonicalPath }.getOrNull() == keepPath) return@forEach
        if (nowMillis - entry.lastModified() > maxAgeMillis && runCatching { entry.deleteRecursively() }.getOrDefault(false)) deleted++
    }
    return deleted
}

/** 清空 [root] 的全部内容（启动时用）；失败静默。 */
internal fun clearShareRoot(root: File) {
    root.listFiles()?.forEach { val _ = runCatching { it.deleteRecursively() } }
}

/**
 * 分享准备/发起期间的防重入：[runExclusive] 在已有一次进行中时直接返回 null（忽略重复点击），
 * 无论 block 正常结束、失败还是被取消，finally 都会复位——不会死锁。
 */
internal class ShareReentryGuard {
    private val busy = AtomicBoolean(false)

    val isBusy: Boolean get() = busy.get()

    suspend fun <T> runExclusive(block: suspend () -> T): T? {
        if (!busy.compareAndSet(false, true)) return null
        try {
            return block()
        } finally {
            busy.set(false)
        }
    }
}
