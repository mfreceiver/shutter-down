// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.Asset
import cn.vectory.shutterdown.core.Fingerprint
import cn.vectory.shutterdown.core.ImportRequest
import cn.vectory.shutterdown.core.ImportRow
import cn.vectory.shutterdown.core.ImportRowStage
import cn.vectory.shutterdown.core.ImportedInspection
import cn.vectory.shutterdown.core.LibraryState
import cn.vectory.shutterdown.core.Photo
import cn.vectory.shutterdown.core.PrivateAssetInspector
import cn.vectory.shutterdown.core.RawCaptureTags
import cn.vectory.shutterdown.core.SourceDeleteState
import cn.vectory.shutterdown.core.SourceEvidence
import cn.vectory.shutterdown.core.VaultResult
import cn.vectory.shutterdown.storage.BatchImportOutcome
import cn.vectory.shutterdown.storage.VaultRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class ImportSelectionTest {
    @Test fun `selection preserves historical names and allocates new names by subsecond`() = withHostDirectorySync {
        runBlocking { verifyBatch() }
    }

    private suspend fun verifyBatch() {
        VaultRepository(RuntimeEnvironment.getApplication()).use { repository ->
            val inspector = PrivateAssetInspector { file ->
                val tags = RawCaptureTags("2026:01:02 03:04:05", file.readText(), "+08:00")
                ImportedInspection("image/jpeg", 2, 2, 1, tags)
            }
            val stem = "2026-01-02 030405"
            fun spec(id: Int) = ImportSpec("content://media/images/$id", "$id.jpg")
            fun request(spec: ImportSpec, subSecond: String) = ImportRequest(
                spec.uriString, spec.displayName, "image/jpeg",
                openStream = { subSecond.byteInputStream() },
                evidence = SourceEvidence.UNVERIFIED,
            )
            val historical = spec(1)
            val first = repository.importCopy(request(historical, "500"), inspector) as VaultResult.Success
            assertEquals("$stem-1.jpg", first.value.plannedUploadName)

            val specs = listOf(spec(2), spec(3), spec(4), spec(5), spec(6))
            val prepared = mapOf(
                specs[0].uriString to request(specs[0], "900"),
                specs[2].uriString to request(specs[2], "100"),
                specs[3].uriString to request(specs[3], "100"),
                specs[4].uriString to request(specs[4], "050").copy(openStream = { throw IOException("source unavailable") }),
            )
            val expectedIndexes = listOf(1, 4, 2, 3, 0)
            val reported = mutableListOf<Int>()
            var calls = 0
            var checked = 0
            importSelection(
                specs, specs.indices.toList(), setOf(historical.uriString),
                prepareImport = { uri -> prepared[uri]?.let { VaultResult.Success(it) } ?: VaultResult.Failure("read") },
                onChecked = { checked++ },
                importBatch = { requests, onChecked, onOutcome ->
                    calls++
                    assertEquals(prepared.values.toList(), requests)
                    assertEquals(listOf(1), reported)
                    assertEquals(1, checked)
                    repository.importBatch(requests, inspector, onOutcome = { index, outcome ->
                        if (outcome is BatchImportOutcome.Imported) assertEquals(specs.size, checked)
                        onOutcome(index, outcome)
                    }, onChecked = onChecked).also {
                        assertEquals(expectedIndexes, reported)
                    }
                },
            ) { row, detail ->
                reported += row.index
                when (row.index) {
                    1 -> {
                        assertEquals(ImportRowStage.FAILED, row.stage)
                        assertTrue(detail.orEmpty().contains("相册读取"))
                    }
                    4 -> {
                        assertEquals(ImportRowStage.FAILED, row.stage)
                        assertTrue(detail.orEmpty().contains("复制"))
                    }
                    else -> assertEquals(ImportRowStage.IMPORTED, row.stage)
                }
            }
            assertEquals(1, calls)
            assertEquals(specs.size, checked)
            assertEquals(expectedIndexes, reported)
            assertEquals(
                mapOf("1.jpg" to "$stem-1.jpg", "4.jpg" to "$stem-2.jpg",
                    "5.jpg" to "$stem-3.jpg", "2.jpg" to "$stem-4.jpg"),
                repository.photos.first().associate { it.originalName to it.plannedUploadName },
            )
        }
    }

    @Test fun `retry remaps nonconsecutive batch indexes back into original selection`() = runBlocking {
        val reported = mutableListOf<ImportRow>()
        importSelection(
            fixtureSpecs, listOf(1, 3), emptySet(),
            prepareImport = { uri -> VaultResult.Success(requestFor(uri)) },
            importBatch = { requests, _, onOutcome ->
                assertEquals(listOf(fixtureSpecs[1].uriString, fixtureSpecs[3].uriString), requests.map { it.sourceIdentity })
                val outcomes = requests.map(::imported)
                onOutcome(1, outcomes[1])
                onOutcome(0, outcomes[0])
                VaultResult.Success(outcomes)
            },
        ) { row, _ -> reported += row }
        assertEquals(listOf(3, 1), reported.map { it.index })
        assertEquals(listOf(fixtureSpecs[3].uriString, fixtureSpecs[1].uriString), reported.map { it.sourceIdentity })
        assertTrue(reported.all { it.stage == ImportRowStage.IMPORTED })
    }

    @Test fun `blank identity or original name fails only that row before batch validation`() = runBlocking {
        val reported = mutableListOf<Pair<ImportRow, String?>>()
        importSelection(
            fixtureSpecs, listOf(0, 1, 2), emptySet(),
            prepareImport = { uri ->
                val request = requestFor(uri)
                VaultResult.Success(when (uri) {
                    fixtureSpecs[0].uriString -> request.copy(sourceIdentity = " ")
                    fixtureSpecs[1].uriString -> request.copy(originalName = "")
                    else -> request
                })
            },
            importBatch = { requests, _, onOutcome ->
                assertEquals(listOf(fixtureSpecs[2].uriString), requests.map { it.sourceIdentity })
                val outcome = imported(requests.single())
                onOutcome(0, outcome)
                VaultResult.Success(listOf(outcome))
            },
        ) { row, detail -> reported += row to detail }

        assertEquals(listOf(0, 1, 2), reported.map { it.first.index })
        assertEquals(listOf(ImportRowStage.FAILED, ImportRowStage.FAILED, ImportRowStage.IMPORTED),
            reported.map { it.first.stage })
        assertTrue(reported.take(2).all { it.second.orEmpty().contains("校验") })
    }

    @Test fun `batch error fails only unsettled rows and keeps rows already reported`() = runBlocking {
        val reported = mutableListOf<Pair<ImportRow, String?>>()
        importSelection(
            fixtureSpecs, listOf(0, 1, 3), emptySet(),
            prepareImport = { uri -> VaultResult.Success(requestFor(uri)) },
            importBatch = { requests, _, onOutcome ->
                val rejected = requests[0]
                onOutcome(0, BatchImportOutcome.Failed(
                    rejected.sourceIdentity, rejected.originalName, VaultResult.Failure("unreadable"),
                    "复制", rejected.declaredMime,
                ))
                onOutcome(2, imported(requests[2]))
                VaultResult.Failure("batch-aborted")
            },
        ) { row, detail -> reported += row to detail }

        assertEquals(listOf(0, 3, 1), reported.map { it.first.index })
        assertEquals(listOf(ImportRowStage.FAILED, ImportRowStage.IMPORTED, ImportRowStage.FAILED),
            reported.map { it.first.stage })
        assertTrue(reported.first().second.orEmpty().contains("unreadable"))
        assertTrue(reported.last().second.orEmpty().contains("batch-aborted"))
    }

    private val fixtureSpecs = (0..3).map { ImportSpec("fixture:$it", "$it.jpg") }

    private fun requestFor(uri: String): ImportRequest =
        ImportRequest(uri, "${uri.substringAfter(':')}.jpg", "image/jpeg", openStream = { uri.byteInputStream() })

    private fun imported(request: ImportRequest): BatchImportOutcome.Imported {
        val asset = Asset("asset", File(request.originalName), "image/jpeg", 2, 2, 1, Fingerprint("hash", 1))
        val photo = Photo(
            request.sourceIdentity, 0, asset, null, request.originalName, request.sourceIdentity,
            captureTime = null, needsUserTime = false, plannedUploadName = null, libraryState = LibraryState.ACTIVE,
            sourceEvidence = SourceEvidence.UNVERIFIED, sourceDeleteState = SourceDeleteState.NOT_ELIGIBLE,
            importedAt = Instant.EPOCH, uploadedAt = null,
        )
        return BatchImportOutcome.Imported(request.sourceIdentity, request.originalName, photo)
    }

    private fun withHostDirectorySync(test: () -> Unit) {
        // ShadowLinux cannot open directories. Adapt only that syscall seam to the host filesystem.
        val syncer = Class.forName("cn.vectory.shutterdown.storage.PrivateVaultFiles")
            .getDeclaredField("directorySyncer").apply { isAccessible = true }
        val previous = syncer.get(null)
        val hostSync: (File) -> Unit = { dir -> FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) } }
        syncer.set(null, hostSync)
        try {
            test()
        } finally {
            syncer.set(null, previous)
        }
    }
}
