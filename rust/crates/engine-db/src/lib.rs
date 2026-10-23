//! SQLite registry. Rust is the only writer. JNI does not receive SQL.

mod registry;
mod schema;

use engine_core::EngineError;
use rusqlite::ErrorCode;

pub use registry::{
    CommitMetadata, DemotedSlot, InstallRecord, LaunchGrant, LaunchPayload, RecoveryReport,
    Registry, RevisionRefs, RevisionSpec, SpaceRecord, StagingTicket, UninstallOutcome,
};

pub(crate) fn map_sql(error: rusqlite::Error) -> EngineError {
    match &error {
        rusqlite::Error::SqliteFailure(code, _) if code.code == ErrorCode::ConstraintViolation => {
            EngineError::conflict(format!("sqlite constraint: {error}"))
        }
        _ => EngineError::internal(format!("sqlite: {error}")),
    }
}
