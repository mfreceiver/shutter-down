// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.OpDebugCategory
import cn.vectory.shutterdown.core.OpDebugLog
import cn.vectory.shutterdown.core.Photo
import cn.vectory.shutterdown.platform.media.PrivateExifReader
import cn.vectory.shutterdown.platform.media.rawOrientationValue
import kotlinx.coroutines.CancellationException
import java.security.MessageDigest

/**
 * 客观 EXIF / 文件信息报告（原 EditorScreen 能力抽出的共享实现）：只读原片资产，
 * 供查看器使用，支持一键复制。只展示客观字段，不含任何价值判断。
 */
internal fun buildPhotoDiagnostics(photo: Photo, inspector: PrivateExifReader = PrivateExifReader()): String {
    val file = photo.original.file
    return buildString {
        appendLine("照片: ${photo.originalName}")
        appendLine("原件文件: ${file.name}")
        appendLine("MIME: ${photo.original.mime}")
        appendLine("尺寸: ${photo.original.width} × ${photo.original.height}")
        appendLine("文件大小: ${file.length()} B")
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        appendLine("SHA-256: " + digest.digest().joinToString("") { "%02x".format(it) })
        appendLine("导入时记录的方向: ${photo.original.orientation}")
        val rawOrientation = rawOrientationValue(file)
        appendLine("EXIF Orientation 原始值: " + if (rawOrientation == -1) "-1（标签缺失）" else "$rawOrientation")
        appendLine("拍摄时间 EXIF 标签:")
        val tags = inspector.readCaptureTags(file)
        appendLine("  DateTimeOriginal = ${tags.dateTimeOriginal ?: "（无）"}")
        appendLine("  SubSecTimeOriginal = ${tags.subSecTimeOriginal ?: "（无）"}")
        appendLine("  OffsetTimeOriginal = ${tags.offsetTimeOriginal ?: "（无）"}")
        appendLine("  DateTimeDigitized = ${tags.dateTimeDigitized ?: "（无）"}")
        appendLine("  SubSecTimeDigitized = ${tags.subSecTimeDigitized ?: "（无）"}")
        appendLine("  OffsetTimeDigitized = ${tags.offsetTimeDigitized ?: "（无）"}")
    }
}

internal fun readPhotoDiagnostics(load: () -> String): Result<String> =
    try {
        Result.success(load())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        OpDebugLog.info(OpDebugCategory.OP, "读取照片信息失败（${failure.javaClass.simpleName}）")
        Result.failure(failure)
    }
