use rusqlite::{params, Connection};

use crate::map_sql;
use engine_core::EngineError;

const MIGRATION_1: &str = r#"
CREATE TABLE schema_migrations (
  version INTEGER PRIMARY KEY,
  applied_at INTEGER NOT NULL
);

CREATE TABLE spaces (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  display_name TEXT NOT NULL,
  state TEXT NOT NULL CHECK (state IN ('ACTIVE','DISABLED','DELETING')),
  created_at INTEGER NOT NULL
);

CREATE TABLE revisions (
  id TEXT PRIMARY KEY,
  package_name TEXT NOT NULL,
  version_code INTEGER NOT NULL,
  signer_digest TEXT NOT NULL,
  abi TEXT,
  catalog_path TEXT NOT NULL UNIQUE,
  state TEXT NOT NULL CHECK (state IN ('STAGED','READY','RETIRED'))
);

CREATE TABLE space_apps (
  space_id INTEGER NOT NULL REFERENCES spaces(id) ON DELETE CASCADE,
  package_name TEXT NOT NULL,
  revision_id TEXT NOT NULL REFERENCES revisions(id),
  state TEXT NOT NULL CHECK (state IN ('INSTALLED','UPDATING','REMOVING')),
  installed_at INTEGER NOT NULL,
  PRIMARY KEY (space_id, package_name)
);

CREATE TABLE process_lease (
  slot_id INTEGER PRIMARY KEY CHECK (slot_id >= 0 AND slot_id < 4),
  generation INTEGER NOT NULL,
  space_id INTEGER,
  package_name TEXT,
  guest_process_name TEXT,
  state TEXT NOT NULL CHECK (state IN ('FREE','RESERVED','STARTING','ACTIVE','STOPPING','DEAD','FAILED')),
  heartbeat_at INTEGER,
  death_confirmed INTEGER NOT NULL DEFAULT 0 CHECK (death_confirmed IN (0, 1)),
  in_flight INTEGER NOT NULL DEFAULT 0 CHECK (in_flight IN (0, 1)),
  UNIQUE(space_id, package_name, guest_process_name)
);

CREATE TABLE install_jobs (
  id TEXT PRIMARY KEY,
  space_id INTEGER,
  package_name TEXT,
  state TEXT NOT NULL CHECK (state IN ('STAGING','READY','FAILED','ABORTED')),
  error TEXT,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);

CREATE TABLE cleanup_jobs (
  id TEXT PRIMARY KEY,
  space_id INTEGER,
  package_name TEXT,
  revision_id TEXT,
  state TEXT NOT NULL CHECK (state IN ('PENDING','DONE','FAILED')),
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);

CREATE INDEX idx_space_apps_revision ON space_apps(revision_id);

INSERT INTO process_lease (slot_id, generation, state, death_confirmed, in_flight) VALUES
  (0, 0, 'FREE', 0, 0),
  (1, 0, 'FREE', 0, 0),
  (2, 0, 'FREE', 0, 0),
  (3, 0, 'FREE', 0, 0);
"#;

pub fn migrate(conn: &mut Connection, now_ms: i64) -> Result<(), EngineError> {
    if !table_exists(conn, "schema_migrations")? {
        let tx = conn.transaction().map_err(map_sql)?;
        tx.execute_batch(MIGRATION_1).map_err(map_sql)?;
        tx.execute(
            "INSERT INTO schema_migrations (version, applied_at) VALUES (1, ?1)",
            params![now_ms],
        )
        .map_err(map_sql)?;
        tx.commit().map_err(map_sql)?;
        return Ok(());
    }
    let version: i64 = conn
        .query_row(
            "SELECT COALESCE(MAX(version), 0) FROM schema_migrations",
            [],
            |row| row.get(0),
        )
        .map_err(map_sql)?;
    if version != 1 {
        return Err(EngineError::internal(format!(
            "unsupported registry schema version {version}"
        )));
    }
    Ok(())
}

fn table_exists(conn: &Connection, name: &str) -> Result<bool, EngineError> {
    let count: i64 = conn
        .query_row(
            "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = ?1",
            params![name],
            |row| row.get(0),
        )
        .map_err(map_sql)?;
    Ok(count > 0)
}
