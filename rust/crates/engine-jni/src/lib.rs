use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::Path;
use std::sync::Mutex;

use engine_core::{handshake, invoke_probe, EngineError, ErrorCode, SpaceId};
use engine_db::{InstallRecord, Registry, SpaceRecord};
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use serde::Serialize;

mod session;

static REGISTRY: Mutex<Option<Registry>> = Mutex::new(None);

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct HandshakeJson<'a> {
    core_version: &'a str,
    abi: &'a str,
    capabilities: Vec<&'a str>,
    primary_backend: &'a str,
    backends: Vec<BackendJson<'a>>,
}

#[derive(Serialize)]
struct BackendJson<'a> {
    backend: &'a str,
    status: &'a str,
    reason: &'a str,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct SpaceJson {
    id: u64,
    name: String,
    state: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct InstalledJson {
    space_id: u64,
    package_name: String,
    revision_id: String,
    version_code: i64,
    version_name: Option<String>,
    label: Option<String>,
    entry_class: Option<String>,
    activity_class: Option<String>,
    icon_path: Option<String>,
}

pub fn handshake_json() -> Result<String, EngineError> {
    let report = handshake();
    let dto = HandshakeJson {
        core_version: report.core_version,
        abi: report.abi,
        capabilities: report.capabilities.to_vec(),
        primary_backend: report.primary_backend.as_str(),
        backends: report
            .backends
            .iter()
            .map(|backend| BackendJson {
                backend: backend.backend.as_str(),
                status: backend.status.as_str(),
                reason: backend.reason,
            })
            .collect(),
    };
    serde_json::to_string(&dto)
        .map_err(|error| EngineError::internal(format!("failed to encode handshake: {error}")))
}

pub(crate) fn throw_engine(env: &mut JNIEnv, error: &EngineError) {
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_clear();
    }
    let message = error.wire();
    if env
        .throw_new(
            "dev/vhyng/virtualengine/host/NativeEngineException",
            &message,
        )
        .is_err()
    {
        let _ = env.throw_new("java/lang/RuntimeException", &message);
    }
}

pub(crate) fn return_string(env: &mut JNIEnv, value: String) -> jstring {
    match env.new_string(value) {
        Ok(jstring) => jstring.into_raw(),
        Err(_) => {
            throw_engine(env, &EngineError::internal("failed to allocate jstring"));
            std::ptr::null_mut()
        }
    }
}

pub(crate) fn java_string(env: &mut JNIEnv, value: &JString) -> Result<String, EngineError> {
    env.get_string(value)
        .map(|text| text.to_string_lossy().into_owned())
        .map_err(|_| EngineError::invalid("string argument is null"))
}

pub(crate) fn run<T>(env: &mut JNIEnv, action: impl FnOnce() -> Result<T, EngineError>) -> Option<T> {
    match catch_unwind(AssertUnwindSafe(action)) {
        Ok(Ok(value)) => Some(value),
        Ok(Err(error)) => {
            throw_engine(env, &error);
            None
        }
        Err(_) => {
            throw_engine(
                env,
                &EngineError::new(
                    ErrorCode::NativePanic,
                    "rust panic captured at jni boundary",
                ),
            );
            None
        }
    }
}

pub(crate) fn with_registry<T>(
    f: impl FnOnce(&mut Registry) -> Result<T, EngineError>,
) -> Result<T, EngineError> {
    let mut guard = REGISTRY
        .lock()
        .map_err(|_| EngineError::internal("registry lock poisoned"))?;
    let registry = guard
        .as_mut()
        .ok_or_else(|| EngineError::internal("engine is not open"))?;
    f(registry)
}

fn open_registry(path: &str) -> Result<(), EngineError> {
    if path.is_empty() || path.contains('\0') {
        return Err(EngineError::invalid("engine root is invalid"));
    }
    let mut guard = REGISTRY
        .lock()
        .map_err(|_| EngineError::internal("registry lock poisoned"))?;
    if let Some(existing) = guard.as_ref() {
        let requested =
            std::fs::canonicalize(path).unwrap_or_else(|_| Path::new(path).to_path_buf());
        if existing.root() == requested {
            return Ok(());
        }
        return Err(EngineError::conflict("engine is already open"));
    }
    *guard = Some(Registry::open(Path::new(path))?);
    Ok(())
}

pub(crate) fn parse_space_id(raw: jlong) -> Result<SpaceId, EngineError> {
    if raw <= 0 {
        return Err(EngineError::invalid("space id must be positive"));
    }
    SpaceId::new(raw as u64)
}

fn spaces_json(spaces: &[SpaceRecord]) -> Result<String, EngineError> {
    let dto: Vec<SpaceJson> = spaces
        .iter()
        .map(|space| SpaceJson {
            id: space.id.get(),
            name: space.name.clone(),
            state: space.state.clone(),
        })
        .collect();
    serde_json::to_string(&dto)
        .map_err(|error| EngineError::internal(format!("failed to encode spaces: {error}")))
}

fn installed_json(apps: &[InstallRecord]) -> Result<String, EngineError> {
    let dto: Vec<InstalledJson> = apps
        .iter()
        .map(|app| InstalledJson {
            space_id: app.space_id.get(),
            package_name: app.package_name.as_str().to_owned(),
            revision_id: app.revision_id.as_str().to_owned(),
            version_code: app.version_code,
            version_name: app.version_name.clone(),
            label: app.label.clone(),
            entry_class: app.entry_class.clone(),
            activity_class: app.activity_class.clone(),
            icon_path: app.icon_path.as_ref().map(|path| path.display().to_string()),
        })
        .collect();
    serde_json::to_string(&dto)
        .map_err(|error| EngineError::internal(format!("failed to encode installs: {error}")))
}

#[no_mangle]
pub extern "system" fn Java_dev_vhyng_virtualengine_host_NativeEngine_nativeHandshake<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    match run(&mut env, handshake_json) {
        Some(json) => return_string(&mut env, json),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_vhyng_virtualengine_host_NativeEngine_nativeProbe<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    kind: JString<'local>,
) -> jstring {
    let kind = match java_string(&mut env, &kind) {
        Ok(kind) => kind,
        Err(error) => {
            throw_engine(&mut env, &error);
            return std::ptr::null_mut();
        }
    };
    match run(&mut env, || invoke_probe(&kind)) {
        Some(value) => return_string(&mut env, value),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_vhyng_virtualengine_host_NativeEngine_nativeOpen<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    root: JString<'local>,
) {
    let root = match java_string(&mut env, &root) {
        Ok(root) => root,
        Err(error) => {
            throw_engine(&mut env, &error);
            return;
        }
    };
    let _ = run(&mut env, || open_registry(&root));
}

#[no_mangle]
pub extern "system" fn Java_dev_vhyng_virtualengine_host_NativeEngine_nativeCreateSpace<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    name: JString<'local>,
) -> jlong {
    let name = match java_string(&mut env, &name) {
        Ok(name) => name,
        Err(error) => {
            throw_engine(&mut env, &error);
            return 0;
        }
    };
    run(&mut env, || {
        with_registry(|registry| registry.create_space(&name)).map(|id| id.get() as jlong)
    })
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_dev_vhyng_virtualengine_host_NativeEngine_nativeListSpaces<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    match run(&mut env, || {
        with_registry(|registry| registry.list_spaces()).and_then(|spaces| spaces_json(&spaces))
    }) {
        Some(json) => return_string(&mut env, json),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_vhyng_virtualengine_host_NativeEngine_nativeDeleteSpace<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    space_id: jlong,
) {
    let _ = run(&mut env, || {
        let id = parse_space_id(space_id)?;
        with_registry(|registry| registry.delete_space(id))
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_vhyng_virtualengine_host_NativeEngine_nativeListInstalled<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    space_id: jlong,
) -> jstring {
    match run(&mut env, || {
        let id = parse_space_id(space_id)?;
        with_registry(|registry| registry.list_installed(id)).and_then(|apps| installed_json(&apps))
    }) {
        Some(json) => return_string(&mut env, json),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_vhyng_virtualengine_host_NativeEngine_nativeReleaseLease<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    slot_id: jint,
    generation: jlong,
) -> jboolean {
    let released = run(&mut env, || {
        if slot_id < 0 || generation < 0 {
            return Err(EngineError::invalid("lease is invalid"));
        }
        with_registry(|registry| registry.release_slot(slot_id as u32, generation as u64))
    });
    if released.unwrap_or(false) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn handshake_json_contains_the_core_contract() {
        let json = handshake_json().expect("handshake json");
        assert!(json.contains("\"coreVersion\":\"0.1.0\""));
        assert!(json.contains("\"primaryBackend\":\"USERLAND_VIRTUAL\""));
        assert!(json.contains("\"status\":\"RESERVED\""));
        assert!(json.contains("\"spaces\""));
        assert!(!json.contains("standard-activity"));
        assert!(!json.contains("dex-loading"));
    }
}
