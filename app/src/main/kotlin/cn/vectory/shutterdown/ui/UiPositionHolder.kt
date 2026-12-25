// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

/** 网格滚动位置：LazyGridState 的 firstVisibleItemIndex / firstVisibleItemScrollOffset。 */
data class GridScroll(val index: Int = 0, val offset: Int = 0) {
    /** 防御：持久化/恢复值永不为负。 */
    fun sanitized(): GridScroll = GridScroll(index.coerceAtLeast(0), offset.coerceAtLeast(0))
}

/**
 * 锁后恢复位置（v0.1.6，R08：锁定时仍不组合任何受保护内容，只在解锁后回到锁前位置）。
 *
 * 纯内存、无 Android 依赖：仅由 [SessionViewModel] 持有（Activity 作用域，随进程消亡；**不写磁盘**、
 * 不进任何持久化——进程被杀后丢失属预期）。LockGate 锁定时内容树照旧整棵不组合；这里只记录“位置信息”
 * （两个网格的滚动位置、查看器路由 id 与当前页照片 id），不含照片内容、对话框、选取态、导入会话。
 *
 * 当前 tab 与回退栈不在此：tab 在 Activity 作用域的 LibraryViewModel（锁定不销毁），导航栈在 LockGate 之外的
 * NavController，两者锁定后本就保留；锁定丢失的只有 `remember` 级的网格滚动与查看器当前页，故只记这些。
 */
class UiPositionHolder {
    var libraryScroll: GridScroll = GridScroll()
        private set
    var pendingScroll: GridScroll = GridScroll()
        private set
    private var viewerRouteId: String? = null
    private var viewerCurrentId: String? = null

    fun saveLibraryScroll(index: Int, offset: Int) { libraryScroll = GridScroll(index, offset).sanitized() }
    fun savePendingScroll(index: Int, offset: Int) { pendingScroll = GridScroll(index, offset).sanitized() }

    /**
     * 路由变化时由 App 外壳（LockGate 之外，锁定期间也存活）调用：[viewerRoutePhotoId] = 当前 `photo/{id}` 路由的 id，
     * 不在查看器 = null。离开查看器即清除；进入新的查看器路由（id 不同）重置当前页为路由 id。
     */
    fun onRoute(viewerRoutePhotoId: String?) {
        if (viewerRoutePhotoId == null) { viewerRouteId = null; viewerCurrentId = null; return }
        if (viewerRouteId != viewerRoutePhotoId) { viewerRouteId = viewerRoutePhotoId; viewerCurrentId = viewerRoutePhotoId }
    }

    /** 查看器报告“正在看的照片 id”（仅当仍处在对应路由内才记录）。 */
    fun saveViewerPage(photoId: String) { if (viewerRouteId != null) viewerCurrentId = photoId }

    /**
     * 查看器起始照片：同一路由内（锁前后）且锁前所看的照片仍在 [availableIds] 中 → 回到那一张；
     * 该 id 已不存在（被删/被移走）→ 回退路由 id（路由 id 也不在时查看器自身夹取）。
     */
    fun viewerStartId(routePhotoId: String, availableIds: Collection<String>): String {
        val saved = viewerCurrentId
        return if (viewerRouteId == routePhotoId && saved != null && saved in availableIds) saved else routePhotoId
    }
}
