use crate::{EngineError, ErrorCode};

/// Non-reusable positive id. This is not an Android `UserHandle`.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct SpaceId(u64);

impl SpaceId {
    pub fn new(raw: u64) -> Result<Self, EngineError> {
        if raw == 0 || raw > i64::MAX as u64 {
            return Err(EngineError::new(
                ErrorCode::InvalidArgument,
                "space id must be a positive 64-bit value",
            ));
        }
        Ok(Self(raw))
    }

    pub fn get(self) -> u64 {
        self.0
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct PackageId(String);

impl PackageId {
    pub fn parse(raw: &str) -> Result<Self, EngineError> {
        if raw.len() < 3 || raw.len() > 200 || !raw.is_ascii() {
            return Err(EngineError::invalid("package name is invalid"));
        }
        let mut segments = 0;
        for segment in raw.split('.') {
            segments += 1;
            let mut chars = segment.chars();
            let Some(first) = chars.next() else {
                return Err(EngineError::invalid("package name is invalid"));
            };
            if !first.is_ascii_alphabetic() {
                return Err(EngineError::invalid("package name is invalid"));
            }
            if chars.any(|ch| !ch.is_ascii_alphanumeric() && ch != '_') {
                return Err(EngineError::invalid("package name is invalid"));
            }
        }
        if segments < 2 {
            return Err(EngineError::invalid("package name is invalid"));
        }
        Ok(Self(raw.to_owned()))
    }

    pub fn as_str(&self) -> &str {
        &self.0
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct RevisionId(String);

impl RevisionId {
    pub fn parse(raw: &str) -> Result<Self, EngineError> {
        if raw.len() != 64
            || !raw
                .bytes()
                .all(|byte| matches!(byte, b'0'..=b'9' | b'a'..=b'f'))
        {
            return Err(EngineError::invalid(
                "revision id must be 64 lowercase hex characters",
            ));
        }
        Ok(Self(raw.to_owned()))
    }

    pub fn as_str(&self) -> &str {
        &self.0
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct ProcessName(String);

impl ProcessName {
    pub fn parse(raw: &str) -> Result<Self, EngineError> {
        if raw.is_empty()
            || raw.len() > 128
            || raw.contains("..")
            || raw.contains('/')
            || raw.contains('\\')
        {
            return Err(EngineError::invalid("process name is invalid"));
        }
        let body = raw.strip_prefix(':').unwrap_or(raw);
        let mut chars = body.chars();
        let Some(first) = chars.next() else {
            return Err(EngineError::invalid("process name is invalid"));
        };
        if !first.is_ascii_alphabetic() {
            return Err(EngineError::invalid("process name is invalid"));
        }
        if chars.any(|ch| !ch.is_ascii_alphanumeric() && ch != '_' && ch != '.' && ch != ':') {
            return Err(EngineError::invalid("process name is invalid"));
        }
        Ok(Self(raw.to_owned()))
    }

    pub fn as_str(&self) -> &str {
        &self.0
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct AppKey {
    pub space_id: SpaceId,
    pub package_name: PackageId,
}

#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct ProcessKey {
    pub app: AppKey,
    pub process_name: ProcessName,
}

pub fn parse_space_name(raw: &str) -> Result<String, EngineError> {
    let name = raw.trim();
    if name.is_empty() || name.chars().count() > 64 {
        return Err(EngineError::invalid("space name must be 1..=64 characters"));
    }
    if name
        .chars()
        .any(|ch| ch.is_control() || ch == '/' || ch == '\\')
    {
        return Err(EngineError::invalid(
            "space name contains an unsupported character",
        ));
    }
    Ok(name.to_owned())
}

pub fn parse_revision_id(raw: &str) -> Result<RevisionId, EngineError> {
    RevisionId::parse(raw)
}

pub fn parse_process_name(raw: &str) -> Result<ProcessName, EngineError> {
    ProcessName::parse(raw)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn space_id_rejects_zero_and_keeps_a_positive_value() {
        assert_eq!(
            SpaceId::new(0).unwrap_err().code,
            ErrorCode::InvalidArgument
        );
        assert_eq!(SpaceId::new(7).unwrap().get(), 7);
    }

    #[test]
    fn package_and_revision_ids_reject_path_payloads() {
        assert!(PackageId::parse("com.example.app").is_ok());
        assert!(PackageId::parse("../etc/passwd").is_err());
        assert!(PackageId::parse("com.example.app/../../x").is_err());
        assert!(RevisionId::parse(&"ab".repeat(32)).is_ok());
        assert!(RevisionId::parse("../secret").is_err());
        assert!(RevisionId::parse(&"AB".repeat(32)).is_err());
    }

    #[test]
    fn space_name_is_display_text_not_a_path() {
        assert_eq!(parse_space_name("  空间 A  ").unwrap(), "空间 A");
        assert!(parse_space_name(" ").is_err());
        assert!(parse_space_name("a/b").is_err());
        assert!(parse_space_name("a\\b").is_err());
    }
}
