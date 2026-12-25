// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

/**
 * M5（2026-11-03）：导航契约的纯模型。
 *
 * AppNavHost 里的实际 navigate/popUpTo/popBackStack 调用此前没有测试保护——
 * 现有测试删掉 popUpTo/inclusive=true 仍然全绿，因为它们只断言路由常量。Robolectric 不可用、
 * 不新增依赖的前提下，把"导入完成"的导航操作提取为可测的 sealed 模型：
 * AppNavHost 只负责把 [NavigateOp] 翻译成 NavController 调用，全部行为参数（popUpTo、
 * inclusive、saveState、restoreState）显式落在模型字段里，由 JVM 测试锁住完整契约
 * （见 SingleHomeNavTest）。
 */
sealed interface NavigateOp {

    /** navigate(route) 可选 popUpTo：对应 NavController.navigate 的完整参数面。 */
    data class Navigate(
        val route: String,
        val popUpTo: String? = null,
        val inclusive: Boolean = false,
        val saveState: Boolean = false,
        val restoreState: Boolean = false,
    ) : NavigateOp

    /** popBackStack(route, inclusive)：只弹出、不保存/恢复被弹子栈。 */
    data class PopBackTo(
        val route: String,
        val inclusive: Boolean = false,
    ) : NavigateOp
}

/** 完成导航操作的工厂：集中真实意图，供 AppNavHost 消费、测试断言。 */
object AppNavigateOps {
    /**
     * 导入会话完成/取消：popBackStack(整理页, inclusive=false)——只弹出导入子栈，不保存/恢复
     * （这是与 tab 切换 popUpTo{saveState=true} 的关键区别）。
     */
    fun importSessionDone(): NavigateOp.PopBackTo = NavigateOp.PopBackTo(
        route = AppDestination.importSessionDoneReturnRoute(),
        inclusive = false,
    )

    /**
     * 导入完成后确认“删除原片”（2026-11-04）：进入删源页，同时 popUpTo(整理页, inclusive=false)
     * 清掉导入选择页与导入会话页——删源页的“返回”因此直接落到整理页（图库 tab 由调用方另行选中），
     * 而不是回到已完成的导入会话。不 saveState / restoreState。
     */
    fun importSessionToSourceDelete(photoIds: List<String>): NavigateOp.Navigate = NavigateOp.Navigate(
        route = AppDestination.SourceDelete.route(photoIds.joinToString(",")),
        popUpTo = AppDestination.importSessionDoneReturnRoute(),
        inclusive = false,
        saveState = false,
        restoreState = false,
    )
}
