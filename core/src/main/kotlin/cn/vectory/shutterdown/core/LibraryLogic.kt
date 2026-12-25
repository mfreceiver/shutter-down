// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

/**
 * Pure M1 Library logic: the two bottom-tab views, capture-time ordering/grouping, and the frozen
 * selection snapshot. No Android or Room dependencies so it stays JVM-testable in :core.
 */

/**
 * 主界面底部三 tab（2026-11-03 双 tab 定稿；2026-11-04 新增主页）：
 * - [HOME] 主页：应用入口页（图标/应用名/版本 + 导入照片），不是照片分类——[viewOf] 永不返回它，
 *   [filterByView] 对它恒为空；
 * - [LIBRARY] 图库：在库、活跃、尚未进入任何发送组；
 * - [PENDING_UPLOAD] 待上传：在库、活跃、被未终态上传任务引用（已指向目标、任务未终态）。
 * 已删除 / 非活跃照片不属于任何照片视图。
 */
enum class LibraryView { HOME, LIBRARY, PENDING_UPLOAD }

/** 照片的用户可见整理状态；null = 不在主界面两 tab 中（已删除 / 内部中间态）。 */
fun viewOf(photo: Photo, pendingSendIds: Set<String>): LibraryView? = when {
    photo.deletedAt != null || photo.libraryState != LibraryState.ACTIVE -> null
    photo.id in pendingSendIds -> LibraryView.PENDING_UPLOAD
    else -> LibraryView.LIBRARY
}

fun filterByView(photos: List<Photo>, view: LibraryView, pendingSendIds: Set<String>): List<Photo> =
    photos.filter { viewOf(it, pendingSendIds) == view }

/**
 * Selection snapshot: entering selection (or "select all") FREEZES the current
 * matching id list. Later data changes never add or remove members; actions run only against the ids
 * that still exist when the action executes.
 */
data class SelectionSnapshot(val ids: List<String>) {
    /** Members still present in the current photo list; vanished members are skipped, never inherited. */
    fun existingIn(photos: List<Photo>): List<String> {
        val present = photos.asSequence().map { it.id }.toHashSet()
        return ids.filter(present::contains)
    }
}

fun List<Photo>.toSelectionSnapshot(): SelectionSnapshot = SelectionSnapshot(map { it.id })

/**
 * 图库 tab 排序（2026-11-03 定稿）：拍摄日期倒序（拍摄时间由相机写出，无时区假设——直接比较
 * wallClock）；缺拍摄时间的排最底部；并列时按导入时间新→旧、再按 id 稳定排序。
 * 拍摄时间含 subSecond 时一并比较（同一秒内亚秒仍倒序）。
 */
fun sortLibraryPhotos(photos: List<Photo>): List<Photo> = photos.sortedWith(
    compareByDescending<Photo> { it.captureTime?.wallClock }
        .thenByDescending { it.captureTime?.subSecond }
        .thenByDescending { it.importedAt }
        .thenBy { it.id },
)

/** 图库分组风格（2026-11-03 定稿）：默认按导入时间；可选按拍摄日期或不分组。持久化由 UI 层负责。 */
enum class LibraryGroupMode { IMPORT_TIME, CAPTURE_TIME, NONE }

/** 一个分组：key 稳定可作 LazyGrid key；title 为组标题（NONE 模式下 showHeader=false，标题不展示）。 */
data class LibraryPhotoGroup(
    val key: String,
    val title: String,
    val showHeader: Boolean,
    val photos: List<Photo>,
)

/**
 * 图库 tab 分组（纯函数）：先按 [sortLibraryPhotos] 排序，再按 [mode] 分组，组新的在上。
 * - IMPORT_TIME：按导入日期（本地时区 [zone]）分组，标题 `yyyy-MM-dd 导入`；
 * - CAPTURE_TIME：按拍摄日期分组，标题 `yyyy-MM-dd`；缺拍摄时间的归独立「缺时间」组、排最底部；
 * - NONE：单一分组，不显示组头。
 */
fun libraryGroups(photos: List<Photo>, mode: LibraryGroupMode, zone: java.time.ZoneId): List<LibraryPhotoGroup> {
    val sorted = sortLibraryPhotos(photos)
    return when (mode) {
        LibraryGroupMode.NONE -> listOf(LibraryPhotoGroup("all", "", showHeader = false, photos = sorted))
        LibraryGroupMode.IMPORT_TIME -> sorted
            .groupBy { "import:${java.time.LocalDate.ofInstant(it.importedAt, zone)}" }
            .map { (key, group) ->
                LibraryPhotoGroup(key, "${key.removePrefix("import:")} 导入", showHeader = true, photos = group)
            }
            // 组按导入时间新的在上：组内顺序仍由拍摄时间决定，组间顺序独立于拍摄时间。
            .sortedByDescending { group -> group.photos.maxOf { it.importedAt } }
        LibraryGroupMode.CAPTURE_TIME -> {
            val dated = sorted.filter { it.captureTime != null }
                .groupBy { "capture:${it.captureTime!!.wallClock.toLocalDate()}" }
                .map { (key, group) ->
                    LibraryPhotoGroup(key, key.removePrefix("capture:"), showHeader = true, photos = group)
                }
            val missing = sorted.filter { it.captureTime == null }
            if (missing.isEmpty()) dated
            else dated + LibraryPhotoGroup("capture:none", "缺时间", showHeader = true, photos = missing)
        }
    }
}
