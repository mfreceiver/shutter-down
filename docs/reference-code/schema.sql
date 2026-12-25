-- REFERENCE DDL (SQLite) for Shutter-Down core invariants. Not a Room migration; column set is illustrative.
-- Must run as-is with sqlite3.connect(':memory:').executescript(...). Parameterised transaction examples are
-- in comments only (see "ALLOCATION TRANSACTION" below) so this script contains DDL exclusively.
PRAGMA foreign_keys = ON;

-- Logical photo. id = random UUID; never derived from file names or capture time.
CREATE TABLE photo (
  id                   TEXT NOT NULL PRIMARY KEY,
  revision             INTEGER NOT NULL DEFAULT 0 CHECK (revision >= 0),
  library_state        TEXT NOT NULL CHECK (library_state IN ('ACTIVE','UPLOADING','ARCHIVED','DELETE_QUEUED')),
  original_asset_id    TEXT NOT NULL UNIQUE,  -- read-only file, never overwritten or renamed
  processed_asset_id   TEXT UNIQUE,           -- the single logical processed version (new UUID file per save)
  capture_wall_clock   TEXT,                  -- 'uuuu-MM-ddTHH:mm:ss' as written by the camera, no zone applied
  capture_subsec       TEXT CHECK (capture_subsec IS NULL OR (capture_subsec <> '' AND capture_subsec NOT GLOB '*[^0-9]*')),
  capture_offset       TEXT,                  -- '+08:00' or NULL = unknown (never assumed UTC / device zone)
  capture_source       TEXT,
  capture_confidence   TEXT CHECK (capture_confidence IN ('CAMERA_ORIGINAL','NEEDS_USER_CONFIRMATION','USER_CONFIRMED')),
  archived_at_utc_ms   INTEGER,               -- informational only; never the retention base
  retention_from_utc_ms INTEGER,              -- copy of receipt uploadedAt; NULL = not archived or time unknown
  -- DELETE_QUEUED keeps the archive times so an interrupted cleanup can be audited/resumed; ACTIVE/UPLOADING never.
  CHECK (library_state IN ('ARCHIVED','DELETE_QUEUED') OR (archived_at_utc_ms IS NULL AND retention_from_utc_ms IS NULL)),
  CHECK (processed_asset_id IS NULL OR processed_asset_id <> original_asset_id)
);

CREATE TABLE asset (
  id            TEXT NOT NULL PRIMARY KEY,             -- UUID; private file name derives from this, not from photo names
  photo_id      TEXT NOT NULL REFERENCES photo(id) ON DELETE CASCADE,
  kind          TEXT NOT NULL CHECK (kind IN ('ORIGINAL','PROCESSED','THUMBNAIL')),
  mime          TEXT NOT NULL,
  sha256        TEXT NOT NULL CHECK (length(sha256) = 64),
  length_bytes  INTEGER NOT NULL CHECK (length_bytes > 0)
);

-- One holder per photo at a time: edit, upload freeze, source-delete dialog, cleanup, restore, logical delete.
CREATE TABLE photo_lease (
  photo_id           TEXT NOT NULL PRIMARY KEY REFERENCES photo(id) ON DELETE CASCADE,
  holder             TEXT NOT NULL CHECK (holder IN ('EDIT','UPLOAD','SOURCE_DELETE_UI','CLEANUP','RESTORE','LOGICAL_DELETE')),
  holder_ref         TEXT NOT NULL,           -- UPLOAD: the upload_item id that owns the freeze
  fencing_epoch      INTEGER NOT NULL DEFAULT 0 CHECK (fencing_epoch >= 0),  -- bumped on every re-grant
  acquired_at_utc_ms INTEGER NOT NULL,
  expires_at_utc_ms  INTEGER                  -- UI-session leases may be NULL: EDIT is released only after journal
                                              -- recovery; SOURCE_DELETE_UI persists until the system request outcome /
                                              -- in-flight state is resolved, never by timeout or process death
                                              -- (core-architecture §6)
);
-- Fenced write (contract): UPDATE upload_item SET ... WHERE id = :item AND EXISTS (SELECT 1 FROM photo_lease
--   WHERE photo_id = :photo AND holder = 'UPLOAD' AND holder_ref = :item AND fencing_epoch = :myEpoch);
--   0 rows changed = this worker was fenced out: stop, do not retry.

-- File-then-DB journal. No FK to photo: it must outlive an aborted import to clean temp files.
CREATE TABLE asset_journal (
  id                TEXT NOT NULL PRIMARY KEY,
  photo_id          TEXT NOT NULL,
  intent            TEXT NOT NULL CHECK (intent IN ('IMPORT_ORIGINAL','REPLACE_PROCESSED','REMOVE_PROCESSED')),
  base_revision     INTEGER NOT NULL,
  temp_name         TEXT,
  new_asset_id      TEXT,
  old_asset_id      TEXT,
  expected_sha256   TEXT,
  expected_length   INTEGER,
  state             TEXT NOT NULL CHECK (state IN ('STAGING','STAGED_FSYNCED','PUBLISHED','DB_COMMITTED','DONE','ABORTED'))
);

CREATE TABLE import_item (
  photo_id            TEXT NOT NULL PRIMARY KEY REFERENCES photo(id) ON DELETE CASCADE,
  source_uri          TEXT NOT NULL,
  source_evidence     TEXT NOT NULL CHECK (source_evidence IN ('MEDIASTORE_ORIGINAL_VERIFIED','UNVERIFIED')),
  imported_sha256     TEXT NOT NULL,
  imported_length     INTEGER NOT NULL,
  source_delete_state TEXT NOT NULL CHECK (source_delete_state IN ('NOT_ELIGIBLE','PENDING_REQUEST','MOVED','DENIED','UNAVAILABLE')),
  CHECK (source_delete_state NOT IN ('PENDING_REQUEST','MOVED') OR source_evidence = 'MEDIASTORE_ORIGINAL_VERIFIED')
);

-- ---------------------------------------------------------------- upload naming
-- Single row: the namespace suffix policy is fixed once. Confirmed policy (ADR-0001, Accepted 2026-10-31):
-- ALWAYS_SUFFIX = every name carries -n, a single photo is '-1'. Rejected alternatives are not storable here.
CREATE TABLE naming_namespace (
  id            INTEGER PRIMARY KEY CHECK (id = 1),
  suffix_policy TEXT NOT NULL CHECK (suffix_policy = 'ALWAYS_SUFFIX')
);

CREATE TRIGGER naming_namespace_set_once BEFORE UPDATE ON naming_namespace
BEGIN SELECT RAISE(ABORT, 'suffix policy is set once'); END;

CREATE TRIGGER naming_namespace_no_delete BEFORE DELETE ON naming_namespace
BEGIN SELECT RAISE(ABORT, 'suffix policy is set once'); END;

-- Minimal append-only counter ledger, shared by active AND archived photos and kept after photos are deleted.
-- Privacy disclosure: it retains "some photo existed at this wall-clock second" + a count; no photo/tag/credential link.
CREATE TABLE name_high_water (
  bucket     TEXT NOT NULL PRIMARY KEY CHECK (length(bucket) = 17),   -- 'uuuu-MM-dd HHmmss'
  high_water INTEGER NOT NULL CHECK (high_water >= 1)
) WITHOUT ROWID;

CREATE TRIGGER name_high_water_no_decrease BEFORE UPDATE ON name_high_water
WHEN NEW.high_water < OLD.high_water OR NEW.bucket <> OLD.bucket
BEGIN SELECT RAISE(ABORT, 'name_high_water is monotonic'); END;

CREATE TRIGGER name_high_water_no_delete BEFORE DELETE ON name_high_water
BEGIN SELECT RAISE(ABORT, 'name_high_water is append-only'); END;

CREATE TABLE photo_upload_name (
  photo_id     TEXT NOT NULL PRIMARY KEY REFERENCES photo(id) ON DELETE CASCADE,
  bucket       TEXT NOT NULL REFERENCES name_high_water(bucket),
  seq          INTEGER NOT NULL CHECK (seq >= 1),
  planned_name TEXT NOT NULL UNIQUE,
  UNIQUE (bucket, seq)
);

CREATE TRIGGER photo_upload_name_within_high_water BEFORE INSERT ON photo_upload_name
WHEN NEW.seq > (SELECT high_water FROM name_high_water WHERE bucket = NEW.bucket)
BEGIN SELECT RAISE(ABORT, 'seq beyond high_water: allocate via the ledger'); END;

CREATE TRIGGER photo_upload_name_immutable BEFORE UPDATE ON photo_upload_name
BEGIN SELECT RAISE(ABORT, 'planned upload names never change'); END;

-- ALLOCATION TRANSACTION (per new photo; whole import batch may share one transaction):
--   BEGIN IMMEDIATE;                                   -- takes the write lock up front: no lost update across processes
--   SELECT bucket, seq, planned_name FROM photo_upload_name WHERE photo_id = :photo_id;   -- hit => idempotent, reuse
--   INSERT INTO name_high_water(bucket, high_water) VALUES (:bucket, 1)
--     ON CONFLICT(bucket) DO UPDATE SET high_water = high_water + 1
--     RETURNING high_water;                            -- SQLite >= 3.35; else SELECT it inside the same transaction
--   INSERT INTO photo_upload_name(photo_id, bucket, seq, planned_name) VALUES (:photo_id, :bucket, :seq, :planned_name);
--   COMMIT;
-- Not acceptable instead: MAX(seq) over surviving photos (reuses deleted numbers), or an in-process mutex only.

-- ---------------------------------------------------------------- upload + receipt
CREATE TABLE upload_job (
  id                   TEXT NOT NULL PRIMARY KEY,
  target_snapshot_json TEXT NOT NULL,          -- frozen server/share/dir/config version; secrets by reference only
  created_at_utc_ms    INTEGER NOT NULL
);

CREATE TABLE upload_item (
  id                     TEXT NOT NULL PRIMARY KEY,
  job_id                 TEXT NOT NULL REFERENCES upload_job(id) ON DELETE CASCADE,
  photo_id               TEXT NOT NULL REFERENCES photo(id) ON DELETE CASCADE,
  photo_revision         INTEGER NOT NULL,
  planned_name           TEXT NOT NULL,          -- copied from photo_upload_name when the job is created
  final_output_name      TEXT NOT NULL,          -- = planned_name, or planned stem + '-' + crc32 + '.jpg' after user rename
  staged_name            TEXT,
  staged_sha256          TEXT CHECK (staged_sha256 IS NULL OR length(staged_sha256) = 64),
  staged_length          INTEGER,
  staged_crc32           TEXT CHECK (staged_crc32 IS NULL OR (length(staged_crc32) = 8 AND staged_crc32 NOT GLOB '*[^0-9a-f]*')),
  state                  TEXT NOT NULL CHECK (state IN ('QUEUED','STAGED','TRANSFERRING','CONFLICT_WAITING','SUCCEEDED',
                                                        'COMMITTED_TIME_UNKNOWN','RECONCILIATION_REQUIRED',
                                                        'FAILED','SKIPPED','CANCELLED')),
  commit_phase           TEXT NOT NULL CHECK (commit_phase IN ('NONE','PART_VERIFIED','RENAME_ISSUED','COMMITTED')),
  attempt                INTEGER NOT NULL DEFAULT 0 CHECK (attempt >= 0),  -- part name '.sd-<id>-<attempt>.part'
  part_file_id           TEXT,                   -- server fileId of OUR current part: the ownership proof after rename
  replace_unsupported    INTEGER NOT NULL DEFAULT 0 CHECK (replace_unsupported IN (0,1)),
  rename_issued_at_utc_ms INTEGER,               -- lower bound only; never used as uploadedAt
  crc_renamed            INTEGER NOT NULL DEFAULT 0 CHECK (crc_renamed IN (0,1)),
  conflict_remote_identity TEXT,
  UNIQUE (job_id, photo_id),
  CHECK (crc_renamed = 1 OR final_output_name = planned_name)
);

CREATE TABLE upload_receipt (
  upload_item_id     TEXT NOT NULL PRIMARY KEY REFERENCES upload_item(id) ON DELETE CASCADE,
  photo_id           TEXT NOT NULL REFERENCES photo(id) ON DELETE CASCADE,
  photo_revision     INTEGER NOT NULL,
  output_name        TEXT NOT NULL,
  sha256             TEXT NOT NULL CHECK (length(sha256) = 64),
  length_bytes       INTEGER NOT NULL,
  uploaded_at_utc_ms INTEGER,                    -- NULL = CommittedTimeUnknown: no automatic expiry
  time_state         TEXT NOT NULL CHECK (time_state IN ('KNOWN','UNKNOWN')),
  CHECK ((time_state = 'KNOWN') = (uploaded_at_utc_ms IS NOT NULL))
);

-- Per-photo cleanup steps, retried individually. No FK: the photo row is deleted by the last step.
-- name_high_water is intentionally NOT a step.
CREATE TABLE cleanup_journal (
  photo_id   TEXT NOT NULL,
  step       TEXT NOT NULL CHECK (step IN ('THUMBNAIL','CACHE','PROCESSED','ORIGINAL','DB_ROWS')),
  done       INTEGER NOT NULL DEFAULT 0 CHECK (done IN (0,1)),
  attempts   INTEGER NOT NULL DEFAULT 0,
  last_error TEXT,
  PRIMARY KEY (photo_id, step)
) WITHOUT ROWID;

-- Expiry candidates (the Kotlin RetentionPolicy re-checks clock sanity and negative age):
--   SELECT p.id FROM photo p
--   WHERE p.library_state = 'ARCHIVED' AND p.retention_from_utc_ms IS NOT NULL
--     AND NOT EXISTS (SELECT 1 FROM photo_lease l WHERE l.photo_id = p.id)
--     AND EXISTS (SELECT 1 FROM upload_receipt r WHERE r.photo_id = p.id AND r.time_state = 'KNOWN'
--                 AND r.uploaded_at_utc_ms = p.retention_from_utc_ms)
--     AND :now_utc_ms - p.retention_from_utc_ms >= 259200000;      -- 72 h; negative ages are not candidates
