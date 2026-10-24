use std::fs::{self, File, OpenOptions};
use std::io::{self, Read};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use engine_core::{EngineError, PackageId, RevisionId, SpaceId};
use engine_process::Lease;
use engine_storage::EngineLayout;
use rusqlite::params;
use sha2::{Digest, Sha256};
use zip::ZipArchive;

use super::{
    now_ms, occupies_app, sql_i64, validate_spec, Registry, RevisionSpec,
};
use crate::map_sql;

const MAX_ENTRIES: usize = 100_000;
// Bound the total expanded archive size while allowing large APKs.
const MAX_UNCOMPRESSED: u64 = 2 * 1024 * 1024 * 1024;
const MAX_NATIVE_LIB: u64 = 128 * 1024 * 1024;
const PLATFORM_SDK: i32 = 36;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct StagingTicket {
    pub id: String,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct CommitMetadata {
    pub version_code: i64,
    pub version_name: Option<String>,
    pub label: Option<String>,
    pub signer_digest: String,
    pub abi: Option<String>,
    pub min_sdk: i32,
    pub entry_class: Option<String>,
    pub activity_class: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct LaunchGrant {
    pub lease: Lease,
    pub revision_id: RevisionId,
    pub entry_class: Option<String>,
    pub activity_class: Option<String>,
}

#[derive(Clone, Debug, Default)]
pub(super) struct ManifestMeta {
    pub(super) version_name: Option<String>,
    pub(super) label: Option<String>,
    pub(super) entry_class: Option<String>,
    pub(super) activity_class: Option<String>,
    pub(super) icon_path: Option<PathBuf>,
}

pub(super) fn manifest_meta(layout: &EngineLayout, revision: &RevisionId) -> ManifestMeta {
    let dir = layout.catalog_dir(revision);
    let mut meta = ManifestMeta::default();
    if let Ok(text) = fs::read_to_string(dir.join("manifest.json")) {
        if let Ok(value) = serde_json::from_str::<serde_json::Value>(&text) {
            meta.version_name = json_string(&value, "versionName");
            meta.label = json_string(&value, "label");
            meta.entry_class = json_string(&value, "entryClass");
            meta.activity_class = json_string(&value, "activityClass");
        }
    }
    let icon = dir.join("icon.png");
    if icon.is_file() {
        meta.icon_path = Some(icon);
    }
    meta
}

fn json_string(value: &serde_json::Value, key: &str) -> Option<String> {
    value.get(key).and_then(|item| item.as_str()).map(str::to_owned)
}

impl Registry {
    pub fn begin_staging(&mut self, space: SpaceId) -> Result<StagingTicket, EngineError> {
        match self.space_state(space)? {
            Some(state) if state == "ACTIVE" => {}
            Some(_) => return Err(EngineError::conflict("space is not active")),
            None => return Err(EngineError::not_found("space not found")),
        }
        let id = new_staging_id();
        self.layout.ensure_staging(&id)?;
        let now = now_ms();
        self.conn
            .execute(
                "INSERT INTO install_jobs (id, space_id, package_name, state, error, created_at, updated_at)
                 VALUES (?1, ?2, NULL, 'STAGING', NULL, ?3, ?3)",
                params![id, sql_i64(space.get())?, now],
            )
            .map_err(map_sql)?;
        Ok(StagingTicket { id })
    }

    pub fn staging_file(&self, ticket: &StagingTicket, name: &str) -> Result<PathBuf, EngineError> {
        self.require_open_job(&ticket.id)?;
        if !is_staged_name(name) {
            return Err(EngineError::invalid("staged file name is invalid"));
        }
        let dir = self.layout.ensure_staging(&ticket.id)?;
        self.layout.resolve_within(&dir, Path::new(name))
    }

    pub fn abort_staging(&mut self, ticket: &StagingTicket) -> Result<(), EngineError> {
        self.finish_job(&ticket.id, "FAILED", Some("aborted"))?;
        let _ = self.remove_staging_dir(&ticket.id);
        Ok(())
    }

    pub fn inspect_staged_apk(&self, ticket: &StagingTicket) -> Result<String, EngineError> {
        self.require_open_job(&ticket.id)?;
        let base = self.staged_base(ticket)?;
        inspect_zip(&base)?;
        sha256_file(&base)
    }

    pub fn commit_staged(
        &mut self,
        space: SpaceId,
        ticket: &StagingTicket,
        package_name: &PackageId,
        metadata: &CommitMetadata,
    ) -> Result<(RevisionId, bool), EngineError> {
        self.require_open_job(&ticket.id)?;
        let base = match self.staged_base(ticket) {
            Ok(path) => path,
            Err(error) => {
                let _ = self.finish_job(&ticket.id, "FAILED", Some("missing base.apk"));
                return Err(error);
            }
        };
        let outcome = self.commit_verified(space, ticket, package_name, metadata, &base);
        if outcome.is_err() {
            let _ = self.finish_job(&ticket.id, "FAILED", Some("commit rejected"));
        }
        outcome
    }

    pub fn prepare_launch(
        &mut self,
        space: SpaceId,
        package_name: &PackageId,
    ) -> Result<LaunchGrant, EngineError> {
        let record = self
            .list_installed(space)?
            .into_iter()
            .find(|record| &record.package_name == package_name)
            .ok_or_else(|| EngineError::not_found("install record not found"))?;
        if self
            .slots()
            .iter()
            .any(|slot| occupies_app(slot, space, package_name))
        {
            return Err(EngineError::conflict("package already holds a slot in this space"));
        }
        let key = engine_core::ProcessKey {
            app: engine_core::AppKey {
                space_id: space,
                package_name: package_name.clone(),
            },
            process_name: engine_core::ProcessName::parse("main")?,
        };
        let lease = self.reserve(key)?;
        if !self.mark_starting(&lease)? {
            return Err(EngineError::conflict("slot did not enter STARTING"));
        }
        Ok(LaunchGrant {
            lease,
            revision_id: record.revision_id,
            entry_class: record.entry_class,
            activity_class: record.activity_class,
        })
    }

    pub fn launch_payload(
        &self,
        slot_id: u32,
        generation: u64,
    ) -> Result<Option<LaunchPayload>, EngineError> {
        let Some(slot) = self.slots().into_iter().find(|slot| slot.slot_id == slot_id) else {
            return Err(EngineError::invalid("slot id is invalid"));
        };
        if slot.generation != generation {
            return Ok(None);
        }
        if !matches!(
            slot.state,
            engine_process::SlotState::Starting | engine_process::SlotState::Active
        ) {
            return Ok(None);
        }
        let Some(process) = slot.process else {
            return Ok(None);
        };
        let record = self
            .list_installed(process.app.space_id)?
            .into_iter()
            .find(|record| record.package_name == process.app.package_name);
        let Some(record) = record else {
            return Ok(None);
        };
        let app = self
            .layout
            .app_dir(process.app.space_id, &process.app.package_name);
        let catalog = self.layout.catalog_dir(&record.revision_id);
        Ok(Some(LaunchPayload {
            space_id: process.app.space_id,
            package_name: process.app.package_name,
            revision_id: record.revision_id,
            entry_class: record.entry_class,
            activity_class: record.activity_class,
            label: record.label,
            apk_path: catalog.join("base.apk"),
            native_lib_dir: catalog.join("lib").join("arm64-v8a"),
            data_dir: app.join("data"),
            files_dir: app.join("files"),
            cache_dir: app.join("cache"),
            databases_dir: app.join("databases"),
            prefs_dir: app.join("shared_prefs"),
            icon_path: record.icon_path,
        }))
    }

    pub fn note_ready(&mut self, slot_id: u32, generation: u64) -> Result<bool, EngineError> {
        let Some(lease) = self.lease_for(slot_id, generation)? else {
            return Ok(false);
        };
        self.on_ready(&lease)
    }

    pub fn note_death(&mut self, slot_id: u32, generation: u64) -> Result<bool, EngineError> {
        let Some(lease) = self.lease_for(slot_id, generation)? else {
            return Ok(false);
        };
        self.confirm_death(lease)
    }

    /// The host has checked that this slot's process is gone.
    /// A slot still in STARTING or RESERVED is left alone: the process may not exist yet.
    pub fn confirm_process_absent(&mut self, slot_id: u32) -> Result<bool, EngineError> {
        let Some(slot) = self.slots().into_iter().find(|slot| slot.slot_id == slot_id) else {
            return Err(EngineError::invalid("slot id is invalid"));
        };
        if !matches!(
            slot.state,
            engine_process::SlotState::Active
                | engine_process::SlotState::Stopping
                | engine_process::SlotState::Failed
                | engine_process::SlotState::Dead
        ) {
            return Ok(false);
        }
        let Some(lease) = self.lease_for(slot_id, slot.generation)? else {
            return Ok(false);
        };
        self.confirm_death(lease)
    }

    fn confirm_death(&mut self, lease: Lease) -> Result<bool, EngineError> {
        let died = self.on_died(&lease)?;
        if died {
            self.release(&lease)?;
        }
        Ok(died)
    }

    pub fn note_stopping(&mut self, slot_id: u32, generation: u64) -> Result<bool, EngineError> {
        let Some(lease) = self.lease_for(slot_id, generation)? else {
            return Ok(false);
        };
        self.begin_stop(&lease)
    }

    pub fn cancel_before_start(&mut self, slot_id: u32, generation: u64) -> Result<bool, EngineError> {
        let Some(lease) = self.lease_for(slot_id, generation)? else {
            return Ok(false);
        };
        let changed = self.mutate_slots(|slots| slots.cancel_before_start(&lease))?;
        if changed {
            self.release(&lease)?;
        }
        Ok(changed)
    }

    pub(super) fn reconcile_interrupted_jobs(&mut self) -> Result<(), EngineError> {
        let staging = super::string_column(
            &self.conn,
            "SELECT id FROM install_jobs WHERE state = 'STAGING' ORDER BY id",
        )?;
        for id in staging {
            if is_staging_id(&id) {
                let _ = self.remove_staging_dir(&id);
            }
            self.finish_job(&id, "FAILED", Some("interrupted before commit"))?;
        }
        let cleanups = cleanup_rows(&self.conn)?;
        for row in cleanups {
            let space = SpaceId::new(row.space_id as u64)?;
            let package = PackageId::parse(&row.package_name)?;
            let occupied = self
                .slots()
                .iter()
                .any(|slot| occupies_app(slot, space, &package));
            if occupied {
                continue;
            }
            let _ = self.layout.remove_app_tree(space, &package);
            self.conn
                .execute(
                    "DELETE FROM space_apps WHERE space_id = ?1 AND package_name = ?2 AND state = 'REMOVING'",
                    params![row.space_id, row.package_name],
                )
                .map_err(map_sql)?;
            if let Ok(revision) = RevisionId::parse(&row.revision_id) {
                let _ = self.retire_if_unreferenced(&revision);
            }
            self.finish_job_cleanup(&row.id)?;
        }
        self.gc_unreferenced_revisions()?;
        Ok(())
    }

    fn commit_verified(
        &mut self,
        space: SpaceId,
        ticket: &StagingTicket,
        package_name: &PackageId,
        metadata: &CommitMetadata,
        base: &Path,
    ) -> Result<(RevisionId, bool), EngineError> {
        if metadata.min_sdk <= 0 || metadata.min_sdk > PLATFORM_SDK {
            return Err(EngineError::unsupported(
                "apk minSdk is outside the supported range",
            ));
        }
        validate_class(metadata.entry_class.as_deref())?;
        validate_class(metadata.activity_class.as_deref())?;
        inspect_zip(base)?;
        if metadata.version_code < 0 || metadata.signer_digest.is_empty() {
            return Err(EngineError::invalid("apk metadata is invalid"));
        }
        let digest = sha256_file(base)?;
        let revision = RevisionId::parse(&digest)?;
        let created = match self.revision_row(&revision)? {
            Some(existing) => {
                if existing.package_name != package_name.as_str()
                    || existing.signer_digest != metadata.signer_digest
                    || existing.version_code != metadata.version_code
                {
                    return Err(EngineError::conflict(
                        "revision id already belongs to different content",
                    ));
                }
                let published = self.layout.catalog_dir(&revision).join("base.apk");
                if published.is_file() && sha256_file(&published)? != digest {
                    return Err(EngineError::conflict("catalog apk does not match its revision id"));
                }
                if !published.is_file() {
                    self.write_catalog_files(ticket, &revision, package_name, metadata, base, false)?;
                }
                false
            }
            None => {
                self.write_catalog_files(ticket, &revision, package_name, metadata, base, true)?;
                true
            }
        };
        if self
            .slots()
            .iter()
            .any(|slot| occupies_app(slot, space, package_name))
        {
            return Err(EngineError::conflict(
                "stop the running process before changing this install",
            ));
        }
        self.layout.ensure_app_dirs(space, package_name)?;
        let now = now_ms();
        let updated = self
            .conn
            .execute(
                "UPDATE space_apps SET revision_id = ?1, state = 'INSTALLED', installed_at = ?2
                 WHERE space_id = ?3 AND package_name = ?4",
                params![
                    revision.as_str(),
                    now,
                    sql_i64(space.get())?,
                    package_name.as_str()
                ],
            )
            .map_err(map_sql)?;
        if updated == 0 {
            self.conn
                .execute(
                    "INSERT INTO space_apps (space_id, package_name, revision_id, state, installed_at)
                     VALUES (?1, ?2, ?3, 'INSTALLED', ?4)",
                    params![
                        sql_i64(space.get())?,
                        package_name.as_str(),
                        revision.as_str(),
                        now
                    ],
                )
                .map_err(map_sql)?;
        }
        self.finish_job(&ticket.id, "READY", None)?;
        let _ = self.remove_staging_dir(&ticket.id);
        Ok((revision, created))
    }

    fn write_catalog_files(
        &self,
        ticket: &StagingTicket,
        revision: &RevisionId,
        package_name: &PackageId,
        metadata: &CommitMetadata,
        base: &Path,
        insert_row: bool,
    ) -> Result<(), EngineError> {
        let spec = RevisionSpec {
            id: revision.clone(),
            package_name: package_name.clone(),
            version_code: metadata.version_code,
            signer_digest: metadata.signer_digest.clone(),
            abi: metadata.abi.clone(),
        };
        validate_spec(&spec)?;
        let catalog = self.layout.ensure_catalog(revision)?;
        let published = catalog.join("base.apk");
        if !published.is_file() {
            publish_readonly(base, &published)?;
        }
        extract_arm64_libs(&self.layout, &published, &catalog)?;
        let staging = self.layout.staging_dir(&ticket.id)?;
        if let Ok(entries) = fs::read_dir(&staging) {
            let splits = catalog.join("splits");
            for entry in entries.flatten() {
                let name = entry.file_name();
                let name = name.to_string_lossy();
                if name.starts_with("split-") && is_staged_name(&name) {
                    self.layout.ensure_directory(&splits)?;
                    let dest = self.layout.resolve_within(&splits, Path::new(name.as_ref()))?;
                    if !dest.exists() {
                        publish_readonly(&entry.path(), &dest)?;
                    }
                }
            }
        }
        let icon_src = self.layout.staging_dir(&ticket.id)?.join("icon.png");
        if icon_src.is_file() {
            let icon_dest = self.layout.resolve_within(&catalog, Path::new("icon.png"))?;
            if !icon_dest.exists() {
                publish_readonly(&icon_src, &icon_dest)?;
            }
        }
        let components_src = self.layout.staging_dir(&ticket.id)?.join("components.json");
        if components_src.is_file() {
            let components_dest = self.layout.resolve_within(&catalog, Path::new("components.json"))?;
            if !components_dest.exists() {
                publish_readonly(&components_src, &components_dest)?;
            }
        }
        let manifest = serde_json::json!({
            "packageName": package_name.as_str(),
            "revisionId": revision.as_str(),
            "versionCode": metadata.version_code,
            "versionName": metadata.version_name,
            "label": metadata.label,
            "signerDigest": metadata.signer_digest,
            "entryClass": metadata.entry_class,
            "activityClass": metadata.activity_class,
            "minSdk": metadata.min_sdk,
        });
        self.layout
            .write_atomic(&catalog, "manifest.json", manifest.to_string().as_bytes())?;
        if insert_row {
            let relative = format!("catalog/{}", revision.as_str());
            self.conn
                .execute(
                    "INSERT INTO revisions (id, package_name, version_code, signer_digest, abi, catalog_path, state)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, 'READY')",
                    params![
                        revision.as_str(),
                        package_name.as_str(),
                        metadata.version_code,
                        metadata.signer_digest,
                        metadata.abi,
                        relative,
                    ],
                )
                .map_err(map_sql)?;
        }
        Ok(())
    }

    fn lease_for(&self, slot_id: u32, generation: u64) -> Result<Option<Lease>, EngineError> {
        let Some(slot) = self.slots().into_iter().find(|slot| slot.slot_id == slot_id) else {
            return Err(EngineError::invalid("slot id is invalid"));
        };
        if slot.generation != generation {
            return Ok(None);
        }
        let Some(process) = slot.process else {
            return Ok(None);
        };
        Ok(Some(Lease {
            slot_id,
            generation,
            process,
        }))
    }

    fn staged_base(&self, ticket: &StagingTicket) -> Result<PathBuf, EngineError> {
        let path = self.staging_file(ticket, "base.apk")?;
        if !path.is_file() {
            return Err(EngineError::invalid("staged base.apk is missing"));
        }
        Ok(path)
    }

    fn require_open_job(&self, id: &str) -> Result<(), EngineError> {
        if !is_staging_id(id) {
            return Err(EngineError::invalid("staging id is invalid"));
        }
        let state: Option<String> = self
            .conn
            .query_row(
                "SELECT state FROM install_jobs WHERE id = ?1",
                params![id],
                |row| row.get(0),
            )
            .optional_state()?;
        match state.as_deref() {
            Some("STAGING") => Ok(()),
            Some(_) => Err(EngineError::conflict("staging job is already finished")),
            None => Err(EngineError::not_found("staging job not found")),
        }
    }

    fn finish_job(&self, id: &str, state: &str, error: Option<&str>) -> Result<(), EngineError> {
        self.conn
            .execute(
                "UPDATE install_jobs SET state = ?2, error = ?3, updated_at = ?4 WHERE id = ?1",
                params![id, state, error, now_ms()],
            )
            .map_err(map_sql)?;
        Ok(())
    }

    fn finish_job_cleanup(&self, id: &str) -> Result<(), EngineError> {
        self.conn
            .execute(
                "UPDATE cleanup_jobs SET state = 'DONE', updated_at = ?2 WHERE id = ?1",
                params![id, now_ms()],
            )
            .map_err(map_sql)?;
        Ok(())
    }

    fn remove_staging_dir(&self, id: &str) -> Result<(), EngineError> {
        if !is_staging_id(id) {
            return Err(EngineError::invalid("staging id is invalid"));
        }
        let dir = self.layout.staging_dir(id)?;
        self.layout.remove_tree(&dir)
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct LaunchPayload {
    pub space_id: SpaceId,
    pub package_name: PackageId,
    pub revision_id: RevisionId,
    pub entry_class: Option<String>,
    pub activity_class: Option<String>,
    pub label: Option<String>,
    pub apk_path: PathBuf,
    pub native_lib_dir: PathBuf,
    pub data_dir: PathBuf,
    pub files_dir: PathBuf,
    pub cache_dir: PathBuf,
    pub databases_dir: PathBuf,
    pub prefs_dir: PathBuf,
    pub icon_path: Option<PathBuf>,
}

struct CleanupRow {
    id: String,
    space_id: i64,
    package_name: String,
    revision_id: String,
}

fn cleanup_rows(conn: &rusqlite::Connection) -> Result<Vec<CleanupRow>, EngineError> {
    let mut statement = conn
        .prepare(
            "SELECT id, space_id, package_name, revision_id FROM cleanup_jobs
             WHERE state = 'PENDING' AND space_id IS NOT NULL AND package_name IS NOT NULL
               AND revision_id IS NOT NULL
             ORDER BY id",
        )
        .map_err(map_sql)?;
    let rows = statement
        .query_map([], |row| {
            Ok(CleanupRow {
                id: row.get(0)?,
                space_id: row.get(1)?,
                package_name: row.get(2)?,
                revision_id: row.get(3)?,
            })
        })
        .map_err(map_sql)?;
    let mut values = Vec::new();
    for row in rows {
        values.push(row.map_err(map_sql)?);
    }
    Ok(values)
}

trait OptionalState {
    fn optional_state(self) -> Result<Option<String>, EngineError>;
}

impl OptionalState for Result<String, rusqlite::Error> {
    fn optional_state(self) -> Result<Option<String>, EngineError> {
        match self {
            Ok(value) => Ok(Some(value)),
            Err(rusqlite::Error::QueryReturnedNoRows) => Ok(None),
            Err(error) => Err(map_sql(error)),
        }
    }
}

fn new_staging_id() -> String {
    static SEQ: AtomicU64 = AtomicU64::new(1);
    let mixed = SEQ.fetch_add(1, Ordering::Relaxed)
        ^ SystemTimeMillis::now();
    format!("s{mixed:016x}")
}

struct SystemTimeMillis;

impl SystemTimeMillis {
    fn now() -> u64 {
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|duration| duration.as_nanos() as u64)
            .unwrap_or(0)
    }
}

fn is_staging_id(id: &str) -> bool {
    let Some(rest) = id.strip_prefix('s') else {
        return false;
    };
    rest.len() == 16 && rest.bytes().all(|byte| byte.is_ascii_hexdigit())
}

fn is_staged_name(name: &str) -> bool {
    name == "base.apk"
        || name == "icon.png"
        || name == "components.json"
        || (name.starts_with("split-")
            && name.ends_with(".apk")
            && name[6..name.len() - 4]
                .bytes()
                .all(|byte| byte.is_ascii_digit())
            && name.len() > "split-.apk".len())
}

fn validate_class(raw: Option<&str>) -> Result<(), EngineError> {
    let Some(raw) = raw else {
        return Ok(());
    };
    if raw.len() > 200 || raw.contains('/') || raw.contains('\\') || raw.contains("..") {
        return Err(EngineError::invalid("class name is invalid"));
    }
    let mut segments = 0;
    for segment in raw.split('.') {
        segments += 1;
        let mut chars = segment.chars();
        let Some(first) = chars.next() else {
            return Err(EngineError::invalid("class name is invalid"));
        };
        if !(first.is_ascii_alphabetic() || first == '_' || first == '$') {
            return Err(EngineError::invalid("class name is invalid"));
        }
        if chars.any(|ch| !(ch.is_ascii_alphanumeric() || ch == '_' || ch == '$')) {
            return Err(EngineError::invalid("class name is invalid"));
        }
    }
    if segments < 2 {
        return Err(EngineError::invalid("class name is invalid"));
    }
    Ok(())
}

fn inspect_zip(path: &Path) -> Result<(), EngineError> {
    let file = File::open(path).map_err(io_error)?;
    let mut archive = ZipArchive::new(file).map_err(zip_error)?;
    if archive.len() > MAX_ENTRIES {
        return Err(EngineError::invalid(format!(
            "apk has {} zip entries, limit is {MAX_ENTRIES}",
            archive.len()
        )));
    }
    let mut total = 0u64;
    let mut saw_native = false;
    let mut saw_arm64 = false;
    for index in 0..archive.len() {
        let entry = archive.by_index(index).map_err(zip_error)?;
        let name = entry.name().to_owned();
        if name.starts_with('/') || name.contains('\\') || name.split('/').any(|part| part == "..") {
            return Err(EngineError::invalid("apk zip entry escapes its archive"));
        }
        let uncompressed = entry.size();
        let compressed = entry.compressed_size();
        total = total.saturating_add(uncompressed);
        if total > MAX_UNCOMPRESSED || uncompressed > MAX_UNCOMPRESSED {
            return Err(EngineError::invalid(format!(
                "apk uncompressed size is {total} bytes, limit is {MAX_UNCOMPRESSED}"
            )));
        }
        if compressed > 0 && uncompressed > compressed.saturating_mul(50) && uncompressed > 8 * 1024 * 1024
        {
            return Err(EngineError::invalid("apk zip compression ratio is not allowed"));
        }
        if name.starts_with("lib/") && !name.ends_with('/') {
            saw_native = true;
            if name.starts_with("lib/arm64-v8a/") {
                saw_arm64 = true;
            }
        }
    }
    if saw_native && !saw_arm64 {
        return Err(EngineError::unsupported(
            "apk native libraries do not include arm64-v8a",
        ));
    }
    Ok(())
}

fn extract_arm64_libs(layout: &EngineLayout, apk: &Path, catalog: &Path) -> Result<(), EngineError> {
    let file = File::open(apk).map_err(io_error)?;
    let mut archive = ZipArchive::new(file).map_err(zip_error)?;
    let lib_dir = catalog.join("lib").join("arm64-v8a");
    for index in 0..archive.len() {
        let mut entry = archive.by_index(index).map_err(zip_error)?;
        let name = entry.name().to_owned();
        let Some(file_name) = arm64_so_name(&name) else {
            continue;
        };
        if entry.size() > MAX_NATIVE_LIB {
            return Err(EngineError::invalid("native library is too large"));
        }
        layout.ensure_directory(&catalog.join("lib"))?;
        layout.ensure_directory(&lib_dir)?;
        let dest = layout.resolve_within(&lib_dir, Path::new(file_name))?;
        let mut output = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&dest)
            .map_err(io_error)?;
        let written = io::copy(&mut entry, &mut output).map_err(io_error)?;
        if written > MAX_NATIVE_LIB {
            return Err(EngineError::invalid("native library is too large"));
        }
        output.sync_all().map_err(io_error)?;
        let mut permissions = fs::metadata(&dest).map_err(io_error)?.permissions();
        permissions.set_readonly(true);
        fs::set_permissions(&dest, permissions).map_err(io_error)?;
    }
    Ok(())
}

fn arm64_so_name(entry: &str) -> Option<&str> {
    let name = entry.strip_prefix("lib/arm64-v8a/")?;
    if name.is_empty() || name.contains('/') || !name.ends_with(".so") {
        return None;
    }
    if !name
        .bytes()
        .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'.' | b'_' | b'-' | b'+'))
    {
        return None;
    }
    Some(name)
}

fn publish_readonly(src: &Path, dest: &Path) -> Result<(), EngineError> {
    let input = File::open(src).map_err(io_error)?;
    input.sync_all().map_err(io_error)?;
    fs::rename(src, dest).map_err(io_error)?;
    let mut permissions = fs::metadata(dest).map_err(io_error)?.permissions();
    permissions.set_readonly(true);
    fs::set_permissions(dest, permissions).map_err(io_error)?;
    Ok(())
}

fn sha256_file(path: &Path) -> Result<String, EngineError> {
    let mut file = File::open(path).map_err(io_error)?;
    let mut hasher = Sha256::new();
    let mut buffer = [0u8; 64 * 1024];
    loop {
        let read = file.read(&mut buffer).map_err(io_error)?;
        if read == 0 {
            break;
        }
        hasher.update(&buffer[..read]);
    }
    Ok(hex_encode(&hasher.finalize()))
}

fn hex_encode(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        out.push(HEX[(byte >> 4) as usize] as char);
        out.push(HEX[(byte & 0x0f) as usize] as char);
    }
    out
}

fn io_error(error: io::Error) -> EngineError {
    EngineError::internal(format!("filesystem: {error}"))
}

fn zip_error(error: zip::result::ZipError) -> EngineError {
    EngineError::invalid(format!("apk zip is invalid: {error}"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use engine_core::ErrorCode;
    use std::fs::File;
    use std::io::Write;
    use std::time::{SystemTime, UNIX_EPOCH};
    use zip::write::SimpleFileOptions;
    use zip::ZipWriter;

    fn scratch() -> PathBuf {
        let nanos = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
        let path = std::env::temp_dir().join(format!("ve-install-{}-{nanos}", std::process::id()));
        fs::create_dir_all(&path).unwrap();
        path
    }

    fn write_zip(path: &Path, name: &str, bytes: &[u8]) {
        let file = File::create(path).unwrap();
        let mut writer = ZipWriter::new(file);
        writer.start_file(name, SimpleFileOptions::default()).unwrap();
        writer.write_all(bytes).unwrap();
        writer.finish().unwrap();
    }

    fn metadata() -> CommitMetadata {
        CommitMetadata {
            version_code: 3,
            version_name: Some("1.2.3".to_owned()),
            label: Some("Demo".to_owned()),
            signer_digest: "abc123".to_owned(),
            abi: Some("arm64-v8a".to_owned()),
            min_sdk: 36,
            entry_class: Some("dev.vhyng.virtualengine.guest.demo.DemoEntry".to_owned()),
            activity_class: None,
        }
    }

    #[test]
    fn stopping_slot_without_a_process_can_be_released() {
        let root = scratch();
        let mut registry = Registry::open(&root.join("virtual-engine")).unwrap();
        let space = registry.create_space("A").unwrap();
        let package = PackageId::parse("dev.vhyng.guest.demo").unwrap();
        let key = engine_core::ProcessKey {
            app: engine_core::AppKey {
                space_id: space,
                package_name: package,
            },
            process_name: engine_core::ProcessName::parse("main").unwrap(),
        };
        let lease = registry.reserve(key).unwrap();
        registry.mark_starting(&lease).unwrap();
        assert!(!registry.confirm_process_absent(lease.slot_id).unwrap());
        assert_eq!(
            registry.delete_space(space).unwrap_err().code,
            ErrorCode::Conflict
        );
        registry.on_ready(&lease).unwrap();
        registry.begin_stop(&lease).unwrap();
        assert!(registry.confirm_process_absent(lease.slot_id).unwrap());
        registry.delete_space(space).unwrap();
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn hundreds_of_zip_entries_are_accepted() {
        let root = scratch();
        let path = root.join("many.zip");
        let file = File::create(&path).unwrap();
        let mut writer = ZipWriter::new(file);
        for index in 0..300 {
            writer
                .start_file(format!("res/entry-{index}.txt"), SimpleFileOptions::default())
                .unwrap();
            writer.write_all(b"x").unwrap();
        }
        writer.finish().unwrap();
        inspect_zip(&path).unwrap();
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn zip_slip_is_rejected_and_does_not_create_an_install() {
        let root = scratch();
        let mut registry = Registry::open(&root.join("virtual-engine")).unwrap();
        let space = registry.create_space("A").unwrap();
        let ticket = registry.begin_staging(space).unwrap();
        let base = registry.staging_file(&ticket, "base.apk").unwrap();
        write_zip(&base, "../evil.txt", b"nope");
        assert_eq!(
            registry.inspect_staged_apk(&ticket).unwrap_err().code,
            ErrorCode::InvalidArgument
        );
        assert!(registry
            .commit_staged(space, &ticket, &PackageId::parse("com.example.app").unwrap(), &metadata())
            .is_err());
        assert!(registry.list_installed(space).unwrap().is_empty());
        drop(registry);
        let registry = Registry::open(&root.join("virtual-engine")).unwrap();
        assert!(registry.list_installed(space).unwrap().is_empty());
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn two_spaces_share_one_catalog_copy() {
        let root = scratch();
        let mut registry = Registry::open(&root.join("virtual-engine")).unwrap();
        let space_a = registry.create_space("A").unwrap();
        let space_b = registry.create_space("B").unwrap();
        let package = PackageId::parse("com.example.app").unwrap();
        let ticket_a = registry.begin_staging(space_a).unwrap();
        let base_a = registry.staging_file(&ticket_a, "base.apk").unwrap();
        write_zip(&base_a, "AndroidManifest.xml", b"manifest-a");
        let (revision, created) = registry
            .commit_staged(space_a, &ticket_a, &package, &metadata())
            .unwrap();
        assert!(created);
        let ticket_b = registry.begin_staging(space_b).unwrap();
        let base_b = registry.staging_file(&ticket_b, "base.apk").unwrap();
        write_zip(&base_b, "AndroidManifest.xml", b"manifest-a");
        let (again, created_again) = registry
            .commit_staged(space_b, &ticket_b, &package, &metadata())
            .unwrap();
        assert_eq!(revision, again);
        assert!(!created_again);
        let catalogs = fs::read_dir(registry.layout().root().join("catalog")).unwrap().count();
        assert_eq!(catalogs, 1);
        assert_eq!(registry.list_installed(space_a).unwrap().len(), 1);
        assert_eq!(registry.list_installed(space_b).unwrap()[0].label.as_deref(), Some("Demo"));
        registry.uninstall(space_a, &package, false).unwrap();
        assert!(registry.layout().catalog_dir(&revision).join("base.apk").is_file());
        assert!(registry.layout().app_dir(space_b, &package).join("data").is_dir());
        let _ = fs::remove_dir_all(&root);
    }
}
