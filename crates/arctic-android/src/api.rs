//! What the Android app asks arctic-core for, as JSON in and JSON out: accounts, instances,
//! versions, launch preparation and logs. The app's screens are thin views over these calls,
//! so the behaviour (which files, which names, which rules) is the desktop launcher's.
//! [`dispatch`] has no Android in it and runs in host tests.

use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::sync::atomic::{AtomicBool, Ordering};

use arctic_core::auth::microsoft::{self, DeviceCode, MsaConfig};
use arctic_core::auth::{Account, AccountStore};
use arctic_core::instances::{self, Instance, Loader};
use arctic_core::launch::logparse::{Level, LogParser};
use arctic_core::loaders::{self, LoaderKind};
use arctic_core::servers::public;
use arctic_core::settings::Settings;
use arctic_core::storage::DataDirs;
use arctic_core::versions::VersionManifest;
use serde_json::{Value, json};

use crate::{PrepareOptions, Runtime};

static DEVICE_CODE: Mutex<Option<DeviceCode>> = Mutex::new(None);
static PROGRESS: Mutex<Option<Value>> = Mutex::new(None);
static CANCEL_LOGIN: AtomicBool = AtomicBool::new(false);

/// The most a log view gets in one read: the end of the file.
const LOG_TAIL_BYTES: u64 = 768 * 1024;
const LOG_MAX_LINES: usize = 4000;
/// Crash reports listed per instance (newest first).
const CRASH_REPORTS_SHOWN: usize = 5;

/// Stops a `msa_finish` that is waiting for the player.
pub fn cancel_login() {
    CANCEL_LOGIN.store(true, Ordering::Relaxed);
}

pub use crate::version_supported;

fn text<'a>(args: &'a Value, key: &str) -> Result<&'a str, String> {
    args[key]
        .as_str()
        .ok_or_else(|| format!("missing argument '{key}'"))
}

fn err(e: impl std::fmt::Display) -> String {
    e.to_string()
}

/// Runs one call. Blocking calls (`msa_finish`, `prepare`, `versions`) are made from
/// background threads by the app.
pub fn dispatch(dirs: &DataDirs, method: &str, args: &Value) -> Result<Value, String> {
    match method {
        "accounts" => accounts(dirs),
        "account_select" => {
            let mut store = AccountStore::load(dirs).map_err(err)?;
            if !store.set_active(text(args, "id")?) {
                return Err("That account is no longer here".into());
            }
            store.save(dirs).map_err(err)?;
            accounts(dirs)
        }
        "account_remove" => {
            let mut store = AccountStore::load(dirs).map_err(err)?;
            store.remove(text(args, "id")?);
            store.save(dirs).map_err(err)?;
            accounts(dirs)
        }
        "add_offline" => add_offline(dirs, text(args, "name")?),
        "msa_start" => msa_start(dirs),
        "msa_finish" => msa_finish(dirs),
        "versions" => versions(dirs, args["cached"].as_bool().unwrap_or(false)),
        "instances" => list_instances(dirs),
        "instance_create" => instance_create(dirs, args),
        "instance_remove" => {
            instances::remove(dirs, text(args, "id")?).map_err(err)?;
            list_instances(dirs)
        }
        "instance_update" => instance_update(dirs, args),
        "select" => select(dirs, args),
        "discover" => discover(),
        "server_add" => server_add(dirs, args),
        "prepare" => prepare(dirs, args),
        "progress" => Ok(PROGRESS.lock().unwrap().clone().unwrap_or(json!({}))),
        "log_sources" => log_sources(dirs, args),
        "log_read" => log_read(dirs, args),
        _ => Err(format!("unknown call '{method}'")),
    }
}

fn account_json(a: &Account, active: Option<&str>) -> Value {
    json!({
        "id": a.id,
        "name": a.username,
        "kind": a.kind_label(),
        "microsoft": a.is_microsoft(),
        "active": active == Some(a.id.as_str()),
    })
}

fn accounts(dirs: &DataDirs) -> Result<Value, String> {
    let store = AccountStore::load(dirs).map_err(err)?;
    let active = store.active().map(|a| a.id.clone());
    let list: Vec<Value> = store
        .accounts
        .iter()
        .map(|a| account_json(a, active.as_deref()))
        .collect();
    Ok(json!({
        "accounts": list,
        "offlineAllowed": cfg!(feature = "offline-accounts"),
    }))
}

fn save_new(dirs: &DataDirs, account: Account) -> Result<Value, String> {
    let mut store = AccountStore::load(dirs).map_err(err)?;
    let name = account.username.clone();
    store.upsert(account);
    store.save(dirs).map_err(err)?;
    Ok(json!({ "name": name }))
}

/// Offline accounts exist only in test builds, as on desktop.
#[cfg(feature = "offline-accounts")]
fn add_offline(dirs: &DataDirs, name: &str) -> Result<Value, String> {
    save_new(dirs, arctic_core::auth::offline::create(name).map_err(err)?)
}

#[cfg(not(feature = "offline-accounts"))]
fn add_offline(_: &DataDirs, _: &str) -> Result<Value, String> {
    Err("Offline accounts are not available in this build".into())
}

/// Microsoft sign-in, step 1: the code to enter at microsoft.com/link.
fn msa_start(dirs: &DataDirs) -> Result<Value, String> {
    let cfg = MsaConfig::load(dirs).map_err(err)?;
    let code = microsoft::start_device_code(&cfg).map_err(err)?;
    let out = json!({
        "code": code.user_code,
        "uri": code.verification_uri,
        "expiresIn": code.expires_in,
    });
    CANCEL_LOGIN.store(false, Ordering::Relaxed);
    *DEVICE_CODE.lock().unwrap() = Some(code);
    Ok(out)
}

/// Step 2 (blocking): waits until the player has entered the code, then saves the account.
fn msa_finish(dirs: &DataDirs) -> Result<Value, String> {
    let cfg = MsaConfig::load(dirs).map_err(err)?;
    let code = DEVICE_CODE
        .lock()
        .unwrap()
        .take()
        .ok_or("msa_start first")?;
    let account = microsoft::finish_device_code(&cfg, &code, &CANCEL_LOGIN).map_err(err)?;
    save_new(dirs, account)
}

/// Release ids this build can start, newest first. `cached`: only what is on disk (instant,
/// for the first paint); otherwise Mojang's list is fetched, falling back to the cache.
fn versions(dirs: &DataDirs, cached: bool) -> Result<Value, String> {
    let manifest = if cached {
        VersionManifest::cached(dirs)
    } else {
        Some(VersionManifest::fetch(dirs).map_err(err)?)
    };
    let releases: Vec<&str> = manifest
        .iter()
        .flat_map(|m| m.releases())
        .map(|v| v.id.as_str())
        .filter(|id| version_supported(id))
        .collect();
    Ok(json!({ "releases": releases, "known": manifest.is_some() }))
}

fn instance_json(i: &Instance, settings: &Settings, selected: &str) -> Value {
    let version = i.version.clone().or_else(|| settings.last_version.clone());
    json!({
        "id": i.id,
        "name": i.name,
        "kind": i.kind_label(),
        "builtin": i.builtin,
        "loader": i.loader.label().to_lowercase(),
        "maxMemoryMb": i.max_memory_mb,
        // Fabric instances can run without the Arctic Client and the performance mods.
        "hasArcticSwitch": i.has_arctic_switch(),
        "arcticMod": i.arctic_client(),
        "performance": i.performance,
        // The Arctic instance follows the version picked on the Play screen.
        "version": version,
        "supported": version.as_deref().is_none_or(version_supported),
        "selected": i.id == selected,
    })
}

fn list_instances(dirs: &DataDirs) -> Result<Value, String> {
    dirs.ensure().map_err(err)?;
    let settings = Settings::load(dirs).unwrap_or_default();
    let default = instances::load_default(dirs).map_err(err)?;
    let custom = instances::list_custom(dirs).map_err(err)?;
    let selected = settings
        .last_instance
        .clone()
        .filter(|id| custom.iter().any(|i| &i.id == id))
        .unwrap_or_else(|| default.id.clone());
    let list: Vec<Value> = std::iter::once(&default)
        .chain(&custom)
        .map(|i| instance_json(i, &settings, &selected))
        .collect();
    Ok(json!({
        "instances": list,
        "selected": selected,
        "version": settings.last_version,
    }))
}

/// `{"name", "version", "loader": "vanilla" | "fabric"}`.
fn instance_create(dirs: &DataDirs, args: &Value) -> Result<Value, String> {
    let version = text(args, "version")?;
    if !version_supported(version) {
        return Err(format!(
            "Minecraft {version} can't run on Android yet ({} can)",
            crate::SUPPORTED_VERSIONS
        ));
    }
    let loader = match text(args, "loader")? {
        "vanilla" => Loader::Vanilla,
        "fabric" => Loader::Fabric {
            version: loaders::default_loader_version(LoaderKind::Fabric, version).map_err(err)?,
        },
        other => return Err(format!("{other} instances can't run on Android yet")),
    };
    let name = instances::free_name(dirs, text(args, "name")?).map_err(err)?;
    let created = instances::create(dirs, &name, version, loader).map_err(err)?;
    remember(dirs, Some(&created.id), None)?;
    list_instances(dirs)
}

/// Edits one of the player's own instances: `{"id", "name"?, "maxMemoryMb"? (0: the launcher's
/// default), "arcticMod"?, "performance"?}`. What is left out stays as it is.
fn instance_update(dirs: &DataDirs, args: &Value) -> Result<Value, String> {
    let mut instance = instances::find(dirs, text(args, "id")?).map_err(err)?;
    if instance.builtin {
        return Err("The Arctic instance can't be edited".into());
    }
    if let Some(name) = args["name"].as_str().map(str::trim)
        && name != instance.name
    {
        if name.is_empty() {
            return Err("The name can't be empty".into());
        }
        instance.name = instances::free_name(dirs, name).map_err(err)?;
    }
    if let Some(mb) = args["maxMemoryMb"].as_u64() {
        instance.max_memory_mb = (mb > 0).then_some(mb as u32);
    }
    if instance.has_arctic_switch() {
        if let Some(on) = args["arcticMod"].as_bool() {
            instance.arctic_mod = on;
        }
        if let Some(on) = args["performance"].as_bool() {
            instance.performance = on;
        }
    }
    instance.save(dirs).map_err(err)?;
    list_instances(dirs)
}

/// The public server list of the Arctic server, in its random order (the desktop's Discover).
fn discover() -> Result<Value, String> {
    let servers = public::browse(&arctic_core::cosmetics::base_url()).map_err(err)?;
    let list: Vec<Value> = servers
        .iter()
        .map(|s| {
            json!({
                "id": s.id,
                "address": s.address,
                "name": s.name,
                "description": s.description,
                "tags": s.tags,
                "cracked": s.cracked,
                "online": s.online,
                "players": s.players,
                "maxPlayers": s.max_players,
                "version": s.version,
                "partner": s.partner,
                "partnerTier": s.partner_tier,
            })
        })
        .collect();
    Ok(json!({ "servers": list }))
}

/// Puts a server on an instance's multiplayer list: `{"instance", "name", "address"}`.
/// `added` is false when that address was on the list already.
fn server_add(dirs: &DataDirs, args: &Value) -> Result<Value, String> {
    let instance = instances::find(dirs, text(args, "instance")?).map_err(err)?;
    let added = arctic_core::servers::add(
        &instance.game_dir(dirs),
        text(args, "name")?,
        text(args, "address")?,
    )
    .map_err(err)?;
    Ok(json!({ "added": added }))
}

/// Remembers the Play screen's choice like the desktop does (`last_instance`, `last_version`).
fn remember(dirs: &DataDirs, instance: Option<&str>, version: Option<&str>) -> Result<(), String> {
    let mut settings = Settings::load(dirs).unwrap_or_default();
    if let Some(id) = instance {
        let default = instances::load_default(dirs).map_err(err)?;
        settings.last_instance = (id != default.id).then(|| id.to_owned());
    }
    if let Some(v) = version {
        settings.last_version = Some(v.to_owned());
    }
    settings.save(dirs).map_err(err)
}

fn select(dirs: &DataDirs, args: &Value) -> Result<Value, String> {
    remember(dirs, args["instance"].as_str(), args["version"].as_str())?;
    list_instances(dirs)
}

/// Installs and prepares an instance (blocking). `{"instance", "runtime": {"javaHome",
/// "natives", "tmpDir", "driver", "forceGl"}, "maxMemoryMb"}`. Returns `{"launchFile", "logFile",
/// "gameDir", "version", "instance"}`. `"server"`: an address to join straight away.
fn prepare(dirs: &DataDirs, args: &Value) -> Result<Value, String> {
    let rt = &args["runtime"];
    let field = |k: &str| {
        rt[k]
            .as_str()
            .map(String::from)
            .ok_or(format!("runtime.{k} missing"))
    };
    let runtime = Runtime {
        java_home: field("javaHome")?.into(),
        natives: field("natives")?.into(),
        tmp_dir: field("tmpDir")?.into(),
        gallium_driver: field("driver")?,
        force_gl: rt["forceGl"].as_bool().unwrap_or(false),
        lwjgl: None,
        lwjgl2: None,
        sdl: None,
    };
    let options = PrepareOptions {
        instance: args["instance"].as_str().map(String::from),
        version: args["version"].as_str().map(String::from),
        max_memory_mb: args["maxMemoryMb"].as_u64().map(|m| m as u32),
        server: args["server"].as_str().map(String::from),
    };
    let store = AccountStore::load(dirs).map_err(err)?;
    let account = store.active().cloned().ok_or("No account: sign in first")?;
    // Refresh a Microsoft session that has expired, as the desktop does before a launch.
    let (account, _) = arctic_core::auth::ensure_fresh(dirs, &account).map_err(err)?;
    let result = crate::prepare(dirs, &options, &account, &runtime, &|p| {
        *PROGRESS.lock().unwrap() = Some(json!({
            "stage": p.stage.to_string(),
            "done": p.done,
            "total": p.total,
            "bytesDone": p.bytes_done,
            "bytesTotal": p.bytes_total,
        }));
    });
    *PROGRESS.lock().unwrap() = None;
    let p = result?;
    Ok(json!({
        "launchFile": p.launch_file.display().to_string(),
        "logFile": p.log_file.display().to_string(),
        "gameDir": p.game_dir.display().to_string(),
        "version": p.version,
        "instance": p.instance,
    }))
}

struct Source {
    kind: &'static str,
    /// The instance's name, or the file's name for a crash report.
    label: String,
    path: PathBuf,
}

/// Every log the Logs tab can show, newest first within its kind: the launcher's own log, each
/// instance's game output (what the game process and the graphics driver printed), Android's
/// log of that game, Minecraft's `latest.log` and crash reports.
/// `{"extra": [dir, …]}` adds folders of the app's own (`*.log`/`*.txt` in them are listed).
fn log_sources(dirs: &DataDirs, args: &Value) -> Result<Value, String> {
    let mut sources = vec![Source {
        kind: "launcher",
        label: String::new(),
        path: crate::logger::path(dirs),
    }];
    let mut all = vec![instances::load_default(dirs).map_err(err)?];
    all.extend(instances::list_custom(dirs).map_err(err)?);
    for i in &all {
        let game = dirs.logs().join(format!("game-{}.log", i.id));
        sources.push(Source {
            kind: "game",
            label: i.name.clone(),
            path: game.clone(),
        });
        // Android's own log of the last game (a native crash is only there); the app saves it.
        sources.push(Source {
            kind: "android",
            label: i.name.clone(),
            path: game.with_extension("logcat.txt"),
        });
        let game_dir = i.game_dir(dirs);
        sources.push(Source {
            kind: "latest",
            label: i.name.clone(),
            path: game_dir.join("logs").join("latest.log"),
        });
        let mut crashes = files_in(&game_dir.join("crash-reports"), &["txt"]);
        crashes.extend(
            files_in(&game_dir, &["log"])
                .into_iter()
                .filter(|p| file_name(p).starts_with("hs_err_pid")),
        );
        crashes.sort_by_key(|p| std::cmp::Reverse(modified(p)));
        for path in crashes.into_iter().take(CRASH_REPORTS_SHOWN) {
            sources.push(Source {
                kind: "crash",
                label: file_name(&path),
                path,
            });
        }
    }
    for dir in args["extra"].as_array().into_iter().flatten() {
        for path in files_in(Path::new(dir.as_str().unwrap_or_default()), &["log", "txt"]) {
            sources.push(Source {
                kind: "app",
                label: file_name(&path),
                path,
            });
        }
    }
    let list: Vec<Value> = sources
        .iter()
        .filter_map(|s| {
            let meta = std::fs::metadata(&s.path).ok()?;
            (meta.is_file() && meta.len() > 0).then(|| {
                json!({
                    "kind": s.kind,
                    "label": s.label,
                    "path": s.path.display().to_string(),
                    "size": meta.len(),
                    "modified": modified(&s.path),
                })
            })
        })
        .collect();
    Ok(json!({ "sources": list }))
}

fn file_name(path: &Path) -> String {
    path.file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_default()
}

fn modified(path: &Path) -> u64 {
    std::fs::metadata(path)
        .and_then(|m| m.modified())
        .ok()
        .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
        .map_or(0, |d| d.as_secs())
}

fn files_in(dir: &Path, extensions: &[&str]) -> Vec<PathBuf> {
    let Ok(entries) = std::fs::read_dir(dir) else {
        return Vec::new();
    };
    entries
        .flatten()
        .map(|e| e.path())
        .filter(|p| {
            p.is_file()
                && p.extension()
                    .and_then(|e| e.to_str())
                    .is_some_and(|e| extensions.contains(&e))
        })
        .collect()
}

/// The end of a log as readable lines, through the desktop's log parser (log4j XML events
/// become `[thread/LEVEL] message`). `{"path", "minLevel": 0..3, "query", "roots": [dir, …]}`;
/// the file must be inside the launcher's data folder or one of `roots`.
fn log_read(dirs: &DataDirs, args: &Value) -> Result<Value, String> {
    use std::io::{Read, Seek, SeekFrom};
    let path = Path::new(text(args, "path")?).canonicalize().map_err(err)?;
    let mut roots = vec![dirs.root().to_path_buf()];
    roots.extend(
        args["roots"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(|r| r.as_str().map(PathBuf::from)),
    );
    let inside = roots
        .iter()
        .filter_map(|r| r.canonicalize().ok())
        .any(|r| path.starts_with(r));
    if !inside {
        return Err("not one of the launcher's logs".into());
    }
    let min_level = match args["minLevel"].as_u64().unwrap_or(0) {
        0 => Level::Debug,
        1 => Level::Info,
        2 => Level::Warn,
        _ => Level::Error,
    };
    let query = args["query"].as_str().unwrap_or("").trim().to_lowercase();

    let mut file = std::fs::File::open(&path).map_err(err)?;
    let size = file.metadata().map_err(err)?.len();
    let start = size.saturating_sub(LOG_TAIL_BYTES);
    file.seek(SeekFrom::Start(start)).map_err(err)?;
    let mut bytes = Vec::new();
    file.read_to_end(&mut bytes).map_err(err)?;
    let text = String::from_utf8_lossy(&bytes);
    // A tail starts in the middle of a line: drop that piece.
    let text = match (start, text.find('\n')) {
        (0, _) | (_, None) => &text[..],
        (_, Some(i)) => &text[i + 1..],
    };
    let mut parser = LogParser::default();
    let mut lines = Vec::new();
    for raw in text.lines() {
        lines.extend(parser.feed(raw));
    }
    lines.extend(parser.finish());
    let total = lines.len();
    let mut shown: Vec<Value> = lines
        .iter()
        .filter(|l| l.level >= min_level)
        .filter(|l| query.is_empty() || l.text.to_lowercase().contains(&query))
        .map(|l| json!([l.level as u8, l.text]))
        .collect();
    if shown.len() > LOG_MAX_LINES {
        shown.drain(..shown.len() - LOG_MAX_LINES);
    }
    Ok(json!({
        "lines": shown,
        "total": total,
        "size": size,
        "truncated": start > 0,
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn dirs() -> (tempfile::TempDir, DataDirs) {
        let tmp = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(tmp.path().join("arctic"));
        dirs.ensure().unwrap();
        (tmp, dirs)
    }

    fn call(dirs: &DataDirs, method: &str, args: Value) -> Value {
        dispatch(dirs, method, &args).unwrap()
    }

    #[test]
    fn only_versions_with_matching_natives_are_offered() {
        assert!(version_supported("26.1"));
        assert!(version_supported("26.2.1"));
        assert!(version_supported("26.1.2"));
        // 26.3 opens its window with SDL3 (LWJGL 3.4.3).
        assert!(version_supported("26.3"));
        assert!(version_supported("26.3.1"));
        // Not run here yet.
        assert!(!version_supported("26.4"));
        assert!(!version_supported("27.0"));
        assert!(!version_supported("26.3-snapshot-1"));
        // LWJGL 3.2.2 to 3.3.3.
        assert!(version_supported("1.21.11"));
        assert!(version_supported("1.20.1"));
        assert!(version_supported("1.16.5"));
        assert!(version_supported("1.14"));
        // LWJGL 2, through our own layer.
        assert!(version_supported("1.12.2"));
        assert!(version_supported("1.8.9"));
        assert!(version_supported("1.8"));
        // LWJGL 3.1/3.2.1, and versions older than the Arctic Client goes.
        assert!(!version_supported("1.13.2"));
        assert!(!version_supported("1.7.10"));
        assert!(!version_supported("b1.7.3"));
    }

    #[cfg(feature = "offline-accounts")]
    #[test]
    fn accounts_can_be_added_switched_and_removed() {
        let (_tmp, dirs) = dirs();
        assert_eq!(call(&dirs, "accounts", json!({}))["accounts"], json!([]));
        call(&dirs, "add_offline", json!({ "name": "Alex" }));
        call(&dirs, "add_offline", json!({ "name": "Steve" }));
        let list = call(&dirs, "accounts", json!({}));
        let accounts = list["accounts"].as_array().unwrap();
        assert_eq!(accounts.len(), 2);
        // The newest account is the active one, as on desktop.
        assert_eq!(accounts[1]["name"], "Steve");
        assert_eq!(accounts[1]["active"], true);
        let alex = accounts[0]["id"].as_str().unwrap().to_owned();
        let list = call(&dirs, "account_select", json!({ "id": alex }));
        assert_eq!(list["accounts"][0]["active"], true);
        assert_eq!(list["accounts"][1]["active"], false);
        let list = call(&dirs, "account_remove", json!({ "id": alex }));
        assert_eq!(list["accounts"].as_array().unwrap().len(), 1);
        assert_eq!(list["accounts"][0]["active"], true);
        assert!(dispatch(&dirs, "account_select", &json!({ "id": alex })).is_err());
        assert!(dispatch(&dirs, "add_offline", &json!({ "name": "no spaces!" })).is_err());
    }

    #[test]
    fn instances_list_starts_with_arctic_and_remembers_the_selection() {
        let (_tmp, dirs) = dirs();
        let list = call(&dirs, "instances", json!({}));
        let first = &list["instances"][0];
        assert_eq!(first["builtin"], true);
        assert_eq!(first["name"], "Arctic");
        assert_eq!(first["selected"], true);
        assert_eq!(first["supported"], true);

        let list = call(
            &dirs,
            "instance_create",
            json!({ "name": "Survival", "version": "26.2", "loader": "vanilla" }),
        );
        let made = &list["instances"][1];
        assert_eq!(made["name"], "Survival");
        assert_eq!(made["kind"], "Vanilla");
        assert_eq!(made["version"], "26.2");
        assert_eq!(made["selected"], true);
        let id = made["id"].as_str().unwrap().to_owned();

        // The Arctic instance follows the version picked on the Play screen.
        let arctic = first["id"].as_str().unwrap();
        let list = call(
            &dirs,
            "select",
            json!({ "instance": arctic, "version": "26.1" }),
        );
        assert_eq!(list["instances"][0]["selected"], true);
        assert_eq!(list["instances"][0]["version"], "26.1");
        assert_eq!(list["instances"][1]["version"], "26.2");

        // Versions without Android natives are refused, with the reason.
        let old = dispatch(
            &dirs,
            "instance_create",
            &json!({ "name": "Old", "version": "1.7.10", "loader": "vanilla" }),
        );
        assert!(old.unwrap_err().contains("26.1"));

        // Editing: a new name, a memory limit, and the switches (a Vanilla instance has none).
        let list = call(
            &dirs,
            "instance_update",
            json!({ "id": id, "name": "Hardcore", "maxMemoryMb": 2048, "arcticMod": true }),
        );
        let edited = &list["instances"][1];
        assert_eq!(edited["name"], "Hardcore");
        assert_eq!(edited["maxMemoryMb"], 2048);
        assert_eq!(edited["hasArcticSwitch"], false);
        assert_eq!(edited["arcticMod"], false);
        let list = call(
            &dirs,
            "instance_update",
            json!({ "id": id, "maxMemoryMb": 0 }),
        );
        assert_eq!(list["instances"][1]["maxMemoryMb"], Value::Null);
        assert_eq!(list["instances"][1]["name"], "Hardcore");
        assert!(dispatch(&dirs, "instance_update", &json!({ "id": id, "name": " " })).is_err());
        assert!(
            dispatch(
                &dirs,
                "instance_update",
                &json!({ "id": arctic, "name": "x" })
            )
            .is_err()
        );

        // A server from Discover goes on the instance's multiplayer list once.
        let server = json!({ "instance": id, "name": "Example", "address": "play.example.net" });
        assert_eq!(call(&dirs, "server_add", server.clone())["added"], true);
        assert_eq!(call(&dirs, "server_add", server)["added"], false);
        let bad = json!({ "instance": id, "name": "x", "address": "" });
        assert!(dispatch(&dirs, "server_add", &bad).is_err());
        let forge = dispatch(
            &dirs,
            "instance_create",
            &json!({ "name": "Forge", "version": "26.2", "loader": "forge" }),
        );
        assert!(forge.is_err());

        let list = call(&dirs, "instance_remove", json!({ "id": id }));
        assert_eq!(list["instances"].as_array().unwrap().len(), 1);
        assert_eq!(list["instances"][0]["selected"], true);
        assert!(dispatch(&dirs, "instance_remove", &json!({ "id": arctic })).is_err());
    }

    #[test]
    fn logs_are_listed_and_read_through_the_desktop_parser() {
        let (tmp, dirs) = dirs();
        let arctic = instances::load_default(&dirs).unwrap();
        std::fs::create_dir_all(dirs.logs()).unwrap();
        let game = dirs.logs().join(format!("game-{}.log", arctic.id));
        std::fs::write(
            &game,
            "[ArcticRuntime] creating JVM\n\
             <log4j:Event logger=\"a\" timestamp=\"1795968551877\" level=\"WARN\" thread=\"main\">\n\
             \x20 <log4j:Message><![CDATA[Failed to load Vulkan loader]]></log4j:Message>\n\
             </log4j:Event>\n\
             Exception in thread \"main\" java.lang.Error: boom\n",
        )
        .unwrap();
        std::fs::write(
            game.with_extension("logcat.txt"),
            "F libc: Fatal signal 6\n",
        )
        .unwrap();
        let crashes = arctic.game_dir(&dirs).join("crash-reports");
        std::fs::create_dir_all(&crashes).unwrap();
        std::fs::write(crashes.join("crash-1-client.txt"), "---- Crash ----\n").unwrap();
        let extra = tmp.path().join("app-logs");
        std::fs::create_dir_all(&extra).unwrap();
        std::fs::write(extra.join("runtime-install.log"), "unpacked\n").unwrap();

        let listed = call(&dirs, "log_sources", json!({ "extra": [extra] }));
        let kinds: Vec<&str> = listed["sources"]
            .as_array()
            .unwrap()
            .iter()
            .map(|s| s["kind"].as_str().unwrap())
            .collect();
        // No launcher log was written in this test, and empty or missing files aren't listed.
        assert_eq!(kinds, ["game", "android", "crash", "app"]);
        assert_eq!(listed["sources"][0]["label"], "Arctic");

        let read = call(&dirs, "log_read", json!({ "path": game }));
        let lines = read["lines"].as_array().unwrap();
        assert_eq!(lines.len(), 3);
        assert!(
            lines[1][1]
                .as_str()
                .unwrap()
                .contains("Failed to load Vulkan loader")
        );
        assert_eq!(lines[1][0], Level::Warn as u8);
        let warnings = call(&dirs, "log_read", json!({ "path": game, "minLevel": 2 }));
        assert_eq!(warnings["lines"].as_array().unwrap().len(), 2);
        let found = call(
            &dirs,
            "log_read",
            json!({ "path": game, "query": "VULKAN" }),
        );
        assert_eq!(found["lines"].as_array().unwrap().len(), 1);

        // Only the launcher's own files can be read.
        let outside = tmp.path().join("secret.txt");
        std::fs::write(&outside, "x").unwrap();
        assert!(dispatch(&dirs, "log_read", &json!({ "path": outside })).is_err());
        let app = extra.join("runtime-install.log");
        assert!(dispatch(&dirs, "log_read", &json!({ "path": app })).is_err());
        let ok = call(&dirs, "log_read", json!({ "path": app, "roots": [extra] }));
        assert_eq!(ok["lines"].as_array().unwrap().len(), 1);
    }

    #[test]
    fn a_long_log_is_read_from_its_end() {
        let (_tmp, dirs) = dirs();
        let path = dirs.root().join("big.log");
        let mut text = String::new();
        for i in 0..40_000 {
            text.push_str(&format!("[12:00:00] [main/INFO]: line number {i}\n"));
        }
        std::fs::write(&path, &text).unwrap();
        let read = call(&dirs, "log_read", json!({ "path": path }));
        let lines = read["lines"].as_array().unwrap();
        assert_eq!(read["truncated"], true);
        assert!(lines.len() <= LOG_MAX_LINES);
        assert!(
            lines.last().unwrap()[1]
                .as_str()
                .unwrap()
                .ends_with("39999")
        );
        // The cut never leaves half a line at the top.
        assert!(lines[0][1].as_str().unwrap().starts_with("[12:00:00]"));
    }

    #[test]
    fn unknown_calls_and_missing_arguments_are_errors() {
        let (_tmp, dirs) = dirs();
        assert!(dispatch(&dirs, "nope", &json!({})).is_err());
        assert!(dispatch(&dirs, "account_select", &json!({})).is_err());
        assert!(dispatch(&dirs, "prepare", &json!({})).is_err());
    }
}
