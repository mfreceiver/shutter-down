// SPDX-License-Identifier: GPL-3.0-only
// 2026-11-05：调试日志仅保存在内存环形缓冲（OpDebugLog，500 条），退出应用即清除，不再有文件 sink。
// 本文件只保留一个函数：清掉升级前版本（v0.1.10）可能遗留在 app 私有目录的 debug/op-debug.log。
package cn.vectory.shutterdown.ui

import java.io.File

/** 遗留调试日志文件清理（`filesDir/debug/op-debug.log`，旧版本文件 sink 的产物）；生产代码只有 MainActivity 启动时调用。 */
object OpDebugLogFileStore {

    private const val LEGACY_FILE = "debug/op-debug.log"

    /** 删除遗留日志文件及其（已空的）`debug` 目录；文件不存在或删除失败一律静默，永不抛出。应在 IO 线程调用。 */
    fun clearLegacy(dir: File) {
        try {
            val file = File(dir, LEGACY_FILE)
            file.delete()
            file.parentFile?.delete() // 仅当目录已空才会成功；非空/不存在时返回 false，不影响其他文件
        } catch (_: Throwable) {
            // 清理尽力而为：失败不影响启动。
        }
    }
}
