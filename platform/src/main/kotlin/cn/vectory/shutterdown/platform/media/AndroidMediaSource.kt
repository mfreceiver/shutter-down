// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.media

import android.Manifest
import android.app.PendingIntent
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import cn.vectory.shutterdown.core.DeleteGate
import cn.vectory.shutterdown.core.FileDigest
import cn.vectory.shutterdown.core.Fingerprint
import cn.vectory.shutterdown.core.ImportRecord
import cn.vectory.shutterdown.core.ImportRequest
import cn.vectory.shutterdown.core.SourceDeleteRequest
import cn.vectory.shutterdown.core.SourceDeletionGate
import cn.vectory.shutterdown.core.SourceEvidence
import cn.vectory.shutterdown.core.SourcePort
import cn.vectory.shutterdown.core.SourceProbe
import cn.vectory.shutterdown.core.VaultResult
import java.io.InputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.CancellationException

/** Device/provider PoC attestations, NOT a preference or a hash comparison. Production default proves nothing. */
interface MediaStoreValidationPolicy {
    fun originalBytesVerified(canonicalUri: Uri): Boolean
    /** Must prove a complete query view (not selected-photo/partial permissions) and an available volume/provider. */
    fun absenceProbeVerified(canonicalUri: Uri): Boolean

    object Unvalidated : MediaStoreValidationPolicy {
        override fun originalBytesVerified(canonicalUri: Uri) = false
        override fun absenceProbeVerified(canonicalUri: Uri) = false
    }
}

/**
 * Storage-owned adapter: return ONLY frozen items whose token and all non-expiring SOURCE_DELETE_UI leases
 * are durably active, including after process death. A plain in-memory request is not authorization.
 * This platform module has no DB and never releases leases or infers completion from a launch.
 */
fun interface PersistedSourceDeleteAuthorizer {
    fun frozenItemsIfActive(request: SourceDeleteRequest): List<ImportRecord>?
}

data class SelectedMediaProperties(
    val uri: Uri, val displayName: String, val mime: String, val size: Long?,
    val width: Int?, val height: Int?, val mediaStoreDateTaken: Instant?,
)

/** Blocking I/O: call from an IO dispatcher. No automatic system UI, permission request, deletion or persisted state. */
class AndroidMediaSource(
    context: Context,
    private val validation: MediaStoreValidationPolicy = MediaStoreValidationPolicy.Unvalidated,
) : SourcePort {
    private val app = context.applicationContext
    private val resolver: ContentResolver = app.contentResolver

    fun properties(uri: Uri): VaultResult<SelectedMediaProperties> = safely {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT) { "content URI required" }
        var name = "selected-image"
        var size: Long? = null
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0 && !cursor.isNull(nameIndex)) name = cursor.getString(nameIndex)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex).takeIf { it >= 0 }
            }
        }
        var width: Int? = null; var height: Int? = null; var taken: Instant? = null
        if (isCanonicalImageItem(uri)) {
            resolver.query(uri, arrayOf(MediaStore.Images.Media.WIDTH, MediaStore.Images.Media.HEIGHT, MediaStore.Images.Media.DATE_TAKEN), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    fun long(column: String): Long? = cursor.getColumnIndex(column).let { if (it < 0 || cursor.isNull(it)) null else cursor.getLong(it) }
                    width = long(MediaStore.Images.Media.WIDTH)?.takeIf { it in 1..Int.MAX_VALUE }?.toInt()
                    height = long(MediaStore.Images.Media.HEIGHT)?.takeIf { it in 1..Int.MAX_VALUE }?.toInt()
                    taken = long(MediaStore.Images.Media.DATE_TAKEN)?.takeIf { it > 0 }?.let(Instant::ofEpochMilli)
                }
            }
        }
        SelectedMediaProperties(uri, name, resolver.getType(uri) ?: "application/octet-stream", size, width, height, taken)
    }

    /** Arbitrary PhotoPicker/provider URIs remain UNVERIFIED. No attempt is made to invent a MediaStore ID. */
    fun prepareImport(uri: Uri): VaultResult<ImportRequest> {
        val metadata = when (val result = properties(uri)) {
            is VaultResult.Success -> result.value
            is VaultResult.Failure -> return result
            is VaultResult.Rejected -> return result
            is VaultResult.Unsupported -> return result
            is VaultResult.NeedsValidation -> return result
        }
        return safely {
            val requireOriginal = isCanonicalImageItem(uri) && hasLocationPermission()
            val verified = requireOriginal && validation.originalBytesVerified(uri)
            val readUri = if (requireOriginal) MediaStore.setRequireOriginal(uri) else uri
            // This digest detects a change between this read and import. It NEVER upgrades evidence by itself.
            val expected = if (verified) open(readUri).use(::digest).let { Fingerprint(it.sha256, it.length) } else null
            ImportRequest(
                sourceIdentity = uri.toString(), originalName = metadata.displayName, declaredMime = metadata.mime,
                openStream = { open(readUri) },
                evidence = if (verified) SourceEvidence.MEDIASTORE_ORIGINAL_VERIFIED else SourceEvidence.UNVERIFIED,
                expectedSource = expected, mediaStoreDateTaken = metadata.mediaStoreDateTaken,
            )
        }
    }

    /** Empty cursor is GONE only with an explicitly validated complete view. Security/IO/null cursor is UNKNOWN. */
    override fun probe(uri: String): SourceProbe {
        val parsed = uri.toUri()
        if (!isCanonicalImageItem(parsed)) return SourceProbe.UNKNOWN
        return try {
            resolver.query(parsed, arrayOf(MediaStore.Images.Media._ID), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) SourceProbe.STILL_PRESENT
                else if (validation.absenceProbeVerified(parsed) &&
                    ContextCompat.checkSelfPermission(app, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED)
                    SourceProbe.GONE else SourceProbe.UNKNOWN
            } ?: SourceProbe.UNKNOWN
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) { SourceProbe.UNKNOWN }
    }

    /** The system delete request API only addresses canonical MediaStore image items. */
    override fun canDelete(uri: String): Boolean = try { isCanonicalImageItem(uri.toUri()) }
    catch (error: CancellationException) { throw error }
    catch (error: Exception) { false }

    /**
     * Builds only, NEVER launches. Persist the token/leases BEFORE this call. The gate inside is
     * STRUCTURAL ONLY (2026-11-03, matches SourceDeletionGate): every selected canonical MediaStore
     * item is forwarded to the delete request — no deletion-time byte comparison against the import
     * evidence and no private-copy check; import evidence is retained but does not gate the request. Even with
     * that, Android provides no cross-app compare-and-delete/CAS lock: another app may mutate the URI
     * during the confirmation dialog. RESULT_OK alone does not mean MOVED.
     */
    fun buildDeleteRequest(
        request: SourceDeleteRequest,
        authorization: PersistedSourceDeleteAuthorizer,
    ): VaultResult<PendingIntent> = safely {
        val items = authorization.frozenItemsIfActive(request)?.toList() ?: throw NotValidated("persistent source-delete authorization missing")
        require(items.isNotEmpty() && items.size <= 2000 && request.token.isNotBlank())
        require(request.photoIds.size == request.photoIds.distinct().size) { "duplicate photo ID" }
        require(items.map { it.photoId }.toSet() == request.photoIds.toSet() && items.size == request.photoIds.size)
        require(items.map { it.sourceUri }.distinct().size == items.size) { "duplicate source URI" }
        require(items.all { isCanonicalImageItem(it.sourceUri.toUri()) }) { "noncanonical source URI" }
        if (SourceDeletionGate.check(items, this).any { it !is DeleteGate.MayRequest })
            throw NotValidated("source not deletable by MediaStore")
        if (authorization.frozenItemsIfActive(request) != items) throw NotValidated("source-delete authorization changed")
        MediaStore.createDeleteRequest(resolver, items.map { it.sourceUri.toUri() })
    }

    private fun hasLocationPermission() = ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED
    private fun open(uri: Uri): InputStream = resolver.openInputStream(uri) ?: throw java.io.IOException("SOURCE_STREAM_UNAVAILABLE")
    private fun digest(stream: InputStream): FileDigest {
        val sha = MessageDigest.getInstance("SHA-256"); var length = 0L; val bytes = ByteArray(64 * 1024)
        while (true) {
            if (Thread.currentThread().isInterrupted) throw CancellationException("source read cancelled")
            val count = stream.read(bytes)
            if (count < 0) break
            if (count == 0) continue
            sha.update(bytes, 0, count); length = Math.addExact(length, count.toLong())
        }
        return FileDigest(sha.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }, length)
    }
    private class NotValidated(message: String) : Exception(message)
    private inline fun <T> safely(block: () -> T): VaultResult<T> = try { VaultResult.Success(block()) }
    catch (error: CancellationException) { throw error }
    catch (error: NotValidated) { VaultResult.NeedsValidation(error.message ?: "source evidence not validated") }
    catch (error: SecurityException) { VaultResult.Rejected("media permission unavailable") }
    catch (error: IllegalArgumentException) { VaultResult.Rejected("invalid media request") }
    catch (error: Exception) { VaultResult.Failure("MEDIA_PROVIDER_OR_IO_FAILURE") }

    companion object {
        /** Strict item form only. Picker/redacted/document URI paths are never reverse-mapped to this form. */
        fun isCanonicalImageItem(uri: Uri): Boolean {
            if (uri.scheme != "content" || uri.authority != MediaStore.AUTHORITY || uri.query != null || uri.fragment != null) return false
            val path = uri.pathSegments
            return path.size == 4 && path[0].matches(Regex("[A-Za-z0-9_-]+")) && path[1] == "images" && path[2] == "media" &&
                path[3].toLongOrNull()?.let { it > 0 } == true
        }
    }
}
