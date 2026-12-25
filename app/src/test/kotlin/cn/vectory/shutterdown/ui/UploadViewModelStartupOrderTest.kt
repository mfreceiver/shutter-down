// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.app.Application
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import cn.vectory.shutterdown.core.ItemState
import cn.vectory.shutterdown.core.ReceiptSweepReport
import cn.vectory.shutterdown.core.RemoteTargetPort
import cn.vectory.shutterdown.core.SingleWriterUploadQueue
import cn.vectory.shutterdown.core.TargetSnapshot
import cn.vectory.shutterdown.core.UploadItem
import cn.vectory.shutterdown.core.UploadQueueStore
import cn.vectory.shutterdown.core.VaultResult
import cn.vectory.shutterdown.storage.VaultRepository
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class UploadViewModelStartupOrderTest {
    @Test fun `factory attaches the live session before recovery runs during construction`() = runTest {
        lateinit var fixture: UploadHostFixture
        lateinit var session: SessionViewModel
        var recoveringQueue: SingleWriterUploadQueue? = null
        val rows = UploadActionFixture.FixtureStore()
        val interrupted = rows.save(UploadItem(
            "interrupted", "photo", 1, rows.target, "photo.jpg", "photo.jpg",
            staged = null, state = ItemState.TRANSFERRING, attempt = 1,
        ))
        val store = StartupStore(rows = rows)

        withUploadHost(store, eagerRecovery = true, recover = { queue ->
            assertTrue(fixture.host.gestures.isCurrent(requireNotNull(session.gestureOrNull())))
            recoveringQueue = queue
            queue.resumeAll()
        }) {
            fixture = this
            session = unlockedSession()
            assertSame(Looper.getMainLooper().thread, Thread.currentThread())
            val vm = createViewModel(session)

            assertSame("factory construction must trigger recovery on its attached queue", vm.queue, recoveringQueue)
            assertEquals(1, store.sweeps)
            assertEquals(ItemState.RECONCILIATION_REQUIRED, rows.load(interrupted.id).state)
            assertSame(vm.queue, createViewModel(unlockedSession()).queue)
            assertEquals(1, store.sweeps)
        }
    }

    @Test fun `a failed receipt sweep can be retried by the next factory creation`() = runTest {
        val store = StartupStore(failFirstSweep = true)

        withUploadHost(store) {
            val first = createViewModel(unlockedSession())
            runCurrent()
            assertEquals(1, store.sweeps)

            val second = createViewModel(unlockedSession())
            runCurrent()
            assertSame(first.queue, second.queue)
            assertEquals(2, store.sweeps)

            createViewModel(unlockedSession())
            runCurrent()
            assertEquals(2, store.sweeps)
        }
    }

    @Test fun `a run defers recovery until completion and the next run waits for that recovery`() = runTest {
        val store = StartupStore()
        val finishFirstRun = CompletableDeferred<Unit>()
        val finishRecovery = CompletableDeferred<Unit>()
        var recoveryAttempts = 0
        var nextRunStarted = false

        withUploadHost(store, recover = { queue ->
            recoveryAttempts++
            finishRecovery.await()
            queue.resumeAll()
        }) {
            assertTrue(host.runHost.launchRun(app, 0) {
                finishFirstRun.await()
                UploadRunFeedback("first")
            })
            createViewModel(unlockedSession())
            createViewModel(unlockedSession())
            runCurrent()
            assertEquals(0, recoveryAttempts)

            finishFirstRun.complete(Unit)
            runCurrent()
            assertEquals(1, recoveryAttempts)
            assertTrue(host.runHost.launchRun(app, 0) {
                nextRunStarted = true
                UploadRunFeedback("second")
            })
            runCurrent()
            assertFalse(nextRunStarted)

            finishRecovery.complete(Unit)
            runCurrent()
            assertTrue(nextRunStarted)
            assertEquals(1, store.sweeps)
        }
    }

    @Test fun `concurrent requests claim a pending recovery once`() = runTest {
        val store = StartupStore()
        withUploadHost(store) {
            host.attach(app, unlockedSession(), repository).use {
                withContext(Dispatchers.Default) {
                    coroutineScope {
                        val start = CompletableDeferred<Unit>()
                        repeat(16) {
                            launch(start = CoroutineStart.UNDISPATCHED) {
                                start.await()
                                host.startupRecover()
                            }
                        }
                        start.complete(Unit)
                    }
                }
                runCurrent()
                assertEquals(1, store.sweeps)
            }
        }
    }

    private class StartupStore(
        private val failFirstSweep: Boolean = false,
        rows: UploadQueueStore = UploadActionFixture.FixtureStore(),
    ) : UploadQueueStore by rows {
        var sweeps = 0
            private set

        override fun sweepUnarchivedReceipts(): ReceiptSweepReport {
            sweeps++
            if (failFirstSweep && sweeps == 1) error("receipt sweep unavailable")
            return ReceiptSweepReport(archived = 0, pending = 0)
        }
    }
}

/** Owns the same repository/host/VM lifetimes as the app, with an isolated process scope per test. */
internal class UploadHostFixture(
    val app: Application,
    val repository: VaultRepository,
    val host: UploadQueueRuntime,
) {
    private val viewModels = mutableListOf<ViewModelStore>()

    fun unlockedSession() = SessionViewModel(app).apply {
        lockContract.onConfigLoaded(true)
        foreground()
        onAuthResult(true)
    }

    fun createViewModel(session: SessionViewModel, store: ViewModelStore = ViewModelStore()): UploadViewModel {
        viewModels += store
        return ViewModelProvider(store, UploadViewModel.factory(app, session, repository, host))[UploadViewModel::class.java]
    }

    fun clearViewModels() = viewModels.forEach(ViewModelStore::clear)
}

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun TestScope.withUploadHost(
    store: UploadQueueStore,
    eagerRecovery: Boolean = false,
    remote: ((TargetSnapshot) -> RemoteTargetPort)? = null,
    recover: suspend (SingleWriterUploadQueue) -> VaultResult<Unit> = SingleWriterUploadQueue::resumeAll,
    test: suspend UploadHostFixture.() -> Unit,
) {
    val dispatcher = StandardTestDispatcher(testScheduler)
    val scopeJob = SupervisorJob()
    val scope = CoroutineScope(scopeJob + dispatcher)
    val app = RuntimeEnvironment.getApplication()
    Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
    try {
        openUploadTestRepository(app).use { repository ->
            val host = UploadQueueRuntime(
                runHost = UploadRunRuntime(scope, startService = {}),
                hostScope = scope,
                ioDispatcher = if (eagerRecovery) Dispatchers.Main.immediate else dispatcher,
                storeFor = { store },
                remoteOverride = remote,
                startupRecoverHook = recover,
            )
            val fixture = UploadHostFixture(app, repository, host)
            try {
                fixture.test()
            } finally {
                fixture.clearViewModels()
                scopeJob.cancelAndJoin()
            }
        }
    } finally {
        Dispatchers.resetMain()
    }
}

internal fun openUploadTestRepository(app: Application): VaultRepository {
    // Robolectric's ShadowLinux cannot open directories. Use the host fsync during vault creation.
    val syncer = Class.forName("cn.vectory.shutterdown.storage.PrivateVaultFiles")
        .getDeclaredField("directorySyncer").apply { isAccessible = true }
    val previous = syncer.get(null)
    val hostSync: (File) -> Unit = { dir ->
        FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
    }
    syncer.set(null, hostSync)
    try {
        return VaultRepository(app)
    } finally {
        syncer.set(null, previous)
    }
}
