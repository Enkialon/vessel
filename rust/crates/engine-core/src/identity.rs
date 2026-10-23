pub const CORE_VERSION: &str = "0.1.0";

const CAPABILITIES: &[&str] = &[
    "handshake",
    "structured-errors",
    "userland-virtual-scaffold",
    "spaces",
    "slot-leases",
    "virtual-install",
    "guest-entrypoint",
];

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RuntimeBackend {
    UserlandVirtual,
    SystemProfile,
}

impl RuntimeBackend {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::UserlandVirtual => "USERLAND_VIRTUAL",
            Self::SystemProfile => "SYSTEM_PROFILE",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CapabilityStatus {
    Scaffold,
    Reserved,
    Unsupported,
}

impl CapabilityStatus {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Scaffold => "SCAFFOLD",
            Self::Reserved => "RESERVED",
            Self::Unsupported => "UNSUPPORTED",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct BackendBoundary {
    pub backend: RuntimeBackend,
    pub status: CapabilityStatus,
    pub reason: &'static str,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Handshake {
    pub core_version: &'static str,
    pub abi: &'static str,
    pub capabilities: &'static [&'static str],
    pub primary_backend: RuntimeBackend,
    pub backends: [BackendBoundary; 2],
}

pub fn target_abi() -> &'static str {
    #[cfg(all(target_arch = "aarch64", target_os = "android"))]
    {
        "arm64-v8a"
    }
    #[cfg(not(all(target_arch = "aarch64", target_os = "android")))]
    {
        "host"
    }
}

pub fn handshake() -> Handshake {
    Handshake {
        core_version: CORE_VERSION,
        abi: target_abi(),
        capabilities: CAPABILITIES,
        primary_backend: RuntimeBackend::UserlandVirtual,
        backends: [
            BackendBoundary {
                backend: RuntimeBackend::UserlandVirtual,
                status: CapabilityStatus::Scaffold,
                reason: "主线后端。可虚拟安装 APK，并在预声明进程里运行合作式入口。标准 Activity 不是已实现能力。",
            },
            BackendBoundary {
                backend: RuntimeBackend::SystemProfile,
                status: CapabilityStatus::Reserved,
                reason: "预留。逻辑空间不是 Android 系统用户，v1 不依赖工作资料或系统用户。",
            },
        ],
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn handshake_reports_scaffold_not_a_finished_runtime() {
        let report = handshake();
        assert_eq!(report.core_version, "0.1.0");
        assert!(report.capabilities.contains(&"handshake"));
        assert!(report.capabilities.contains(&"structured-errors"));
        assert!(report.capabilities.contains(&"spaces"));
        assert!(report.capabilities.contains(&"slot-leases"));
        assert!(report.capabilities.contains(&"virtual-install"));
        assert!(report.capabilities.contains(&"guest-entrypoint"));
        assert!(!report.capabilities.iter().any(|cap| {
            *cap == "dex-loading" || *cap == "standard-activity" || *cap == "system-profile"
        }));
        assert_eq!(report.primary_backend, RuntimeBackend::UserlandVirtual);
        assert_eq!(report.backends[0].status, CapabilityStatus::Scaffold);
        assert_eq!(report.backends[1].backend, RuntimeBackend::SystemProfile);
        assert_eq!(report.backends[1].status, CapabilityStatus::Reserved);
    }

    #[test]
    fn host_tests_do_not_claim_the_android_abi() {
        assert_eq!(target_abi(), "host");
    }
}
