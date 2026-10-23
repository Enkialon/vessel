use std::path::{Path, PathBuf};

#[path = "install.rs"]
mod install;

pub use install::{CommitMetadata, LaunchGrant, LaunchPayload, StagingTicket};
use std::time::{SystemTime, UNIX_EPOCH};

use engine_core::{
    parse_space_name, AppKey, EngineError, PackageId, ProcessKey, ProcessName, RevisionId, SpaceId,
};
use engine_process::{Lease, SlotPool, SlotSnapshot, SlotState, SLOT_COUNT};
use engine_storage::EngineLayout;
use rusqlite::{params, Connection, OptionalExtension};

use crate::map_sql;
use crate::schema::migrate;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SpaceRecord {
    pub id: SpaceId,
    pub name: String,
    pub state: String,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct InstallRecord {
    pub space_id: SpaceId,
    pub package_name: PackageId,
    pub revision_id: RevisionId,
    pub version_code: i64,
    pub version_name: Option<String>,
    pub label: Option<String>,
    pub entry_class: Option<String>,
    pub activity_class: Option<String>,
    pub icon_path: Option<PathBuf>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RevisionSpec {
    pub id: RevisionId,
    pub package_name: PackageId,
    pub version_code: i64,
    pub signer_digest: String,
    pub abi: Option<String>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct RevisionRefs {
    pub space_apps: u64,
    pub active_slots: u64,
}

impl RevisionRefs {
    pub fn is_clear(self) -> bool {
        self.space_apps == 0 && self.active_slots == 0
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct UninstallOutcome {
    pub removed: bool,
    pub data_deleted: bool,
    pub revision_retained: bool,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DemotedSlot {
    pub slot_id: u32,
    pub previous_state: SlotState,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RecoveryReport {
    pub demoted_slots: Vec<DemotedSlot>,
    pub pending_install_jobs: Vec<String>,
    pub pending_cleanup_jobs: Vec<String>,
    pub deleting_spaces: Vec<u64>,
}

pub struct Registry {
    layout: EngineLayout,
    conn: Connection,
    slots: SlotPool,
    recovery: RecoveryReport,
}

impl Drop for Registry {
    fn drop(&mut self) {
        let _ = self
            .conn
            .query_row("PRAGMA wal_checkpoint(TRUNCATE)", [], |_| Ok(()));
    }
}

impl Registry {
    pub fn open(root: &Path) -> Result<Self, EngineError> {
        let layout = EngineLayout::open(root)?;
        let mut conn = Connection::open(layout.registry_db()).map_err(map_sql)?;
        conn.busy_timeout(std::time::Duration::from_secs(5))
            .map_err(map_sql)?;
        conn.pragma_update(None, "foreign_keys", 1)
            .map_err(map_sql)?;
        conn.pragma_update(None, "journal_mode", "WAL")
            .map_err(map_sql)?;
        migrate(&mut conn, now_ms())?;
        let mut slots = load_slots(&conn)?;
        let demoted = slots.demote_unconfirmed();
        persist_slots(&conn, &slots)?;
        let recovery = RecoveryReport {
            demoted_slots: demoted
                .into_iter()
                .map(|(slot_id, previous_state)| DemotedSlot {
                    slot_id,
                    previous_state,
                })
                .collect(),
            pending_install_jobs: string_column(
                &conn,
                "SELECT id FROM install_jobs WHERE state = 'STAGING' ORDER BY created_at, id",
            )?,
            pending_cleanup_jobs: string_column(
                &conn,
                "SELECT id FROM cleanup_jobs WHERE state = 'PENDING' ORDER BY created_at, id",
            )?,
            deleting_spaces: id_column(
                &conn,
                "SELECT id FROM spaces WHERE state = 'DELETING' ORDER BY id",
            )?,
        };
        let mut registry = Self {
            layout,
            conn,
            slots,
            recovery,
        };
        registry.reconcile_interrupted_jobs()?;
        Ok(registry)
    }

    pub fn root(&self) -> &Path {
        self.layout.root()
    }

    pub fn layout(&self) -> &EngineLayout {
        &self.layout
    }

    pub fn recovery_report(&self) -> &RecoveryReport {
        &self.recovery
    }

    pub fn slots(&self) -> Vec<SlotSnapshot> {
        self.slots.snapshot()
    }

    pub fn confirmed_running(&self) -> Vec<Lease> {
        self.slots.confirmed_running()
    }

    pub fn create_space(&mut self, name: &str) -> Result<SpaceId, EngineError> {
        let name = parse_space_name(name)?;
        let layout = &self.layout;
        let tx = self.conn.transaction().map_err(map_sql)?;
        tx.execute(
            "INSERT INTO spaces (display_name, state, created_at) VALUES (?1, 'ACTIVE', ?2)",
            params![name, now_ms()],
        )
        .map_err(map_sql)?;
        let id = SpaceId::new(tx.last_insert_rowid() as u64)?;
        if let Err(error) = layout.ensure_space(id) {
            let _ = layout.remove_space_tree(id);
            return Err(error);
        }
        tx.commit().map_err(map_sql)?;
        Ok(id)
    }

    pub fn list_spaces(&self) -> Result<Vec<SpaceRecord>, EngineError> {
        let mut statement = self
            .conn
            .prepare("SELECT id, display_name, state FROM spaces ORDER BY id")
            .map_err(map_sql)?;
        let rows = statement
            .query_map([], |row| {
                Ok((
                    row.get::<_, i64>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, String>(2)?,
                ))
            })
            .map_err(map_sql)?;
        let mut spaces = Vec::new();
        for row in rows {
            let (id, name, state) = row.map_err(map_sql)?;
            spaces.push(SpaceRecord {
                id: SpaceId::new(id as u64)?,
                name,
                state,
            });
        }
        Ok(spaces)
    }

    pub fn delete_space(&mut self, id: SpaceId) -> Result<(), EngineError> {
        let state = self.space_state(id)?;
        if state.is_none() {
            return Err(EngineError::not_found("space not found"));
        }
        if self
            .slots
            .snapshot()
            .iter()
            .any(|slot| occupies_space(slot, id))
        {
            return Err(EngineError::conflict(
                "space still has an occupied slot; confirm the process has exited before deleting it",
            ));
        }
        let revisions = self.revision_ids_for_space(id)?;
        self.conn
            .execute(
                "UPDATE spaces SET state = 'DELETING' WHERE id = ?1",
                params![sql_i64(id.get())?],
            )
            .map_err(map_sql)?;
        self.layout.remove_space_tree(id)?;
        self.conn
            .execute(
                "DELETE FROM spaces WHERE id = ?1",
                params![sql_i64(id.get())?],
            )
            .map_err(map_sql)?;
        for revision in revisions {
            self.retire_if_unreferenced(&revision)?;
        }
        self.gc_unreferenced_revisions()?;
        Ok(())
    }

    /// Records an already-identified revision and creates that space's data directories.
    /// This does not copy or open an APK.
    pub fn bind_revision(
        &mut self,
        space: SpaceId,
        spec: &RevisionSpec,
    ) -> Result<bool, EngineError> {
        validate_spec(spec)?;
        match self.space_state(space)? {
            Some(state) if state == "ACTIVE" => {}
            Some(_) => return Err(EngineError::conflict("space is not active")),
            None => return Err(EngineError::not_found("space not found")),
        }
        if self.space_app_state(space, &spec.package_name)?.is_some() {
            return Err(EngineError::conflict(
                "this space already has an install record for the package",
            ));
        }
        if let Some(existing) = self.revision_row(&spec.id)? {
            if existing.package_name != spec.package_name.as_str()
                || existing.signer_digest != spec.signer_digest
                || existing.version_code != spec.version_code
            {
                return Err(EngineError::conflict(
                    "revision id already belongs to different content",
                ));
            }
        }
        let created = self.revision_row(&spec.id)?.is_none();
        let job_id = format!(
            "install-{}-{}-{}",
            space.get(),
            spec.package_name.as_str(),
            now_ms()
        );
        let now = now_ms();
        self.conn
            .execute(
                "INSERT INTO install_jobs (id, space_id, package_name, state, error, created_at, updated_at)
                 VALUES (?1, ?2, ?3, 'STAGING', NULL, ?4, ?4)",
                params![job_id, sql_i64(space.get())?, spec.package_name.as_str(), now],
            )
            .map_err(map_sql)?;
        let catalog = self.layout.ensure_catalog(&spec.id)?;
        self.layout.ensure_app_dirs(space, &spec.package_name)?;
        if created {
            let manifest = serde_json::json!({
                "packageName": spec.package_name.as_str(),
                "revisionId": spec.id.as_str(),
                "versionCode": spec.version_code,
                "signerDigest": spec.signer_digest,
            });
            self.layout
                .write_atomic(&catalog, "manifest.json", manifest.to_string().as_bytes())?;
            let relative = format!("catalog/{}", spec.id.as_str());
            self.conn
                .execute(
                    "INSERT INTO revisions (id, package_name, version_code, signer_digest, abi, catalog_path, state)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, 'READY')",
                    params![
                        spec.id.as_str(),
                        spec.package_name.as_str(),
                        spec.version_code,
                        spec.signer_digest,
                        spec.abi,
                        relative,
                    ],
                )
                .map_err(map_sql)?;
        }
        self.conn
            .execute(
                "INSERT INTO space_apps (space_id, package_name, revision_id, state, installed_at)
                 VALUES (?1, ?2, ?3, 'INSTALLED', ?4)",
                params![
                    sql_i64(space.get())?,
                    spec.package_name.as_str(),
                    spec.id.as_str(),
                    now
                ],
            )
            .map_err(map_sql)?;
        self.conn
            .execute(
                "UPDATE install_jobs SET state = 'READY', updated_at = ?2 WHERE id = ?1",
                params![job_id, now_ms()],
            )
            .map_err(map_sql)?;
        Ok(created)
    }

    pub fn list_installed(&self, space: SpaceId) -> Result<Vec<InstallRecord>, EngineError> {
        if self.space_state(space)?.is_none() {
            return Err(EngineError::not_found("space not found"));
        }
        let mut statement = self
            .conn
            .prepare(
                "SELECT sa.space_id, sa.package_name, sa.revision_id, r.version_code
                 FROM space_apps sa
                 JOIN revisions r ON r.id = sa.revision_id
                 WHERE sa.space_id = ?1 AND sa.state = 'INSTALLED'
                 ORDER BY sa.package_name",
            )
            .map_err(map_sql)?;
        let rows = statement
            .query_map(params![sql_i64(space.get())?], |row| {
                Ok((
                    row.get::<_, i64>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, String>(2)?,
                    row.get::<_, i64>(3)?,
                ))
            })
            .map_err(map_sql)?;
        let mut apps = Vec::new();
        for row in rows {
            let (space_id, package_name, revision_id, version_code) = row.map_err(map_sql)?;
            let revision_id = RevisionId::parse(&revision_id)?;
            let meta = install::manifest_meta(&self.layout, &revision_id);
            apps.push(InstallRecord {
                space_id: SpaceId::new(space_id as u64)?,
                package_name: PackageId::parse(&package_name)?,
                revision_id,
                version_code,
                version_name: meta.version_name,
                label: meta.label,
                entry_class: meta.entry_class,
                activity_class: meta.activity_class,
                icon_path: meta.icon_path,
            });
        }
        Ok(apps)
    }

    pub fn revision_refs(&self, revision: &RevisionId) -> Result<RevisionRefs, EngineError> {
        let space_apps: i64 = self
            .conn
            .query_row(
                "SELECT COUNT(*) FROM space_apps WHERE revision_id = ?1",
                params![revision.as_str()],
                |row| row.get(0),
            )
            .map_err(map_sql)?;
        let active_slots: i64 = self
            .conn
            .query_row(
                "SELECT COUNT(*)
                 FROM process_lease pl
                 JOIN space_apps sa
                   ON sa.space_id = pl.space_id AND sa.package_name = pl.package_name
                 WHERE sa.revision_id = ?1 AND pl.state != 'FREE'",
                params![revision.as_str()],
                |row| row.get(0),
            )
            .map_err(map_sql)?;
        Ok(RevisionRefs {
            space_apps: space_apps as u64,
            active_slots: active_slots as u64,
        })
    }

    pub fn uninstall(
        &mut self,
        space: SpaceId,
        package: &PackageId,
        keep_data: bool,
    ) -> Result<UninstallOutcome, EngineError> {
        let Some(app_state) = self.space_app_state(space, package)? else {
            return Err(EngineError::not_found("install record not found"));
        };
        if self
            .slots
            .snapshot()
            .iter()
            .any(|slot| occupies_app(slot, space, package))
        {
            return Err(EngineError::conflict(
                "stop the running process before uninstalling",
            ));
        }
        let revision = self.app_revision(space, package)?;
        let now = now_ms();
        let job_id = format!("cleanup-{}-{}-{now}", space.get(), package.as_str());
        self.conn
            .execute(
                "UPDATE space_apps SET state = 'REMOVING' WHERE space_id = ?1 AND package_name = ?2",
                params![sql_i64(space.get())?, package.as_str()],
            )
            .map_err(map_sql)?;
        self.conn
            .execute(
                "INSERT INTO cleanup_jobs (id, space_id, package_name, revision_id, state, created_at, updated_at)
                 VALUES (?1, ?2, ?3, ?4, 'PENDING', ?5, ?5)",
                params![
                    job_id,
                    sql_i64(space.get())?,
                    package.as_str(),
                    revision.as_str(),
                    now
                ],
            )
            .map_err(map_sql)?;
        if !keep_data {
            self.layout.remove_app_tree(space, package)?;
        }
        self.conn
            .execute(
                "DELETE FROM space_apps WHERE space_id = ?1 AND package_name = ?2",
                params![sql_i64(space.get())?, package.as_str()],
            )
            .map_err(map_sql)?;
        let retired = self.retire_if_unreferenced(&revision)?;
        self.conn
            .execute(
                "UPDATE cleanup_jobs SET state = 'DONE', updated_at = ?2 WHERE id = ?1",
                params![job_id, now_ms()],
            )
            .map_err(map_sql)?;
        if retired {
            self.gc_unreferenced_revisions()?;
        }
        let _ = app_state;
        let retained = self.layout.catalog_dir(&revision).exists();
        Ok(UninstallOutcome {
            removed: true,
            data_deleted: !keep_data,
            revision_retained: retained,
        })
    }

    pub fn gc_unreferenced_revisions(&mut self) -> Result<Vec<RevisionId>, EngineError> {
        let ids = string_column(
            &self.conn,
            "SELECT id FROM revisions WHERE state = 'RETIRED' ORDER BY id",
        )?;
        let mut removed = Vec::new();
        for id in ids {
            let revision = RevisionId::parse(&id)?;
            if self.revision_refs(&revision)?.is_clear() {
                self.layout.remove_catalog(&revision)?;
                self.conn
                    .execute(
                        "DELETE FROM revisions WHERE id = ?1",
                        params![revision.as_str()],
                    )
                    .map_err(map_sql)?;
                removed.push(revision);
            }
        }
        Ok(removed)
    }

    pub fn reserve(&mut self, key: ProcessKey) -> Result<Lease, EngineError> {
        self.mutate_slots(|slots| slots.reserve(key))
    }

    pub fn mark_starting(&mut self, lease: &Lease) -> Result<bool, EngineError> {
        self.mutate_slots(|slots| slots.mark_starting(lease))
    }

    pub fn on_ready(&mut self, lease: &Lease) -> Result<bool, EngineError> {
        self.mutate_slots(|slots| slots.on_ready(lease))
    }

    pub fn on_failed(&mut self, lease: &Lease) -> Result<bool, EngineError> {
        self.mutate_slots(|slots| slots.on_failed(lease))
    }

    pub fn begin_stop(&mut self, lease: &Lease) -> Result<bool, EngineError> {
        self.mutate_slots(|slots| slots.begin_stop(lease))
    }

    pub fn expire_in_flight(&mut self, lease: &Lease) -> Result<bool, EngineError> {
        self.mutate_slots(|slots| slots.expire_in_flight(lease))
    }

    pub fn on_died(&mut self, lease: &Lease) -> Result<bool, EngineError> {
        self.mutate_slots(|slots| slots.on_died(lease))
    }

    pub fn release(&mut self, lease: &Lease) -> Result<bool, EngineError> {
        self.mutate_slots(|slots| slots.release(lease))
    }

    pub fn release_slot(&mut self, slot_id: u32, generation: u64) -> Result<bool, EngineError> {
        if slot_id as usize >= SLOT_COUNT {
            return Err(EngineError::invalid("slot id is invalid"));
        }
        let process = {
            let snapshot = self.slots.snapshot();
            let slot = snapshot
                .iter()
                .find(|slot| slot.slot_id == slot_id)
                .ok_or_else(|| EngineError::invalid("slot id is invalid"))?;
            if slot.generation != generation {
                return Ok(false);
            }
            match &slot.process {
                Some(process) => process.clone(),
                None => return Ok(false),
            }
        };
        self.release(&Lease {
            slot_id,
            generation,
            process,
        })
    }

    fn mutate_slots<T>(
        &mut self,
        mutate: impl FnOnce(&mut SlotPool) -> Result<T, EngineError>,
    ) -> Result<T, EngineError> {
        let mut next = self.slots.clone();
        let value = mutate(&mut next)?;
        persist_slots(&self.conn, &next)?;
        self.slots = next;
        Ok(value)
    }

    fn space_state(&self, id: SpaceId) -> Result<Option<String>, EngineError> {
        self.conn
            .query_row(
                "SELECT state FROM spaces WHERE id = ?1",
                params![sql_i64(id.get())?],
                |row| row.get(0),
            )
            .optional()
            .map_err(map_sql)
    }

    fn space_app_state(
        &self,
        space: SpaceId,
        package: &PackageId,
    ) -> Result<Option<String>, EngineError> {
        self.conn
            .query_row(
                "SELECT state FROM space_apps WHERE space_id = ?1 AND package_name = ?2",
                params![sql_i64(space.get())?, package.as_str()],
                |row| row.get(0),
            )
            .optional()
            .map_err(map_sql)
    }

    fn app_revision(&self, space: SpaceId, package: &PackageId) -> Result<RevisionId, EngineError> {
        let raw: String = self
            .conn
            .query_row(
                "SELECT revision_id FROM space_apps WHERE space_id = ?1 AND package_name = ?2",
                params![sql_i64(space.get())?, package.as_str()],
                |row| row.get(0),
            )
            .map_err(map_sql)?;
        RevisionId::parse(&raw)
    }

    fn revision_row(&self, id: &RevisionId) -> Result<Option<RevisionRow>, EngineError> {
        self.conn
            .query_row(
                "SELECT package_name, version_code, signer_digest FROM revisions WHERE id = ?1",
                params![id.as_str()],
                |row| {
                    Ok(RevisionRow {
                        package_name: row.get(0)?,
                        version_code: row.get(1)?,
                        signer_digest: row.get(2)?,
                    })
                },
            )
            .optional()
            .map_err(map_sql)
    }

    fn revision_ids_for_space(&self, space: SpaceId) -> Result<Vec<RevisionId>, EngineError> {
        let mut statement = self
            .conn
            .prepare("SELECT DISTINCT revision_id FROM space_apps WHERE space_id = ?1")
            .map_err(map_sql)?;
        let rows = statement
            .query_map(params![sql_i64(space.get())?], |row| {
                row.get::<_, String>(0)
            })
            .map_err(map_sql)?;
        let mut ids = Vec::new();
        for row in rows {
            ids.push(RevisionId::parse(&row.map_err(map_sql)?)?);
        }
        Ok(ids)
    }

    fn retire_if_unreferenced(&self, revision: &RevisionId) -> Result<bool, EngineError> {
        if !self.revision_refs(revision)?.is_clear() {
            return Ok(false);
        }
        self.conn
            .execute(
                "UPDATE revisions SET state = 'RETIRED' WHERE id = ?1 AND state != 'RETIRED'",
                params![revision.as_str()],
            )
            .map_err(map_sql)?;
        Ok(true)
    }
}

struct RevisionRow {
    package_name: String,
    version_code: i64,
    signer_digest: String,
}

fn validate_spec(spec: &RevisionSpec) -> Result<(), EngineError> {
    if spec.version_code < 0 {
        return Err(EngineError::invalid("version code is invalid"));
    }
    if spec.signer_digest.is_empty()
        || spec.signer_digest.len() > 128
        || !spec.signer_digest.bytes().all(|byte| {
            byte.is_ascii_alphanumeric() || matches!(byte, b'+' | b'/' | b'=' | b'-' | b'_')
        })
    {
        return Err(EngineError::invalid("signer digest is invalid"));
    }
    if let Some(abi) = &spec.abi {
        if abi.is_empty()
            || abi.len() > 32
            || !abi
                .bytes()
                .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-' || byte == b'_')
        {
            return Err(EngineError::invalid("abi is invalid"));
        }
    }
    Ok(())
}

fn occupies_space(slot: &SlotSnapshot, space: SpaceId) -> bool {
    slot.state != SlotState::Free
        && slot
            .process
            .as_ref()
            .is_some_and(|key| key.app.space_id == space)
}

fn occupies_app(slot: &SlotSnapshot, space: SpaceId, package: &PackageId) -> bool {
    slot.state != SlotState::Free
        && slot
            .process
            .as_ref()
            .is_some_and(|key| key.app.space_id == space && key.app.package_name == *package)
}

fn load_slots(conn: &Connection) -> Result<SlotPool, EngineError> {
    let mut statement = conn
        .prepare(
            "SELECT slot_id, generation, space_id, package_name, guest_process_name, state, death_confirmed, in_flight
             FROM process_lease ORDER BY slot_id",
        )
        .map_err(map_sql)?;
    let rows = statement
        .query_map([], |row| {
            Ok(RawSlot {
                slot_id: row.get(0)?,
                generation: row.get(1)?,
                space_id: row.get(2)?,
                package_name: row.get(3)?,
                process_name: row.get(4)?,
                state: row.get(5)?,
                death_confirmed: row.get(6)?,
                in_flight: row.get(7)?,
            })
        })
        .map_err(map_sql)?;
    let mut snapshots = Vec::new();
    for row in rows {
        snapshots.push(row.map_err(map_sql)?.into_snapshot()?);
    }
    SlotPool::from_snapshots(snapshots)
}

struct RawSlot {
    slot_id: i64,
    generation: i64,
    space_id: Option<i64>,
    package_name: Option<String>,
    process_name: Option<String>,
    state: String,
    death_confirmed: i64,
    in_flight: i64,
}

impl RawSlot {
    fn into_snapshot(self) -> Result<SlotSnapshot, EngineError> {
        if self.slot_id < 0 || self.generation < 0 {
            return Err(EngineError::internal("slot row has a negative id"));
        }
        let process = match (self.space_id, self.package_name, self.process_name) {
            (None, None, None) => None,
            (Some(space_id), Some(package_name), Some(process_name)) => {
                if space_id <= 0 {
                    return Err(EngineError::internal(
                        "slot row has a non-positive space id",
                    ));
                }
                Some(ProcessKey {
                    app: AppKey {
                        space_id: SpaceId::new(space_id as u64)?,
                        package_name: PackageId::parse(&package_name)?,
                    },
                    process_name: ProcessName::parse(&process_name)?,
                })
            }
            _ => return Err(EngineError::internal("slot identity is incomplete")),
        };
        Ok(SlotSnapshot {
            slot_id: self.slot_id as u32,
            generation: self.generation as u64,
            state: SlotState::parse(&self.state)?,
            process,
            in_flight: flag(self.in_flight)?,
            death_confirmed: flag(self.death_confirmed)?,
        })
    }
}

fn persist_slots(conn: &Connection, slots: &SlotPool) -> Result<(), EngineError> {
    let tx = conn.unchecked_transaction().map_err(map_sql)?;
    for slot in slots.snapshot() {
        let (space_id, package_name, process_name) = match &slot.process {
            Some(process) => (
                Some(sql_i64(process.app.space_id.get())?),
                Some(process.app.package_name.as_str().to_owned()),
                Some(process.process_name.as_str().to_owned()),
            ),
            None => (None, None, None),
        };
        let updated = tx
            .execute(
                "UPDATE process_lease
                 SET generation = ?1, space_id = ?2, package_name = ?3, guest_process_name = ?4,
                     state = ?5, heartbeat_at = ?6, death_confirmed = ?7, in_flight = ?8
                 WHERE slot_id = ?9",
                params![
                    sql_i64(slot.generation)?,
                    space_id,
                    package_name,
                    process_name,
                    slot.state.as_str(),
                    now_ms(),
                    if slot.death_confirmed { 1 } else { 0 },
                    if slot.in_flight { 1 } else { 0 },
                    slot.slot_id,
                ],
            )
            .map_err(map_sql)?;
        if updated != 1 {
            return Err(EngineError::internal("slot row disappeared during persist"));
        }
    }
    tx.commit().map_err(map_sql)?;
    Ok(())
}

fn string_column(conn: &Connection, sql: &str) -> Result<Vec<String>, EngineError> {
    let mut statement = conn.prepare(sql).map_err(map_sql)?;
    let rows = statement
        .query_map([], |row| row.get::<_, String>(0))
        .map_err(map_sql)?;
    let mut values = Vec::new();
    for row in rows {
        values.push(row.map_err(map_sql)?);
    }
    Ok(values)
}

fn id_column(conn: &Connection, sql: &str) -> Result<Vec<u64>, EngineError> {
    let mut statement = conn.prepare(sql).map_err(map_sql)?;
    let rows = statement
        .query_map([], |row| row.get::<_, i64>(0))
        .map_err(map_sql)?;
    let mut values = Vec::new();
    for row in rows {
        let id = row.map_err(map_sql)?;
        if id <= 0 {
            return Err(EngineError::internal("space id row is invalid"));
        }
        values.push(id as u64);
    }
    Ok(values)
}

fn flag(value: i64) -> Result<bool, EngineError> {
    match value {
        0 => Ok(false),
        1 => Ok(true),
        _ => Err(EngineError::internal("boolean column is invalid")),
    }
}

fn sql_i64(value: u64) -> Result<i64, EngineError> {
    i64::try_from(value).map_err(|_| EngineError::internal("integer does not fit sqlite"))
}

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis() as i64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use engine_core::ErrorCode;
    use rusqlite::Connection;
    use std::fs;
    use std::os::unix::fs::symlink;
    use std::path::{Path, PathBuf};
    use std::sync::atomic::{AtomicU64, Ordering};

    static SCRATCH: AtomicU64 = AtomicU64::new(0);

    struct TempDir(PathBuf);

    impl TempDir {
        fn new() -> Self {
            let seq = SCRATCH.fetch_add(1, Ordering::Relaxed);
            let nanos = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_nanos();
            let path =
                std::env::temp_dir().join(format!("ve-db-{}-{seq}-{nanos}", std::process::id()));
            fs::create_dir_all(&path).unwrap();
            Self(path)
        }

        fn path(&self) -> &Path {
            &self.0
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    fn spec() -> RevisionSpec {
        RevisionSpec {
            id: RevisionId::parse(&"ab".repeat(32)).unwrap(),
            package_name: PackageId::parse("com.example.app").unwrap(),
            version_code: 7,
            signer_digest: "signer-a".to_owned(),
            abi: Some("arm64-v8a".to_owned()),
        }
    }

    fn process(space: SpaceId) -> ProcessKey {
        ProcessKey {
            app: AppKey {
                space_id: space,
                package_name: PackageId::parse("com.example.app").unwrap(),
            },
            process_name: ProcessName::parse("main").unwrap(),
        }
    }

    #[test]
    fn space_ids_are_not_reused_and_reopen_keeps_them() {
        let scratch = TempDir::new();
        let root = scratch.path().join("virtual-engine");
        let mut registry = Registry::open(&root).unwrap();
        let first = registry.create_space("空间 A").unwrap();
        let second = registry.create_space("空间 B").unwrap();
        assert_ne!(first, second);
        registry.delete_space(first).unwrap();
        drop(registry);

        let mut registry = Registry::open(&root).unwrap();
        let third = registry.create_space("空间 A").unwrap();
        assert_ne!(third, first);
        assert!(third.get() > second.get());
        let listed = registry.list_spaces().unwrap();
        assert_eq!(listed.len(), 2);
        assert!(listed.iter().all(|space| space.id != first));
        assert!(registry.delete_space(first).is_err());
    }

    #[test]
    fn same_package_in_two_spaces_does_not_share_or_delete_data() {
        let scratch = TempDir::new();
        let mut registry = Registry::open(&scratch.path().join("virtual-engine")).unwrap();
        let space_a = registry.create_space("A").unwrap();
        let space_b = registry.create_space("B").unwrap();
        let spec = spec();
        assert!(registry.bind_revision(space_a, &spec).unwrap());
        assert!(!registry.bind_revision(space_b, &spec).unwrap());

        let dir_a = registry.layout().app_dir(space_a, &spec.package_name);
        let dir_b = registry.layout().app_dir(space_b, &spec.package_name);
        assert_ne!(dir_a, dir_b);
        let catalog = registry.layout().catalog_dir(&spec.id);
        let catalogs = fs::read_dir(registry.layout().root().join("catalog"))
            .unwrap()
            .count();
        assert_eq!(catalogs, 1);
        assert!(catalog.join("manifest.json").is_file());

        fs::write(dir_b.join("data").join("secret"), b"b-only").unwrap();
        symlink(
            dir_b.join("data").join("secret"),
            dir_a.join("data").join("link"),
        )
        .unwrap();
        assert!(registry
            .layout()
            .resolve_within(&dir_a, Path::new("data/link"))
            .is_err());

        let refs = registry.revision_refs(&spec.id).unwrap();
        assert_eq!(refs.space_apps, 2);
        assert_eq!(refs.active_slots, 0);

        let outcome = registry
            .uninstall(space_a, &spec.package_name, false)
            .unwrap();
        assert!(outcome.removed);
        assert!(outcome.data_deleted);
        assert!(outcome.revision_retained);
        assert_eq!(
            fs::read(dir_b.join("data").join("secret")).unwrap(),
            b"b-only"
        );
        assert!(!dir_a.exists());
        assert_eq!(registry.list_installed(space_b).unwrap().len(), 1);
        assert!(registry.list_installed(space_a).unwrap().is_empty());
        assert!(catalog.join("manifest.json").is_file());

        registry.delete_space(space_b).unwrap();
        assert!(!catalog.exists());
        assert!(!dir_b.exists());
    }

    #[test]
    fn occupied_slot_blocks_uninstall_and_counts_as_a_live_reference() {
        let scratch = TempDir::new();
        let mut registry = Registry::open(&scratch.path().join("virtual-engine")).unwrap();
        let space = registry.create_space("A").unwrap();
        let spec = spec();
        registry.bind_revision(space, &spec).unwrap();
        let lease = registry.reserve(process(space)).unwrap();
        registry.on_ready(&lease).unwrap();
        assert_eq!(registry.revision_refs(&spec.id).unwrap().active_slots, 1);
        assert_eq!(
            registry
                .uninstall(space, &spec.package_name, false)
                .unwrap_err()
                .code,
            ErrorCode::Conflict
        );
        assert!(registry
            .layout()
            .app_dir(space, &spec.package_name)
            .exists());
        registry.on_died(&lease).unwrap();
        registry.release(&lease).unwrap();
        assert!(
            registry
                .uninstall(space, &spec.package_name, false)
                .unwrap()
                .removed
        );
    }

    #[test]
    fn recovery_does_not_report_a_stored_active_lease_as_running() {
        let scratch = TempDir::new();
        let root = scratch.path().join("virtual-engine");
        let registry = Registry::open(&root).unwrap();
        let db = registry.layout().registry_db();
        drop(registry);

        let conn = Connection::open(&db).unwrap();
        conn.execute(
            "UPDATE process_lease
             SET generation = 3, space_id = 1, package_name = 'com.example.app',
                 guest_process_name = 'main', state = 'ACTIVE', death_confirmed = 1, in_flight = 0
             WHERE slot_id = 0",
            [],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO install_jobs (id, space_id, package_name, state, error, created_at, updated_at)
             VALUES ('job-staging', 1, 'com.example.app', 'STAGING', NULL, 1, 1)",
            [],
        )
        .unwrap();
        drop(conn);

        let registry = Registry::open(&root).unwrap();
        assert!(registry.confirmed_running().is_empty());
        let slot = registry
            .slots()
            .into_iter()
            .find(|slot| slot.slot_id == 0)
            .unwrap();
        assert_eq!(slot.state, SlotState::Dead);
        assert!(!slot.death_confirmed);
        assert_eq!(registry.recovery_report().demoted_slots.len(), 1);
        assert_eq!(
            registry.recovery_report().demoted_slots[0].previous_state,
            SlotState::Active
        );
        assert_eq!(
            registry.recovery_report().pending_install_jobs,
            vec!["job-staging".to_owned()]
        );
        assert!(registry.list_spaces().unwrap().is_empty());

        let conn = Connection::open(&db).unwrap();
        let state: String = conn
            .query_row(
                "SELECT state FROM process_lease WHERE slot_id = 0",
                [],
                |row| row.get(0),
            )
            .unwrap();
        let job_state: String = conn
            .query_row(
                "SELECT state FROM install_jobs WHERE id = 'job-staging'",
                [],
                |row| row.get(0),
            )
            .unwrap();
        assert_eq!(state, "DEAD");
        assert_eq!(job_state, "FAILED");
    }
}
