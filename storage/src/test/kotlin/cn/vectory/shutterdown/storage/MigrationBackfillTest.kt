// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.storage

import cn.vectory.shutterdown.core.CommitPhase
import cn.vectory.shutterdown.core.ItemState
import cn.vectory.shutterdown.core.ReceiptSweepReport
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.SingleWriterUploadQueue
import cn.vectory.shutterdown.core.Target
import cn.vectory.shutterdown.core.UnlockedUserGesture
import cn.vectory.shutterdown.core.VaultResult
import androidx.room.Room
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import kotlinx.coroutines.test.runTest
import java.io.File
import java.time.Clock
import java.time.Instant

/**
 * Real v5→v6 migration path test: builds an actual v5 SQLite file from the EXPORTED schema JSON
 * (not a v6 schema comparison), seeds legacy rows, opens it through Room with the registered migrations
 * (MIGRATION_5_6 runs for real), and asserts the identity backfill / conservative delete protection.
 */
@RunWith(RobolectricTestRunner::class)
class MigrationBackfillTest {

    @get:Rule val tmp = org.junit.rules.TemporaryFolder()

    private var previousSyncer: ((File) -> Unit)? = null

    @After fun restoreGlobalSyncer() {
        previousSyncer?.let { PrivateVaultFiles.directorySyncer = it }
        previousSyncer = null
    }

    private fun createVersionedFile(
        name: String,
        version: Int = 5,
        seed: android.database.sqlite.SQLiteDatabase.() -> Unit,
    ): File {
        val schema = JSONObject(
            File("schemas/cn.vectory.shutterdown.storage.VaultDatabase/$version.json").readText(),
        ).getJSONObject("database")
        val file = tmp.newFile(name)
        val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null)
        val entities: JSONArray = schema.getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val e = entities.getJSONObject(i)
            db.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", e.getString("tableName")))
            val indices = e.optJSONArray("indices") ?: continue
            for (j in 0 until indices.length()) {
                val idx = indices.getJSONObject(j)
                db.execSQL(idx.getString("createSql").replace("\${TABLE_NAME}", e.getString("tableName")))
            }
        }
        db.execSQL("PRAGMA user_version = $version")
        db.seed()
        db.close()
        return file
    }

    /** Minimal photo row so upload_item's RESTRICT FK is satisfiable. */
    private fun photoSql(id: String) =
        "INSERT INTO photo (id, revision, originalAssetId, originalName, sourceIdentity, importedAt, libraryState, leaseEpoch) " +
            "VALUES ('$id', 0, 'orig-$id', 'IMG_$id.jpg', 'content://media/$id', 0, 'ACTIVE', 0)"

    /** NOTE: SQLiteDatabase.execSQL runs a SINGLE statement — job and item rows must be two execSQL calls.
     *  upload_item NOT NULL columns without defaults (attempt/crcRenamed/replaceUnsupported) are seeded. */
    private fun legacyJobSql(jobId: String, snapshot: String, itemId: String, photoId: String, state: String = "QUEUED", phase: String = "NONE"): Array<String> = arrayOf(
        "INSERT INTO upload_job (id, targetSnapshot, createdAt) VALUES ('$jobId', '$snapshot', 0)",
        "INSERT INTO upload_item (id, jobId, photoId, revision, plannedName, finalName, state, phase, attempt, epoch, crcRenamed, replaceUnsupported) " +
            "VALUES ('$itemId', '$jobId', '$photoId', 0, 'n.jpg', 'n.jpg', '$state', '$phase', 0, 1, 0, 0)",
    )

    private fun openCurrent(file: File): Triple<VaultDatabase, VaultRepository, File> {
        previousSyncer = previousSyncer ?: PrivateVaultFiles.directorySyncer
        PrivateVaultFiles.directorySyncer = { }
        val filesDir = tmp.newFolder()
        val db = Room.databaseBuilder(RuntimeEnvironment.getApplication(), VaultDatabase::class.java, file.absolutePath)
            .addMigrations(*VaultDatabase.ALL_MIGRATIONS.toTypedArray())
            .addCallback(VaultDatabase.constraints)
            .allowMainThreadQueries()
            .build()
        return Triple(db, VaultRepository(db, PrivateVaultFiles(filesDir)), filesDir)
    }

    @Test fun `v12 history migrates without inventing target paths`() {
        val file = createVersionedFile("history-v12.db", version = 12) {
            execSQL("INSERT INTO upload_job (id, targetSnapshot, createdAt) VALUES ('live', 'srv|photos|folder|1', 42)")
            execSQL(
                "INSERT INTO upload_history (itemId, jobId, targetLabel, jobCreatedAt, jobTotal, uploadedAt, outcome) " +
                    "VALUES ('a', 'gone', 'NAS', 23, 1, 45, 'SUCCESS'), ('b', 'live', 'NAS', 42, 1, 50, 'FAILED')",
            )
        }
        val (db, repo, _) = openCurrent(file)
        try {
            assertEquals(13, db.openHelper.writableDatabase.version)
            val history = repo.uploadStore.uploadHistory()
            assertEquals(listOf("live", "gone"), history.map { it.jobId })
            assertTrue(history.first().allFailed)
            assertTrue(history.last().allSucceeded)
            assertTrue(history.all { it.targetPath == null })
        } finally { db.close() }
    }

    @Test fun `unambiguous legacy active job is backfilled and reverted on target delete`() = runTest {
        val file = createVersionedFile("backfill.db") {
            execSQL(photoSql("p1"))
            execSQL("INSERT INTO server (id, displayName, host, port, username, domain, secretRef, configVersion, connTestedVersion) VALUES ('srv-1', 'NAS', 'nas.local', 445, 'u', NULL, NULL, 3, NULL)")
            execSQL("INSERT INTO target (id, serverId, shareName, relativePath, label) VALUES ('t-1', 'srv-1', 'photos', 'shutter', 'NAS photos')")
            legacyJobSql("job-1", "srv-1|photos|shutter|3", "ui-1", "p1").forEach(::execSQL)
        }
        val (db, repo, _) = openCurrent(file)
        try {
            assertEquals("unambiguous snapshot prefix must backfill the frozen targetId", "t-1", db.dao().job("job-1")!!.targetId)
            // 2026-11-05：编辑目标身份不再"锁死"目标——删除时按回填后的 targetId 找到引用并回退。
            assertTrue(repo.saveTarget(Target("t-1", "srv-1", "photos", "moved", "NAS photos")) is VaultResult.Success)
            assertTrue("delete reverts the backfilled job's queued item instead of rejecting",
                repo.deleteTarget("t-1") is VaultResult.Success)
            assertNull("all-SKIPPED job disappears", db.dao().job("job-1"))
            assertNull(db.dao().upload("ui-1"))
            assertTrue("photo returns to the unsorted view", repo.pendingSendPhotoIds().isEmpty())
        } finally { db.close() }
    }

    @Test fun `ambiguous legacy identity stays null and its job reverts when either same-identity target is deleted`() = runTest {
        val file = createVersionedFile("ambiguous.db") {
            execSQL(photoSql("p1"))
            execSQL("INSERT INTO server (id, displayName, host, port, username, domain, secretRef, configVersion, connTestedVersion) VALUES ('srv-1', 'NAS', 'nas.local', 445, 'u', NULL, NULL, 3, NULL)")
            execSQL("INSERT INTO target (id, serverId, shareName, relativePath, label) VALUES ('t-a', 'srv-1', 'photos', 'same', 'A')")
            execSQL("INSERT INTO target (id, serverId, shareName, relativePath, label) VALUES ('t-b', 'srv-1', 'photos', 'same', 'B')")
            legacyJobSql("job-1", "srv-1|photos|same|3", "ui-1", "p1").forEach(::execSQL)
        }
        val (db, repo, _) = openCurrent(file)
        try {
            assertNull("two matching target rows = no proof; keep NULL", db.dao().job("job-1")!!.targetId)
            // 2026-11-05：快照能证明冻结身份 serverId|share|path（两行同路径同身份）——未证明的
            // 只是"哪个目标行"，不是目的地本身；删除任一同身份目标即按前缀匹配回退该任务。回退只
            // 是本任务撤回到未整理，不冒认任何远端归属（核心不变量不受影响）。
            assertTrue("same-identity target delete reverts the prefix-matched legacy job",
                repo.deleteTarget("t-b") is VaultResult.Success)
            assertNull("reverted all-SKIPPED job disappears", db.dao().job("job-1"))
            assertNull(db.dao().upload("ui-1"))
            assertTrue(repo.deleteTarget("t-a") is VaultResult.Success)
            assertTrue("no targets left, job gone → server deletable", repo.deleteServer("srv-1") is VaultResult.Success)
        } finally { db.close() }
    }

    /** 2026-11-03:LIKE 前缀判断对字面 `_`/`%` 有通配符假命中——快照 `shutter1` 会被
     *  路径字面为 `shutter_` 的 target 匹配。字面前缀（instr）下无字面匹配 → 保持 NULL → 保守阻删。 */
    @Test fun `LIKE wildcard false hit must not backfill - literal prefix only`() = runTest {
        val file = createVersionedFile("wildcard.db") {
            execSQL(photoSql("p1"))
            execSQL("INSERT INTO server (id, displayName, host, port, username, domain, secretRef, configVersion, connTestedVersion) VALUES ('srv-1', 'NAS', 'nas.local', 445, 'u', NULL, NULL, 3, NULL)")
            // Target path contains a LITERAL underscore; the snapshot references shutter1 (no such target).
            execSQL("INSERT INTO target (id, serverId, shareName, relativePath, label) VALUES ('t-1', 'srv-1', 'photos', 'shutter_', 'NAS photos')")
            legacyJobSql("job-1", "srv-1|photos|shutter1|3", "ui-1", "p1").forEach(::execSQL)
        }
        val (db, repo, _) = openCurrent(file)
        try {
            assertNull("no LITERAL prefix match (shutter1 ≠ shutter_) → no proof, keep NULL", db.dao().job("job-1")!!.targetId)
            assertTrue("unprovable legacy active job must conservatively block the target delete",
                repo.deleteTarget("t-1") is VaultResult.Rejected)
            val item = repo.uploadStore.itemsOf("job-1").single()
            repo.uploadStore.save(repo.uploadStore.claimUpload(item)!!.copy(state = ItemState.FAILED))
            assertTrue("terminal job lifts the conservative block", repo.deleteTarget("t-1") is VaultResult.Success)
        } finally { db.close() }
    }

    /** 同理：SQLite LIKE 默认对 ASCII 大小写不敏感——快照 `Photos` 会被 share `photos` 假命中。
     *  instr 对 TEXT 是 BINARY 比较，大小写敏感：不回填 → 保守阻删。 */
    @Test fun `case-folded false hit must not backfill - prefix match is case sensitive`() = runTest {
        val file = createVersionedFile("casefold.db") {
            execSQL(photoSql("p1"))
            execSQL("INSERT INTO server (id, displayName, host, port, username, domain, secretRef, configVersion, connTestedVersion) VALUES ('srv-1', 'NAS', 'nas.local', 445, 'u', NULL, NULL, 3, NULL)")
            execSQL("INSERT INTO target (id, serverId, shareName, relativePath, label) VALUES ('t-1', 'srv-1', 'photos', 'shutter', 'NAS photos')")
            legacyJobSql("job-1", "srv-1|Photos|shutter|3", "ui-1", "p1").forEach(::execSQL)
        }
        val (db, repo, _) = openCurrent(file)
        try {
            assertNull("case differs only in the share segment → no BINARY match, keep NULL", db.dao().job("job-1")!!.targetId)
            assertTrue("unprovable legacy active job must conservatively block the target delete",
                repo.deleteTarget("t-1") is VaultResult.Rejected)
            val item = repo.uploadStore.itemsOf("job-1").single()
            repo.uploadStore.save(repo.uploadStore.claimUpload(item)!!.copy(state = ItemState.FAILED))
            assertTrue("terminal job lifts the conservative block", repo.deleteTarget("t-1") is VaultResult.Success)
        } finally { db.close() }
    }

    @Test fun `unprovable legacy job blocks a server delete even when no prefix matches`() = runTest {
        val file = createVersionedFile("unprovable.db") {
            execSQL(photoSql("p1"))
            execSQL("INSERT INTO server (id, displayName, host, port, username, domain, secretRef, configVersion, connTestedVersion) VALUES ('srv-1', 'NAS', 'nas.local', 445, 'u', NULL, NULL, 3, NULL)")
            // Snapshot references a server/target identity that no longer exists anywhere: neither the
            // snapshot-prefix rule nor the targetId rule can pin anything — only the conservative branch.
            legacyJobSql("job-1", "srv-gone|photos|gone|3", "ui-1", "p1").forEach(::execSQL)
        }
        val (db, repo, _) = openCurrent(file)
        try {
            assertNull(db.dao().job("job-1")!!.targetId)
            assertTrue(
                "unprovable legacy active job must conservatively block the server delete (prefix rule alone cannot)",
                repo.deleteServer("srv-1") is VaultResult.Rejected,
            )
            val item = repo.uploadStore.itemsOf("job-1").single()
            repo.uploadStore.save(repo.uploadStore.claimUpload(item)!!.copy(state = ItemState.FAILED))
            assertTrue(repo.deleteServer("srv-1") is VaultResult.Success)
        } finally { db.close() }
    }

    @Test fun `migration backfill covers FAILED items pending rename recovery but not plain FAILED`() = runTest {
        val file = createVersionedFile("phases.db") {
            execSQL(photoSql("p1")); execSQL(photoSql("p2"))
            execSQL("INSERT INTO server (id, displayName, host, port, username, domain, secretRef, configVersion, connTestedVersion) VALUES ('srv-1', 'NAS', 'nas.local', 445, 'u', NULL, NULL, 3, NULL)")
            execSQL("INSERT INTO target (id, serverId, shareName, relativePath, label) VALUES ('t-1', 'srv-1', 'photos', 'shutter', 'NAS photos')")
            legacyJobSql("job-rename", "srv-1|photos|shutter|3", "ui-1", "p1", state = "FAILED", phase = "RENAME_ISSUED").forEach(::execSQL)
            legacyJobSql("job-plain", "srv-1|photos|shutter|3", "ui-2", "p2", state = "FAILED", phase = "NONE").forEach(::execSQL)
        }
        val (db, _, _) = openCurrent(file)
        try {
            assertEquals("FAILED+RENAME_ISSUED holds its reference and is backfilled", "t-1", db.dao().job("job-rename")!!.targetId)
            assertNull("plain FAILED is terminal: identity not needed, stays NULL", db.dao().job("job-plain")!!.targetId)
        } finally { db.close() }
    }
    @Test fun `v10 to v11 backfills only the common share and directory and preserves snapshots`() {
        val snapshot = "mfs|MFs|Photo/Person/健身房|3"
        val targets = listOf(
            TargetRow("body", "mfs", "MFs", "Photo/Body", "body"),
            TargetRow("cute", "mfs", "MFs", "Photo/Cute", "cute"),
            TargetRow("feet", "mfs", "MFs", "Photo/Feet", "feet"),
            TargetRow("new", "mfs", "MFs", "Photo/New", "new"),
            TargetRow("gym", "mfs", "MFs", "Photo/Person/健身房", "健身房"),
            TargetRow("alone", "single", "MFs", "Photo", "alone"),
            TargetRow("one", "mixed", "MFs", "Photo/Body", "one"),
            TargetRow("two", "mixed", "Other", "Photo/Cute", "two"),
            TargetRow("old", "different-folders", "MFs", "Photo2025/a", "old"),
            TargetRow("recent", "different-folders", "MFs", "Photo2026/b", "recent"),
        )
        val file = createVersionedFile("base-path.db", version = 10) {
            for (id in listOf("mfs", "single", "mixed", "different-folders", "empty")) {
                execSQL(
                    "INSERT INTO server (id, displayName, host, port, username, configVersion, connTestedVersion) " +
                        "VALUES (?, ?, 'nas.local', 445, 'u', 3, 3)",
                    arrayOf(id, id),
                )
            }
            for (target in targets) {
                execSQL(
                    "INSERT INTO target (id, serverId, shareName, relativePath, label) VALUES (?, ?, ?, ?, ?)",
                    arrayOf(target.id, target.serverId, target.shareName, target.relativePath, target.label),
                )
            }
            execSQL("INSERT INTO upload_job (id, targetSnapshot, createdAt, targetId) VALUES ('gym-job', ?, 0, 'gym')", arrayOf(snapshot))
        }

        val (db, _, _) = openCurrent(file)
        try {
            val dao = db.dao()
            assertEquals(13, db.openHelper.writableDatabase.version)
            val inferred = requireNotNull(dao.server("mfs"))
            assertEquals("MFs", inferred.baseShare)
            assertEquals("Photo", inferred.basePath)
            assertEquals(3L, inferred.configVersion)
            assertEquals(3L, inferred.connTestedVersion)
            for (id in listOf("single", "mixed", "empty")) {
                val server = requireNotNull(dao.server(id))
                assertNull(id, server.baseShare)
                assertNull(id, server.basePath)
            }
            val root = requireNotNull(dao.server("different-folders"))
            assertEquals("MFs", root.baseShare)
            assertEquals("", root.basePath)

            fun assertTargetsAndSnapshotPreserved() {
                for (target in targets) assertEquals(target, dao.target(target.id))
                val job = requireNotNull(dao.job("gym-job"))
                assertEquals("gym", job.targetId)
                assertArrayEquals(snapshot.toByteArray(), job.targetSnapshot.toByteArray())
            }
            assertTargetsAndSnapshotPreserved()
            val manuallyEdited = inferred.copy(baseShare = "Other", basePath = "User-selected")
            dao.updateServer(manuallyEdited)
            db.runInTransaction {
                VaultDatabase.MIGRATION_10_11.migrate(db.openHelper.writableDatabase)
            }
            assertEquals(manuallyEdited, dao.server("mfs"))
            assertEquals(root, dao.server("different-folders"))
            assertTargetsAndSnapshotPreserved()
        } finally { db.close() }
    }

    @Test fun `v11 remote evidence remains unlocated when upgrading to v12`() {
        val file = createVersionedFile("attempt-proof.db", version = 11) {
            execSQL(photoSql("p1"))
            legacyJobSql("job", "srv-1|photos|shutter|3", "item", "p1",
                state = "FAILED", phase = "RENAME_ISSUED").forEach(::execSQL)
            execSQL("UPDATE upload_item SET attempt=2,partFileId='some-id' WHERE id='item'")
        }
        val (db, repo, _) = openCurrent(file)
        try {
            val item = repo.uploadStore.load("item")
            assertEquals(13, db.openHelper.writableDatabase.version)
            assertEquals("some-id", item.partFileId)
            assertEquals(2, item.attempt)
            assertNull(item.attemptTarget)
            assertFalse(item.stagePending)
            assertEquals(0L, item.journalVersion)
        } finally { db.close() }
    }

    @Test fun `abandoning v11 reconciliation without a location settles locally without a remote fault`() = runTest {
        val file = createVersionedFile("legacy-reconcile.db", version = 11) {
            execSQL(photoSql("p1"))
            legacyJobSql("job", "srv-1|photos|shutter|3", "item", "p1",
                state = "RECONCILIATION_REQUIRED", phase = "RENAME_ISSUED").forEach(::execSQL)
            execSQL("UPDATE upload_item SET attempt=2,partFileId='some-id',epoch=7 WHERE id='item'")
            execSQL("UPDATE photo SET leaseEpoch=7 WHERE id='p1'")
            execSQL("INSERT INTO photo_lease (photoId, holder, holderRef, epoch, acquiredAt) VALUES ('p1', 'UPLOAD', 'item', 7, 0)")
        }
        val (db, repo, _) = openCurrent(file)
        try {
            val queue = SingleWriterUploadQueue(
                store = repo.uploadStore,
                remoteFactory = { error("legacy item has no remote location") },
                renderUploadJpeg = { _, _ -> error("unused") },
                gestures = { true },
                clock = Clock.systemUTC(),
            )
            val result = queue.abandonReconcile("item", UnlockedUserGesture(0, Instant.EPOCH)) as VaultResult.Success
            assertEquals(ItemState.SKIPPED, result.value.state)
            assertEquals(CommitPhase.NONE, result.value.phase)
            assertEquals("已放弃核对；无远端落点记录，未执行远端清理；本机照片已保留", result.value.note)
            assertEquals(result.value.note, repo.uploadStore.load("item").note)
            assertEquals("ACTIVE", db.dao().photo("p1")!!.libraryState)
            assertNull(db.dao().lease("p1"))
            assertNull(db.dao().receipt("item"))
        } finally { db.close() }
    }

    @Test fun `v12 legacy proven receipt settles conservatively to archived without auto cleanup`() = runTest {
        // v11 崩溃遗留「回执已落、照片 ACTIVE、item COMMITTED 持 UPLOAD lease」；
        // 升级后 receipt.leaseEpoch / item.attemptTarget 恒 NULL，archiveProvenReceipt 的 fencing 永拒，
        // 旧实现会让照片永久锁死且无 UI 解套出口。专用收尾必须解锁、归档（保守 ARCHIVED，即便
        // uploadedAt 已知也不 DELETE_QUEUED、不触发自动物理清理）。
        val file = createVersionedFile("legacy-receipt.db", version = 11) {
            execSQL(photoSql("p1"))
            legacyJobSql("job", "srv-1|photos|shutter|3", "item", "p1",
                state = "SUCCEEDED", phase = "COMMITTED").forEach(::execSQL)
            execSQL("UPDATE upload_item SET sha256='cafe', length=3, partFileId='pf-1', epoch=7 WHERE id='item'")
            execSQL("UPDATE photo SET leaseEpoch=7 WHERE id='p1'")
            execSQL("INSERT INTO photo_lease (photoId, holder, holderRef, epoch, acquiredAt) VALUES ('p1', 'UPLOAD', 'item', 7, 0)")
            execSQL("INSERT INTO upload_receipt (itemId, photoId, revision, targetSnapshot, outputName, sha256, length, remoteFileId, timeState, uploadedAt) " +
                "VALUES ('item', 'p1', 0, 'srv-1|photos|shutter|3', 'n.jpg', 'cafe', 3, 'pf-1', 'KNOWN', 123)")
        }
        val (db, repo, _) = openCurrent(file)
        try {
            val dao = db.dao()
            assertEquals(13, db.openHelper.writableDatabase.version)
            assertNull("v11 rows carry no lease-epoch evidence", dao.receipt("item")!!.leaseEpoch)
            assertNull("v11 rows carry no attempt-target evidence", dao.upload("item")!!.attemptTarget)
            assertEquals(ReceiptSweepReport(archived = 1, pending = 0), repo.uploadStore.sweepUnarchivedReceipts())
            val photo = dao.photo("p1")!!
            assertEquals("conservative settlement keeps ARCHIVED even when uploadedAt is known",
                "ARCHIVED", photo.libraryState)
            assertEquals(123L, photo.uploadedAt)
            assertNotNull(photo.archivedAt)
            assertNull("the stale UPLOAD lease must be released", dao.lease("p1"))
        } finally { db.close() }
    }

    @Test fun `v12 legacy mismatched receipt releases the lock and keeps the photo for manual handling`() = runTest {
        // 证据不吻合（sha256/length/remoteFileId 与 item 不符）：绝不归档，只释放锁；照片保持
        // ACTIVE 留人工处理，回执保留作核对证据（sweep 记 pending）。
        val file = createVersionedFile("legacy-mismatch.db", version = 11) {
            execSQL(photoSql("p1"))
            legacyJobSql("job", "srv-1|photos|shutter|3", "item", "p1",
                state = "SUCCEEDED", phase = "COMMITTED").forEach(::execSQL)
            execSQL("UPDATE upload_item SET sha256='cafe', length=3, partFileId='pf-1', epoch=7 WHERE id='item'")
            execSQL("UPDATE photo SET leaseEpoch=7 WHERE id='p1'")
            execSQL("INSERT INTO photo_lease (photoId, holder, holderRef, epoch, acquiredAt) VALUES ('p1', 'UPLOAD', 'item', 7, 0)")
            execSQL("INSERT INTO upload_receipt (itemId, photoId, revision, targetSnapshot, outputName, sha256, length, remoteFileId, timeState, uploadedAt) " +
                "VALUES ('item', 'p1', 0, 'srv-1|photos|shutter|3', 'n.jpg', 'dead', 9, 'other-id', 'KNOWN', 123)")
        }
        val (db, repo, _) = openCurrent(file)
        try {
            val dao = db.dao()
            assertEquals(ReceiptSweepReport(archived = 0, pending = 1), repo.uploadStore.sweepUnarchivedReceipts())
            assertEquals("evidence mismatch must never archive", "ACTIVE", dao.photo("p1")!!.libraryState)
            assertNull("the stale UPLOAD lease must still be released", dao.lease("p1"))
            assertNotNull("the receipt stays as reconciliation evidence", dao.receipt("item"))
        } finally { db.close() }
    }

}
