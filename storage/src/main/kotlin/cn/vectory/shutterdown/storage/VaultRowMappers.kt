// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.storage

import cn.vectory.shutterdown.core.Asset
import cn.vectory.shutterdown.core.CaptureTime
import cn.vectory.shutterdown.core.CaptureTimeParser
import cn.vectory.shutterdown.core.CaptureTimeResult
import cn.vectory.shutterdown.core.FallbackCandidate
import cn.vectory.shutterdown.core.FileDigest
import cn.vectory.shutterdown.core.Fingerprint
import cn.vectory.shutterdown.core.ImportedInspection
import cn.vectory.shutterdown.core.LeaseKind
import cn.vectory.shutterdown.core.LibraryState
import cn.vectory.shutterdown.core.Photo
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.SourceDeleteState
import cn.vectory.shutterdown.core.SourceEvidence
import cn.vectory.shutterdown.core.SubSecond
import cn.vectory.shutterdown.core.Target
import cn.vectory.shutterdown.core.TimeConfidence
import cn.vectory.shutterdown.core.TimeSource
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

internal class VaultRowMappers(
    private val dao: VaultDao,
    private val files: PrivateVaultFiles,
) {
    /** Assemble a photo from the related rows within the caller's read or write transaction. */
    fun toPhoto(row: PhotoRow): Photo {
        val imported = requireNotNull(dao.imported(row.id))
        val time = captureTime(row)
        // Unknown holder strings stay badge-less rather than crashing the whole library flow.
        val lease = dao.lease(row.id)?.holder?.let { holder -> LeaseKind.entries.firstOrNull { it.name == holder } }
        return Photo(row.id, row.revision, toAsset(requireNotNull(dao.asset(row.originalAssetId))), row.processedAssetId?.let { toAsset(requireNotNull(dao.asset(it))) },
            row.originalName, row.sourceIdentity, time, time == null, dao.name(row.id)?.plannedName,
            LibraryState.valueOf(row.libraryState), SourceEvidence.valueOf(imported.evidence), SourceDeleteState.valueOf(imported.deleteState),
            Instant.ofEpochMilli(row.importedAt), row.uploadedAt?.let(Instant::ofEpochMilli),
            row.deletedAt?.let(Instant::ofEpochMilli), lease,
            row.orientationConfirmed)
    }

    fun captureTime(row: PhotoRow): CaptureTime? = row.captureWall?.let {
        CaptureTime(LocalDateTime.parse(it), row.captureSubsec?.let(::SubSecond),
            row.captureOffset?.let(ZoneOffset::of), TimeSource.valueOf(requireNotNull(row.captureSource)),
            TimeConfidence.valueOf(requireNotNull(row.captureConfidence)))
    }

    fun toAsset(row: AssetRow) = Asset(row.id, files.assetFile(row.id), row.mime, row.width, row.height, row.orientation, Fingerprint(row.sha256, row.length))
}

internal fun toServer(row: ServerRow) = Server(
    row.id, row.displayName, row.host, row.port, row.username, row.domain, row.secretRef, row.configVersion,
    row.connTestedVersion, row.baseShare, row.basePath,
)

internal fun toTarget(row: TargetRow) = Target(row.id, row.serverId, row.shareName, row.relativePath, row.label)

internal fun assetRow(id: String, photoId: String, kind: String, metadata: ImportedInspection, digest: FileDigest) =
    AssetRow(id, photoId, kind, metadata.mime, metadata.width, metadata.height, metadata.orientation, digest.sha256, digest.length)

internal fun withTime(photo: PhotoRow, time: CaptureTime?): PhotoRow = photo.copy(captureWall = time?.wallClock?.toString(),
    captureSubsec = time?.subSecond?.digits, captureOffset = time?.offset?.toString(), captureSource = time?.source?.name,
    captureConfidence = time?.confidence?.name)

/**
 * 2026-11-04：EXIF 拍摄时间缺失/无效（NeedsUserTime）时以导入时刻为拍摄时间——
 * 设备本地时区墙钟、source=IMPORT_TIME、置信度按既定策略记 USER_CONFIRMED；不再有“待补录”
 * 状态，导入即定名。EXIF 正常解析时仍为 CAMERA_ORIGINAL 原值。
 */
internal fun resolvedCaptureTime(resolved: CaptureTimeResult, importedAt: Instant): CaptureTime =
    (resolved as? CaptureTimeResult.Resolved)?.time
        ?: CaptureTimeParser.confirm(
            // CaptureTime 的 wallClock 是整秒契约——importedAt 截断到整秒，
            // 避免毫秒尾巴让 LocalDateTime.ofInstant 带出亚秒（命名 bucket 也会漂移）。
            FallbackCandidate.EpochInstant(TimeSource.IMPORT_TIME, importedAt.truncatedTo(ChronoUnit.SECONDS)),
            java.time.ZoneId.systemDefault().rules.getOffset(importedAt))
