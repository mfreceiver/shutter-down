// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * G11 migration v1→v2, pure JVM checks. The instrumented MigrationTestHelper run (real SQLite, old data)
 * lives in androidTest and is not executed here; what IS verifiable on the JVM is that the SQL is a
 * nullable column addition and that Room's exported schemas agree.
 */
class MigrationSchemaTest {
    private val schemaDir = File("schemas/cn.vectory.shutterdown.storage.VaultDatabase")

    @Test fun migrationAddsNullableColumnWithNoDefaultAndOldRowsStayNull() {
        // No NOT NULL and no DEFAULT: every pre-migration row reads deletedAt = NULL = not deleted.
        assertEquals("ALTER TABLE photo ADD COLUMN deletedAt INTEGER", VaultDatabase.MIGRATION_1_2_SQL)
    }

    @Test fun exportedSchemaTwoContainsDeletedAtNullableAndV1DoesNot() {
        val v1 = schemaJson(1)
        val v2 = schemaJson(2)
        assertFalse(photoColumns(v1).any { it.contains("deletedAt") })
        val column = photoColumns(v2).firstOrNull { it.contains("\"deletedAt\"") }
        assertNotNull("schema 2 must export photo.deletedAt", column)
        assertFalse("deletedAt must be nullable", column!!.substringAfter("notNull").take(12).contains("true"))
        // The v2 CREATE TABLE itself must keep deletedAt nullable so fresh installs match migrated ones.
        val createSql = v2.substringAfter("\"tableName\": \"photo\"").substringBefore("\"tableName\": \"asset\"")
        assertTrue(createSql.contains("`deletedAt` INTEGER"))
        assertFalse(createSql.contains("`deletedAt` INTEGER NOT NULL"))
    }

    @Test fun identityHashChangedBetweenVersions() {
        assertFalse(schemaJson(1).substringAfter("\"identityHash\"") == schemaJson(2).substringAfter("\"identityHash\""))
    }

    @Test fun migrationTwoToThreeAddsQueueColumnsWithoutRebuildingRows() {
        // Nullable text columns carry NULL for pre-M2 rows; the boolean flag gets an explicit default 0.
        assertEquals(
            listOf(
                "ALTER TABLE upload_item ADD COLUMN note TEXT",
                "ALTER TABLE upload_item ADD COLUMN conflictSeen TEXT",
                "ALTER TABLE upload_item ADD COLUMN replaceUnsupported INTEGER NOT NULL DEFAULT 0",
            ),
            VaultDatabase.MIGRATION_2_3_SQL,
        )
    }

    @Test fun exportedSchemaThreeContainsM2UploadItemColumns() {
        val v3 = schemaJson(3)
        val item = v3.substringAfter("\"tableName\": \"upload_item\"").substringBefore("\"tableName\": \"upload_receipt\"")
        assertTrue("note must be exported", item.contains("\"note\""))
        assertTrue("conflictSeen must be exported", item.contains("\"conflictSeen\""))
        assertTrue("replaceUnsupported must be exported", item.contains("\"replaceUnsupported\""))
        assertFalse("identityHash must differ from v2", v3.substringAfter("\"identityHash\"") == schemaJson(2).substringAfter("\"identityHash\""))
    }

    @Test fun migrationThreeToFourAddsConnTestedVersionAndTimeCandidates() {
        // Nullable column addition (pre-v4 servers read connTestedVersion = NULL = needs retest) plus
        // a brand-new candidate table; FK cascade deletes candidates with the photo row.
        assertEquals(
            listOf(
                "ALTER TABLE server ADD COLUMN connTestedVersion INTEGER",
            ),
            VaultDatabase.MIGRATION_3_4_SQL.filter { it.startsWith("ALTER TABLE") },
        )
        assertTrue(VaultDatabase.MIGRATION_3_4_SQL.any { it.contains("CREATE TABLE IF NOT EXISTS photo_time_candidate") })
        assertTrue(VaultDatabase.MIGRATION_3_4_SQL.any { it.contains("PRIMARY KEY(photoId)") })
        assertTrue(VaultDatabase.MIGRATION_3_4_SQL.any { it.contains("ON DELETE CASCADE") })
    }

    @Test fun exportedSchemaFourContainsRetestMarkAndCandidates() {
        val v4 = schemaJson(4)
        val server = v4.substringAfter("\"tableName\": \"server\"").substringBefore("\"tableName\": \"target\"")
        assertTrue("connTestedVersion must be exported", server.contains("\"connTestedVersion\""))
        assertTrue("photo_time_candidate must be exported", v4.contains("\"tableName\": \"photo_time_candidate\""))
        assertFalse("identityHash must differ from v3", v4.substringAfter("\"identityHash\"") == schemaJson(3).substringAfter("\"identityHash\""))
    }

    @Test fun uploadStagedTriggersExemptFailedAndSkippedButFreezeExistingStaged() {
        // Defect regression: FAILED/SKIPPED can be reached BEFORE staging exists (render failure,
        // pre-staging cancel); only states implying staged bytes require the digest. Triggers are
        // recreated by install() on every open, so the exported schema (v4) stays unchanged.
        val insert = VaultConstraints.statements.first { it.contains("upload_staged_insert") }
        val update = VaultConstraints.statements.first { it.contains("upload_staged_update") }
        val digestStates = "('STAGED','TRANSFERRING','CONFLICT_WAITING','SUCCEEDED','COMMITTED_TIME_UNKNOWN')"
        assertFalse("old blanket non-QUEUED digest requirement must be gone", insert.contains("NEW.state!='QUEUED'"))
        assertFalse(update.contains("NEW.state!='QUEUED'"))
        assertTrue(insert.contains("NEW.state IN $digestStates"))
        assertTrue(update.contains("NEW.state IN $digestStates"))
        assertTrue(update.contains("NEW.state='RECONCILIATION_REQUIRED' AND NEW.phase!='RENAME_ISSUED'"))
        // Published staging stays frozen even after FAILED/SKIPPED.
        assertTrue(update.contains("OLD.stagePending=0 AND OLD.stagedName IS NOT NULL AND (NEW.stagedName IS NOT OLD.stagedName"))
        // The install() path must refresh an already-existing trigger (DROP before CREATE IF NOT EXISTS),
        // otherwise databases opened by older code would keep the old definition forever.
        assertTrue(VaultConstraints.statements.none { it.startsWith("CREATE TRIGGER upload_") && !it.contains("IF NOT EXISTS") })
    }

    @Test fun migrationTenToElevenOnlyAddsTwoNullableServerColumns() {
        assertEquals((1..13).map { "$it.json" }.toSet(), schemaDir.list().orEmpty().toSet())
        assertEquals(
            listOf("ALTER TABLE server ADD COLUMN baseShare TEXT", "ALTER TABLE server ADD COLUMN basePath TEXT"),
            VaultDatabase.MIGRATION_10_11_SQL.values.toList(),
        )

        val v10 = schemaJson(10)
        val v11 = schemaJson(11)
        fun server(schema: String) =
            schema.substringAfter("\"tableName\": \"server\"").substringBefore("\"tableName\": \"target\"")
        val oldServer = server(v10)
        val newServer = server(v11)
        val newServerWithoutFields = Regex(
            """,\s*\{\s*"fieldPath": "(base(?:Share|Path))",\s*"columnName": "\1",\s*"affinity": "TEXT"\s*}""",
        ).replace(newServer, "").replace(", `baseShare` TEXT, `basePath` TEXT", "")
        assertTrue(newServer.contains("\"columnName\": \"baseShare\""))
        assertTrue(newServer.contains("\"columnName\": \"basePath\""))
        assertEquals(oldServer, newServerWithoutFields)

        fun otherEntities(schema: String): String = schema.substringAfter("\"entities\": [")
            .substringBefore("\"setupQueries\"").replace(server(schema), "")
        assertEquals(otherEntities(v10), otherEntities(v11))
    }

    @Test fun migrationTwelveToThirteenAddsNullableUploadHistoryPath() {
        val v12 = schemaJson(12).substringAfter("\"tableName\": \"upload_history\"")
        val v13 = schemaJson(13).substringAfter("\"tableName\": \"upload_history\"")
        val targetPath = "\"columnName\": \"targetPath\""
        assertFalse(v12.contains(targetPath))
        assertTrue(v13.contains(targetPath))
        val path = v13.substringAfter(targetPath).substringBefore('}')
        assertTrue(path.contains("\"affinity\": \"TEXT\""))
        assertFalse(path.contains("\"notNull\": true"))
        assertFalse(path.contains("\"defaultValue\""))
    }

    @Test fun migrationElevenToTwelveAddsAttemptColumnsAndLegacyEvidenceStaysNullable() {
        // R-05/R-06 落点与 fencing 证据列：attemptTarget（实际落点，v11 行读 NULL=未定位，不臆造）、
        // stagePending/journalVersion（条件写乐观锁，DEFAULT 0）、partCreationPending（创建响应丢失、
        // 归属未知的 .part，DEFAULT 0）、unownedParts（历史无归属远端残留清单，可空）。
        assertEquals((1..13).map { "$it.json" }.toSet(), schemaDir.list().orEmpty().toSet())
        val v11 = schemaJson(11)
        val v12 = schemaJson(12)
        fun entity(schema: String, table: String): String =
            schema.substringAfter("\"tableName\": \"$table\"").substringBefore("\"tableName\": ")
        val v11Item = entity(v11, "upload_item")
        val v12Item = entity(v12, "upload_item")
        for (field in listOf("attemptTarget", "stagePending", "journalVersion", "partCreationPending", "unownedParts")) {
            assertTrue("v12 exports upload_item.$field", v12Item.contains("\"columnName\": \"$field\""))
            assertFalse("v11 has no upload_item.$field", v11Item.contains("\"$field\""))
        }
        val guarded = Regex("\\{[^{}]*\"fieldPath[^}]*}").findAll(v12Item).map { it.value }
            .firstOrNull { it.contains("\"partCreationPending\"") }
        assertNotNull(guarded)
        assertTrue("partCreationPending is NOT NULL", guarded!!.substringAfter("notNull").take(12).contains("true"))
        assertTrue("partCreationPending defaults to 0", guarded.contains("\"defaultValue\": \"0\""))
        val unowned = Regex("\\{[^{}]*\"fieldPath[^}]*}").findAll(v12Item).map { it.value }
            .firstOrNull { it.contains("\"unownedParts\"") }
        assertNotNull(unowned)
        assertFalse("unownedParts must be nullable (unknown legacy parts)", unowned!!.substringAfter("notNull").take(12).contains("true"))
        // v11→v12 的唯一回执变化：新增可空 leaseEpoch（旧回执读 NULL=落点/纪元证据缺失，交专用收尾，
        // 见 UploadQueueStoreRoom.settleLegacyReceipt）。
        val v11Receipt = entity(v11, "upload_receipt")
        val v12Receipt = entity(v12, "upload_receipt")
        assertTrue("v12 exports upload_receipt.leaseEpoch", v12Receipt.contains("\"columnName\": \"leaseEpoch\""))
        assertFalse("v11 receipts carry no leaseEpoch", v11Receipt.contains("\"leaseEpoch\""))
        val leaseEpoch = Regex("\\{[^{}]*\"fieldPath[^}]*}").findAll(v12Receipt).map { it.value }
            .firstOrNull { it.contains("\"leaseEpoch\"") }
        assertNotNull(leaseEpoch)
        assertFalse("leaseEpoch must be nullable", leaseEpoch!!.substringAfter("notNull").take(12).contains("true"))
        // 其余表不受迁移影响（photo_lease 全等；v12 的 upload_item 仅新增 5 列）。
        assertEquals(entity(v11, "photo_lease"), entity(v12, "photo_lease"))
        assertFalse("identityHash must differ from v11", v12.substringAfter("\"identityHash\"") == v11.substringAfter("\"identityHash\""))
    }

    @Test fun migrationNineToTenAddsHistoryOutcomeColumnDefaultingToSuccess() {
        // v0.1.4：失败的上传也进历史；既有行全部是成功项 → DEFAULT 'SUCCESS'，不触及其它表。
        assertEquals(
            "ALTER TABLE `upload_history` ADD COLUMN `outcome` TEXT NOT NULL DEFAULT 'SUCCESS'",
            VaultDatabase.MIGRATION_9_10_SQL,
        )
        val v10 = schemaJson(10)
        assertTrue("schema 10 exports upload_history.outcome", Regex("\"columnName\": \"outcome\"[^}]*\"defaultValue\": \"'SUCCESS'\"").containsMatchIn(v10))
        assertFalse("schema 9 history has no outcome", schemaJson(9).contains("\"outcome\""))
        for (table in listOf("upload_job", "upload_item", "upload_receipt", "name_high_water")) {
            fun slice(json: String) = Regex("\"tableName\": \"$table\",\\s*\"createSql\": \"[^\"]*\"").find(json)?.value
            assertNotNull(table, slice(schemaJson(9)))
            assertEquals(table, slice(schemaJson(9)), slice(v10))
        }
    }

    @Test fun migrationEightToNineAddsForeignKeyFreeUploadHistoryTable() {
        // 2026-11-04：纯展示表，无外键 → 不可能经级联影响 job/item/回执/照片/命名高水位。
        val create = VaultDatabase.MIGRATION_8_9_SQL.single { it.startsWith("CREATE TABLE IF NOT EXISTS `upload_history`") }
        assertFalse("history table must carry no foreign keys", create.contains("FOREIGN KEY", ignoreCase = true))
        assertFalse("history must not hold photo identity", create.contains("photoId"))
        assertTrue(VaultDatabase.MIGRATION_8_9_SQL.any { it.contains("index_upload_history_jobId") })
        val v9 = schemaJson(9)
        assertTrue("schema 9 exports upload_history", v9.contains("\"tableName\": \"upload_history\""))
        assertFalse("schema 8 has no upload_history", schemaJson(8).contains("upload_history"))
        // 既有表不变：v9 的 upload_job/name_high_water 定义与 v8 一致。
        for (table in listOf("upload_job", "upload_item", "upload_receipt", "name_high_water")) {
            fun slice(json: String) = Regex("\"tableName\": \"$table\",\\s*\"createSql\": \"[^\"]*\"").find(json)?.value
            assertNotNull(table, slice(schemaJson(8)))
            assertEquals(table, slice(schemaJson(8)), slice(v9))
        }
    }

    @Test fun migrationSevenToEightDropsPhotoTagTable() {
        // 2026-11-03 tag feature removal: photo_tag dropped; IF EXISTS keeps it idempotent.
        assertEquals("DROP TABLE IF EXISTS photo_tag", VaultDatabase.MIGRATION_7_8_SQL)
        val v8 = schemaJson(8)
        assertFalse("schema 8 must not contain photo_tag", v8.contains("photo_tag"))
        assertTrue("schema 7 still contains photo_tag", schemaJson(7).contains("photo_tag"))
    }

    @Test fun migrationSixToSevenAddsConflictFingerprintColumn() {
        // Guarded-replace decision window: the conflict content fingerprint "sha256|length" recorded
        // alongside conflictSeen. Nullable TEXT, no NOT NULL/default — legacy conflict rows read NULL
        // (no fingerprint guard; replace re-confirms instead of overwriting).
        assertEquals("ALTER TABLE upload_item ADD COLUMN conflictFingerprint TEXT", VaultDatabase.MIGRATION_6_7_SQL)
        val v7 = schemaJson(7)
        val item = v7.substringAfter("\"tableName\": \"upload_item\"").substringBefore("\"tableName\": \"upload_receipt\"")
        val column = Regex("\\{[^{}]*\"fieldPath[^}]*}").findAll(item).map { it.value }.firstOrNull { it.contains("\"conflictFingerprint\"") }
        assertNotNull("upload_item.conflictFingerprint must be exported", column)
        assertFalse("conflictFingerprint must be nullable", column!!.substringAfter("notNull").take(12).contains("true"))
    }

    @Test fun migrationFiveToSixAddsImmutableTargetIdReference() {
        // M2 edit-bypass fix: upload_job gains the immutable targetId config reference. Nullable TEXT,
        // no NOT NULL/default — every pre-v6 row reads targetId = NULL (unknown identity). The DDL stays
        // a pure schema change; the identity backfill is a separate data statement (see below).
        assertEquals(
            listOf(
                "ALTER TABLE upload_job ADD COLUMN targetId TEXT",
                "CREATE INDEX IF NOT EXISTS index_upload_job_targetId ON upload_job(targetId)",
            ),
            VaultDatabase.MIGRATION_5_6_SQL,
        )
    }

    @Test fun migrationFiveToSixBackfillProvesIdentityOnlyForUnambiguousOpenReferences() {
        val sql = VaultDatabase.MIGRATION_5_6_BACKFILL_SQL
        // Only jobs that still HOLD their config reference: the active states plus FAILED+RENAME_ISSUED
        // (an unresolved rename is not a safe terminal state).
        assertTrue(sql.contains("state IN ('QUEUED','STAGED','TRANSFERRING','CONFLICT_WAITING','RECONCILIATION_REQUIRED')"))
        assertTrue(sql.contains("OR (state = 'FAILED' AND phase = 'RENAME_ISSUED')"))
        // Case-sensitive LITERAL serverId|share|path prefix proof — instr(...) = 1, NOT a LIKE pattern
        // (share/path may legally contain `_`/`%`, and SQLite LIKE folds ASCII case), and ONLY when
        // exactly one target row matches . Assignment and COUNT share the same predicate.
        assertTrue(sql.contains("instr(upload_job.targetSnapshot, t.serverId || '|' || t.shareName || '|' || t.relativePath || '|') = 1"))
        assertTrue(sql.contains("instr(upload_job.targetSnapshot, t2.serverId || '|' || t2.shareName || '|' || t2.relativePath || '|') = 1"))
        assertFalse("prefix proof must not use LIKE pattern semantics", sql.contains("LIKE"))
        assertTrue(sql.endsWith("= 1"))
        assertTrue(sql.contains("WHERE targetId IS NULL"))
    }

    @Test fun exportedSchemaSixContainsJobTargetIdAndIndex() {
        val v6 = schemaJson(6)
        val job = v6.substringAfter("\"tableName\": \"upload_job\"").substringBefore("\"tableName\": \"upload_item\"")
        val column = Regex("\\{[^{}]*\"fieldPath[^}]*}").findAll(job).map { it.value }.firstOrNull { it.contains("\"targetId\"") }
        assertNotNull("upload_job.targetId must be exported", column)
        assertFalse("targetId must be nullable", column!!.substringAfter("notNull").take(12).contains("true"))
        assertTrue("targetId index must be exported", v6.contains("\"name\": \"index_upload_job_targetId\""))
        assertFalse("identityHash must differ from v5", v6.substringAfter("\"identityHash\"") == schemaJson(5).substringAfter("\"identityHash\""))
    }

    private fun schemaJson(version: Int): String {
        val file = File(schemaDir, "$version.json")
        assertTrue("missing exported schema ${file.path} (run :storage:kspDebugKotlin first)", file.isFile)
        return file.readText()
    }

    private fun photoColumns(schema: String): List<String> {
        val photo = schema.substringAfter("\"tableName\": \"photo\"").substringBefore("\"tableName\": \"asset\"")
        return Regex("\\{[^{}]*\"fieldPath[^}]*}").findAll(photo).map { it.value }.toList()
    }
}
