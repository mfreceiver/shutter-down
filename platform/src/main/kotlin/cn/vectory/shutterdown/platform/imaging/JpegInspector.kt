// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.imaging

import cn.vectory.shutterdown.core.AssetInspectionException
import cn.vectory.shutterdown.core.AssetInspectionReason.IMAGE_DATA_INVALID
import cn.vectory.shutterdown.core.AssetInspectionReason.IMAGE_FORMAT_UNSUPPORTED
import cn.vectory.shutterdown.core.AssetInspectionReason.IMAGE_INSPECTION_RESOURCE_LIMIT
import cn.vectory.shutterdown.core.AssetInspectionReason.IMAGE_METADATA_UNPROVEN
import java.io.InputStream

/** Streaming structural checks, not a substitute for a real decoder or a visual/colour PoC. */
object JpegInspector {
    data class Info(
        val width: Int,
        val height: Int,
        val precision: Int,
        val components: Int,
        val hasExif: Boolean,
        /** Parsed EXIF structure when an EXIF APP1 exists; null when absent or malformed. */
        val exif: ExifStructure? = null,
        /** APP1 segments seen (EXIF and non-EXIF alike). Upload output must carry exactly one. */
        val app1Count: Int = 0,
        /** APP2..APP15 (ICC, XMP, IPTC...) segments seen anywhere in the file. */
        val foreignApp: Boolean = false,
        /** APP0 (JFIF/JFXX, which may embed a thumbnail) segments seen anywhere in the file. */
        val app0Count: Int = 0,
        /** COM comment segments seen anywhere in the file. */
        val comCount: Int = 0,
    )

    fun inspect(input: InputStream): Info = inspect(input, ImageContainerAudit.MAX_BYTES)

    /** Full marker/scan traversal, including APP1 after a scan. Never stops at SOS or the first EXIF. */
    internal fun inspect(input: InputStream, maxBytes: Long, strictAbsence: Boolean = false): Info {
        val stream = BoundedImageInput(input, maxBytes)
        if (stream.byte() != 0xff || stream.byte() != 0xd8) throw AssetInspectionException(IMAGE_DATA_INVALID)
        var dimensions: Info? = null
        var frameKind = -1
        var componentIds = emptySet<Int>()
        val scannedIds = mutableSetOf<Int>()
        var exif = false
        var exifStructure: ExifStructure? = null
        var app1Count = 0
        var app0Count = 0
        var comCount = 0
        var foreignApp = false
        var entropy = false
        var sawScan = false
        var scans = 0
        var elements = 0
        while (true) {
            if (++elements > ImageContainerAudit.MAX_ELEMENTS) throw AssetInspectionException(IMAGE_INSPECTION_RESOURCE_LIMIT)
            var marker: Int
            if (entropy) {
                var sawEntropy = false
                while (true) {
                    val value = stream.byte()
                    if (value != 0xff) { sawEntropy = true; continue }
                    do { marker = stream.byte() } while (marker == 0xff)
                    if (marker == 0x00) { sawEntropy = true; continue }
                    if (marker in 0xd0..0xd7) {
                        if (++elements > ImageContainerAudit.MAX_ELEMENTS) throw AssetInspectionException(IMAGE_INSPECTION_RESOURCE_LIMIT)
                        continue // Restart markers count too, not just length-bearing segments.
                    }
                    if (!sawEntropy) throw AssetInspectionException(IMAGE_DATA_INVALID)
                    break
                }
                entropy = false
            } else {
                if (stream.byte() != 0xff) throw AssetInspectionException(IMAGE_DATA_INVALID)
                do { marker = stream.byte() } while (marker == 0xff)
            }
            if (marker == 0xd9) {
                // Non-strict framing (2026-11-05): INCOMPLETE component coverage (a scan set that never
                // covered every frame component, e.g. multi-scan leftovers) is no longer rejected here —
                // the traversal still covered the whole file, so hasExif stays trustworthy and the real
                // decoder decides decodability. OVERLAPPING scans are a different matter: the next SOS
                // reusing an already-scanned component id is still DATA_INVALID (see scannedIds check).
                if (!sawScan) throw AssetInspectionException(IMAGE_DATA_INVALID)
                if (stream.byteOrEof() != -1) throw AssetInspectionException(IMAGE_DATA_INVALID)
                return (dimensions ?: throw AssetInspectionException(IMAGE_DATA_INVALID))
                    .copy(hasExif = exif, exif = exifStructure, app1Count = app1Count,
                        foreignApp = foreignApp, app0Count = app0Count, comCount = comCount)
            }
            // A marker outside this subset may be a valid arithmetic/lossless/hierarchical feature.
            if (marker !in setOf(0xc0, 0xc1, 0xc2, 0xc4, 0xda, 0xdb, 0xdd, 0xfe) && marker !in 0xe0..0xef)
                throw AssetInspectionException(IMAGE_FORMAT_UNSUPPORTED)
            val length = stream.word16() - 2
            if (length < 0) throw AssetInspectionException(IMAGE_DATA_INVALID)
            val data = stream.bytes(length) // A JPEG segment is bounded to 65,533 bytes.
            if (marker in 0xe2..0xef) foreignApp = true
            if (marker == 0xe0) app0Count++
            if (marker == 0xfe) comCount++
            fun at(index: Int) = data[index].toInt() and 0xff
            when (marker) {
                0xe1 -> {
                    app1Count++
                    val isExif = data.size >= 6 && data[0] == 0x45.toByte() && data[1] == 0x78.toByte() &&
                        data[2] == 0x69.toByte() && data[3] == 0x66.toByte() && data[4] == 0.toByte() && data[5] == 0.toByte()
                    if (!isExif && strictAbsence) throw AssetInspectionException(IMAGE_METADATA_UNPROVEN)
                    if (isExif) {
                        exif = true
                        exifStructure = ExifAllowlistReader.read(data.copyOfRange(6, data.size))
                    }
                }
                0xc0, 0xc1, 0xc2 -> {
                    if (data.size < 6 || dimensions != null) throw AssetInspectionException(IMAGE_DATA_INVALID)
                    val components = at(5)
                    if (components == 0 || data.size != 6 + components * 3) throw AssetInspectionException(IMAGE_DATA_INVALID)
                    if (components > 4) throw AssetInspectionException(IMAGE_FORMAT_UNSUPPORTED)
                    componentIds = (0 until components).map { index -> at(6 + index * 3) }.toSet()
                    if (componentIds.size != components) throw AssetInspectionException(IMAGE_DATA_INVALID)
                    for (index in 0 until components) {
                        val sampling = at(7 + index * 3)
                        if ((sampling ushr 4) !in 1..4 || (sampling and 15) !in 1..4 || at(8 + index * 3) !in 0..3)
                            throw AssetInspectionException(IMAGE_DATA_INVALID)
                    }
                    dimensions = Info((at(3) shl 8) or at(4), (at(1) shl 8) or at(2), at(0), components, false)
                    if (dimensions.width <= 0) throw AssetInspectionException(IMAGE_DATA_INVALID)
                    // A zero height may rely on DNL; that and other precisions are not implemented here.
                    if (dimensions.height <= 0 || dimensions.precision !in setOf(8, 12)) throw AssetInspectionException(IMAGE_FORMAT_UNSUPPORTED)
                    if (strictAbsence && (marker != 0xc0 || dimensions.precision != 8)) throw AssetInspectionException(IMAGE_FORMAT_UNSUPPORTED)
                    frameKind = marker
                }
                0xda -> {
                    if (++scans > 1024) throw AssetInspectionException(IMAGE_INSPECTION_RESOURCE_LIMIT)
                    if (dimensions == null || data.isEmpty()) throw AssetInspectionException(IMAGE_DATA_INVALID)
                    val count = at(0)
                    if (count !in 1..componentIds.size || data.size != 1 + 2 * count + 3) throw AssetInspectionException(IMAGE_DATA_INVALID)
                    val ids = (0 until count).map { index -> at(1 + 2 * index) }
                    if (ids.toSet().size != count || !ids.all { it in componentIds }) throw AssetInspectionException(IMAGE_DATA_INVALID)
                    if (strictAbsence) {
                        if (ids.any { it in scannedIds }) throw AssetInspectionException(IMAGE_DATA_INVALID)
                        scannedIds.addAll(ids)
                    }
                    for (index in 0 until count) {
                        val tables = at(2 + 2 * index)
                        if ((tables ushr 4) !in 0..3 || (tables and 15) !in 0..3) throw AssetInspectionException(IMAGE_DATA_INVALID)
                    }
                    val start = at(1 + 2 * count); val end = at(2 + 2 * count); val approximation = at(3 + 2 * count)
                    if (start !in 0..63 || end !in start..63 || (approximation ushr 4) > 13 || (approximation and 15) > 13)
                        throw AssetInspectionException(IMAGE_DATA_INVALID)
                    if (frameKind != 0xc2 && (start != 0 || end != 63 || approximation != 0)) throw AssetInspectionException(IMAGE_DATA_INVALID)
                    entropy = true
                    sawScan = true
                }
                0xdd -> if (data.size != 2) throw AssetInspectionException(IMAGE_DATA_INVALID)
                0xc4, 0xdb -> if (data.isEmpty()) throw AssetInspectionException(IMAGE_DATA_INVALID)
            }
        }
    }

    fun requireUploadFormat(input: InputStream, expected: PixelSize): Info {
        val info = inspect(input)
        // 2026-12-13：上传 JPG 只允许携带拍摄时间 EXIF；GPS/机型/拍摄参数/XMP/ICC/APP0/COM 等一律拒绝。
        // The writer strips every APPn/COM segment, so APP0 (JFIF thumbnails) and COM must not reappear here.
        require(info.app1Count == 1 && !info.foreignApp && info.app0Count == 0 && info.comCount == 0) {
            "upload JPEG carries non-allowlisted metadata segments"
        }
        val structure = requireNotNull(info.exif) { "upload JPEG EXIF is missing or malformed" }
        require(structure.conformsUploadAllowlist()) { "upload JPEG EXIF is not the capture-time allowlist" }
        require(info.width == expected.width && info.height == expected.height) { "upload dimensions changed" }
        require(info.precision == 8 && info.components == 3) { "upload JPEG must be 8-bit RGB" }
        return info
    }
}
