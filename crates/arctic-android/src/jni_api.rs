//! JNI calls for `com.arcticlauncher.android.Core` (the launcher process). Every call takes and
//! returns JSON strings, and errors come back as `{"error": "..."}`. Slow calls (`msaFinish`,
//! `prepare`) block and are made from a background thread by the app.

use std::sync::Mutex;
use std::sync::atomic::AtomicBool;

use arctic_core::auth::microsoft::{self, DeviceCode, MsaConfig};
use arctic_core::auth::{Account, AccountStore};
use arctic_core::storage::DataDirs;
use arctic_core::versions::{VersionKind, VersionManifest};
use jni::JNIEnv;
use jni::objects::{JClass, JObject, JString};
use jni::sys::jstring;
use serde_json::{Value, json};

use crate::Runtime;

static DIRS: Mutex<Option<DataDirs>> = Mutex::new(None);
static DEVICE_CODE: Mutex<Option<DeviceCode>> = Mutex::new(None);
static PROGRESS: Mutex<Option<Value>> = Mutex::new(None);
static CANCEL_LOGIN: AtomicBool = AtomicBool::new(false);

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

fn active_account(dirs: &DataDirs) -> Result<Account, String> {
    let store = AccountStore::load(dirs).map_err(|e| e.to_string())?;
    store
        .active()
        .cloned()
        .ok_or_else(|| "No account: sign in first".into())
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
        .map(|_| {
            *DIRS.lock().unwrap() = Some(dirs.clone());
            json!({ "dataDir": dirs.root().display().to_string() })
        });
    reply(&mut env, r)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_arcticlauncher_android_Core_versions(
    mut env: JNIEnv,
    _: JClass,
) -> jstring {
    let r = dirs().and_then(|d| {
        let m = VersionManifest::fetch(&d).map_err(|e| e.to_string())?;
        let releases: Vec<&str> = m
            .versions
            .iter()
            .filter(|v| v.kind == VersionKind::Release)
            .map(|v| v.id.as_str())
            .collect();
        Ok(json!({ "latest": m.latest.release, "releases": releases }))
    });
    reply(&mut env, r)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_arcticlauncher_android_Core_account(
    mut env: JNIEnv,
    _: JClass,
) -> jstring {
    let r = dirs().map(|d| match active_account(&d) {
        Ok(a) => json!({ "name": a.username, "kind": a.kind_label() }),
        Err(_) => json!({}),
    });
    reply(&mut env, r)
}

/// Offline accounts exist only in test builds, as on desktop.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_arcticlauncher_android_Core_addOffline(
    mut env: JNIEnv,
    _: JClass,
    name: JString,
) -> jstring {
    let name = arg(&mut env, &name);
    let r = dirs().and_then(|d| add_offline(&d, &name));
    reply(&mut env, r)
}

#[cfg(feature = "offline-accounts")]
fn add_offline(dirs: &DataDirs, name: &str) -> Result<Value, String> {
    let account = arctic_core::auth::offline::create(name).map_err(|e| e.to_string())?;
    let mut store = AccountStore::load(dirs).map_err(|e| e.to_string())?;
    let out = json!({ "name": account.username });
    store.upsert(account);
    store.save(dirs).map_err(|e| e.to_string())?;
    Ok(out)
}

#[cfg(not(feature = "offline-accounts"))]
fn add_offline(_: &DataDirs, _: &str) -> Result<Value, String> {
    Err("Offline accounts are not available in this build".into())
}

/// Microsoft sign-in, step 1: the code to enter at microsoft.com/link.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_arcticlauncher_android_Core_msaStart(
    mut env: JNIEnv,
    _: JClass,
) -> jstring {
    let r = dirs().and_then(|d| {
        let cfg = MsaConfig::load(&d).map_err(|e| e.to_string())?;
        let code = microsoft::start_device_code(&cfg).map_err(|e| e.to_string())?;
        let out = json!({
            "code": code.user_code,
            "uri": code.verification_uri,
            "expiresIn": code.expires_in,
        });
        CANCEL_LOGIN.store(false, std::sync::atomic::Ordering::Relaxed);
        *DEVICE_CODE.lock().unwrap() = Some(code);
        Ok(out)
    });
    reply(&mut env, r)
}

/// Step 2 (blocking): waits until the player has entered the code, then saves the account.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_arcticlauncher_android_Core_msaFinish(
    mut env: JNIEnv,
    _: JClass,
) -> jstring {
    let r = dirs().and_then(|d| {
        let cfg = MsaConfig::load(&d).map_err(|e| e.to_string())?;
        let code = DEVICE_CODE.lock().unwrap().take().ok_or("msaStart first")?;
        let account =
            microsoft::finish_device_code(&cfg, &code, &CANCEL_LOGIN).map_err(|e| e.to_string())?;
        let mut store = AccountStore::load(&d).map_err(|e| e.to_string())?;
        let out = json!({ "name": account.username });
        store.upsert(account);
        store.save(&d).map_err(|e| e.to_string())?;
        Ok(out)
    });
    reply(&mut env, r)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_arcticlauncher_android_Core_msaCancel(_: JNIEnv, _: JClass) {
    CANCEL_LOGIN.store(true, std::sync::atomic::Ordering::Relaxed);
}

/// Installs and prepares a version (blocking). `runtime` is
/// `{"javaHome", "natives", "tmpDir", "driver"}`. Returns `{"launchFile", "logFile", "gameDir"}`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_arcticlauncher_android_Core_prepare(
    mut env: JNIEnv,
    _: JClass,
    version: JString,
    runtime: JString,
) -> jstring {
    let version = arg(&mut env, &version);
    let runtime = arg(&mut env, &runtime);
    let r = dirs().and_then(|d| {
        let rt: Value = serde_json::from_str(&runtime).map_err(|e| e.to_string())?;
        let field = |k: &str| {
            rt[k]
                .as_str()
                .map(String::from)
                .ok_or(format!("runtime.{k} missing"))
        };
        let rt = Runtime {
            java_home: field("javaHome")?.into(),
            natives: field("natives")?.into(),
            tmp_dir: field("tmpDir")?.into(),
            gallium_driver: field("driver")?,
        };
        let account = active_account(&d)?;
        // Refresh a Microsoft session that has expired, as the desktop does before a launch.
        let (account, _) =
            arctic_core::auth::ensure_fresh(&d, &account).map_err(|e| e.to_string())?;
        let p = crate::prepare(&d, &version, &account, &rt, &|p| {
            *PROGRESS.lock().unwrap() = Some(json!({
                "stage": p.stage.to_string(),
                "done": p.done,
                "total": p.total,
                "bytesDone": p.bytes_done,
                "bytesTotal": p.bytes_total,
            }));
        })?;
        Ok(json!({
            "launchFile": p.launch_file.display().to_string(),
            "logFile": p.log_file.display().to_string(),
            "gameDir": p.game_dir.display().to_string(),
        }))
    });
    *PROGRESS.lock().unwrap() = None;
    reply(&mut env, r)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_arcticlauncher_android_Core_progress(
    mut env: JNIEnv,
    _: JClass,
) -> jstring {
    let p = PROGRESS
        .lock()
        .unwrap()
        .clone()
        .unwrap_or_else(|| json!({}));
    reply(&mut env, Ok(p))
}
