// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.shutterdown.BuildConfig
import cn.vectory.shutterdown.R
import cn.vectory.shutterdown.core.RetestRules
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.ServerConfigRules
import cn.vectory.shutterdown.core.Target
import cn.vectory.shutterdown.core.TargetPaths
import cn.vectory.shutterdown.core.displayLabel

@Composable
internal fun Settings(
    listState: LazyListState,
    topPadding: Dp,
    servers: List<Server>?,
    targets: List<Target>?,
    vm: SettingsViewModel,
    onAddServer: () -> Unit,
    onEditServer: (String) -> Unit,
    onAddTarget: () -> Unit,
    onEditTarget: (String) -> Unit,
    onOpenLicenses: () -> Unit = {},
    /** 2026-11-04 需求：调试→日志（环形缓冲的操作/网络/流程日志查看与复制）。 */
    onOpenDebugLog: () -> Unit = {},
    lockEnabled: Boolean = true,
    onToggleLock: (Boolean) -> Unit = {},
    settingsLaunchError: String? = null,
    onDismissSettingsLaunchError: () -> Unit = {},
) {
    // 「无法打开系统设置」提示离页即清（与来源浏览页对称），避免未点「知道了」返回后带到锁屏/其他页。
    val currentDismissSettingsLaunchError by rememberUpdatedState(onDismissSettingsLaunchError)
    DisposableEffect(Unit) { onDispose { currentDismissSettingsLaunchError() } }
    val settingsUi by vm.ui.collectAsStateWithLifecycle()
    // 2026-11-05：节标题与内容视觉无差异。分层：节与节之间 xl24 大间距，节内标题与内容之间 s8 小间距
    // （标题贴着自己的内容、远离上一节），标题另用 primary 色 + SemiBold（见 [SettingsSectionTitle]）。
    val error = settingsUi.error
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = listState,
        contentPadding = PaddingValues(
            start = Dimens.PageHorizontal, end = Dimens.PageHorizontal,
            top = topPadding + Dimens.PageHorizontal, bottom = Dimens.PageHorizontal,
        ),
        verticalArrangement = Arrangement.spacedBy(Dimens.s8),
    ) {
        if (error != null) item(key = "error") {
            Notice(
                stringResource(R.string.settings_operation_failed), error, tone = NoticeTone.Error,
                onDismiss = vm::clearError, dismissLabel = stringResource(R.string.action_acknowledge),
            )
        }
        item(key = "servers") {
            Column(verticalArrangement = Arrangement.spacedBy(Dimens.s8)) {
                if (error != null) Spacer(Modifier.height(Dimens.s8))
                SectionHeaderWithAdd(title = "服务器", onAdd = onAddServer)
                if (servers == null) Text("正在读取服务器…", style = AppTypography.supporting)
                else if (servers.isEmpty()) SettingsNavigationRow("添加服务器", onAddServer, "连接用于上传照片的 SMB 服务器")
            }
        }
        items(servers.orEmpty(), key = { "server:${it.id}" }) { server ->
            ServerSummaryRow(server, Modifier.motionItem(this)) { onEditServer(server.id) }
        }
        item(key = "targets") {
            Column(Modifier.padding(top = Dimens.l16), verticalArrangement = Arrangement.spacedBy(Dimens.s8)) {
                SectionHeaderWithAdd(title = "目标", onAdd = onAddTarget)
                if (targets == null) Text("正在读取目标…", style = AppTypography.supporting)
                else if (targets.isEmpty()) SettingsNavigationRow("添加上传目标", onAddTarget, "选择照片上传到的共享文件夹")
            }
        }
        items(targets.orEmpty(), key = { "target:${it.id}" }) { target ->
            val server = servers?.firstOrNull { it.id == target.serverId }
            TargetSummaryRow(target, server?.baseShare, server?.basePath, Modifier.motionItem(this)) { onEditTarget(target.id) }
        }
        item(key = "lock") {
            Box(Modifier.padding(top = Dimens.l16)) {
                LockSettingsSection(lockEnabled, settingsLaunchError, onToggleLock, onDismissSettingsLaunchError)
            }
        }
        item(key = "debug") {
            Column(Modifier.padding(top = Dimens.l16), verticalArrangement = Arrangement.spacedBy(Dimens.s8)) {
                SettingsSectionTitle("调试")
                SettingsNavigationRow("日志", onOpenDebugLog, stringResource(R.string.debug_log_retention))
            }
        }
        item(key = "about") {
            Column(Modifier.padding(top = Dimens.l16), verticalArrangement = Arrangement.spacedBy(Dimens.s8)) {
                SettingsSectionTitle("关于")
                GlassCard {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = Dimens.l16, vertical = Dimens.m12),
                        horizontalArrangement = Arrangement.spacedBy(Dimens.m12),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AppEmblem(size = 40.dp)
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("ShutterDown", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                            Text(
                                "版本 ${BuildConfig.VERSION_NAME}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                SettingsNavigationRow("开源许可", onOpenLicenses)
            }
        }
        // 2026-11-05：设置页「隐私说明」条目整个移除（含文件名暴露说明与 SMB 传输加密说明两段）。
    }
}

@Composable
private fun SettingsNavigationRow(title: String, onClick: () -> Unit, subtitle: String? = null) {
    GlassCard(onClick = onClick) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = Dimens.l16, vertical = Dimens.m12),
            horizontalArrangement = Arrangement.spacedBy(Dimens.m12),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                if (subtitle != null) {
                    Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
        }
    }
}

/** 设置节标题：sectionTitle 档 + SemiBold + primary 色，与 onSurface 的内容行在字重/颜色上拉开层级。 */
@Composable
internal fun SettingsSectionTitle(title: String, modifier: Modifier = Modifier) {
    Text(
        title,
        style = AppTypography.sectionTitle,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier,
    )
}

/** 设置节标题与添加入口。 */
@Composable
private fun SectionHeaderWithAdd(title: String, onAdd: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SettingsSectionTitle(title, modifier = Modifier.weight(1f))
        FilledTonalIconButton(onClick = onAdd) {
            Icon(Icons.Default.Add, contentDescription = "添加$title")
        }
    }
}

/**
 * 服务器列表行（2026-11-02：全宽紧凑横条，取代非全宽卡片）。
 * 只展示核心信息：昵称（空昵称回退主机）+ `host:port`；用户名/凭证/域不再出现在列表里。
 * 行内只留"编辑"；删除在编辑页内（带确认）。
 */
@Composable
private fun ServerSummaryRow(server: Server, modifier: Modifier, onEdit: () -> Unit) {
    GlassCard(
        // 行尾箭头是视觉提示，整行合并为一个按钮节点。
        modifier = modifier.fillMaxWidth(), onClick = onEdit, onClickLabel = "编辑",
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = Dimens.l16, vertical = Dimens.m12),
            horizontalArrangement = Arrangement.spacedBy(Dimens.m12),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(server.displayLabel, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyLarge) // 行主标题：bodyLarge+SemiBold
                // 2026-11-28：已配置基础路径的服务器在地址后显示基础路径，便于理解目标尾段的起点。
                val address = ServerConfigRules.displayAddress(server.host, server.port)
                val base = server.baseShare?.let { TargetPaths.displaySharePath(it, server.basePath.orEmpty()) }
                Text(
                    if (base == null) address else "$address · $base",
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (RetestRules.needsRetest(server.configVersion, server.connTestedVersion)) {
                    WarningText("需要重测连接", style = AppTypography.caption)
                }
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
        }
    }
}

/**
 * 目标列表行（2026-11-03 UI 调整第 3 项）：与 [ServerSummaryRow] 同款全宽 Surface 容器样式，
 * 内容为昵称 + 路径（超长 ellipsis），行内"编辑"。
 * 2026-11-28：服务器已配置基础路径时只显示其下的尾段（`TargetPaths.displayTargetPath`），
 * 未配置或目标在基础路径之外时回退完整 `displaySharePath`。
 */
@Composable
private fun TargetSummaryRow(target: Target, baseShare: String?, basePath: String?, modifier: Modifier, onEdit: () -> Unit) {
    GlassCard(
        // 整行可点进编辑（同 ServerSummaryRow）。
        modifier = modifier.fillMaxWidth(), onClick = onEdit, onClickLabel = "编辑",
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = Dimens.l16, vertical = Dimens.m12),
            horizontalArrangement = Arrangement.spacedBy(Dimens.m12),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    target.label,
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    TargetPaths.displayTargetPath(target.shareName, target.relativePath, baseShare, basePath),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
        }
    }
}
