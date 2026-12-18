//! Reserve a game directory for each watched process. The first copy uses the
//! instance's folder. Additional copies have private mods, configs, logs and
//! saves, so they can run other versions without touching files in use.

use std::fs::{self, File, TryLockError};
use std::io::ErrorKind;
use std::path::{Path, PathBuf};

use crate::Result;
use crate::error::IoContext;
use crate::instances::Instance;
use crate::shared::{self, SharedSettings};
use crate::storage::DataDirs;

const LOCK: &str = ".arctic-launch.lock";
const SNAPSHOT: &[&str] = &[
    "mods",
    "config",
    "resourcepacks",
    "shaderpacks",
    "texturepacks",
    "servers.dat",
    "options.txt",
    "optionsof.txt",
    "optionsshaders.txt",
    "arctic-performance.json",
    "arctic-performance-state.json",
    "arctic-performance-forge.json",
    ".arctic-shared-options-projection.json",
];

pub(super) struct GameSession {
    dirs: DataDirs,
    primary: PathBuf,
    game_dir: PathBuf,
    shared: SharedSettings,
    reservation: File,
}

impl GameSession {
    pub(super) fn reserve(
        dirs: &DataDirs,
        instance: &Instance,
        shared: SharedSettings,
        preferred_copy: u32,
    ) -> Result<(Self, u32)> {
        let _sync = shared::lock(dirs)?;
        let primary = instance.game_dir(dirs);
        let copies = dirs.instance_dir(&instance.id).join("copies");
        for copy in preferred_copy.. {
            let game_dir = if copy == 0 {
                primary.clone()
            } else {
                copies.join(copy.to_string())
            };
            if crate::sharing::client::in_use(&game_dir) {
                continue;
            }
            let Some(reservation) = try_reserve_dir(&game_dir)? else {
                continue;
            };
            if copy != 0 {
                snapshot(&primary, &game_dir)?;
            }
            let shared = if instance.own_settings {
                SharedSettings {
                    game: false,
                    client: false,
                    servers: false,
                }
            } else {
                shared
            };
            return Ok((
                Self {
                    dirs: dirs.clone(),
                    primary,
                    game_dir,
                    shared,
                    reservation,
                },
                copy,
            ));
        }
        unreachable!("the number of live game copies cannot exhaust u32")
    }

    pub(super) fn game_dir(&self) -> &Path {
        &self.game_dir
    }

    /// A running primary will save its own options later. Once it has exited,
    /// each finishing copy can safely publish its settings in close order.
    pub(super) fn finish(self) -> Result<()> {
        let _sync = shared::lock(&self.dirs)?;
        if self.game_dir != self.primary
            && let Some(_primary_reservation) = try_reserve_dir(&self.primary)?
            && !crate::sharing::client::in_use(&self.primary)
        {
            shared::save_copy(&self.game_dir, &self.primary, self.shared)?;
        }
        drop(self.reservation);
        shared::sync_locked(&self.dirs, self.shared, None)
    }
}

pub(crate) fn try_reserve_dir(game_dir: &Path) -> Result<Option<File>> {
    let path = game_dir.join(LOCK);
    fs::create_dir_all(game_dir).at(game_dir)?;
    let reservation = File::options()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .open(&path)
        .at(&path)?;
    match reservation.try_lock() {
        Ok(()) => Ok(Some(reservation)),
        Err(TryLockError::WouldBlock) => Ok(None),
        Err(TryLockError::Error(e)) => Err(crate::Error::io(&path, e)),
    }
}

pub(crate) fn in_use(game_dir: &Path) -> bool {
    let path = game_dir.join(LOCK);
    match File::options().read(true).write(true).open(path) {
        Ok(file) => file.try_lock().is_err(),
        Err(e) => e.kind() != ErrorKind::NotFound,
    }
}

fn snapshot(primary: &Path, game_dir: &Path) -> Result<()> {
    let stage = tempfile::tempdir_in(game_dir).at(game_dir)?;
    for name in SNAPSHOT {
        let from = primary.join(name);
        let to = stage.path().join(name);
        if !from.exists() {
            continue;
        }
        if *name == "config" {
            snapshot_config(&from, &to)?;
        } else {
            crate::instances::copy_entry(&from, &to)?;
        }
    }
    for name in SNAPSHOT {
        let to = game_dir.join(name);
        match fs::symlink_metadata(&to) {
            Ok(meta) if meta.is_dir() => fs::remove_dir_all(&to).at(&to)?,
            Ok(_) => fs::remove_file(&to).at(&to)?,
            Err(e) if e.kind() == ErrorKind::NotFound => {}
            Err(e) => return Err(crate::Error::io(&to, e)),
        }
        let staged = stage.path().join(name);
        if staged.exists() {
            fs::rename(staged, &to).at(&to)?;
        }
    }
    Ok(())
}

/// Sodium keeps its config read-only after failing to parse `sodium-options.json`, then crashes
/// the game when it saves (crash #1095). Move a file that isn't a JSON object aside so Sodium
/// writes fresh defaults. Valid files are untouched; any I/O trouble is only logged.
pub(super) fn repair_sodium_options(config_dir: &Path) {
    let path = config_dir.join("sodium-options.json");
    let corrupt = match fs::read(&path) {
        Ok(bytes) => !sodium_can_read(&bytes),
        Err(e) if e.kind() == ErrorKind::NotFound => return,
        Err(e) => {
            log::warn!("couldn't check {}: {e}", path.display());
            return;
        }
    };
    if !corrupt {
        return;
    }
    let stamp = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_secs());
    for n in 0u32..100 {
        let suffix = if n == 0 {
            String::new()
        } else {
            format!("-{n}")
        };
        let backup = config_dir.join(format!("sodium-options.json.corrupt-{stamp}{suffix}"));
        if backup.symlink_metadata().is_ok() {
            continue;
        }
        match fs::rename(&path, &backup) {
            Ok(()) => log::warn!(
                "{} isn't valid JSON; moved it to {} so Sodium recreates it",
                path.display(),
                backup.display()
            ),
            Err(e) => log::warn!("couldn't move aside corrupt {}: {e}", path.display()),
        }
        return;
    }
    log::warn!("too many backups of {}; leaving it", path.display());
}

/// Whether Sodium's Gson would read `bytes` as an options object: a leading UTF-8 BOM is skipped,
/// and Gson's lenient reader allows comments and trailing commas. Trailing content after the
/// object makes Gson fail ("not fully consumed"), as it does here. Other lenient forms (single
/// quotes, unquoted names) are not recognised; such a file is moved aside, never lost.
fn sodium_can_read(bytes: &[u8]) -> bool {
    let bytes = bytes.strip_prefix(b"\xEF\xBB\xBF").unwrap_or(bytes);
    let is_object =
        |b: &[u8]| serde_json::from_slice::<serde_json::Value>(b).is_ok_and(|v| v.is_object());
    if is_object(bytes) {
        return true;
    }
    let Ok(text) = std::str::from_utf8(bytes) else {
        return false;
    };
    is_object(strip_lenient_json(text).as_bytes())
}

/// Drop `//`, `#` and `/* */` comments and commas before a closing bracket, outside strings.
fn strip_lenient_json(text: &str) -> String {
    let chars: Vec<char> = text.chars().collect();
    let mut out = String::with_capacity(text.len());
    let (mut i, mut in_string) = (0, false);
    while i < chars.len() {
        let c = chars[i];
        if in_string {
            out.push(c);
            if c == '\\' && i + 1 < chars.len() {
                out.push(chars[i + 1]);
                i += 1;
            } else if c == '"' {
                in_string = false;
            }
        } else if c == '"' {
            in_string = true;
            out.push(c);
        } else if c == '#' || (c == '/' && chars.get(i + 1) == Some(&'/')) {
            while i < chars.len() && chars[i] != '\n' {
                i += 1;
            }
            continue;
        } else if c == '/' && chars.get(i + 1) == Some(&'*') {
            i += 2;
            while i < chars.len() && !(chars[i] == '*' && chars.get(i + 1) == Some(&'/')) {
                i += 1;
            }
            i += 2;
            out.push(' ');
            continue;
        } else if c == ','
            && matches!(
                chars[i + 1..].iter().find(|c| !c.is_whitespace()),
                Some('}' | ']')
            )
        {
            // trailing comma: dropped
        } else {
            out.push(c);
        }
        i += 1;
    }
    out
}

fn snapshot_config(from: &Path, to: &Path) -> Result<()> {
    repair_sodium_options(from);
    fs::create_dir_all(to).at(to)?;
    for entry in fs::read_dir(from).at(from)? {
        let entry = entry.at(from)?;
        let name = entry.file_name();
        let name_text = name.to_string_lossy();
        if name_text == "arctic.lock" || name_text.starts_with("arctic-session.json") {
            continue;
        }
        match crate::instances::copy_entry(&entry.path(), &to.join(name)) {
            Err(crate::Error::Io { source, .. })
                if source.kind() == ErrorKind::NotFound
                    || (cfg!(windows) && matches!(source.raw_os_error(), Some(32 | 33))) => {}
            result => result?,
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn corrupt_backups(dir: &Path) -> Vec<PathBuf> {
        fs::read_dir(dir)
            .unwrap()
            .map(|e| e.unwrap().path())
            .filter(|p| {
                p.file_name()
                    .unwrap()
                    .to_string_lossy()
                    .starts_with("sodium-options.json.corrupt-")
            })
            .collect()
    }

    #[test]
    fn sodium_options_repair_moves_only_non_object_json() {
        let valid = r#"{"quality":{"x":1}}"#;
        let temp = tempfile::tempdir().unwrap();
        let file = temp.path().join("sodium-options.json");
        repair_sodium_options(temp.path()); // missing: no-op
        assert!(corrupt_backups(temp.path()).is_empty());
        fs::write(&file, valid).unwrap();
        repair_sodium_options(temp.path());
        assert_eq!(fs::read_to_string(&file).unwrap(), valid);
        assert!(corrupt_backups(temp.path()).is_empty());

        for (n, bad) in ["\"just a string\"", "{not json", "", "[1]", "null"]
            .into_iter()
            .enumerate()
        {
            fs::write(&file, bad).unwrap();
            repair_sodium_options(temp.path());
            assert!(!file.exists(), "{bad:?}");
            let backups = corrupt_backups(temp.path());
            assert_eq!(backups.len(), n + 1, "{bad:?}");
            assert!(
                backups
                    .iter()
                    .any(|b| fs::read_to_string(b).unwrap() == bad)
            );
        }
    }

    #[test]
    fn sodium_options_bom_comments_and_trailing_content() {
        let temp = tempfile::tempdir().unwrap();
        let file = temp.path().join("sodium-options.json");
        for ok in [
            &b"\xEF\xBB\xBF{\"a\":1}"[..],
            b"{\"a\":1,}",
            b"// hi\n{\"a\":\"//x\", /* c */ \"b\":[1,2,],}",
        ] {
            fs::write(&file, ok).unwrap();
            repair_sodium_options(temp.path());
            assert_eq!(fs::read(&file).unwrap(), ok);
            assert!(corrupt_backups(temp.path()).is_empty());
        }
        for (n, bad) in [
            &b"{\"a\":1} extra"[..],
            b"{\"a\":1}{\"b\":2}",
            b"\xEF\xBB\xBF\"str\"",
            b"\xFF\xFEgarbage",
            b"   ",
        ]
        .into_iter()
        .enumerate()
        {
            fs::write(&file, bad).unwrap();
            repair_sodium_options(temp.path());
            assert!(!file.exists(), "{bad:?}");
            assert_eq!(corrupt_backups(temp.path()).len(), n + 1);
        }
    }

    #[test]
    fn snapshot_config_repairs_primary_and_copy() {
        let temp = tempfile::tempdir().unwrap();
        let from = temp.path().join("primary/config");
        let to = temp.path().join("copy/config");
        fs::create_dir_all(&from).unwrap();
        fs::write(from.join("sodium-options.json"), "\"oops\"").unwrap();
        fs::write(from.join("other.json"), "{}").unwrap();
        snapshot_config(&from, &to).unwrap();
        assert!(!from.join("sodium-options.json").exists());
        assert!(!to.join("sodium-options.json").exists());
        assert_eq!(corrupt_backups(&from).len(), 1);
        assert!(to.join("other.json").exists());

        // A corrupt file that reached a copy directory is repaired too.
        fs::write(to.join("sodium-options.json"), "").unwrap();
        repair_sodium_options(&to);
        assert!(!to.join("sodium-options.json").exists());
        // The earlier backup was copied along with the rest of the config.
        assert_eq!(corrupt_backups(&to).len(), 2);
    }

    #[test]
    fn copies_isolate_logs_and_mods_and_the_last_close_keeps_its_options() {
        let temp = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(temp.path());
        let instance = crate::instances::load_default(&dirs).unwrap();
        let shared = SharedSettings::default();
        let reserve = || GameSession::reserve(&dirs, &instance, shared, 0).unwrap();
        let primary_dir = instance.game_dir(&dirs);
        let write_options = |dir: &Path, volume: &str| {
            fs::write(
                dir.join("options.txt"),
                format!("soundCategory_master:{volume}\n"),
            )
            .unwrap();
        };
        let read_options = || fs::read_to_string(primary_dir.join("options.txt")).unwrap();

        let (primary, slot) = reserve();
        assert_eq!(slot, 0);
        fs::create_dir_all(primary_dir.join("mods")).unwrap();
        fs::create_dir_all(primary_dir.join("logs")).unwrap();
        fs::create_dir_all(primary_dir.join("saves")).unwrap();
        fs::write(primary_dir.join("mods/performance.jar"), b"modern").unwrap();
        fs::write(primary_dir.join("logs/latest.log"), b"primary only").unwrap();
        write_options(&primary_dir, "0.5");

        let (copy, slot) = reserve();
        assert_eq!(slot, 1);
        assert!(!copy.game_dir().join("logs/latest.log").exists());
        assert!(!copy.game_dir().join("saves").exists());
        let copy_mod = copy.game_dir().join("mods/performance.jar");
        assert_eq!(fs::read(&copy_mod).unwrap(), b"modern");
        fs::write(&copy_mod, b"legacy").unwrap();
        assert_eq!(
            fs::read(primary_dir.join("mods/performance.jar")).unwrap(),
            b"modern"
        );
        write_options(copy.game_dir(), "0.2");
        write_options(&primary_dir, "0.8");
        primary.finish().unwrap();
        assert_eq!(read_options(), "soundCategory_master:0.8\n");
        copy.finish().unwrap();
        assert_eq!(read_options(), "soundCategory_master:0.2\n");

        let (primary, _) = reserve();
        let (copy, _) = reserve();
        write_options(copy.game_dir(), "0.1");
        copy.finish().unwrap();
        assert_eq!(read_options(), "soundCategory_master:0.2\n");
        write_options(&primary_dir, "0.7");
        primary.finish().unwrap();
        assert_eq!(read_options(), "soundCategory_master:0.7\n");
    }

    #[test]
    fn truncated_options_from_a_finished_copy_do_not_replace_the_instance_file() {
        let temp = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(temp.path());
        let instance = crate::instances::load_default(&dirs).unwrap();
        let shared = SharedSettings::default();
        let (primary, _) = GameSession::reserve(&dirs, &instance, shared, 0).unwrap();
        let options = primary.game_dir().join("options.txt");
        let original = b"soundCategory_master:0.5\n";
        fs::write(&options, original).unwrap();
        let (copy, _) = GameSession::reserve(&dirs, &instance, shared, 1).unwrap();
        fs::write(
            copy.game_dir().join("options.txt"),
            b"soundCategory_master:",
        )
        .unwrap();
        primary.finish().unwrap();
        copy.finish().unwrap();
        assert_eq!(fs::read(&options).unwrap(), original);
    }

    #[test]
    fn finished_copy_keeps_the_primary_pack_selection() {
        let temp = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(temp.path());
        let instance = crate::instances::load_default(&dirs).unwrap();
        let shared = SharedSettings::default();
        let (primary, _) = GameSession::reserve(&dirs, &instance, shared, 0).unwrap();
        let (copy, _) = GameSession::reserve(&dirs, &instance, shared, 1).unwrap();
        let options = primary.game_dir().join("options.txt");
        fs::write(
            &options,
            "resourcePacks:[\"vanilla\",\"file/primary.zip\"]\nincompatibleResourcePacks:[\"file/primary.zip\"]\nsoundCategory_master:0.5\n",
        )
        .unwrap();
        fs::write(
            copy.game_dir().join("options.txt"),
            "resourcePacks:[\"only-in-copy.zip\"]\nincompatibleResourcePacks:[]\nsoundCategory_master:0.2\n",
        )
        .unwrap();
        primary.finish().unwrap();
        copy.finish().unwrap();
        assert_eq!(
            fs::read_to_string(options).unwrap(),
            "soundCategory_master:0.2\nresourcePacks:[\"vanilla\",\"file/primary.zip\"]\nincompatibleResourcePacks:[\"file/primary.zip\"]\n"
        );
    }
}
