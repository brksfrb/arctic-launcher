//! JNI calls for `com.arcticlauncher.android.Core` (the launcher process). Every call takes and
//! returns JSON strings, and errors come back as `{"error": "..."}`. The calls themselves are
//! in [`crate::api`]; slow ones (`msa_finish`, `prepare`) block and are made from a background
//! thread by the app.

use std::sync::Mutex;

use arctic_core::storage::DataDirs;
use jni::JNIEnv;
use jni::objects::{JClass, JObject, JString};
use jni::sys::jstring;
use serde_json::{Value, json};

static DIRS: Mutex<Option<DataDirs>> = Mutex::new(None);

fn dirs() -> Result<DataDirs, String> {
    DIRS.lock()
        .unwrap()
        .clone()
        .ok_or_else(|| "Core.init was not called".into())
}

fn arg(env: &mut JNIEnv, s: &JString) -> String {
    env.get_string(s).map(Into::into).unwrap_or_default()
}

fn reply(env: &mut JNIEnv, result: Result<Value, String>) -> jstring {
    let v = result.unwrap_or_else(|e| json!({ "error": e }));
    env.new_string(v.to_string())
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

/// `context` is the app's Context (for Android's certificate verifier); null in tests that run
/// without an Android runtime.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_arcticlauncher_android_Core_init(
    mut env: JNIEnv,
    _: JClass,
    context: JObject,
    data_dir: JString,
) -> jstring {
    let dirs = DataDirs::new(arg(&mut env, &data_dir));
    let tls = if context.is_null() {
        Ok(())
    } else {
        crate::tls::init(env.get_raw().cast(), context.as_raw().cast())
    };
    let r = tls
        .and_then(|()| dirs.ensure().map_err(|e| e.to_string()))
        .and_then(|()| crate::logger::init(&dirs))
        .map(|()| {
            *DIRS.lock().unwrap() = Some(dirs.clone());
            json!({
                "dataDir": dirs.root().display().to_string(),
                "version": env!("CARGO_PKG_VERSION"),
            })
        });
    reply(&mut env, r)
}

/// One call of [`crate::api::dispatch`]: `method` and its arguments as a JSON object.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_arcticlauncher_android_Core_call(
    mut env: JNIEnv,
    _: JClass,
    method: JString,
    args: JString,
) -> jstring {
    let method = arg(&mut env, &method);
    let args = arg(&mut env, &args);
    // A panic must not unwind into the Java VM: it becomes the call's error.
    let r = std::panic::catch_unwind(|| {
        let dirs = dirs()?;
        let args: Value = if args.is_empty() {
            json!({})
        } else {
            serde_json::from_str(&args).map_err(|e| e.to_string())?
        };
        crate::api::dispatch(&dirs, &method, &args)
    })
    .unwrap_or_else(|_| Err(format!("internal error in '{method}'")));
    if let Err(e) = &r {
        log::warn!("{method}: {e}");
    }
    reply(&mut env, r)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_arcticlauncher_android_Core_msaCancel(_: JNIEnv, _: JClass) {
    crate::api::cancel_login();
}
