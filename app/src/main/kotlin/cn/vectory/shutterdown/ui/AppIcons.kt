// SPDX-License-Identifier: GPL-3.0-only
//
// Sort 图标路径数据复制自 Apache-2.0 许可的第三方源码（原样保留其版权与许可声明）：
//   Copyright 2025 The Android Open Source Project
//   SPDX-License-Identifier: Apache-2.0
//   来源：androidx compose material-icons-extended-android 1.7.8,
//   commonMain/androidx/compose/material/icons/automirrored/filled/Sort.kt
//   https://dl.google.com/dl/android/maven2/androidx/compose/material/material-icons-extended-android/1.7.8/material-icons-extended-android-1.7.8-sources.jar
//   Apache-2.0 许可文本：https://www.apache.org/licenses/LICENSE-2.0
// CloudUpload / AutoMirrored Undo 同源（filled/CloudUpload.kt、automirrored/filled/Undo.kt），
// 2026-11-03 UI 调整一并本地构建（SelectAll / SwapVert 随 2026-11-04 移除全选/反选按钮而删除）；复制范围均仅限矢量路径常量，外层 Kotlin 封装为本项目自有实现（GPL-3.0-only）。
package cn.vectory.shutterdown.ui

import androidx.compose.material.icons.Icons
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.unit.dp

/**
 * 排序图标（2026-11-03 UI 调整）：顶栏分组/排序入口从 DateRange（日历）换成排序语义图标。
 * 项目已于 2026-11 移除 material-icons-extended（约 10.9MB 未裁剪 DEX），icons-core 不含 Sort，
 * 故本地按官方 AutoMirrored.Filled.Sort 的路径数据（取自 Apache-2.0 的 androidx
 * material-icons-extended，与既有 icons-core 依赖同源同许可）以公共 API 构建，无新依赖。
 */
val Icons.AutoMirrored.Filled.Sort: ImageVector
    get() {
        if (_sort != null) return _sort!!
        val nodes = PathBuilder().apply {
            moveTo(3.0f, 18.0f)
            horizontalLineToRelative(6.0f)
            verticalLineToRelative(-2.0f)
            lineTo(3.0f, 16.0f)
            verticalLineToRelative(2.0f)
            close()
            moveTo(3.0f, 6.0f)
            verticalLineToRelative(2.0f)
            horizontalLineToRelative(18.0f)
            lineTo(21.0f, 6.0f)
            lineTo(3.0f, 6.0f)
            close()
            moveTo(3.0f, 13.0f)
            horizontalLineToRelative(12.0f)
            verticalLineToRelative(-2.0f)
            lineTo(3.0f, 11.0f)
            verticalLineToRelative(2.0f)
            close()
        }.nodes
        _sort = ImageVector.Builder(
            name = "AutoMirrored.Filled.Sort",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24.0f,
            viewportHeight = 24.0f,
            autoMirror = true,
        ).apply {
            addPath(pathData = nodes, fill = SolidColor(Color.Black))
        }.build()
        return _sort!!
    }

private var _sort: ImageVector? = null

/**
 * 云上传图标（2026-11-03 UI 调整）：主界面顶栏「上传任务」入口从 List（列表）换成 CloudUpload——
 * 云+上箭头直接表达"上传到 NAS 云端"；比 Cloud（无方向）/CloudDownload（方向相反）更贴切。
 * icons-core 不含 CloudUpload，按官方 Filled.CloudUpload 路径数据本地构建（同上，无新依赖）。
 */
val Icons.Filled.CloudUpload: ImageVector
    get() {
        if (_cloudUpload != null) return _cloudUpload!!
        val nodes = PathBuilder().apply {
            moveTo(19.35f, 10.04f)
            curveToRelative(-0.68f, -3.45f, -3.71f, -6.04f, -7.35f, -6.04f)
            curveToRelative(-2.89f, 0.0f, -5.4f, 1.64f, -6.65f, 4.04f)
            // 官方 1.7.8 filled/CloudUpload.kt 此处为绝对 curveTo（当前点 (5.35,8.04)）——2026-11-03
            // 此前误抄为 curveToRelative，导致后续 y=28.04 超出 24 视口、云形失真。
            curveTo(2.34f, 8.36f, 0.0f, 10.91f, 0.0f, 14.0f)
            curveToRelative(0.0f, 3.31f, 2.69f, 6.0f, 6.0f, 6.0f)
            horizontalLineToRelative(13.0f)
            curveToRelative(2.76f, 0.0f, 5.0f, -2.24f, 5.0f, -5.0f)
            curveToRelative(0.0f, -2.64f, -2.05f, -4.78f, -4.65f, -4.96f)
            close()
            moveTo(14.0f, 13.0f)
            verticalLineToRelative(4.0f)
            horizontalLineToRelative(-4.0f)
            verticalLineToRelative(-4.0f)
            horizontalLineTo(7.0f)
            lineToRelative(5.0f, -5.0f)
            lineToRelative(5.0f, 5.0f)
            horizontalLineToRelative(-3.0f)
            close()
        }.nodes
        _cloudUpload = ImageVector.Builder(
            name = "Filled.CloudUpload",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24.0f,
            viewportHeight = 24.0f,
        ).apply {
            addPath(pathData = nodes, fill = SolidColor(Color.Black))
        }.build()
        return _cloudUpload!!
    }

private var _cloudUpload: ImageVector? = null

/**
 * 撤销/撤回图标（2026-11-04）：已整理（待上传）tab 选取模式的「撤回未整理」按钮
 * 原用 AutoMirrored ArrowBack（与顶栏"返回"同形，语义混淆），换成 Undo——回转箭头表达
 * "撤销上一步整理、退回未整理"。icons-core 不含 Undo，按官方 AutoMirrored.Filled.Undo
 * 路径数据本地构建（同上：Apache-2.0 路径、autoMirror 自动镜像、无新依赖）。
 */
val Icons.AutoMirrored.Filled.Undo: ImageVector
    get() {
        if (_undo != null) return _undo!!
        val nodes = PathBuilder().apply {
            moveTo(12.5f, 8.0f)
            curveToRelative(-2.65f, 0.0f, -5.05f, 0.99f, -6.9f, 2.6f)
            lineTo(2.0f, 7.0f)
            verticalLineToRelative(9.0f)
            horizontalLineToRelative(9.0f)
            lineToRelative(-3.62f, -3.62f)
            curveToRelative(1.39f, -1.16f, 3.16f, -1.88f, 5.12f, -1.88f)
            curveToRelative(3.54f, 0.0f, 6.55f, 2.31f, 7.6f, 5.5f)
            lineToRelative(2.37f, -0.78f)
            curveTo(21.08f, 11.03f, 17.15f, 8.0f, 12.5f, 8.0f)
            close()
        }.nodes
        _undo = ImageVector.Builder(
            name = "AutoMirrored.Filled.Undo",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24.0f,
            viewportHeight = 24.0f,
            autoMirror = true,
        ).apply {
            addPath(pathData = nodes, fill = SolidColor(Color.Black))
        }.build()
        return _undo!!
    }

private var _undo: ImageVector? = null
