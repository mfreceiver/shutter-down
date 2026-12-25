// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import java.util.Locale

/**
 * 分享文件命名纯逻辑（v0.1.5）。私有保管副本文件名是无扩展名的 UUID，
 * FileProvider 按文件名扩展推断 MIME、DISPLAY_NAME 取文件名——直接分享会得到
 * application/octet-stream 与长 UUID 名（无缩略图、微信判定“非图片”）。2026-11-04：分享内容 =
 * 与上传同路径渲染的 JPG（见 ShareFiles.kt），所以扩展名恒为 .jpg、MIME 恒为 image/jpeg。
 * 本文件只含无 Android 依赖的纯函数。
 */

/** 分享产物恒为 JPEG（与上传产出一致）。 */
internal const val SHARE_JPEG_MIME = "image/jpeg"
internal const val SHARE_JPEG_EXTENSION = "jpg"

/** 文件名非法字符（路径分隔符与常见文件系统保留字符、控制字符）→ `_`；去首尾空白与尾部点；限长；空则回退 [fallback]。 */
internal fun sanitizeShareBaseName(raw: String, fallback: String = "photo", maxLength: Int = 80): String {
    val cleaned = buildString(raw.length) {
        for (ch in raw) {
            append(if (ch.code < 0x20 || ch == '\u007f' || ch in "\\/:*?\"<>|") '_' else ch)
        }
    }.trim().trimEnd('.', ' ')
    val bounded = if (cleaned.length > maxLength) cleaned.substring(0, maxLength).trimEnd('.', ' ') else cleaned
    return bounded.ifEmpty { fallback }
}

/**
 * 一张照片的分享基础名（不含扩展名）：优先已有计划上传名（去掉其 `.jpg`/`.jpeg` 扩展名，因为扩展名
 * 恒为 .jpg，由 [uniqueShareFileNames] 追加），否则 photo.id 前 8 位。经 [sanitizeShareBaseName] 规整。
 */
internal fun shareBaseName(plannedUploadName: String?, photoId: String): String {
    val planned = plannedUploadName?.trim().orEmpty()
    val stem = planned.removeSuffix(".jpg").removeSuffix(".JPG").removeSuffix(".jpeg").removeSuffix(".JPEG")
    return sanitizeShareBaseName(stem.ifBlank { photoId.take(8) }, fallback = photoId.take(8).ifBlank { "photo" })
}

/**
 * 为一组基础名生成互不相同的文件名：`<基础名>.jpg`；大小写不敏感地重名时依次加
 * ` (2)`、` (3)`…（不修改已占用的名字；序号后缀本身也与既有名字比较，避免再次冲突）。
 */
internal fun uniqueShareFileNames(baseNames: List<String>): List<String> {
    val used = HashSet<String>()
    return baseNames.map { base ->
        var candidate = "$base.$SHARE_JPEG_EXTENSION"
        var n = 2
        while (!used.add(candidate.lowercase(Locale.ROOT))) {
            candidate = "$base ($n).$SHARE_JPEG_EXTENSION"
            n++
        }
        candidate
    }
}
