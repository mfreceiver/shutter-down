# SPDX-License-Identifier: GPL-3.0-only
"""Host SQLite tests of the EXACT production trigger strings, not Room/Android/device proof.
Run: python3 storage/src/test/python/vault_constraints_test.py
Only in-memory SQLite and TemporaryDirectory files are used; no user vault is opened.
"""
from pathlib import Path
import json
import re
import sqlite3
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing, contextmanager

STORAGE = Path(__file__).resolve().parents[3]
SOURCE = STORAGE / "src/main/kotlin/cn/vectory/shutterdown/storage/VaultConstraints.kt"
ROOM_SCHEMA = STORAGE / "schemas/cn.vectory.shutterdown.storage.VaultDatabase/13.json"
TRIGGERS = re.findall(r'^        "(CREATE TRIGGER[^"\n]+)",$', SOURCE.read_text(encoding="utf-8"), re.MULTILINE)
DDL = """
CREATE TABLE naming_namespace(id INTEGER PRIMARY KEY, policy TEXT NOT NULL);
CREATE TABLE name_high_water(bucket TEXT PRIMARY KEY, highWater INTEGER NOT NULL);
CREATE TABLE photo(id TEXT PRIMARY KEY, originalAssetId TEXT NOT NULL UNIQUE, processedAssetId TEXT UNIQUE,
 revision INTEGER NOT NULL DEFAULT 0, leaseEpoch INTEGER NOT NULL DEFAULT 0, libraryState TEXT NOT NULL DEFAULT 'ACTIVE', uploadedAt INTEGER);
CREATE TABLE asset(id TEXT PRIMARY KEY,photoId TEXT NOT NULL,kind TEXT NOT NULL,mime TEXT,width INTEGER NOT NULL,height INTEGER NOT NULL,
 orientation INTEGER NOT NULL,sha256 TEXT NOT NULL,length INTEGER NOT NULL);
CREATE TABLE photo_upload_name(photoId TEXT PRIMARY KEY,bucket TEXT NOT NULL,seq INTEGER NOT NULL,plannedName TEXT NOT NULL UNIQUE,UNIQUE(bucket,seq));
CREATE TABLE import_item(photoId TEXT PRIMARY KEY,requestInFlight INTEGER NOT NULL,requestToken TEXT,requestCreatedAt INTEGER);
CREATE TABLE photo_lease(photoId TEXT PRIMARY KEY,holder TEXT NOT NULL,holderRef TEXT NOT NULL,epoch INTEGER NOT NULL,expiresAt INTEGER);
CREATE TABLE upload_item(id TEXT PRIMARY KEY,photoId TEXT,revision INTEGER NOT NULL DEFAULT 0,finalName TEXT,
 state TEXT NOT NULL DEFAULT 'QUEUED',phase TEXT NOT NULL DEFAULT 'NONE',attempt INTEGER NOT NULL DEFAULT 0,epoch INTEGER NOT NULL DEFAULT 1,
 crcRenamed INTEGER NOT NULL DEFAULT 0,stagedName TEXT,sha256 TEXT,length INTEGER,crc32 TEXT,stagePending INTEGER NOT NULL DEFAULT 0);
CREATE TABLE upload_receipt(itemId TEXT PRIMARY KEY,photoId TEXT,revision INTEGER,outputName TEXT,sha256 TEXT,length INTEGER,remoteFileId TEXT,timeState TEXT,uploadedAt INTEGER);
"""
def install(connection):
    connection.execute("PRAGMA recursive_triggers=ON")
    with connection:
        for sql in TRIGGERS:
            name = re.match(r'CREATE TRIGGER IF NOT EXISTS ([a-z_]+) ', sql).group(1)
            connection.execute("DROP TRIGGER IF EXISTS " + name)
            connection.execute(sql)

@contextmanager
def database(path=":memory:"):
    with closing(sqlite3.connect(path, timeout=30)) as connection:
        connection.executescript(DDL)
        install(connection)
        with connection:
            yield connection

class ConstraintsTest(unittest.TestCase):
    def test_exact_triggers_loaded(self):
        self.assertEqual(27, len(TRIGGERS))
        with database() as c:
            installed = c.execute("SELECT name FROM sqlite_master WHERE type='trigger'").fetchall()
            self.assertEqual(len(TRIGGERS), len(installed))

    def test_trigger_fixture_matches_room_v13_table_and_column_names(self):
        schema = json.loads(ROOM_SCHEMA.read_text(encoding="utf-8"))["database"]
        self.assertEqual(13, schema["version"])
        room_columns = {
            entity["tableName"]: {field["columnName"] for field in entity["fields"]}
            for entity in schema["entities"]
        }
        with database() as c:
            tables = c.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()
            fixture_columns = {
                table: {name for (name,) in c.execute("SELECT name FROM pragma_table_info(?)", (table,))}
                for (table,) in tables
            }
            for table, columns in fixture_columns.items():
                with self.subTest(table=table):
                    self.assertIn(table, room_columns)
                    # The fixture projects only the columns needed by the trigger tests.
                    self.assertLessEqual(columns, room_columns[table])

            installed = {name for (name,) in c.execute("SELECT name FROM sqlite_master WHERE type='trigger'")}
            compiled = set()

            def record_trigger(_action, _arg1, _arg2, _database, trigger):
                if trigger is not None:
                    compiled.add(trigger)
                return sqlite3.SQLITE_OK

            # CREATE TRIGGER accepts unresolved references and silently ignores unknown UPDATE OF
            # columns. Compile each write type and require every installed trigger to participate.
            c.set_authorizer(record_trigger)
            for table, columns in fixture_columns.items():
                assignments = ", ".join(f'"{column}"=NULL' for column in sorted(columns))
                c.execute(f'EXPLAIN INSERT INTO "{table}" DEFAULT VALUES').fetchall()
                c.execute(f'EXPLAIN UPDATE "{table}" SET {assignments}').fetchall()
                c.execute(f'EXPLAIN DELETE FROM "{table}"').fetchall()
            self.assertEqual(installed, compiled)

    def test_null_digest_insert_update_and_hex_are_rejected(self):
        with database() as c:
            for state in ("STAGED", "SUCCEEDED", "COMMITTED_TIME_UNKNOWN"):
                with self.assertRaises(sqlite3.IntegrityError):
                    c.execute("INSERT INTO upload_item(id,state,stagedName) VALUES('bad',?,'owned')", (state,))
            c.execute("INSERT INTO upload_item(id) VALUES('queued')")
            with self.assertRaises(sqlite3.IntegrityError):
                c.execute("UPDATE upload_item SET state='STAGED',stagedName='owned' WHERE id='queued'")
            for sha, crc in (("x" * 64, "12345678"), ("0" * 64, "xxxxxxxx")):
                with self.assertRaises(sqlite3.IntegrityError):
                    c.execute("UPDATE upload_item SET state='STAGED',stagedName='owned',sha256=?,length=1,crc32=? WHERE id='queued'", (sha, crc))
            c.execute("UPDATE upload_item SET state='STAGED',stagedName='owned',sha256=?,length=1,crc32='12345678' WHERE id='queued'", ("0" * 64,))
            with self.assertRaises(sqlite3.IntegrityError):
                c.execute("UPDATE upload_item SET sha256=? WHERE id='queued'", ("1" * 64,))
    def test_reopen_replaces_old_same_named_trigger_and_preserves_ledger(self):
        with tempfile.TemporaryDirectory(prefix="shutter-down-trigger-") as directory:
            path = str(Path(directory) / "vault-test.db")
            with database(path) as c:
                c.execute("INSERT INTO name_high_water VALUES('second',7)")
                c.execute("DROP TRIGGER upload_staged_insert")
                c.execute("CREATE TRIGGER upload_staged_insert BEFORE INSERT ON upload_item WHEN 0 BEGIN SELECT RAISE(ABORT,'old'); END")
            with closing(sqlite3.connect(path)) as c, c:
                install(c)
                with self.assertRaises(sqlite3.IntegrityError):
                    c.execute("INSERT INTO upload_item(id,state,stagedName) VALUES('bad','STAGED','owned')")
                self.assertEqual(7, c.execute("SELECT highWater FROM name_high_water").fetchone()[0])
    def test_two_connections_counter_unique_rollback_and_no_reuse(self):
        with tempfile.TemporaryDirectory(prefix="shutter-down-name-") as directory:
            path = str(Path(directory) / "vault-test.db")
            with database(path):
                pass

            def allocate(n):
                with closing(sqlite3.connect(path, timeout=30)) as conn:
                    conn.execute("PRAGMA recursive_triggers=ON")
                    with conn:
                        conn.execute("BEGIN IMMEDIATE")
                        conn.execute("INSERT INTO name_high_water VALUES('second',1) ON CONFLICT(bucket) DO UPDATE SET highWater=highWater+1")
                        seq = conn.execute("SELECT highWater FROM name_high_water WHERE bucket='second'").fetchone()[0]
                        conn.execute("INSERT INTO photo_upload_name VALUES(?,?,?,?)", (str(n), "second", seq, f"second-{seq}.jpg"))
                    return seq

            with ThreadPoolExecutor(max_workers=8) as pool:
                self.assertEqual(set(range(1, 81)), set(pool.map(allocate, range(80))))
            with closing(sqlite3.connect(path)) as c:
                c.execute("PRAGMA recursive_triggers=ON")
                with self.assertRaises(RuntimeError):
                    with c:
                        c.execute("UPDATE name_high_water SET highWater=highWater+1")
                        raise RuntimeError("rollback")
                self.assertEqual(80, c.execute("SELECT highWater FROM name_high_water").fetchone()[0])
                with c:
                    c.execute("DELETE FROM photo_upload_name WHERE photoId='0'")
                self.assertEqual(81, allocate("late"))
                for sql in ("DELETE FROM name_high_water", "UPDATE name_high_water SET highWater=1", "INSERT OR REPLACE INTO name_high_water VALUES('second',1)"):
                    with self.assertRaises(sqlite3.IntegrityError): c.execute(sql)
    def test_source_ui_lease_protected_and_unknown_time_receipt_not_forged(self):
        with database() as c:
            c.execute("INSERT INTO photo(id,originalAssetId,leaseEpoch) VALUES('p','original',1)")
            c.execute("INSERT INTO photo_lease VALUES('p','SOURCE_DELETE_UI','token',1,NULL)")
            c.execute("INSERT INTO import_item VALUES('p',1,'token',1)")
            with self.assertRaises(sqlite3.IntegrityError): c.execute("DELETE FROM photo_lease WHERE photoId='p'")
            with self.assertRaises(sqlite3.IntegrityError): c.execute("DELETE FROM photo WHERE id='p'")
            with self.assertRaises(sqlite3.IntegrityError): c.execute("UPDATE photo SET libraryState='ARCHIVED' WHERE id='p'")
            with self.assertRaises(sqlite3.IntegrityError):
                c.execute("INSERT INTO upload_receipt VALUES('item','p',0,'name',NULL,NULL,'id','UNKNOWN',NULL)")

if __name__ == "__main__":
    unittest.main(verbosity=2)
