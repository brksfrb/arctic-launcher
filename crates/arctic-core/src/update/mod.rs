//! Self-update from GitHub Releases.
//!
//! * **Channels**: `Stable` only considers full releases; `Beta` also
//!   considers pre-releases; `Internal` (testers only) also asks the Arctic
//!   server for internal builds, see [`internal`].
//! * **Optional vs required**: a release is *required* when its notes contain
//!   `<!-- arctic:required -->`, or when the running version is older than a
//!   `<!-- arctic:min-supported=X.Y.Z -->` marker. Required updates block
//!   launching until installed; optional ones show a dismissible banner.
//! * **Integrity**: the Windows asset must carry a GitHub `sha256:` digest,
//!   which is verified before the running executable is replaced.
//!
//! The whole launcher is one small executable, so an update is a single
//! download + in-place swap + restart.

use std::fs;
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use crate::error::IoContext;
use crate::net::{agent, body_timeout, releases};
use crate::storage::DataDirs;
use crate::{APP_VERSION, Error, Progress, ProgressInfo, Result};

pub(crate) mod delta;
pub mod internal;
pub mod notes;

pub use notes::ReleaseNotes;

pub const GITHUB_REPO: &str = "brksfrb/arctic-launcher";
/// Personal test builds flip this to true: such an exe carries an unreleased Arctic Client pack,
/// so it never offers or installs a public release over itself. Must stay false on release branches.
/// Every update path (start-up check, background auto-install, manual check) goes through [`check`].
const PERSONAL_BUILD: bool = false;

/// Whether this build uses a public release version for the unsigned-build notice.
pub fn is_release_build() -> bool {
    !cfg!(debug_assertions) && is_release_version(APP_VERSION, PERSONAL_BUILD)
}

fn is_release_version(version: &str, personal: bool) -> bool {
    !personal
        && semver::Version::parse(version).is_ok_and(|version| {
            let prerelease = version.pre.as_str().split('.').next().unwrap_or_default();
            version.build.is_empty() && matches!(prerelease, "" | "alpha" | "beta" | "rc" | "int")
        })
}

/// Flatpak owns the installed executable and updates it through its signed repository.
pub fn managed_by_flatpak() -> bool {
    cfg!(target_os = "linux") && std::path::Path::new("/.flatpak-info").is_file()
}
/// Release asset of the launcher for this platform.
#[cfg(windows)]
pub const PLATFORM_ASSET: &str = "arctic-launcher-windows-x64.exe";
/// macOS: the launcher program inside `Arctic Launcher.app` (Apple Silicon
/// and Intel in one), which an update replaces.
#[cfg(target_os = "macos")]
pub const PLATFORM_ASSET: &str = "arctic-launcher-macos";
#[cfg(not(any(windows, target_os = "macos")))]
pub const PLATFORM_ASSET: &str = "arctic-launcher-linux-x64";
/// Release asset of the AppImage build, which an update replaces when the launcher runs from one.
pub const APPIMAGE_ASSET: &str = "arctic-launcher-linux-x64.AppImage";

/// What an update replaces.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum InstallTarget {
    /// The running executable, updated from [`PLATFORM_ASSET`].
    Binary,
    /// The `.AppImage` file at this path, updated from [`APPIMAGE_ASSET`].
    AppImage(PathBuf),
    /// Updated by the Linux software manager, never by the launcher.
    Flatpak,
}

/// The `.AppImage` file this launcher runs from: `$APPIMAGE` (Linux only) while it exists.
pub fn appimage_file() -> Option<PathBuf> {
    if !cfg!(target_os = "linux") {
        return None;
    }
    std::env::var_os("APPIMAGE")
        .map(PathBuf::from)
        .filter(|p| p.is_file())
}

/// The file that starts this launcher again: the `.AppImage` when running from one (its
/// `current_exe()` is in a temporary mount), else the running executable.
pub fn launcher_exe() -> std::io::Result<PathBuf> {
    match appimage_file() {
        Some(path) => Ok(path),
        None => std::env::current_exe(),
    }
}

impl InstallTarget {
    /// How this launcher was started. Inside an AppImage `current_exe()` is in a temporary mount,
    /// so the file to replace and restart is the one `$APPIMAGE` names (Linux only, and only
    /// while it exists).
    pub fn detect() -> Self {
        Self::select(managed_by_flatpak(), appimage_file())
    }

    fn select(flatpak: bool, appimage: Option<PathBuf>) -> Self {
        match (flatpak, appimage) {
            (true, _) => Self::Flatpak,
            (false, Some(path)) => Self::AppImage(path),
            (false, None) => Self::Binary,
        }
    }

    /// The release asset this target updates from.
    fn asset_name(&self) -> &'static str {
        match self {
            Self::AppImage(_) => APPIMAGE_ASSET,
            Self::Binary | Self::Flatpak => PLATFORM_ASSET,
        }
    }
}

const REQUIRED_MARKER: &str = "<!-- arctic:required -->";
const MIN_SUPPORTED_PREFIX: &str = "<!-- arctic:min-supported=";
const RELEASES_PER_PAGE: u32 = 20;
const CHUNK: usize = 64 * 1024;

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum UpdateChannel {
    #[default]
    Stable,
    Beta,
    /// Internal test builds from the Arctic server (only for accounts with the tester role),
    /// plus the stable releases.
    Internal,
}

/// Unknown names (a newer launcher's channel, a typo) read as `Stable`, so the settings still load.
impl<'de> Deserialize<'de> for UpdateChannel {
    fn deserialize<D: serde::Deserializer<'de>>(d: D) -> std::result::Result<Self, D::Error> {
        Ok(match String::deserialize(d)?.as_str() {
            "beta" => Self::Beta,
            "internal" => Self::Internal,
            _ => Self::Stable,
        })
    }
}

/// Whether this executable is an internal test build (`X.Y.Z-int.N`).
pub fn is_internal_build() -> bool {
    is_internal_version(APP_VERSION)
}

fn is_internal_version(version: &str) -> bool {
    semver::Version::parse(version).is_ok_and(|v| v.pre.as_str().split('.').next() == Some("int"))
}

#[derive(Debug, Clone, PartialEq)]
pub struct UpdateInfo {
    pub version: semver::Version,
    pub required: bool,
    pub notes: String,
    pub page_url: String,
    pub asset_url: String,
    pub asset_size: u64,
    /// Lowercase hex SHA-256 of the asset.
    pub sha256: String,
    /// Optional binary delta patch URL (`.from-v<current>.patch`) for tiny updates.
    pub patch_url: Option<String>,
    pub patch_size: u64,
    /// An internal test build (from the Arctic server, not GitHub); no release page.
    pub internal: bool,
}

#[derive(Debug, Deserialize)]
struct Release {
    tag_name: String,
    #[serde(default)]
    body: Option<String>,
    prerelease: bool,
    draft: bool,
    html_url: String,
    assets: Vec<Asset>,
}

#[derive(Debug, Deserialize)]
struct Asset {
    name: String,
    browser_download_url: String,
    size: u64,
    digest: Option<String>,
}

/// Check the public releases for the newest applicable release. `Ok(None)` = up to date.
/// `Internal` here means the stable releases only; [`check_internal`] adds the internal builds.
pub fn check(channel: UpdateChannel) -> Result<Option<UpdateInfo>> {
    if managed_by_flatpak() || PERSONAL_BUILD {
        return Ok(None);
    }
    let releases = releases::fetch(GITHUB_REPO, RELEASES_PER_PAGE)?;
    let current = semver::Version::parse(APP_VERSION).map_err(|e| Error::Other(e.to_string()))?;
    Ok(pick_update(
        &releases,
        channel,
        &current,
        InstallTarget::detect().asset_name(),
    ))
}

/// The internal channel: the newest of the internal build (`internal` asks the server and gives
/// back its base URL with the reply) and the stable releases. When the internal check fails or the
/// account has no access, this is just the stable check; nothing about it is shown.
pub fn check_internal(
    internal: impl FnOnce() -> Result<(String, internal::InternalReply)>,
) -> Result<Option<UpdateInfo>> {
    if managed_by_flatpak() || PERSONAL_BUILD {
        return Ok(None);
    }
    // Internal builds are plain binaries only: an AppImage follows the stable releases.
    if matches!(InstallTarget::detect(), InstallTarget::AppImage(_)) {
        return check(UpdateChannel::Stable);
    }
    let current = semver::Version::parse(APP_VERSION).map_err(|e| Error::Other(e.to_string()))?;
    let reply = internal();
    internal::choose(reply, check(UpdateChannel::Stable), &current)
}

/// After an update to an internal build: its notes as the server gave them, if they were kept.
pub fn internal_notes(dirs: &DataDirs) -> Option<ReleaseNotes> {
    if !is_internal_build() {
        return None;
    }
    internal::saved_notes(dirs, APP_VERSION).map(|text| notes::parse(&text))
}

/// What changed since `since` (the version that ran before an update), up to this version:
/// every release in between, newest first. Pre-releases count only on the beta channel.
pub fn notes_since(channel: UpdateChannel, since: &str) -> Result<ReleaseNotes> {
    let releases = releases::fetch(GITHUB_REPO, RELEASES_PER_PAGE)?;
    let current = semver::Version::parse(APP_VERSION).map_err(|e| Error::Other(e.to_string()))?;
    let since = parse_tag(since);
    Ok(collect_notes(&releases, channel, since.as_ref(), &current))
}

fn collect_notes(
    releases: &[Release],
    channel: UpdateChannel,
    since: Option<&semver::Version>,
    current: &semver::Version,
) -> ReleaseNotes {
    let mut in_range: Vec<(semver::Version, &Release)> = releases
        .iter()
        .filter(|r| !r.draft && (channel == UpdateChannel::Beta || !r.prerelease))
        .filter_map(|r| parse_tag(&r.tag_name).map(|v| (v, r)))
        .filter(|(v, _)| v <= current && since.is_none_or(|s| v > s))
        .collect();
    in_range.sort_by(|a, b| b.0.cmp(&a.0));
    // Without a known previous version, only this one's notes.
    if since.is_none() {
        in_range.truncate(1);
    }
    let mut notes = ReleaseNotes::default();
    for (_, release) in in_range {
        notes.append(notes::parse(release.body.as_deref().unwrap_or_default()));
    }
    notes
}

fn pick_update(
    releases: &[Release],
    channel: UpdateChannel,
    current: &semver::Version,
    asset_name: &str,
) -> Option<UpdateInfo> {
    let eligible = releases
        .iter()
        .filter(|r| !r.draft && (channel == UpdateChannel::Beta || !r.prerelease))
        .filter_map(|r| parse_tag(&r.tag_name).map(|v| (v, r)))
        .filter(|(v, _)| v > current);
    let (version, release) = eligible.max_by(|a, b| a.0.cmp(&b.0))?;
    let notes = release.body.clone().unwrap_or_default();
    let Some(asset) = release.assets.iter().find(|a| a.name == asset_name) else {
        // The AppImage didn't exist before it was added to the releases. Offer the update but
        // with nothing to download, so applying it says why instead of looking up to date.
        // The plain binary stays as before: no asset, no update.
        if asset_name != APPIMAGE_ASSET {
            return None;
        }
        return Some(UpdateInfo {
            required: is_required(&notes, current),
            version,
            notes,
            page_url: release.html_url.clone(),
            asset_url: String::new(),
            asset_size: 0,
            sha256: String::new(),
            patch_url: None,
            patch_size: 0,
            internal: false,
        });
    };
    let sha256 = asset
        .digest
        .as_deref()?
        .strip_prefix("sha256:")?
        .to_lowercase();
    let patch_name = format!("{asset_name}.from-v{current}.patch");
    let patch = release.assets.iter().find(|a| a.name == patch_name);
    Some(UpdateInfo {
        required: is_required(&notes, current),
        version,
        notes,
        page_url: release.html_url.clone(),
        asset_url: asset.browser_download_url.clone(),
        asset_size: asset.size,
        sha256,
        patch_url: patch.map(|a| a.browser_download_url.clone()),
        patch_size: patch.map_or(0, |a| a.size),
        internal: false,
    })
}

fn parse_tag(tag: &str) -> Option<semver::Version> {
    semver::Version::parse(tag.trim_start_matches('v')).ok()
}

fn is_required(notes: &str, current: &semver::Version) -> bool {
    let min_supported = notes
        .split(MIN_SUPPORTED_PREFIX)
        .nth(1)
        .and_then(|rest| rest.split("-->").next())
        .and_then(|v| parse_tag(v.trim()));
    notes.contains(REQUIRED_MARKER) || min_supported.is_some_and(|min| current < &min)
}

/// Counter that keeps staging names unique across retries inside one process.
static STAGE_SEQ: AtomicU64 = AtomicU64::new(0);

const STAGE_PREFIX: &str = ".arctic-launcher-";

/// A fresh `.arctic-launcher-{version}-{pid}-{seq}.tmp` path in `dir`. Retries never reuse a name,
/// so a file an earlier attempt left locked (antivirus, read-only) can't block the next one.
fn staging_path(dir: &Path, version: &semver::Version) -> PathBuf {
    let seq = STAGE_SEQ.fetch_add(1, Ordering::Relaxed);
    dir.join(format!(
        "{STAGE_PREFIX}{version}-{}-{seq}.tmp",
        std::process::id()
    ))
}

/// Download into `path`, then swap it in. The file's extension doesn't matter to self-replace: it
/// copies the source next to the running exe and renames that copy over the exe.
fn stage_and_install(path: &Path, info: &UpdateInfo, progress: Progress) -> Result<()> {
    let patched = match info.patch_url.as_deref() {
        Some(url) => match try_apply_delta(url, info.patch_size, path, info, progress) {
            Ok(()) => true,
            Err(e) => {
                log::warn!("delta update failed ({e}), falling back to full download");
                let _ = fs::remove_file(path);
                false
            }
        },
        None => false,
    };
    if !patched {
        download_file_verified(
            &info.asset_url,
            info.asset_size,
            &info.sha256,
            path,
            "Downloading update",
            progress,
        )
        .map_err(|e| permission_hint(e, info))?;
    }
    self_replace::self_replace(path).map_err(|e| install_error(e, info))
}

fn try_apply_delta(
    patch_url: &str,
    patch_size: u64,
    dest: &Path,
    info: &UpdateInfo,
    progress: Progress,
) -> Result<()> {
    let current_exe = launcher_exe().map_err(|e| Error::Other(e.to_string()))?;
    let old_bytes = fs::read(&current_exe).at(&current_exe)?;
    let mut resp = agent()
        .get(patch_url)
        .config()
        .timeout_recv_body(Some(body_timeout(Some(patch_size.max(1024 * 1024)))))
        .build()
        .call()?;
    let mut reader = resp.body_mut().as_reader();
    let mut patch_bytes = Vec::with_capacity(patch_size as usize);
    let mut buf = vec![0u8; CHUNK];
    let mut last_tick = std::time::Instant::now() - Duration::from_millis(100);
    loop {
        let n = reader.read(&mut buf).at(dest)?;
        if n == 0 {
            break;
        }
        patch_bytes.extend_from_slice(&buf[..n]);
        if last_tick.elapsed() >= Duration::from_millis(60) {
            last_tick = std::time::Instant::now();
            progress(ProgressInfo {
                stage: "Downloading delta update",
                done: 0,
                total: 1,
                bytes_done: patch_bytes.len() as u64,
                bytes_total: patch_size,
            });
        }
    }
    progress(ProgressInfo {
        stage: "Applying update patch",
        done: 0,
        total: 1,
        bytes_done: patch_bytes.len() as u64,
        bytes_total: patch_size,
    });
    let new_bytes = delta::apply(&old_bytes, &patch_bytes)
        .map_err(|e| Error::Other(format!("delta patch apply: {e}")))?;
    let actual = hex::encode(Sha256::digest(&new_bytes));
    if actual != info.sha256 {
        return Err(Error::Checksum(PLATFORM_ASSET.into()));
    }
    let mut file = fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(dest)
        .at(dest)?;
    std::io::Write::write_all(&mut file, &new_bytes).at(dest)?;
    Ok(())
}

/// Download a file (using 4 parallel HTTP Range streams when >= 4 MiB and supported, otherwise
/// buffered single stream), verify its SHA-256, and write atomically to `path`.
pub(crate) fn download_file_verified(
    url: &str,
    total_size: u64,
    expected_sha256: &str,
    path: &Path,
    stage: &'static str,
    progress: Progress,
) -> Result<()> {
    const PARALLEL_MIN: u64 = 4 * 1024 * 1024;
    const STREAMS: u64 = 4;

    if total_size >= PARALLEL_MIN {
        if let Ok(()) = download_parallel(url, total_size, expected_sha256, path, stage, STREAMS, progress) {
            return Ok(());
        }
        let _ = fs::remove_file(path);
    }

    let mut resp = agent()
        .get(url)
        .config()
        .timeout_recv_body(Some(body_timeout(Some(total_size))))
        .build()
        .call()?;
    let mut file = std::io::BufWriter::with_capacity(
        256 * 1024,
        fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(path)
            .at(path)?,
    );
    let mut reader = resp.body_mut().as_reader();
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; 256 * 1024];
    let mut done = 0u64;
    let mut last_tick = std::time::Instant::now() - Duration::from_millis(100);
    loop {
        let n = reader.read(&mut buf).at(path)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
        file.write_all(&buf[..n]).at(path)?;
        done += n as u64;
        if last_tick.elapsed() >= Duration::from_millis(60) {
            last_tick = std::time::Instant::now();
            progress(ProgressInfo {
                stage,
                done: 0,
                total: 1,
                bytes_done: done,
                bytes_total: total_size,
            });
        }
    }
    file.flush().at(path)?;
    drop(file);
    progress(ProgressInfo {
        stage,
        done: 1,
        total: 1,
        bytes_done: done,
        bytes_total: total_size,
    });
    if !expected_sha256.is_empty() && hex::encode(hasher.finalize()) != expected_sha256 {
        let _ = fs::remove_file(path);
        return Err(Error::Checksum(
            path.file_name()
                .and_then(|n| n.to_str())
                .unwrap_or("download")
                .into(),
        ));
    }
    Ok(())
}

fn download_parallel(
    url: &str,
    total_size: u64,
    expected_sha256: &str,
    path: &Path,
    stage: &'static str,
    streams: u64,
    progress: Progress,
) -> Result<()> {
    let chunk = total_size.div_ceil(streams);
    let done = std::sync::Arc::new(AtomicU64::new(0));
    let last_ms = std::sync::Arc::new(AtomicU64::new(0));
    let start_instant = std::time::Instant::now();
    let mut ranges = Vec::new();
    let mut off = 0u64;
    while off < total_size {
        let end = (off + chunk - 1).min(total_size - 1);
        ranges.push((off, end));
        off = end + 1;
    }

    let parts: std::result::Result<Vec<Vec<u8>>, Error> = std::thread::scope(|s| {
        let handles: Vec<_> = ranges
            .into_iter()
            .map(|(lo, hi)| {
                let done = done.clone();
                let last_ms = last_ms.clone();
                s.spawn(move || -> Result<Vec<u8>> {
                    let expected = (hi - lo + 1) as usize;
                    let mut resp = agent()
                        .get(url)
                        .header("Range", &format!("bytes={lo}-{hi}"))
                        .config()
                        .timeout_recv_body(Some(body_timeout(Some(expected as u64))))
                        .build()
                        .call()?;
                    if resp.status().as_u16() != 206 {
                        return Err(Error::Other("server did not honor Range request".into()));
                    }
                    let mut reader = resp.body_mut().as_reader();
                    let mut out = Vec::with_capacity(expected);
                    let mut buf = vec![0u8; 128 * 1024];
                    loop {
                        let n = reader.read(&mut buf).map_err(|e| Error::Other(e.to_string()))?;
                        if n == 0 {
                            break;
                        }
                        out.extend_from_slice(&buf[..n]);
                        let total_done = done.fetch_add(n as u64, Ordering::Relaxed) + n as u64;
                        let now_ms = start_instant.elapsed().as_millis() as u64;
                        let prev = last_ms.load(Ordering::Relaxed);
                        if now_ms.saturating_sub(prev) >= 60
                            && last_ms
                                .compare_exchange(prev, now_ms, Ordering::Relaxed, Ordering::Relaxed)
                                .is_ok()
                        {
                            progress(ProgressInfo {
                                stage,
                                done: 0,
                                total: 1,
                                bytes_done: total_done,
                                bytes_total: total_size,
                            });
                        }
                    }
                    if out.len() != expected {
                        return Err(Error::Other(format!(
                            "short range read: {} != {expected}",
                            out.len()
                        )));
                    }
                    Ok(out)
                })
            })
            .collect();
        let mut results = Vec::with_capacity(handles.len());
        for h in handles {
            results.push(
                h.join()
                    .map_err(|_| Error::Other("download worker panicked".into()))??,
            );
        }
        Ok(results)
    });
    let parts = parts?;
    let mut file = std::io::BufWriter::with_capacity(
        256 * 1024,
        fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(path)
            .at(path)?,
    );
    let mut hasher = Sha256::new();
    for part in &parts {
        hasher.update(part);
        file.write_all(part).at(path)?;
    }
    file.flush().at(path)?;
    drop(file);
    progress(ProgressInfo {
        stage,
        done: 1,
        total: 1,
        bytes_done: total_size,
        bytes_total: total_size,
    });
    if !expected_sha256.is_empty() && hex::encode(hasher.finalize()) != expected_sha256 {
        let _ = fs::remove_file(path);
        return Err(Error::Checksum(
            path.file_name()
                .and_then(|n| n.to_str())
                .unwrap_or("download")
                .into(),
        ));
    }
    Ok(())
}

/// Run `stage` (which writes `path`), then remove `path` whatever the outcome. The result of
/// `stage` is returned unchanged.
fn with_staging<T>(path: &Path, stage: impl FnOnce() -> Result<T>) -> Result<T> {
    let result = stage();
    let _ = fs::remove_file(path);
    result
}

/// An install (self-replace) failure. The denied file is usually the launcher's own exe or install
/// folder, not the staging file, so the staging path is left out of the message.
fn install_error(e: std::io::Error, info: &UpdateInfo) -> Error {
    if e.kind() == std::io::ErrorKind::PermissionDenied {
        let folder = std::env::current_exe()
            .ok()
            .and_then(|exe| exe.parent().map(|p| p.display().to_string()))
            .unwrap_or_else(|| "the launcher's install folder".into());
        Error::Other(format!(
            "could not install update: {e}. {} Check that the launcher's install folder \
             ({folder}) is writable, or download version {} manually from {}.",
            AV_HINT,
            info.version,
            release_page(info)
        ))
    } else {
        Error::Other(format!("could not install update: {e}"))
    }
}

const AV_HINT: &str =
    "Antivirus or Windows Defender (or Controlled Folder Access) may be blocking the update.";

fn release_page(info: &UpdateInfo) -> &str {
    if info.page_url.is_empty() {
        "the release page"
    } else {
        info.page_url.as_str()
    }
}

/// An access-denied I/O error with the path and text kept and a hint on what to try. Every other
/// error comes back unchanged.
fn permission_hint(err: Error, info: &UpdateInfo) -> Error {
    match &err {
        Error::Io { source, .. } if source.kind() == std::io::ErrorKind::PermissionDenied => {
            Error::Other(format!(
                "{err}. {AV_HINT} Check that the folder is writable, or download version {} \
                 manually from {}.",
                info.version,
                release_page(info)
            ))
        }
        _ => err,
    }
}

/// Leftovers younger than this are left alone: they may belong to an update that is still running
/// (another launcher process, or an overlapping attempt in this one).
const STALE_AFTER: Duration = Duration::from_secs(60 * 60);

/// Best-effort removal of what earlier update attempts left in `dir`: staging `.tmp` files and
/// `arctic-launcher-*.exe` from older versions of the updater. Only files last modified more than
/// `min_age` ago go (a file whose age can't be read stays), and `keep` is never touched. Locked
/// files and errors are ignored; anything else in the folder is left alone.
fn sweep_stale_updates(dir: &Path, keep: &Path, min_age: Duration) {
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let name = entry.file_name();
        let Some(name) = name.to_str() else { continue };
        let staged = name.starts_with(STAGE_PREFIX) && name.ends_with(".tmp");
        let old_exe = name.starts_with("arctic-launcher-") && name.ends_with(".exe");
        if !(staged || old_exe) || entry.path() == keep {
            continue;
        }
        let Ok(meta) = entry.metadata() else { continue };
        let old_enough = meta
            .modified()
            .ok()
            .and_then(|m| m.elapsed().ok())
            .is_some_and(|age| age >= min_age);
        if meta.is_file() && old_enough {
            let _ = fs::remove_file(entry.path());
        }
    }
}

/// Download, verify and swap in the new executable. Call `restart` afterwards.
pub fn download_and_apply(dirs: &DataDirs, info: &UpdateInfo, progress: Progress) -> Result<()> {
    let target = InstallTarget::detect();
    if target == InstallTarget::Flatpak {
        return Err(Error::Other(
            "Update Arctic Launcher through your Linux software manager.".into(),
        ));
    }
    if let InstallTarget::AppImage(appimage) = &target {
        return apply_appimage(dirs, info, appimage, progress);
    }
    let dir = dirs.cache().join("updates");
    fs::create_dir_all(&dir)
        .at(&dir)
        .map_err(|e| permission_hint(e, info))?;
    let path = staging_path(&dir, &info.version);
    sweep_stale_updates(&dir, &path, STALE_AFTER);
    // Never leave the staged copy behind, whatever happened.
    let result = with_staging(&path, || stage_and_install(&path, info, progress));
    sweep_stale_updates(&dir, &path, STALE_AFTER);
    result?;
    if info.internal {
        internal::save_notes(dirs, info);
    }
    Ok(())
}

/// The AppImage flavour of the update: the new file is written next to the old one (same file
/// system, so the swap is a rename) and only replaces it once its SHA-256 matched. A running
/// AppImage keeps its old file open, so replacing it under the running process is safe.
fn apply_appimage(
    dirs: &DataDirs,
    info: &UpdateInfo,
    appimage: &Path,
    progress: Progress,
) -> Result<()> {
    // An internal build is the plain binary; it must never overwrite an AppImage.
    if info.internal || info.asset_url.is_empty() {
        return Err(Error::Other(format!(
            "Version {} has no AppImage download, so the AppImage wasn't changed. \
             Get a newer AppImage from the release page, or switch to the plain Linux binary.",
            info.version
        )));
    }
    let name = appimage
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("arctic-launcher.AppImage");
    let dir = appimage.parent().unwrap_or_else(|| Path::new("."));
    let staged = dir.join(format!(".{name}.update-{}", std::process::id()));
    let _ = fs::remove_file(&staged); // a leftover of a crashed run with the same pid
    let result = download_appimage(info, appimage, &staged, progress)
        .and_then(|()| fs::rename(&staged, appimage).at(appimage));
    if result.is_err() {
        let _ = fs::remove_file(&staged);
    }
    result?;
    if info.internal {
        internal::save_notes(dirs, info);
    }
    Ok(())
}

fn download_appimage(
    info: &UpdateInfo,
    appimage: &Path,
    staged: &Path,
    progress: Progress,
) -> Result<()> {
    download_file_verified(
        &info.asset_url,
        info.asset_size,
        &info.sha256,
        staged,
        "Downloading update",
        progress,
    )?;
    #[cfg(not(unix))]
    let _ = appimage;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        // Keep the old file's mode, and always executable.
        let mode =
            fs::metadata(appimage).map_or(0o755, |m| m.permissions().mode() & 0o7777) | 0o755;
        fs::set_permissions(staged, fs::Permissions::from_mode(mode)).at(staged)?;
    }
    Ok(())
}

/// Write the download to `path`, hashing it on the way; a SHA-256 other than `info.sha256` deletes
/// the file and fails.
#[cfg(test)]
fn save_verified(
    reader: &mut impl Read,
    path: &Path,
    info: &UpdateInfo,
    progress: Progress,
) -> Result<()> {
    // `create_new`: an existing file is never truncated or overwritten.
    let mut file = fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(path)
        .at(path)?;
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; CHUNK];
    let mut done = 0u64;
    loop {
        let n = reader.read(&mut buf).at(path)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
        file.write_all(&buf[..n]).at(path)?;
        done += n as u64;
        progress(ProgressInfo {
            stage: "Downloading update",
            done: 0,
            total: 1,
            bytes_done: done,
            bytes_total: info.asset_size,
        });
    }
    drop(file);

    if hex::encode(hasher.finalize()) != info.sha256 {
        let _ = fs::remove_file(path);
        return Err(Error::Checksum(PLATFORM_ASSET.into()));
    }
    Ok(())
}

/// The hidden copies of the launcher that a cut-short update leaves beside the executable
/// (`.<name>.<random>.exe`, made by the self-replace step), removed. How many went.
pub fn remove_update_leftovers() -> usize {
    std::env::current_exe().map_or(0, |exe| remove_leftovers_beside(&exe))
}

fn remove_leftovers_beside(exe: &Path) -> usize {
    let (Some(dir), Some(stem)) = (exe.parent(), exe.file_stem().and_then(|s| s.to_str())) else {
        return 0;
    };
    let prefix = format!(".{stem}.");
    let Ok(entries) = fs::read_dir(dir) else {
        return 0;
    };
    entries
        .flatten()
        .filter(|entry| {
            entry.path() != exe
                && entry
                    .file_name()
                    .to_str()
                    .is_some_and(|name| name.starts_with(&prefix))
                && entry.file_type().is_ok_and(|kind| kind.is_file())
        })
        // One still running (the helper of an update in progress) can't be deleted: it stays.
        .filter(|entry| fs::remove_file(entry.path()).is_ok())
        .count()
}

/// Start the (new) executable and let the caller exit. `--replace` tells it
/// to take over instead of handing off to this still-running process.
pub fn restart() -> Result<()> {
    restart_with(&[])
}

/// [`restart`], passing the new executable these arguments too.
pub fn restart_with(args: &[&str]) -> Result<()> {
    // An AppImage restarts through its own file, not the copy unpacked in its temporary mount.
    let exe = launcher_exe().map_err(|e| Error::Other(e.to_string()))?;
    Command::new(&exe)
        .arg("--replace")
        .args(args)
        .spawn()
        .at(&exe)?;
    Ok(())
}

#[cfg(test)]
mod tests {
    #[test]
    fn leftovers_of_a_cut_short_update_are_removed() {
        let dir = tempfile::tempdir().unwrap();
        let exe = dir.path().join("arctic-launcher-windows-x64.exe");
        std::fs::write(&exe, b"launcher").unwrap();
        std::fs::write(
            dir.path()
                .join(".arctic-launcher-windows-x64.arxohzxbnayhtyyv.exe"),
            b"old",
        )
        .unwrap();
        std::fs::write(
            dir.path()
                .join(".arctic-launcher-windows-x64.jhbacjhgszkeqflbk.exe"),
            b"old",
        )
        .unwrap();
        std::fs::write(dir.path().join(".other-program.abc.exe"), b"theirs").unwrap();
        std::fs::write(dir.path().join("notes.txt"), b"mine").unwrap();
        assert_eq!(super::remove_leftovers_beside(&exe), 2);
        assert!(exe.exists());
        assert!(dir.path().join(".other-program.abc.exe").exists());
        assert!(dir.path().join("notes.txt").exists());
        assert_eq!(super::remove_leftovers_beside(&exe), 0);
    }

    use super::*;

    fn release(tag: &str, prerelease: bool, body: &str, digest: Option<&str>) -> Release {
        Release {
            tag_name: tag.into(),
            body: Some(body.into()),
            prerelease,
            draft: false,
            html_url: format!("https://example/{tag}"),
            assets: vec![Asset {
                name: PLATFORM_ASSET.into(),
                browser_download_url: "u".into(),
                size: 10,
                digest: digest.map(str::to_owned),
            }],
        }
    }

    fn v(s: &str) -> semver::Version {
        semver::Version::parse(s).unwrap()
    }

    #[test]
    fn stable_skips_prereleases() {
        let rs = [
            release("v0.3.0-beta.1", true, "", Some("sha256:AB")),
            release("v0.2.0", false, "", Some("sha256:AB")),
        ];
        let stable = pick_update(&rs, UpdateChannel::Stable, &v("0.1.0"), PLATFORM_ASSET).unwrap();
        assert_eq!(stable.version, v("0.2.0"));
        assert_eq!(stable.sha256, "ab");
        let beta = pick_update(&rs, UpdateChannel::Beta, &v("0.1.0"), PLATFORM_ASSET).unwrap();
        assert_eq!(beta.version, v("0.3.0-beta.1"));
    }

    #[test]
    fn proxy_listing_supplies_update_and_notes() {
        let asset_url =
            format!("https://github.com/{GITHUB_REPO}/releases/download/v0.8.0/{PLATFORM_ASSET}");
        let digest = "ab".repeat(32);
        let body = serde_json::json!([{
            "tag_name": "v0.8.0",
            "body": "### Fixed\n- Update checks",
            "prerelease": false,
            "draft": false,
            "html_url": format!("https://github.com/{GITHUB_REPO}/releases/tag/v0.8.0"),
            "assets": [{
                "name": PLATFORM_ASSET,
                "browser_download_url": asset_url,
                "size": 123,
                "digest": format!("sha256:{digest}")
            }]
        }]);
        let releases =
            releases::tests::proxy_listing(GITHUB_REPO, RELEASES_PER_PAGE, &body.to_string());
        let update = pick_update(
            &releases,
            UpdateChannel::Stable,
            &v("0.7.0"),
            PLATFORM_ASSET,
        )
        .unwrap();
        assert_eq!(update.version, v("0.8.0"));
        assert_eq!(update.asset_url, asset_url);
        assert_eq!(update.sha256, digest);
        let notes = collect_notes(
            &releases,
            UpdateChannel::Stable,
            Some(&v("0.7.0")),
            &v("0.8.0"),
        );
        assert_eq!(
            notes.fixed,
            [notes::NoteLine::Bullet("Update checks".into())]
        );
    }

    #[test]
    fn up_to_date_or_missing_digest_yields_none() {
        let rs = [release("v0.1.0", false, "", Some("sha256:ab"))];
        assert!(pick_update(&rs, UpdateChannel::Stable, &v("0.1.0"), PLATFORM_ASSET).is_none());
        let rs = [release("v0.2.0", false, "", None)];
        assert!(pick_update(&rs, UpdateChannel::Stable, &v("0.1.0"), PLATFORM_ASSET).is_none());
    }

    #[test]
    fn notes_cover_versions_after_the_previous_one() {
        let rs = [
            release(
                "v0.4.0",
                false,
                "### Fixed
- future",
                Some("sha256:ab"),
            ),
            release(
                "v0.3.4",
                false,
                "### Fixed
- four",
                Some("sha256:ab"),
            ),
            release(
                "v0.3.4-beta.1",
                true,
                "### Fixed
- beta",
                Some("sha256:ab"),
            ),
            release(
                "v0.3.3",
                false,
                "### Emotes
- three",
                Some("sha256:ab"),
            ),
            release(
                "v0.3.2",
                false,
                "### Fixed
- two",
                Some("sha256:ab"),
            ),
        ];
        let notes = collect_notes(&rs, UpdateChannel::Stable, Some(&v("0.3.2")), &v("0.3.4"));
        assert_eq!(notes.fixed, vec![notes::NoteLine::Bullet("four".into())]);
        assert_eq!(notes.new.len(), 1);
        let only_current = collect_notes(&rs, UpdateChannel::Stable, None, &v("0.3.4"));
        assert!(only_current.new.is_empty());
        assert_eq!(only_current.fixed.len(), 1);
    }

    #[test]
    fn download_with_wrong_sha256_is_refused_and_deleted() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("update.exe");
        let data = b"new launcher";
        let mut info = UpdateInfo {
            version: v("0.7.2-int.15"),
            required: false,
            notes: String::new(),
            page_url: String::new(),
            asset_url: String::new(),
            asset_size: data.len() as u64,
            sha256: hex::encode(Sha256::digest(b"something else")),
            patch_url: None,
            patch_size: 0,
            internal: true,
        };
        let progress: &(dyn Fn(ProgressInfo) + Sync) = &|_| {};
        let err = save_verified(&mut &data[..], &path, &info, progress).unwrap_err();
        assert!(matches!(err, Error::Checksum(_)));
        assert!(!path.exists());
        info.sha256 = hex::encode(Sha256::digest(data));
        save_verified(&mut &data[..], &path, &info, progress).unwrap();
        assert_eq!(std::fs::read(&path).unwrap(), data);
    }

    fn test_info(data: &[u8], sha_of: &[u8]) -> UpdateInfo {
        UpdateInfo {
            version: v("0.7.2"),
            required: false,
            notes: String::new(),
            page_url: "https://example.invalid/release".into(),
            asset_url: String::new(),
            asset_size: data.len() as u64,
            sha256: hex::encode(Sha256::digest(sha_of)),
            patch_url: None,
            patch_size: 0,
            internal: false,
        }
    }

    #[test]
    fn staging_names_are_unique_per_attempt() {
        let dir = Path::new("updates");
        let a = staging_path(dir, &v("0.7.2"));
        let b = staging_path(dir, &v("0.7.2"));
        assert_ne!(a, b);
        let name = a.file_name().unwrap().to_str().unwrap();
        assert!(name.starts_with(".arctic-launcher-0.7.2-") && name.ends_with(".tmp"));
    }

    #[test]
    fn staging_never_overwrites_an_existing_file() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("x.tmp");
        std::fs::write(&path, b"locked by antivirus").unwrap();
        let data = b"new";
        let progress: &(dyn Fn(ProgressInfo) + Sync) = &|_| {};
        let info = test_info(data, data);
        assert!(save_verified(&mut &data[..], &path, &info, progress).is_err());
        assert_eq!(std::fs::read(&path).unwrap(), b"locked by antivirus");
    }

    #[test]
    fn staged_file_is_removed_after_failed_download() {
        let dir = tempfile::tempdir().unwrap();
        let path = staging_path(dir.path(), &v("0.7.2"));
        let data = b"new launcher";
        let info = test_info(data, b"other");
        let progress: &(dyn Fn(ProgressInfo) + Sync) = &|_| {};
        let err = save_verified(&mut &data[..], &path, &info, progress).unwrap_err();
        assert!(matches!(err, Error::Checksum(_)));
        assert!(!path.exists());
    }

    #[test]
    fn with_staging_removes_the_file_when_the_read_fails() {
        struct Broken;
        impl Read for Broken {
            fn read(&mut self, _: &mut [u8]) -> std::io::Result<usize> {
                Err(std::io::Error::other("connection reset"))
            }
        }
        let dir = tempfile::tempdir().unwrap();
        let path = staging_path(dir.path(), &v("0.7.2"));
        let err = with_staging(&path, || -> Result<()> {
            std::fs::write(&path, b"partial").unwrap();
            Broken
                .read(&mut [0u8; 4])
                .map_err(|e| Error::io(&path, e))?;
            Ok(())
        })
        .unwrap_err();
        assert!(err.to_string().contains("connection reset"));
        assert!(!path.exists());
    }

    #[test]
    fn with_staging_removes_the_file_when_the_checksum_fails() {
        let dir = tempfile::tempdir().unwrap();
        let path = staging_path(dir.path(), &v("0.7.2"));
        let err = with_staging(&path, || -> Result<()> {
            std::fs::write(&path, b"complete").unwrap();
            Err(Error::Checksum("mismatch".into()))
        })
        .unwrap_err();
        assert!(matches!(err, Error::Checksum(_)));
        assert!(!path.exists());
        let ok = with_staging(&path, || Ok(7)).unwrap();
        assert_eq!(ok, 7);
    }

    #[test]
    fn sweep_removes_only_stale_update_files() {
        let dir = tempfile::tempdir().unwrap();
        let stale = [
            ".arctic-launcher-0.7.1-12-0.tmp",
            "arctic-launcher-0.7.0.exe",
        ];
        let keep = [
            "notes.txt",
            "other.tmp",
            "arctic-launcher-0.7.0.zip",
            "a.exe",
        ];
        for n in stale.iter().chain(&keep) {
            std::fs::write(dir.path().join(n), b"x").unwrap();
        }
        std::fs::create_dir(dir.path().join("arctic-launcher-dir.exe")).unwrap();
        let none = dir.path().join("none");
        // Fresh files belong to a possibly running update and stay.
        sweep_stale_updates(dir.path(), &none, STALE_AFTER);
        for n in stale {
            assert!(dir.path().join(n).exists(), "{n} is too young to go");
        }
        // The current attempt's own file stays even when it is old enough.
        let own = dir.path().join(stale[0]);
        sweep_stale_updates(dir.path(), &own, Duration::ZERO);
        assert!(own.exists());
        sweep_stale_updates(dir.path(), &none, Duration::ZERO);
        for n in stale {
            assert!(!dir.path().join(n).exists(), "{n} should be gone");
        }
        for n in keep {
            assert!(dir.path().join(n).exists(), "{n} should stay");
        }
        assert!(dir.path().join("arctic-launcher-dir.exe").is_dir());
        // A missing folder is not an error.
        sweep_stale_updates(&dir.path().join("missing"), &none, Duration::ZERO);
    }

    #[test]
    fn permission_denied_gets_a_hint_and_others_do_not() {
        let info = test_info(b"", b"");
        let denied = Error::io(
            "C:\\cache\\a.tmp",
            std::io::Error::from(std::io::ErrorKind::PermissionDenied),
        );
        let text = permission_hint(denied, &info).to_string();
        assert!(text.contains("a.tmp"));
        assert!(text.contains("Defender"));
        assert!(text.contains("https://example.invalid/release"));

        let other = Error::io("a.tmp", std::io::Error::from(std::io::ErrorKind::NotFound));
        let before = other.to_string();
        assert_eq!(permission_hint(other, &info).to_string(), before);
        let checksum = permission_hint(Error::Checksum("x".into()), &info);
        assert!(matches!(checksum, Error::Checksum(_)));

        let denied = std::io::Error::from(std::io::ErrorKind::PermissionDenied);
        let text = install_error(denied, &info).to_string();
        assert!(text.contains("install folder") && text.contains("Defender"));
        assert!(text.contains("https://example.invalid/release"));
        let busy = std::io::Error::other("busy");
        assert_eq!(
            install_error(busy, &info).to_string(),
            "could not install update: busy"
        );
    }

    #[test]
    fn channel_names_on_disk() {
        for (json, channel) in [
            ("\"stable\"", UpdateChannel::Stable),
            ("\"beta\"", UpdateChannel::Beta),
            ("\"internal\"", UpdateChannel::Internal),
            ("\"nightly\"", UpdateChannel::Stable),
        ] {
            assert_eq!(
                serde_json::from_str::<UpdateChannel>(json).unwrap(),
                channel
            );
        }
        assert_eq!(
            serde_json::to_string(&UpdateChannel::Internal).unwrap(),
            "\"internal\""
        );
        // The internal channel only adds to the stable releases on GitHub.
        let rs = [
            release("v0.3.0-beta.1", true, "", Some("sha256:ab")),
            release("v0.2.0", false, "", Some("sha256:ab")),
        ];
        let internal =
            pick_update(&rs, UpdateChannel::Internal, &v("0.1.0"), PLATFORM_ASSET).unwrap();
        assert_eq!(internal.version, v("0.2.0"));
    }

    #[test]
    fn install_target_selection() {
        let image = || Some(PathBuf::from("/home/u/Arctic.AppImage"));
        assert_eq!(InstallTarget::select(false, None), InstallTarget::Binary);
        assert_eq!(
            InstallTarget::select(false, image()),
            InstallTarget::AppImage("/home/u/Arctic.AppImage".into())
        );
        // Flatpak wins, whatever else is set.
        assert_eq!(InstallTarget::select(true, None), InstallTarget::Flatpak);
        assert_eq!(InstallTarget::select(true, image()), InstallTarget::Flatpak);
        assert_eq!(InstallTarget::Binary.asset_name(), PLATFORM_ASSET);
        assert_eq!(InstallTarget::Flatpak.asset_name(), PLATFORM_ASSET);
        assert_eq!(
            InstallTarget::AppImage("x".into()).asset_name(),
            "arctic-launcher-linux-x64.AppImage"
        );
        #[cfg(not(any(windows, target_os = "macos")))]
        assert_eq!(PLATFORM_ASSET, "arctic-launcher-linux-x64");
    }

    #[test]
    fn appimage_picks_its_own_asset_and_never_the_plain_binary() {
        let plain = Asset {
            name: PLATFORM_ASSET.into(),
            browser_download_url: "plain".into(),
            size: 10,
            digest: Some("sha256:aa".into()),
        };
        let image = Asset {
            name: APPIMAGE_ASSET.into(),
            browser_download_url: "image".into(),
            size: 20,
            digest: Some("sha256:BB".into()),
        };
        let mut r = release("v0.2.0", false, "", Some("sha256:aa"));
        r.assets = vec![plain, image];
        let rs = [r];
        let got = pick_update(&rs, UpdateChannel::Stable, &v("0.1.0"), APPIMAGE_ASSET).unwrap();
        assert_eq!(
            (got.asset_url.as_str(), got.sha256.as_str()),
            ("image", "bb")
        );
        let got = pick_update(&rs, UpdateChannel::Stable, &v("0.1.0"), PLATFORM_ASSET).unwrap();
        assert_eq!(got.asset_url, "plain");

        // An older release without the AppImage: an update with nothing to download.
        let rs = [release("v0.2.0", false, "", Some("sha256:aa"))];
        let got = pick_update(&rs, UpdateChannel::Stable, &v("0.1.0"), APPIMAGE_ASSET).unwrap();
        assert!(got.asset_url.is_empty());
    }

    #[test]
    fn appimage_without_download_is_refused_untouched() {
        let dir = tempfile::tempdir().unwrap();
        let image = dir.path().join("Arctic.AppImage");
        std::fs::write(&image, b"old").unwrap();
        let dirs = DataDirs::new(dir.path().join("data"));
        let rs = [release("v0.2.0", false, "", Some("sha256:aa"))];
        let info = pick_update(&rs, UpdateChannel::Stable, &v("0.1.0"), APPIMAGE_ASSET).unwrap();
        let err = apply_appimage(&dirs, &info, &image, &|_| {}).unwrap_err();
        assert!(err.to_string().contains("no AppImage download"), "{err}");
        let mut internal = info;
        internal.asset_url = "https://example/plain".into();
        internal.internal = true;
        assert!(apply_appimage(&dirs, &internal, &image, &|_| {}).is_err());
        assert_eq!(std::fs::read(&image).unwrap(), b"old");
        assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 1);
    }

    #[test]
    fn required_markers() {
        assert!(is_required("fix <!-- arctic:required -->", &v("0.1.0")));
        assert!(is_required(
            "<!-- arctic:min-supported=0.2.0 -->",
            &v("0.1.5")
        ));
        assert!(!is_required(
            "<!-- arctic:min-supported=0.2.0 -->",
            &v("0.2.0")
        ));
        assert!(!is_required("just notes", &v("0.1.0")));
    }
}

#[cfg(test)]
mod release_build_tests {
    use super::is_release_version;

    #[test]
    fn release_versions_exclude_personal_and_local_versions() {
        for version in ["0.6.6", "0.6.0-beta.2", "0.6.0-rc.1", "0.7.2-int.15"] {
            assert!(is_release_version(version, false));
            assert!(!is_release_version(version, true));
        }
        for version in [
            "dev",
            "0.6.6-dev",
            "0.6.6-test.1",
            "0.6.6-personal",
            "0.6.6+local",
            "0.7.2-int.15+local",
        ] {
            assert!(!is_release_version(version, false));
        }
    }

    #[test]
    fn internal_versions_are_recognised() {
        assert!(super::is_internal_version("0.7.2-int.15"));
        for version in ["0.7.2", "0.7.2-beta.1", "0.7.2-interim", "dev"] {
            assert!(!super::is_internal_version(version));
        }
    }
}
