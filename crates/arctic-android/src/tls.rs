//! HTTPS certificate checks on Android go through the system's verifier (rustls-platform-verifier),
//! which needs the app's JVM and Context once before the first request.

use std::ffi::c_void;

#[cfg(target_os = "android")]
pub fn init(raw_env: *mut c_void, raw_context: *mut c_void) -> Result<(), String> {
    use jni022::{EnvUnowned, Outcome, objects::JObject};
    // SAFETY: called from a JNI method with its own env and a live Context reference.
    let mut unowned = unsafe { EnvUnowned::from_raw(raw_env.cast()) };
    let outcome = unowned
        .with_env(|env| -> Result<(), jni022::errors::Error> {
            let context = unsafe { JObject::from_raw(env, raw_context.cast()) };
            rustls_platform_verifier::android::init_with_env(env, context)
        })
        .into_outcome();
    match outcome {
        Outcome::Ok(()) => Ok(()),
        Outcome::Err(e) => Err(format!("certificate verifier setup failed: {e}")),
        Outcome::Panic(_) => Err("certificate verifier setup panicked".into()),
    }
}

/// Elsewhere (the host build of this crate) the platform verifier needs no setup.
#[cfg(not(target_os = "android"))]
pub fn init(_raw_env: *mut c_void, _raw_context: *mut c_void) -> Result<(), String> {
    Ok(())
}
