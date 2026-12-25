// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.media

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import android.util.Size
import androidx.core.content.ContextCompat
import cn.vectory.shutterdown.core.SourceAccess
import cn.vectory.shutterdown.core.VaultResult
import java.util.concurrent.CancellationException

/** One read-only MediaStore image row; no bytes are touched by the query itself. */
data class MediaImageEntry(
    val mediaId: Long,
    val bucketId: Long,
    val bucketName: String,
    val displayName: String,
    val dateTakenMs: Long?,
)

/**
 * Minimal READ-ONLY MediaStore browsing port for the S3a source browser
 * (G3/S3a). This class never writes to MediaStore and never builds delete requests; deletion keeps going
 * through AndroidMediaSource. Errors are classified with the same scheme as AndroidMediaSource.safely:
 * SecurityException -> Rejected, IllegalArgumentException -> Rejected, everything else ->
 * Failure("MEDIA_PROVIDER_OR_IO_FAILURE"). The query itself stays uninstrumented until device runs are
 * re-authorized; only JVM-testable logic around it is verified here.
 */
class MediaStoreImageBrowser(context: Context) {
    private val app = context.applicationContext
    private val resolver: ContentResolver = app.contentResolver

    /** FULL needs READ_MEDIA_IMAGES; a partial grant (Android 14+) is PARTIAL; anything else is DENIED. */
    fun access(): SourceAccess {
        fun granted(permission: String) =
            ContextCompat.checkSelfPermission(app, permission) == PackageManager.PERMISSION_GRANTED
        return when {
            granted(Manifest.permission.READ_MEDIA_IMAGES) -> SourceAccess.FULL
            granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) -> SourceAccess.PARTIAL
            else -> SourceAccess.DENIED
        }
    }

    /**
     * Lists all externally visible images (the partial-access view only returns user-selected items).
     * Blocking I/O: call from an IO dispatcher. A null cursor is treated as failure, never as "empty".
     */
    fun queryImages(): VaultResult<List<MediaImageEntry>> = safely {
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.BUCKET_ID,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_TAKEN,
        )
        val entries = ArrayList<MediaImageEntry>()
        resolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            "${MediaStore.Images.Media.DATE_TAKEN} DESC",
        )?.use { cursor ->
                val idIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val bucketIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_ID)
                val bucketNameIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val takenIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idIndex)
                    if (id <= 0) continue
                    entries += MediaImageEntry(
                        mediaId = id,
                        bucketId = cursor.getLong(bucketIndex),
                        bucketName = if (bucketNameIndex >= 0 && !cursor.isNull(bucketNameIndex))
                            cursor.getString(bucketNameIndex) else "",
                        displayName = if (nameIndex >= 0 && !cursor.isNull(nameIndex))
                            cursor.getString(nameIndex) else id.toString(),
                        dateTakenMs = if (takenIndex >= 0 && !cursor.isNull(takenIndex))
                            cursor.getLong(takenIndex).takeIf { it > 0 } else null,
                    )
                }
            } ?: throw java.io.IOException("media query returned no cursor")
        entries
    }

    /**
     * Thumbnail via ContentResolver.loadThumbnail (S3a rule: thumbnails never decode the original bytes
     * through our own pipeline). Blocking I/O: call from an IO dispatcher.
     */
    fun loadThumbnail(uri: Uri, sizePx: Int): VaultResult<Bitmap> = safely {
        resolver.loadThumbnail(uri, Size(sizePx, sizePx), null)
    }

    private inline fun <T> safely(block: () -> T): VaultResult<T> = try {
        VaultResult.Success(block())
    } catch (error: CancellationException) {
        throw error
    } catch (error: SecurityException) {
        VaultResult.Rejected("media permission unavailable")
    } catch (error: IllegalArgumentException) {
        VaultResult.Rejected("invalid media request")
    } catch (error: Exception) {
        VaultResult.Failure("MEDIA_PROVIDER_OR_IO_FAILURE")
    }

    companion object {
        /** Canonical per-item form; only these URIs can ever carry MEDIASTORE_ORIGINAL_VERIFIED evidence. */
        fun canonicalImageUri(mediaId: Long): Uri =
            ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId)
    }
}
