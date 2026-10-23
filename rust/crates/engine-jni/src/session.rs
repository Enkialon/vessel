use engine_core::{EngineError, PackageId};
use engine_db::{CommitMetadata, LaunchGrant, LaunchPayload, StagingTicket, UninstallOutcome};
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use serde::Serialize;
use serde_json::Value;

use crate::{java_string, parse_space_id, return_string, run, throw_engine, with_registry};

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct CommitJson {
    revision_id: String,
    created_revision: bool,
    package_name: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct UninstallJson {
    removed: bool,
    data_deleted: bool,
    revision_retained: bool,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct LaunchJson {
    space_id: u64,
    package_name: String,
    revision_id: String,
    process_name: String,
    slot_id: u32,
    generation: u64,
    entry_class: Option<String>,
    activity_class: Option<String>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct PayloadJson {
    space_id: u64,
    package_name: String,
    revision_id: String,
    entry_class: Option<String>,
    activity_class: Option<String>,
    label: Option<String>,
    apk_path: String,
    native_lib_dir: String,
    data_dir: String,
    files_dir: String,
    cache_dir: String,
    databases_dir: String,
    prefs_dir: String,
    icon_path: Option<String>,
}

fn encode(value: &impl Serialize) -> Result<String, EngineError> {
    serde_json::to_string(value).map_err(|error| EngineError::internal(format!("failed to encode json: {error}")))
}

fn metadata(raw: &str) -> Result<CommitMetadata, EngineError> {
    let value: Value = serde_json::from_str(raw)
        .map_err(|_| EngineError::invalid("install metadata is invalid"))?;
    let version_code = value
        .get("versionCode")
        .and_then(Value::as_i64)
        .ok_or_else(|| EngineError::invalid("version code is missing"))?;
    let min_sdk = value
        .get("minSdk")
        .and_then(Value::as_i64)
        .ok_or_else(|| EngineError::invalid("minSdk is missing"))?;
    let signer = value
        .get("signerDigest")
        .and_then(Value::as_str)
        .ok_or_else(|| EngineError::invalid("signer digest is missing"))?;
    Ok(CommitMetadata {
        version_code,
        version_name: optional_string(&value, "versionName"),
        label: optional_string(&value, "label"),
        signer_digest: signer.to_owned(),
        abi: optional_string(&value, "abi"),
        min_sdk: i32::try_from(min_sdk).map_err(|_| EngineError::invalid("minSdk is invalid"))?,
        entry_class: optional_string(&value, "entryClass"),
        activity_class: optional_string(&value, "activityClass"),
    })
}

fn optional_string(value: &Value, key: &str) -> Option<String> {
    value.get(key).and_then(Value::as_str).map(str::to_owned)
}

fn launch_json(grant: &LaunchGrant) -> Result<String, EngineError> {
    encode(&LaunchJson {
        space_id: grant.lease.process.app.space_id.get(),
        package_name: grant.lease.process.app.package_name.as_str().to_owned(),
        revision_id: grant.revision_id.as_str().to_owned(),
        process_name: grant.lease.process.process_name.as_str().to_owned(),
        slot_id: grant.lease.slot_id,
        generation: grant.lease.generation,
        entry_class: grant.entry_class.clone(),
        activity_class: grant.activity_class.clone(),
    })
}

fn payload_json(payload: &LaunchPayload) -> Result<String, EngineError> {
    encode(&PayloadJson {
        space_id: payload.space_id.get(),
        package_name: payload.package_name.as_str().to_owned(),
        revision_id: payload.revision_id.as_str().to_owned(),
        entry_class: payload.entry_class.clone(),
        activity_class: payload.activity_class.clone(),
        label: payload.label.clone(),
        apk_path: payload.apk_path.display().to_string(),
        native_lib_dir: payload.native_lib_dir.display().to_string(),
        data_dir: payload.data_dir.display().to_string(),
        files_dir: payload.files_dir.display().to_string(),
        cache_dir: payload.cache_dir.display().to_string(),
        databases_dir: payload.databases_dir.display().to_string(),
        prefs_dir: payload.prefs_dir.display().to_string(),
        icon_path: payload.icon_path.as_ref().map(|path| path.display().to_string()),
    })
}

fn uninstall_json(outcome: &UninstallOutcome) -> Result<String, EngineError> {
    encode(&UninstallJson {
        removed: outcome.removed,
        data_deleted: outcome.data_deleted,
        revision_retained: outcome.revision_retained,
    })
}

fn string_or_throw(env: &mut JNIEnv, value: &JString) -> Option<String> {
    match java_string(env, value) {
        Ok(value) => Some(value),
        Err(error) => {
            throw_engine(env, &error);
            None
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_vhyng_virtualengine_host_NativeEngine_nativeBeginStaging<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    space_id: jlong,
) -> jstring {
    match run(&mut env, || {
        let id = parse_space_id(space_id)?;
        with_registry(|registry| registry.begin_staging(id)).map(|ticket| ticket.id)
    }) {
        Some(id) => return_string(&mut env, id),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_vhyng_virtualengine_host_NativeEngine_nativeStagingFile<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    ticket: JString<'local>,
    name: JString<'local>,
) -> jstring {
    let Some(ticket) = string_or_throw(&mut env, &ticket) else {
        return std::ptr::null_mut();
    };
    let Some(name) = string_or_throw(&mut env, &name) else {
        return std::ptr::null_mut();
    };
    match run(&mut env, || {
        with_registry(|registry| {
            registry.staging_file(&StagingTicket { id: ticket.clone() }, &name)
        })
        .map(|path| path.display().to_string())
    }) {
        Some(path) => return_string(&mut env, path),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_vhyng_virtualengine_host_NativeEngine_nativeAbortStaging<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    ticket: JString<'local>,
) {
    let Some(ticket) = string_or_throw(&mut env, &ticket) else {
        return;
    };
    let _ = run(&mut env, || {
        with_registry(|registry| registry.abort_staging(&StagingTicket { id: ticket.clone() }))
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_vhyng_virtualengine_host_NativeEngine_nativeInspectStaged<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    ticket: JString<'local>,
) -> jstring {
    let Some(ticket) = string_or_throw(&mut env, &ticket) else {
        return std::ptr::null_mut();
    };
    match run(&mut env, || {
        with_registry(|registry| registry.inspect_staged_apk(&StagingTicket { id: ticket.clone() }))
    }) {
        Some(digest) => return_string(&mut env, digest),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_vhyng_virtualengine_host_NativeEngine_nativeCommitInstall<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    space_id: jlong,
    ticket: JString<'local>,
    package_name: JString<'local>,
    metadata_json: JString<'local>,
) -> jstring {
    let Some(ticket) = string_or_throw(&mut env, &ticket) else {
        return std::ptr::null_mut();
    };
    let Some(package_name) = string_or_throw(&mut env, &package_name) else {
        return std::ptr::null_mut();
    };
    let Some(metadata_json) = string_or_throw(&mut env, &metadata_json) else {
        return std::ptr::null_mut();
    };
    match run(&mut env, || {
        let space = parse_space_id(space_id)?;
        let package_name = PackageId::parse(&package_name)?;
        let metadata = metadata(&metadata_json)?;
        with_registry(|registry| {
            registry.commit_staged(space, &StagingTicket { id: ticket.clone() }, &package_name, &metadata)
        })
        .and_then(|(revision, created)| {
            encode(&CommitJson {
                revision_id: revision.as_str().to_owned(),
                created_revision: created,
                package_name: package_name.as_str().to_owned(),
            })
        })
    }) {
        Some(json) => return_string(&mut env, json),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_vhyng_virtualengine_host_NativeEngine_nativeUninstall<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    space_id: jlong,
    package_name: JString<'local>,
    keep_data: jboolean,
) -> jstring {
    let Some(package_name) = string_or_throw(&mut env, &package_name) else {
        return std::ptr::null_mut();
    };
    match run(&mut env, || {
        let space = parse_space_id(space_id)?;
        let package_name = PackageId::parse(&package_name)?;
        with_registry(|registry| registry.uninstall(space, &package_name, keep_data == JNI_TRUE))
            .and_then(|outcome| uninstall_json(&outcome))
    }) {
        Some(json) => return_string(&mut env, json),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_vhyng_virtualengine_host_NativeEngine_nativePrepareLaunch<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    space_id: jlong,
    package_name: JString<'local>,
) -> jstring {
    let Some(package_name) = string_or_throw(&mut env, &package_name) else {
        return std::ptr::null_mut();
    };
    match run(&mut env, || {
        let space = parse_space_id(space_id)?;
        let package_name = PackageId::parse(&package_name)?;
        with_registry(|registry| registry.prepare_launch(space, &package_name))
            .and_then(|grant| launch_json(&grant))
    }) {
        Some(json) => return_string(&mut env, json),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_vhyng_virtualengine_host_NativeEngine_nativeLaunchPayload<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    slot_id: jint,
    generation: jlong,
) -> jstring {
    match run(&mut env, || {
        if slot_id < 0 || generation < 0 {
            return Err(EngineError::invalid("lease is invalid"));
        }
        with_registry(|registry| registry.launch_payload(slot_id as u32, generation as u64))?
            .ok_or_else(|| EngineError::not_found("launch payload is not available"))
            .and_then(|payload| payload_json(&payload))
    }) {
        Some(json) => return_string(&mut env, json),
        None => std::ptr::null_mut(),
    }
}

fn lease_bool(
    env: &mut JNIEnv,
    slot_id: jint,
    generation: jlong,
    action: impl FnOnce(&mut engine_db::Registry, u32, u64) -> Result<bool, EngineError>,
) -> jboolean {
    let value = run(env, || {
        if slot_id < 0 || generation < 0 {
            return Err(EngineError::invalid("lease is invalid"));
        }
        with_registry(|registry| action(registry, slot_id as u32, generation as u64))
    });
    if value.unwrap_or(false) { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_dev_vhyng_virtualengine_host_NativeEngine_nativeNoteReady<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    slot_id: jint,
    generation: jlong,
) -> jboolean {
    lease_bool(&mut env, slot_id, generation, |registry, slot, generation| {
        registry.note_ready(slot, generation)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_vhyng_virtualengine_host_NativeEngine_nativeConfirmProcessAbsent<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    slot_id: jint,
) -> jboolean {
    let value = run(&mut env, || {
        if slot_id < 0 {
            return Err(EngineError::invalid("slot id is invalid"));
        }
        with_registry(|registry| registry.confirm_process_absent(slot_id as u32))
    });
    if value.unwrap_or(false) { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_dev_vhyng_virtualengine_host_NativeEngine_nativeNoteDeath<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    slot_id: jint,
    generation: jlong,
) -> jboolean {
    lease_bool(&mut env, slot_id, generation, |registry, slot, generation| {
        registry.note_death(slot, generation)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_vhyng_virtualengine_host_NativeEngine_nativeNoteStopping<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    slot_id: jint,
    generation: jlong,
) -> jboolean {
    lease_bool(&mut env, slot_id, generation, |registry, slot, generation| {
        registry.note_stopping(slot, generation)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_vhyng_virtualengine_host_NativeEngine_nativeCancelBeforeStart<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    slot_id: jint,
    generation: jlong,
) -> jboolean {
    lease_bool(&mut env, slot_id, generation, |registry, slot, generation| {
        registry.cancel_before_start(slot, generation)
    })
}
