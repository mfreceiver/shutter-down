// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.smb

import cn.vectory.shutterdown.core.ServerConfigRules.ConnLayer
import cn.vectory.shutterdown.core.ServerConfigRules.ConnLayerStatus
import cn.vectory.shutterdown.core.RemotePreviewState
import cn.vectory.shutterdown.core.TargetDriftIOException
import com.hierynomus.mserref.NtStatus
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.share.DiskShare
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SmbConnectionManagerTest {
    private val endpoint = SmbEndpoint("test.invalid", 445, "user", null, "share", "", SmbServerRevision("server", 1))
    private val password = charArrayOf('t', 'e', 's', 't')
    private val address = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    private class FakeSession : SmbAuthenticatedSession {
        val share = FakeSmbShareSession()
        val probes = AtomicInteger()
        val closes = AtomicInteger()
        @Volatile var healthy = true
        override fun isHealthy(): Boolean {
            probes.incrementAndGet()
            return healthy && closes.get() == 0
        }

        override fun diskShare(name: String): DiskShare = error("no SMBJ share in JVM fixture")
        override fun target(endpoint: SmbEndpoint): SmbShareSession = share.also { check(closes.get() == 0) }
        override fun close() { closes.incrementAndGet() }
    }

    private class Expiry(val delayMillis: Long, val run: () -> Unit) {
        @Volatile var cancelled = false
    }

    private inner class Fixture(
        resolve: (String) -> InetAddress = { address },
        beforeOpen: (SmbServerEndpoint) -> Unit = {},
    ) {
        val sessions = CopyOnWriteArrayList<FakeSession>()
        val expiries = CopyOnWriteArrayList<Expiry>()
        val manager = SmbConnectionManager(
            resolve = resolve,
            openSession = { server, _, _ -> beforeOpen(server); FakeSession().also(sessions::add) },
            schedule = { delay, fire ->
                val expiry = Expiry(delay, fire).also(expiries::add)
                val cancel: () -> Unit = { expiry.cancelled = true }
                cancel
            },
        )

        fun borrow(at: SmbEndpoint = endpoint) = manager.withShare(at, password) { it }
        fun drainTimers() = expiries.filterNot { it.cancelled }.forEach { it.run() }
    }

    @Test fun sequentialAndNestedBorrowersShareTheSessionAndLingerThirtySeconds() {
        val f = Fixture()
        f.manager.withShare(endpoint, password) { outer ->
            assertSame(outer, f.borrow(endpoint.copy(directory = "child")))
            assertTrue(f.expiries.isEmpty())
        }
        val originalIdle = f.expiries.single()
        assertEquals(30_000L, originalIdle.delayMillis)
        assertSame(f.sessions.single().share, f.borrow())
        assertTrue(originalIdle.cancelled)
        originalIdle.run() // The cancelled task may already have started.
        assertEquals(0, f.sessions.single().closes.get())
        assertEquals(2, f.sessions.single().probes.get())
        f.drainTimers()
        assertEquals(1, f.sessions.single().closes.get())
        assertNotSame(f.sessions.first().share, f.borrow())
        f.drainTimers()
        assertTrue(f.sessions.all { it.closes.get() == 1 })
    }

    @Test fun failedHealthCheckReplacesTheSessionBeforeDispatchingTheOperation() {
        val f = Fixture()
        val first = f.borrow()
        f.sessions.single().healthy = false
        assertNotSame(first, f.borrow())
        assertEquals(2, f.sessions.size)
        assertEquals(1, f.sessions.first().closes.get())
        assertEquals(0, f.sessions.last().probes.get())
        f.drainTimers()
        assertEquals(1, f.sessions.last().closes.get())
    }

    @Test fun onlyTransportAndStaleSessionErrorsDoomAConnectedEntry() {
        val f = Fixture()
        val original = f.borrow()
        val originalSession = f.sessions.single()
        assertThrows(Exception::class.java) {
            f.manager.withShare(endpoint, password) {
                throw originalSession.share.smbStatus(NtStatus.STATUS_ACCESS_DENIED)
            }
        }
        assertSame(original, f.borrow())
        assertThrows(Exception::class.java) {
            f.manager.withShare(endpoint, password) {
                throw originalSession.share.smbStatus(NtStatus.STATUS_USER_SESSION_DELETED)
            }
        }
        assertEquals(1, originalSession.closes.get())
        assertNotSame(original, f.borrow())
        f.drainTimers()
        assertEquals(1, f.sessions.last().closes.get())
    }

    @Test fun transportDoomAndStaleReleaseCanOnlyCloseTheOriginalEntry() {
        val f = Fixture()
        f.manager.withShare(endpoint, password) { original ->
            assertThrows(TransportException::class.java) {
                f.manager.withShare(endpoint, password) { throw TransportException("synthetic disconnect") }
            }
            assertNotSame(original, f.borrow())
            assertEquals(0, f.sessions.first().closes.get())
            assertEquals(0, f.sessions.last().closes.get())
        }
        assertSame(f.sessions.last().share, f.borrow())
        assertEquals(1, f.sessions.first().closes.get())
        assertEquals(0, f.sessions.last().closes.get())
        f.drainTimers()
        assertEquals(1, f.sessions.last().closes.get())
    }

    @Test fun versionAndServerIdentityDisambiguateLoginsAndEviction() {
        val f = Fixture()
        val newer = endpoint.copy(revision = SmbServerRevision("server", 2))
        val otherRow = endpoint.copy(revision = SmbServerRevision("another-server", 1))
        val oldShare = f.borrow()
        val newShare = f.borrow(newer)
        val otherShare = f.borrow(otherRow)
        assertNotSame(oldShare, newShare)
        assertNotSame(oldShare, otherShare)
        f.manager.evictServer("server", 1)
        assertThrows(TargetDriftIOException::class.java) { f.borrow() }
        assertEquals(1, f.sessions.first().closes.get())
        assertSame(newShare, f.borrow(newer))
        assertSame(otherShare, f.borrow(otherRow))
        f.manager.evictServer("server", 2)
        assertThrows(TargetDriftIOException::class.java) { f.borrow(newer) }
        assertSame(otherShare, f.borrow(otherRow))
        f.drainTimers()
        assertEquals(3, f.sessions.size)
        assertTrue(f.sessions.all { it.closes.get() == 1 })
    }

    @Test fun anEvictionDuringAuthenticationClosesThatSessionAndRejectsTheRetiredVersion() {
        val building = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val f = Fixture(beforeOpen = { server ->
            if (server.revision?.configVersion == 1L) {
                building.countDown()
                check(finish.await(5, SECONDS))
            }
        })
        val worker = Executors.newSingleThreadExecutor()
        try {
            val result = worker.submit {
                assertThrows(TargetDriftIOException::class.java) { f.borrow() }
            }
            assertTrue(building.await(5, SECONDS))
            f.manager.evictServer("server", 1)
            val fresh = f.borrow(endpoint.copy(revision = SmbServerRevision("server", 2)))
            finish.countDown()
            result.get(5, SECONDS)
            assertSame(f.sessions.first().share, fresh)
            assertEquals(0, f.sessions.first().closes.get())
            assertEquals(1, f.sessions.last().closes.get())
            f.drainTimers()
            assertEquals(1, f.sessions.first().closes.get())
        } finally {
            finish.countDown()
            worker.shutdownNow()
        }
    }

    @Test fun evictingDuringAnOperationClosesEachRevisionOnlyAfterItsOwnBorrowEnds() {
        val f = Fixture()
        val newer = endpoint.copy(revision = SmbServerRevision("server", 2))
        f.manager.withShare(endpoint, password) { original ->
            f.manager.evictServer("server", 1)
            assertThrows(TargetDriftIOException::class.java) { f.borrow() }
            f.manager.withShare(newer, password) { fresh ->
                assertNotSame(original, fresh)
                assertEquals(listOf(0, 0), f.sessions.map { it.closes.get() })
            }
            assertEquals(listOf(0, 0), f.sessions.map { it.closes.get() })
        }
        assertEquals(listOf(1, 0), f.sessions.map { it.closes.get() })
        assertSame(f.sessions.last().share, f.borrow(newer))
        f.drainTimers()
        assertEquals(listOf(1, 1), f.sessions.map { it.closes.get() })
    }

    @Test fun simultaneousAcquiresShareOneBuildAndASlowServerDoesNotBlockAnother() {
        val building = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val opens = AtomicInteger()
        val f = Fixture(beforeOpen = { server ->
            if (server.host == endpoint.host) {
                opens.incrementAndGet()
                building.countDown()
                check(finish.await(5, SECONDS))
            }
        })
        val workers = Executors.newFixedThreadPool(3)
        try {
            val first = workers.submit<SmbShareSession> { f.borrow() }
            assertTrue(building.await(5, SECONDS))
            val same = workers.submit<SmbShareSession> { f.borrow() }
            val fast = workers.submit<SmbShareSession> { f.borrow(endpoint.copy(host = "fast.invalid")) }
            val fastShare = fast.get(5, SECONDS)
            assertSame(f.sessions.single().share, fastShare)
            assertFalse(first.isDone)
            finish.countDown()
            assertSame(first.get(5, SECONDS), same.get(5, SECONDS))
            assertEquals(1, opens.get())
            f.drainTimers()
            assertTrue(f.sessions.all { it.closes.get() == 1 })
        } finally {
            finish.countDown()
            workers.shutdownNow()
        }
    }

    @Test fun serverLevelTestReauthenticatesAndDraftCannotReuseSavedCredentials() {
        val f = Fixture()
        val test = SmbConnectionTest(f.manager)
        val server = endpoint.serverEndpoint()
        val saved = f.borrow()
        val result = test.runServerLevel(server, password)
        assertTrue(result.authenticated)
        assertEquals(ConnLayerStatus.Pending, result.layers[ConnLayer.SHARE])
        assertEquals(ConnLayerStatus.Pending, result.layers[ConnLayer.PATH_RW])
        assertNotSame(saved, f.borrow())
        assertEquals(1, f.sessions.first().closes.get())
        val afterTest = f.sessions.last()
        assertTrue(test.runServerLevel(server.copy(revision = null), password).authenticated)
        assertEquals(3, f.sessions.size)
        assertEquals(1, f.sessions.last().closes.get())
        assertSame(afterTest.share, f.borrow())
        f.drainTimers()
        assertEquals(1, afterTest.closes.get())
    }

    @Test fun concurrentServerTestsAuthenticateTheirOwnCredentials() {
        val wrongPassword = charArrayOf('w', 'r', 'o', 'n', 'g')
        val goodAuthenticating = CountDownLatch(1)
        val badAuthenticating = CountDownLatch(1)
        val finishGood = CountDownLatch(1)
        val finishBad = CountDownLatch(1)
        val credentials = CopyOnWriteArrayList<String>()
        val warm = FakeSession()
        val manager = SmbConnectionManager(
            resolve = { address },
            openSession = { _, _, supplied ->
                credentials += supplied.concatToString()
                if (supplied.contentEquals(password)) {
                    goodAuthenticating.countDown()
                    check(finishGood.await(5, SECONDS))
                    warm
                } else {
                    check(supplied.contentEquals(wrongPassword))
                    badAuthenticating.countDown()
                    check(finishBad.await(5, SECONDS))
                    throw warm.share.smbStatus(NtStatus.STATUS_LOGON_FAILURE)
                }
            },
            schedule = { _, _ -> {} },
        )
        val workers = Executors.newFixedThreadPool(2)
        val server = endpoint.serverEndpoint()
        val tester = SmbConnectionTest(manager)
        try {
            val good = workers.submit<SmbConnectionTest.ServerLevelResult> { tester.runServerLevel(server, password) }
            assertTrue(goodAuthenticating.await(5, SECONDS))
            val bad = workers.submit<SmbConnectionTest.ServerLevelResult> { tester.runServerLevel(server, wrongPassword) }
            assertTrue(badAuthenticating.await(5, SECONDS))
            finishGood.countDown()
            assertTrue(good.get(5, SECONDS).authenticated)
            finishBad.countDown()
            assertFalse(bad.get(5, SECONDS).authenticated)
            assertSame(warm.share, manager.withShare(endpoint, password) { it })
            assertEquals(listOf("test", "wrong"), credentials.toList())
        } finally {
            finishGood.countDown()
            finishBad.countDown()
            workers.shutdownNow()
            manager.evictServer("server", 1)
        }
        assertEquals(1, warm.closes.get())
    }

    @Test fun savedServerTestCannotPublishAfterItsRevisionIsRetired() {
        val authenticating = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val f = Fixture(beforeOpen = {
            authenticating.countDown()
            check(finish.await(5, SECONDS))
        })
        val worker = Executors.newSingleThreadExecutor()
        try {
            val result = worker.submit<SmbConnectionTest.ServerLevelResult> {
                SmbConnectionTest(f.manager).runServerLevel(endpoint.serverEndpoint(), password)
            }
            assertTrue(authenticating.await(5, SECONDS))
            f.manager.evictServer("server", 1)
            finish.countDown()
            assertFalse(result.get(5, SECONDS).authenticated)
            assertEquals(1, f.sessions.single().closes.get())
            assertTrue(f.expiries.isEmpty())
        } finally {
            finish.countDown()
            worker.shutdownNow()
        }
    }

    @Test fun serverLevelTestResolvesAgainAndPublicAddressNeverUsesWarmSession() {
        var resolveCalls = 0
        var isPublic = false
        val f = Fixture(resolve = { host ->
            resolveCalls++
            val chosen = if (isPublic) InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8)) else address
            SmbPrivateAddressPolicy.checkAllPrivate(host, listOf(chosen))
        })
        f.borrow()
        isPublic = true
        val result = SmbConnectionTest(f.manager).runServerLevel(endpoint.serverEndpoint(), password)
        assertFalse(result.authenticated)
        assertTrue(result.message.orEmpty().contains("解析到公网地址"))
        assertEquals(ConnLayerStatus.Skipped, result.layers[ConnLayer.PATH_RW])
        assertEquals(2, resolveCalls)
        assertEquals(1, f.sessions.size)
        assertEquals(0, f.sessions.single().probes.get())
        f.drainTimers()
    }

    // ---- preview seam: read-only borrows degrade, never kill the collector ----

    @Test fun previewDegradesSessionBrokenFaultsToNotAvailableAndStillDoomsTheEntry() = runBlocking {
        val f = Fixture()
        val original = f.borrow()
        val originalSession = f.sessions.single()
        val stale = originalSession.share.smbStatus(NtStatus.STATUS_USER_SESSION_DELETED)
        assertEquals(RemotePreviewState.NotAvailable, f.manager.preview(endpoint, password) { throw stale })
        // The fault still doomed the broken entry: it is closed and the next borrow reconnects.
        assertEquals(1, originalSession.closes.get())
        val reconnected = f.borrow()
        assertNotSame(original, reconnected)
        val transport = TransportException("synthetic disconnect")
        assertEquals(RemotePreviewState.NotAvailable, f.manager.preview(endpoint, password) { throw transport })
        assertEquals(1, f.sessions.last().closes.get())
        f.drainTimers()
        assertEquals(2, f.sessions.size)
    }

    @Test fun previewDegradesPlainFaultsWithoutEvictingAHealthyEntry() = runBlocking {
        val f = Fixture()
        val original = f.borrow()
        val session = f.sessions.single()
        val denied = session.share.smbStatus(NtStatus.STATUS_ACCESS_DENIED)
        assertEquals(RemotePreviewState.NotAvailable, f.manager.preview(endpoint, password) { throw denied })
        assertEquals(0, session.closes.get())
        assertSame(original, f.borrow())
        f.drainTimers()
        assertEquals(1, session.closes.get())
    }

    @Test fun previewDegradesAuthAndResolveFailuresToNotAvailable() = runBlocking {
        val guest = SmbConnectionManager(
            resolve = { address },
            openSession = { _, _, _ -> throw SmbGuestSessionException() },
            schedule = { _, _ -> {} },
        )
        assertEquals(
            RemotePreviewState.NotAvailable,
            guest.preview(endpoint, password) { error("block must not run after a rejected login") },
        )
        val unreachable = SmbConnectionManager(
            resolve = { throw UnknownHostException("nas.invalid") },
            openSession = { _, _, _ -> error("no session without an address") },
            schedule = { _, _ -> {} },
        )
        assertEquals(
            RemotePreviewState.NotAvailable,
            unreachable.preview(endpoint, password) { error("block must not run without an address") },
        )
    }
}
