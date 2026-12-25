// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

/**
 * 屏幕方向策略（2026-11-05 需求）：主界面（整理页，含 主页/图库/待上传 三个 tab）在**未进入选取状态**时
 * 允许随系统自由横竖屏；进入选取/多选状态后锁定竖屏（维持现状）。其余子路由（设置、上传任务、
 * 全屏查看器、导入等）维持竖屏，不受本需求影响。
 *
 * 实现：manifest 不再静态锁定 `screenOrientation`，改由 [ShutterDownApp] 按本纯函数的结果动态设置
 * Activity.requestedOrientation。状态全部在 Activity 级 ViewModel（LibraryViewModel/SessionViewModel 等）
 * 与 rememberSaveable/UiPositionHolder 中，configuration change 不丢状态（锁与分享豁免逻辑不感知方向）。
 */
internal fun allowsFreeRotation(currentRoute: String?, selectionActive: Boolean): Boolean =
    currentRoute == AppDestination.Library.route && !selectionActive
