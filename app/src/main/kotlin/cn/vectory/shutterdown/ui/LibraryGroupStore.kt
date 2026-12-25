// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.core.content.edit
import android.content.Context
import cn.vectory.shutterdown.core.LibraryGroupMode

/** 图库分组风格持久化（2026-11-03 主界面定稿）：SharedPreferences，模式同 [LockConfigStore]。 */
internal class LibraryGroupStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("library_ui", Context.MODE_PRIVATE)

    fun load(): LibraryGroupMode = try {
        when (prefs.getString(KEY, null)) {
            "CAPTURE_TIME" -> LibraryGroupMode.CAPTURE_TIME
            "NONE" -> LibraryGroupMode.NONE
            else -> LibraryGroupMode.IMPORT_TIME
        }
    } catch (_: Exception) {
        LibraryGroupMode.IMPORT_TIME // 读失败回默认值，不覆盖已存值
    }

    fun store(mode: LibraryGroupMode) {
        try { prefs.edit { putString(KEY, mode.name) } } catch (_: Exception) { /* 持久化失败不阻断切换 */ }
    }

    private companion object { const val KEY = "library_group_mode" }
}
