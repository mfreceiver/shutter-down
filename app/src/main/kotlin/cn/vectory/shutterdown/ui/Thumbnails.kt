// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.content.Context
import coil3.ImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import coil3.request.crossfade
import java.io.File
import okio.Path.Companion.toPath

/**
 * Thumbnail infrastructure for the upcoming Library package (coil). File-based loading
 * of the effective (processed-if-present) private asset only — never source photo URIs. EXIF orientation
 * remains the responsibility of the existing render semantics; this only prepares bounded caches and
 * request shaping. The current AssetPreview render chain is NOT replaced by this.
 */
object Thumbnails {
    private const val DISK_CACHE_DIR = "thumbnails"
    private const val DISK_CACHE_BYTES = 64L * 1024 * 1024

    @Volatile private var shared: ImageLoader? = null

    /**
     * 进程级单例（v0.1.6，R05）：此前每次进入组合都 `ImageLoader.Builder(...).build()`，解锁/重组后拿到空内存缓存，
     * 缩略图重新解码而闪白。现在双检锁惰性创建一次，用 applicationContext（不持有 Activity）；内存/磁盘缓存
     * 上限不变（内存 10%、磁盘 64MB）。缓存里只有缩略图位图，锁定时内容树不组合、没有新增的敏感内容保留路径；
     * 此前就没有锁定时清缓存的逻辑，保持现状。
     */
    fun imageLoader(context: Context): ImageLoader {
        shared?.let { return it }
        return synchronized(this) { shared ?: build(context.applicationContext).also { shared = it } }
    }

    private fun build(app: Context): ImageLoader = ImageLoader.Builder(app)
        .memoryCache { MemoryCache.Builder().maxSizePercent(app, 0.10).build() }
        .diskCache {
            DiskCache.Builder().directory((app.cacheDir.resolve(DISK_CACHE_DIR).absolutePath).toPath())
                .maxSizeBytes(DISK_CACHE_BYTES).build()
        }
        .build()

    /** Keys include mtime so a new processed version never serves a stale thumbnail. */
    fun thumbnailRequest(context: Context, file: File, sizePx: Int): ImageRequest =
        ImageRequest.Builder(context)
            .data(file)
            .size(sizePx, sizePx)
            // 占位底色（surfaceContainerLow）上淡入：内存命中时 Coil 不做渐变（不闪），磁盘/解码加载才渐显。
            // 2026-11-08：Coil 不跟随系统「动画时长缩放」，移除动画时关闭淡入（Motion.crossfadeMillis）。
            .crossfade(Motion.crossfadeMillis(context))
            .memoryCacheKey("${file.path}:${file.lastModified()}")
            .build()
}
