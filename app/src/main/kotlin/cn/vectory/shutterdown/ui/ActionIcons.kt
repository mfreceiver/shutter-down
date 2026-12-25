// SPDX-License-Identifier: GPL-3.0-only
//
// 本文件的图标路径数据复制自 Apache-2.0 许可的第三方源码（原样保留其版权与许可声明）：
//   Copyright 2020 The Android Open Source Project
//   SPDX-License-Identifier: Apache-2.0
//   来源：androidx compose material-icons-extended-android 1.7.8,
//   commonMain/androidx/compose/material/icons/filled/{Save,NetworkCheck,FolderOpen,DeleteSweep,SelectAll,Download}.kt（Deselect 为 SelectAll 去掉中心方块的派生）
//   2026-11-04 增补 ContentCopy.kt（日志页单条复制按钮），同源同许可。
//   https://dl.google.com/dl/android/maven2/androidx/compose/material/material-icons-extended-android/1.7.8/material-icons-extended-android-1.7.8-sources.jar
//   Apache-2.0 许可文本：https://www.apache.org/licenses/LICENSE-2.0
// 复制范围仅限矢量路径常量，外层 Kotlin 封装为本项目自有实现（GPL-3.0-only）。
package cn.vectory.shutterdown.ui

import androidx.compose.material.icons.Icons
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.unit.dp

/**
 * 设置页 / 上传任务页的图标按钮所需图标（2026-11-04）。项目已移除
 * material-icons-extended（约 10.9MB 未裁剪 DEX），icons-core 不含下列图标，故与 AppIcons.kt
 * 同一模式：按官方 Filled.* 路径数据以公共 API 本地构建，无新依赖。
 */
private fun filledIcon(name: String, build: PathBuilder.() -> Unit): ImageVector =
    ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24.0f,
        viewportHeight = 24.0f,
    ).apply {
        addPath(pathData = PathBuilder().apply(build).nodes, fill = SolidColor(Color.Black))
    }.build()

/** 保存（磁盘）。 */
val Icons.Filled.Save: ImageVector
    get() = _save ?: filledIcon("Filled.Save") {
        moveTo(17.0f, 3.0f)
        lineTo(5.0f, 3.0f)
        curveToRelative(-1.11f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f)
        verticalLineToRelative(14.0f)
        curveToRelative(0.0f, 1.1f, 0.89f, 2.0f, 2.0f, 2.0f)
        horizontalLineToRelative(14.0f)
        curveToRelative(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f)
        lineTo(21.0f, 7.0f)
        lineToRelative(-4.0f, -4.0f)
        close()
        moveTo(12.0f, 19.0f)
        curveToRelative(-1.66f, 0.0f, -3.0f, -1.34f, -3.0f, -3.0f)
        reflectiveCurveToRelative(1.34f, -3.0f, 3.0f, -3.0f)
        reflectiveCurveToRelative(3.0f, 1.34f, 3.0f, 3.0f)
        reflectiveCurveToRelative(-1.34f, 3.0f, -3.0f, 3.0f)
        close()
        moveTo(15.0f, 9.0f)
        lineTo(5.0f, 9.0f)
        lineTo(5.0f, 5.0f)
        horizontalLineToRelative(10.0f)
        verticalLineToRelative(4.0f)
        close()
    }.also { _save = it }

private var _save: ImageVector? = null

/** 连接测试（信号 + 对勾测速）。 */
val Icons.Filled.NetworkCheck: ImageVector
    get() = _networkCheck ?: filledIcon("Filled.NetworkCheck") {
        moveTo(15.9f, 5.0f)
        curveToRelative(-0.17f, 0.0f, -0.32f, 0.09f, -0.41f, 0.23f)
        lineToRelative(-0.07f, 0.15f)
        lineToRelative(-5.18f, 11.65f)
        curveToRelative(-0.16f, 0.29f, -0.26f, 0.61f, -0.26f, 0.96f)
        curveToRelative(0.0f, 1.11f, 0.9f, 2.01f, 2.01f, 2.01f)
        curveToRelative(0.96f, 0.0f, 1.77f, -0.68f, 1.96f, -1.59f)
        lineToRelative(0.01f, -0.03f)
        lineTo(16.4f, 5.5f)
        curveToRelative(0.0f, -0.28f, -0.22f, -0.5f, -0.5f, -0.5f)
        close()
        moveTo(1.0f, 9.0f)
        lineToRelative(2.0f, 2.0f)
        curveToRelative(2.88f, -2.88f, 6.79f, -4.08f, 10.53f, -3.62f)
        lineToRelative(1.19f, -2.68f)
        curveTo(9.89f, 3.84f, 4.74f, 5.27f, 1.0f, 9.0f)
        close()
        moveTo(21.0f, 11.0f)
        lineToRelative(2.0f, -2.0f)
        curveToRelative(-1.64f, -1.64f, -3.55f, -2.82f, -5.59f, -3.57f)
        lineToRelative(-0.53f, 2.82f)
        curveToRelative(1.5f, 0.62f, 2.9f, 1.53f, 4.12f, 2.75f)
        close()
        moveTo(17.0f, 15.0f)
        lineToRelative(2.0f, -2.0f)
        curveToRelative(-0.8f, -0.8f, -1.7f, -1.42f, -2.66f, -1.89f)
        lineToRelative(-0.55f, 2.92f)
        curveToRelative(0.42f, 0.27f, 0.83f, 0.59f, 1.21f, 0.97f)
        close()
        moveTo(5.0f, 13.0f)
        lineToRelative(2.0f, 2.0f)
        curveToRelative(1.13f, -1.13f, 2.56f, -1.79f, 4.03f, -2.0f)
        lineToRelative(1.28f, -2.88f)
        curveToRelative(-2.63f, -0.08f, -5.3f, 0.87f, -7.31f, 2.88f)
        close()
    }.also { _networkCheck = it }

private var _networkCheck: ImageVector? = null

/** 浏览目录（打开的文件夹）。 */
val Icons.Filled.FolderOpen: ImageVector
    get() = _folderOpen ?: filledIcon("Filled.FolderOpen") {
        moveTo(20.0f, 6.0f)
        horizontalLineToRelative(-8.0f)
        lineToRelative(-2.0f, -2.0f)
        lineTo(4.0f, 4.0f)
        curveToRelative(-1.1f, 0.0f, -1.99f, 0.9f, -1.99f, 2.0f)
        lineTo(2.0f, 18.0f)
        curveToRelative(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f)
        horizontalLineToRelative(16.0f)
        curveToRelative(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f)
        lineTo(22.0f, 8.0f)
        curveToRelative(0.0f, -1.1f, -0.9f, -2.0f, -2.0f, -2.0f)
        close()
        moveTo(20.0f, 18.0f)
        lineTo(4.0f, 18.0f)
        lineTo(4.0f, 8.0f)
        horizontalLineToRelative(16.0f)
        verticalLineToRelative(10.0f)
        close()
    }.also { _folderOpen = it }

private var _folderOpen: ImageVector? = null

/** 批量清除（垃圾桶 + 扫除线）。 */
val Icons.Filled.DeleteSweep: ImageVector
    get() = _deleteSweep ?: filledIcon("Filled.DeleteSweep") {
        moveTo(15.0f, 16.0f)
        horizontalLineToRelative(4.0f)
        verticalLineToRelative(2.0f)
        horizontalLineToRelative(-4.0f)
        close()
        moveTo(15.0f, 8.0f)
        horizontalLineToRelative(7.0f)
        verticalLineToRelative(2.0f)
        horizontalLineToRelative(-7.0f)
        close()
        moveTo(15.0f, 12.0f)
        horizontalLineToRelative(6.0f)
        verticalLineToRelative(2.0f)
        horizontalLineToRelative(-6.0f)
        close()
        moveTo(3.0f, 18.0f)
        curveToRelative(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f)
        horizontalLineToRelative(6.0f)
        curveToRelative(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f)
        lineTo(13.0f, 8.0f)
        lineTo(3.0f, 8.0f)
        verticalLineToRelative(10.0f)
        close()
        moveTo(14.0f, 5.0f)
        horizontalLineToRelative(-3.0f)
        lineToRelative(-1.0f, -1.0f)
        lineTo(6.0f, 4.0f)
        lineTo(5.0f, 5.0f)
        lineTo(2.0f, 5.0f)
        verticalLineToRelative(2.0f)
        horizontalLineToRelative(12.0f)
        close()
    }.also { _deleteSweep = it }

private var _deleteSweep: ImageVector? = null

/** 导入（向下箭头落入托盘；主页「导入」按钮的前置图标）。 */
val Icons.Filled.Download: ImageVector
    get() = _download ?: filledIcon("Filled.Download") {
        moveTo(5.0f, 20.0f)
        horizontalLineToRelative(14.0f)
        verticalLineToRelative(-2.0f)
        horizontalLineTo(5.0f)
        verticalLineToRelative(2.0f)
        close()
        moveTo(19.0f, 9.0f)
        horizontalLineToRelative(-4.0f)
        verticalLineTo(3.0f)
        horizontalLineTo(9.0f)
        verticalLineToRelative(6.0f)
        horizontalLineTo(5.0f)
        lineToRelative(7.0f, 7.0f)
        lineToRelative(7.0f, -7.0f)
        close()
    }.also { _download = it }

private var _download: ImageVector? = null

/** 复制（两张重叠页面；日志页单条复制）。 */
val Icons.Filled.ContentCopy: ImageVector
    get() = _contentCopy ?: filledIcon("Filled.ContentCopy") {
        moveTo(16.0f, 1.0f)
        horizontalLineTo(4.0f)
        curveToRelative(-1.1f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f)
        verticalLineToRelative(14.0f)
        horizontalLineToRelative(2.0f)
        lineTo(4.0f, 3.0f)
        horizontalLineToRelative(12.0f)
        lineTo(16.0f, 1.0f)
        close()
        moveTo(19.0f, 5.0f)
        lineTo(8.0f, 5.0f)
        curveToRelative(-1.1f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f)
        verticalLineToRelative(14.0f)
        curveToRelative(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f)
        horizontalLineToRelative(11.0f)
        curveToRelative(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f)
        lineTo(21.0f, 7.0f)
        curveToRelative(0.0f, -1.1f, -0.9f, -2.0f, -2.0f, -2.0f)
        close()
        moveTo(19.0f, 21.0f)
        lineTo(8.0f, 21.0f)
        lineTo(8.0f, 7.0f)
        horizontalLineToRelative(11.0f)
        verticalLineToRelative(14.0f)
        close()
    }.also { _contentCopy = it }

private var _contentCopy: ImageVector? = null

/** 虚线选框的 16 段边框（SelectAll 与 Deselect 共用，原 Material select_all 路径去掉中心方框）。 */
private fun PathBuilder.dashedSelectionFrame() {
    moveTo(3.0f, 5.0f)
    horizontalLineToRelative(2.0f)
    verticalLineTo(3.0f)
    curveToRelative(-1.1f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f)
    close()
    moveTo(3.0f, 13.0f)
    horizontalLineToRelative(2.0f)
    verticalLineToRelative(-2.0f)
    lineTo(3.0f, 11.0f)
    verticalLineToRelative(2.0f)
    close()
    moveTo(7.0f, 21.0f)
    horizontalLineToRelative(2.0f)
    verticalLineToRelative(-2.0f)
    lineTo(7.0f, 19.0f)
    verticalLineToRelative(2.0f)
    close()
    moveTo(3.0f, 9.0f)
    horizontalLineToRelative(2.0f)
    lineTo(5.0f, 7.0f)
    lineTo(3.0f, 7.0f)
    verticalLineToRelative(2.0f)
    close()
    moveTo(13.0f, 3.0f)
    horizontalLineToRelative(-2.0f)
    verticalLineToRelative(2.0f)
    horizontalLineToRelative(2.0f)
    lineTo(13.0f, 3.0f)
    close()
    moveTo(19.0f, 3.0f)
    verticalLineToRelative(2.0f)
    horizontalLineToRelative(2.0f)
    curveToRelative(0.0f, -1.1f, -0.9f, -2.0f, -2.0f, -2.0f)
    close()
    moveTo(5.0f, 21.0f)
    verticalLineToRelative(-2.0f)
    lineTo(3.0f, 19.0f)
    curveToRelative(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f)
    close()
    moveTo(3.0f, 17.0f)
    horizontalLineToRelative(2.0f)
    verticalLineToRelative(-2.0f)
    lineTo(3.0f, 15.0f)
    verticalLineToRelative(2.0f)
    close()
    moveTo(9.0f, 3.0f)
    lineTo(7.0f, 3.0f)
    verticalLineToRelative(2.0f)
    horizontalLineToRelative(2.0f)
    lineTo(9.0f, 3.0f)
    close()
    moveTo(11.0f, 21.0f)
    horizontalLineToRelative(2.0f)
    verticalLineToRelative(-2.0f)
    horizontalLineToRelative(-2.0f)
    verticalLineToRelative(2.0f)
    close()
    moveTo(19.0f, 13.0f)
    horizontalLineToRelative(2.0f)
    verticalLineToRelative(-2.0f)
    horizontalLineToRelative(-2.0f)
    verticalLineToRelative(2.0f)
    close()
    moveTo(19.0f, 21.0f)
    curveToRelative(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f)
    horizontalLineToRelative(-2.0f)
    verticalLineToRelative(2.0f)
    close()
    moveTo(19.0f, 9.0f)
    horizontalLineToRelative(2.0f)
    lineTo(21.0f, 7.0f)
    horizontalLineToRelative(-2.0f)
    verticalLineToRelative(2.0f)
    close()
    moveTo(19.0f, 17.0f)
    horizontalLineToRelative(2.0f)
    verticalLineToRelative(-2.0f)
    horizontalLineToRelative(-2.0f)
    verticalLineToRelative(2.0f)
    close()
    moveTo(15.0f, 21.0f)
    horizontalLineToRelative(2.0f)
    verticalLineToRelative(-2.0f)
    horizontalLineToRelative(-2.0f)
    verticalLineToRelative(2.0f)
    close()
    moveTo(15.0f, 5.0f)
    horizontalLineToRelative(2.0f)
    lineTo(17.0f, 3.0f)
    horizontalLineToRelative(-2.0f)
    verticalLineToRelative(2.0f)
    close()
}

/** 全选（虚线选框 + 中心方框）。 */
val Icons.Filled.SelectAll: ImageVector
    get() = _selectAll ?: filledIcon("Filled.SelectAll") {
        dashedSelectionFrame()
        moveTo(7.0f, 17.0f)
        horizontalLineToRelative(10.0f)
        lineTo(17.0f, 7.0f)
        lineTo(7.0f, 7.0f)
        verticalLineToRelative(10.0f)
        close()
        moveTo(9.0f, 9.0f)
        horizontalLineToRelative(6.0f)
        verticalLineToRelative(6.0f)
        lineTo(9.0f, 15.0f)
        lineTo(9.0f, 9.0f)
        close()
    }.also { _selectAll = it }

private var _selectAll: ImageVector? = null

/** 取消全选（仅虚线选框：中心方框去掉，表示“已清空选择”）。 */
val Icons.Filled.Deselect: ImageVector
    get() = _deselect ?: filledIcon("Filled.Deselect") {
        dashedSelectionFrame()
    }.also { _deselect = it }

private var _deselect: ImageVector? = null
