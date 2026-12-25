// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.viewModelScope
import cn.vectory.shutterdown.core.ImportRequest
import cn.vectory.shutterdown.core.ImportRowStage
import cn.vectory.shutterdown.core.ImportSummary
import cn.vectory.shutterdown.core.LeaseKind
import cn.vectory.shutterdown.core.SourceAccess
import cn.vectory.shutterdown.core.SourceDeleteState
import cn.vectory.shutterdown.core.SourcePort
import cn.vectory.shutterdown.core.SourceProbe
import cn.vectory.shutterdown.core.VaultResult
import cn.vectory.shutterdown.platform.media.MediaImageEntry
import cn.vectory.shutterdown.platform.media.MediaStoreImageBrowser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
class ImportAndSourceDeleteVmTest : RoomVmTest() {
    @Test fun `import confirms and finishes and leaving browsing discards unsubmitted picks`() = runBlocking {
        val vm = importVm()
        loadAlbum(vm)
        vm.toggle(1)
        vm.leaveBrowsing()
        assertTrue(vm.sourceUi.value.selectedIds.isEmpty())
        assertNull(vm.confirmImport())

        vm.toggle(1)
        val sessionId = requireNotNull(vm.confirmImport())
        assertTrue(vm.sessionRecognized(sessionId))
        assertTrue(vm.sourceUi.value.selectedIds.isEmpty())
        assertTrue(vm.sourceUi.value.importSubmitted)
        vm.start(sessionId)
        awaitState("batch committed and import finished") { vm.importUi.value.phase == ImportPhase.FINISHED }
        val imported = repository.photos.first().single()
        val result = vm.importUi.value
        assertEquals(ImportRowStage.IMPORTED, result.rows.single().stage)
        assertEquals(imported.id, result.rows.single().photoId)
        assertEquals(ImportSummary(1, 0, 0, 0), result.summary)
        assertEquals(1, result.checked)
        vm.leaveBrowsing()
        assertFalse(vm.sourceUi.value.importSubmitted)
        assertTrue(vm.sourceUi.value.selectedIds.isEmpty())
    }

    @Test fun `explicit cancel settles the session and leaves prior imports intact`() = runBlocking {
        val existing = importPhoto("existing")
        val preparationStarted = CompletableDeferred<Unit>()
        val vm = importVm(prepare = {
            preparationStarted.complete(Unit)
            awaitCancellation()
        })
        loadAlbum(vm)
        vm.toggle(1)
        vm.start(requireNotNull(vm.confirmImport()))
        awaitState("new source preparation in flight") { preparationStarted.isCompleted && vm.importRunning }

        vm.cancelImport()
        awaitState("user cancellation published") { vm.importUi.value.phase == ImportPhase.CANCELLED }
        assertEquals(ImportRowStage.WAITING, vm.importUi.value.rows.single().stage)
        assertEquals(ImportSummary(0, 0, 0, 1), vm.importUi.value.summary)
        assertEquals(listOf(existing.id), repository.photos.first().map { it.id })
        vm.leaveBrowsing()
        assertFalse(vm.sourceUi.value.importSubmitted)
        assertTrue(vm.sourceUi.value.selectedIds.isEmpty())
    }

    @Test fun `late denied refresh cannot overwrite newly loaded album or clear its selection`() = runBlocking {
        val accessCalls = AtomicInteger()
        val oldAccessStarted = CompletableDeferred<Unit>()
        val finishOldAccess = CompletableDeferred<SourceAccess>()
        val vm = importVm(access = {
            if (accessCalls.incrementAndGet() == 1) {
                oldAccessStarted.complete(Unit)
                finishOldAccess.await()
            } else SourceAccess.FULL
        })
        val scope = vm.viewModelScope.coroutineContext.job
        val existingJobs = scope.children.toSet()
        vm.refreshAccessAndLoad()
        awaitState("first refresh in flight") { oldAccessStarted.isCompleted }
        val oldRefresh = (scope.children.toSet() - existingJobs).single()
        loadAlbum(vm)
        vm.toggle(1)
        val selected = vm.sourceUi.value
        assertEquals(setOf(1L), selected.selectedIds)
        assertEquals(SourceAccess.FULL, selected.access)

        finishOldAccess.complete(SourceAccess.DENIED)
        awaitState("late denied refresh fully processed") { oldRefresh.isCompleted }
        assertEquals(selected, vm.sourceUi.value)
    }

    @Test fun `launch completes source delete and releases its lease with unknown outcome`() = runBlocking {
        val photo = importPhoto("launch", sourceUri(1))
        val vm = deleteVm()
        val entry = vm.begin(photo.id)
        awaitPrepared(vm)

        vm.onLaunched(entry)
        assertEquals(SourceDeleteUiState.Done(entry), vm.state.value)
        assertNull(vm.pendingIntent.value)
        awaitSettledDelete(SourceDeleteState.UNAVAILABLE)
        vm.leave(entry)
        assertEquals(SourceDeleteState.UNAVAILABLE, repository.photos.first().single().sourceDeleteState)
    }

    @Test fun `leaving before launch rolls source delete back to a retryable state`() = runBlocking {
        val photo = importPhoto("leave", sourceUri(1))
        val vm = deleteVm()
        val entry = vm.begin(photo.id)
        awaitPrepared(vm)

        vm.leave(entry)
        assertEquals(SourceDeleteUiState.Loading, vm.state.value)
        assertNull(vm.pendingIntent.value)
        awaitSettledDelete(SourceDeleteState.NOT_ELIGIBLE)
        val retry = vm.begin(photo.id)
        awaitPrepared(vm)
        vm.leave(retry)
        awaitSettledDelete(SourceDeleteState.NOT_ELIGIBLE)
    }

    private fun importVm(
        access: suspend () -> SourceAccess = { SourceAccess.FULL },
        prepare: suspend (Uri) -> VaultResult<ImportRequest> = {
            VaultResult.Success(request(it.toString(), "album-photo"))
        },
    ): ImportFlowViewModel = track(ImportFlowViewModel(app, SessionViewModel(app), repository, inspector,
        prepareImport = prepare, browserAccess = access,
        queryImages = { VaultResult.Success(listOf(MediaImageEntry(1, 2, "Camera", "album-photo.jpg", null))) },
        loadThumbnail = { _, _ -> error("these flows do not request thumbnails") }))

    private suspend fun loadAlbum(vm: ImportFlowViewModel) {
        vm.refreshAccessAndLoad()
        awaitState("camera album loaded") {
            val state = vm.sourceUi.value
            !state.loading && state.buckets.singleOrNull()?.items?.singleOrNull()?.mediaId == 1L
        }
    }

    private fun deleteVm(): SourceDeleteViewModel {
        val source = object : SourcePort {
            override fun probe(uri: String) = SourceProbe.STILL_PRESENT
            override fun canDelete(uri: String) = uri == sourceUri(1)
        }
        val token = PendingIntent.getActivity(app, 0, Intent("test.source-delete").setPackage(app.packageName),
            PendingIntent.FLAG_IMMUTABLE)
        return track(SourceDeleteViewModel(app, SessionViewModel(app), repository, source) { request, authorizer ->
            val frozen = requireNotNull(authorizer.frozenItemsIfActive(request)).single()
            assertEquals(request.photoIds.single(), frozen.photoId)
            assertEquals(sourceUri(1), frozen.sourceUri)
            VaultResult.Success(token)
        })
    }

    private suspend fun awaitPrepared(vm: SourceDeleteViewModel) {
        awaitState("system delete request prepared") { vm.state.value is SourceDeleteUiState.AwaitingSystem }
        assertNotNull(vm.pendingIntent.value)
        val held = repository.photos.first().single()
        assertEquals(LeaseKind.SOURCE_DELETE_UI, held.activeLease)
        assertEquals(SourceDeleteState.PENDING_REQUEST, held.sourceDeleteState)
    }

    private suspend fun awaitSettledDelete(state: SourceDeleteState) {
        awaitState("source-delete lease released with $state") {
            val photo = repository.photos.first().single()
            photo.activeLease == null && photo.sourceDeleteState == state
        }
    }

    private fun sourceUri(mediaId: Long) = MediaStoreImageBrowser.canonicalImageUri(mediaId).toString()
}
