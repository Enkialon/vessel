//! Path jail for `<filesDir>/virtual-engine`.
//!
//! Directory keys are derived from validated ids. Callers cannot pass a raw
//! path into the tree, and deletion never follows a symlink.

use std::fs::{self, File, OpenOptions};
use std::io::Write;
use std::path::{Component, Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use engine_core::{EngineError, PackageId, RevisionId, SpaceId};

const TOP_LEVEL: &[&str] = &["catalog", "spaces", "staging", "registry", "logs"];
const APP_DIRS: &[&str] = &[
    "data",
    "cache",
    "files",
    "databases",
    "shared_prefs",
    "no_backup",
    "state",
];

#[derive(Clone, Debug)]
pub struct EngineLayout {
    root: PathBuf,
}

impl EngineLayout {
    pub fn open(root: &Path) -> Result<Self, EngineError> {
        if root.as_os_str().is_empty() {
            return Err(EngineError::invalid("engine root is invalid"));
        }
        if let Some(parent) = root.parent() {
            if !parent.as_os_str().is_empty() {
                fs::create_dir_all(parent).map_err(io_error)?;
            }
        }
        match fs::symlink_metadata(root) {
            Ok(meta) if meta.file_type().is_symlink() => {
                return Err(EngineError::invalid(
                    "refusing to use a symlink as the engine root",
                ));
            }
            Ok(meta) if !meta.is_dir() => {
                return Err(EngineError::invalid("engine root is not a directory"));
            }
            Ok(_) => {}
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
                fs::create_dir(root).map_err(io_error)?;
            }
            Err(error) => return Err(io_error(error)),
        }
        let root = fs::canonicalize(root).map_err(io_error)?;
        let layout = Self { root };
        for name in TOP_LEVEL {
            layout.ensure_dir(&layout.root.join(name))?;
        }
        Ok(layout)
    }

    pub fn root(&self) -> &Path {
        &self.root
    }

    pub fn registry_db(&self) -> PathBuf {
        self.root.join("registry").join("engine.db")
    }

    pub fn catalog_dir(&self, revision: &RevisionId) -> PathBuf {
        self.root.join("catalog").join(revision.as_str())
    }

    pub fn space_dir(&self, space: SpaceId) -> PathBuf {
        self.root.join("spaces").join(space.get().to_string())
    }

    pub fn app_dir(&self, space: SpaceId, package: &PackageId) -> PathBuf {
        self.space_dir(space)
            .join("apps")
            .join(package_key(package))
    }

    pub fn ensure_space(&self, space: SpaceId) -> Result<(), EngineError> {
        let dir = self.space_dir(space);
        self.ensure_dir(&self.root.join("spaces"))?;
        self.ensure_dir(&dir)?;
        self.ensure_dir(&dir.join("apps"))?;
        Ok(())
    }

    pub fn ensure_app_dirs(&self, space: SpaceId, package: &PackageId) -> Result<(), EngineError> {
        self.ensure_space(space)?;
        let app = self.app_dir(space, package);
        self.ensure_dir(&app)?;
        for name in APP_DIRS {
            self.ensure_dir(&app.join(name))?;
        }
        Ok(())
    }

    pub fn ensure_catalog(&self, revision: &RevisionId) -> Result<PathBuf, EngineError> {
        let dir = self.catalog_dir(revision);
        self.ensure_dir(&self.root.join("catalog"))?;
        self.ensure_dir(&dir)?;
        Ok(dir)
    }

    pub fn ensure_directory(&self, path: &Path) -> Result<(), EngineError> {
        self.ensure_dir(path)
    }

    pub fn ensure_staging(&self, transaction_id: &str) -> Result<PathBuf, EngineError> {
        let path = self.staging_dir(transaction_id)?;
        self.ensure_dir(&self.root.join("staging"))?;
        self.ensure_dir(&path)?;
        Ok(path)
    }

    pub fn staging_dir(&self, transaction_id: &str) -> Result<PathBuf, EngineError> {
        if transaction_id.is_empty()
            || transaction_id.len() > 64
            || !transaction_id
                .bytes()
                .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-' || byte == b'_')
        {
            return Err(EngineError::invalid("transaction id is invalid"));
        }
        self.confine(&self.root.join("staging").join(transaction_id))
    }

    pub fn remove_space_tree(&self, space: SpaceId) -> Result<(), EngineError> {
        self.remove_tree(&self.space_dir(space))
    }

    pub fn remove_app_tree(&self, space: SpaceId, package: &PackageId) -> Result<(), EngineError> {
        self.remove_tree(&self.app_dir(space, package))
    }

    pub fn remove_catalog(&self, revision: &RevisionId) -> Result<(), EngineError> {
        self.remove_tree(&self.catalog_dir(revision))
    }

    pub fn resolve_within(&self, base: &Path, relative: &Path) -> Result<PathBuf, EngineError> {
        if relative.is_absolute() {
            return Err(EngineError::invalid("absolute paths are not allowed"));
        }
        let mut current = self.confine(base)?;
        self.require_real_dir(&current)?;
        for component in relative.components() {
            match component {
                Component::CurDir => {}
                Component::Normal(name) => {
                    let text = name.to_string_lossy();
                    if text.is_empty() || text.contains(['\0', '/', '\\']) {
                        return Err(EngineError::invalid("path component is not allowed"));
                    }
                    self.require_real_dir(&current)?;
                    current = self.confine(&current.join(name))?;
                    if let Ok(meta) = fs::symlink_metadata(&current) {
                        if meta.file_type().is_symlink() {
                            return Err(EngineError::invalid("refusing to follow a symlink"));
                        }
                    }
                }
                Component::ParentDir | Component::RootDir | Component::Prefix(_) => {
                    return Err(EngineError::invalid("path escapes the engine root"));
                }
            }
        }
        Ok(current)
    }

    pub fn write_atomic(
        &self,
        dir: &Path,
        name: &str,
        bytes: &[u8],
    ) -> Result<PathBuf, EngineError> {
        if name.is_empty() || name == "." || name == ".." || name.contains(['\0', '/', '\\']) {
            return Err(EngineError::invalid("file name is invalid"));
        }
        let dest = self.resolve_within(dir, Path::new(name))?;
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_nanos())
            .unwrap_or(0);
        let tmp = self.resolve_within(dir, Path::new(&format!(".{name}.{nanos}.tmp")))?;
        {
            let mut file = OpenOptions::new()
                .write(true)
                .create_new(true)
                .open(&tmp)
                .map_err(io_error)?;
            file.write_all(bytes).map_err(io_error)?;
            file.sync_all().map_err(io_error)?;
        }
        fs::rename(&tmp, &dest).map_err(io_error)?;
        if let Ok(directory) = File::open(dir) {
            let _ = directory.sync_all();
        }
        let mut permissions = fs::metadata(&dest).map_err(io_error)?.permissions();
        permissions.set_readonly(true);
        fs::set_permissions(&dest, permissions).map_err(io_error)?;
        Ok(dest)
    }

    fn ensure_dir(&self, path: &Path) -> Result<(), EngineError> {
        let path = self.confine(path)?;
        match fs::symlink_metadata(&path) {
            Ok(meta) if meta.file_type().is_symlink() => {
                return Err(EngineError::invalid(
                    "refusing to use a symlink as an engine directory",
                ));
            }
            Ok(meta) if meta.is_dir() => Ok(()),
            Ok(_) => Err(EngineError::invalid(
                "engine path exists and is not a directory",
            )),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
                if let Some(parent) = path.parent() {
                    let parent_meta = fs::symlink_metadata(parent).map_err(io_error)?;
                    if parent_meta.file_type().is_symlink() || !parent_meta.is_dir() {
                        return Err(EngineError::invalid("parent is not a real directory"));
                    }
                }
                fs::create_dir(&path).map_err(io_error)?;
                Ok(())
            }
            Err(error) => Err(io_error(error)),
        }
    }

    fn require_real_dir(&self, path: &Path) -> Result<(), EngineError> {
        let meta = fs::symlink_metadata(path).map_err(io_error)?;
        if meta.file_type().is_symlink() || !meta.is_dir() {
            return Err(EngineError::invalid(
                "refusing to enter a path that is not a real directory",
            ));
        }
        Ok(())
    }

    pub fn remove_tree(&self, path: &Path) -> Result<(), EngineError> {
        let path = self.confine(path)?;
        if path == self.root {
            return Err(EngineError::invalid("refusing to delete the engine root"));
        }
        let meta = match fs::symlink_metadata(&path) {
            Ok(meta) => meta,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(()),
            Err(error) => return Err(io_error(error)),
        };
        if meta.file_type().is_symlink() || meta.is_file() {
            fs::remove_file(&path).map_err(io_error)?;
            return Ok(());
        }
        let entries = fs::read_dir(&path).map_err(io_error)?;
        for entry in entries {
            let entry = entry.map_err(io_error)?;
            self.remove_tree(&entry.path())?;
        }
        fs::remove_dir(&path).map_err(io_error)?;
        Ok(())
    }

    fn confine(&self, path: &Path) -> Result<PathBuf, EngineError> {
        let mut out = PathBuf::new();
        for component in path.components() {
            match component {
                Component::RootDir => out.push(Component::RootDir),
                Component::CurDir => {}
                Component::ParentDir => {
                    if out == self.root || !out.starts_with(&self.root) || !out.pop() {
                        return Err(EngineError::invalid("path escapes the engine root"));
                    }
                    if !out.starts_with(&self.root) {
                        return Err(EngineError::invalid("path escapes the engine root"));
                    }
                }
                Component::Normal(name) => out.push(name),
                Component::Prefix(_) => {
                    return Err(EngineError::invalid("path prefix is not allowed"));
                }
            }
        }
        if out != self.root && !out.starts_with(&self.root) {
            return Err(EngineError::invalid("path escapes the engine root"));
        }
        Ok(out)
    }
}

pub fn package_key(package: &PackageId) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut encoded = String::with_capacity(package.as_str().len() * 2);
    for byte in package.as_str().as_bytes() {
        encoded.push(HEX[(byte >> 4) as usize] as char);
        encoded.push(HEX[(byte & 0x0f) as usize] as char);
    }
    encoded
}

fn io_error(error: std::io::Error) -> EngineError {
    EngineError::internal(format!("filesystem: {error}"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;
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
            let path = std::env::temp_dir()
                .join(format!("ve-storage-{}-{seq}-{nanos}", std::process::id()));
            fs::create_dir_all(&path).unwrap();
            Self(path)
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    fn package() -> PackageId {
        PackageId::parse("com.example.app").unwrap()
    }

    #[test]
    fn package_key_is_not_the_raw_name_and_app_dirs_are_standard() {
        let scratch = TempDir::new();
        let layout = EngineLayout::open(&scratch.0.join("virtual-engine")).unwrap();
        let space = SpaceId::new(4).unwrap();
        layout.ensure_app_dirs(space, &package()).unwrap();
        let app = layout.app_dir(space, &package());
        assert_eq!(app.file_name().unwrap(), package_key(&package()).as_str());
        assert!(!app.to_string_lossy().contains("com.example.app"));
        for name in APP_DIRS {
            assert!(app.join(name).is_dir(), "{name}");
        }
    }

    #[test]
    fn resolver_rejects_parent_segments_and_symlink_escape() {
        let scratch = TempDir::new();
        let layout = EngineLayout::open(&scratch.0.join("virtual-engine")).unwrap();
        let space = SpaceId::new(1).unwrap();
        layout.ensure_app_dirs(space, &package()).unwrap();
        let app = layout.app_dir(space, &package());
        let outside = scratch.0.join("outside");
        fs::create_dir_all(&outside).unwrap();
        fs::write(outside.join("secret"), b"keep").unwrap();
        symlink(&outside, app.join("data").join("escape")).unwrap();

        let escaped = layout.resolve_within(&app, Path::new("data/escape/secret"));
        assert_eq!(
            escaped.unwrap_err().code,
            engine_core::ErrorCode::InvalidArgument
        );
        assert!(layout
            .resolve_within(&app, Path::new("data/../../spaces"))
            .is_err());
        assert!(layout
            .resolve_within(&app, Path::new("/tmp/secret"))
            .is_err());
        assert!(layout.staging_dir("..").is_err());
        assert!(layout
            .staging_dir("tx-1")
            .unwrap()
            .starts_with(layout.root()));

        layout.remove_app_tree(space, &package()).unwrap();
        assert_eq!(fs::read(outside.join("secret")).unwrap(), b"keep");
        assert!(!app.exists());
    }

    #[test]
    fn symlink_root_and_top_level_directory_are_refused() {
        let scratch = TempDir::new();
        let real = scratch.0.join("real");
        fs::create_dir_all(&real).unwrap();
        let link = scratch.0.join("linked");
        symlink(&real, &link).unwrap();
        assert!(EngineLayout::open(&link).is_err());

        let layout = EngineLayout::open(&scratch.0.join("virtual-engine")).unwrap();
        fs::remove_dir(layout.root().join("catalog")).unwrap();
        symlink(&real, layout.root().join("catalog")).unwrap();
        assert!(EngineLayout::open(layout.root()).is_err());
    }
}
