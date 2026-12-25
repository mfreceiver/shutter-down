// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.app.Application
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.shutterdown.core.ImportRequest
import cn.vectory.shutterdown.core.ImportedInspection
import cn.vectory.shutterdown.core.OpDebugLog
import cn.vectory.shutterdown.core.Photo
import cn.vectory.shutterdown.core.PrivateAssetInspector
import cn.vectory.shutterdown.core.RawCaptureTags
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.ServerConfigRules
import cn.vectory.shutterdown.core.SingleWriterUploadQueue
import cn.vectory.shutterdown.core.Target
import cn.vectory.shutterdown.core.UiLock
import cn.vectory.shutterdown.core.UnlockedUserGesture
import cn.vectory.shutterdown.core.VaultResult
import cn.vectory.shutterdown.platform.smb.SmbConnectionTest
import cn.vectory.shutterdown.storage.VaultRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.Field
import java.net.InetAddress
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.time.Clock
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
class LibraryAndSettingsVmIntegrationTest : RoomVmTest() {
    @Test fun `startup cleanup waits for unlock and runs once across library owners`() = runBlocking {
        val session = SessionViewModel(app)
        session.setLockEnabled(true)
        session.foreground()
        assertEquals(UiLock.LOCKED, session.lockUi.value)
        val cleanupRan = AtomicBoolean()
        val clock = CleanupClockStore(app)
        val library = track(LibraryViewModel(app, session, repository, cleanupRan))
        awaitState("library ready while locked") { library.ui.value.startup == StartupState.Ready }
        assertFalse(cleanupRan.get())
        assertNull(clock.load())

        session.onAuthAvailability(true)
        session.onAuthResult(true)
        assertEquals(UiLock.UNLOCKED, session.lockUi.value)
        awaitState("real repository cleanup finishes") {
            OpDebugLog.snapshot().any { it.endsWith("已触发启动清理") }
        }
        assertTrue(cleanupRan.get())

        val witness = ClockObservation(Instant.EPOCH, 0, "test witness")
        clock.store(witness)
        session.background()
        session.foreground()
        session.onAuthResult(true)
        val recreated = track(LibraryViewModel(app, session, repository, cleanupRan))
        awaitState("recreated library ready") { recreated.ui.value.startup == StartupState.Ready }
        assertEquals(witness, clock.load())
        assertEquals(1, OpDebugLog.snapshot().count { it.endsWith("已触发启动清理") })
    }

    @Test fun `eligible subset enqueues once and success survives relock until consumed`() = runBlocking {
        val session = SessionViewModel(app).apply {
            lockContract.onConfigLoaded(true)
            foreground()
            onAuthResult(true)
        }
        val photo = importPhoto("subset")
        val server = (repository.saveServer(Server("srv", "NAS", "nas.local", username = "u")) as VaultResult.Success).value
        val target = Target("target", server.id, "photos", "2026", "Photos")
        assertTrue(repository.saveTarget(target) is VaultResult.Success)
        val queue = SingleWriterUploadQueue(repository.uploadStore,
            remoteFactory = { error("no SMB during send") },
            renderUploadJpeg = { _, _ -> error("no rendering during send") },
            gestures = session.gestureValidator, clock = Clock.systemUTC())
        val vm = track(UploadViewModel(app, session, repository.uploadStore, queue))
        val ids = setOf(photo.id)
        vm.openSend(ids + "skipped")
        vm.submitSend(setOf("outside"), target.id, target.label)
        assertNull(vm.sendSession.value?.submittingTargetId)
        vm.submitSend(ids, "missing-target", "Missing")
        awaitState("invalid target rejected") { vm.sendSession.value?.error != null }
        assertEquals(emptyList<String>(), withContext(Dispatchers.IO) { repository.uploadStore.jobIds() })
        repeat(2) { vm.submitSend(ids, target.id, target.label) }
        awaitState("send completed") { vm.sendSession.value?.success != null }
        session.background()
        session.foreground()
        session.onAuthResult(true)
        vm.dismissSend()
        vm.openSend(setOf("new"))
        assertEquals(SendSuccess(ids, target.label), vm.sendSession.value?.success)
        val queuedIds = withContext(Dispatchers.IO) {
            val jobId = repository.uploadStore.jobIds().single()
            repository.uploadStore.itemsOf(jobId).map { it.photoId }
        }
        assertEquals(listOf(photo.id), queuedIds)
        assertEquals(listOf(target.id), vm.recentTargetIds)
        vm.consumeSendSuccess()
        assertNull(vm.sendSession.value)
    }

    @Test fun `library loads the Room flow and tracks queue membership and deletion`() = runBlocking {
        val library = track(LibraryViewModel(app, SessionViewModel(app), repository, AtomicBoolean()))
        assertNull(library.photos.value)
        val collector = launch { library.photos.collect() }
        try {
            awaitState("empty gallery loaded") { library.photos.value == emptyList<Photo>() }
            val photo = importPhoto("library")
            awaitState("import visible in gallery") { library.photos.value?.singleOrNull()?.id == photo.id }
            assertTrue(library.ui.value.pendingSendIds.isEmpty())
            assertTrue(library.ui.value.pendingTargets.isEmpty())

            val server = (repository.saveServer(Server("srv", "NAS", "nas.local", username = "u")) as VaultResult.Success).value
            val target = Target("target", server.id, "photos", "2026", "Photos")
            assertTrue(repository.saveTarget(target) is VaultResult.Success)
            val gesture = UnlockedUserGesture(0, Instant.EPOCH)
            val queue = SingleWriterUploadQueue(repository.uploadStore,
                remoteFactory = { error("enqueue and unsend require no SMB") },
                renderUploadJpeg = { _, _ -> error("enqueue and unsend require no rendering") },
                gestures = { true }, clock = Clock.systemUTC())
            assertTrue(withContext(Dispatchers.IO) { queue.createJob(listOf(photo.id), target.id, gesture) } is VaultResult.Success)
            awaitState("queue grouping visible") {
                library.ui.value.pendingSendIds == setOf(photo.id) && photo.id in library.ui.value.pendingTargets
            }
            val pending = library.ui.value.pendingTargets.getValue(photo.id)
            assertEquals("NAS", pending.label)
            assertEquals("srv|photos|2026|v${server.configVersion}|nas.local|445", pending.key)

            assertTrue(withContext(Dispatchers.IO) { queue.unsend(listOf(photo.id), gesture) } is VaultResult.Success)
            awaitState("photo returned to ordinary gallery") {
                library.ui.value.startup == StartupState.Ready && !library.ui.value.busy &&
                    library.ui.value.pendingSendIds.isEmpty() && library.ui.value.pendingTargets.isEmpty()
            }
            var deleted = false
            library.hardDelete(photo.id, photo.revision) { deleted = true }
            awaitState("delete callback and gallery refresh") { deleted && library.photos.value == emptyList<Photo>() }
            assertEquals("已删除", library.ui.value.message)
            assertNull(library.ui.value.error)
            assertFalse(photo.original.file.exists())
        } finally {
            collector.cancel()
        }
    }

    @Test fun `editing a server draft discards the old probe outcome when it arrives last`() = runBlocking {
        val oldProbeStarted = CompletableDeferred<Unit>()
        val finishOldProbe = CompletableDeferred<Unit>()
        val probe = SettingsProbe(
            resolveHost = { listOf(InetAddress.getByAddress(byteArrayOf(10, 0, 0, 2))) },
            runServerLevel = { endpoint, _ ->
                val status = if (endpoint.host == "old.local") {
                    oldProbeStarted.complete(Unit)
                    finishOldProbe.await()
                    ServerConfigRules.ConnLayerStatus.Ok
                } else ServerConfigRules.ConnLayerStatus.Failed("new draft denied")
                SmbConnectionTest.ServerLevelResult(mapOf(ServerConfigRules.ConnLayer.NETWORK_AUTH to status))
            },
        )
        val server = (repository.saveServer(Server("srv", "NAS", "old.local", username = "u")) as VaultResult.Success).value
        val settings = track(SettingsViewModel(app, repository, probe))
        settings.testServerDraft(server, server.host, server.username, "old-test".toCharArray())
        awaitState("old connection probe in flight") { oldProbeStarted.isCompleted }
        assertTrue(settings.serverTest.value.running)

        settings.clearServerTest()
        assertEquals(SettingsViewModel.ServerTestState(), settings.serverTest.value)
        settings.testServerDraft(server, "new.local", server.username, "new-test".toCharArray())
        awaitState("new draft failure published") { settings.serverTest.value.passed == false }
        val newResult = settings.serverTest.value
        finishOldProbe.complete(Unit)
        awaitState("both connection probes finished") { !settings.ui.value.busy }
        assertEquals(newResult, settings.serverTest.value)
        assertNull(repository.serverById(server.id)?.connTestedVersion)
    }

    @Test fun `saving a nickname preserves the test stamp and saving a new endpoint requires a retest`() = runBlocking {
        val initial = (repository.saveServer(Server("srv", "NAS", "old.local", username = "u")) as VaultResult.Success).value
        repository.markServerTested(initial.id)
        val settings = track(SettingsViewModel(app, repository, SettingsProbe()))
        var saves = 0
        settings.saveServer(initial, "Renamed NAS", initial.host, initial.username, null, "", requireExisting = true) { saves++ }
        awaitState("nickname save completes") { saves == 1 && !settings.ui.value.busy }
        val renamed = requireNotNull(repository.serverById(initial.id))
        assertEquals("Renamed NAS", renamed.displayName)
        assertEquals(initial.configVersion, renamed.configVersion)
        assertEquals(initial.configVersion, renamed.connTestedVersion)

        settings.saveServer(renamed, renamed.displayName, "new.local:446", renamed.username, null, "", requireExisting = true) { saves++ }
        awaitState("endpoint save completes") { saves == 2 && !settings.ui.value.busy }
        val updated = requireNotNull(repository.serverById(initial.id))
        assertEquals("new.local", updated.host)
        assertEquals(446, updated.port)
        assertEquals(initial.configVersion + 1, updated.configVersion)
        assertEquals(initial.configVersion, updated.connTestedVersion)
        assertNull(settings.ui.value.error)
    }
}

abstract class RoomVmTest {
    protected lateinit var app: Application
    protected lateinit var repository: VaultRepository
    private val owners = mutableListOf<ViewModel>()
    private lateinit var syncerField: Field
    private lateinit var originalSyncer: Any

    protected val inspector = PrivateAssetInspector {
        ImportedInspection("image/jpeg", 40, 30, 1, RawCaptureTags("2026:01:01 10:00:00", null, null))
    }

    @Before fun openRoom() {
        app = RuntimeEnvironment.getApplication()
        OpDebugLog.clear()
        // Reuse storage's host syscall seam across the module boundary and still sync on the host filesystem.
        syncerField = Class.forName("cn.vectory.shutterdown.storage.PrivateVaultFiles")
            .getDeclaredField("directorySyncer").apply { isAccessible = true }
        originalSyncer = requireNotNull(syncerField.get(null))
        val hostSyncer: (File) -> Unit = { dir -> FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) } }
        syncerField.set(null, hostSyncer)
        repository = VaultRepository(app)
    }

    @After fun closeRoom() {
        owners.forEach { it.viewModelScope.cancel() }
        shadowOf(Looper.getMainLooper()).idle()
        if (::repository.isInitialized) repository.close()
        if (::originalSyncer.isInitialized) syncerField.set(null, originalSyncer)
        OpDebugLog.clear()
    }

    protected fun <T : ViewModel> track(vm: T): T = vm.also { owners.add(it) }

    protected fun request(uri: String, name: String) = ImportRequest(uri, "$name.jpg", "image/jpeg",
        openStream = { name.byteInputStream() })

    protected suspend fun importPhoto(name: String, uri: String = "content://fixture/$name"): Photo =
        (repository.importCopy(request(uri, name), inspector) as VaultResult.Success).value

    protected suspend fun awaitState(description: String, condition: suspend () -> Boolean) {
        val looper = shadowOf(Looper.getMainLooper())
        try {
            withTimeout(10_000) {
                while (true) {
                    looper.idle()
                    if (condition()) break
                    delay(5)
                }
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("Timed out waiting for $description", e)
        }
    }
}
