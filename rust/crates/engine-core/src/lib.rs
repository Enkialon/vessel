//! Domain types for the virtual engine.
//!
//! Identity and the JNI error contract live here. Directory layout, the
//! registry, and the slot state machine live in their own crates.

mod error;
mod id;
mod identity;
mod probe;

pub use error::{EngineError, ErrorCode};
pub use id::{
    parse_process_name, parse_revision_id, parse_space_name, AppKey, PackageId, ProcessKey,
    ProcessName, RevisionId, SpaceId,
};
pub use identity::{
    handshake, BackendBoundary, CapabilityStatus, Handshake, RuntimeBackend, CORE_VERSION,
};
pub use probe::invoke_probe;
