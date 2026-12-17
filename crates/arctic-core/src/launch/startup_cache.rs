//! What a start can reuse from the one before, kept per game folder for the Arctic Client:
//! the list of classes a start loads (so it can load them ahead on other cores, its
//! `Preloader`) and the classes themselves as Fabric and Mixin leave them (its `MixinCache`).
//!
//! The first start after anything changed (the game version, a mod, the Java) records the
//! list: the JVM logs every class it loads and the client turns that into a list once the
//! title screen is up. Later starts hand the client the list. A list belongs to the mods it
//! was recorded with; any change throws it away and the next start records a new one.

use std::fs;
use std::path::{Path, PathBuf};

use sha2::{Digest, Sha256};

const DIR: &str = ".arctic-startup";
const LIST: &str = "classes.txt";
const KEY: &str = "classes.key";
const LOG_PREFIX: &str = "class-load-";
const PACK_PREFIX: &str = "mixin-";
/// Present: this game folder starts without the client's agent and its class list (see [`turn_off`]).
const OFF: &str = "off";

/// After the game failed before any mod ran (a class of the loader's own libraries not found):
/// later starts of this game folder go without the agent and the class list, the one thing the
/// launcher adds to the loader's start. Slower to start, but the loader then starts as it does
/// without Arctic.
pub fn turn_off(game_dir: &Path) {
    let dir = game_dir.join(DIR);
    let _ = fs::create_dir_all(&dir);
    if let Err(e) = fs::write(dir.join(OFF), b"") {
        log::warn!(
            "couldn't turn the startup agent off for {}: {e}",
            game_dir.display()
        );
    }
}

/// Whether [`turn_off`] was used for this game folder.
pub fn is_off(game_dir: &Path) -> bool {
    game_dir.join(DIR).join(OFF).is_file()
}

/// What the list depends on: the game version, the Java, and every jar in the mods folder.
fn key(game_dir: &Path, game_version: &str, java_major: u32) -> String {
    let mut parts = vec![format!("{game_version}|java{java_major}")];
    if let Ok(entries) = fs::read_dir(game_dir.join("mods")) {
        let mut jars: Vec<String> = entries
            .flatten()
            .filter_map(|e| {
                let name = e.file_name().to_string_lossy().into_owned();
                if !name.ends_with(".jar") {
                    return None;
                }
                let meta = e.metadata().ok()?;
                let time = meta
                    .modified()
                    .ok()
                    .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                    .map_or(0, |d| d.as_secs());
                Some(format!("{name}:{}:{time}", meta.len()))
            })
            .collect();
        jars.sort();
        parts.extend(jars);
    }
    let digest = Sha256::digest(parts.join("\n").as_bytes());
    digest.iter().take(12).map(|b| format!("{b:02x}")).collect()
}

/// What the saved classes depend on, on top of the list's key: the settings the mods read as
/// they start (Mixin plugins choose which mixins apply from them). Their contents, not their
/// dates: a file a mod rewrites unchanged on every start must not throw the pack away.
fn pack_key(game_dir: &Path, base: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(base.as_bytes());
    if let Ok(entries) = fs::read_dir(game_dir.join("config")) {
        let mut files: Vec<_> = entries.flatten().collect();
        files.sort_by_key(|e| e.file_name());
        for entry in files {
            let path = entry.path();
            // The Arctic Client's own files (session, waypoints, settings) change as it runs and
            // choose no mixins (it has no Mixin plugin).
            if entry.file_name().to_string_lossy().starts_with("arctic") {
                continue;
            }
            let small = entry
                .metadata()
                .is_ok_and(|m| m.is_file() && m.len() <= CONFIG_MAX);
            if small && let Ok(bytes) = fs::read(&path) {
                hasher.update(entry.file_name().to_string_lossy().as_bytes());
                hasher.update(&bytes);
            }
        }
    }
    hasher
        .finalize()
        .iter()
        .take(12)
        .map(|b| format!("{b:02x}"))
        .collect()
}

/// Settings files bigger than this are not looked at (they are data, not settings).
const CONFIG_MAX: u64 = 512 * 1024;

fn path_arg(path: PathBuf) -> String {
    // The JVM's option syntax uses ':' itself; forward slashes keep a Windows path from tripping on it.
    path.to_string_lossy().replace('\\', "/")
}

/// JVM flags for this start: use what was recorded when it fits, else record it again.
/// Only for Java 17 and up (older JVMs have another logging syntax).
///
/// `keep_classes`: also keep the classes as Fabric and Mixin leave them (the client's `MixinCache`).
/// Only for instances whose mods the launcher chose itself: that set is known and tested, a
/// player's own mods may do things at start that a saved class can't carry.
pub fn flags(
    game_dir: &Path,
    game_version: &str,
    java_major: u32,
    keep_classes: bool,
    loader: Option<crate::loaders::LoaderKind>,
) -> Vec<String> {
    // A jar left in mods/ by an earlier loader (a Fabric one on NeoForge) is never an agent here.
    if java_major < 17 || !crate::arctic_mod::agent_allowed(loader, game_version) {
        return Vec::new();
    }
    // The client's jar is also a Java agent: it makes class loading take turns (so loading ahead
    // on another thread can't deadlock) and keeps the transformed classes. Without it neither is used.
    let mods = game_dir.join("mods");
    let agent = mods.join(crate::arctic_mod::FILE_NAME);
    if !agent.is_file() || is_off(game_dir) {
        return Vec::new();
    }
    // A damaged jar (cut off, or taken by a virus scanner) makes the JVM stop before the game
    // starts: put it in again, and without the agent if that doesn't help either.
    if !crate::arctic_mod::jar_usable(&agent) {
        log::warn!("{} is damaged; writing it again", agent.display());
        if crate::arctic_mod::rewrite(
            &mods,
            game_version,
            loader == Some(crate::loaders::LoaderKind::Forge),
        )
        .is_err()
            || !crate::arctic_mod::jar_usable(&agent)
        {
            return Vec::new();
        }
    }
    let dir = game_dir.join(DIR);
    if fs::create_dir_all(&dir).is_err() {
        return Vec::new();
    }
    let key = key(game_dir, game_version, java_major);
    let mut flags = vec![format!("-javaagent:{}", path_arg(agent))];
    flags.extend(class_list_flags(game_dir, &dir, &key));
    if keep_classes {
        flags.push(format!(
            "-Darctic.mixincache={}",
            path_arg(pack_path(game_dir, &dir, &key))
        ));
    }
    flags
}

/// The game ended badly: whatever it read back from the saved classes is not trusted again.
pub(crate) fn drop_pack(game_dir: &Path) {
    if let Ok(entries) = fs::read_dir(game_dir.join(DIR)) {
        for entry in entries.flatten() {
            if entry.file_name().to_string_lossy().starts_with(PACK_PREFIX) {
                let _ = fs::remove_file(entry.path());
            }
        }
    }
}

/// The saved classes for exactly this game, mods and settings (older ones are removed).
fn pack_path(game_dir: &Path, dir: &Path, key: &str) -> PathBuf {
    let name = format!("{PACK_PREFIX}{}.pak", pack_key(game_dir, key));
    if let Ok(entries) = fs::read_dir(dir) {
        for entry in entries.flatten() {
            let file = entry.file_name().to_string_lossy().into_owned();
            if file.starts_with(PACK_PREFIX) && !file.starts_with(&name) {
                let _ = fs::remove_file(entry.path());
            }
        }
    }
    dir.join(name)
}

fn class_list_flags(game_dir: &Path, dir: &Path, key: &str) -> Vec<String> {
    let list = dir.join(LIST);
    if list.is_file() && fs::read_to_string(dir.join(KEY)).is_ok_and(|k| k.trim() == key) {
        return vec![format!("-Darctic.preload={}", path_arg(list))];
    }
    // Out of date: a new list is recorded by this start. The old one is still used meanwhile: after an
    // update nearly all of it still holds (names that are gone are skipped), and without it this start
    // would be the slow one.
    let mut flags = Vec::new();
    if list.is_file() {
        flags.push(format!("-Darctic.preload={}", path_arg(list.clone())));
    }
    // A file of its own each time: a log the last game still holds open must not stop this one (a JVM
    // that can't open its log doesn't start).
    if let Ok(entries) = fs::read_dir(dir) {
        for entry in entries.flatten() {
            if entry.file_name().to_string_lossy().starts_with(LOG_PREFIX) {
                let _ = fs::remove_file(entry.path());
            }
        }
    }
    let stamp = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_millis());
    let log = dir.join(format!("{LOG_PREFIX}{stamp}.log"));
    // Quoted like the GC log: an unquoted `C:/...` is split at the drive colon (#1027). And like
    // the GC log, relative to the game folder when the command line would not keep the full
    // path; when no form is safe nothing is recorded this time.
    let Some(xlog_file) = super::jvm_log::xlog_file_arg(&log, game_dir) else {
        return flags;
    };
    flags.extend([
        format!("-Xlog:class+load=info:file=\"{xlog_file}\""),
        format!("-Darctic.classlog={}", path_arg(log)),
        format!("-Darctic.classlist={}", path_arg(list)),
        format!("-Darctic.classkey={key}"),
    ]);
    flags
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_agent_is_for_fabric_quilt_and_forge_189_only() {
        use crate::loaders::LoaderKind::{Fabric, Forge, NeoForge, Quilt};
        let with_jar = |version: &str, loader| {
            let dir = tempfile::tempdir().unwrap();
            let mods = dir.path().join("mods");
            fs::create_dir_all(&mods).unwrap();
            fs::write(mods.join(crate::arctic_mod::FILE_NAME), b"jar").unwrap();
            let flags = flags(dir.path(), version, 25, false, loader);
            // Whatever was in mods/ is never replaced by a Fabric jar on the wrong loader.
            let len = fs::metadata(mods.join(crate::arctic_mod::FILE_NAME))
                .unwrap()
                .len();
            (flags, len)
        };
        for loader in [None, Some(Fabric), Some(Quilt)] {
            assert!(with_jar("1.21.1", loader).0[0].starts_with("-javaagent:"));
        }
        // Forge 1.8.9 is allowed one, but its jar has no Premain-Class, so there is nothing to
        // attach; the damaged-jar rewrite puts the Forge build back, not the Fabric one.
        assert!(crate::arctic_mod::agent_allowed(Some(Forge), "1.8.9"));
        let forge = tempfile::tempdir().unwrap();
        crate::arctic_mod::sync_forge(forge.path(), "1.8.9", true).unwrap();
        let want = fs::read(forge.path().join(crate::arctic_mod::FILE_NAME)).unwrap();
        let dir = tempfile::tempdir().unwrap();
        let mods = dir.path().join("mods");
        fs::create_dir_all(&mods).unwrap();
        fs::write(mods.join(crate::arctic_mod::FILE_NAME), b"jar").unwrap();
        assert!(flags(dir.path(), "1.8.9", 25, false, Some(Forge)).is_empty());
        assert_eq!(
            fs::read(mods.join(crate::arctic_mod::FILE_NAME)).unwrap(),
            want
        );
        assert!(with_jar("1.21.1", Some(NeoForge)).0.is_empty());
        assert!(with_jar("1.21.1", Some(Forge)).0.is_empty());
        // Untouched: the damaged-jar rewrite does not run for them.
        assert_eq!(with_jar("1.21.1", Some(NeoForge)).1, 3);
        assert_eq!(with_jar("1.21.1", Some(Forge)).1, 3);
    }

    #[test]
    fn a_game_folder_turned_off_starts_without_the_agent() {
        let dir = tempfile::tempdir().unwrap();
        let mods = dir.path().join("mods");
        fs::create_dir_all(&mods).unwrap();
        fs::write(mods.join(crate::arctic_mod::FILE_NAME), b"jar").unwrap();
        assert!(!flags(dir.path(), "26.3", 25, false, None).is_empty());
        turn_off(dir.path());
        assert!(is_off(dir.path()));
        assert!(flags(dir.path(), "26.3", 25, false, None).is_empty());
    }

    #[test]
    fn records_first_then_uses_the_list_until_the_mods_change() {
        let dir = tempfile::tempdir().unwrap();
        let game = dir.path();
        fs::create_dir_all(game.join("mods")).unwrap();
        fs::write(game.join("mods/a.jar"), b"1").unwrap();
        fs::write(game.join("mods").join(crate::arctic_mod::FILE_NAME), b"jar").unwrap();
        let first = flags(game, "26.2", 25, true, None);
        assert!(first[0].starts_with("-javaagent:"));
        assert!(first.iter().any(|f| f.starts_with("-Xlog:class+load")));
        assert!(first.last().unwrap().starts_with("-Darctic.mixincache="));
        // The client wrote its list and the key it was told.
        let key = first
            .iter()
            .find_map(|f| f.strip_prefix("-Darctic.classkey="))
            .unwrap()
            .to_owned();
        fs::write(game.join(DIR).join(LIST), "a.B\n").unwrap();
        fs::write(game.join(DIR).join(KEY), &key).unwrap();
        let second = flags(game, "26.2", 25, true, None);
        assert_eq!(second.len(), 3);
        assert!(second[0].starts_with("-javaagent:"));
        assert!(second[1].starts_with("-Darctic.preload="));
        let pack = |flags: &[String]| flags.last().unwrap().clone();
        // A changed setting file: other saved classes.
        fs::create_dir_all(game.join("config")).unwrap();
        fs::write(game.join("config/a.json"), "{}").unwrap();
        let changed = flags(game, "26.2", 25, true, None);
        assert_ne!(pack(&second), pack(&changed));
        assert_eq!(pack(&changed), pack(&flags(game, "26.2", 25, true, None)));
        // A mod added: record again, still loading ahead from the old list meanwhile.
        fs::write(game.join("mods/b.jar"), b"22").unwrap();
        let third = flags(game, "26.2", 25, true, None);
        assert!(third.iter().any(|f| f.starts_with("-Xlog:class+load")));
        assert!(third.iter().any(|f| f.starts_with("-Darctic.preload=")));
        assert!(game.join(DIR).join(LIST).exists());
        assert!(flags(game, "26.2", 8, true, None).is_empty());
        // Not for instances with the player's own mods.
        assert!(
            !flags(game, "26.2", 25, false, None)
                .iter()
                .any(|f| f.starts_with("-Darctic.mixincache="))
        );
        fs::write(game.join(DIR).join("mixin-x.pak"), b"1").unwrap();
        drop_pack(game);
        assert!(!game.join(DIR).join("mixin-x.pak").exists());
    }
}
