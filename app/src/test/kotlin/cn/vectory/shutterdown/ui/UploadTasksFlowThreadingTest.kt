// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.os.Looper
import androidx.lifecycle.viewModelScope
import cn.vectory.shutterdown.core.SingleWriterUploadQueue
import cn.vectory.shutterdown.core.UploadHistoryEntry
import cn.vectory.shutterdown.core.UploadItem
import cn.vectory.shutterdown.core.UploadQueueStore
import java.time.Clock
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class UploadTasksFlowThreadingTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val mainThread get() = Looper.getMainLooper().thread

    @Before fun setMain() {
        assertSame(mainThread, Thread.currentThread())
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After fun resetMain() { Dispatchers.resetMain() }

    @Test fun `first jobs history and detail reads leave main and keep loading until the store responds`() {
        val store = RecordingStore(mainThread)
        val queue = SingleWriterUploadQueue(
            store = store,
            remoteFactory = { error("flow reads do not require a remote") },
            renderUploadJpeg = { _, _ -> error("flow reads do not render") },
            gestures = { false },
            clock = Clock.systemUTC(),
        )
        val vm = UploadViewModel(app, SessionViewModel(app), store, queue)

        runBlocking {
            try {
                assertEmptyAfterFirstReads(vm, whileLoading = {
                    for (probe in store.probes) {
                        assertNotSame(probe.label, mainThread, withTimeout(10_000) { probe.entered.await() })
                    }
                    assertNull(vm.jobsOrNull.value)
                    assertNull(vm.history.value)
                    assertSame(UploadJobDetailState.Loading, vm.jobDetail(MISSING_JOB).value)
                }, releaseReads = { store.release.countDown() })
            } finally {
                vm.viewModelScope.coroutineContext.job.cancelAndJoin()
            }
        }
    }

    @Test fun `factory subscriptions read an empty Room vault from main`() = runBlocking {
        val processJob = SupervisorJob()
        val processScope = CoroutineScope(processJob + Dispatchers.IO)
        openUploadTestRepository(app).use { repository ->
            val host = UploadQueueRuntime(
                runHost = UploadRunRuntime(processScope, startService = {}),
                hostScope = processScope,
            )
            val fixture = UploadHostFixture(app, repository, host)
            val vm = fixture.createViewModel(fixture.unlockedSession())
            val vmJob = vm.viewModelScope.coroutineContext.job
            try {
                assertEmptyAfterFirstReads(vm)
            } finally {
                fixture.clearViewModels()
                vmJob.join()
                processJob.cancelAndJoin()
            }
        }
    }

    private suspend fun assertEmptyAfterFirstReads(
        vm: UploadViewModel,
        whileLoading: suspend () -> Unit = {},
        releaseReads: () -> Unit = {},
    ) = withTimeout(20_000) {
        coroutineScope {
            val detail = vm.jobDetail(MISSING_JOB)
            assertNull(vm.jobsOrNull.value)
            assertNull(vm.history.value)
            assertSame(UploadJobDetailState.Loading, detail.value)

            val jobs = async(Dispatchers.Main.immediate) { firstFromMain(vm.jobsOrNull) { it != null } }
            val history = async(Dispatchers.Main.immediate) { firstFromMain(vm.history) { it != null } }
            val missing = async(Dispatchers.Main.immediate) { firstFromMain(detail) { it != UploadJobDetailState.Loading } }
            try {
                whileLoading()
            } finally {
                releaseReads()
            }
            assertEquals(emptyList<Any>(), jobs.await())
            assertEquals(emptyList<Any>(), history.await())
            assertSame(UploadJobDetailState.Missing, missing.await())
        }
    }

    private suspend fun <T> firstFromMain(flow: StateFlow<T>, loaded: (T) -> Boolean): T {
        assertSame(mainThread, Thread.currentThread())
        return flow.first(loaded)
    }

    private class RecordingStore(
        mainThread: Thread,
    ) : UploadQueueStore by UploadActionFixture.FixtureStore() {
        val release = CountDownLatch(1)
        private val jobs = ReadProbe("jobs first read", mainThread, release)
        private val history = ReadProbe("history first read", mainThread, release)
        private val detail = ReadProbe("detail first read", mainThread, release)
        val probes = listOf(jobs, history, detail)

        override fun jobUpdates() = flow<Unit> {}
        override fun jobIds(): List<String> {
            jobs.record()
            return emptyList()
        }

        override fun uploadHistory(): List<UploadHistoryEntry> {
            history.record()
            return emptyList()
        }

        override fun itemsOf(jobId: String): List<UploadItem> {
            detail.record()
            return emptyList()
        }

        override fun jobCreatedAt(jobId: String): Instant? = null
    }

    private class ReadProbe(val label: String, private val mainThread: Thread, private val release: CountDownLatch) {
        val entered = CompletableDeferred<Thread>()

        fun record() {
            val thread = Thread.currentThread()
            entered.complete(thread)
            if (thread !== mainThread) check(release.await(10, TimeUnit.SECONDS)) { "test did not release $label" }
        }
    }

    private companion object {
        const val MISSING_JOB = "missing"
    }
}
