// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.storage

import android.system.Os
import android.system.OsConstants
import cn.vectory.shutterdown.core.*
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

internal enum class PrivateFileStep {
    TEMP_OPEN, TEMP_EMPTY_SYNC, TEMP_ENTRY_SYNC, TEMP_OWNERSHIP, TEMP_WRITE, TEMP_FULL_SYNC, TEMP_HASH,
    NEW_OPEN, NEW_EMPTY_SYNC, NEW_ENTRY_SYNC, NEW_OWNERSHIP, COPY_BYTES, NEW_FULL_SYNC, NEW_HASH, NEW_FINAL_SYNC,
}
internal class PrivateFileIOException(val step: PrivateFileStep, cause: Exception) : IOException(step.name, cause)

/** Only a committed DB pointer publishes bytes. EXCL files are never reopened for writing or replaced. */
internal open class PrivateVaultFiles(filesDir: File) : PrivateFilesPort {
    private val root = File(filesDir, "vault-v1").canonicalFile
    private val assets = File(root, "assets")
    private val staging = File(root, "staging")
    init {
        // Include filesDir's own new entry (synthetic test roots), root's entry in filesDir, and both child entries.
        ensureDurableDirectory(root.parentFile!!)
        ensureDurableDirectory(root)
        ensureDurableDirectory(assets)
        ensureDurableDirectory(staging)
    }
    private fun ensureDurableDirectory(dir: File) {
        if (!dir.exists()) {
            val parent = requireNotNull(dir.parentFile)
            ensureDurableDirectory(parent)
            if (!dir.mkdir() && !dir.isDirectory) throw IOException("private directory creation failed")
        }
        if (!dir.isDirectory) throw IOException("private path is not a directory")
        syncDirectory(dir)
        dir.parentFile?.let(::syncDirectory)
    }
    override fun newTempName(): String = "${UUID.randomUUID()}.tmp"
    fun assetFile(id: String): File { UUID.fromString(id); return checked(assets, id) }
    fun tempFile(name: String): File { require(name.endsWith(".tmp")); UUID.fromString(name.removeSuffix(".tmp")); return checked(staging, name) }
    private fun checked(parent: File, name: String): File = File(parent, name).also {
        require(it.canonicalFile.parentFile == parent.canonicalFile && it.name == name) { "unsafe private asset path" }
    }
    /** Test faults throw at a real operation boundary; production never bypasses that operation. */
    protected open fun beforeStep(step: PrivateFileStep) = Unit
    private inline fun <T> at(step: PrivateFileStep, block: () -> T): T = try {
        beforeStep(step); block()
    } catch (e: android.system.ErrnoException) { throw PrivateFileIOException(step, e) }
      catch (e: IOException) { throw PrivateFileIOException(step, e) }

    override fun writeAndSync(tempName: String, writer: (OutputStream) -> Unit, onCreated: () -> Unit): FileDigest {
        val file = tempFile(tempName)
        at(PrivateFileStep.TEMP_OPEN) { FileChannel.open(file.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS) }.use { channel ->
            at(PrivateFileStep.TEMP_EMPTY_SYNC) { channel.force(true) }
            at(PrivateFileStep.TEMP_ENTRY_SYNC) { syncDirectory(staging) }
            at(PrivateFileStep.TEMP_OWNERSHIP) { onCreated() }
            // Channel is the sole descriptor owner. The unbuffered stream is not independently closed/reopened.
            at(PrivateFileStep.TEMP_WRITE) { writer(Channels.newOutputStream(channel)) }
            at(PrivateFileStep.TEMP_FULL_SYNC) { channel.force(true) }
        }
        syncDirectory(staging)
        return at(PrivateFileStep.TEMP_HASH) { requireNotNull(digestFile(file)) }
    }
    override fun publishNoReplace(tempName: String, assetId: String, expected: FileDigest, onCreated: () -> Unit) {
        val from = tempFile(tempName); val to = assetFile(assetId)
        if (digestFile(from) != expected) throw IOException("staged bytes changed")
        at(PrivateFileStep.NEW_OPEN) { FileChannel.open(to.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS) }.use { channel ->
            at(PrivateFileStep.NEW_EMPTY_SYNC) { channel.force(true) }
            at(PrivateFileStep.NEW_ENTRY_SYNC) { syncDirectory(assets) }
            at(PrivateFileStep.NEW_OWNERSHIP) { onCreated() }
            at(PrivateFileStep.COPY_BYTES) {
                FileChannel.open(from.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { input ->
                    Channels.newInputStream(input).copyTo(Channels.newOutputStream(channel))
                }
            }
            at(PrivateFileStep.NEW_FULL_SYNC) { channel.force(true) }
        }
        at(PrivateFileStep.NEW_HASH) { if (digestFile(to) != expected) throw IOException("published bytes mismatch") }
        at(PrivateFileStep.NEW_FINAL_SYNC) { syncDirectory(assets) }
        // Temp remains owned and journaled until DB commit (or a proven uncommitted rollback).
    }
    // ---- M2 upload staging (noBackupFilesDir semantics: staging dir, never cache) ----
    fun uploadStageFile(name: String): File {
        require(name.startsWith("up-") && name.endsWith(".jpg")) { "upload stage names are up-<itemId>.jpg" }
        return checked(staging, name)
    }
    protected open fun writeUploadChunk(channel: FileChannel, buffer: ByteBuffer): Int = channel.write(buffer)

    fun writeUploadStage(name: String, bytes: ByteArray): FileDigest {
        val file = uploadStageFile(name)
        at(PrivateFileStep.TEMP_OPEN) { FileChannel.open(file.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS) }.use { channel ->
            at(PrivateFileStep.TEMP_WRITE) {
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) {
                    if (writeUploadChunk(channel, buffer) <= 0) throw IOException("upload stage write made no progress")
                }
            }
            at(PrivateFileStep.TEMP_FULL_SYNC) { channel.force(true) }
        }
        syncDirectory(staging)
        return at(PrivateFileStep.TEMP_HASH) {
            val expected = Digests.fingerprint(bytes)
            val actual = digestFile(file)
            if (actual != FileDigest(expected.sha256, expected.length)) throw IOException("upload stage content mismatch")
            requireNotNull(actual)
        }
    }
    fun recoverUploadStage(name: String, expected: FileDigest): Boolean {
        if (uploadStageDigest(name) != expected) return false
        FileChannel.open(uploadStageFile(name).toPath(), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
            .use { it.force(true) }
        syncDirectory(staging)
        return uploadStageDigest(name) == expected
    }

    fun uploadStageDigest(name: String): FileDigest? = uploadStageFile(name).let { if (it.isFile) digestFile(it) else null }
    fun uploadStageBytes(name: String): ByteArray? = uploadStageFile(name).let { if (it.isFile) it.readBytes() else null }
    fun deleteUploadStage(name: String) {
        val file = uploadStageFile(name)
        if (file.exists() && !file.delete()) throw IOException("upload stage cleanup failed")
        syncDirectory(staging)
    }

    override fun digestOf(name: String): FileDigest? = digestFile(if (name.endsWith(".tmp")) tempFile(name) else assetFile(name))
    fun digestFile(file: File): FileDigest? {
        if (!file.isFile) return null
        val hash = MessageDigest.getInstance("SHA-256"); var size = 0L
        FileChannel.open(file.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
            val input = Channels.newInputStream(channel); val bytes = ByteArray(64 * 1024)
            while (true) { val count = input.read(bytes); if (count < 0) break; if (count == 0) continue; hash.update(bytes, 0, count); size = Math.addExact(size, count.toLong()) }
        }
        return FileDigest(hash.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }, size)
    }
    /** Only explicit repository cleanup may call this, after durable ownership and logical-reference checks. */
    override fun deleteIfExists(name: String) {
        val file = if (name.endsWith(".tmp")) tempFile(name) else assetFile(name)
        if (file.exists() && !file.delete()) throw IOException("private asset cleanup failed")
        syncDirectory(file.parentFile!!)
    }
    // Host-JVM seam: android.system.Os does not exist on the local-unit-test classpath, so tests swap
    // this hook for a no-op instead of running real fsync. Production default below keeps the strict
    // POSIX durability path unchanged; the seam only redirects the syscall, never any caller-side check.
    internal companion object {
        internal var directorySyncer: (File) -> Unit = { dir -> osSyncDirectory(dir) }
        private fun osSyncDirectory(dir: File) {
            if (!dir.isDirectory) throw IOException("private directory missing")
            try {
                val fd = Os.open(dir.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
                try {
                    if (!OsConstants.S_ISDIR(Os.fstat(fd).st_mode)) throw IOException("private path is not a directory")
                    Os.fsync(fd)
                } finally { Os.close(fd) } // Exactly one descriptor owner; never wrapped in FileOutputStream.
            } catch (e: android.system.ErrnoException) { throw IOException("private directory sync failed", e) }
        }
    }
    private fun syncDirectory(dir: File) {
        directorySyncer(dir)
    }
}
