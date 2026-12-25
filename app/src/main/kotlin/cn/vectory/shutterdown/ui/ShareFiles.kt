// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import cn.vectory.shutterdown.BuildConfig
import cn.vectory.shutterdown.core.Photo
import cn.vectory.shutterdown.core.VaultResult
import cn.vectory.shutterdown.platform.imaging.AndroidImageRenderer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 分享所选照片（2026-11-04）。
 *
 * 根因：私有保管副本文件名是无扩展名 UUID，FileProvider 按文件名扩展名推断 MIME（得
 * application/octet-stream）、DISPLAY_NAME 即 UUID，所以系统分享面板显示长文件名且无缩略图，微信
 * 判定“不是图片”；单张也走了 ACTION_SEND_MULTIPLE。现在：
 * - 2026-11-04：分享内容 = 与上传同路径渲染的 JPG——复用上传侧同一渲染入口
 *   `AndroidImageRenderer.exportJpeg(photo.effectiveAsset.file, output, captureTime)`（见 UploadQueueHost.renderUploadJpeg；
 *   quality=80、仅拍摄时间 EXIF（2026-12-13：GPS/机型/参数/XMP 一律不写）、方向落实到像素、sRGB 8bit SDR、
 *   透明白底、不缩放）。app 当前不调用 saveProcessed，effectiveAsset 实际都是导入原片，渲染以它为输入，原片字节不外泄、原件不改。
 * - 渲染在 IO 线程逐张串行（控内存）；输出到 cacheDir/share/<时间戳-随机>/ 的独立子目录，文件名 = 可读名 + `.jpg`
 *   （命名规则见 ShareNaming.kt），MIME 恒 image/jpeg，经 FileProvider 授权；
 * - 单张用 ACTION_SEND，多张用 ACTION_SEND_MULTIPLE（type=image/jpeg），并都设置 ClipData（面板据此显示缩略图与名称）。
 * - 单张渲染失败跳过该张，失败数通过 [ShareOutcome.failed] 返回给调用点提示；全部失败则不发起分享。
 * - 准备/发起期间忽略重复点击（[ShareReentryGuard]）；只清理“非本次”且超 10 分钟的旧子目录，应用启动时整体清空。
 */
internal object ShareFiles {
    private const val DIR = "share"
    private const val AUTHORITY_SUFFIX = ".fileprovider"
    private val startupCleared = AtomicBoolean(false)
    private val mutex = Mutex()
    private val guard = ShareReentryGuard()

    private fun shareDir(context: Context) = File(context.cacheDir, DIR)

    /** 进程内只清一次：由应用启动处调用（IO 线程）。 */
    suspend fun clearOnceAtStartup(context: Context) {
        if (!startupCleared.compareAndSet(false, true)) return
        val dir = shareDir(context.applicationContext)
        mutex.withLock { withContext(Dispatchers.IO) { clearShareRoot(dir) } }
    }

    /** [shared] 张已交给分享面板；[failed] 张处理失败；[ignored] = 上一次分享仍在准备中，本次点击被忽略。 */
    data class ShareOutcome(
        val shared: Int,
        val failed: Int,
        val ignored: Boolean = false,
        /** 分享面板启动时抛出了意外异常（非“无处理方”）：调用点提示“分享失败，请重试”。 */
        val launchFailed: Boolean = false,
    )

    private class Prepared(val uri: Uri, val fileName: String)
    private class PrepareResult(val items: List<Prepared>, val failed: Int)

    private suspend fun prepare(context: Context, selected: Collection<String>, photos: List<Photo>): PrepareResult =
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val app = context.applicationContext
                val byId = photos.associateBy { it.id }
                val sources = selected.mapNotNull { byId[it] }.filter { it.effectiveAsset.file.isFile }
                val missing = selected.size - sources.size
                if (sources.isEmpty()) return@withContext PrepareResult(emptyList(), missing)
                val root = shareDir(app)
                val now = System.currentTimeMillis()
                val session = createShareSessionDir(root, now, UUID.randomUUID().toString().take(8))
                    ?: return@withContext PrepareResult(emptyList(), selected.size)
                pruneStaleShareEntries(root, keep = session, nowMillis = now)
                val names = uniqueShareFileNames(sources.map { shareBaseName(it.plannedUploadName, it.id) })
                val renderer = AndroidImageRenderer()
                val out = ArrayList<Prepared>(sources.size)
                var failed = missing
                try {
                    for ((index, photo) in sources.withIndex()) {
                        ensureActive()
                        val dest = File(session, names[index])
                        // 与上传同一渲染入口；输出文件在 session 内唯一且尚不存在（渲染器要求），失败时它自行回滚。
                        // 2026-12-13：分享 JPG 必须携带拍摄时间 EXIF；缺失时该张失败关闭，不猜时间。
                        val captureTime = photo.captureTime
                        if (captureTime == null) { failed++; continue }
                        val rendered = renderer.exportJpeg(photo.effectiveAsset.file, dest, captureTime)
                        if (rendered !is VaultResult.Success) { failed++; continue }
                        val uri = try {
                            FileProvider.getUriForFile(app, "${BuildConfig.APPLICATION_ID}$AUTHORITY_SUFFIX", dest)
                        } catch (_: IllegalArgumentException) { failed++; continue }
                        out.add(Prepared(uri, names[index]))
                    }
                } catch (c: CancellationException) {
                    session.deleteRecursively()
                    throw c
                }
                if (out.isEmpty()) session.deleteRecursively()
                PrepareResult(out, failed)
            }
        }

    /**
     * 在调用方协程里完成后台渲染，再回到调用线程（主线程）启动分享面板。
     * 上一次仍在准备中则忽略本次（返回 ignored=true）。
     */
    suspend fun share(
        context: Context,
        selected: Collection<String>,
        photos: List<Photo>,
        flow: ShareFlowTracker? = null,
    ): ShareOutcome =
        guard.runExclusive { doShare(context, selected, photos, flow) } ?: ShareOutcome(shared = 0, failed = 0, ignored = true)

    private suspend fun doShare(
        context: Context,
        selected: Collection<String>,
        photos: List<Photo>,
        flow: ShareFlowTracker?,
    ): ShareOutcome {
        val result = prepare(context, selected, photos)
        val prepared = result.items
        if (prepared.isEmpty()) return ShareOutcome(shared = 0, failed = result.failed)
        val clip = ClipData.newRawUri(prepared.first().fileName, prepared.first().uri)
        prepared.drop(1).forEach { clip.addItem(ClipData.Item(it.uri)) }
        val send = if (prepared.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = SHARE_JPEG_MIME
                putExtra(Intent.EXTRA_STREAM, prepared.single().uri)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = SHARE_JPEG_MIME
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(prepared.map { it.uri }))
            }
        }
        send.clipData = clip
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val chooser = Intent.createChooser(send, "分享所选照片").apply {
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return try {
            // v0.1.6：begin(SHARE) 在 startActivity 之前；启动抛异常时 tracker 立即 end（不遗留外部流程状态）。
            // 渲染全失败（prepared 为空）在上面已返回，根本不 begin。回前台由 MainActivity.onResume 结束。
            if (flow != null) flow.launching { context.startActivity(chooser) } else context.startActivity(chooser)
            ShareOutcome(shared = prepared.size, failed = result.failed)
        } catch (_: ActivityNotFoundException) {
            // 无可处理分享的目标（极少数精简 ROM）：不发起，按“全部未能分享”计失败数供提示。
            ShareOutcome(shared = 0, failed = result.failed + prepared.size)
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            // 其它启动异常（SecurityException / RuntimeException 等）：不让它逃出协程崩溃应用。
            // tracker.launching 已在重抛前 end 了 begin 的 token（flow==null 时本就没有 token）；
            // 调用点据 launchFailed 提示“分享失败，请重试”。
            ShareOutcome(shared = 0, failed = result.failed + prepared.size, launchFailed = true)
        }
    }
}
