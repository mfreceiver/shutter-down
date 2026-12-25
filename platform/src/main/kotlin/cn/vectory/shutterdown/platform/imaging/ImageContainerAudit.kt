// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.imaging

import cn.vectory.shutterdown.core.AssetInspectionException
import cn.vectory.shutterdown.core.AssetInspectionReason.IMAGE_DATA_INVALID
import cn.vectory.shutterdown.core.AssetInspectionReason.IMAGE_FORMAT_UNSUPPORTED
import cn.vectory.shutterdown.core.AssetInspectionReason.IMAGE_INSPECTION_RESOURCE_LIMIT
import cn.vectory.shutterdown.core.AssetInspectionReason.IMAGE_METADATA_UNPROVEN
import java.io.BufferedInputStream
import java.io.InputStream
import java.util.concurrent.CancellationException
import java.util.zip.CRC32

/**
 * Bounded, whole-container evidence of NO JPEG Exif APP1 / PNG eXIf in a supported subset.
 * Not a codec, TIFF validator, HDR detector, or proof that arbitrary metadata is absent.
 * Import-side leniency (2026-11-05): structurally unexpected-but-decodable containers
 * (unknown marker/chunk combinations, non-strict framing) no longer reject — absence simply
 * cannot be proven ([hasNoExif] returns false) and the real decoder downstream decides.
 * Still refused: "not an image at all" (signature mismatch, thrown as IMAGE_FORMAT_UNSUPPORTED),
 * structural IMAGE_DATA_INVALID (truncation, broken framing, CRC) and the resource limits. Any
 * EXIF block, even one without a readable Orientation, NEVER establishes missing direction.
 * MAX_BYTES bounds this audit only, NOT the earlier ExifInterface construction or its allocations.
 * NOTE: hasNoExif currently has no production caller — it is exercised by tests only.
 */
internal object ImageContainerAudit {
    const val MAX_BYTES = 256L * 1024 * 1024
    const val MAX_ELEMENTS = 65_536
    private const val MAX_PNG_CHUNK_BYTES = 64L * 1024 * 1024
    private val pngSignature = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)
    private val pngAncillary = setOf("sBIT", "sRGB", "gAMA", "cHRM", "pHYs", "eXIf")
    private val unsupportedPngAncillary = setOf("acTL", "fcTL", "fdAT", "iCCP", "tEXt", "zTXt", "iTXt")

    fun hasNoExif(input: InputStream, maxBytes: Long = MAX_BYTES): Boolean {
        if (Thread.currentThread().isInterrupted) throw CancellationException("image audit cancelled")
        // Caller configuration errors are not evidence about the image.
        require(maxBytes in 8..MAX_BYTES) { "IMAGE_CONTAINER_BYTE_LIMIT" }
        val stream = BufferedInputStream(input)
        stream.mark(8)
        val prefix = ByteArray(8)
        for (index in prefix.indices) prefix[index] = stream.read().also {
            if (it < 0) throw AssetInspectionException(IMAGE_DATA_INVALID)
        }.toByte()
        stream.reset()
        return when {
            prefix[0] == 0xff.toByte() && prefix[1] == 0xd8.toByte() ->
                lenientAbsence { !JpegInspector.inspect(stream, maxBytes, strictAbsence = true).hasExif }
            prefix.contentEquals(pngSignature) -> lenientAbsence { pngHasNoExif(stream, maxBytes) }
            else -> throw AssetInspectionException(IMAGE_FORMAT_UNSUPPORTED)
        }
    }

    /**
     * Import-audit leniency: an IMAGE_METADATA_UNPROVEN / IMAGE_FORMAT_UNSUPPORTED verdict from the
     * traversal means "unexpected but probably decodable", not "not an image" — degrade to false
     * (absence unproven) and let the real decode decide. Resource limits and cancellation still
     * propagate, and so does IMAGE_DATA_INVALID (truncation, broken framing, CRC) — but only up to
     * the FIRST degradable unexpected element: that first lenient verdict stops the audit with
     * false, so later corruption is simply never seen. The "not an image at all" signature mismatch
     * is decided before this wrapper and throws IMAGE_FORMAT_UNSUPPORTED itself.
     * The upload-side [JpegInspector.requireUploadFormat] validates OUR OWN output and stays strict.
     */
    private inline fun lenientAbsence(answer: () -> Boolean): Boolean = try {
        answer()
    } catch (error: CancellationException) { throw error
    } catch (error: AssetInspectionException) {
        when (error.reason) {
            IMAGE_METADATA_UNPROVEN, IMAGE_FORMAT_UNSUPPORTED -> false
            else -> throw error
        }
    }

    private fun pngHasNoExif(input: InputStream, maxBytes: Long): Boolean {
        val stream = BoundedImageInput(input, maxBytes)
        if (!stream.bytes(8).contentEquals(pngSignature)) throw AssetInspectionException(IMAGE_DATA_INVALID)
        var chunks = 0
        var header = false
        var palette = false
        var imageData = false
        var imageDataBytes = 0L
        var imageDataEnded = false
        var exif = false
        var colorType = -1
        var bitDepth = -1
        val seenAncillary = mutableSetOf<String>()
        while (true) {
            if (++chunks > MAX_ELEMENTS) throw AssetInspectionException(IMAGE_INSPECTION_RESOURCE_LIMIT)
            val length = stream.word32()
            if (length > MAX_PNG_CHUNK_BYTES) throw AssetInspectionException(IMAGE_INSPECTION_RESOURCE_LIMIT)
            val typeBytes = stream.bytes(4)
            if (!typeBytes.all { it.toInt() in 65..90 || it.toInt() in 97..122 }) throw AssetInspectionException(IMAGE_DATA_INVALID)
            if (typeBytes[2].toInt() !in 65..90) throw AssetInspectionException(IMAGE_METADATA_UNPROVEN)
            val type = String(typeBytes, Charsets.US_ASCII)
            if (!header && type != "IHDR") throw AssetInspectionException(IMAGE_DATA_INVALID)
            val crc = CRC32().apply { update(typeBytes) }
            when (type) {
                "IHDR" -> {
                    if (header || chunks != 1 || length != 13L) throw AssetInspectionException(IMAGE_DATA_INVALID)
                    val data = stream.bytes(13).also { crc.update(it) }
                    fun unsigned(index: Int) = data[index].toInt() and 0xff
                    fun dimension(index: Int) = (0..3).fold(0L) { value, offset -> (value shl 8) or unsigned(index + offset).toLong() }
                    if (dimension(0) !in 1..Int.MAX_VALUE.toLong() || dimension(4) !in 1..Int.MAX_VALUE.toLong())
                        throw AssetInspectionException(IMAGE_DATA_INVALID)
                    bitDepth = unsigned(8)
                    colorType = unsigned(9)
                    val depths = when (colorType) {
                        0 -> setOf(1, 2, 4, 8, 16)
                        2, 4, 6 -> setOf(8, 16)
                        3 -> setOf(1, 2, 4, 8)
                        else -> throw AssetInspectionException(IMAGE_FORMAT_UNSUPPORTED)
                    }
                    if (unsigned(10) != 0 || unsigned(11) != 0 || unsigned(12) !in 0..1)
                        throw AssetInspectionException(IMAGE_FORMAT_UNSUPPORTED)
                    if (bitDepth !in depths) throw AssetInspectionException(IMAGE_DATA_INVALID)
                    header = true
                }
                "PLTE" -> {
                    if (palette || imageData || colorType in setOf(0, 4) || length !in 3..768 || length % 3 != 0L)
                        throw AssetInspectionException(IMAGE_DATA_INVALID)
                    if (colorType == 3 && length / 3 > (1 shl bitDepth)) throw AssetInspectionException(IMAGE_DATA_INVALID)
                    palette = true
                    stream.consume(length, crc)
                }
                "IDAT" -> {
                    if (imageDataEnded || (colorType == 3 && !palette)) throw AssetInspectionException(IMAGE_DATA_INVALID)
                    imageData = true
                    imageDataBytes += length
                    stream.consume(length, crc)
                }
                "IEND" -> if (!imageData || imageDataBytes <= 0 || length != 0L) throw AssetInspectionException(IMAGE_DATA_INVALID)
                "eXIf" -> {
                    if (exif) throw AssetInspectionException(IMAGE_METADATA_UNPROVEN)
                    exif = true // Content/order cannot turn this into absence; still check through EOF.
                    stream.consume(length, crc)
                }
                else -> {
                    if (typeBytes[0].toInt() !in 97..122) throw AssetInspectionException(IMAGE_FORMAT_UNSUPPORTED)
                    if (type !in pngAncillary) throw AssetInspectionException(
                        if (type in unsupportedPngAncillary) IMAGE_FORMAT_UNSUPPORTED else IMAGE_METADATA_UNPROVEN)
                    if (!seenAncillary.add(type)) throw AssetInspectionException(IMAGE_DATA_INVALID)
                    if (imageData || (type != "pHYs" && palette)) throw AssetInspectionException(IMAGE_DATA_INVALID)
                    val expected = when (type) {
                        "sBIT" -> when (colorType) { 0 -> 1; 2, 3 -> 3; 4 -> 2; else -> 4 }
                        "sRGB" -> 1
                        "gAMA" -> 4
                        "cHRM" -> 32
                        "pHYs" -> 9
                        else -> error("unreachable ancillary")
                    }
                    if (length != expected.toLong()) throw AssetInspectionException(IMAGE_DATA_INVALID)
                    val data = stream.bytes(expected).also { crc.update(it) }
                    if (type == "sBIT" && !data.all { (it.toInt() and 0xff) in 1..(if (colorType == 3) 8 else bitDepth) })
                        throw AssetInspectionException(IMAGE_DATA_INVALID)
                    if (type == "sRGB" && (data[0].toInt() and 0xff) !in 0..3) throw AssetInspectionException(IMAGE_DATA_INVALID)
                    if (type == "gAMA" && !data.any { it != 0.toByte() }) throw AssetInspectionException(IMAGE_DATA_INVALID)
                    if (type == "pHYs" && (data[8].toInt() and 0xff) !in 0..1) throw AssetInspectionException(IMAGE_DATA_INVALID)
                }
            }
            if (stream.word32() != crc.value) throw AssetInspectionException(IMAGE_DATA_INVALID)
            if (imageData && type != "IDAT") imageDataEnded = true
            if (type == "IEND") {
                if (stream.byteOrEof() != -1) throw AssetInspectionException(IMAGE_DATA_INVALID)
                return !exif
            }
        }
    }
}

/** Counts consumed bytes; allocations are fixed/bounded, never sized by a PNG length. */
internal class BoundedImageInput(input: InputStream, private val maxBytes: Long) {
    private val stream = BufferedInputStream(input)
    private var consumed = 0L
    private val scratch = ByteArray(8192)
    init { require(maxBytes in 1..ImageContainerAudit.MAX_BYTES) }

    fun byteOrEof(): Int {
        if (Thread.currentThread().isInterrupted) throw CancellationException("image audit cancelled")
        val value = stream.read()
        if (value >= 0) {
            consumed++
            if (consumed > maxBytes) throw AssetInspectionException(IMAGE_INSPECTION_RESOURCE_LIMIT)
        }
        return value
    }
    fun byte(): Int = byteOrEof().also { if (it < 0) throw AssetInspectionException(IMAGE_DATA_INVALID) }
    fun word16(): Int = (byte() shl 8) or byte()
    fun word32(): Long = (0..3).fold(0L) { value, _ -> (value shl 8) or byte().toLong() }
    fun bytes(length: Int): ByteArray {
        require(length in 0..65_533) { "IMAGE_AUDIT_ALLOCATION_LIMIT" }
        return ByteArray(length).also { data -> for (index in data.indices) data[index] = byte().toByte() }
    }
    fun consume(length: Long, crc: CRC32) {
        var remaining = length
        while (remaining > 0) {
            if (Thread.currentThread().isInterrupted) throw CancellationException("image audit cancelled")
            val requested = minOf(remaining, scratch.size.toLong(), maxBytes - consumed + 1).toInt()
            if (requested <= 0) throw AssetInspectionException(IMAGE_INSPECTION_RESOURCE_LIMIT)
            val read = stream.read(scratch, 0, requested)
            if (read < 0) throw AssetInspectionException(IMAGE_DATA_INVALID)
            if (read == 0) { crc.update(byte()); remaining--; continue }
            consumed += read
            if (consumed > maxBytes) throw AssetInspectionException(IMAGE_INSPECTION_RESOURCE_LIMIT)
            crc.update(scratch, 0, read)
            remaining -= read
        }
    }
}
