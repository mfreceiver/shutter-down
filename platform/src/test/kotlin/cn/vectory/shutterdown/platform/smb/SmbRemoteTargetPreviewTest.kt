// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.smb

import cn.vectory.shutterdown.core.RemoteIdentity
import cn.vectory.shutterdown.core.RemotePreviewState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * remotePreview seam semantics on the JVM fake session. The BitmapFactory downsample itself needs
 * Android graphics and cannot run on the host JVM — its absence degrades to NotAvailable, which is
 * exactly what the decode-failure path asserts here. Cancellation, identity-mismatch and absence
 * semantics ARE host-verifiable.
 */
class SmbRemoteTargetPreviewTest {

    private val name = "2026-01-01 000000-1.jpg"
    private val content = "someone-else".toByteArray()

    private fun target(session: SmbShareSession) =
        SmbRemoteTarget(session, stagedBytes = { ByteArray(0) }, verifiedCapabilities = SmbRemoteTarget.SUPPORTED_CAPABILITIES)

    @Test fun `identity mismatch reports NotAvailable without showing foreign bytes`() = runBlocking {
        val session = ChunkedSession(name, content)
        val target = target(session)
        val stale = requireNotNull(target.identity(name)).copy(fileId = "another-object")
        assertEquals(RemotePreviewState.NotAvailable, target.readPreview(name, stale, maxBytes = 1L * 1024 * 1024))
        assertEquals("no content read may happen on a mismatch", 0, session.readCount)
    }

    @Test fun `same file id with a changed version returns NotAvailable without reading bytes`() = runBlocking {
        val session = ChunkedSession(name, content)
        val target = target(session)
        val snapshot = requireNotNull(target.identity(name)).copy(sizeBytes = null, lastWriteEpochMs = null)
        session.files[name] = "changed-file".toByteArray() to 1000L
        val changed = requireNotNull(target.identity(name))
        assertEquals(snapshot.fileId, changed.fileId)
        assertEquals(content.size.toLong(), changed.sizeBytes)
        assertEquals(RemotePreviewState.NotAvailable, target.readPreview(name, snapshot, maxBytes = 1024))
        assertEquals(0, session.readCount)
    }

    @Test fun `absent file reports NotAvailable`() = runBlocking {
        val session = ChunkedSession("other.jpg", content)
        val target = target(session)
        assertEquals(RemotePreviewState.NotAvailable, target.readPreview(name, RemoteIdentity("fid", "v"), maxBytes = 1024))
    }

    @Test fun `JVM host without graphics degrades decode failure to NotAvailable instead of crashing`() = runBlocking {
        val session = ChunkedSession(name, content)
        val target = target(session)
        val identity = requireNotNull(target.identity(name)).copy(sizeBytes = null, lastWriteEpochMs = null)
        val state = target.readPreview(name, identity, maxBytes = 32L * 1024 * 1024)
        // On a host JVM BitmapFactory is unavailable → decode failure → NotAvailable (never a crash,
        // never stale bytes). On-device this path returns Available (≤1024px) and is user-verified.
        assertTrue(state is RemotePreviewState.NotAvailable)
        assertTrue("a matching legacy snapshot still reads content", session.readCount > 0)
    }

    @Test fun `collector cancellation aborts the blocking read at a chunk checkpoint`() = runBlocking {
        val session = ChunkedSession(name, content, chunkDelayMs = 500)
        val target = target(session)
        val identity = requireNotNull(target.identity(name))
        var thrown: Throwable? = null
        val job = launch(Dispatchers.IO) {
            try {
                target.readPreview(name, identity, maxBytes = 32L * 1024 * 1024)
            } catch (e: CancellationException) {
                thrown = e
            }
        }
        withTimeout(5_000) { session.firstChunkLatch.await() }
        job.cancelAndJoin()
        assertTrue("cancellation must propagate as CancellationException", thrown is CancellationException)
        assertTrue("read must abort before the whole file is streamed (chunks read: ${session.readCount})", session.readCount < 3)
    }

    /** Fake session whose chunked read is slow and observable: host-side stand-in for DiskShareSession streaming. */
    private class ChunkedSession(name: String, bytes: ByteArray, private val chunkDelayMs: Long = 0) : SmbShareSession {
        override val volumeSerialNumber = 0x1234_5678L
        val indexNumbers = LinkedHashMap<String, Long>()
        val files = LinkedHashMap<String, Pair<ByteArray, Long>>() // bytes to lwtMs
        val firstChunkLatch = CountDownLatch(1)
        var readCount = 0
            private set

        init { seed(name, bytes) }

        fun seed(name: String, bytes: ByteArray) {
            files[name] = bytes to 0L
            indexNumbers[name] = indexNumbers.size.toLong() + 0x1000
        }

        override fun <T> useOpen(name: String, purpose: SmbOpenPurpose, block: (SmbOpenHandle) -> T): T {
            SmbNames.checkComponent(name)
            if (purpose == SmbOpenPurpose.CREATE_EXCLUSIVE && name in files)
                throw IllegalStateException("collision")
            val entry = files[name] ?: throw FakeSmbShareSession().smbStatus(
                com.hierynomus.mserref.NtStatus.STATUS_OBJECT_NAME_NOT_FOUND,
            )
            return block(object : SmbOpenHandle {
                override fun writeAll(bytes: ByteArray, onProgress: (Double) -> Unit) {
                    files[name] = bytes.copyOf() to 0L
                    if (bytes.isNotEmpty()) onProgress(1.0)
                }
                override fun flush() {}
                override fun queryObjectIdentity() =
                    SmbObjectIdentity(indexNumbers.getValue(name), entry.first.size.toLong(), entry.second)
                override fun readAll(): ByteArray = entry.first.copyOf()
                override fun readAll(maxBytes: Long, checkpoint: (Long) -> Unit): ByteArray {
                    val out = java.io.ByteArrayOutputStream()
                    var cumulative = 0L
                    val chunk = 4
                    var i = 0
                    while (i < entry.first.size) {
                        if (chunkDelayMs > 0 && cumulative > 0L) Thread.sleep(chunkDelayMs)
                        val n = minOf(chunk, entry.first.size - i)
                        out.write(entry.first, i, n); i += n; cumulative += n
                        readCount++
                        firstChunkLatch.countDown()
                        checkpoint(cumulative) // must throw CancellationException once the collector is gone
                    }
                    if (cumulative > maxBytes) throw java.io.IOException("preview size cap exceeded")
                    return out.toByteArray()
                }
                override fun renameNoReplace(newName: String) { TODO("not needed") }
                override fun renameReplace(newName: String) { TODO("not needed") }
                override fun markDeleteOnClose() { TODO("not needed") }
                override fun close() {}
            })
        }

        override fun close() {}
    }
}
