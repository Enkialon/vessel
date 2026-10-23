use std::panic::{catch_unwind, AssertUnwindSafe};

use crate::{EngineError, ErrorCode};

/// Exercises the JNI failure boundary without touching Android.
///
/// `panic` is caught here and returned as [`ErrorCode::NativePanic`]. The panic
/// must not escape into the process.
pub fn invoke_probe(kind: &str) -> Result<String, EngineError> {
    let kind = kind.to_owned();
    match catch_unwind(AssertUnwindSafe(|| dispatch_probe(&kind))) {
        Ok(result) => result,
        Err(_) => Err(EngineError::new(
            ErrorCode::NativePanic,
            "rust panic captured at jni boundary",
        )),
    }
}

fn dispatch_probe(kind: &str) -> Result<String, EngineError> {
    match kind {
        "ok" => Ok("ok".to_owned()),
        "error" => Err(EngineError::new(
            ErrorCode::NativeFailure,
            "probe requested failure",
        )),
        "panic" => panic!("probe requested panic"),
        _ => Err(EngineError::new(
            ErrorCode::InvalidArgument,
            format!("unknown probe kind: {kind}"),
        )),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ok_probe_returns_ok() {
        assert_eq!(invoke_probe("ok").unwrap(), "ok");
    }

    #[test]
    fn error_probe_keeps_the_native_failure_code() {
        let err = invoke_probe("error").unwrap_err();
        assert_eq!(err.code, ErrorCode::NativeFailure);
        assert_eq!(err.wire(), "NATIVE_FAILURE|probe requested failure");
    }

    #[test]
    fn panic_probe_becomes_native_panic_and_does_not_escape() {
        let result = catch_unwind(AssertUnwindSafe(|| invoke_probe("panic")));
        let err = result
            .expect("probe panic must not escape invoke_probe")
            .expect_err("panic is a structured error");
        assert_eq!(err.code, ErrorCode::NativePanic);
        assert!(err.wire().starts_with("NATIVE_PANIC|"));
    }

    #[test]
    fn unknown_probe_is_invalid_argument() {
        assert_eq!(
            invoke_probe("nope").unwrap_err().code,
            ErrorCode::InvalidArgument
        );
        assert_eq!(
            invoke_probe("").unwrap_err().code,
            ErrorCode::InvalidArgument
        );
    }
}
