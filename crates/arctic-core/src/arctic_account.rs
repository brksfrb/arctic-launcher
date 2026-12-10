//! Arctic accounts: a username and password that own in-game names, friends and synced settings,
//! so nothing is tied to one PC.
//!
//! The account's session lives in `arctic-account.json` in the profile folder, encrypted like every
//! other sign-in (see [`crate::secret`]). An in-game name inside the account is an offline
//! [`Account`] with `arctic` set to the name's id on the server; its cosmetics token comes from the
//! account's session instead of a key on this PC (see `cosmetics::token_for`).
//!
//! Sync keeps two things on the server: the launcher settings that make sense on any PC (never
//! memory, Java, window or device choices), and the list of instances with their Modrinth mods, so
//! they can be installed again elsewhere. Worlds and game files are never uploaded.

use std::collections::BTreeMap;
use std::path::PathBuf;

use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};

use crate::instances::{self, Instance, InstanceIcon, Loader};
use crate::net::agent;
use crate::settings::Settings;
use crate::storage::{DataDirs, load_json, save_json};
use crate::{Error, Result};

const FILE: &str = "arctic-account.json";
const MAX_BYTES: u64 = 1024 * 1024;

/// One of the account's names or attached accounts, as the server lists it.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Identity {
    pub id: String,
    pub name: String,
    /// `name` (made in the account), `legacy` (an old offline name moved in) or `microsoft`.
    pub kind: String,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct AccountInfo {
    pub id: String,
    pub login: String,
    /// The confirmed recovery address, partly hidden.
    pub email: Option<String>,
    pub email_pending: Option<String>,
    pub two_factor: bool,
    /// One look for every offline name in the account.
    pub shared_look: bool,
    pub discord: Option<String>,
    pub identities: Vec<Identity>,
    pub sessions: i64,
    /// Whether the server can mail codes at all.
    pub email_codes: bool,
}

/// What was synced last, per kind, so a later sync knows which side changed.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
struct SyncState {
    version: i64,
    /// Hash of what this PC had right after that sync.
    hash: String,
    /// Instance ids this PC had then (one missing now was removed here).
    known: Vec<String>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(default)]
struct Stored {
    #[serde(with = "crate::secret::on_disk_opt")]
    session: Option<String>,
    /// The server the session is for.
    server: String,
    info: Option<AccountInfo>,
    sync: BTreeMap<String, SyncState>,
    /// Instances in the account that aren't on this PC (shown as "from your account").
    cloud_instances: Vec<CloudInstance>,
}

fn path(dirs: &DataDirs) -> PathBuf {
    dirs.profile_root().join(FILE)
}

/// Reading, changing and writing the file happens one at a time.
static LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

fn held() -> std::sync::MutexGuard<'static, ()> {
    LOCK.lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

fn load(dirs: &DataDirs) -> Stored {
    load_json(&path(dirs)).ok().flatten().unwrap_or_default()
}

fn update(dirs: &DataDirs, change: impl FnOnce(&mut Stored)) -> Result<()> {
    let _held = held();
    let mut stored = load(dirs);
    change(&mut stored);
    save_json(&path(dirs), &stored)
}

/// The account signed in on this profile (as last seen), if any.
pub fn signed_in(dirs: &DataDirs, base: &str) -> Option<AccountInfo> {
    let stored = load(dirs);
    stored
        .session
        .as_ref()
        .filter(|s| !s.is_empty() && stored.server == base)?;
    stored.info
}

fn session(dirs: &DataDirs, base: &str) -> Result<String> {
    let stored = load(dirs);
    stored
        .session
        .filter(|s| !s.is_empty() && stored.server == base)
        .ok_or_else(|| Error::Auth("sign in to your Arctic account first".into()))
}

/// A refusal from the server, with its machine-readable code.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Refusal {
    pub status: u16,
    pub code: String,
    pub message: String,
    /// The partly hidden address a code went to (`email_code_required`).
    pub email: Option<String>,
}

fn request(
    method: &str,
    url: &str,
    token: Option<&str>,
    body: Option<Value>,
) -> Result<std::result::Result<Value, Refusal>> {
    let a = agent();
    let auth = token.map(|t| format!("Bearer {t}")).unwrap_or_default();
    macro_rules! with_auth {
        ($req:expr) => {{
            let req = $req;
            let req = if token.is_some() {
                req.header("Authorization", &auth)
            } else {
                req
            };
            req.config().http_status_as_error(false).build()
        }};
    }
    let mut resp = match (method, body) {
        ("GET", _) => with_auth!(a.get(url)).call(),
        ("PUT", b) => with_auth!(a.put(url)).send_json(b.unwrap_or(Value::Null)),
        (_, Some(b)) => with_auth!(a.post(url)).send_json(b),
        (_, None) => with_auth!(a.post(url)).send_empty(),
    }?;
    let status = resp.status().as_u16();
    let value: Value = resp
        .body_mut()
        .with_config()
        .limit(MAX_BYTES)
        .read_json()
        .unwrap_or(Value::Null);
    if (200..300).contains(&status) {
        return Ok(Ok(value));
    }
    let text = |key: &str| value[key].as_str().map(str::to_owned);
    Ok(Err(Refusal {
        status,
        code: text("code").unwrap_or_default(),
        message: text("error").unwrap_or_else(|| match status {
            404 => "Arctic accounts aren't available on this server yet.".into(),
            _ => format!("The Arctic server returned {status}."),
        }),
        email: text("email"),
    }))
}

fn refused(r: Refusal) -> Error {
    if r.status == 401 {
        Error::Auth(r.message)
    } else {
        Error::Other(r.message)
    }
}

/// A call as the signed-in account. A session the server no longer knows is forgotten here too.
fn authed(
    dirs: &DataDirs,
    base: &str,
    method: &str,
    path: &str,
    body: Option<Value>,
) -> Result<Value> {
    let token = session(dirs, base)?;
    match request(method, &format!("{base}{path}"), Some(&token), body)? {
        Ok(v) => Ok(v),
        Err(r) => {
            if r.code == "signed_out" {
                let _ = update(dirs, |s| {
                    s.session = None;
                    s.info = None;
                });
            }
            Err(refused(r))
        }
    }
}

fn device_name() -> String {
    std::env::var("COMPUTERNAME")
        .or_else(|_| std::env::var("HOSTNAME"))
        .unwrap_or_else(|_| "Arctic Launcher".into())
}

fn keep_session(dirs: &DataDirs, base: &str, answer: &Value) -> Result<AccountInfo> {
    let token = answer["session"]
        .as_str()
        .ok_or_else(|| Error::Other("the server sent no session".into()))?
        .to_owned();
    let info: AccountInfo = serde_json::from_value(answer["account"].clone())
        .map_err(|e| Error::Other(format!("unreadable account: {e}")))?;
    update(dirs, |s| {
        // Another account's sync state means nothing for this one.
        if s.info.as_ref().map(|i| &i.id) != Some(&info.id) {
            s.sync.clear();
            s.cloud_instances.clear();
        }
        s.session = Some(token);
        s.server = base.to_owned();
        s.info = Some(info.clone());
    })?;
    Ok(info)
}

pub fn register(
    dirs: &DataDirs,
    base: &str,
    login: &str,
    password: &str,
    email: Option<&str>,
) -> Result<AccountInfo> {
    let body = json!({
        "login": login.trim(),
        "password": password,
        "email": email.map(str::trim).filter(|e| !e.is_empty()),
        "device": device_name(),
    });
    match request(
        "POST",
        &format!("{base}/v1/account/register"),
        None,
        Some(body),
    )? {
        Ok(answer) => keep_session(dirs, base, &answer),
        Err(r) => Err(Error::Other(r.message)),
    }
}

/// How a sign-in attempt ended.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SignIn {
    Done(AccountInfo),
    /// Two-step sign-in is on: ask for the authenticator app's code and try again.
    NeedTotp,
    /// A code went to the recovery address (partly hidden): ask for it and try again.
    NeedEmailCode(String),
}

pub fn sign_in(
    dirs: &DataDirs,
    base: &str,
    login: &str,
    password: &str,
    totp: Option<&str>,
    email_code: Option<&str>,
) -> Result<SignIn> {
    let body = json!({
        "login": login.trim(),
        "password": password,
        "totp": totp,
        "email_code": email_code,
        "device": device_name(),
    });
    match request(
        "POST",
        &format!("{base}/v1/account/login"),
        None,
        Some(body),
    )? {
        Ok(answer) => keep_session(dirs, base, &answer).map(SignIn::Done),
        Err(r) if r.code == "totp_required" => Ok(SignIn::NeedTotp),
        Err(r) if r.code == "email_code_required" => {
            Ok(SignIn::NeedEmailCode(r.email.unwrap_or_default()))
        }
        Err(r) => Err(Error::Other(r.message)),
    }
}

/// Ask for a password-reset code at the recovery address. Says nothing about whether the account
/// exists or has one.
pub fn reset_start(base: &str, login: &str) -> Result<()> {
    let body = json!({ "login": login.trim() });
    match request(
        "POST",
        &format!("{base}/v1/account/reset/start"),
        None,
        Some(body),
    )? {
        Ok(_) => Ok(()),
        Err(r) => Err(Error::Other(r.message)),
    }
}

/// Set a new password with a mailed code (or one a moderator gave after a manual check).
pub fn reset_finish(
    dirs: &DataDirs,
    base: &str,
    login: &str,
    code: &str,
    password: &str,
) -> Result<AccountInfo> {
    let body = json!({
        "login": login.trim(),
        "code": code.trim(),
        "password": password,
        "device": device_name(),
    });
    match request(
        "POST",
        &format!("{base}/v1/account/reset/finish"),
        None,
        Some(body),
    )? {
        Ok(answer) => keep_session(dirs, base, &answer),
        Err(r) => Err(Error::Other(r.message)),
    }
}

/// The account as the server has it now (also refreshes what is kept on this PC).
pub fn refresh(dirs: &DataDirs, base: &str) -> Result<AccountInfo> {
    let info: AccountInfo = serde_json::from_value(authed(dirs, base, "GET", "/v1/account", None)?)
        .map_err(|e| Error::Other(format!("unreadable account: {e}")))?;
    update(dirs, |s| s.info = Some(info.clone()))?;
    Ok(info)
}

/// Sign out on this PC. The local copy goes even when the server can't be reached.
pub fn sign_out(dirs: &DataDirs, base: &str) -> Result<()> {
    if let Ok(token) = session(dirs, base) {
        let _ = request(
            "POST",
            &format!("{base}/v1/account/logout"),
            Some(&token),
            None,
        );
    }
    // The names' cached sessions (keyed by their id in the account) leave with the sign-out.
    let ids: Vec<String> = load(dirs)
        .info
        .map(|i| i.identities.into_iter().map(|i| i.id).collect())
        .unwrap_or_default();
    crate::cosmetics::forget_arctic_tokens(dirs, base, &ids);
    update(dirs, |s| *s = Stored::default())
}

pub fn sign_out_others(dirs: &DataDirs, base: &str) -> Result<()> {
    authed(dirs, base, "POST", "/v1/account/logout-others", None).map(drop)
}

pub fn change_password(dirs: &DataDirs, base: &str, old: &str, new: &str) -> Result<()> {
    let body = json!({ "old": old, "new": new });
    authed(dirs, base, "POST", "/v1/account/password", Some(body)).map(drop)
}

/// Set the recovery address: a code is mailed to it and [`verify_email`] confirms it.
pub fn set_email(dirs: &DataDirs, base: &str, email: &str, password: &str) -> Result<()> {
    let body = json!({ "email": email.trim(), "password": password });
    authed(dirs, base, "POST", "/v1/account/email", Some(body)).map(drop)
}

pub fn verify_email(dirs: &DataDirs, base: &str, code: &str) -> Result<()> {
    let body = json!({ "code": code.trim() });
    authed(dirs, base, "POST", "/v1/account/email/verify", Some(body)).map(drop)
}

pub fn remove_email(dirs: &DataDirs, base: &str, password: &str) -> Result<()> {
    let body = json!({ "password": password });
    authed(dirs, base, "POST", "/v1/account/email/remove", Some(body)).map(drop)
}

/// Start two-step sign-in: the secret to type (or scan as `uri`) into an authenticator app.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
pub struct TotpSetup {
    pub secret: String,
    pub uri: String,
}

pub fn totp_setup(dirs: &DataDirs, base: &str) -> Result<TotpSetup> {
    serde_json::from_value(authed(dirs, base, "POST", "/v1/account/totp/setup", None)?)
        .map_err(|e| Error::Other(format!("unreadable answer: {e}")))
}

pub fn totp_enable(dirs: &DataDirs, base: &str, code: &str) -> Result<()> {
    let body = json!({ "code": code.trim() });
    authed(dirs, base, "POST", "/v1/account/totp/enable", Some(body)).map(drop)
}

pub fn totp_disable(dirs: &DataDirs, base: &str, password: &str, code: &str) -> Result<()> {
    let body = json!({ "password": password, "code": code.trim() });
    authed(dirs, base, "POST", "/v1/account/totp/disable", Some(body)).map(drop)
}

/// One look for every offline name in the account (`from`: the name whose look the others take).
pub fn set_shared_look(dirs: &DataDirs, base: &str, on: bool, from: Option<&str>) -> Result<()> {
    let body = json!({ "on": on, "from": from });
    authed(dirs, base, "POST", "/v1/account/shared-look", Some(body)).map(drop)
}

/// A new in-game name inside the account.
pub fn add_name(dirs: &DataDirs, base: &str, name: &str) -> Result<Identity> {
    let body = json!({ "name": name.trim() });
    serde_json::from_value(authed(
        dirs,
        base,
        "POST",
        "/v1/account/identities",
        Some(body),
    )?)
    .map_err(|e| Error::Other(format!("unreadable answer: {e}")))
}

/// Move an old offline name into the account (with its friends and look), or attach a Microsoft
/// account. `token` is that account's own cosmetics token: the proof that it is this player's.
pub fn adopt(dirs: &DataDirs, base: &str, token: &str) -> Result<Identity> {
    let body = json!({ "token": token });
    serde_json::from_value(authed(
        dirs,
        base,
        "POST",
        "/v1/account/identities/adopt",
        Some(body),
    )?)
    .map_err(|e| Error::Other(format!("unreadable answer: {e}")))
}

pub fn remove_identity(dirs: &DataDirs, base: &str, id: &str) -> Result<()> {
    let token = session(dirs, base)?;
    let url = format!("{base}/v1/account/identities/{}", hex_only(id));
    let mut resp = agent()
        .delete(&url)
        .header("Authorization", &format!("Bearer {token}"))
        .config()
        .http_status_as_error(false)
        .build()
        .call()?;
    let status = resp.status().as_u16();
    if (200..300).contains(&status) {
        Ok(())
    } else {
        Err(Error::Other(crate::cosmetics::server_error(
            &mut resp, status,
        )))
    }
}

fn hex_only(id: &str) -> String {
    id.chars().filter(char::is_ascii_hexdigit).collect()
}

/// The cosmetics token for one of the account's names: `(token, expires)`.
#[cfg(any(feature = "offline-accounts", test))]
pub(crate) fn identity_session(dirs: &DataDirs, base: &str, id: &str) -> Result<(String, u64)> {
    let path = format!("/v1/account/identities/{}/session", hex_only(id));
    let answer = authed(dirs, base, "POST", &path, None)?;
    match (answer["token"].as_str(), answer["expires"].as_u64()) {
        (Some(token), Some(expires)) => Ok((token.to_owned(), expires)),
        _ => Err(Error::Other("the server sent no session".into())),
    }
}

// ---- Sync ---------------------------------------------------------------

/// Settings that describe this PC (or this install), not the player: never synced.
const LOCAL_SETTINGS: &[&str] = &[
    "max_memory_mb",
    "min_memory_mb",
    "window_width",
    "window_height",
    "fullscreen",
    "game_maximized",
    "gentle_launch",
    "extra_jvm_args",
    "java_override",
    "last_version",
    "last_instance",
    "version_view",
    "update_channel",
    "check_updates_on_start",
    "auto_install_updates",
    "restart_hidden_for_updates",
    "quiet_updates_migrated",
    "launcher_version_seen",
    "bedrock_client",
    "start_maximized",
    "backdrop",
    "custom_backdrop",
    "onboarded",
    "tray",
    "tray_asked",
    "heard_asked",
    "interface_size",
    "high_performance_gpu",
    "crash_contact",
    "check_mods_for_malware",
];
/// The same, inside `voice`: audio devices are this PC's.
const LOCAL_VOICE: &[&str] = &["input", "output"];

/// The part of the settings that follows the player.
pub fn synced_settings(settings: &Settings) -> Value {
    let mut value = serde_json::to_value(settings).unwrap_or_default();
    if let Some(map) = value.as_object_mut() {
        for key in LOCAL_SETTINGS {
            map.remove(*key);
        }
        if let Some(voice) = map.get_mut("voice").and_then(Value::as_object_mut) {
            for key in LOCAL_VOICE {
                voice.remove(*key);
            }
        }
    }
    value
}

/// `local` with the synced part replaced by `remote` (another PC's [`synced_settings`]). Anything
/// this version doesn't know, or that doesn't fit, is left as it is here.
pub fn with_synced_settings(local: &Settings, remote: &Value) -> Settings {
    let mut value = serde_json::to_value(local).unwrap_or_default();
    let (Some(map), Some(remote)) = (value.as_object_mut(), remote.as_object()) else {
        return local.clone();
    };
    for (key, theirs) in remote {
        if LOCAL_SETTINGS.contains(&key.as_str()) || !map.contains_key(key) {
            continue;
        }
        if key == "voice" {
            if let (Some(mine), Some(theirs)) = (
                map.get_mut("voice").and_then(Value::as_object_mut),
                theirs.as_object(),
            ) {
                for (k, v) in theirs {
                    if !LOCAL_VOICE.contains(&k.as_str()) && mine.contains_key(k) {
                        mine.insert(k.clone(), v.clone());
                    }
                }
            }
            continue;
        }
        // One field at a time, so a value this version can't read spoils only itself.
        let before = map.insert(key.clone(), theirs.clone());
        if serde_json::from_value::<Settings>(Value::Object(map.clone())).is_err() {
            match before {
                Some(before) => map.insert(key.clone(), before),
                None => map.remove(key),
            };
        }
    }
    serde_json::from_value::<Settings>(value)
        .map(Settings::sanitized)
        .unwrap_or_else(|_| local.clone())
}

fn hash_of(value: &Value) -> String {
    hex::encode(Sha256::digest(value.to_string().as_bytes()))
}

/// A mod of a synced instance: enough to install the very same file again.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CloudMod {
    pub project_id: String,
    pub version_id: String,
    pub title: String,
    #[serde(default = "yes")]
    pub enabled: bool,
    #[serde(default)]
    pub dependency: bool,
}

fn yes() -> bool {
    true
}

/// An instance as the account remembers it. No paths, memory or Java choices: those are a PC's.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CloudInstance {
    pub id: String,
    pub name: String,
    pub loader: Loader,
    pub version: Option<String>,
    #[serde(default)]
    pub icon: InstanceIcon,
    #[serde(default = "yes")]
    pub arctic_mod: bool,
    #[serde(default = "yes")]
    pub performance: bool,
    #[serde(default)]
    pub shaders: bool,
    #[serde(default)]
    pub extras: Vec<String>,
    #[serde(default)]
    pub mods: Vec<CloudMod>,
}

/// This PC's own instances (not the built-in one) as the account would remember them.
///
/// The second list holds the ids of instances whose mods couldn't be read: they are left out of
/// the first (an empty mod list would wipe the account's) and must be kept as the account has them.
pub fn local_instances(dirs: &DataDirs) -> Result<(Vec<CloudInstance>, Vec<String>)> {
    let mut out = Vec::new();
    let mut unreadable = Vec::new();
    for instance in instances::list_custom(dirs)? {
        if instance.builtin || instance.version.is_none() {
            continue;
        }
        let mods_dir = instance.game_dir(dirs).join("mods");
        let index = crate::mods::index_path(&dirs.instance_dir(&instance.id));
        let files = match crate::mods::list(&mods_dir, &index) {
            Ok(files) => files,
            Err(e) => {
                log::warn!("sync: can't read the mods of {}: {e}", instance.id);
                unreadable.push(instance.id);
                continue;
            }
        };
        let mut mods: Vec<CloudMod> = files
            .into_iter()
            .filter_map(|file| {
                let tracked = file.tracked?;
                Some(CloudMod {
                    project_id: tracked.project_id,
                    version_id: tracked.version_id,
                    title: tracked.title,
                    enabled: file.enabled,
                    dependency: tracked.dependency,
                })
            })
            .collect();
        mods.sort_by(|a, b| a.project_id.cmp(&b.project_id));
        out.push(CloudInstance {
            id: instance.id,
            name: instance.name,
            loader: instance.loader,
            version: instance.version,
            icon: instance.icon,
            arctic_mod: instance.arctic_mod,
            performance: instance.performance,
            shaders: instance.shaders,
            extras: instance.extras,
            mods,
        });
    }
    out.sort_by(|a, b| a.id.cmp(&b.id));
    Ok((out, unreadable))
}

/// What the account should hold after this PC's say: this PC's instances as they are now, plus the
/// account's others, except those this PC had at the last sync and no longer has (removed here).
/// Also returns the account's instances that aren't on this PC. `unreadable` are instances here
/// that couldn't be read: the account's entry for them stays as it is.
pub fn merge_instances(
    remote: &[CloudInstance],
    local: &[CloudInstance],
    known: &[String],
    unreadable: &[String],
) -> (Vec<CloudInstance>, Vec<CloudInstance>) {
    let here = |id: &str| local.iter().any(|l| l.id == id) || unreadable.contains(&id.to_owned());
    let elsewhere: Vec<CloudInstance> = remote
        .iter()
        .filter(|r| !here(&r.id) && !known.contains(&r.id))
        .cloned()
        .collect();
    let mut merged: Vec<CloudInstance> = local.to_vec();
    merged.extend(
        remote
            .iter()
            .filter(|r| unreadable.contains(&r.id) && !local.iter().any(|l| l.id == r.id))
            .cloned(),
    );
    merged.extend(elsewhere.iter().cloned());
    merged.sort_by(|a, b| a.id.cmp(&b.id));
    (merged, elsewhere)
}

/// The account's instances that aren't on this PC (as of the last sync).
pub fn cloud_instances(dirs: &DataDirs) -> Vec<CloudInstance> {
    load(dirs).cloud_instances
}

/// What a sync did.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct Synced {
    /// Settings that came from another PC: the caller applies and saves them.
    pub settings: Option<Settings>,
    /// Instances in the account that aren't on this PC.
    pub elsewhere: Vec<CloudInstance>,
}

/// The server's answer when the active name isn't in an account: nothing to sync, not an error.
const ACCOUNT_REQUIRED: &str = "account_required";

fn sync_refused(r: Refusal) -> Error {
    if r.status == 403 && r.code == ACCOUNT_REQUIRED {
        Error::Other(ACCOUNT_REQUIRED.into())
    } else {
        refused(r)
    }
}

fn sync_get(base: &str, token: &str, kind: &str) -> Result<(i64, Value)> {
    match request("GET", &format!("{base}/v1/sync/{kind}"), Some(token), None)? {
        Ok(v) => Ok((v["version"].as_i64().unwrap_or(0), v["data"].clone())),
        Err(r) => Err(sync_refused(r)),
    }
}

/// Store `data` on top of `base_version`; `None` when another PC got there first.
fn sync_put(
    base: &str,
    token: &str,
    kind: &str,
    base_version: i64,
    data: &Value,
) -> Result<Option<i64>> {
    let body = json!({ "base": base_version, "data": data });
    match request(
        "PUT",
        &format!("{base}/v1/sync/{kind}"),
        Some(token),
        Some(body),
    )? {
        Ok(v) => Ok(Some(v["version"].as_i64().unwrap_or(base_version + 1))),
        Err(r) if r.code == "stale" => Ok(None),
        Err(r) => Err(sync_refused(r)),
    }
}

/// The token sync runs with: the Arctic account's session, or, with no account signed in, the
/// cosmetics token of the active Microsoft account (which then syncs on its own).
pub fn sync_token(
    dirs: &DataDirs,
    base: &str,
    active: Option<&crate::auth::Account>,
) -> Option<String> {
    if let Ok(token) = session(dirs, base) {
        return Some(token);
    }
    let account = active.filter(|a| a.is_microsoft())?;
    crate::cosmetics::token_for(dirs, base, account).ok()
}

/// Name of the copy of the synced local settings made before the first remote overwrite.
const SETTINGS_BACKUP: &str = "settings.pre-arctic-sync.json";

/// Write the synced part of `local` next to the settings file (only the first copy is kept: it holds the original local settings).
fn backup_local_settings(dirs: &DataDirs, local: &Settings) {
    let target = dirs.settings_file().with_file_name(SETTINGS_BACKUP);
    if target.exists() {
        return;
    }
    if let Err(e) = save_json(&target, &synced_settings(local)) {
        log::warn!("couldn't back up the local settings before syncing: {e}");
    }
}

/// Bring settings in line both ways. A change made on another PC since the last sync wins over an
/// unsynced local one (the newer account-wide state); otherwise local changes are uploaded.
pub fn sync_settings(
    dirs: &DataDirs,
    base: &str,
    token: &str,
    local: &Settings,
) -> Result<Option<Settings>> {
    let state = load(dirs).sync.get("settings").cloned().unwrap_or_default();
    let (version, remote) = sync_get(base, token, "settings")?;
    let mine = synced_settings(local);
    if version > state.version && remote.is_object() {
        let merged = with_synced_settings(local, &remote);
        // A fresh state (first sync after signing in) lets the account win: keep what was here.
        if state.version == 0 && merged != *local {
            backup_local_settings(dirs, local);
        }
        let hash = hash_of(&synced_settings(&merged));
        update(dirs, |s| {
            let st = s.sync.entry("settings".into()).or_default();
            st.version = version;
            st.hash = hash;
        })?;
        return Ok((merged != *local).then_some(merged));
    }
    let hash = hash_of(&mine);
    if version > 0 && hash == state.hash {
        return Ok(None);
    }
    match sync_put(base, token, "settings", version, &mine)? {
        Some(new) => update(dirs, |s| {
            let st = s.sync.entry("settings".into()).or_default();
            st.version = new;
            st.hash = hash;
        })?,
        // Another PC wrote in between: the next sync takes its version first.
        None => log::info!("settings sync: another device synced first"),
    }
    Ok(None)
}

/// Bring the account's instance list in line with this PC. Returns the instances that are in the
/// account but not here.
pub fn sync_instances(dirs: &DataDirs, base: &str, token: &str) -> Result<Vec<CloudInstance>> {
    let state = load(dirs)
        .sync
        .get("instances")
        .cloned()
        .unwrap_or_default();
    let (version, remote) = sync_get(base, token, "instances")?;
    let remote: Vec<CloudInstance> = match remote {
        Value::Array(items) => items
            .into_iter()
            .filter_map(|v| serde_json::from_value(v).ok())
            .collect(),
        _ => Vec::new(),
    };
    let (local, unreadable) = local_instances(dirs)?;
    let (merged, elsewhere) = merge_instances(&remote, &local, &state.known, &unreadable);
    let mut new_version = version;
    if merged != remote || version == 0 {
        let data = serde_json::to_value(&merged).unwrap_or_default();
        match sync_put(base, token, "instances", version, &data)? {
            Some(v) => new_version = v,
            None => {
                log::info!("instance sync: another device synced first");
                return Ok(load(dirs).cloud_instances);
            }
        }
    }
    let known: Vec<String> = local
        .iter()
        .map(|l| l.id.clone())
        .chain(unreadable.iter().cloned())
        .collect();
    update(dirs, |s| {
        let st = s.sync.entry("instances".into()).or_default();
        st.version = new_version;
        st.known = known;
        s.cloud_instances = elsewhere.clone();
    })?;
    Ok(elsewhere)
}

/// Settings and instances in one go.
pub fn sync_all(dirs: &DataDirs, base: &str, token: &str, local: &Settings) -> Result<Synced> {
    let run = || -> Result<Synced> {
        Ok(Synced {
            settings: sync_settings(dirs, base, token, local)?,
            elsewhere: sync_instances(dirs, base, token)?,
        })
    };
    match run() {
        // Not in an account (a Microsoft or guest name alone): silently nothing to do.
        Err(Error::Other(m)) if m == ACCOUNT_REQUIRED => Ok(Synced::default()),
        other => other,
    }
}

/// Make one of the account's instances on this PC: the instance itself, then its Modrinth mods,
/// exactly the versions it had. Returns it with the mods that couldn't be installed.
pub fn install_cloud_instance(
    dirs: &DataDirs,
    cloud: &CloudInstance,
    progress: crate::Progress,
) -> Result<(Instance, Vec<crate::mods::Skipped>)> {
    let version = cloud
        .version
        .as_deref()
        .ok_or_else(|| Error::Other("this instance has no Minecraft version".into()))?;
    let name = instances::free_name(dirs, &cloud.name)?;
    let mut instance = instances::create(dirs, &name, version, cloud.loader.clone())?;
    instance.icon = cloud.icon;
    instance.arctic_mod = cloud.arctic_mod;
    instance.performance = cloud.performance;
    instance.shaders = cloud.shaders;
    instance.extras = cloud.extras.clone();
    instance.normalize();
    instance.save(dirs)?;
    let mut skipped = Vec::new();
    if let (Some(loader), false) = (cloud.loader.kind(), cloud.mods.is_empty()) {
        let wanted: Vec<crate::mods::Wanted> = cloud
            .mods
            .iter()
            .map(|m| crate::mods::Wanted {
                project_id: m.project_id.clone(),
                version_id: m.version_id.clone(),
                title: m.title.clone(),
                enabled: m.enabled,
                dependency: m.dependency,
            })
            .collect();
        let report = crate::mods::install_exact(
            &wanted,
            version,
            loader,
            &instance.game_dir(dirs).join("mods"),
            &crate::mods::index_path(&dirs.instance_dir(&instance.id)),
            progress,
        )?;
        skipped = report.skipped;
    }
    // It is here now. If it got another folder id than it has in the account (the name was taken),
    // the account's entry counts as this PC's and goes at the next sync, replaced by the new one.
    update(dirs, |s| {
        s.cloud_instances.retain(|c| c.id != cloud.id);
        let st = s.sync.entry("instances".into()).or_default();
        for id in [&cloud.id, &instance.id] {
            if !st.known.contains(id) {
                st.known.push(id.clone());
            }
        }
    })?;
    Ok((instance, skipped))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cloud(id: &str) -> CloudInstance {
        CloudInstance {
            id: id.into(),
            name: id.into(),
            loader: Loader::Vanilla,
            version: Some("1.21.1".into()),
            icon: InstanceIcon::default(),
            arctic_mod: true,
            performance: true,
            shaders: false,
            extras: Vec::new(),
            mods: Vec::new(),
        }
    }

    #[test]
    fn an_unreadable_instance_keeps_the_accounts_entry() {
        let mut with_mods = cloud("a");
        with_mods.mods.push(CloudMod {
            project_id: "p".into(),
            version_id: "v".into(),
            title: "T".into(),
            enabled: true,
            dependency: false,
        });
        let remote = vec![with_mods.clone(), cloud("b")];
        let known = vec!["a".to_owned(), "b".to_owned()];
        let unreadable = vec!["a".to_owned()];
        // "a" is here but its mods can't be read; "b" is gone from here.
        let (merged, elsewhere) = merge_instances(&remote, &[], &known, &unreadable);
        assert_eq!(merged, vec![with_mods]);
        assert!(elsewhere.is_empty());
        // Not on the account yet: nothing is invented.
        let (merged, _) = merge_instances(&[], &[], &[], &unreadable);
        assert!(merged.is_empty());
    }

    #[test]
    fn crash_contact_and_malware_choice_are_not_synced() {
        let here = Settings {
            crash_contact: "me@example.com".into(),
            check_mods_for_malware: false,
            ..Default::default()
        };
        let synced = synced_settings(&here);
        assert!(synced.get("crash_contact").is_none());
        assert!(synced.get("check_mods_for_malware").is_none());
        let there = json!({"crash_contact": "x@y.z", "check_mods_for_malware": true});
        let merged = with_synced_settings(&here, &there);
        assert_eq!(merged.crash_contact, "me@example.com");
        assert!(!merged.check_mods_for_malware);
    }

    #[test]
    fn device_settings_stay_on_the_device() {
        let mut here = Settings {
            max_memory_mb: 8192,
            java_override: Some("C:/java/bin/javaw.exe".into()),
            ..Default::default()
        };
        here.voice.input = Some("My microphone".into());
        here.onboarded = true;
        let synced = synced_settings(&here);
        for key in [
            "max_memory_mb",
            "java_override",
            "onboarded",
            "window_width",
        ] {
            assert!(synced.get(key).is_none(), "{key} would leave this PC");
        }
        assert!(synced["voice"].get("input").is_none());
        assert!(synced.get("language").is_some());

        // Another PC's choices arrive; this PC's own stay.
        let mut there = Settings {
            language: "tr".into(),
            discord_presence: !here.discord_presence,
            ..Default::default()
        };
        there.voice.push_to_talk = !here.voice.push_to_talk;
        there.max_memory_mb = 2048;
        there.voice.input = Some("Their microphone".into());
        let merged = with_synced_settings(&here, &synced_settings(&there));
        assert_eq!(merged.language, "tr");
        assert_eq!(merged.discord_presence, there.discord_presence);
        assert_eq!(merged.voice.push_to_talk, there.voice.push_to_talk);
        assert_eq!(merged.max_memory_mb, 8192);
        assert_eq!(merged.java_override, here.java_override);
        assert_eq!(merged.voice.input.as_deref(), Some("My microphone"));
        assert!(merged.onboarded);
    }

    #[test]
    fn settings_from_another_version_spoil_nothing() {
        let here = Settings::default();
        let remote = json!({
            "language": "de",
            "theme": {"from": "the future"},
            "a_setting_this_version_never_heard_of": 5,
            "max_memory_mb": 1,
            "favorite_versions": ["1.8.9"],
        });
        let merged = with_synced_settings(&here, &remote);
        assert_eq!(merged.language, "de");
        assert_eq!(merged.theme, here.theme);
        assert_eq!(merged.max_memory_mb, here.max_memory_mb);
        assert_eq!(merged.favorite_versions, vec!["1.8.9".to_owned()]);
        assert_eq!(with_synced_settings(&here, &json!("nonsense")), here);
    }

    #[test]
    fn instances_merge_across_devices() {
        // First PC uploads two.
        let (merged, elsewhere) = merge_instances(&[], &[cloud("a"), cloud("b")], &[], &[]);
        assert_eq!(merged.len(), 2);
        assert!(elsewhere.is_empty());
        // A second PC with one of its own keeps the first PC's and learns about them.
        let (merged, elsewhere) = merge_instances(&merged, &[cloud("c")], &[], &[]);
        assert_eq!(
            merged.iter().map(|m| &*m.id).collect::<Vec<_>>(),
            ["a", "b", "c"]
        );
        assert_eq!(
            elsewhere.iter().map(|m| &*m.id).collect::<Vec<_>>(),
            ["a", "b"]
        );
        // The first PC removes "b": it had it at the last sync, so it goes from the account;
        // "c" (never here) stays.
        let known = ["a".to_owned(), "b".to_owned()];
        let (after, elsewhere) = merge_instances(&merged, &[cloud("a")], &known, &[]);
        assert_eq!(after.iter().map(|m| &*m.id).collect::<Vec<_>>(), ["a", "c"]);
        assert_eq!(elsewhere.iter().map(|m| &*m.id).collect::<Vec<_>>(), ["c"]);
        // A local change replaces the account's copy.
        let mut changed = cloud("a");
        changed.shaders = true;
        let (after, _) = merge_instances(&after, std::slice::from_ref(&changed), &known, &[]);
        assert!(after.iter().find(|m| m.id == "a").unwrap().shaders);
    }
}
