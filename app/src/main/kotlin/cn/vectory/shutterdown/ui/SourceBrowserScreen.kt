// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.net.toUri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.shutterdown.core.SourceAccess
import cn.vectory.shutterdown.core.SourceCandidateRow
import cn.vectory.shutterdown.core.alreadyImportedSourceIdentities
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop

/**
 * S3a SourceBrowser (§2/S3a): a self-built MediaStore browse entry that does
 * not depend on the system picker. Albums (buckets) as filter chips, multi-select grid, an “已导入” badge from
 * identity match, and explicit limited/denied permission states. The runtime-permission dialog and the system
 * settings page both run through SessionViewModel's external-flow stash (beginExternal → result → consume)
 * so the dialog itself can never lose session state.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SourceBrowserScreen(
    vm: ImportFlowViewModel,
    onBack: () -> Unit,
    canSubmit: () -> Boolean,
    onConfirmImport: (sessionId: Int) -> Unit,
) {
    val context = LocalContext.current
    val source by vm.sourceUi.collectAsStateWithLifecycle()
    val settingsLaunchError by vm.settingsLaunchError.collectAsStateWithLifecycle()
    val photos by vm.photos.collectAsStateWithLifecycle()
    val importedIds = remember(photos) { alreadyImportedSourceIdentities(photos) }

    // 相册刷新时机（2026-11-04）：每次进入导入浏览（点击导入按钮导航到本页）都强制
    // 重新查询 MediaStore，不再依赖应用启动时那一次的结果——VM 是 activity 级、init 只加载一次，
    // 因此这里在每次组合本页时主动触发刷新。
    LaunchedEffect(Unit) { vm.refreshAccessAndLoad() }

    // 系统返回键 = 离开浏览：未提交的勾选必须在离开时丢弃（2026-11-02）。
    BackHandler(onBack = onBack)
    // 系统设置启动失败的提示只属于本页；离页即清，不带去锁屏/设置页常驻。
    DisposableEffect(vm) { onDispose { vm.clearSettingsLaunchError() } }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { vm.onPermissionDialogResult() }

    fun launchSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        )
        context.startActivity(intent)
    }

    Column(Modifier.fillMaxSize()) {
        settingsLaunchError?.let {
            Notice("系统设置", it, tone = NoticeTone.Error, onDismiss = vm::clearSettingsLaunchError, dismissLabel = "知道了")
        }
        source.submitError?.let { Notice("无法开始导入", it, tone = NoticeTone.Error) }
        // 权限状态横幅：拒绝 / 部分授权都是明确状态，绝不伪装成“空相册”。
        if (source.accessChecked && source.access != SourceAccess.FULL) {
            val denied = source.access == SourceAccess.DENIED
            if (denied) {
                Notice(
                    "需要相册访问权限",
                    "需要“照片和视频”权限以浏览并选择照片。",
                    animateAppear = false,
                )
            } else {
                Notice(
                    "仅显示你允许访问的照片",
                    "可重新选择照片或更改访问权限。",
                    animateAppear = false,
                )
            }
            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val requestPermission = { vm.requestPermission { permissionLauncher.launch(requiredImagePermissions()) } }
                if (denied) {
                    Button(onClick = requestPermission) { Text("授予相册权限") }
                } else {
                    OutlinedButton(onClick = requestPermission) { Text("重新选择照片") }
                }
                OutlinedButton(onClick = { vm.openSystemSettings(::launchSettings) }) {
                    Text(if (denied) "去系统设置" else "访问设置")
                }
            }
        }

        when {
            !source.accessChecked || source.loading -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            source.queryError != null -> Column(Modifier.weight(1f).padding(Dimens.PageHorizontal),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // ErrorOutline is extended-only; core's Warning is the nearest equivalent.
                Icon(Icons.Default.Warning, contentDescription = null)
                Text(source.queryError ?: "", style = AppTypography.body)
                Button(onClick = vm::refreshAccessAndLoad) { Text("重试读取") }
            }
            source.access == SourceAccess.DENIED -> Box(Modifier.weight(1f)) {}
            else -> {
                // 相册分组 chips + 候选网格。
                Row(Modifier.padding(horizontal = 16.dp).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    source.buckets.forEach { bucket ->
                        FilterChip(
                            selected = bucket.bucketId == source.activeBucketId,
                            onClick = { vm.setActiveBucket(bucket.bucketId) },
                            label = { Text("${bucket.bucketName} (${bucket.items.size})") },
                        )
                    }
                }
                val active = source.buckets.firstOrNull { it.bucketId == source.activeBucketId }
                // 2026-11-16 液态玻璃接线：把「网格 + 不透明页面底色」录进背景层，导入 FAB 作为它的**兄弟节点**
                // 采样（若在本 Box 外层挂 layerBackdrop 并用 Provider 包住 FAB，FAB 自己也会被录进背景层 = 自采样，会糊成一片）。
                // 底色必须和网格一起在层内：本页此前没有任何不透明底，只录网格时模糊区域会透出透明空洞。
                val gridBackdrop = rememberLayerBackdrop()
                // 无消费者不录制：layerBackdrop 挂上后每次 draw 都会录制整层；selectedIds 为空
                // 且 FAB 不在退场动画存续期时，唯一玻璃消费者（导入 FAB）不存在，录制是纯开销。用与
                // AnimatedVisibility 同参数（Motion.exit(Medium) 250ms）的 animateFloatAsState 作存续期镜像：
                // 选中时 target 立即非零（enter 首帧即视为有消费者），清空后浮点回落到 0 的窗口 ≈ 退场动画期。
                val selectionActive = source.selectedIds.isNotEmpty()
                val fabPresence by androidx.compose.animation.core.animateFloatAsState(
                    targetValue = if (selectionActive) 1f else 0f,
                    animationSpec = Motion.exit(Motion.Medium),
                    label = "importFabPresence",
                )
                Box(Modifier.weight(1f)) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            // 仅在存在（或即将存在/仍在退场中的）玻璃消费者时挂 layerBackdrop。
                            .then(if (selectionActive || fabPresence > 0f) Modifier.layerBackdrop(gridBackdrop) else Modifier)
                            // 2026-11-17 底色改壁纸（与根层共用渐变）：FAB 模糊采到"壁纸 + 候选缩略图"；
                            // 壁纸是 Box 首个子节点、与网格同层录制，层内处处实心。
                    ) {
                        AppWallpaper(Modifier.fillMaxSize())
                        if (active == null) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text("没有可显示的照片", style = MaterialTheme.typography.bodyMedium)
                            }
                        } else {
                            // 滑动多选（2026-11-08）：复用图库的长按起拖（GridDragSelect）——长按某格后
                            // 手指拖过的范围连续选中/取消，拖到上下边缘自动滚动；长按前不消费事件，纵向滚动与
                            // 点选照常可用。order 为当前相册阅读顺序的 mediaId。
                            val gridState = rememberLazyGridState()
                            val dragOrder = remember(active) { active.items.map { it.mediaId } }
                            // 底部仅图标 GlassFab（56dp + 16dp 边距 + 间距）会覆盖 grid 末行，
                            // 给等高的额外 bottom contentPadding。
                            val contentPadding = PaddingValues(
                                start = Dimens.GridEdge, top = Dimens.GridEdge, end = Dimens.GridEdge,
                                bottom = Dimens.FloatingBarReserve, // 与图库网格底部留白统一（88dp）
                            )
                            LazyVerticalGrid(
                                state = gridState,
                                columns = GridCells.Adaptive(104.dp),
                                contentPadding = contentPadding,
                                verticalArrangement = Arrangement.spacedBy(Dimens.GridGutter),
                                horizontalArrangement = Arrangement.spacedBy(Dimens.GridGutter),
                                modifier = Modifier.fillMaxSize().dragSelectGridOf(
                                    gridState = gridState,
                                    contentPadding = contentPadding,
                                    order = dragOrder,
                                    selected = source.selectedIds,
                                    onEnter = { _, anchor -> vm.setSelected(setOf(anchor)) },
                                    onSetSelected = vm::setSelected,
                                ),
                            ) {
                                items(active.items, key = { it.mediaId }) { candidate ->
                                    SourceCell(
                                        modifier = Modifier.motionItem(this),
                                        candidate = candidate,
                                        selected = candidate.mediaId in source.selectedIds,
                                        imported = candidate.sourceIdentity in importedIds,
                                        vm = vm,
                                        onToggle = { vm.toggle(candidate.mediaId) },
                                    )
                                }
                            }
                        }
                    }
                    CompositionLocalProvider(LocalGlassBackdrop provides gridBackdrop) {
                        // 选中样式与图库多选一致（2026-11-04）。2026-11-04：右下角只保留
                        // 仅图标的导入按钮（图库同款 GlassFab），选中数量 / 全选放在顶栏（见 ShutterDownApp）。
                        // 有选中时才出现；再次点击格子或使用顶栏“取消全选”可取消选中。
                        // 显隐动效（Medium 250ms）：fadeIn + scaleIn(0.8→1)。
                        // 2026-11-16：FAB 现在经本 Provider 采样上面的背景层，走真实 backdrop blur。
                        androidx.compose.animation.AnimatedVisibility(
                            visible = source.selectedIds.isNotEmpty() && !source.importSubmitted,
                            modifier = Modifier.align(Alignment.BottomEnd),
                            enter = fadeIn(Motion.enter()) + scaleIn(Motion.enter(), initialScale = 0.8f),
                            exit = fadeOut(Motion.exit(Motion.Medium)) + scaleOut(Motion.exit(Motion.Medium), targetScale = 0.8f),
                        ) {
                            GlassFab(
                                onClick = { if (canSubmit()) vm.confirmImport()?.let(onConfirmImport) },
                                enabled = source.selectedIds.isNotEmpty() && !source.importSubmitted,
                                icon = Icons.Filled.Download,
                                contentDescription = "导入",
                                modifier = Modifier.padding(Dimens.l16),
                                shape = CircleShape,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 导入选择页顶栏右侧“全选 / 取消全选”（2026-11-04）：进入选择状态（至少点选一张）后出现；
 * 当前相册未全选时为“全选”，已全选时切为“取消全选”。全选取当前相册的全部条目——相册为一次性全量查询
 * （MediaStoreImageBrowser.queryImages 不分页），不是仅可见页。
 */
@Composable
internal fun SourceBrowserTopBarActions(allSelected: Boolean, onToggleSelectAll: () -> Unit) {
    IconButton(onClick = onToggleSelectAll) {
        Icon(
            if (allSelected) Icons.Filled.Deselect else Icons.Filled.SelectAll,
            contentDescription = if (allSelected) "取消全选" else "全选",
        )
    }
}

private fun requiredImagePermissions(): Array<String> = arrayOf(
    android.Manifest.permission.READ_MEDIA_IMAGES,
    android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
)

@Composable
private fun SourceCell(
    candidate: SourceCandidateRow,
    selected: Boolean,
    imported: Boolean,
    vm: ImportFlowViewModel,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // 整格是一个 Role.Checkbox 的 toggleable 单节点（合并语义：名称 + 已选中/未选中）；
    // 内部 SelectionMark 仅视觉（不带点击语义）。选中态：内容缩到 0.92 + 主色半透明遮罩（
    // 取代 2026-11-04 的"无覆盖层"——与图库 PhotoCell 同一套 selectionScale/SelectionMark）。
    Box(
        modifier
            .aspectRatio(1f)
            .semantics { stateDescription = if (selected) "已选中" else "未选中" }
            .toggleable(value = selected, role = Role.Checkbox, onValueChange = { onToggle() }),
    ) {
        Box(Modifier.fillMaxSize().selectionScale(selected).thumbnailCell()) {
            SourceThumbnail(candidate.sourceIdentity, candidate.displayName, vm)
            SelectionScrim(checked = selected)
            if (imported) Surface(
                color = Color.Black.copy(alpha = 0.65f),
                shape = CircleShape, // 徽章统一胶囊（与图库 CellBadge 一致）
                modifier = Modifier.align(Alignment.TopStart).padding(4.dp),
            ) {
                Text("已导入", Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelSmall,
                    // 2026-11-04：固定白色，原因同 LibraryScreen.CellBadge。
                    color = Color.White)
            }
            SelectionMark(selectionMode = true, checked = selected)
        }
    }
}

/** Thumbnails come from the system provider's own downscaled pipeline — never our original-byte path. */
@Composable
private fun SourceThumbnail(sourceIdentity: String, displayName: String, vm: ImportFlowViewModel) {
    val bitmap by produceState<Bitmap?>(initialValue = null, sourceIdentity) {
        value = vm.thumbnail(sourceIdentity.toUri())
    }
    val b = bitmap
    if (b != null) {
        androidx.compose.foundation.Image(
            bitmap = b.asImageBitmap(),
            contentDescription = displayName,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize().padding(2.dp),
        )
    } else {
        Box(Modifier.fillMaxSize().padding(2.dp),
            contentAlignment = Alignment.Center) {
            Text(displayName, style = MaterialTheme.typography.labelSmall, maxLines = 2)
        }
    }
}
