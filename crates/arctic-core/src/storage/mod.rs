//! On-disk layout and JSON persistence.
//!
//! ```text
//! <root>                          %LOCALAPPDATA%\ArcticLauncher (default)
//! ├── profiles.json               profile list + active profile
//! ├── profiles/<id>/              everything that belongs to one profile:
//! │   ├── settings.json             settings (no secrets)
//! │   ├── accounts.json             accounts (tokens; local only)
//! │   ├── proxy.json                SOCKS5 proxy (may hold a password; local only)
//! │   ├── instances/<id>/           instance.json + minecraft/ (worlds, mods…)
//! │   └── logs/                     game logs
//! ├── msa.json                    optional local Microsoft client config
//! ├── meta/                       cached Mojang manifests
//! ├── shared/                     content-addressed game files (all profiles)
//! │   ├── versions/<id>/<id>.{json,jar}
//! │   ├── libraries/…             maven layout
//! │   └── assets/{indexes,objects,virtual,log_configs}
//! ├── runtimes/<component>/       managed Java runtimes
//! ├── logs/launcher.log           launcher log
//! └── cache/                      avatars, downloaded updates
//! ```
//!
//! A `DataDirs` is either unscoped (profile paths fall back to the root,
//! used only before profiles are resolved and for migration) or scoped to a
//! profile via [`DataDirs::with_profile`].

use std::fs;
use std::path::{Path, PathBuf};

use serde::Serialize;
use serde::de::DeserializeOwned;

use crate::error::IoContext;
use crate::{Error, Result};

pub mod location;
pub use location::RootSource;

/// Env var to relocate all launcher data (handy for development).
pub const DATA_DIR_ENV: &str = "ARCTIC_DATA_DIR";
/// Marker file next to the executable that enables portable mode.
pub const PORTABLE_MARKER: &str = "portable.txt";
/// Also accepted: Windows Explorer hides extensions, so a file named "portable.txt" there is
/// often really "portable.txt.txt".
const PORTABLE_MARKERS: [&str; 2] = [PORTABLE_MARKER, "portable.txt.txt"];
pub(crate) const DIR_NAME: &str = "ArcticLauncher";

/// Where the data folder is and why: `ARCTIC_DATA_DIR`, then portable mode, then the folder
/// picked in Settings → Storage, then the OS local data dir (not roaming: game files are large).
pub fn root_source() -> Result<RootSource> {
    if let Some(dir) = std::env::var_os(DATA_DIR_ENV) {
        return Ok(RootSource::Env(dir.into()));
    }
    let exe_dir = std::env::current_exe()
        .ok()
        .and_then(|p| p.parent().map(Path::to_path_buf));
    if let Some(exe_dir) = exe_dir
        && is_portable(&exe_dir)
    {
        return Ok(RootSource::Portable(exe_dir.join("data")));
    }
    Ok(location::from_choice(location::default_root()?))
}

/// A portable-mode marker sits in `exe_dir`.
fn is_portable(exe_dir: &Path) -> bool {
    PORTABLE_MARKERS
        .iter()
        .any(|name| exe_dir.join(name).is_file())
}

/// Resolved directory layout. Cheap to clone and pass around.
#[derive(Debug, Clone)]
pub struct DataDirs {
    root: PathBuf,
    /// Where profile-scoped data lives (`root` until a profile is chosen).
    profile_root: PathBuf,
}

impl DataDirs {
    pub fn new(root: impl Into<PathBuf>) -> Self {
        let root = root.into();
        Self {
            profile_root: root.clone(),
            root,
        }
    }

    /// The same layout scoped to profile `id`.
    pub fn with_profile(&self, id: &str) -> Self {
        Self {
            root: self.root.clone(),
            profile_root: self.profiles_dir().join(id),
        }
    }

    /// Resolve the data root (see [`root_source`]).
    pub fn resolve() -> Result<Self> {
        Ok(Self::new(root_source()?.root()))
    }

    /// Create the launcher-wide directories, plus the profile's own ones
    /// when this layout is scoped to a profile.
    pub fn ensure(&self) -> Result<()> {
        let mut dirs = vec![
            self.meta(),
            self.versions(),
            self.libraries(),
            self.assets(),
            self.runtimes(),
            self.launcher_logs(),
            self.cache(),
        ];
        if self.profile_root != self.root {
            dirs.extend([self.instances(), self.logs()]);
        }
        for dir in dirs {
            fs::create_dir_all(&dir).at(&dir)?;
        }
        Ok(())
    }

    pub fn root(&self) -> &Path {
        &self.root
    }
    /// Folder of the current profile (the root when unscoped).
    pub fn profile_root(&self) -> &Path {
        &self.profile_root
    }
    pub fn profiles_file(&self) -> PathBuf {
        self.root.join("profiles.json")
    }
    pub fn profiles_dir(&self) -> PathBuf {
        self.root.join("profiles")
    }
    pub fn settings_file(&self) -> PathBuf {
        self.profile_root.join("settings.json")
    }
    pub fn accounts_file(&self) -> PathBuf {
        self.profile_root.join("accounts.json")
    }
    pub fn proxy_file(&self) -> PathBuf {
        self.profile_root.join("proxy.json")
    }
    pub fn msa_config_file(&self) -> PathBuf {
        self.root.join("msa.json")
    }
    pub fn meta(&self) -> PathBuf {
        self.root.join("meta")
    }
    pub fn shared(&self) -> PathBuf {
        self.root.join("shared")
    }
    pub fn versions(&self) -> PathBuf {
        self.shared().join("versions")
    }
    pub fn version_dir(&self, id: &str) -> PathBuf {
        self.versions().join(id)
    }
    pub fn libraries(&self) -> PathBuf {
        self.shared().join("libraries")
    }
    pub fn assets(&self) -> PathBuf {
        self.shared().join("assets")
    }
    pub fn runtimes(&self) -> PathBuf {
        self.root.join("runtimes")
    }
    pub fn instances(&self) -> PathBuf {
        self.profile_root.join("instances")
    }
    pub fn instance_dir(&self, id: &str) -> PathBuf {
        self.instances().join(id)
    }
    /// Game logs of the current profile.
    pub fn logs(&self) -> PathBuf {
        self.profile_root.join("logs")
    }
    /// Launcher-wide logs (`launcher.log`).
    pub fn launcher_logs(&self) -> PathBuf {
        self.root.join("logs")
    }
    pub fn cache(&self) -> PathBuf {
        self.root.join("cache")
    }
}

/// The previous good copy of a JSON file, kept next to it.
fn backup_path(path: &Path) -> PathBuf {
    let mut name = path.as_os_str().to_os_string();
    name.push(".bak");
    PathBuf::from(name)
}

/// Load JSON from `path`, returning `None` if the file does not exist. A file a crash or a power cut
/// left empty or cut short (it happens to files written just before) is read from its backup instead:
/// better last time's settings, accounts and keys than none.
pub fn load_json<T: DeserializeOwned>(path: &Path) -> Result<Option<T>> {
    match fs::read(path) {
        Ok(bytes) => match serde_json::from_slice(&bytes) {
            Ok(value) => Ok(Some(value)),
            Err(e) => {
                let saved = fs::read(backup_path(path))
                    .ok()
                    .and_then(|b| serde_json::from_slice(&b).ok());
                match saved {
                    Some(value) => {
                        log::warn!("{} is unreadable ({e}); using its backup", path.display());
                        Ok(Some(value))
                    }
                    None => Err(e.into()),
                }
            }
        },
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(Error::io(path, e)),
    }
}

/// Write JSON atomically (temp file + rename) so a crash never leaves a truncated settings/accounts
/// file behind. The data is flushed to disk before the rename (a rename alone can survive a power cut
/// while the new contents don't, which leaves an empty file), and the previous good copy is kept as
/// `<file>.bak`.
pub fn save_json<T: Serialize>(path: &Path, value: &T) -> Result<()> {
    save_json_impl(path, value, false)
}

/// Save secrets with owner-only permissions, including temporary files and backups.
pub(crate) fn save_private_json<T: Serialize>(path: &Path, value: &T) -> Result<()> {
    save_json_impl(path, value, true)
}

fn save_json_impl<T: Serialize>(path: &Path, value: &T, private: bool) -> Result<()> {
    use std::io::Write;
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).at(parent)?;
    }
    // A name of its own for every write: two writers of the same file (a sign-in and a refresh at once)
    // that shared one temp file overwrote each other's half-written data, or one renamed the file out from
    // under the other ("The system cannot find the file specified" at the rename).
    static WRITES: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
    let tmp = {
        let mut name = path.as_os_str().to_os_string();
        name.push(format!(
            ".{}.{}.tmp",
            std::process::id(),
            WRITES.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
        ));
        PathBuf::from(name)
    };
    let create = |path: &Path| -> std::io::Result<fs::File> {
        let mut options = fs::OpenOptions::new();
        options.write(true).create(true).truncate(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
            if private {
                options.mode(0o600);
                if path.exists() {
                    fs::set_permissions(path, fs::Permissions::from_mode(0o600))?;
                }
            }
        }
        #[cfg(not(unix))]
        let _ = private;
        options.open(path)
    };
    let bytes = serde_json::to_vec_pretty(value)?;
    if let Ok(old) = fs::read(path)
        && serde_json::from_slice::<serde::de::IgnoredAny>(&old).is_ok()
        && let Ok(mut backup) = create(&backup_path(path))
    {
        let _ = backup.write_all(&old);
    }
    let mut file = create(&tmp).at(&tmp)?;
    file.write_all(&bytes).at(&tmp)?;
    file.sync_all().at(&tmp)?;
    drop(file);
    let renamed = fs::rename(&tmp, path).at(path);
    if renamed.is_err() {
        let _ = fs::remove_file(&tmp);
    }
    renamed
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn portable_marker_with_or_without_hidden_extension() {
        let dir = tempfile::tempdir().unwrap();
        assert!(!is_portable(dir.path()));
        std::fs::write(dir.path().join("portable.txt.txt"), b"").unwrap();
        assert!(is_portable(dir.path()));
        let other = tempfile::tempdir().unwrap();
        std::fs::write(other.path().join("portable.txt"), b"").unwrap();
        assert!(is_portable(other.path()));
    }

    #[test]
    fn writers_of_one_file_at_once_never_fail_or_mix() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("shared.json");
        let threads: Vec<_> = (0..8u32)
            .map(|t| {
                let path = path.clone();
                std::thread::spawn(move || {
                    for i in 0..40u32 {
                        save_json(&path, &vec![t; 200 + i as usize]).unwrap();
                    }
                })
            })
            .collect();
        for thread in threads {
            thread.join().unwrap();
        }
        let last: Vec<u32> = load_json(&path).unwrap().unwrap();
        // One writer's complete list, not a mix of two.
        assert!(last.iter().all(|n| *n == last[0]));
        let leftovers = std::fs::read_dir(dir.path())
            .unwrap()
            .flatten()
            .filter(|e| e.file_name().to_string_lossy().ends_with(".tmp"))
            .count();
        assert_eq!(leftovers, 0, "no temp files are left behind");
    }

    #[test]
    fn a_file_cut_short_is_read_from_its_backup() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("k.json");
        save_json(&path, &vec![1u32]).unwrap();
        save_json(&path, &vec![1u32, 2]).unwrap();
        // The power went: the file is empty.
        std::fs::write(&path, b"").unwrap();
        assert_eq!(load_json::<Vec<u32>>(&path).unwrap(), Some(vec![1]));
        // No backup and an unreadable file is still an error, not an empty default.
        let lone = dir.path().join("lone.json");
        std::fs::write(&lone, b"{").unwrap();
        assert!(load_json::<Vec<u32>>(&lone).is_err());
    }

    #[test]
    fn json_roundtrip_and_missing_file() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("nested/x.json");
        assert_eq!(load_json::<Vec<u32>>(&path).unwrap(), None);
        save_json(&path, &vec![1u32, 2, 3]).unwrap();
        assert_eq!(load_json::<Vec<u32>>(&path).unwrap(), Some(vec![1, 2, 3]));
    }

    #[test]
    fn layout_is_rooted() {
        let d = DataDirs::new("root");
        assert_eq!(
            d.version_dir("1.21"),
            Path::new("root/shared/versions/1.21")
        );
        assert_eq!(
            d.instance_dir("vanilla"),
            Path::new("root/instances/vanilla")
        );
    }

    #[test]
    fn profile_scoping_splits_shared_and_private_paths() {
        let d = DataDirs::new("root").with_profile("work");
        assert_eq!(
            d.settings_file(),
            Path::new("root/profiles/work/settings.json")
        );
        assert_eq!(
            d.instance_dir("vanilla"),
            Path::new("root/profiles/work/instances/vanilla")
        );
        assert_eq!(d.logs(), Path::new("root/profiles/work/logs"));
        assert_eq!(d.libraries(), Path::new("root/shared/libraries"));
        assert_eq!(d.launcher_logs(), Path::new("root/logs"));
        assert_eq!(d.profiles_file(), Path::new("root/profiles.json"));
    }

    #[test]
    fn ensure_creates_dirs() {
        let dir = tempfile::tempdir().unwrap();
        let d = DataDirs::new(dir.path());
        d.ensure().unwrap();
        assert!(d.libraries().is_dir() && d.runtimes().is_dir());
        assert!(
            !d.instances().exists(),
            "unscoped layout must not create profile dirs"
        );
        let scoped = d.with_profile("p");
        scoped.ensure().unwrap();
        assert!(scoped.instances().is_dir() && scoped.logs().is_dir());
    }
}
