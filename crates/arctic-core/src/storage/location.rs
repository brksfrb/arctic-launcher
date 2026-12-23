//! Where the launcher keeps its files when the player picked a folder (Settings → Storage).
//!
//! The choice is one small file, `location.txt`, in the default data folder. It is read before
//! anything else, so everything (game files, Java, instances, accounts, settings) follows it.
//! Moving copies the folder's contents, points `location.txt` at the copy and leaves a note in
//! the new folder; the next start checks the copy against the old folder and only then removes
//! it (nothing in it is open by then). A move that fails removes nothing: the old folder is
//! whole and the partial copy is continued by the next try.

use std::collections::BTreeMap;
use std::fs;
use std::io;
use std::path::{Component, Path, PathBuf};
use std::time::{Duration, SystemTime};

use crate::error::IoContext;
use crate::{Error, Result};

/// In the default data folder: the folder the player picked instead.
pub const LOCATION_FILE: &str = "location.txt";
/// In the new folder after a move: the old folder, removed on the next start.
const CLEANUP_FILE: &str = "old-location.txt";
/// In the new folder while a move into it is unfinished: the folder it copies from. A retry of
/// the same move then continues instead of asking for an empty folder.
const MARKER_FILE: &str = "move-in-progress.txt";
/// Written by the running launcher (loopback port and token); never copied.
const PORT_FILE: &str = "launcher.port";
/// The launcher's own logs (the running one is open): copied if possible, never checked.
const LIVE_DIR: &str = "logs";
/// Tries at a file another program has open, and the wait between them.
const COPY_TRIES: u32 = 5;
const COPY_PAUSE: Duration = Duration::from_millis(400);
/// State files the launcher rewrites itself: after a move they may differ in size.
const TOP_STATE: &[&str] = &[
    "profiles.json",
    "msa.json",
    "settings.json",
    "accounts.json",
    "proxy.json",
];
/// The same, inside a profile folder (`profiles/<id>/`).
const PROFILE_STATE: &[&str] = &["settings.json", "accounts.json", "proxy.json"];
/// Not moved: downloads and thumbnails the launcher fetches again when needed.
const NOT_MOVED: &[&str] = &["cache"];
/// Modified times this close count as equal: FAT and exFAT keep two-second times.
const MTIME_SLACK: Duration = Duration::from_secs(2);
/// Tries at removing the old folder (a file can still be held briefly by the previous process).
const CLEANUP_TRIES: u32 = 5;
const CLEANUP_PAUSE: std::time::Duration = std::time::Duration::from_millis(800);

/// A Linux desktop document-portal path, which can become inaccessible across sessions.
pub fn is_document_portal_path(path: &Path) -> bool {
    if !cfg!(target_os = "linux") {
        return false;
    }
    let Ok(path) = path.strip_prefix("/run/user") else {
        return false;
    };
    let mut parts = path.components();
    matches!(parts.next(), Some(std::path::Component::Normal(uid))
        if uid.as_encoded_bytes().iter().all(u8::is_ascii_digit))
        && parts.next().is_some_and(|p| p.as_os_str() == "doc")
}

/// How the data folder was chosen.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RootSource {
    /// `ARCTIC_DATA_DIR`.
    Env(PathBuf),
    /// `portable.txt` next to the launcher: `data` beside it.
    Portable(PathBuf),
    /// Picked in Settings → Storage.
    Chosen(PathBuf),
    /// Picked, but not there now (an unplugged drive): the default folder is used meanwhile.
    ChosenMissing { chosen: PathBuf, using: PathBuf },
    /// The usual place.
    Default(PathBuf),
}

impl RootSource {
    /// The folder in use.
    pub fn root(&self) -> &Path {
        match self {
            Self::Env(p) | Self::Portable(p) | Self::Chosen(p) | Self::Default(p) => p,
            Self::ChosenMissing { using, .. } => using,
        }
    }

    /// Which of these it is, for a log (no path).
    pub fn kind(&self) -> &'static str {
        match self {
            Self::Env(_) => "set by ARCTIC_DATA_DIR",
            Self::Portable(_) => "portable",
            Self::Chosen(_) => "chosen in Settings",
            Self::ChosenMissing { .. } => {
                "the chosen folder is not available, using the default one"
            }
            Self::Default(_) => "default",
        }
    }

    /// The player can move it from the launcher (not with the env var or portable mode).
    pub fn movable(&self) -> bool {
        matches!(
            self,
            Self::Chosen(_) | Self::Default(_) | Self::ChosenMissing { .. }
        )
    }
}

/// The usual data folder (`%LOCALAPPDATA%\ArcticLauncher`, `~/.local/share/ArcticLauncher`,
/// `~/Library/Application Support/ArcticLauncher`).
pub fn default_root() -> Result<PathBuf> {
    dirs::data_local_dir()
        .map(|d| d.join(super::DIR_NAME))
        .ok_or_else(|| Error::Other("could not determine local app data directory".into()))
}

/// The folder `location.txt` points at, if any.
pub fn chosen(default: &Path) -> Option<PathBuf> {
    let text = fs::read_to_string(default.join(LOCATION_FILE)).ok()?;
    let path = PathBuf::from(text.trim());
    (path.is_absolute()).then_some(path)
}

/// Pick the data folder: `chosen` when it's there, otherwise the default (and say so).
pub(super) fn from_choice(default: PathBuf) -> RootSource {
    match chosen(&default) {
        Some(path) if path == default => RootSource::Default(default),
        Some(path) if path.is_dir() => RootSource::Chosen(path),
        Some(path) => RootSource::ChosenMissing {
            chosen: path,
            using: default,
        },
        None => RootSource::Default(default),
    }
}

/// Remember `folder` as the data folder (the default folder: forget the choice).
pub fn set_chosen(default: &Path, folder: &Path) -> Result<()> {
    let file = default.join(LOCATION_FILE);
    if folder == default {
        return match fs::remove_file(&file) {
            Err(e) if e.kind() != std::io::ErrorKind::NotFound => Err(Error::io(&file, e)),
            _ => Ok(()),
        };
    }
    fs::create_dir_all(default).at(default)?;
    fs::write(&file, folder.to_string_lossy().as_bytes()).at(&file)
}

/// What a folder offered as the new data folder holds.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Target {
    /// Nothing (or only our own `location.txt`): the files can be moved there.
    Empty,
    /// Arctic's files already (another copy, or a folder used before): use them as they are.
    ArcticData,
    /// A move into this folder was cut short ([`MARKER_FILE`]): it can be continued.
    Resumable,
    /// Other things: pick an empty folder or make one inside it.
    Other,
}

/// Look at `folder` before moving there. A folder with a move in progress is
/// [`Target::Resumable`] whatever its source; [`inspect_for`] checks the source too.
pub fn inspect(folder: &Path) -> Target {
    let Ok(entries) = fs::read_dir(folder) else {
        return Target::Empty;
    };
    let names: Vec<String> = entries
        .flatten()
        .map(|e| e.file_name().to_string_lossy().into_owned())
        .filter(|n| n != LOCATION_FILE)
        .collect();
    if names.is_empty() {
        Target::Empty
    } else if names.iter().any(|n| n == MARKER_FILE) {
        Target::Resumable
    } else if names.iter().any(|n| n == "profiles.json") {
        Target::ArcticData
    } else {
        Target::Other
    }
}

/// The folder an unfinished move into `folder` is copying from.
pub fn resume_source(folder: &Path) -> Option<PathBuf> {
    let text = fs::read_to_string(folder.join(MARKER_FILE)).ok()?;
    let path = PathBuf::from(text.trim());
    path.is_absolute().then_some(path)
}

/// [`inspect`] for a move of `from` into `folder`: an unfinished move from somewhere else
/// is not resumable (it holds another copy's files).
pub fn inspect_for(folder: &Path, from: &Path) -> Target {
    match inspect(folder) {
        Target::Resumable if resume_source(folder).is_none_or(|s| normal(&s) != normal(from)) => {
            Target::Other
        }
        target => target,
    }
}

/// Where Arctic's files go when the player picked `picked`: a drive or filesystem root, or a
/// folder that holds other things, gets an `ArcticLauncher` folder inside; an empty folder, a
/// folder with Arctic's files (or an unfinished move) is used as it is.
pub fn resolve_destination(picked: &Path) -> PathBuf {
    if picked.parent().is_none() {
        return picked.join(super::DIR_NAME);
    }
    match inspect(picked) {
        Target::Other => picked.join(super::DIR_NAME),
        _ => picked.to_path_buf(),
    }
}

/// Why `to` can't hold the data now in `from`, if it can't.
pub fn check_move(from: &Path, to: &Path) -> Option<String> {
    if !to.is_absolute() {
        return Some("Pick a full folder path.".into());
    }
    let (from_c, to_c) = (normal(from), normal(to));
    if from_c == to_c {
        return Some("That's already where Arctic keeps its files.".into());
    }
    if to_c.starts_with(&from_c) {
        return Some("Pick a folder outside Arctic's current folder.".into());
    }
    if from_c.starts_with(&to_c) {
        return Some("Pick a folder that doesn't contain Arctic's current folder.".into());
    }
    None
}

/// `path` with `..` and symlinks resolved as far as it exists (a new folder doesn't yet).
fn normal(path: &Path) -> PathBuf {
    let mut missing = Vec::new();
    let mut at = path.to_path_buf();
    loop {
        if let Ok(real) = fs::canonicalize(&at) {
            return missing
                .into_iter()
                .rev()
                .fold(real, |p: PathBuf, part| p.join(part));
        }
        match (at.file_name().map(ToOwned::to_owned), at.parent()) {
            (Some(name), Some(parent)) => {
                missing.push(name);
                at = parent.to_path_buf();
            }
            _ => return path.to_path_buf(),
        }
    }
}

/// Bytes that a move of `from` copies.
pub fn size_to_move(from: &Path) -> u64 {
    top_entries(from).iter().map(|p| tree_size(p)).sum()
}

fn top_entries(from: &Path) -> Vec<PathBuf> {
    let Ok(entries) = fs::read_dir(from) else {
        return Vec::new();
    };
    let mut out: Vec<PathBuf> = entries
        .flatten()
        .filter(|e| {
            let name = e.file_name().to_string_lossy().into_owned();
            !NOT_MOVED.contains(&name.as_str())
                && ![LOCATION_FILE, CLEANUP_FILE, MARKER_FILE, PORT_FILE].contains(&name.as_str())
        })
        .map(|e| e.path())
        .collect();
    // The same order every time (a retry copies in the order the first try did).
    out.sort();
    out
}

fn tree_size(path: &Path) -> u64 {
    match fs::symlink_metadata(path) {
        Ok(meta) if meta.is_dir() => fs::read_dir(path)
            .map(|entries| entries.flatten().map(|e| tree_size(&e.path())).sum())
            .unwrap_or(0),
        Ok(meta) => meta.len(),
        Err(_) => 0,
    }
}

/// Files the running launcher holds open or rewrites: its port file and its own logs (the old
/// `logs` folder goes at cleanup anyway). They are copied if that works and never fail a move or
/// count in its checks. `rel` is relative to the data folder.
fn is_live(rel: &Path) -> bool {
    let mut parts = rel.components();
    match parts.next() {
        Some(Component::Normal(first)) => {
            (first == PORT_FILE && parts.next().is_none()) || first == LIVE_DIR
        }
        _ => false,
    }
}

/// What a copied file has to match: its size and modified time.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct Stamp {
    size: u64,
    modified: Option<SystemTime>,
}

impl Stamp {
    fn of(meta: &fs::Metadata) -> Self {
        Self {
            size: meta.len(),
            modified: meta.modified().ok(),
        }
    }

    /// `path` is a file with this size that is not older than the source was: a copy keeps the
    /// source's time, or (when that can't be set, read-only files, odd filesystems) is made
    /// later. A source edited after the copy is newer than the copy, so it doesn't match.
    ///
    /// Known gap, accepted: a same-size destination with different content passes when the
    /// source was replaced by a file with an older modified time (a restored backup, `cp -p`,
    /// a zip extract), because `dst >= src` can't tell it from a copy.
    fn matches(&self, path: &Path) -> bool {
        let Ok(meta) = fs::metadata(path) else {
            return false;
        };
        meta.is_file()
            && meta.len() == self.size
            && self.modified.is_none_or(|want| {
                meta.modified()
                    .is_ok_and(|got| got >= want || close_in_time(want, got))
            })
    }
}

fn close_in_time(a: SystemTime, b: SystemTime) -> bool {
    let gap = match a.duration_since(b) {
        Ok(gap) => gap,
        Err(e) => e.duration(),
    };
    gap <= MTIME_SLACK
}

/// Give `to` the modified time of `from` (a copy that keeps it can be told from a stale one).
fn keep_modified_time(from: &Path, to: &Path) {
    let Ok(modified) = fs::metadata(from).and_then(|m| m.modified()) else {
        return;
    };
    // A read-only source gives a read-only copy: allow writing for a moment.
    let restore = make_writable(to);
    let set = fs::OpenOptions::new()
        .write(true)
        .open(to)
        .and_then(|f| f.set_modified(modified));
    if let Some(original) = restore {
        let _ = fs::set_permissions(to, original);
    }
    if let Err(e) = set {
        log::warn!("couldn't keep the modified time of {}: {e}", to.display());
    }
}

/// If `path` is read-only, make it writable and return its permissions to put back.
fn make_writable(path: &Path) -> Option<fs::Permissions> {
    let original = fs::metadata(path).ok()?.permissions();
    if !original.readonly() {
        return None;
    }
    let mut open = original.clone();
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        open.set_mode(open.mode() | 0o200);
    }
    #[cfg(not(unix))]
    #[allow(clippy::permissions_set_readonly_false)]
    open.set_readonly(false);
    fs::set_permissions(path, open).ok()?;
    Some(original)
}

/// The files a move carries (path from the data folder → size and time): without the cache, the
/// live files and our own notes. This is what is compared before the old folder is deleted.
fn move_set(root: &Path) -> BTreeMap<PathBuf, Stamp> {
    fn walk(path: &Path, root: &Path, out: &mut BTreeMap<PathBuf, Stamp>) {
        let rel = path.strip_prefix(root).unwrap_or(path);
        if is_live(rel) {
            return;
        }
        let Ok(meta) = fs::symlink_metadata(path) else {
            return;
        };
        if meta.is_dir() {
            if let Ok(entries) = fs::read_dir(path) {
                for entry in entries.flatten() {
                    walk(&entry.path(), root, out);
                }
            }
        } else if meta.file_type().is_symlink() {
            // Copied as the file it points at; a dangling link isn't copied.
            if let Ok(target) = fs::metadata(path)
                && target.is_file()
            {
                out.insert(rel.to_path_buf(), Stamp::of(&target));
            }
        } else {
            out.insert(rel.to_path_buf(), Stamp::of(&meta));
        }
    }
    let mut out = BTreeMap::new();
    for top in top_entries(root) {
        walk(&top, root, &mut out);
    }
    out
}

/// Arctic's own state files, at their known places only (`rel` is from the data folder): the
/// launcher rewrites them, so after a move they may differ. A file of the same name deeper in
/// a game folder (a mod's `config/x/settings.json`) is not one.
fn is_state(rel: &Path) -> bool {
    let parts: Vec<&std::ffi::OsStr> = rel
        .components()
        .filter_map(|c| match c {
            Component::Normal(n) => Some(n),
            _ => None,
        })
        .collect();
    let is = |i: usize, name: &str| parts.get(i).is_some_and(|p| *p == name);
    let named = |i: usize, list: &[&str]| list.iter().any(|n| is(i, n));
    match parts.len() {
        1 => named(0, TOP_STATE),
        3 => {
            (is(0, "profiles") && named(2, PROFILE_STATE))
                || (is(0, "instances") && is(2, "instance.json"))
        }
        5 => is(0, "profiles") && is(2, "instances") && is(4, "instance.json"),
        _ => false,
    }
}

/// The state files now in `root` (relative paths).
fn state_files(root: &Path) -> Vec<PathBuf> {
    let mut out: Vec<PathBuf> = TOP_STATE.iter().map(PathBuf::from).collect();
    // Names stay `OsString`s: a lossy conversion would corrupt non-UTF-8 folder names.
    let dirs = |dir: &Path| -> Vec<std::ffi::OsString> {
        fs::read_dir(root.join(dir))
            .map(|e| e.flatten().map(|e| e.file_name()).collect())
            .unwrap_or_default()
    };
    for id in dirs(Path::new("instances")) {
        out.push(Path::new("instances").join(&id).join("instance.json"));
    }
    for profile in dirs(Path::new("profiles")) {
        let base = Path::new("profiles").join(&profile);
        out.extend(PROFILE_STATE.iter().map(|n| base.join(n)));
        for id in dirs(&base.join("instances")) {
            out.push(base.join("instances").join(&id).join("instance.json"));
        }
    }
    out.retain(|rel| is_state(rel) && root.join(rel).is_file());
    out
}

/// Every file of `set` is in `to` with the same size and modified time, as (files, bytes), or the
/// first problem. `lenient`: the launcher's own state files may have been rewritten since (they
/// only have to exist).
fn verify_set(
    set: &BTreeMap<PathBuf, Stamp>,
    to: &Path,
    lenient: bool,
) -> std::result::Result<(usize, u64), String> {
    for (rel, stamp) in set {
        let path = to.join(rel);
        let fine = if lenient && is_state(rel) {
            fs::metadata(&path).is_ok_and(|m| m.is_file())
        } else {
            stamp.matches(&path)
        };
        if !fine {
            return Err(format!(
                "{} is missing in the new folder, or differs in size or modified time",
                path.display()
            ));
        }
    }
    Ok((set.len(), set.values().map(|s| s.size).sum()))
}

/// An error a short wait may cure: another program (or the launcher itself) has the file open.
fn is_transient(e: &io::Error) -> bool {
    #[cfg(windows)]
    {
        // ERROR_SHARING_VIOLATION, ERROR_LOCK_VIOLATION, ERROR_ACCESS_DENIED
        matches!(e.raw_os_error(), Some(32 | 33 | 5))
    }
    #[cfg(not(windows))]
    {
        matches!(
            e.kind(),
            io::ErrorKind::ResourceBusy | io::ErrorKind::ExecutableFileBusy
        )
    }
}

/// Copies one file, returns the bytes copied.
type CopyFile<'a> = &'a dyn Fn(&Path, &Path) -> io::Result<u64>;

/// What a move does to the computer, so tests can stand in for it.
pub(crate) struct Env<'a> {
    pub copy: CopyFile<'a>,
    /// Free bytes on the volume holding the path (`None`: unknown).
    pub free_space: &'a dyn Fn(&Path) -> Option<u64>,
    /// Wait between tries at a locked file.
    pub pause: Duration,
    /// The folder `location.txt` names, read back after it is written.
    pub read_back: &'a dyn Fn(&Path) -> Option<PathBuf>,
}

impl Env<'static> {
    pub(crate) fn real() -> Self {
        Self {
            copy: &os_copy,
            free_space: &free_space,
            pause: COPY_PAUSE,
            read_back: &chosen,
        }
    }
}

fn os_copy(from: &Path, to: &Path) -> io::Result<u64> {
    let first = fs::copy(from, to);
    // Windows: a file another program has open (a log being written) can still be read when
    // the open allows sharing.
    #[cfg(windows)]
    if let Err(e) = &first
        && is_transient(e)
        && let Ok(n) = copy_shared(from, to)
    {
        return Ok(n);
    }
    first
}

#[cfg(windows)]
fn copy_shared(from: &Path, to: &Path) -> io::Result<u64> {
    use std::os::windows::fs::OpenOptionsExt;
    // FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE
    let mut src = fs::OpenOptions::new().read(true).share_mode(7).open(from)?;
    let mut dst = fs::File::create(to)?;
    io::copy(&mut src, &mut dst)
}

/// Free bytes for the player on the volume that holds `path` (the nearest folder that exists).
#[cfg(unix)]
#[allow(clippy::unnecessary_cast)]
fn free_space(path: &Path) -> Option<u64> {
    use std::os::unix::ffi::OsStrExt;
    let at = std::ffi::CString::new(existing_ancestor(path).as_os_str().as_bytes()).ok()?;
    // SAFETY: `at` is a valid NUL-terminated path and `stat` a zeroed out-parameter that
    // statvfs fills when it returns 0.
    unsafe {
        let mut stat: libc::statvfs = std::mem::zeroed();
        (libc::statvfs(at.as_ptr(), &mut stat) == 0)
            .then(|| (stat.f_bavail as u64).saturating_mul(stat.f_frsize as u64))
    }
}

#[cfg(windows)]
fn free_space(path: &Path) -> Option<u64> {
    use std::os::windows::ffi::OsStrExt;
    use windows_sys::Win32::Storage::FileSystem::GetDiskFreeSpaceExW;
    let wide: Vec<u16> = existing_ancestor(path)
        .as_os_str()
        .encode_wide()
        .chain(Some(0))
        .collect();
    let mut free = 0u64;
    // SAFETY: `wide` is NUL-terminated and the out-parameters are valid for the call.
    let ok = unsafe {
        GetDiskFreeSpaceExW(
            wide.as_ptr(),
            &mut free,
            std::ptr::null_mut(),
            std::ptr::null_mut(),
        )
    };
    (ok != 0).then_some(free)
}

#[cfg(not(any(unix, windows)))]
fn free_space(_: &Path) -> Option<u64> {
    None
}

fn existing_ancestor(path: &Path) -> PathBuf {
    path.ancestors()
        .find(|p| p.is_dir())
        .unwrap_or(path)
        .to_path_buf()
}

fn gb(bytes: u64) -> String {
    format!("{:.2} GB", bytes as f64 / (1024.0 * 1024.0 * 1024.0))
}

/// Fails early, with the numbers, when `to` can't hold `need` more bytes.
fn check_space(to: &Path, need: u64, free: &dyn Fn(&Path) -> Option<u64>) -> Result<()> {
    match free(to) {
        Some(free) if free < need => Err(Error::Other(format!(
            "{} needs {} for Arctic's files, but the drive it is on has only {} free. Free up space or pick another drive. Nothing was changed.",
            to.display(),
            gb(need),
            gb(free)
        ))),
        _ => Ok(()),
    }
}

/// A game folder an instance keeps outside the data folder (`instance.json`'s `game_folder`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct GameFolder {
    pub instance: String,
    pub path: PathBuf,
}

/// Every `instance.json` under a data folder.
fn instance_files(root: &Path) -> Vec<PathBuf> {
    let mut out = Vec::new();
    let mut instance_dirs = vec![root.join("instances")];
    if let Ok(profiles) = fs::read_dir(root.join("profiles")) {
        instance_dirs.extend(profiles.flatten().map(|p| p.path().join("instances")));
    }
    for dir in instance_dirs {
        if let Ok(entries) = fs::read_dir(dir) {
            out.extend(
                entries
                    .flatten()
                    .map(|e| e.path().join("instance.json"))
                    .filter(|f| f.is_file()),
            );
        }
    }
    out
}

/// `path` relative to `root`, if it is inside it (also through symlinks and `..`).
fn inside(path: &Path, root: &Path) -> Option<PathBuf> {
    if let Ok(rest) = path.strip_prefix(root) {
        return Some(rest.to_path_buf());
    }
    let (path, root) = (normal(path), normal(root));
    path.strip_prefix(&root).ok().map(Path::to_path_buf)
}

/// The instances in the data folder `root` that keep their game in a folder of their own
/// choosing: (instance, folder, whether it is inside `root`).
fn game_folders(root: &Path) -> Vec<(GameFolder, bool)> {
    let mut out = Vec::new();
    for file in instance_files(root) {
        let Ok(text) = fs::read_to_string(&file) else {
            continue;
        };
        let Ok(value) = serde_json::from_str::<serde_json::Value>(&text) else {
            continue;
        };
        let Some(folder) = value.get("game_folder").and_then(|v| v.as_str()) else {
            continue;
        };
        let instance = value
            .get("name")
            .and_then(|v| v.as_str())
            .or_else(|| file.parent()?.file_name()?.to_str())
            .unwrap_or_default()
            .to_owned();
        let path = PathBuf::from(folder);
        let is_inside = inside(&path, root).is_some();
        out.push((GameFolder { instance, path }, is_inside));
    }
    out
}

/// Game folders of the instances in `root` that are outside it: a move doesn't carry them.
pub fn outside_game_folders(root: &Path) -> Vec<GameFolder> {
    game_folders(root)
        .into_iter()
        .filter(|(_, inside)| !inside)
        .map(|(folder, _)| folder)
        .collect()
}

/// In the copy at `new_root`: game folders that were inside `old_root` now point into the copy.
fn rewrite_game_folders(old_root: &Path, new_root: &Path) -> Result<()> {
    for file in instance_files(new_root) {
        let Ok(text) = fs::read_to_string(&file) else {
            continue;
        };
        let Ok(mut value) = serde_json::from_str::<serde_json::Value>(&text) else {
            continue;
        };
        let Some(folder) = value.get("game_folder").and_then(|v| v.as_str()) else {
            continue;
        };
        let Some(rest) = inside(Path::new(folder), old_root) else {
            continue;
        };
        let moved = new_root.join(rest);
        value["game_folder"] = moved.to_string_lossy().into_owned().into();
        super::save_json(&file, &value)?;
    }
    Ok(())
}

/// What a finished move carried.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MoveReport {
    pub files: usize,
    pub bytes: u64,
    /// Instances whose game folder is elsewhere (not moved).
    pub outside: Vec<GameFolder>,
}

/// Copy the data in `from` to the folder `to` (empty, or holding an unfinished move of the same
/// data: then only what is missing is copied), check the copy, then make `to` the data folder.
/// `progress` gets (bytes copied, bytes in all). Nothing is ever removed here: when anything fails
/// the old folder is whole and what was copied stays for a retry. The old folder is removed on
/// the next start ([`finish_move`]); until the launcher restarts it keeps using `from`.
pub fn move_data(
    default: &Path,
    from: &Path,
    to: &Path,
    progress: &dyn Fn(u64, u64),
) -> Result<MoveReport> {
    move_data_with(default, from, to, progress, &Env::real())
}

pub(crate) fn move_data_with(
    default: &Path,
    from: &Path,
    to: &Path,
    progress: &dyn Fn(u64, u64),
    env: &Env,
) -> Result<MoveReport> {
    if let Some(why) = check_move(from, to) {
        return Err(Error::Other(why));
    }
    let resume = match inspect_for(to, from) {
        Target::Empty => false,
        Target::Resumable => true,
        _ => {
            return Err(Error::Other(match resume_source(to) {
                Some(other) => format!(
                    "{} holds an unfinished move from {}. Pick another folder.",
                    to.display(),
                    other.display()
                ),
                None => "Pick an empty folder (or make a new one).".into(),
            }));
        }
    };
    let set = move_set(from);
    let present: u64 = if resume {
        set.iter()
            .filter(|(rel, stamp)| stamp.matches(&to.join(rel)))
            .map(|(_, stamp)| stamp.size)
            .sum()
    } else {
        0
    };
    check_space(
        to,
        set.values().map(|s| s.size).sum::<u64>() - present,
        env.free_space,
    )?;

    fs::create_dir_all(to).at(to)?;
    let marker = to.join(MARKER_FILE);
    fs::write(&marker, from.to_string_lossy().as_bytes()).at(&marker)?;
    let mut copier = Copier {
        from_root: from,
        env,
        resume,
        live_aware: true,
        done: 0,
        total: size_to_move(from),
        progress,
    };
    for entry in top_entries(from) {
        let name = entry.file_name().unwrap_or_default();
        copier.tree(&entry, &to.join(name))?;
    }

    // The launcher's state files may be saved by the running process while this copies: they
    // only have to be there now, and the last pass below brings them up to date.
    let (files, bytes) = verify_set(&set, to, true).map_err(|why| {
        Error::Other(format!(
            "The copy didn't check out: {why}. Your files are unchanged."
        ))
    })?;
    // Last pass, right before the move is made: state files changed (or made) since they were
    // copied are copied again, then the game folders are pointed into the copy.
    for rel in state_files(from) {
        let src = from.join(&rel);
        let Ok(meta) = fs::metadata(&src) else {
            continue;
        };
        if set.get(&rel) != Some(&Stamp::of(&meta)) {
            let dst = to.join(&rel);
            if let Some(parent) = dst.parent() {
                fs::create_dir_all(parent).at(parent)?;
            }
            copier.copy_file(&src, &dst, COPY_TRIES)?;
            // (`instance.json` is rewritten below, after this check.)
            let got = fs::metadata(&dst).map(|m| m.len()).at(&dst)?;
            if got != meta.len() {
                return Err(Error::Other(format!(
                    "The copy of {} didn't check out ({got} bytes, expected {}). Your files are unchanged.",
                    rel.display(),
                    meta.len()
                )));
            }
        }
    }
    // A state file this move copied that was deleted from `from` since (a removed instance)
    // must not stay in `to`: it would come back there.
    for rel in set.keys().filter(|rel| is_state(rel)) {
        if fs::symlink_metadata(from.join(rel)).is_err_and(|e| e.kind() == io::ErrorKind::NotFound)
        {
            let dst = to.join(rel);
            make_writable(&dst);
            match fs::remove_file(&dst) {
                Ok(()) => {
                    log::info!(
                        "{} was deleted during the move: removed its copy",
                        rel.display()
                    );
                    if let Some(parent) = dst.parent() {
                        let _ = fs::remove_dir(parent);
                    }
                }
                Err(e) if e.kind() == io::ErrorKind::NotFound => {}
                Err(e) => {
                    return Err(Error::Other(format!(
                        "Could not remove {}: {e}",
                        dst.display()
                    )));
                }
            }
        }
    }
    rewrite_game_folders(from, to)?;
    let note = to.join(CLEANUP_FILE);
    fs::write(&note, from.to_string_lossy().as_bytes()).at(&note)?;
    let pointed = set_chosen(default, to).map_err(|e| e.to_string());
    let confirmed = (env.read_back)(default);
    let ok = pointed.is_ok()
        && if to == default {
            confirmed.is_none()
        } else {
            confirmed.as_deref() == Some(to)
        };
    if !ok {
        // `to` failed its check as the data folder: the next start must use `from` again.
        let _ = fs::remove_file(&note);
        let why = match pointed {
            Err(e) => format!(
                "couldn't write {}: {e}",
                default.join(LOCATION_FILE).display()
            ),
            Ok(()) => format!(
                "it reads {confirmed:?} back from {}",
                default.join(LOCATION_FILE).display()
            ),
        };
        return Err(Error::Other(match set_chosen(default, from) {
            Ok(()) => format!(
                "Arctic couldn't confirm {} as its new folder ({why}). The next start still uses {}; your files there are unchanged.",
                to.display(),
                from.display()
            ),
            Err(e) => format!(
                "Arctic couldn't confirm {} as its new folder ({why}), and couldn't set {} back ({e}). The next start may use {}; your files are in both folders.",
                to.display(),
                from.display(),
                to.display()
            ),
        }));
    }
    if let Err(e) = fs::remove_file(&marker) {
        log::warn!("couldn't remove {}: {e}", marker.display());
    }
    Ok(MoveReport {
        files,
        bytes,
        outside: outside_game_folders(to),
    })
}

/// Copy the folder `from` into `to` (made if missing), with (bytes copied, bytes in all).
pub(crate) fn copy_dir(from: &Path, to: &Path, progress: &dyn Fn(u64, u64)) -> Result<()> {
    copy_dir_with(from, to, progress, &Env::real())
}

fn copy_dir_with(from: &Path, to: &Path, progress: &dyn Fn(u64, u64), env: &Env) -> Result<()> {
    let mut copier = Copier {
        from_root: from,
        env,
        resume: false,
        live_aware: false,
        done: 0,
        total: tree_size(from),
        progress,
    };
    copier.tree(from, to)
}

struct Copier<'a> {
    from_root: &'a Path,
    env: &'a Env<'a>,
    /// Skip files already in the destination with the same size and modified time.
    resume: bool,
    /// The data folder's own live files (`launcher.port`, `logs/`) are best effort. Only a move
    /// of the data folder is live aware: any other folder reports every error.
    live_aware: bool,
    done: u64,
    total: u64,
    progress: &'a dyn Fn(u64, u64),
}

impl Copier<'_> {
    /// Copy `from` (a file or folder) to `to`. Live files never fail the copy.
    fn tree(&mut self, from: &Path, to: &Path) -> Result<()> {
        let rel = from.strip_prefix(self.from_root).unwrap_or(from);
        if self.live_aware && rel == Path::new(PORT_FILE) {
            return Ok(());
        }
        let live = self.live_aware && is_live(rel);
        match self.entry(from, to, live) {
            Err(e) if live => {
                log::warn!("not copying {} (in use?): {e}", from.display());
                Ok(())
            }
            other => other,
        }
    }

    fn entry(&mut self, from: &Path, to: &Path, live: bool) -> Result<()> {
        let meta = fs::symlink_metadata(from).at(from)?;
        if meta.is_dir() {
            fs::create_dir_all(to).at(to)?;
            let mut entries: Vec<_> = fs::read_dir(from).at(from)?.flatten().collect();
            entries.sort_by_key(fs::DirEntry::file_name);
            for entry in entries {
                self.tree(&entry.path(), &to.join(entry.file_name()))?;
            }
            return Ok(());
        }
        // Links in the data folder are the launcher's own shortcuts: the target is copied instead.
        if meta.file_type().is_symlink() && !from.exists() {
            return Ok(());
        }
        let stamp = fs::metadata(from).map_or_else(|_| Stamp::of(&meta), |m| Stamp::of(&m));
        let copied = if self.resume && stamp.matches(to) {
            stamp.size
        } else {
            self.copy_file(from, to, if live { 1 } else { COPY_TRIES })?
        };
        // What is reported never passes the total (it was counted before, and logs grow).
        self.done = (self.done + copied).min(self.total);
        (self.progress)(self.done, self.total);
        Ok(())
    }

    /// One file, with a few tries when another program has it open for a moment.
    fn copy_file(&self, from: &Path, to: &Path, tries: u32) -> Result<u64> {
        // A read-only copy from an earlier try can't be written over.
        make_writable(to);
        let mut attempt = 1;
        loop {
            match (self.env.copy)(from, to) {
                Ok(bytes) => {
                    keep_modified_time(from, to);
                    return Ok(bytes);
                }
                Err(e) if attempt < tries && is_transient(&e) => {
                    log::debug!("{} is busy ({e}), try {attempt} of {tries}", from.display());
                    attempt += 1;
                    std::thread::sleep(self.env.pause);
                }
                Err(e) => {
                    return Err(Error::Other(format!(
                        "Could not copy {} to {}: {e}",
                        from.display(),
                        to.display()
                    )));
                }
            }
        }
    }
}

/// Use the Arctic files already in `to` as they are (nothing copied, nothing removed).
pub fn adopt(default: &Path, to: &Path) -> Result<()> {
    if inspect(to) != Target::ArcticData {
        return Err(Error::Other(
            "That folder doesn't hold Arctic's files.".into(),
        ));
    }
    set_chosen(default, to)
}

/// What the next start did about the old folder of a move.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum MoveOutcome {
    /// The new folder was checked against the old one, which was removed.
    Removed {
        old: PathBuf,
        files: usize,
        bytes: u64,
        /// Instances whose game folder is elsewhere (never moved).
        outside: Vec<GameFolder>,
        /// State files of the old folder newer than their copy (or missing from it), saved in
        /// `old-state-backup` of the new folder before the old folder was removed.
        backed_up: usize,
    },
    /// The old folder is still there, and why.
    Kept { old: PathBuf, reason: String },
}

/// Is a move waiting to be finished (the old folder is still to be removed)?
pub fn move_pending(root: &Path) -> bool {
    root.join(CLEANUP_FILE).is_file()
}

/// After a move: check the new folder against the old one named in its note, then remove the old
/// one. Only a folder that looks like Arctic's data is removed, never one inside or around the
/// new folder, and the default folder keeps `location.txt`. The old folder is kept (and the note,
/// so the next start looks again) unless every file of it is in the new folder with the same size
/// and modified time (the launcher's own state files only have to be there: the move copied
/// their last state). Only what Arctic owns
/// there is deleted (the files that were checked, the cache, logs, port file and notes); the
/// folder itself goes only when nothing else is left in it.
pub fn finish_move(root: &Path) -> Option<MoveOutcome> {
    finish_move_with(root, &os_copy)
}

/// Where state files of the old folder that are newer than their copy are saved (in the new
/// folder), under their path relative to the old folder.
const BACKUP_DIR: &str = "old-state-backup";

/// Save `src` as `<root>/old-state-backup/<rel>` (a numeric suffix if that name is taken by
/// something else). A backup of the same content already there (an earlier try) is reused.
fn back_up_state(
    root: &Path,
    rel: &Path,
    src: &Path,
    copy: CopyFile,
) -> std::result::Result<PathBuf, String> {
    let base = root.join(BACKUP_DIR).join(rel);
    let wanted = fs::read(src).map_err(|e| format!("couldn't read {}: {e}", src.display()))?;
    let name = base.file_name().unwrap_or_default().to_owned();
    for n in 0u32.. {
        let mut file = name.clone();
        if n > 0 {
            file.push(format!(".{n}"));
        }
        let dst = base.with_file_name(file);
        if dst.exists() {
            if fs::read(&dst).is_ok_and(|have| have == wanted) {
                return Ok(dst);
            }
            continue;
        }
        if let Some(parent) = dst.parent() {
            fs::create_dir_all(parent)
                .map_err(|e| format!("couldn't make {}: {e}", parent.display()))?;
        }
        return match copy(src, &dst) {
            Ok(_) => Ok(dst),
            Err(e) => {
                let _ = fs::remove_file(&dst);
                Err(format!(
                    "couldn't save {} as {}: {e}",
                    src.display(),
                    dst.display()
                ))
            }
        };
    }
    unreachable!()
}

pub(crate) fn finish_move_with(root: &Path, copy: CopyFile) -> Option<MoveOutcome> {
    let note = root.join(CLEANUP_FILE);
    let old = PathBuf::from(fs::read_to_string(&note).ok()?.trim());
    let (old_c, root_c) = (normal(&old), normal(root));
    let looks_like_data = old.join("profiles.json").is_file() || old.join("shared").is_dir();
    if !old.is_absolute()
        || old_c == root_c
        || old_c.starts_with(&root_c)
        || root_c.starts_with(&old_c)
        || !looks_like_data
    {
        log::warn!("not removing the old data folder {}", old.display());
        let _ = fs::remove_file(&note);
        return None;
    }
    let set = move_set(&old);
    // State files the old process saved after the last pass (newer than the copy, or missing from
    // it) are saved aside rather than kept: the old folder never gets any newer, so keeping it
    // would repeat forever.
    let newer = |rel: &Path, stamp: &Stamp| {
        is_state(rel)
            && match (
                stamp.modified,
                fs::metadata(root.join(rel)).and_then(|m| m.modified()),
            ) {
                (_, Err(_)) => true,
                (Some(src), Ok(dst)) => src > dst + MTIME_SLACK,
                (None, Ok(_)) => false,
            }
    };
    let (aside, checked): (BTreeMap<_, _>, BTreeMap<_, _>) = set
        .iter()
        .map(|(r, s)| (r.clone(), *s))
        .partition(|(r, s)| newer(r, s));
    if let Err(why) = verify_set(&checked, root, true) {
        log::warn!("keeping the old data folder {}: {why}", old.display());
        return Some(MoveOutcome::Kept { old, reason: why });
    }
    let (files, bytes) = (set.len(), set.values().map(|s| s.size).sum());
    for rel in aside.keys() {
        match back_up_state(root, rel, &old.join(rel), copy) {
            Ok(saved) => log::warn!(
                "{} in the old folder is newer than its copy: saved as {}",
                old.join(rel).display(),
                saved.display()
            ),
            Err(why) => {
                log::warn!("keeping the old data folder {}: {why}", old.display());
                return Some(MoveOutcome::Kept { old, reason: why });
            }
        }
    }
    let backed_up = aside.len();
    for attempt in 1..=CLEANUP_TRIES {
        if remove_owned(&old, &set) == 0 {
            // What is left is not Arctic's (or the pointer in the default folder): never deleted.
            let rest = left_in(&old);
            let _ = fs::remove_file(&note);
            if rest.is_empty() {
                let _ = fs::remove_dir(&old);
                log::info!("removed the old data folder {}", old.display());
                return Some(MoveOutcome::Removed {
                    old,
                    files,
                    bytes,
                    outside: outside_game_folders(root),
                    backed_up,
                });
            }
            let reason = format!(
                "it also holds files that aren't Arctic's ({}); Arctic removed only its own",
                rest.join(", ")
            );
            log::info!("old data folder {} keeps {rest:?}", old.display());
            return Some(MoveOutcome::Kept { old, reason });
        }
        if attempt < CLEANUP_TRIES {
            std::thread::sleep(CLEANUP_PAUSE);
        }
    }
    log::warn!(
        "couldn't remove all of the old data folder {}: trying again next start",
        old.display()
    );
    Some(MoveOutcome::Kept {
        old,
        reason: "some of its files are still in use; Arctic tries again next start".into(),
    })
}

/// Delete from the old folder what Arctic owns there: the files that were checked (`set`), the
/// cache, the logs, the port file and the notes, then the folders that are empty because of it.
/// Anything else stays. Returns how many things could not be removed.
fn remove_owned(old: &Path, set: &BTreeMap<PathBuf, Stamp>) -> usize {
    fn gone(r: io::Result<()>) -> bool {
        r.is_ok() || matches!(&r, Err(e) if e.kind() == io::ErrorKind::NotFound)
    }
    let mut left = 0;
    for rel in set.keys() {
        left += usize::from(!gone(fs::remove_file(old.join(rel))));
    }
    for name in [PORT_FILE, CLEANUP_FILE, MARKER_FILE] {
        left += usize::from(!gone(fs::remove_file(old.join(name))));
    }
    for name in NOT_MOVED.iter().chain(&[LIVE_DIR]) {
        left += usize::from(!gone(fs::remove_dir_all(old.join(name))));
    }
    // Folders bottom-up; a folder that still holds something of someone's stays.
    fn prune(dir: &Path) {
        if let Ok(entries) = fs::read_dir(dir) {
            for entry in entries.flatten() {
                if entry.file_type().is_ok_and(|t| t.is_dir()) {
                    prune(&entry.path());
                }
            }
        }
        let _ = fs::remove_dir(dir);
    }
    for top in top_entries(old) {
        if fs::symlink_metadata(&top).is_ok_and(|m| m.is_dir()) {
            prune(&top);
        }
    }
    left
}

/// Names left in the old folder (the default folder's pointer is not counted).
fn left_in(old: &Path) -> Vec<String> {
    let mut names: Vec<String> = fs::read_dir(old)
        .map(|e| {
            e.flatten()
                .map(|e| e.file_name().to_string_lossy().into_owned())
                .filter(|n| n != LOCATION_FILE)
                .collect()
        })
        .unwrap_or_default();
    names.sort();
    names
}

#[cfg(test)]
mod tests {
    use super::*;

    fn data(dir: &Path) {
        fs::create_dir_all(dir.join("shared/libraries/a")).unwrap();
        fs::write(dir.join("shared/libraries/a/lib.jar"), b"jar").unwrap();
        fs::create_dir_all(dir.join("profiles/default/instances/vanilla/minecraft/saves/W"))
            .unwrap();
        fs::write(
            dir.join("profiles/default/instances/vanilla/minecraft/saves/W/level.dat"),
            b"world",
        )
        .unwrap();
        fs::write(dir.join("profiles.json"), b"{}").unwrap();
        fs::create_dir_all(dir.join("cache")).unwrap();
        fs::write(dir.join("cache/big.zip"), b"cache").unwrap();
    }

    #[test]
    fn move_copies_everything_but_the_cache_then_the_next_start_removes_the_old_folder() {
        let tmp = tempfile::tempdir().unwrap();
        let default = tmp.path().join("default");
        data(&default);
        let to = tmp.path().join("D/Arctic");
        let seen = std::cell::Cell::new(0);
        move_data(&default, &default, &to, &|done, total| {
            assert!(done <= total);
            seen.set(done);
        })
        .unwrap();
        assert_eq!(seen.get(), size_to_move(&default));
        assert!(
            to.join("profiles/default/instances/vanilla/minecraft/saves/W/level.dat")
                .is_file()
        );
        assert!(to.join("shared/libraries/a/lib.jar").is_file());
        assert!(!to.join("cache").exists());
        assert_eq!(from_choice(default.clone()), RootSource::Chosen(to.clone()));

        assert!(matches!(
            finish_move(&to),
            Some(MoveOutcome::Removed { old, .. }) if old == default
        ));
        assert!(!default.join("shared").exists());
        assert!(default.join(LOCATION_FILE).is_file(), "the pointer stays");
        assert!(finish_move(&to).is_none(), "once");
    }

    #[test]
    fn moving_back_to_the_default_forgets_the_choice() {
        let tmp = tempfile::tempdir().unwrap();
        let default = tmp.path().join("default");
        let picked = tmp.path().join("picked");
        data(&picked);
        set_chosen(&default, &picked).unwrap();
        assert_eq!(inspect(&default), Target::Empty, "only location.txt there");
        move_data(&default, &picked, &default, &|_, _| {}).unwrap();
        assert_eq!(
            from_choice(default.clone()),
            RootSource::Default(default.clone())
        );
        assert!(matches!(
            finish_move(&default),
            Some(MoveOutcome::Removed { old, .. }) if old == picked
        ));
        assert!(!picked.exists());
    }

    #[test]
    fn refuses_folders_inside_or_around_the_current_one_and_busy_folders() {
        let tmp = tempfile::tempdir().unwrap();
        let from = tmp.path().join("data");
        data(&from);
        assert!(check_move(&from, &from.join("sub")).is_some());
        assert!(check_move(&from, tmp.path()).is_some());
        assert!(check_move(&from, &from).is_some());
        let busy = tmp.path().join("busy");
        fs::create_dir_all(&busy).unwrap();
        fs::write(busy.join("photo.png"), b"x").unwrap();
        assert_eq!(inspect(&busy), Target::Other);
        assert!(move_data(&from, &from, &busy, &|_, _| {}).is_err());
        assert!(
            busy.join("photo.png").is_file(),
            "nothing of theirs touched"
        );
    }

    #[test]
    fn a_missing_choice_falls_back_to_the_default_and_says_so() {
        let tmp = tempfile::tempdir().unwrap();
        let default = tmp.path().join("default");
        let gone = tmp.path().join("unplugged");
        set_chosen(&default, &gone).unwrap();
        assert_eq!(
            from_choice(default.clone()),
            RootSource::ChosenMissing {
                chosen: gone,
                using: default
            }
        );
    }

    #[test]
    fn adopting_uses_an_existing_copy_without_touching_files() {
        let tmp = tempfile::tempdir().unwrap();
        let default = tmp.path().join("default");
        let other = tmp.path().join("other");
        data(&other);
        assert_eq!(inspect(&other), Target::ArcticData);
        adopt(&default, &other).unwrap();
        assert_eq!(from_choice(default), RootSource::Chosen(other.clone()));
        assert!(other.join("cache/big.zip").is_file());
    }

    #[test]
    fn the_old_folder_is_kept_when_it_does_not_look_like_arctic_data() {
        let tmp = tempfile::tempdir().unwrap();
        let root = tmp.path().join("new");
        let stranger = tmp.path().join("stranger");
        fs::create_dir_all(&root).unwrap();
        fs::create_dir_all(&stranger).unwrap();
        fs::write(stranger.join("thesis.docx"), b"x").unwrap();
        fs::write(
            root.join(CLEANUP_FILE),
            stranger.to_string_lossy().as_bytes(),
        )
        .unwrap();
        assert!(finish_move(&root).is_none());
        assert!(stranger.join("thesis.docx").is_file());
    }

    use std::cell::RefCell;

    fn busy() -> io::Error {
        #[cfg(windows)]
        {
            io::Error::from_raw_os_error(32)
        }
        #[cfg(not(windows))]
        {
            io::Error::from(io::ErrorKind::ResourceBusy)
        }
    }

    fn quick<'a>(copy: CopyFile<'a>) -> Env<'a> {
        Env {
            copy,
            free_space: &|_| None,
            pause: Duration::ZERO,
            read_back: &chosen,
        }
    }

    fn files(root: &Path) -> Vec<PathBuf> {
        move_set(root).into_keys().collect()
    }

    fn set_mtime(path: &Path, modified: SystemTime) {
        fs::OpenOptions::new()
            .write(true)
            .open(path)
            .unwrap()
            .set_modified(modified)
            .unwrap();
    }

    fn later(path: &Path) -> SystemTime {
        fs::metadata(path).unwrap().modified().unwrap() + Duration::from_secs(3600)
    }

    /// A move that stops at `zzz-locked.dat`, the last file it copies (entries go in name order).
    fn stopped_move(tmp: &Path) -> (PathBuf, PathBuf) {
        let default = tmp.join("default");
        data(&default);
        fs::write(default.join("zzz-locked.dat"), b"held").unwrap();
        let to = tmp.join("E/ArcticLauncher");
        let copy = |from: &Path, to: &Path| {
            if from.ends_with("zzz-locked.dat") {
                return Err(busy());
            }
            fs::copy(from, to)
        };
        let err = move_data_with(&default, &default, &to, &|_, _| {}, &quick(&copy)).unwrap_err();
        assert!(err.to_string().contains("zzz-locked.dat"), "{err}");
        (default, to)
    }

    fn copied_in_resume(default: &Path, to: &Path) -> Vec<PathBuf> {
        let copied = RefCell::new(Vec::new());
        let copy = |from: &Path, to: &Path| {
            copied.borrow_mut().push(from.to_path_buf());
            fs::copy(from, to)
        };
        move_data_with(default, default, to, &|_, _| {}, &quick(&copy)).unwrap();
        copied.into_inner()
    }

    #[test]
    fn a_file_that_stays_locked_fails_the_move_but_loses_nothing_and_a_retry_finishes_it() {
        let tmp = tempfile::tempdir().unwrap();
        let (default, to) = stopped_move(tmp.path());
        let before = files(&default);
        assert_eq!(before.last().unwrap(), Path::new("zzz-locked.dat"));
        assert!(default.join("zzz-locked.dat").is_file(), "source intact");
        assert!(!default.join(LOCATION_FILE).exists(), "location.txt absent");
        assert!(!default.join(CLEANUP_FILE).exists() && !to.join(CLEANUP_FILE).exists());
        assert_eq!(inspect_for(&to, &default), Target::Resumable);
        assert_eq!(resume_source(&to), Some(default.clone()));
        // Everything but the locked file is in the new folder.
        let kept: Vec<PathBuf> = before[..before.len() - 1].to_vec();
        assert!(kept.len() >= 3, "{kept:?}");
        for rel in &kept {
            assert!(to.join(rel).is_file(), "{} copied", rel.display());
        }
        assert!(to.join("profiles.json").is_file());
        assert!(!to.join("zzz-locked.dat").exists());

        // The lock is released: the same pick continues and copies only the missing file.
        let copied = copied_in_resume(&default, &to);
        assert_eq!(copied, vec![default.join("zzz-locked.dat")]);
        assert_eq!(files(&to), before);
        assert!(!to.join(MARKER_FILE).exists(), "marker gone on success");
        assert_eq!(chosen(&default), Some(to));
    }

    #[test]
    fn a_copy_with_a_different_modified_time_is_copied_again_on_resume() {
        let tmp = tempfile::tempdir().unwrap();
        let (default, to) = stopped_move(tmp.path());
        // Same size, edited since the first try (options.txt style).
        let edited = default.join("shared/libraries/a/lib.jar");
        fs::write(&edited, b"JAR").unwrap();
        set_mtime(&edited, later(&edited));
        let copied = copied_in_resume(&default, &to);
        assert!(copied.contains(&edited), "{copied:?}");
        assert_eq!(
            copied.len(),
            2,
            "the edited file and the locked one: {copied:?}"
        );
        assert_eq!(
            fs::read(to.join("shared/libraries/a/lib.jar")).unwrap(),
            b"JAR"
        );
        // A copy keeps the time of its source.
        assert!(close_in_time(
            fs::metadata(&edited).unwrap().modified().unwrap(),
            fs::metadata(to.join("shared/libraries/a/lib.jar"))
                .unwrap()
                .modified()
                .unwrap()
        ));
    }

    #[test]
    fn times_within_two_seconds_count_as_equal() {
        let now = SystemTime::now();
        assert!(close_in_time(now, now + Duration::from_secs(2)));
        assert!(close_in_time(now + Duration::from_secs(2), now));
        assert!(!close_in_time(now, now + Duration::from_secs(3)));
    }

    #[test]
    fn a_file_edited_after_the_copy_keeps_the_old_folder() {
        let tmp = tempfile::tempdir().unwrap();
        let default = tmp.path().join("default");
        data(&default);
        let to = tmp.path().join("D/Arctic");
        move_data(&default, &default, &to, &|_, _| {}).unwrap();
        // Same size, newer: the copy is stale.
        let old = default.join("shared/libraries/a/lib.jar");
        fs::write(&old, b"JAR").unwrap();
        set_mtime(&old, later(&old));
        let Some(MoveOutcome::Kept { reason, .. }) = finish_move(&to) else {
            panic!("kept")
        };
        assert!(reason.contains("lib.jar"), "{reason}");
        assert!(old.is_file() && default.join("profiles.json").is_file());
        assert!(to.join(CLEANUP_FILE).is_file());
        // Copied again, it checks out.
        fs::copy(&old, to.join("shared/libraries/a/lib.jar")).unwrap();
        keep_modified_time(&old, &to.join("shared/libraries/a/lib.jar"));
        assert!(matches!(
            finish_move(&to),
            Some(MoveOutcome::Removed { .. })
        ));
    }

    /// A finished move with the old process still saving: `profiles.json` rewritten in the old
    /// folder after the last pass.
    fn moved_then_saved(tmp: &Path) -> (PathBuf, PathBuf) {
        let default = tmp.join("default");
        data(&default);
        let to = tmp.join("D/Arctic");
        move_data(&default, &default, &to, &|_, _| {}).unwrap();
        (default, to)
    }

    #[test]
    fn an_old_state_file_newer_than_the_copy_is_saved_aside_and_the_old_folder_removed() {
        let tmp = tempfile::tempdir().unwrap();
        let (default, to) = moved_then_saved(tmp.path());
        fs::write(default.join("profiles.json"), b"{\"late\":1}").unwrap();
        set_mtime(
            &default.join("profiles.json"),
            later(&to.join("profiles.json")),
        );
        // A name already taken in the backup folder is not overwritten.
        fs::create_dir_all(to.join(BACKUP_DIR)).unwrap();
        fs::write(to.join(BACKUP_DIR).join("profiles.json"), b"earlier").unwrap();
        let Some(MoveOutcome::Removed { backed_up, .. }) = finish_move(&to) else {
            panic!("not removed");
        };
        assert_eq!(backed_up, 1);
        assert!(!default.join("profiles.json").exists());
        assert_eq!(
            fs::read(to.join(BACKUP_DIR).join("profiles.json")).unwrap(),
            b"earlier"
        );
        assert_eq!(
            fs::read(to.join(BACKUP_DIR).join("profiles.json.1")).unwrap(),
            b"{\"late\":1}"
        );
    }

    #[test]
    fn a_state_file_missing_from_the_copy_is_saved_aside() {
        let tmp = tempfile::tempdir().unwrap();
        let (default, to) = moved_then_saved(tmp.path());
        let rel = Path::new("profiles/default/instances/vanilla/instance.json");
        fs::write(default.join(rel), b"{\"id\":\"vanilla\"}").unwrap();
        let Some(MoveOutcome::Removed { backed_up, .. }) = finish_move(&to) else {
            panic!("not removed");
        };
        assert_eq!(backed_up, 1);
        assert_eq!(
            fs::read(to.join(BACKUP_DIR).join(rel)).unwrap(),
            b"{\"id\":\"vanilla\"}"
        );
        assert!(!default.join(rel).exists());
    }

    #[test]
    fn a_state_file_not_newer_than_the_copy_is_not_saved_aside() {
        let tmp = tempfile::tempdir().unwrap();
        let (default, to) = moved_then_saved(tmp.path());
        fs::write(default.join("profiles.json"), b"{\"older\":1}").unwrap();
        set_mtime(
            &default.join("profiles.json"),
            SystemTime::UNIX_EPOCH + Duration::from_secs(5000),
        );
        let Some(MoveOutcome::Removed { backed_up, .. }) = finish_move(&to) else {
            panic!("not removed");
        };
        assert_eq!(backed_up, 0);
        assert!(!to.join(BACKUP_DIR).exists());
        assert!(!default.join("profiles.json").exists());
    }

    #[test]
    fn a_state_file_that_cannot_be_saved_aside_keeps_the_old_folder_untouched() {
        let tmp = tempfile::tempdir().unwrap();
        let (default, to) = moved_then_saved(tmp.path());
        fs::write(default.join("profiles.json"), b"{\"late\":1}").unwrap();
        set_mtime(
            &default.join("profiles.json"),
            later(&to.join("profiles.json")),
        );
        let failing = |_: &Path, _: &Path| -> io::Result<u64> { Err(busy()) };
        let Some(MoveOutcome::Kept { reason, .. }) = finish_move_with(&to, &failing) else {
            panic!("not kept");
        };
        assert!(reason.contains("profiles.json"), "{reason}");
        assert_eq!(
            fs::read(default.join("profiles.json")).unwrap(),
            b"{\"late\":1}"
        );
        assert!(default.join("shared/libraries/a/lib.jar").exists());
        assert!(move_pending(&to));
        // The next start, with a working copy, finishes it.
        assert!(matches!(
            finish_move(&to),
            Some(MoveOutcome::Removed { backed_up: 1, .. })
        ));
    }

    #[test]
    fn an_instance_deleted_during_the_move_does_not_come_back_in_the_copy() {
        let tmp = tempfile::tempdir().unwrap();
        let default = tmp.path().join("default");
        data(&default);
        let dir = default.join("profiles/default/instances/gone");
        fs::create_dir_all(&dir).unwrap();
        fs::write(dir.join("instance.json"), b"{\"id\":\"gone\"}").unwrap();
        let to = tmp.path().join("D/Arctic");
        let copy = |from: &Path, dst: &Path| {
            let n = fs::copy(from, dst)?;
            if from.ends_with("lib.jar") {
                fs::remove_dir_all(&dir).unwrap();
            }
            Ok(n)
        };
        move_data_with(&default, &default, &to, &|_, _| {}, &quick(&copy)).unwrap();
        assert!(
            !to.join("profiles/default/instances/gone/instance.json")
                .exists()
        );
        assert!(matches!(
            finish_move(&to),
            Some(MoveOutcome::Removed { .. })
        ));
    }

    #[test]
    fn state_files_in_non_utf8_named_folders_are_found() {
        #[cfg(unix)]
        {
            use std::os::unix::ffi::OsStrExt;
            let tmp = tempfile::tempdir().unwrap();
            let name = std::ffi::OsStr::from_bytes(b"inst-\xff");
            let dir = tmp.path().join("instances").join(name);
            // macOS (APFS/HFS+) rejects non-UTF-8 names with EILSEQ; nothing to test there.
            if fs::create_dir_all(&dir).is_err() {
                return;
            }
            fs::write(dir.join("instance.json"), b"{}").unwrap();
            let found = state_files(tmp.path());
            assert!(
                found.contains(&Path::new("instances").join(name).join("instance.json")),
                "{found:?}"
            );
        }
    }

    #[test]
    fn a_state_file_changed_during_the_copy_is_carried_by_the_last_pass() {
        let tmp = tempfile::tempdir().unwrap();
        let default = tmp.path().join("default");
        data(&default);
        let inner = default.join("profiles/default/instances/vanilla/minecraft");
        let instance = default.join("profiles/default/instances/vanilla/instance.json");
        let json = |extra: &str| {
            serde_json::json!({"id": "vanilla", "game_folder": inner, "extra": extra}).to_string()
        };
        fs::write(&instance, json("")).unwrap();
        let to = tmp.path().join("D/Arctic");
        let copy = |from: &Path, dst: &Path| {
            let n = fs::copy(from, dst)?;
            if from.ends_with("lib.jar") {
                // After profiles.json and instance.json were copied (shared/ goes last).
                fs::write(default.join("profiles.json"), b"{\"late\":true}").unwrap();
                fs::write(&instance, json("saved late")).unwrap();
            }
            Ok(n)
        };
        move_data_with(&default, &default, &to, &|_, _| {}, &quick(&copy)).unwrap();
        assert_eq!(
            fs::read(to.join("profiles.json")).unwrap(),
            b"{\"late\":true}"
        );
        let text = fs::read_to_string(to.join("profiles/default/instances/vanilla/instance.json"))
            .unwrap();
        let v: serde_json::Value = serde_json::from_str(&text).unwrap();
        assert_eq!(v["extra"], "saved late");
        assert_eq!(
            PathBuf::from(v["game_folder"].as_str().unwrap()),
            to.join("profiles/default/instances/vanilla/minecraft")
        );
        assert!(matches!(
            finish_move(&to),
            Some(MoveOutcome::Removed { .. })
        ));
    }

    #[test]
    fn only_arctics_own_state_files_are_lenient() {
        for yes in [
            "profiles.json",
            "msa.json",
            "profiles/p/settings.json",
            "profiles/p/accounts.json",
            "profiles/p/proxy.json",
            "profiles/p/instances/i/instance.json",
            "instances/i/instance.json",
        ] {
            assert!(is_state(Path::new(yes)), "{yes}");
        }
        for no in [
            "config/foo/settings.json",
            "profiles/p/instances/i/minecraft/config/foo/settings.json",
            "profiles/p/instances/i/minecraft/settings.json",
            "shared/settings.json",
            "profiles/p/instances/i/minecraft/instance.json",
        ] {
            assert!(!is_state(Path::new(no)), "{no}");
        }
        let tmp = tempfile::tempdir().unwrap();
        let default = tmp.path().join("default");
        data(&default);
        let cfg = default.join("profiles/default/instances/vanilla/minecraft/config/foo");
        fs::create_dir_all(&cfg).unwrap();
        fs::write(cfg.join("settings.json"), b"{\"a\": 1}").unwrap();
        let to = tmp.path().join("D/Arctic");
        move_data(&default, &default, &to, &|_, _| {}).unwrap();
        fs::write(
            to.join("profiles/default/instances/vanilla/minecraft/config/foo/settings.json"),
            b"{",
        )
        .unwrap();
        let Some(MoveOutcome::Kept { reason, .. }) = finish_move(&to) else {
            panic!("kept")
        };
        assert!(reason.contains("settings.json"), "{reason}");
    }

    fn read_only(path: &Path, on: bool) {
        let mut perms = fs::metadata(path).unwrap().permissions();
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            perms.set_mode(if on { 0o444 } else { 0o644 });
        }
        #[cfg(not(unix))]
        #[allow(clippy::permissions_set_readonly_false)]
        perms.set_readonly(on);
        fs::set_permissions(path, perms).unwrap();
    }

    #[test]
    fn a_read_only_old_file_copies_verifies_and_resumes_and_an_edit_is_recopied() {
        let tmp = tempfile::tempdir().unwrap();
        let (default, to) = stopped_move(tmp.path());
        let ro = default.join("shared/ro.dat");
        fs::write(&ro, b"old").unwrap();
        // Root (and Windows) can write to a read-only file: the test would pass vacuously.
        read_only(&ro, true);
        let writable = fs::OpenOptions::new().write(true).open(&ro).is_ok();
        read_only(&ro, false);
        if writable {
            return;
        }
        set_mtime(&ro, SystemTime::UNIX_EPOCH + Duration::from_secs(5000));
        read_only(&ro, true);
        // First resume copies it (and the locked file); a second skips both.
        let copied = copied_in_resume(&default, &to);
        assert!(copied.contains(&ro), "{copied:?}");
        read_only(&to.join("shared/ro.dat"), false);
        assert_eq!(fs::read(to.join("shared/ro.dat")).unwrap(), b"old");
        assert!(close_in_time(
            fs::metadata(&ro).unwrap().modified().unwrap(),
            fs::metadata(to.join("shared/ro.dat"))
                .unwrap()
                .modified()
                .unwrap()
        ));
        // A resumed move into a finished copy skips it (set up a fresh resume).
        fs::write(to.join(MARKER_FILE), default.to_string_lossy().as_bytes()).unwrap();
        read_only(&to.join("shared/ro.dat"), true);
        let copied = copied_in_resume(&default, &to);
        assert!(!copied.contains(&ro), "unchanged file skipped: {copied:?}");

        // Edited after the copy (same size, newer): recopied over the read-only copy.
        read_only(&ro, false);
        fs::write(&ro, b"NEW").unwrap();
        set_mtime(&ro, later(&ro));
        read_only(&ro, true);
        fs::write(to.join(MARKER_FILE), default.to_string_lossy().as_bytes()).unwrap();
        let copied = copied_in_resume(&default, &to);
        assert!(copied.contains(&ro), "{copied:?}");
        assert_eq!(fs::read(to.join("shared/ro.dat")).unwrap(), b"NEW");
        read_only(&ro, false);
    }

    #[test]
    fn a_copy_is_not_older_than_its_source_but_may_be_newer() {
        let tmp = tempfile::tempdir().unwrap();
        let src = tmp.path().join("a");
        let dst = tmp.path().join("b");
        fs::write(&src, b"x").unwrap();
        fs::write(&dst, b"x").unwrap();
        let stamp = Stamp::of(&fs::metadata(&src).unwrap());
        // The time couldn't be copied: the copy is newer, which is fine.
        set_mtime(&dst, later(&src));
        assert!(stamp.matches(&dst));
        // The source was edited after the copy.
        set_mtime(&src, later(&src) + Duration::from_secs(3600));
        let edited = Stamp::of(&fs::metadata(&src).unwrap());
        assert!(!edited.matches(&dst));
        assert!(!Stamp { size: 2, ..stamp }.matches(&dst));
    }

    #[test]
    fn only_a_move_of_the_data_folder_treats_logs_as_live() {
        let tmp = tempfile::tempdir().unwrap();
        let from = tmp.path().join("instance");
        fs::create_dir_all(from.join("logs")).unwrap();
        fs::write(from.join("logs/latest.log"), b"log").unwrap();
        fs::write(from.join("options.txt"), b"o").unwrap();
        let deny = |from: &Path, to: &Path| {
            if from.ends_with("latest.log") {
                return Err(io::Error::from(io::ErrorKind::PermissionDenied));
            }
            fs::copy(from, to)
        };
        let err = copy_dir_with(&from, &tmp.path().join("copy"), &|_, _| {}, &quick(&deny))
            .unwrap_err()
            .to_string();
        assert!(err.contains("latest.log"), "{err}");
        // The same file in the data folder's own logs doesn't fail a move.
        let default = tmp.path().join("default");
        data(&default);
        fs::create_dir_all(default.join("logs")).unwrap();
        fs::write(default.join("logs/latest.log"), b"log").unwrap();
        move_data_with(
            &default,
            &default,
            &tmp.path().join("D/Arctic"),
            &|_, _| {},
            &quick(&deny),
        )
        .unwrap();
    }

    /// A move whose pointer reads back wrong; `from` is the folder in use.
    fn rolled_back(tmp: &Path, from: &Path, default: &Path) -> PathBuf {
        let to = tmp.join("D/Arctic");
        let env = Env {
            copy: &|f, t| fs::copy(f, t),
            free_space: &|_| None,
            pause: Duration::ZERO,
            read_back: &|_| Some(PathBuf::from("/nonsense")),
        };
        let err = move_data_with(default, from, &to, &|_, _| {}, &env)
            .unwrap_err()
            .to_string();
        assert!(err.contains("next start still uses"), "{err}");
        assert_ne!(chosen(default), Some(to.clone()));
        assert!(!to.join(CLEANUP_FILE).exists(), "no cleanup is pending");
        assert!(from.join("profiles.json").is_file());
        assert_eq!(inspect_for(&to, from), Target::Resumable, "retry continues");
        to
    }

    #[test]
    fn a_pointer_that_reads_back_wrong_is_rolled_back_to_the_folder_in_use() {
        let tmp = tempfile::tempdir().unwrap();
        let default = tmp.path().join("default");
        let current = tmp.path().join("current");
        data(&current);
        set_chosen(&default, &current).unwrap();
        rolled_back(tmp.path(), &current, &default);
        assert_eq!(chosen(&default), Some(current));
    }

    #[test]
    fn a_pointer_that_reads_back_wrong_from_the_default_leaves_no_pointer() {
        let tmp = tempfile::tempdir().unwrap();
        let default = tmp.path().join("default");
        data(&default);
        rolled_back(tmp.path(), &default, &default);
        assert_eq!(chosen(&default), None);
        assert!(!default.join(LOCATION_FILE).exists());
    }

    #[test]
    fn finish_move_deletes_only_what_arctic_owns_there() {
        let tmp = tempfile::tempdir().unwrap();
        let default = tmp.path().join("default");
        data(&default);
        fs::create_dir_all(default.join("logs")).unwrap();
        fs::write(default.join("logs/launcher.log"), b"log").unwrap();
        let to = tmp.path().join("D/Arctic");
        move_data(&default, &default, &to, &|_, _| {}).unwrap();

        // A file that came after the copy was checked is in no copy: nothing at all is deleted.
        let late = default.join("shared/notes.txt");
        fs::write(&late, b"mine").unwrap();
        let Some(MoveOutcome::Kept { reason, .. }) = finish_move(&to) else {
            panic!("kept")
        };
        assert!(reason.contains("notes.txt"), "{reason}");
        assert!(default.join("profiles.json").is_file() && late.is_file());
        fs::remove_file(&late).unwrap();

        // A link to a folder of the player's own is left alone (and not followed).
        #[cfg(unix)]
        {
            let theirs = tmp.path().join("theirs");
            fs::create_dir_all(&theirs).unwrap();
            fs::write(theirs.join("thesis.docx"), b"mine").unwrap();
            std::os::unix::fs::symlink(&theirs, default.join("shared/theirs")).unwrap();
            let Some(MoveOutcome::Kept { old, reason }) = finish_move(&to) else {
                panic!("kept")
            };
            assert_eq!(old, default);
            assert!(reason.contains("shared"), "{reason}");
            assert_eq!(fs::read(theirs.join("thesis.docx")).unwrap(), b"mine");
            assert!(default.join("shared/theirs").exists());
            // Arctic's own files, the cache and the logs are gone.
            assert!(!default.join("profiles.json").exists());
            assert!(!default.join("shared/libraries").exists());
            assert!(!default.join("profiles").exists());
            assert!(!default.join("cache").exists() && !default.join("logs").exists());
            assert!(!to.join(CLEANUP_FILE).exists(), "nothing more to retry");
        }
    }

    #[test]
    fn progress_never_passes_the_total() {
        let tmp = tempfile::tempdir().unwrap();
        let default = tmp.path().join("default");
        data(&default);
        let to = tmp.path().join("D/Arctic");
        let over = std::cell::Cell::new(false);
        let copy = |from: &Path, to: &Path| {
            // The launcher keeps writing: more arrives than was counted.
            let n = fs::copy(from, to)?;
            Ok(n + 10)
        };
        move_data_with(
            &default,
            &default,
            &to,
            &|done, total| over.set(over.get() || done > total),
            &quick(&copy),
        )
        .unwrap();
        assert!(!over.get());
    }

    #[test]
    fn a_file_that_is_busy_for_a_moment_is_retried() {
        let tmp = tempfile::tempdir().unwrap();
        let default = tmp.path().join("default");
        data(&default);
        let to = tmp.path().join("D/Arctic");
        let fails = RefCell::new(0);
        let copy = |from: &Path, to: &Path| {
            if from.ends_with("lib.jar") && *fails.borrow() < 2 {
                *fails.borrow_mut() += 1;
                return Err(busy());
            }
            fs::copy(from, to)
        };
        move_data_with(&default, &default, &to, &|_, _| {}, &quick(&copy)).unwrap();
        assert_eq!(*fails.borrow(), 2);
        assert!(to.join("shared/libraries/a/lib.jar").is_file());
    }

    #[test]
    fn open_logs_and_the_port_file_never_fail_a_move() {
        let tmp = tempfile::tempdir().unwrap();
        let default = tmp.path().join("default");
        data(&default);
        fs::create_dir_all(default.join("logs")).unwrap();
        fs::write(default.join("logs/launcher.log"), b"log").unwrap();
        fs::write(default.join(PORT_FILE), b"1234 token").unwrap();
        let to = tmp.path().join("D/Arctic");
        let seen = RefCell::new(Vec::new());
        let copy = |from: &Path, to: &Path| {
            seen.borrow_mut().push(from.to_path_buf());
            if from.ends_with("launcher.log") {
                return Err(io::Error::from(io::ErrorKind::PermissionDenied));
            }
            fs::copy(from, to)
        };
        move_data_with(&default, &default, &to, &|_, _| {}, &quick(&copy)).unwrap();
        assert!(!to.join(PORT_FILE).exists());
        assert!(!seen.borrow().iter().any(|f| f.ends_with(PORT_FILE)));
        assert!(!to.join("logs/launcher.log").exists());
        assert!(to.join("profiles.json").is_file());
        // Nor does it matter to the check before the old folder goes.
        assert!(matches!(
            finish_move(&to),
            Some(MoveOutcome::Removed { .. })
        ));
    }

    #[test]
    fn a_busy_drive_root_or_crowded_folder_gets_an_arctic_folder_inside() {
        let tmp = tempfile::tempdir().unwrap();
        let crowded = tmp.path().join("Documents");
        fs::create_dir_all(&crowded).unwrap();
        fs::write(crowded.join("thesis.docx"), b"x").unwrap();
        assert_eq!(
            resolve_destination(&crowded),
            crowded.join("ArcticLauncher")
        );
        let empty = tmp.path().join("empty");
        fs::create_dir_all(&empty).unwrap();
        assert_eq!(resolve_destination(&empty), empty);
        let own = tmp.path().join("ArcticLauncher");
        fs::create_dir_all(&own).unwrap();
        assert_eq!(resolve_destination(&own), own);
        let arctic = tmp.path().join("Elsewhere");
        data(&arctic);
        assert_eq!(resolve_destination(&arctic), arctic, "use these files");
        // A folder that already holds an unfinished move is continued.
        fs::write(empty.join(MARKER_FILE), b"/old").unwrap();
        assert_eq!(resolve_destination(&empty), empty);
        #[cfg(windows)]
        assert_eq!(
            resolve_destination(Path::new(r"E:\")),
            Path::new(r"E:\ArcticLauncher")
        );
        #[cfg(not(windows))]
        assert_eq!(
            resolve_destination(Path::new("/")),
            Path::new("/ArcticLauncher")
        );
    }

    #[test]
    fn the_old_folder_stays_until_the_new_one_matches_it() {
        let tmp = tempfile::tempdir().unwrap();
        let default = tmp.path().join("default");
        data(&default);
        fs::create_dir_all(default.join("logs")).unwrap();
        fs::write(default.join("logs/launcher.log"), b"log").unwrap();
        let to = tmp.path().join("D/Arctic");
        move_data(&default, &default, &to, &|_, _| {}).unwrap();
        let lib = to.join("shared/libraries/a/lib.jar");
        let kept = fs::read(&lib).unwrap();

        fs::remove_file(&lib).unwrap();
        let Some(MoveOutcome::Kept { reason, .. }) = finish_move(&to) else {
            panic!("kept")
        };
        assert!(reason.contains("lib.jar"), "{reason}");
        assert!(default.join("shared/libraries/a/lib.jar").is_file());
        assert!(to.join(CLEANUP_FILE).is_file(), "the note stays");

        fs::write(&lib, b"jar but longer").unwrap();
        assert!(matches!(finish_move(&to), Some(MoveOutcome::Kept { .. })));
        assert!(default.join("profiles.json").is_file());

        // The cache and live files (not in the new folder) don't count; a match deletes.
        fs::write(&lib, kept).unwrap();
        let Some(MoveOutcome::Removed { files, .. }) = finish_move(&to) else {
            panic!("removed")
        };
        assert!(files >= 3);
        assert!(!default.join("shared").exists());
        assert!(!default.join("logs").exists());
        assert!(default.join(LOCATION_FILE).is_file());
    }

    #[test]
    fn too_little_free_space_stops_the_move_before_it_starts() {
        let tmp = tempfile::tempdir().unwrap();
        let default = tmp.path().join("default");
        data(&default);
        let to = tmp.path().join("E/ArcticLauncher");
        let env = Env {
            copy: &|f, t| fs::copy(f, t),
            free_space: &|_| Some(2),
            pause: Duration::ZERO,
            read_back: &chosen,
        };
        let err = move_data_with(&default, &default, &to, &|_, _| {}, &env)
            .unwrap_err()
            .to_string();
        assert!(
            err.contains("needs") && err.contains("only") && err.contains("GB"),
            "{err}"
        );
        assert!(!to.exists(), "nothing created");
        assert!(default.join("profiles.json").is_file());
        // Unknown free space doesn't block.
        let env = Env {
            copy: &|f, t| fs::copy(f, t),
            free_space: &|_| None,
            pause: Duration::ZERO,
            read_back: &chosen,
        };
        move_data_with(&default, &default, &to, &|_, _| {}, &env).unwrap();
    }

    #[test]
    fn real_free_space_is_known_for_a_folder_that_does_not_exist_yet() {
        let tmp = tempfile::tempdir().unwrap();
        assert!(free_space(&tmp.path().join("not/yet")).is_some_and(|b| b > 0));
    }

    #[test]
    fn game_folders_inside_the_old_folder_follow_the_move_and_outside_ones_are_reported() {
        let tmp = tempfile::tempdir().unwrap();
        let default = tmp.path().join("default");
        data(&default);
        let elsewhere = tmp.path().join("worlds-on-d");
        fs::create_dir_all(&elsewhere).unwrap();
        let inner = default.join("profiles/default/instances/inner/minecraft");
        fs::create_dir_all(&inner).unwrap();
        let write = |id: &str, name: &str, folder: &Path| {
            let dir = default.join("profiles/default/instances").join(id);
            fs::create_dir_all(&dir).unwrap();
            let json = serde_json::json!({"id": id, "name": name, "game_folder": folder});
            fs::write(dir.join("instance.json"), json.to_string()).unwrap();
        };
        write("in", "Inside", &inner);
        write("out", "Outside", &elsewhere);
        let found = outside_game_folders(&default);
        assert_eq!(
            found,
            vec![GameFolder {
                instance: "Outside".into(),
                path: elsewhere.clone()
            }]
        );
        let to = tmp.path().join("D/Arctic");
        let report = move_data(&default, &default, &to, &|_, _| {}).unwrap();
        assert_eq!(report.outside, found);
        let read = |id: &str| -> PathBuf {
            let text = fs::read_to_string(
                to.join("profiles/default/instances")
                    .join(id)
                    .join("instance.json"),
            )
            .unwrap();
            let v: serde_json::Value = serde_json::from_str(&text).unwrap();
            PathBuf::from(v["game_folder"].as_str().unwrap())
        };
        assert_eq!(
            read("in"),
            to.join("profiles/default/instances/inner/minecraft")
        );
        assert_eq!(read("out"), elsewhere);
        // The old copy still says where it was; it is removed anyway, and the check lets the
        // rewritten file differ.
        assert!(matches!(
            finish_move(&to),
            Some(MoveOutcome::Removed { .. })
        ));
    }

    #[test]
    fn an_unfinished_move_from_another_folder_is_not_continued() {
        let tmp = tempfile::tempdir().unwrap();
        let default = tmp.path().join("default");
        data(&default);
        let to = tmp.path().join("D");
        fs::create_dir_all(&to).unwrap();
        fs::write(
            to.join(MARKER_FILE),
            tmp.path().join("someone-else").to_string_lossy().as_bytes(),
        )
        .unwrap();
        fs::write(to.join("profiles.json"), b"{}").unwrap();
        assert_eq!(inspect_for(&to, &default), Target::Other);
        assert!(move_data(&default, &default, &to, &|_, _| {}).is_err());
        assert!(to.join(MARKER_FILE).is_file());
    }
}
