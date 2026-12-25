// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.ItemState
import cn.vectory.shutterdown.core.LibraryGroupMode
import cn.vectory.shutterdown.core.LibraryView
import cn.vectory.shutterdown.core.PendingSendTarget
import cn.vectory.shutterdown.core.Photo
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.Target
import cn.vectory.shutterdown.core.UploadItem
import cn.vectory.shutterdown.core.UploadJobSummary
import cn.vectory.shutterdown.core.displayLabel
import cn.vectory.shutterdown.core.filterByView
import cn.vectory.shutterdown.core.libraryGroups
import cn.vectory.shutterdown.core.UploadQueuePort
import cn.vectory.shutterdown.core.sortLibraryPhotos

/**
 * 主界面（2026-11-03 底部双 tab 定稿）纯 UI 状态映射：顶栏动作映射、上传任务聚合、选取态顶栏、
 * 待上传分组。全部纯函数（参照既有 libraryFabAction/libraryBackAction 模式），JVM 可测。
 */

/** 主界面顶栏右侧动作（v0.1.4：右下角 FAB 已移除，动作全部在顶栏；取消选择在标题栏左端，不在此列表）。 */
internal enum class LibraryTopBarAction { SETTINGS, SORT, UPLOAD, SHARE, DELETE, UNSEND }

/**
 * 顶栏动作映射（v0.1.4，按显示顺序从左到右）：
 * - 主页：仅设置（设置入口只在主页）；
 * - 图库（非选取）：仅分组排序；选取：分享、删除（2026-11-08：「送入待上传」不再放在顶栏右上角，
 *   改为右下角悬浮圆形按钮，见 [sendFabState]；顶栏列表中不再有发送动作）；
 * - 待上传（非选取）：仅上传（唯一上传入口）；选取：分享、删除、撤回（无发送）。
 */
internal fun libraryTopBarActions(view: LibraryView, selecting: Boolean): List<LibraryTopBarAction> = when {
    selecting && view == LibraryView.LIBRARY ->
        listOf(LibraryTopBarAction.SHARE, LibraryTopBarAction.DELETE)
    selecting && view == LibraryView.PENDING_UPLOAD ->
        listOf(LibraryTopBarAction.SHARE, LibraryTopBarAction.DELETE, LibraryTopBarAction.UNSEND)
    selecting -> emptyList() // 主页无选取态
    view == LibraryView.HOME -> listOf(LibraryTopBarAction.SETTINGS)
    view == LibraryView.LIBRARY -> listOf(LibraryTopBarAction.SORT)
    else -> listOf(LibraryTopBarAction.UPLOAD)
}

/** 「送入待上传」右下角悬浮圆形按钮的三态（2026-11-08）。 */
internal enum class SendFabState { HIDDEN, DISABLED, ENABLED }

/**
 * 三态判定：仅图库 tab 有「送入待上传」（待上传 tab 选取态是撤回、主页无选取态）；
 * 未进入选取模式（[selectedCount] == null）→ 隐藏；已进入但未选中任何对象（0）→ 显示但置灰不可点；
 * 选中 ≥ 1 → 可点。
 */
internal fun sendFabState(view: LibraryView, selectedCount: Int?): SendFabState = when {
    view != LibraryView.LIBRARY || selectedCount == null -> SendFabState.HIDDEN
    selectedCount <= 0 -> SendFabState.DISABLED
    else -> SendFabState.ENABLED
}

/** FAB 外观态：当前可见则取当前态；已 HIDDEN（退出动画期间）沿用 [lastVisible]，避免淡出前一帧先变灰。 */
internal fun sendFabDisplayState(current: SendFabState, lastVisible: SendFabState): SendFabState =
    if (current != SendFabState.HIDDEN) current else lastVisible

/** FAB 点击是否生效：只认**当前**态为 ENABLED（退出动画期间外观仍可用，但点击无效，否则会打开未选照片的发送面板）。 */
internal fun sendFabClickAllowed(current: SendFabState): Boolean = current == SendFabState.ENABLED

/** 悬浮底栏几何（dp）：tab 条宽 = 3×60（GlassTab minWidth）+ 2×2（间距）+ 2×6（水平内边距）；FAB 直径 56、距右 16。 */
internal object FloatingBarGeometry {
    const val TAB_BAR_WIDTH_DP = 196f
    const val FAB_SIZE_DP = 56f
    const val FAB_END_DP = 16f
    /** tab 条与 FAB 之间至少保留的间距。 */
    const val MIN_GAP_DP = 8f

    /** 居中的 tab 条右缘不撞 FAB 所需的最小可用宽度：(W + bar)/2 ≤ W − end − fab − gap ⇒ W ≥ bar + 2(end + fab + gap)。 */
    const val MIN_CENTERED_WIDTH_DP = TAB_BAR_WIDTH_DP + 2f * (FAB_END_DP + FAB_SIZE_DP + MIN_GAP_DP)
}

internal enum class TabBarPlacement { CENTER, START }

/** 宽屏（≥ [FloatingBarGeometry.MIN_CENTERED_WIDTH_DP]=356dp）tab 条居中；窄屏改左对齐（start = FAB 的 end 边距）避免与 FAB 重叠。 */
internal fun tabBarPlacement(availableWidthDp: Float): TabBarPlacement =
    if (availableWidthDp >= FloatingBarGeometry.MIN_CENTERED_WIDTH_DP) TabBarPlacement.CENTER else TabBarPlacement.START

// v0.1.6：顶栏「上传」只导航到上传任务页，不再触发上传；原 uploadButtonStartsJobs /
// hasStartableUploadJobs 随之删除。可开跑资格由 [pendingUploadJobIds] 表达，供 UploadViewModel.runAllPending 使用。

/** 按目标顺序（任务创建时间新→旧）返回可由「上传」推进的任务 jobId：含可推进项（QUEUED/STAGED/
 *  TRANSFERRING，与 runJob 同源的 counts.startable）**或失败项**（failedAutoRetryable=全部 FAILED，
 *  2026-11-04 "失败后直接重新上传"——失败项由 runJobIds 先经 queue.retry 重新入队再推进）；
 *  其余（冲突等待/待核对/成功时间未知）不在此列。 */
internal fun pendingUploadJobIds(jobs: List<UploadJobSummary>): List<String> = jobs
    .filter { it.counts.startable > 0 || it.counts.failedAutoRetryable > 0 }
    .sortedByDescending { it.createdAt }
    .map { it.jobId }

/** 触发上传前可自动重试的项（2026-11-04 "失败后直接重新上传"）：**全部 FAILED 项**
 *  （含 FAILED+RENAME_ISSUED 未决远端提交——走引擎 recoverAfterRenameIssued 安全恢复：fileId+内容
 *  证明归属，证明不了转 RECONCILIATION_REQUIRED 人工核对，不按哈希冒认、不覆盖远端；FAILED+COMMITTED
 *  一并放开，该形态不可达且撞名只会转冲突）。queue.retry 对仍为 FAILED 的行保留 phase，
 *  advanceItem→recoverAfterRenameIssued 完成恢复；冲突等待/待核对等其他状态语义不变。 */
internal fun retryableItemIds(items: List<UploadItem>): List<String> =
    items.filter { it.state == ItemState.FAILED }.map { it.id }

/** 一次批量重试的结算：[retryIds] 是发起重试的项，[stillFailed] 是执行后仍处于可重试失败态的项
 *  （queue.retry 对不可重试项静默跳过，唯一诚实的观测就是重读状态）——返回 (已重试张数, 仍失败张数)。
 *  单项仍失败不阻断其余项：调用方只把它计入反馈文案。 */
internal fun retryOutcome(retryIds: List<String>, stillFailed: Set<String>): Pair<Int, Int> {
    val ok = retryIds.count { it !in stillFailed }
    return ok to retryIds.size - ok
}

/** 触发上传（先自动重试已定论失败项）后的操作反馈文案（反馈必须如实）。
 *  - 返回非 null：有可汇报的事实（有任务推进 ran>0、有项成功重试 retried>0、或重试后仍有失败项
 *    stillFailed>0），拼成一句 message 文案；ran=0 时不出现「已开始上传：0 个任务」这类怪话。
 *  - 返回 null：ran=retried=stillFailed=0，无话可说——调用方维持原 fail 路径，以 [rejected]
 *    （runJob 的最后一个 Rejected/失败文案，可为 null）兜底报错，如「该目标没有待上传的照片」。
 *  关键约束：只要本轮发起过重试（retried+stillFailed>0），绝不落到「没有待上传的照片」——
 *  即使全部重试后仍失败，也要如实说「N 张重试后仍失败（原因见任务详情）」。 */
internal fun retryRunFeedback(ran: Int, retried: Int, stillFailed: Int, rejected: String?): String? {
    if (ran == 0 && retried == 0 && stillFailed == 0) return null // 无重试且无推进：走原 fail（rejected 文案）
    return buildList {
        if (ran > 0) add("已开始上传：$ran 个任务")
        if (retried > 0) add("已重试 $retried 张失败项")
        if (stillFailed > 0) add("$stillFailed 张重试后仍失败（原因见任务详情）")
    }.joinToString("，")
}

/** 切 tab（2026-11-03）：换 tab 必须退出选取态——旧 selection/universe 属于旧 tab 的照片
 *  集合，残留会让新 tab 点选无效、滑动选择作用于不可见集合；同 tab 重复 setView 不动 selection。 */
internal fun onSwitchView(state: LibraryBrowserState, newView: LibraryView): LibraryBrowserState =
    if (state.view == newView) state else state.copy(view = newView, selection = null)

/** 根目的地返回键的"等待第二次按下"判定（2026-11-03）：lastBackAt 为 null 表示
 *  本次是首次按下（哨兵），不做时间差运算——原 Long.MIN_VALUE 哨兵会让
 *  `now - Long.MIN_VALUE` 溢出为负，首次按返回即退出。 */
internal fun awaitingSecondBackPress(lastBackAt: Long?, now: Long): Boolean =
    lastBackAt != null && now - lastBackAt in 0..BACK_PRESS_WINDOW_MS

/** 返回键"再按一次退出"的窗口时长。 */
internal const val BACK_PRESS_WINDOW_MS = 2000L

/** 选取态顶栏标题；null = 非选取态，沿用语义标题。 */
internal fun selectionTopBarTitle(selection: SelectionState?, view: LibraryView): String? =
    selection?.let { "已选 ${it.selected.size} 张" } ?: when (view) {
        LibraryView.HOME -> "ShutterDown"
        LibraryView.LIBRARY -> "图库"
        LibraryView.PENDING_UPLOAD -> "待上传"
    }

/** 待上传 tab 的一个目标分组。[key] 是稳定目标身份（LazyGrid 组头 key 必须用它）。 */
internal data class PendingUploadGroup(val key: String, val label: String, val photos: List<Photo>) {
    /** 目标标题栏右侧的张数文案「共 12 张」（2026-11-05，S5 用中性文案）。
     *
     *  口径：组内照片来自 `VaultDatabase.kt` 的 `pendingSendPhotoIds`（upload_item.state ∈ QUEUED / STAGED /
     *  TRANSFERRING / CONFLICT_WAITING / RECONCILIATION_REQUIRED / FAILED 的去重 photoId），即该目标下**所有未结项**
     *  的照片——含待处理（冲突/待核对）与失败项。这与上传任务页组头的「待上传 N 张」**不同**：后者的
     *  pendingCount 只数 running（QUEUED/STAGED/TRANSFERRING）+ failedAutoRetryable（FAILED），不含
     *  CONFLICT_WAITING/RECONCILIATION_REQUIRED。两处口径不同，所以这里用中性的「共 N 张」，不再沿用
     *  「待上传 N 张」避免与任务页数字对不上。按组内张数算，不另设计数源。 */
    val countText: String get() = "共 ${photos.size} 张"
}

/**
 * 待上传 tab 分组（2026-11-03）：按**稳定目标身份 key**（serverId|share|
 * directory|configVersion|host|port，见 [PendingSendTarget]）分组——同 NAS 不同 share/directory、
 * 或同 serverId 改连接配置后的新旧任务都是不同目标，displayName 相同不能合组；
 * label 仅作组标题展示。组内照片按拍摄日期倒序（缺时间最后，纯逻辑复用 [sortLibraryPhotos]）；
 * 组间顺序 = 排序后目标的首次出现顺序；无任务身份的照片归「未知目标」。
 */
internal fun pendingUploadGroups(photos: List<Photo>, targets: Map<String, PendingSendTarget>): List<PendingUploadGroup> {
    val groups = LinkedHashMap<String, MutableList<Photo>>()
    val labels = HashMap<String, String>()
    for (photo in sortLibraryPhotos(photos)) {
        val target = targets[photo.id]
        val key = target?.key ?: "未知目标"
        groups.getOrPut(key) { mutableListOf() }.add(photo)
        labels.putIfAbsent(key, target?.label ?: "未知目标")
    }
    // 2026-11-03：组必须携带身份 key——同名目标（同 NAS 两目录 / 同昵称两 NAS）会产出
    // 同 label 多组，LazyGrid 组头 key 若用 label 必然重复崩溃；key 才是唯一身份。
    return groups.map { (key, groupPhotos) -> PendingUploadGroup(key, labels.getValue(key), groupPhotos) }
}

/**
 * 待上传 tab 双层分组的外层：一个目标服务器一组，组内 [targets] 是目标（Target）分组。
 * [serverKey] 是稳定服务器身份（目标身份 key 的第一段 serverId）；组间顺序 = 目标分组首现顺序。
 */
internal data class PendingUploadServerGroup(
    val serverKey: String,
    val serverLabel: String,
    val targets: List<PendingUploadGroup>,
)

/**
 * 待上传 tab 双层分组（2026-11-04）：先按目标服务器、组内再按目标（Target）分组。
 * - 外层键 = 目标身份 key 首段 serverId（同 server 改连接配置产生的 v2 新旧目标同属一个服务器组）。
 * - 服务器昵称：优先当前服务器列表；快照服务器（配置已改/已删）回退任务冻结 label；再回退「未知服务器」。
 * - 内层栏目名 = `目标昵称@服务器昵称`（需求原文格式）。目标昵称按（serverId|share|directory）
 *   匹配当前目标定义；目标已删/改路径则回退「未知目标」，不臆断归属。
 * - 无任务身份的照片：外层「未知目标」、内层「未知目标」，不拼 @。
 */
internal fun pendingUploadServerGroups(
    photos: List<Photo>,
    pending: Map<String, PendingSendTarget>,
    servers: List<Server>,
    targetDefs: List<Target>,
): List<PendingUploadServerGroup> {
    val byServer = LinkedHashMap<String, MutableList<PendingUploadGroup>>()
    val serverLabels = HashMap<String, String>()
    for (group in pendingUploadGroups(photos, pending)) {
        if (group.key == "未知目标") {
            byServer.getOrPut("未知目标") { mutableListOf() }.add(group.copy(label = "未知目标"))
            serverLabels.putIfAbsent("未知目标", "未知目标")
            continue
        }
        val parts = group.key.split('|')
        val serverKey = parts[0]
        val share = parts.getOrNull(1)
        val directory = parts.getOrNull(2)
        val serverLabel = servers.firstOrNull { it.id == serverKey }?.displayLabel
            ?: pending[group.photos.first().id]?.label
            ?: "未知服务器"
        val targetLabel = if (share == null || directory == null) null
        else targetDefs.firstOrNull { it.serverId == serverKey && it.shareName == share && it.relativePath == directory }?.label
        // 目标昵称与服务器昵称都解析不出（快照无法解析/服务器已删且无冻结
        // 主机名，占位为「未知目标」或「未知服务器」）时不再拼出“未知目标@未知服务器”式两段
        // 占位，直接单行「未知目标」，不臆断归属。
        val label = when {
            targetLabel != null -> "$targetLabel@$serverLabel"
            serverLabel == "未知服务器" || serverLabel == "未知目标" -> "未知目标"
            else -> "未知目标@$serverLabel"
        }
        byServer.getOrPut(serverKey) { mutableListOf() }.add(group.copy(label = label))
        serverLabels.putIfAbsent(serverKey, serverLabel)
    }
    // 同一目标的 v1/v2（serverId/share/directory 相同、仅 configVersion 推进）
    // 会得到两个相同 “X@Y” 栏目——同服务器组内栏目名重复时以身份 key 里的 configVersion 段
    // （形如 v3）追加区分，选展示层改名而非合并组（合并会让两代任务的照片混在一起，反而不诚实）。
    return byServer.map { (serverKey, targets) ->
        val duplicates = targets.groupBy { it.label }.filterValues { it.size > 1 }.keys
        val disambiguated = targets.map { group ->
            if (group.label in duplicates) {
                val version = group.key.split('|').getOrNull(3)
                group.copy(label = if (version != null) "${group.label}（$version）" else "${group.label}（${group.key}）")
            } else group
        }
        PendingUploadServerGroup(serverKey, serverLabels.getValue(serverKey), disambiguated)
    }
}

/**
 * 图库/待上传文件列表格子的统一占位宽高比（2026-12-14）：固定 9:16 竖版比例
 * （16:9 竖直版）。所有照片格等高，消除同行混排横/竖图时因 LazyVerticalGrid 按行顶对齐
 * 导致的图片偏上、无法竖直居中问题；加载骨架同步使用该常量避免切换跳动。图片本身仍保持
 * ContentScale.Fit + Alignment.Center，不裁剪、不拉伸。
 */
internal const val PHOTO_CELL_ASPECT_RATIO: Float = 9f / 16f

/**
 * 沉浸式全屏浏览的数据集（2026-11-04）：当前图库列表按当前 tab 的分组/排序顺序展开成
 * 有序照片列表——与网格所见完全一致（图库 tab 沿用分组 header→照片顺序；待上传 tab 沿用
 * 双层分组展开顺序）。
 */
internal fun viewerPhotoList(
    photos: List<Photo>,
    view: LibraryView,
    groupMode: LibraryGroupMode,
    pendingSendIds: Set<String>,
    pending: Map<String, PendingSendTarget>,
    servers: List<Server>,
    targetDefs: List<Target>,
    zone: java.time.ZoneId,
): List<Photo> {
    val filtered = filterByView(photos, view, pendingSendIds)
    return when (view) {
        LibraryView.HOME -> emptyList()
        LibraryView.LIBRARY -> libraryGroups(filtered, groupMode, zone).flatMap { it.photos }
        LibraryView.PENDING_UPLOAD -> pendingUploadServerGroups(filtered, pending, servers, targetDefs)
            .flatMap { server -> server.targets.flatMap { it.photos } }
    }
}

/**
 * 滑动连续选择的命中范围（2026-11-04）：[order] 为网格阅读顺序的照片 id 平铺列表，返回 [anchorId]
 * 与 [currentId] 之间（含两端，不分先后）的 id；任一端不在 [order] 内时返回空集（拖到组头/空白处
 * 不改变范围，由调用方保持上一次命中）。
 */
internal fun <T> dragSelectRange(order: List<T>, anchorId: T, currentId: T): List<T> {
    val a = order.indexOf(anchorId)
    val c = order.indexOf(currentId)
    if (a < 0 || c < 0) return emptyList()
    return order.subList(minOf(a, c), maxOf(a, c) + 1)
}

/**
 * 把拖选范围应用到拖选开始时的基准选择：[add]=true 并入范围（首个触摸格原本未选中），
 * false 则从基准中移除范围（首个触摸格原本已选中）。每次移动都从同一 [base] 重算，
 * 所以手指回退时已越过的格子自然恢复，不会抖动重复切换。
 */
internal fun <T> applyDragRange(base: Set<T>, range: Collection<T>, add: Boolean): Set<T> =
    if (add) base + range else base - range.toSet()

/** 自动滚动速度（px/帧，向下为正）：手指在顶/底边缘 [zone] 内按贴近程度线性加速到 [maxStep]，否则 0。 */
internal fun dragAutoScrollStep(y: Float, viewportHeight: Float, zone: Float, maxStep: Float): Float = when {
    zone <= 0f || viewportHeight <= 0f -> 0f
    y < zone -> -maxStep * ((zone - y) / zone).coerceIn(0f, 1f)
    y > viewportHeight - zone -> maxStep * ((y - (viewportHeight - zone)) / zone).coerceIn(0f, 1f)
    else -> 0f
}

/**
 * 图库 / 待上传两个网格「顶栏 → 首个栏目标题」的间距（v0.1.5）。
 * 根因：两处各自叠加了 contentPadding 顶部 12dp 与首个栏目标题自带的 top padding（图库 header 8dp →
 * 20dp；待上传服务器组头 12dp → 24dp，且其下首个目标组头又叠 spacedBy 8 + padding 8），数值既大又不一致。
 * 现在由同一常量 [LIBRARY_GRID_TOP_GAP_DP] 控制网格顶部留白，首个栏目标题的 top padding 为 0
 * （[sectionHeaderTopPaddingDp]），非首个栏目才保留原栏目间距。
 */
internal const val LIBRARY_GRID_TOP_GAP_DP = 8

/** 栏目标题的 top padding（dp）：网格内第一个栏目标题不再叠加（顶部留白已由 contentPadding 给出）。 */
internal fun sectionHeaderTopPaddingDp(isFirst: Boolean, normalDp: Int): Int = if (isFirst) 0 else normalDp
