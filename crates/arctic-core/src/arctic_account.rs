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

use std::collections::{BTreeMap, BTreeSet};
use std::io::{self, Write};
use std::path::PathBuf;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, Instant};

use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use zeroize::Zeroizing;

use crate::error::IoContext;
use crate::instances::{self, Instance, InstanceIcon, Loader};
use crate::net::agent;
use crate::secret::Secret;
use crate::settings::Settings;
use crate::storage::{DataDirs, save_json, write_atomic};
use crate::{Error, Result};

const FILE: &str = "arctic-account.json";
const MAX_BYTES: u64 = 1024 * 1024;
const MAX_SYNC_BYTES: usize = 256 * 1024;
const CLOUD_ORIGIN: &str = "arctic-sync-owner.json";
const ACCOUNTS_UNAVAILABLE: &str = "Arctic accounts aren't available on this server yet.";
// Keep reading after the UI deadline so a late session can still be revoked.
const SESSION_REPLY_TIMEOUT: Duration = Duration::from_secs(45);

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
}

#[derive(Debug, Default, Serialize, Deserialize)]
#[serde(default)]
struct Stored {
    session: Option<Secret>,
    /// The server the session is for.
    server: String,
    info: Option<AccountInfo>,
    /// The old, unscoped sync fields are ignored when reading an older file.
    sync_accounts: BTreeMap<String, BTreeMap<String, OwnerSync>>,
    settings_owner: Option<SyncOwner>,
    /// Portable settings from before this profile was first used for cloud sync.
    settings_seed: Option<Value>,
    /// Old offline keys stay disabled after a legacy name moves into an account.
    moved_legacy_names: BTreeMap<String, BTreeSet<String>>,
}

#[derive(Debug, Default, Serialize, Deserialize)]
#[serde(default)]
struct OwnerSync {
    settings: SyncState,
    /// Old sync files only stored slugs, which cannot identify this PC's entries.
    instance_fingerprints: BTreeSet<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    instance_device: Option<uuid::Uuid>,
    cloud_instances: Vec<CloudInstance>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pending_settings: Option<SettingsUpload>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    earlier_settings_uploads: Vec<SettingsUpload>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pending_instances: Option<InstanceUpload>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    earlier_instance_uploads: Vec<InstanceUpload>,
}

/// A PUT can commit even when we time out waiting for its reply.
#[derive(Debug, Serialize, Deserialize)]
struct SettingsUpload {
    base: i64,
    hash: String,
    /// Settings still on screen when seeding an empty cloud after switching accounts.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    seed: Option<SeedUpload>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct SeedUpload {
    previous_owner: SyncOwner,
    local_before_seed: Value,
}

#[derive(Debug, Default, Serialize, Deserialize)]
struct InstanceUpload {
    base: i64,
    // Keep the payload hash and owned ids readable by previous launchers.
    #[serde(default)]
    hash: String,
    #[serde(default)]
    known: Vec<String>,
    // Older pending uploads only know the slugs. Leave their fingerprints empty.
    #[serde(default)]
    fingerprints: BTreeSet<String>,
}

impl OwnerSync {
    fn own_settings_upload(&self, version: i64, data: &Value) -> Option<&SettingsUpload> {
        let hash = hash_of(data);
        self.settings_uploads()
            .find(|put| version > put.base && put.hash == hash)
    }

    fn settings_uploads(&self) -> impl Iterator<Item = &SettingsUpload> {
        self.earlier_settings_uploads
            .iter()
            .chain(self.pending_settings.iter())
    }

    fn track_settings_upload(&mut self, upload: SettingsUpload) {
        if self
            .settings_uploads()
            .any(|put| put.base == upload.base && put.hash == upload.hash)
        {
            return;
        }
        let base = upload.base;
        self.earlier_settings_uploads.retain(|put| put.base == base);
        if let Some(previous) = self.pending_settings.replace(upload)
            && previous.base == base
        {
            self.earlier_settings_uploads.push(previous);
        }
    }

    fn clear_settings_uploads(&mut self) {
        self.pending_settings = None;
        self.earlier_settings_uploads.clear();
    }

    fn reconcile_instance_uploads(&mut self, version: i64) {
        self.earlier_instance_uploads
            .extend(self.pending_instances.take());
        self.earlier_instance_uploads.retain(|put| {
            if version <= put.base {
                return true;
            }
            // A later write from another PC can change the payload while still
            // carrying an instance from this upload that was since deleted here.
            self.instance_fingerprints
                .extend(put.fingerprints.iter().cloned());
            false
        });
        self.pending_instances = self.earlier_instance_uploads.pop();
    }

    fn track_instance_upload(&mut self, upload: InstanceUpload) {
        if self
            .pending_instances
            .iter()
            .chain(&self.earlier_instance_uploads)
            .any(|put| {
                put.base == upload.base
                    && put.hash == upload.hash
                    && put.fingerprints == upload.fingerprints
            })
        {
            return;
        }
        self.earlier_instance_uploads
            .extend(self.pending_instances.replace(upload));
    }
}

fn path(dirs: &DataDirs) -> PathBuf {
    dirs.profile_root().join(FILE)
}

enum SessionOverride {
    Temporary(Box<SignedIn>),
    Cleared {
        error: Option<String>,
        moved_legacy_names: BTreeMap<String, BTreeSet<String>>,
    },
}

/// Serializes storage changes and keeps sessions that couldn't be persisted.
static SESSION_LOCK: std::sync::Mutex<BTreeMap<PathBuf, SessionOverride>> =
    std::sync::Mutex::new(BTreeMap::new());

fn held() -> std::sync::MutexGuard<'static, BTreeMap<PathBuf, SessionOverride>> {
    SESSION_LOCK
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

/// A snapshot of the launcher's Arctic session generation. Profile switches and session transitions
/// advance it so jobs can reject stale results, including when switching away and back.
#[derive(Clone, Default)]
pub struct Generation {
    current: Arc<AtomicU64>,
    value: u64,
    deadline: Option<Instant>,
}

impl Generation {
    pub fn advance(&mut self) {
        let _held = held();
        self.value = self.current.fetch_add(1, Ordering::Relaxed) + 1;
    }

    pub fn is_current(&self) -> bool {
        self.value == self.current.load(Ordering::Relaxed)
    }

    pub fn revision(&self) -> u64 {
        self.value
    }

    /// Limit a job without changing the generation shared by other jobs.
    pub fn before(&self, deadline: Instant) -> Self {
        Self {
            deadline: Some(deadline),
            ..self.clone()
        }
    }

    fn remaining(&self) -> Result<Duration> {
        const TIMEOUT: Duration = Duration::from_secs(25);
        match self.deadline {
            Some(deadline) => deadline
                .checked_duration_since(Instant::now())
                .filter(|left| !left.is_zero())
                .map(|left| left.min(TIMEOUT))
                .ok_or(Error::ArcticRequestTimedOut),
            None => Ok(TIMEOUT),
        }
    }

    fn check(&self) -> Result<()> {
        if !self.is_current() {
            return Err(Error::Other("the active session changed".into()));
        }
        self.remaining().map(|_| ())
    }
}

fn load(dirs: &DataDirs) -> Stored {
    // Recovering an older copy could resurrect a session cleared by sign-out.
    std::fs::read(path(dirs))
        .ok()
        .and_then(|bytes| serde_json::from_slice(&bytes).ok())
        .unwrap_or_default()
}

fn write(dirs: &DataDirs, stored: &Stored) -> Result<()> {
    write_atomic(&path(dirs), &serde_json::to_vec_pretty(stored)?)
}

fn remove_session_backup(dirs: &DataDirs) -> Result<()> {
    let backup = dirs.profile_root().join(format!("{FILE}.bak"));
    match std::fs::remove_file(&backup) {
        Ok(()) => Ok(()),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(Error::io(backup, e)),
    }
}

fn read(dirs: &DataDirs, overrides: &BTreeMap<PathBuf, SessionOverride>) -> Stored {
    let mut stored = load(dirs);
    match overrides.get(&path(dirs)) {
        Some(SessionOverride::Temporary(signed_in)) => {
            stored.session = Some(signed_in.token.clone());
            stored.server = signed_in.base.clone();
            stored.info = Some(signed_in.info.clone());
        }
        Some(SessionOverride::Cleared {
            moved_legacy_names, ..
        }) => {
            stored.session = None;
            stored.info = None;
            stored.moved_legacy_names = moved_legacy_names.clone();
        }
        None => {}
    }
    stored
}

fn save(
    dirs: &DataDirs,
    mut stored: Stored,
    overrides: &BTreeMap<PathBuf, SessionOverride>,
) -> Result<()> {
    let file = path(dirs);
    if overrides.contains_key(&file) {
        stored.session = None;
    }
    write(dirs, &stored)
}

impl Stored {
    fn token(&self, base: &str) -> Option<Zeroizing<String>> {
        (self.server == base)
            .then(|| self.session.as_ref().map(Secret::reveal))
            .flatten()
            .filter(|t| !t.is_empty())
    }

    fn remember_moved_names(&mut self) {
        if let Some(info) = &self.info {
            let names = self
                .moved_legacy_names
                .entry(self.server.clone())
                .or_default();
            names.extend(
                info.identities
                    .iter()
                    .filter(|identity| identity.kind == "legacy")
                    .map(|identity| identity.id.clone()),
            );
        }
    }
}

/// The account signed in on this profile (as last seen), if any.
pub fn signed_in(dirs: &DataDirs, base: &str) -> Option<AccountInfo> {
    let stored = read(dirs, &held());
    stored.token(base)?;
    stored.info
}

#[cfg(test)]
fn session(dirs: &DataDirs, base: &str) -> Result<Zeroizing<String>> {
    read(dirs, &held())
        .token(base)
        .ok_or(Error::ArcticSignedOut)
}

/// Whether this profile's session was cleared during this run, with a local save error if any.
pub fn cleared_session(dirs: &DataDirs) -> Option<Result<()>> {
    match held().get(&path(dirs)) {
        Some(SessionOverride::Cleared { error, .. }) => Some(match error {
            Some(error) => Err(Error::Other(error.clone())),
            None => Ok(()),
        }),
        _ => None,
    }
}

fn clear_session(
    dirs: &DataDirs,
    overrides: &mut BTreeMap<PathBuf, SessionOverride>,
    mut stored: Stored,
) -> Result<()> {
    stored.remember_moved_names();
    stored.session = None;
    stored.info = None;
    let file = path(dirs);
    let saved = write(dirs, &stored);
    let saved = saved.and(remove_session_backup(dirs));
    overrides.insert(
        file,
        SessionOverride::Cleared {
            error: saved.as_ref().err().map(ToString::to_string),
            moved_legacy_names: stored.moved_legacy_names,
        },
    );
    saved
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

enum RequestTimeout {
    Standard(Duration),
    SessionReply,
}

fn request(
    method: &str,
    url: &str,
    token: Option<&str>,
    body: Option<Value>,
) -> Result<std::result::Result<(u16, Value), Refusal>> {
    request_with_timeout(
        method,
        url,
        token,
        body,
        RequestTimeout::Standard(Duration::from_secs(25)),
    )
}

fn request_with_timeout(
    method: &str,
    url: &str,
    token: Option<&str>,
    body: Option<Value>,
    timeout: RequestTimeout,
) -> Result<std::result::Result<(u16, Value), Refusal>> {
    let a = agent();
    let auth = token.map(|t| Zeroizing::new(format!("Bearer {t}")));
    macro_rules! with_auth {
        ($req:expr) => {{
            let req = $req;
            let req = if let Some(auth) = &auth {
                req.header("Authorization", auth.as_str())
            } else {
                req
            };
            let config = req.config().http_status_as_error(false);
            match timeout {
                RequestTimeout::Standard(timeout) => config.timeout_global(Some(timeout)),
                RequestTimeout::SessionReply => config
                    .timeout_global(Some(SESSION_REPLY_TIMEOUT))
                    .timeout_recv_response(None),
            }
            .build()
        }};
    }
    let mut resp = match (method, body) {
        ("GET", _) => with_auth!(a.get(url)).call(),
        ("DELETE", _) => with_auth!(a.delete(url)).call(),
        ("PUT", b) => with_auth!(a.put(url)).send_json(b.unwrap_or(Value::Null)),
        (_, Some(b)) => with_auth!(a.post(url)).send_json(b),
        (_, None) => with_auth!(a.post(url)).send_empty(),
    }
    .map_err(account_request_error)?;
    let status = resp.status().as_u16();
    account_response(
        status,
        resp.body_mut().with_config().limit(MAX_BYTES).read_json(),
    )
}

fn account_response(
    status: u16,
    body: std::result::Result<Value, ureq::Error>,
) -> Result<std::result::Result<(u16, Value), Refusal>> {
    let value = match body.map_err(account_request_error) {
        Ok(value) => value,
        Err(error @ (Error::ArcticRequestTimedOut | Error::Http(_)))
            if (200..300).contains(&status) =>
        {
            return Err(error);
        }
        Err(_) => Value::Null,
    };
    if (200..300).contains(&status) {
        return Ok(Ok((status, value)));
    }
    let text = |key: &str| value[key].as_str().map(str::to_owned);
    Ok(Err(Refusal {
        status,
        code: text("code").unwrap_or_default(),
        message: text("error").unwrap_or_else(|| match status {
            404 => ACCOUNTS_UNAVAILABLE.into(),
            _ => format!("The Arctic server returned {status}."),
        }),
        email: text("email"),
    }))
}

pub(crate) fn account_request_error(error: ureq::Error) -> Error {
    match error {
        ureq::Error::Timeout(_) => Error::ArcticRequestTimedOut,
        ureq::Error::Io(ref e) if e.kind() == std::io::ErrorKind::TimedOut => {
            Error::ArcticRequestTimedOut
        }
        ureq::Error::Json(ref e) if e.io_error_kind() == Some(std::io::ErrorKind::TimedOut) => {
            Error::ArcticRequestTimedOut
        }
        // Streaming JSON can wrap a failed body read in a serde error.
        ureq::Error::Json(ref e) if e.is_io() => error.into(),
        ureq::Error::Io(_) | ureq::Error::HostNotFound | ureq::Error::ConnectionFailed => {
            error.into()
        }
        ureq::Error::Json(e) => Error::Json(e),
        _ => Error::Other(error.to_string()),
    }
}

fn refused(r: Refusal) -> Error {
    match (r.status, r.code.as_str()) {
        (409, "owned") => Error::ArcticNameOwned,
        (409, "too_many") => Error::ArcticNameLimit,
        (408, _) => Error::ArcticRequestTimedOut,
        (429 | 500..=599, _) => Error::ArcticRequestTransient(r.message),
        (401, _) => Error::Auth(r.message),
        _ => Error::Other(r.message),
    }
}

/// An old reply can only clear the session whose bearer the server rejected.
fn bearer_response(
    dirs: &DataDirs,
    base: &str,
    token: &str,
    result: std::result::Result<(u16, Value), Refusal>,
) -> Result<std::result::Result<(u16, Value), Refusal>> {
    match result {
        Err(r) if r.status == 401 && r.code == "signed_out" => {
            invalidate(dirs, base, token);
            Err(Error::ArcticSignedOut)
        }
        other => Ok(other),
    }
}

fn invalidate(dirs: &DataDirs, base: &str, rejected: &str) {
    let mut overrides = held();
    let stored = read(dirs, &overrides);
    if stored.token(base).is_some_and(|t| t.as_str() == rejected)
        && let Err(e) = clear_session(dirs, &mut overrides, stored)
    {
        log::warn!("couldn't clear the saved Arctic session: {e}");
    }
}

/// Bind account work to the bearer that was active when the job started.
pub struct AccountSession<'a> {
    dirs: &'a DataDirs,
    base: &'a str,
    generation: &'a Generation,
    token: Zeroizing<String>,
}

pub fn account_session<'a>(
    dirs: &'a DataDirs,
    base: &'a str,
    generation: &'a Generation,
) -> Result<AccountSession<'a>> {
    let overrides = held();
    generation.check()?;
    let token = read(dirs, &overrides)
        .token(base)
        .ok_or(Error::ArcticSignedOut)?;
    Ok(AccountSession {
        dirs,
        base,
        generation,
        token,
    })
}

fn check_bearer(
    dirs: &DataDirs,
    base: &str,
    token: &str,
    overrides: &BTreeMap<PathBuf, SessionOverride>,
) -> Result<()> {
    if read(dirs, overrides)
        .token(base)
        .is_some_and(|active| active.as_str() == token)
    {
        Ok(())
    } else {
        Err(Error::ArcticSignedOut)
    }
}

impl AccountSession<'_> {
    fn request(&self, method: &str, path: &str, body: Option<Value>) -> Result<(u16, Value)> {
        let response = self.response(method, path, body)?;
        response.map_err(refused)
    }

    fn response(
        &self,
        method: &str,
        path: &str,
        body: Option<Value>,
    ) -> Result<std::result::Result<(u16, Value), Refusal>> {
        {
            let overrides = held();
            self.generation.check()?;
            check_bearer(self.dirs, self.base, &self.token, &overrides)?;
        }
        let result = request_with_timeout(
            method,
            &format!("{}{path}", self.base),
            Some(&self.token),
            body,
            RequestTimeout::Standard(self.generation.remaining()?),
        )?;
        bearer_response(self.dirs, self.base, &self.token, result)
    }

    fn json(&self, method: &str, path: &str, body: Option<Value>) -> Result<Value> {
        self.request(method, path, body).map(|(_, value)| value)
    }
}

fn device_name() -> String {
    std::env::var("COMPUTERNAME")
        .or_else(|_| std::env::var("HOSTNAME"))
        .unwrap_or_else(|_| "Arctic Launcher".into())
}

fn device_id(dirs: &DataDirs) -> io::Result<uuid::Uuid> {
    let path = dirs.root().join("arctic-device-id");
    let read = || {
        std::fs::read_to_string(&path)?
            .trim()
            .parse::<uuid::Uuid>()
            .ok()
            .filter(|id| id.get_version() == Some(uuid::Version::Random))
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "invalid Arctic device ID"))
    };
    match read() {
        Err(e) if e.kind() == io::ErrorKind::NotFound => {}
        result => return result,
    }
    std::fs::create_dir_all(dirs.root())?;
    let id = uuid::Uuid::new_v4();
    let mut file = tempfile::NamedTempFile::new_in(dirs.root())?;
    writeln!(file, "{id}")?;
    file.as_file().sync_all()?;
    match file.persist_noclobber(&path) {
        Ok(_) => Ok(id),
        // Another launcher process may have initialized the file first.
        Err(e) if e.error.kind() == io::ErrorKind::AlreadyExists => read(),
        Err(e) => Err(e.error),
    }
}

fn session_request(
    dirs: &DataDirs,
    base: &str,
    endpoint: &str,
    mut body: Value,
) -> Result<std::result::Result<(u16, Value), Refusal>> {
    body["device"] = json!(device_name());
    // The server accepts requests from launchers with an unwritable data directory too.
    if let Ok(id) = device_id(dirs) {
        body["device_id"] = json!(id);
    }
    request_with_timeout(
        "POST",
        &format!("{base}/v1/account/{endpoint}"),
        None,
        Some(body),
        RequestTimeout::SessionReply,
    )
}

/// A successful sign-in waiting for the caller to accept it on the current profile.
#[derive(Clone, PartialEq)]
pub struct SignedIn {
    token: Secret,
    base: String,
    pub info: AccountInfo,
}

impl SignedIn {
    fn from_reply(base: &str, answer: Value) -> Result<Self> {
        let token = answer["session"]
            .as_str()
            .filter(|token| !token.is_empty())
            .ok_or_else(|| Error::Other("the server sent no session".into()))?;
        let info = account_info(answer["account"].clone())?;
        Ok(Self {
            token: Secret::new(token),
            base: base.to_owned(),
            info,
        })
    }

    /// Revoke a reply the launcher discarded, without changing the local session.
    pub fn revoke(self) {
        let token = self.token.reveal();
        let _ = request(
            "POST",
            &format!("{}/v1/account/logout", self.base),
            Some(&token),
            None,
        );
    }

    /// Save this session. Returns false if the token is usable only for this run.
    pub fn remember(&self, dirs: &DataDirs) -> Result<bool> {
        let mut overrides = held();
        let file = path(dirs);
        let mut stored = read(dirs, &overrides);
        stored.remember_moved_names();
        let remember = !self.token.unsaveable();
        stored.session = remember.then(|| self.token.clone());
        stored.server = self.base.clone();
        stored.info = Some(self.info.clone());
        let saved = write(dirs, &stored);
        if remember {
            saved?;
            overrides.remove(&file);
        } else {
            // An old session must not come back on restart when the replacement is temporary.
            if load(dirs).token(&self.base).is_some() {
                saved?;
            }
            overrides.insert(file, SessionOverride::Temporary(Box::new(self.clone())));
        }
        Ok(remember)
    }
}

fn registration_body(
    login: &str,
    password: &str,
    email: Option<&str>,
    owner_code: Option<&str>,
) -> Value {
    let mut body = json!({
        "login": login.trim(),
        "password": password,
        "email": email.map(str::trim).filter(|e| !e.is_empty()),
    });
    if let Some(code) = owner_code.map(str::trim).filter(|code| !code.is_empty()) {
        body["owner_code"] = json!(code);
    }
    body
}

fn account_info(value: Value) -> Result<AccountInfo> {
    serde_json::from_value::<AccountInfo>(value)
        .ok()
        .filter(|info| !info.id.is_empty() && !info.login.is_empty())
        .ok_or_else(|| Error::Other("the server sent unreadable Arctic account information".into()))
}

pub fn register(
    dirs: &DataDirs,
    base: &str,
    login: &str,
    password: &str,
    email: Option<&str>,
    owner_code: Option<&str>,
) -> Result<SignedIn> {
    match session_request(
        dirs,
        base,
        "register",
        registration_body(login, password, email, owner_code),
    )? {
        Ok((_, answer)) => SignedIn::from_reply(base, answer),
        Err(r) => Err(refused(r)),
    }
}

/// How a sign-in attempt ended.
#[derive(Clone, PartialEq)]
pub enum SignIn {
    Done(Box<SignedIn>),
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
    });
    match session_request(dirs, base, "login", body)? {
        Ok((_, answer)) => SignedIn::from_reply(base, answer)
            .map(Box::new)
            .map(SignIn::Done),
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
) -> Result<SignedIn> {
    let body = json!({
        "login": login.trim(),
        "code": code.trim(),
        "password": password,
    });
    match session_request(dirs, base, "reset/finish", body)? {
        Ok((_, answer)) => SignedIn::from_reply(base, answer),
        Err(r) => Err(Error::Other(r.message)),
    }
}

/// The account as the server has it now (also refreshes what is kept on this PC).
pub fn refresh(dirs: &DataDirs, base: &str, generation: &Generation) -> Result<AccountInfo> {
    let session = account_session(dirs, base, generation)?;
    let info = account_info(session.json("GET", "/v1/account", None)?)?;
    update_info(dirs, base, &session.token, generation, |cached| {
        *cached = info.clone()
    })?;
    Ok(info)
}

fn update_info(
    dirs: &DataDirs,
    base: &str,
    token: &str,
    generation: &Generation,
    change: impl FnOnce(&mut AccountInfo),
) -> Result<()> {
    let mut overrides = held();
    generation.check()?;
    let mut stored = read(dirs, &overrides);
    if stored.token(base).is_none_or(|t| t.as_str() != token) {
        return Err(Error::Auth("the Arctic session changed".into()));
    }
    if let Some(info) = &mut stored.info {
        change(info);
        if let Some(SessionOverride::Temporary(signed_in)) = overrides.get_mut(&path(dirs)) {
            signed_in.info = info.clone();
        }
    }
    save(dirs, stored, &overrides)
}

/// The remote half of sign-out. Local sign-out happens before this can go to the network.
pub struct Logout {
    base: String,
    token: Option<Zeroizing<String>>,
    identities: Vec<String>,
}

pub fn begin_sign_out(dirs: &DataDirs, base: &str) -> (Logout, Result<()>) {
    let mut overrides = held();
    let stored = read(dirs, &overrides);
    let logout = Logout {
        base: base.to_owned(),
        token: stored.token(base),
        identities: stored
            .info
            .iter()
            .flat_map(|i| &i.identities)
            .filter(|identity| identity.kind != "microsoft")
            .map(|identity| identity.id.clone())
            .collect(),
    };
    (logout, clear_session(dirs, &mut overrides, stored))
}

impl Logout {
    pub fn revoke(self, dirs: &DataDirs) -> Result<()> {
        crate::cosmetics::forget_arctic_tokens(dirs, &self.base, &self.identities);
        let Some(token) = self.token else {
            return Ok(());
        };
        match request(
            "POST",
            &format!("{}/v1/account/logout", self.base),
            Some(&token),
            None,
        )? {
            Ok((204, _)) => {}
            Err(r) if r.status == 401 && r.code == "signed_out" => return Ok(()),
            Ok((status, _)) => {
                return Err(Error::Other(format!(
                    "The Arctic server returned {status}."
                )));
            }
            Err(r) => return Err(refused(r)),
        }
        // Some server versions acknowledge logout even when the session store failed.
        match request(
            "GET",
            &format!("{}/v1/account", self.base),
            Some(&token),
            None,
        )? {
            Err(r) if r.status == 401 && r.code == "signed_out" => Ok(()),
            Err(r) => Err(refused(r)),
            Ok(_) => Err(Error::Other("the server session is still active".into())),
        }
    }
}

/// Start two-step sign-in: the secret to type (or scan as `uri`) into an authenticator app.
#[derive(Clone, PartialEq, Eq, Deserialize)]
pub struct TotpSetup {
    pub secret: String,
    pub uri: String,
}

impl AccountSession<'_> {
    pub fn sign_out_others(&self) -> Result<()> {
        self.request("POST", "/v1/account/logout-others", None)
            .map(drop)
    }

    pub fn change_password(&self, old: &str, new: &str) -> Result<()> {
        let body = json!({ "old": old, "new": new });
        self.request("POST", "/v1/account/password", Some(body))
            .map(drop)
    }

    /// Set the recovery address and request a code to confirm it.
    pub fn set_email(&self, email: &str, password: &str) -> Result<()> {
        let body = json!({ "email": email.trim(), "password": password });
        self.request("POST", "/v1/account/email", Some(body))
            .map(drop)
    }

    pub fn verify_email(&self, code: &str) -> Result<()> {
        let body = json!({ "code": code.trim() });
        self.request("POST", "/v1/account/email/verify", Some(body))
            .map(drop)
    }

    /// Request a fresh code for the pending recovery address. Older servers return false.
    pub fn resend_email(&self) -> Result<bool> {
        match self.response("POST", "/v1/account/email/resend", Some(json!({})))? {
            Ok(_) => Ok(true),
            Err(r) if r.status == 404 && r.message == ACCOUNTS_UNAVAILABLE => Ok(false),
            Err(r) => Err(refused(r)),
        }
    }

    pub fn remove_email(&self, password: &str) -> Result<()> {
        let body = json!({ "password": password });
        self.request("POST", "/v1/account/email/remove", Some(body))
            .map(drop)
    }

    pub fn totp_setup(&self) -> Result<TotpSetup> {
        serde_json::from_value(self.json("POST", "/v1/account/totp/setup", None)?)
            .map_err(|_| Error::Other("the server sent an unreadable authenticator setup".into()))
    }

    pub fn totp_enable(&self, code: &str) -> Result<()> {
        let body = json!({ "code": code.trim() });
        self.request("POST", "/v1/account/totp/enable", Some(body))
            .map(drop)
    }

    pub fn totp_disable(&self, password: &str, code: &str) -> Result<()> {
        let body = json!({ "password": password, "code": code.trim() });
        self.request("POST", "/v1/account/totp/disable", Some(body))
            .map(drop)
    }

    /// One look for every offline name in the account (`from`: the name whose look the others take).
    pub fn set_shared_look(&self, on: bool, from: Option<&str>) -> Result<()> {
        let body = json!({ "on": on, "from": from });
        self.request("POST", "/v1/account/shared-look", Some(body))
            .map(drop)
    }

    /// Create a new, account-scoped identity. Its display name can exist in other accounts.
    pub fn add_name(&self, name: &str) -> Result<Identity> {
        let reply = self.json(
            "POST",
            "/v1/account/identities",
            Some(json!({ "name": name.trim() })),
        )?;
        let identity = decode_identity(reply)?;
        identity_id(&identity.id)?;
        if identity.kind != "name" {
            return Err(Error::Other(
                "the server returned a different Arctic identity".into(),
            ));
        }
        self.remember_identity(&identity);
        Ok(identity)
    }

    /// Move a local offline identity using its player proof. The server checks its current owner.
    #[cfg(feature = "offline-accounts")]
    pub fn claim_offline_name(&self, account: &crate::auth::Account) -> Result<Identity> {
        let token = Zeroizing::new(crate::cosmetics::offline_claim_proof(
            self.dirs, self.base, account,
        )?);
        let reply = self.json(
            "POST",
            "/v1/account/identities/adopt",
            Some(json!({ "token": token.as_str() })),
        )?;
        let identity = decode_identity(reply)
            .map_err(|error| Error::ArcticRequestTransient(error.to_string()))?;
        if identity.kind != "legacy" || identity.id != account.uuid {
            return Err(Error::ArcticRequestTransient(
                "the server returned a different Arctic identity".into(),
            ));
        }
        self.remember_identity(&identity);
        Ok(identity)
    }

    fn remember_identity(&self, identity: &Identity) {
        self.update_identities(|identities| {
            identities.retain(|known| known.id != identity.id);
            identities.push(identity.clone());
        });
    }

    pub fn remove_identity(&self, id: &str) -> Result<()> {
        let id = identity_id(id)?;
        let (status, _) = self
            .response("DELETE", &format!("/v1/account/identities/{id}"), None)?
            .map_err(|r| match r.status {
                400 => Error::ArcticRemovalRefused,
                _ => refused(r),
            })?;
        if status != 204 {
            return Err(Error::Other(format!(
                "The Arctic server returned {status}."
            )));
        }
        self.update_identities(|identities| identities.retain(|identity| identity.id != id));
        crate::cosmetics::forget_arctic_tokens(self.dirs, self.base, &[id.to_owned()]);
        Ok(())
    }

    fn update_identities(&self, change: impl FnOnce(&mut Vec<Identity>)) {
        if let Err(e) = update_info(self.dirs, self.base, &self.token, self.generation, |info| {
            change(&mut info.identities);
        }) {
            log::warn!("couldn't update the saved list of Arctic identities: {e}");
        }
    }
}

fn decode_identity(reply: Value) -> Result<Identity> {
    serde_json::from_value(reply)
        .map_err(|_| Error::Other("the server sent an unreadable Arctic identity".into()))
}

fn identity_id(id: &str) -> Result<&str> {
    if id.len() == 32 && id.bytes().all(|b| b.is_ascii_hexdigit()) {
        Ok(id)
    } else {
        Err(Error::Other("invalid Arctic identity id".into()))
    }
}

#[cfg(any(feature = "offline-accounts", test))]
pub(crate) fn legacy_name_moved(dirs: &DataDirs, base: &str, id: &str) -> bool {
    let mut stored = read(dirs, &held());
    stored.remember_moved_names();
    stored
        .moved_legacy_names
        .get(base)
        .is_some_and(|ids| ids.contains(id))
}

#[cfg(any(feature = "offline-accounts", test))]
pub(crate) fn identity_bearer(dirs: &DataDirs, base: &str, id: &str) -> Result<Zeroizing<String>> {
    let stored = read(dirs, &held());
    let token = stored.token(base).ok_or(Error::ArcticSignedOut)?;
    if stored
        .info
        .is_some_and(|info| info.identities.iter().any(|identity| identity.id == id))
    {
        Ok(token)
    } else {
        Err(Error::Auth(
            "this name is not in the signed-in Arctic account".into(),
        ))
    }
}

/// The cosmetics token for one of the account's names: `(token, expires)`.
#[cfg(any(feature = "offline-accounts", test))]
pub(crate) fn identity_session(
    dirs: &DataDirs,
    base: &str,
    id: &str,
    bearer: &str,
) -> Result<(String, u64)> {
    let id = identity_id(id)?;
    let url = format!("{base}/v1/account/identities/{id}/session");
    let (_, answer) = bearer_response(
        dirs,
        base,
        bearer,
        request("POST", &url, Some(bearer), None)?,
    )?
    .map_err(refused)?;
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
    "class_cache",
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
    "panorama_backdrop_migrated",
    "default_panorama_migrated",
    "panorama_backdrop",
    "panorama_backdrop_on",
    "title_panorama",
    "title_panorama_set",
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
    #[serde(default, skip_serializing_if = "Option::is_none")]
    sync_device: Option<uuid::Uuid>,
}

impl CloudInstance {
    fn fingerprint(&self) -> String {
        hash_of(&serde_json::to_value(self).expect("a cloud instance is serializable as JSON"))
    }
}

/// This PC's own instances (not the built-in one) as the account would remember them.
///
/// The second list holds the ids of instances whose mods couldn't be read: they are left out of
/// the first (an empty mod list would wipe the account's) and must be kept as the account has them.
fn local_instances(
    dirs: &DataDirs,
    owner: &SyncOwner,
) -> Result<(Vec<CloudInstance>, Vec<String>)> {
    let mut out = Vec::new();
    let mut unreadable = Vec::new();
    for instance in instances::list_custom(dirs)? {
        if instance.builtin || instance.version.is_none() {
            continue;
        }
        let folder = dirs.instance_dir(&instance.id);
        if crate::storage::load_json::<SyncOwner>(&folder.join(CLOUD_ORIGIN))?
            .is_some_and(|origin| origin != *owner)
        {
            continue;
        }
        let mods_dir = instance.game_dir(dirs).join("mods");
        let index = crate::mods::index_path(&folder);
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
            sync_device: None,
        });
    }
    out.sort_by(|a, b| a.id.cmp(&b.id));
    Ok((out, unreadable))
}

/// What the account should hold after this PC's say: this PC's instances as they are now, plus the
/// account's others, except for exact entries removed on this PC.
/// Also returns the account's instances that aren't on this PC. `unreadable` are instances here
/// that couldn't be read: the account's entry for them stays as it is.
fn merge_instances(
    remote: &[CloudInstance],
    local: &[CloudInstance],
    known: &BTreeSet<String>,
    unreadable: &[String],
) -> (Vec<CloudInstance>, Vec<CloudInstance>) {
    let here = |id: &str| local.iter().any(|l| l.id == id) || unreadable.contains(&id.to_owned());
    let elsewhere: Vec<CloudInstance> = remote
        .iter()
        .filter(|r| !here(&r.id) && !known.contains(&r.fingerprint()))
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

/// Server and cloud owner, independent of the bearer or the active in-game name.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct SyncOwner {
    base: String,
    id: String,
}

impl SyncOwner {
    fn arctic(base: &str, id: &str) -> Self {
        Self {
            base: base.to_owned(),
            id: format!("arctic:{id}"),
        }
    }

    fn microsoft(base: &str, account: &crate::auth::Account) -> Self {
        Self {
            base: base.to_owned(),
            id: format!("microsoft:{}", account.uuid),
        }
    }

    fn take(&self, stored: &mut Stored) -> OwnerSync {
        stored
            .sync_accounts
            .get_mut(&self.base)
            .and_then(|owners| owners.remove(&self.id))
            .unwrap_or_default()
    }

    fn load(&self, dirs: &DataDirs) -> OwnerSync {
        let _held = held();
        self.take(&mut load(dirs))
    }

    fn entry<'a>(&self, stored: &'a mut Stored) -> &'a mut OwnerSync {
        stored
            .sync_accounts
            .entry(self.base.clone())
            .or_default()
            .entry(self.id.clone())
            .or_default()
    }

    fn check_account(&self, stored: &Stored) -> Result<()> {
        if let Some(id) = self.id.strip_prefix("arctic:")
            && (stored.info.as_ref().is_none_or(|info| info.id != id)
                || stored.token(&self.base).is_none())
        {
            return Err(Error::ArcticSignedOut);
        }
        Ok(())
    }

    fn mark_settings(
        &self,
        dirs: &DataDirs,
        generation: &Generation,
        version: i64,
        hash: String,
        original: &Value,
    ) -> Result<()> {
        let overrides = held();
        generation.check()?;
        let mut stored = read(dirs, &overrides);
        self.check_account(&stored)?;
        self.record_settings(&mut stored, version, hash, original);
        generation.check()?;
        save(dirs, stored, &overrides)
    }

    fn record_settings(&self, stored: &mut Stored, version: i64, hash: String, original: &Value) {
        if stored.settings_owner.is_none() {
            stored.settings_seed = Some(original.clone());
        }
        let owner = self.entry(stored);
        owner.settings.version = version;
        owner.settings.hash = hash;
        owner.clear_settings_uploads();
        stored.settings_owner = Some(self.clone());
    }

    fn update_sync(
        &self,
        dirs: &DataDirs,
        generation: &Generation,
        change: impl FnOnce(&mut OwnerSync),
    ) -> Result<()> {
        let overrides = held();
        generation.check()?;
        let mut stored = read(dirs, &overrides);
        self.check_account(&stored)?;
        change(self.entry(&mut stored));
        generation.check()?;
        save(dirs, stored, &overrides)
    }

    /// The owner's instances that aren't on this PC (as of the last sync).
    pub fn cloud_instances(&self, dirs: &DataDirs) -> Vec<CloudInstance> {
        self.load(dirs).cloud_instances
    }
}

pub fn sync_owner(
    base: &str,
    info: Option<&AccountInfo>,
    active: Option<&crate::auth::Account>,
) -> Option<SyncOwner> {
    if let Some(info) = info {
        Some(SyncOwner::arctic(base, &info.id))
    } else {
        active
            .filter(|account| account.is_microsoft())
            .map(|account| SyncOwner::microsoft(base, account))
    }
}

pub struct SyncSession {
    pub owner: SyncOwner,
    token: Zeroizing<String>,
    arctic: bool,
}

/// Prefer the Arctic session before looking up or refreshing a Microsoft bearer.
pub fn arctic_sync_session(dirs: &DataDirs, base: &str) -> Option<SyncSession> {
    let stored = read(dirs, &held());
    Some(SyncSession {
        token: stored.token(base)?,
        owner: SyncOwner::arctic(base, &stored.info?.id),
        arctic: true,
    })
}

pub fn microsoft_sync_session(
    dirs: &DataDirs,
    base: &str,
    account: &crate::auth::Account,
) -> Result<SyncSession> {
    Ok(SyncSession {
        token: Zeroizing::new(crate::cosmetics::token_for(dirs, base, account)?),
        owner: SyncOwner::microsoft(base, account),
        arctic: false,
    })
}

/// The server's answer when the active name isn't in an account: nothing to sync.
const ACCOUNT_REQUIRED: &str = "account_required";

fn sync_refused(r: Refusal) -> Error {
    if r.status == 403 && r.code == ACCOUNT_REQUIRED {
        Error::Other(ACCOUNT_REQUIRED.into())
    } else {
        refused(r)
    }
}

impl SyncSession {
    fn check(&self, dirs: &DataDirs, generation: &Generation) -> Result<()> {
        let overrides = held();
        generation.check()?;
        if self.arctic {
            check_bearer(dirs, &self.owner.base, &self.token, &overrides)?;
        }
        Ok(())
    }

    fn request(
        &self,
        dirs: &DataDirs,
        generation: &Generation,
        method: &str,
        kind: &str,
        body: Option<Value>,
    ) -> Result<std::result::Result<(u16, Value), Refusal>> {
        self.check(dirs, generation)?;
        let base = &self.owner.base;
        let result = request_with_timeout(
            method,
            &format!("{base}/v1/sync/{kind}"),
            Some(&self.token),
            body,
            RequestTimeout::Standard(generation.remaining()?),
        );
        generation.check()?;
        bearer_response(dirs, base, &self.token, result?)
    }

    fn get(&self, dirs: &DataDirs, generation: &Generation, kind: &str) -> Result<(i64, Value)> {
        let (_, v) = self
            .request(dirs, generation, "GET", kind, None)?
            .map_err(sync_refused)?;
        match (v["version"].as_i64(), v.get("data")) {
            (Some(0), Some(Value::Null)) => Ok((0, Value::Null)),
            (Some(version), Some(data)) if version > 0 => Ok((version, data.clone())),
            _ => Err(invalid_sync_reply()),
        }
    }

    /// Store `data` on top of `base_version`; `None` when another PC got there first.
    fn put(
        &self,
        dirs: &DataDirs,
        generation: &Generation,
        kind: &str,
        base_version: i64,
        data: &Value,
    ) -> Result<Option<i64>> {
        if serde_json::to_vec(data)?.len() > MAX_SYNC_BYTES {
            return Err(Error::Other("too much to sync".into()));
        }
        let body = json!({ "base": base_version, "data": data });
        match self.request(dirs, generation, "PUT", kind, Some(body))? {
            Ok((_, v)) => v["version"]
                .as_i64()
                .filter(|&version| version > base_version)
                .map(Some)
                .ok_or_else(invalid_sync_reply),
            Err(r) if r.code == "stale" => Ok(None),
            Err(r) => Err(sync_refused(r)),
        }
    }
}

fn invalid_sync_reply() -> Error {
    Error::Other("the server sent an unreadable sync reply".into())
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

pub struct SettingsDownload {
    owner: SyncOwner,
    remote: Value,
    version: i64,
    first_sync: bool,
    local_before_seed: Option<Value>,
}

impl SettingsDownload {
    pub fn applies_seed(&self) -> bool {
        self.local_before_seed.is_some()
    }

    /// Apply and save the download before recording the cloud version. If recording fails, the
    /// settings are already safe on disk and the next sync can try again.
    pub fn apply(
        self,
        dirs: &DataDirs,
        generation: &Generation,
        local: &mut Settings,
    ) -> Result<()> {
        let overrides = held();
        generation.check()?;
        let mut stored = read(dirs, &overrides);
        self.owner.check_account(&stored)?;
        let downloaded = with_synced_settings(local, &self.remote);
        let mut portable = synced_settings(&downloaded);
        let hash = hash_of(&portable);
        let original = synced_settings(local);
        let merged = if let Some(before) = &self.local_before_seed {
            preserve_local_setting_edits(&mut portable, before, &original);
            with_synced_settings(local, &portable)
        } else {
            downloaded
        };
        generation.check()?;
        if self.first_sync && merged != *local {
            backup_local_settings(dirs, local);
        }
        generation.check()?;
        merged.save(dirs)?;
        self.owner
            .record_settings(&mut stored, self.version, hash, &original);
        *local = merged;
        save(dirs, stored, &overrides)
    }
}

/// Keep only edits made since the seed was sent, leaving the previous account's other values behind.
fn preserve_local_setting_edits(target: &mut Value, before: &Value, current: &Value) {
    if before == current {
        return;
    }
    if let (Value::Object(target), Value::Object(before), Value::Object(current)) =
        (&mut *target, before, current)
    {
        for key in before.keys().filter(|key| !current.contains_key(*key)) {
            target.remove(key);
        }
        for (key, value) in current {
            match (before.get(key), target.get_mut(key)) {
                (Some(previous), Some(target)) => {
                    preserve_local_setting_edits(target, previous, value)
                }
                (previous, _) if previous != Some(value) => {
                    target.insert(key.clone(), value.clone());
                }
                _ => {}
            }
        }
    } else {
        *target = current.clone();
    }
}

/// A change made on another PC since the last sync wins over an unsynced local one. The caller
/// commits a download only after accepting the result for its current session.
fn sync_settings(
    dirs: &DataDirs,
    session: &SyncSession,
    generation: &Generation,
    local: &Settings,
) -> Result<Option<SettingsDownload>> {
    reconcile_settings(
        dirs,
        session,
        generation,
        local,
        || session.get(dirs, generation, "settings"),
        |version, data| session.put(dirs, generation, "settings", version, data),
    )
}

fn reconcile_settings(
    dirs: &DataDirs,
    session: &SyncSession,
    generation: &Generation,
    local: &Settings,
    mut get: impl FnMut() -> Result<(i64, Value)>,
    mut put: impl FnMut(i64, &Value) -> Result<Option<i64>>,
) -> Result<Option<SettingsDownload>> {
    // A timed-out PUT can commit between our GET and PUT. Read the winner and
    // compare it with the unresolved uploads before treating it as a remote edit.
    for _ in 0..2 {
        match sync_settings_version(dirs, session, generation, local, get()?, &mut put)? {
            SettingsSync::Done(download) => return Ok(download),
            SettingsSync::Stale => {}
        }
    }
    log::info!("settings sync: the cloud version changed during both attempts");
    Ok(None)
}

enum SettingsSync {
    Done(Option<SettingsDownload>),
    Stale,
}

fn sync_settings_version(
    dirs: &DataDirs,
    session: &SyncSession,
    generation: &Generation,
    local: &Settings,
    (version, remote): (i64, Value),
    put: impl FnOnce(i64, &Value) -> Result<Option<i64>>,
) -> Result<SettingsSync> {
    let (mut owner, previous_owner, seed) = {
        let _held = held();
        let mut stored = load(dirs);
        (
            session.owner.take(&mut stored),
            stored.settings_owner,
            stored.settings_seed,
        )
    };
    if version > 0 && !remote.is_object() {
        return Err(invalid_sync_reply());
    }
    let same_owner = previous_owner.as_ref() == Some(&session.owner);
    let first_sync = owner.settings.version == 0;
    let download = |remote, version, local_before_seed| SettingsDownload {
        owner: session.owner.clone(),
        remote,
        version,
        first_sync,
        local_before_seed,
    };
    let recovered_upload =
        owner
            .own_settings_upload(version, &remote)
            .filter(|upload| match &upload.seed {
                Some(seed) => previous_owner.as_ref() == Some(&seed.previous_owner),
                None => same_owner || previous_owner.is_none(),
            });
    if let Some(upload) = recovered_upload {
        if let Some(seed) = &upload.seed {
            return Ok(SettingsSync::Done(Some(download(
                remote,
                version,
                Some(seed.local_before_seed.clone()),
            ))));
        }
        // Record this acknowledgement before trying another PUT. The next PUT may
        // also lose its reply, or fail before the server sees it.
        let hash = upload.hash.clone();
        session.check(dirs, generation)?;
        session
            .owner
            .mark_settings(dirs, generation, version, hash.clone(), &remote)?;
        owner.settings.hash = hash;
        owner.clear_settings_uploads();
    } else if version > 0 && (version != owner.settings.version || !same_owner) {
        return Ok(SettingsSync::Done(Some(download(remote, version, None))));
    }
    let seed_upload =
        previous_owner
            .filter(|_| version == 0 && !same_owner)
            .map(|previous_owner| SeedUpload {
                previous_owner,
                local_before_seed: synced_settings(local),
            });
    let mine = if seed_upload.is_some() {
        seed.or_else(|| {
            crate::storage::load_json(&dirs.settings_file().with_file_name(SETTINGS_BACKUP))
                .ok()
                .flatten()
        })
        .filter(Value::is_object)
        .unwrap_or_else(|| synced_settings(&Settings::default()))
    } else {
        synced_settings(local)
    };
    let hash = hash_of(&mine);
    if version > 0
        && hash == owner.settings.hash
        && !owner.settings_uploads().any(|put| put.base == version)
    {
        return Ok(SettingsSync::Done(None));
    }
    session.owner.update_sync(dirs, generation, |owner| {
        owner.track_settings_upload(SettingsUpload {
            base: version,
            hash: hash.clone(),
            seed: seed_upload.clone(),
        });
    })?;
    match put(version, &mine)? {
        Some(new) => {
            if let Some(seed) = seed_upload {
                return Ok(SettingsSync::Done(Some(download(
                    mine,
                    new,
                    Some(seed.local_before_seed),
                ))));
            }
            session.check(dirs, generation)?;
            session
                .owner
                .mark_settings(dirs, generation, new, hash, &mine)?;
        }
        None => {
            session.owner.update_sync(dirs, generation, |stored| {
                stored.pending_settings = owner.pending_settings;
                stored.earlier_settings_uploads = owner.earlier_settings_uploads;
            })?;
            return Ok(SettingsSync::Stale);
        }
    }
    Ok(SettingsSync::Done(None))
}

/// Bring the account's instance list in line with this PC. Returns the instances that are in the
/// account but not here.
fn sync_instances(
    dirs: &DataDirs,
    session: &SyncSession,
    generation: &Generation,
) -> Result<Vec<CloudInstance>> {
    let (version, remote) = session.get(dirs, generation, "instances")?;
    let (local, unreadable) = local_instances(dirs, &session.owner)?;
    reconcile_instances(
        dirs,
        session,
        generation,
        (version, remote),
        (&local, &unreadable),
        |base, data| session.put(dirs, generation, "instances", base, data),
    )
}

fn reconcile_instances(
    dirs: &DataDirs,
    session: &SyncSession,
    generation: &Generation,
    (version, data): (i64, Value),
    (local, unreadable): (&[CloudInstance], &[String]),
    put: impl FnOnce(i64, &Value) -> Result<Option<i64>>,
) -> Result<Vec<CloudInstance>> {
    let mut state = session.owner.load(dirs);
    state.reconcile_instance_uploads(version);
    let remote: Vec<CloudInstance> = match data {
        Value::Null if version == 0 => Vec::new(),
        Value::Array(_) => serde_json::from_value(data).map_err(|_| invalid_sync_reply())?,
        _ => return Err(invalid_sync_reply()),
    };
    let device = state.instance_device.unwrap_or_else(uuid::Uuid::new_v4);
    // Older launchers also remembered fingerprints when installing from the cloud.
    for entry in remote
        .iter()
        .filter(|entry| entry.sync_device != Some(device))
    {
        state.instance_fingerprints.remove(&entry.fingerprint());
    }
    let local: Vec<_> = local
        .iter()
        .cloned()
        .map(|mut entry| {
            if let Some(other) = remote.iter().find(|other| other.id == entry.id) {
                entry.sync_device = other.sync_device;
                if entry == *other {
                    return entry;
                }
            }
            entry.sync_device = Some(device);
            entry
        })
        .collect();
    let (merged, elsewhere) =
        merge_instances(&remote, &local, &state.instance_fingerprints, unreadable);
    let (fingerprints, mut known): (BTreeSet<_>, Vec<_>) = local
        .iter()
        .chain(remote.iter().filter(|r| unreadable.contains(&r.id)))
        .filter_map(|entry| {
            let fingerprint = entry.fingerprint();
            (entry.sync_device == Some(device)
                && (state.instance_fingerprints.contains(&fingerprint) || !remote.contains(entry)))
            .then(|| (fingerprint, entry.id.clone()))
        })
        .unzip();
    let new_version = if merged != remote || version == 0 {
        let upload = serde_json::to_value(&merged)?;
        known.sort_unstable();
        session.owner.update_sync(dirs, generation, |owner| {
            // Persist recovered fingerprints before a correction whose reply may also be lost.
            owner.reconcile_instance_uploads(version);
            owner.instance_device = Some(device);
            owner.track_instance_upload(InstanceUpload {
                base: version,
                hash: hash_of(&upload),
                known,
                fingerprints: fingerprints.clone(),
            });
        })?;
        put(version, &upload)?.ok_or_else(|| {
            Error::ArcticRequestTransient("the cloud instance list changed during sync".into())
        })?
    } else {
        version
    };
    session.check(dirs, generation)?;
    session.owner.update_sync(dirs, generation, |owner| {
        // A no-op at the upload's base version leaves the upload unresolved.
        owner.reconcile_instance_uploads(new_version);
        owner.instance_fingerprints = fingerprints;
        owner.cloud_instances = elsewhere.clone();
    })?;
    Ok(elsewhere)
}

pub struct Synced {
    pub settings: Result<Option<SettingsDownload>>,
    pub elsewhere: Result<Vec<CloudInstance>>,
}

fn without_account<T>(result: Result<T>, default: T) -> Result<T> {
    match result {
        Err(Error::Other(m)) if m == ACCOUNT_REQUIRED => Ok(default),
        other => other,
    }
}

/// Each kind can succeed independently. A rejected Arctic session ends the job immediately.
pub fn sync_all(
    dirs: &DataDirs,
    session: &SyncSession,
    generation: &Generation,
    local: &Settings,
) -> Result<Synced> {
    let settings = match sync_settings(dirs, session, generation, local) {
        Err(e @ Error::ArcticSignedOut) => return Err(e),
        other => without_account(other, None),
    };
    generation.check()?;
    let elsewhere = match sync_instances(dirs, session, generation) {
        Err(e @ Error::ArcticSignedOut) => return Err(e),
        other => without_account(other, Vec::new()),
    };
    generation.check()?;
    Ok(Synced {
        settings,
        elsewhere,
    })
}

/// Make one of the account's instances on this PC: the instance itself, then its Modrinth mods,
/// exactly the versions it had. Returns it with the mods that couldn't be installed.
pub fn install_cloud_instance(
    dirs: &DataDirs,
    owner: &SyncOwner,
    generation: &Generation,
    cloud: &CloudInstance,
    progress: crate::Progress,
) -> Result<(Instance, Vec<crate::mods::Skipped>)> {
    generation.check()?;
    let version = cloud
        .version
        .as_deref()
        .ok_or_else(|| Error::Other("this instance has no Minecraft version".into()))?;
    let name = instances::free_name(dirs, &cloud.name)?;
    let directory = dirs.instances();
    std::fs::create_dir_all(&directory).at(&directory)?;
    let staging = tempfile::tempdir_in(&directory).at(&directory)?;
    let staged = DataDirs::new(staging.path());
    let mut instance = instances::create(&staged, &name, version, cloud.loader.clone())?;
    instance.icon = cloud.icon;
    instance.arctic_mod = cloud.arctic_mod;
    instance.performance = cloud.performance;
    instance.shaders = cloud.shaders;
    instance.extras = cloud.extras.clone();
    instance.normalize();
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
            &instance.game_dir(&staged).join("mods"),
            &crate::mods::index_path(&staged.instance_dir(&instance.id)),
            progress,
        )?;
        skipped = report.skipped;
    }
    let overrides = held();
    generation.check()?;
    let mut stored = read(dirs, &overrides);
    owner.check_account(&stored)?;
    instance.name = instances::free_name(dirs, &cloud.name)?;
    let source = staged.instance_dir(&instance.id);
    instance.id = instances::unique_id(dirs, &instance.name);
    let from = staged.instance_dir(&instance.id);
    if source != from {
        std::fs::rename(source, &from).at(&from)?;
    }
    instance.save(&staged)?;
    save_json(&from.join(CLOUD_ORIGIN), owner)?;
    let to = dirs.instance_dir(&instance.id);
    std::fs::rename(&from, &to).at(&to)?;

    let state = owner.entry(&mut stored);
    state.cloud_instances.retain(|c| c.id != cloud.id);
    if let Err(e) = save(dirs, stored, &overrides) {
        std::fs::rename(&to, &from).at(&to)?;
        return Err(e);
    }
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
            sync_device: None,
        }
    }

    #[test]
    fn session_device_id_is_shared_by_profiles_and_local_to_the_data_root() {
        let temp = tempfile::tempdir().unwrap();
        let root = temp.path().join("launcher-a");
        let dirs = DataDirs::new(&root);
        let id = device_id(&dirs.with_profile("first")).unwrap();
        assert_eq!(id.get_version(), Some(uuid::Version::Random));
        assert_eq!(id, device_id(&dirs.with_profile("second")).unwrap());
        assert_eq!(id, device_id(&DataDirs::new(root)).unwrap());
        assert_ne!(
            id,
            device_id(&DataDirs::new(temp.path().join("launcher-b"))).unwrap()
        );
    }

    #[test]
    fn registration_omits_blank_owner_code() {
        for code in [None, Some("  ")] {
            let body = registration_body("test_login", "test password", None, code);
            assert!(body.get("owner_code").is_none());
        }
        let body = registration_body("test_login", "test password", None, Some(" claim-code "));
        assert_eq!(body["owner_code"], "claim-code");
    }

    #[test]
    fn another_owners_identity_is_an_owned_conflict() {
        assert!(matches!(
            refused(Refusal {
                status: 409,
                code: "owned".into(),
                message: String::new(),
                email: None,
            }),
            Error::ArcticNameOwned
        ));
    }

    #[test]
    fn name_limit_and_rate_limit_are_distinct() {
        let refusal = |status| Refusal {
            status,
            code: "too_many".into(),
            message: String::new(),
            email: None,
        };
        assert!(matches!(refused(refusal(409)), Error::ArcticNameLimit));
        for status in [429, 500, 503] {
            assert!(matches!(
                refused(refusal(status)),
                Error::ArcticRequestTransient(_)
            ));
        }
        assert!(matches!(
            refused(refusal(408)),
            Error::ArcticRequestTimedOut
        ));
    }

    #[test]
    fn interrupted_claim_bodies_are_retryable() {
        use std::io::{self, Read};

        struct StalledBody;

        impl Read for StalledBody {
            fn read(&mut self, _: &mut [u8]) -> io::Result<usize> {
                Err(ureq::Error::Timeout(ureq::Timeout::RecvBody).into_io())
            }
        }

        // This is the streaming JSON path ureq uses for a chunked body.
        let interrupted = || {
            serde_json::from_reader::<_, Value>(b"{\"partial\":".as_slice().chain(StalledBody))
                .map_err(ureq::Error::from)
        };
        assert!(matches!(
            account_request_error(interrupted().unwrap_err()),
            Error::Http(_)
        ));
        assert!(matches!(
            account_response(200, interrupted()),
            Err(Error::Http(_))
        ));
        let refusal = account_response(403, interrupted()).unwrap().unwrap_err();
        assert_eq!(refusal.status, 403);
        assert!(matches!(refused(refusal), Error::Other(_)));
    }

    #[test]
    fn expired_sync_cannot_record_settings_or_instances() {
        let temp = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(temp.path());
        let owner = SyncOwner::arctic("https://example.invalid", "owner");
        let generation = Generation::default();
        let expired = generation.before(Instant::now());
        let local = synced_settings(&Settings::default());

        assert!(matches!(
            owner.mark_settings(&dirs, &expired, 1, String::new(), &local),
            Err(Error::ArcticRequestTimedOut)
        ));
        assert!(matches!(
            owner.update_sync(&dirs, &expired, |_| panic!(
                "expired sync recorded instances"
            )),
            Err(Error::ArcticRequestTimedOut)
        ));
        assert!(!path(&dirs).exists());
        assert!(generation.check().is_ok());
    }

    #[test]
    fn a_committed_settings_put_with_a_lost_reply_keeps_newer_local_edits() {
        let temp = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(temp.path());
        let generation = Generation::default();
        let owner = SyncOwner {
            base: "https://example.invalid".into(),
            id: "microsoft:fixture".into(),
        };
        let session = SyncSession {
            owner: owner.clone(),
            token: Zeroizing::new(String::new()),
            arctic: false,
        };
        let original = Settings {
            language: "en".into(),
            ..Default::default()
        };
        let uploaded = Settings {
            language: "tr".into(),
            ..original.clone()
        };
        let latest = Settings {
            language: "de".into(),
            ..original.clone()
        };
        let remote_edit = Settings {
            language: "fr".into(),
            ..original.clone()
        };
        let uploaded_data = synced_settings(&uploaded);
        let latest_data = synced_settings(&latest);
        let original_data = synced_settings(&original);
        owner
            .mark_settings(
                &dirs,
                &generation,
                4,
                hash_of(&original_data),
                &original_data,
            )
            .unwrap();

        // The server received the first upload, but the reply never made it back.
        let first = reconcile_settings(
            &dirs,
            &session,
            &generation,
            &uploaded,
            || Ok((4, original_data.clone())),
            |base, data| {
                assert_eq!(base, 4);
                assert_eq!(data, &uploaded_data);
                assert_eq!(
                    owner.load(&dirs).pending_settings.unwrap().hash,
                    hash_of(data)
                );
                Err(Error::ArcticRequestTimedOut)
            },
        );
        assert!(matches!(first, Err(Error::ArcticRequestTimedOut)));

        // On retry the next PUT fails to reach the server. Keep the recovered
        // acknowledgement so a further retry still recognizes version 5.
        let retry = reconcile_settings(
            &dirs,
            &session,
            &generation,
            &latest,
            || Ok((5, uploaded_data.clone())),
            |base, data| {
                assert_eq!(base, 5);
                assert_eq!(data, &latest_data);
                Err(Error::ArcticRequestTimedOut)
            },
        );
        assert!(matches!(retry, Err(Error::ArcticRequestTimedOut)));
        assert_eq!(owner.load(&dirs).settings.version, 5);

        let retry = reconcile_settings(
            &dirs,
            &session,
            &generation,
            &latest,
            || Ok((5, uploaded_data.clone())),
            |base, data| {
                assert_eq!(base, 5);
                assert_eq!(data, &latest_data);
                Ok(Some(6))
            },
        );
        assert!(retry.unwrap().is_none());
        let state = owner.load(&dirs);
        assert_eq!(state.settings.version, 6);
        assert_eq!(state.settings.hash, hash_of(&latest_data));
        assert!(state.pending_settings.is_none());

        // A genuine remote edit still wins.
        let mut local = latest;
        let download = reconcile_settings(
            &dirs,
            &session,
            &generation,
            &local,
            || Ok((7, synced_settings(&remote_edit))),
            |_, _| panic!("overwrote a remote edit"),
        )
        .unwrap()
        .unwrap();
        download.apply(&dirs, &generation, &mut local).unwrap();
        assert_eq!(local, remote_edit);
    }

    #[test]
    fn a_timed_out_settings_put_committing_during_retry_keeps_newer_edits() {
        let temp = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(temp.path());
        let generation = Generation::default();
        let session = SyncSession {
            owner: SyncOwner {
                base: "https://example.invalid".into(),
                id: "microsoft:fixture".into(),
            },
            token: Zeroizing::new(String::new()),
            arctic: false,
        };
        let uploaded = Settings {
            language: "tr".into(),
            ..Default::default()
        };
        let latest = Settings {
            language: "de".into(),
            ..uploaded.clone()
        };
        let uploaded_data = synced_settings(&uploaded);
        let latest_data = synced_settings(&latest);
        let first = reconcile_settings(
            &dirs,
            &session,
            &generation,
            &uploaded,
            || Ok((0, Value::Null)),
            |base, data| {
                assert_eq!((base, data), (0, &uploaded_data));
                Err(Error::ArcticRequestTimedOut)
            },
        );
        assert!(matches!(first, Err(Error::ArcticRequestTimedOut)));

        let remote = std::cell::RefCell::new((0, Value::Null));
        let retry = reconcile_settings(
            &dirs,
            &session,
            &generation,
            &latest,
            || Ok(remote.borrow().clone()),
            |base, data| {
                assert_eq!(data, &latest_data);
                if base == 0 {
                    // The original request commits after the retry read version zero.
                    let state = session.owner.load(&dirs);
                    assert!(state.own_settings_upload(1, &uploaded_data).is_some());
                    *remote.borrow_mut() = (1, uploaded_data.clone());
                    return Ok(None);
                }
                assert_eq!(base, 1);
                assert_eq!(session.owner.load(&dirs).settings.version, 1);
                *remote.borrow_mut() = (2, data.clone());
                Ok(Some(2))
            },
        );
        assert!(retry.unwrap().is_none());
        assert_eq!(remote.into_inner(), (2, latest_data));
        assert_eq!(session.owner.load(&dirs).settings_uploads().count(), 0);
    }

    #[test]
    fn a_lost_seed_reply_keeps_edits_without_copying_the_previous_accounts_settings() {
        let temp = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(temp.path());
        let generation = Generation::default();
        let base = "https://example.invalid".to_owned();
        let previous = SyncOwner {
            base: base.clone(),
            id: "microsoft:previous".into(),
        };
        let session = SyncSession {
            owner: SyncOwner {
                base,
                id: "microsoft:current".into(),
            },
            token: Zeroizing::new(String::new()),
            arctic: false,
        };
        let seed = synced_settings(&Settings::default());
        previous
            .mark_settings(&dirs, &generation, 4, String::new(), &seed)
            .unwrap();
        let mut before = Settings {
            language: "tr".into(),
            ..Default::default()
        };
        before.voice.push_to_talk = true;
        let first = reconcile_settings(
            &dirs,
            &session,
            &generation,
            &before,
            || Ok((0, Value::Null)),
            |base, data| {
                assert_eq!(base, 0);
                assert_eq!(data, &seed);
                Err(Error::ArcticRequestTimedOut)
            },
        );
        assert!(matches!(first, Err(Error::ArcticRequestTimedOut)));

        let mut local = before;
        local.voice.enabled = true;
        let download = reconcile_settings(
            &dirs,
            &session,
            &generation,
            &local,
            || Ok((1, seed.clone())),
            |_, _| panic!("the previous account's settings must not be uploaded"),
        )
        .unwrap()
        .unwrap();
        assert!(download.applies_seed());
        download.apply(&dirs, &generation, &mut local).unwrap();
        assert_eq!(local.language, Settings::default().language);
        assert!(local.voice.enabled);
        assert!(!local.voice.push_to_talk);
        assert_ne!(
            session.owner.load(&dirs).settings.hash,
            hash_of(&synced_settings(&local))
        );
    }

    #[test]
    fn a_late_instance_upload_is_reconciled_after_a_no_op_retry() {
        let temp = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(temp.path());
        let session = SyncSession {
            owner: SyncOwner {
                base: "https://example.invalid".into(),
                id: "microsoft:fixture".into(),
            },
            token: Zeroizing::new(String::new()),
            arctic: false,
        };
        let generation = Generation::default();
        let uploaded = cloud("uploaded-here");
        let elsewhere = cloud("other-device");
        let before = serde_json::to_value([&elsewhere]).unwrap();
        let mut after = Vec::<CloudInstance>::new();
        let result = reconcile_instances(
            &dirs,
            &session,
            &generation,
            (4, before.clone()),
            (std::slice::from_ref(&uploaded), &[]),
            |base, data| {
                assert_eq!(base, 4);
                after = serde_json::from_value(data.clone()).unwrap();
                Err(Error::ArcticRequestTimedOut)
            },
        );
        assert!(matches!(result, Err(Error::ArcticRequestTimedOut)));
        assert_eq!(after[0], elsewhere);
        assert!(after[1].sync_device.is_some());
        assert_eq!(after[1].id, uploaded.id);

        // The player deletes the instance while the PUT is still pending on the server.
        let no_op = reconcile_instances(
            &dirs,
            &session,
            &generation,
            (4, before.clone()),
            (&[], &[]),
            |_, _| panic!("the old snapshot needs no PUT"),
        )
        .unwrap();
        assert_eq!(no_op, std::slice::from_ref(&elsewhere));
        assert!(session.owner.load(&dirs).pending_instances.is_some());

        // The PUT commits, then another PC adds an instance. The hash now matches
        // neither the original cloud list nor the timed-out upload.
        let added = cloud("added-elsewhere");
        let latest = serde_json::to_value([&added, &elsewhere, &after[1]]).unwrap();
        let corrected = reconcile_instances(
            &dirs,
            &session,
            &generation,
            (6, latest),
            (&[], &[]),
            |base, data| {
                assert_eq!(base, 6);
                assert_eq!(data, &serde_json::to_value([&added, &elsewhere]).unwrap());
                Ok(Some(7))
            },
        )
        .unwrap();
        assert_eq!(corrected, [added.clone(), elsewhere.clone()]);
        assert!(session.owner.load(&dirs).pending_instances.is_none());

        // Once the deletion is synced, another PC can create the same instance ID.
        let recreated = reconcile_instances(
            &dirs,
            &session,
            &generation,
            (
                8,
                serde_json::to_value([&added, &elsewhere, &uploaded]).unwrap(),
            ),
            (&[], &[]),
            |_, _| panic!("the recreated instance needs no PUT"),
        )
        .unwrap();
        assert_eq!(recreated, [added, elsewhere, uploaded]);
    }

    #[test]
    fn a_timed_out_upload_cannot_delete_another_pcs_entry_with_the_same_id() {
        let temp = tempfile::tempdir().unwrap();
        let generation = Generation::default();
        let session = SyncSession {
            owner: SyncOwner {
                base: "https://example.invalid".into(),
                id: "microsoft:fixture".into(),
            },
            token: Zeroizing::new(String::new()),
            arctic: false,
        };
        for different in [false, true] {
            let first = DataDirs::new(temp.path().join(format!("first-{different}")));
            let second = DataDirs::new(temp.path().join(format!("second-{different}")));
            let a = cloud("same-slug");
            let mut attempted = Value::Null;
            let result = reconcile_instances(
                &first,
                &session,
                &generation,
                (0, Value::Null),
                (std::slice::from_ref(&a), &[]),
                |_, data| {
                    attempted = data.clone();
                    Err(Error::ArcticRequestTimedOut)
                },
            );
            assert!(matches!(result, Err(Error::ArcticRequestTimedOut)));

            let mut b = a;
            b.shaders = different;
            let mut committed = Value::Null;
            reconcile_instances(
                &second,
                &session,
                &generation,
                (0, Value::Null),
                (std::slice::from_ref(&b), &[]),
                |_, data| {
                    committed = data.clone();
                    Ok(Some(1))
                },
            )
            .unwrap();
            assert_ne!(attempted[0]["sync_device"], committed[0]["sync_device"]);

            let elsewhere = reconcile_instances(
                &first,
                &session,
                &generation,
                (1, committed.clone()),
                (&[], &[]),
                |_, _| panic!("the other PC's entry must stay in the cloud"),
            )
            .unwrap();
            assert_eq!(serde_json::to_value(elsewhere).unwrap(), committed);
        }
    }

    #[test]
    fn a_new_instance_upload_keeps_the_older_uploads_fingerprints() {
        let mut state = OwnerSync::default();
        let fingerprints = [cloud("first").fingerprint(), cloud("second").fingerprint()];
        for fingerprint in &fingerprints {
            state.track_instance_upload(InstanceUpload {
                base: 4,
                fingerprints: BTreeSet::from([fingerprint.clone()]),
                ..Default::default()
            });
        }
        state.reconcile_instance_uploads(5);
        assert_eq!(state.instance_fingerprints, BTreeSet::from(fingerprints));
        assert!(state.pending_instances.is_none());
        assert!(state.earlier_instance_uploads.is_empty());
    }

    #[test]
    fn legacy_instance_ids_are_ignored_when_recovering_tombstones() {
        let temp = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(temp.path());
        let owner = SyncOwner::arctic("https://example.invalid", "owner");
        for pending in [
            json!({"base": 4, "hash": "old-hash", "known": ["same-slug"]}),
            json!({"base": 4}),
        ] {
            let file = json!({ "sync_accounts": { &owner.base: { &owner.id: {
                "instances": {"version": 4, "known": ["same-slug"]},
                "pending_instances": pending
            } } } });
            std::fs::write(path(&dirs), file.to_string()).unwrap();
            let mut state = owner.load(&dirs);
            assert_eq!(state.pending_instances.as_ref().unwrap().base, 4);
            state.reconcile_instance_uploads(5);
            assert!(state.instance_fingerprints.is_empty());
            assert!(state.pending_instances.is_none());
        }
    }

    #[test]
    fn previous_launcher_can_read_pending_instance_uploads() {
        #[derive(Deserialize)]
        struct LegacyStored {
            sync_accounts: BTreeMap<String, BTreeMap<String, LegacyOwnerSync>>,
        }

        #[derive(Deserialize)]
        struct LegacyOwnerSync {
            pending_instances: Option<LegacyInstanceUpload>,
        }

        // The pending-upload fields from 37077586, without serde defaults.
        #[derive(Deserialize)]
        struct LegacyInstanceUpload {
            base: i64,
            hash: String,
            known: Vec<String>,
        }

        let temp = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(temp.path());
        let session = SyncSession {
            owner: SyncOwner {
                base: "https://example.invalid".into(),
                id: "microsoft:fixture".into(),
            },
            token: Zeroizing::new(String::new()),
            arctic: false,
        };
        let elsewhere = cloud("elsewhere");
        let local = cloud("local");
        let result = reconcile_instances(
            &dirs,
            &session,
            &Generation::default(),
            (4, json!([elsewhere])),
            (&[local], &[]),
            |base, upload| {
                let file: LegacyStored =
                    serde_json::from_slice(&std::fs::read(path(&dirs)).unwrap()).unwrap();
                let record = file.sync_accounts[&session.owner.base][&session.owner.id]
                    .pending_instances
                    .as_ref()
                    .unwrap();
                assert_eq!(record.base, base);
                assert_eq!(record.hash, hash_of(upload));
                assert_eq!(record.known, ["local"]);
                Err(Error::ArcticRequestTimedOut)
            },
        );
        assert!(matches!(result, Err(Error::ArcticRequestTimedOut)));
    }

    #[test]
    fn unencrypted_session_is_usable_only_in_memory() {
        let temp = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(temp.path());
        let signed_in = SignedIn {
            token: Secret::in_memory("current-token"),
            base: "https://example.invalid".into(),
            info: AccountInfo {
                id: "owner".into(),
                ..Default::default()
            },
        };
        assert!(!signed_in.remember(&dirs).unwrap());
        assert_eq!(
            session(&dirs, &signed_in.base).unwrap().as_str(),
            "current-token"
        );
        assert!(load(&dirs).session.is_none());

        // A refusal from a previous session must not sign out the current one.
        invalidate(&dirs, &signed_in.base, "old-token");
        assert_eq!(
            signed_in.info,
            super::signed_in(&dirs, &signed_in.base).unwrap()
        );
        invalidate(&dirs, &signed_in.base, "current-token");
        assert!(super::signed_in(&dirs, &signed_in.base).is_none());
        assert!(cleared_session(&dirs).unwrap().is_ok());
        assert!(load(&dirs).info.is_none());
    }

    #[test]
    fn sign_out_reports_a_failed_local_save() {
        let temp = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(temp.path());
        let base = "https://example.invalid";
        let signed_in = SignedIn {
            token: Secret::in_memory("current-token"),
            base: base.into(),
            info: AccountInfo {
                identities: vec![Identity {
                    id: "legacy-fixture".into(),
                    kind: "legacy".into(),
                    name: "Pilot_03".into(),
                }],
                ..Default::default()
            },
        };
        assert!(!signed_in.remember(&dirs).unwrap());
        std::fs::remove_file(path(&dirs)).unwrap();
        std::fs::create_dir(path(&dirs)).unwrap();
        let (logout, saved) = begin_sign_out(&dirs, base);
        assert!(saved.is_err());
        assert_eq!(logout.token.unwrap().as_str(), "current-token");
        assert!(session(&dirs, base).is_err());
        assert!(legacy_name_moved(&dirs, base, "legacy-fixture"));
    }

    #[test]
    fn old_generation_cannot_write_refreshed_account() {
        let temp = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(temp.path());
        let base = "https://example.invalid";
        let signed_in = SignedIn {
            token: Secret::in_memory("current-token"),
            base: base.into(),
            info: AccountInfo::default(),
        };
        signed_in.remember(&dirs).unwrap();
        let mut current = Generation::default();
        let old = current.clone();
        current.advance();
        assert!(
            update_info(&dirs, base, "current-token", &old, |info| {
                info.login = "stale".into();
            })
            .is_err()
        );
        assert_eq!(super::signed_in(&dirs, base), Some(AccountInfo::default()));
    }

    #[test]
    fn account_work_cannot_take_over_a_replacement_session() {
        let temp = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(temp.path());
        let base = "https://example.invalid";
        let generation = Generation::default();
        let sign_in = |fixture| {
            SignedIn {
                token: Secret::in_memory(fixture),
                base: base.into(),
                info: AccountInfo::default(),
            }
            .remember(&dirs)
            .unwrap();
        };
        sign_in("previous-fixture");
        let previous = account_session(&dirs, base, &generation).unwrap();
        sign_in("replacement-fixture");
        assert!(matches!(
            previous.sign_out_others(),
            Err(Error::ArcticSignedOut)
        ));
        assert!(cleared_session(&dirs).is_none());
    }

    #[test]
    fn local_sign_out_removes_the_previous_session_backup() {
        let temp = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(temp.path());
        let backup = dirs.profile_root().join(format!("{FILE}.bak"));
        let base = "https://example.invalid";
        std::fs::write(&backup, br#"{"info":{"id":"previous-owner"}}"#).unwrap();
        std::fs::write(path(&dirs), b"corrupt").unwrap();
        assert!(load(&dirs).info.is_none());
        begin_sign_out(&dirs, base).1.unwrap();
        assert!(!backup.exists());
        assert!(load(&dirs).info.is_none());
    }

    #[test]
    fn settings_marker_follows_local_save_and_belongs_to_one_owner() {
        let temp = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(temp.path());
        let generation = Generation::default();
        let owner = SyncOwner::arctic("https://example.invalid", "owner-a");
        SignedIn {
            token: Secret::in_memory("owner-fixture"),
            base: owner.base.clone(),
            info: AccountInfo {
                id: "owner-a".into(),
                ..Default::default()
            },
        }
        .remember(&dirs)
        .unwrap();
        let download = || SettingsDownload {
            owner: owner.clone(),
            remote: json!({"language": "tr"}),
            version: 5,
            first_sync: true,
            local_before_seed: None,
        };
        let mut settings = Settings::default();
        let original = settings.clone();
        std::fs::create_dir(dirs.settings_file()).unwrap();
        assert!(download().apply(&dirs, &generation, &mut settings).is_err());
        assert_eq!(settings, original);
        assert_eq!(owner.load(&dirs).settings, SyncState::default());

        std::fs::remove_dir(dirs.settings_file()).unwrap();
        download().apply(&dirs, &generation, &mut settings).unwrap();
        assert_eq!(Settings::load(&dirs).unwrap().language, "tr");
        assert_eq!(owner.load(&dirs).settings.version, 5);
        assert!(!owner.load(&dirs).settings.hash.is_empty());
        owner
            .update_sync(&dirs, &generation, |state| {
                state
                    .instance_fingerprints
                    .insert(cloud("instance-a").fingerprint());
                state.cloud_instances.push(cloud("instance-b"));
            })
            .unwrap();
        for other in [
            SyncOwner::arctic(&owner.base, "owner-b"),
            SyncOwner::arctic("https://elsewhere.invalid", "owner-a"),
        ] {
            let state = other.load(&dirs);
            assert_eq!(state.settings, SyncState::default());
            assert!(state.instance_fingerprints.is_empty());
            assert!(state.cloud_instances.is_empty());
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
        let known = remote.iter().map(CloudInstance::fingerprint).collect();
        let unreadable = vec!["a".to_owned()];
        // "a" is here but its mods can't be read; "b" is gone from here.
        let (merged, elsewhere) = merge_instances(&remote, &[], &known, &unreadable);
        assert_eq!(merged, vec![with_mods]);
        assert!(elsewhere.is_empty());
        // Not on the account yet: nothing is invented.
        let (merged, _) = merge_instances(&[], &[], &BTreeSet::new(), &unreadable);
        assert!(merged.is_empty());
    }

    #[test]
    fn an_installed_cloud_instance_stays_with_its_source_owner() {
        let temp = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(temp.path());
        let base = "https://example.invalid";
        let owner = SyncOwner::arctic(base, "owner-a");
        SignedIn {
            token: Secret::in_memory("owner-fixture"),
            base: base.into(),
            info: AccountInfo {
                id: "owner-a".into(),
                ..Default::default()
            },
        }
        .remember(&dirs)
        .unwrap();
        let generation = Generation::default();
        let remote = cloud("cloud-instance");
        let (installed, _) =
            install_cloud_instance(&dirs, &owner, &generation, &remote, &|_| {}).unwrap();
        let (ours, _) = local_instances(&dirs, &owner).unwrap();
        assert_eq!(ours[0].id, installed.id);
        let (theirs, _) = local_instances(&dirs, &SyncOwner::arctic(base, "owner-b")).unwrap();
        assert!(theirs.is_empty());
    }

    #[test]
    fn deleting_an_installed_copy_keeps_the_other_pcs_cloud_entry() {
        let temp = tempfile::tempdir().unwrap();
        let session = SyncSession {
            owner: SyncOwner {
                base: "https://example.invalid".into(),
                id: "microsoft:fixture".into(),
            },
            token: Zeroizing::new(String::new()),
            arctic: false,
        };
        let generation = Generation::default();
        let mut remote = cloud("cloud-instance");
        remote.sync_device = Some(uuid::Uuid::new_v4());
        for collision in [false, true] {
            let dirs = DataDirs::new(temp.path().join(collision.to_string()));
            let existing = collision.then(|| {
                instances::create(&dirs, &remote.name, "1.21.1", Loader::Vanilla).unwrap()
            });
            let (installed, _) =
                install_cloud_instance(&dirs, &session.owner, &generation, &remote, &|_| {})
                    .unwrap();
            assert_eq!(installed.id != remote.id, collision);
            assert!(session.owner.load(&dirs).instance_fingerprints.is_empty());
            instances::remove(&dirs, &installed.id).unwrap();
            if let Some(existing) = existing {
                instances::remove(&dirs, &existing.id).unwrap();
                // Simulate a fingerprint left behind by the previous launcher.
                session
                    .owner
                    .update_sync(&dirs, &generation, |state| {
                        state.instance_device = Some(uuid::Uuid::new_v4());
                        state.instance_fingerprints.insert(remote.fingerprint());
                    })
                    .unwrap();
            }
            let (local, unreadable) = local_instances(&dirs, &session.owner).unwrap();
            let elsewhere = reconcile_instances(
                &dirs,
                &session,
                &generation,
                (1, json!([remote])),
                (&local, &unreadable),
                |_, _| panic!("the other PC's entry must stay in the cloud"),
            )
            .unwrap();
            assert_eq!(elsewhere, [remote.clone()]);
            assert!(session.owner.load(&dirs).instance_fingerprints.is_empty());
        }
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
    fn panorama_paths_and_migration_stay_on_the_device() {
        let mut here = Settings {
            title_panorama: Some("local/title".into()),
            title_panorama_set: 10,
            ..Settings::default()
        };
        here.use_panorama_background("local/backdrop".into());
        let stale = json!({
            "default_panorama_migrated": false,
            "panorama_backdrop": "remote/backdrop",
            "panorama_backdrop_on": false,
            "title_panorama": "remote/title",
            "title_panorama_set": 20
        });
        let portable = synced_settings(&here);
        for key in stale.as_object().unwrap().keys() {
            assert!(portable.get(key).is_none(), "{key}");
        }
        assert_eq!(with_synced_settings(&here, &stale), here);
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
        let (merged, elsewhere) =
            merge_instances(&[], &[cloud("a"), cloud("b")], &BTreeSet::new(), &[]);
        assert_eq!(merged.len(), 2);
        assert!(elsewhere.is_empty());
        // A second PC with one of its own keeps the first PC's and learns about them.
        let (merged, elsewhere) = merge_instances(&merged, &[cloud("c")], &BTreeSet::new(), &[]);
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
        let known = [cloud("a").fingerprint(), cloud("b").fingerprint()].into();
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
