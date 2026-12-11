//! Java's ahead-of-time class cache (JEP 483/514, Java 25 and newer), per game folder: the first
//! start with it on records the classes the start loads and, as the game closes, writes them
//! ready-parsed and linked into one file; later starts map that file instead of reading and
//! verifying the same classes again.
//!
//! Off unless the player turns it on (Settings > Launching), because:
//! - only Java 25 has it (26.1 and newer). Java 8 (1.8.9 to 1.16) has no class cache for a game's
//!   own jars, and the older dynamic one (Java 13 to 24, `-XX:ArchiveClassesAtExit`) needs the base
//!   archive that Mojang's runtimes don't ship: it does nothing there;
//! - it only holds classes of Java and of the loader's own libraries. Fabric, Forge and Mixin load
//!   the game and its mods through their own class loaders, which the cache skips;
//! - the file is big (about 150 MB for 26.2 with the Arctic Client) and the first start writes it
//!   as the game closes, which takes a few seconds and memory a low-end PC may not have then.
//!
//! A file that doesn't fit is never a failed start: Java checks the file against the start
//! (its own build, the class path, the jars' sizes and dates) and runs without it if anything
//! differs. The launcher also keys the file by the Java and the class path, so a change records
//! anew, throws away a file that isn't one, and stops recording after [`MAX_TRIES`] starts that
//! wrote nothing (a game that never closes normally).

use std::fs;
use std::io::Read;
use std::path::{Path, PathBuf};

use sha2::{Digest, Sha256};

const DIR: &str = ".arctic-startup";
const PREFIX: &str = "aot-";
/// The first Java with `-XX:AOTCacheOutput` (record and write in one start).
const MIN_JAVA: u32 = 25;
/// Starts that may record without writing a cache before recording stops (for that key).
const MAX_TRIES: u32 = 2;
/// The header every AOT cache (a static CDS archive) starts with.
const MAGIC: [u8; 4] = 0xf00b_aba2_u32.to_le_bytes();
/// Anything shorter is not a whole cache.
const MIN_SIZE: u64 = 64 * 1024;

/// Flags the player set that choose a class cache themselves: theirs is used, not this one.
const OWN_FLAGS: [&str; 5] = [
    "AOTCache",
    "AOTMode",
    "SharedArchiveFile",
    "ArchiveClassesAtExit",
    "-Xshare",
];

/// What a start needs to use the cache.
pub(super) struct Start<'a> {
    pub game_dir: &'a Path,
    pub java: &'a Path,
    /// `None`: not known (the player's own Java, or a translated one), so no cache.
    pub java_major: Option<u32>,
    pub classpath: &'a [PathBuf],
    /// The start's other JVM flags (the player's, the garbage collector's, the agent).
    pub jvm_flags: &'a [String],
}

/// JVM flags for this start: use the cache when there is one, else record one. Nothing when
/// the setting is off (and a cache left from when it was on is deleted), for Java before 25,
/// or when the player set a class cache themselves.
pub(super) fn flags(enabled: bool, start: &Start) -> Vec<String> {
    let dir = start.game_dir.join(DIR);
    if !enabled {
        remove_all_but(&dir, None);
        return Vec::new();
    }
    if start.java_major.is_none_or(|major| major < MIN_JAVA) {
        return Vec::new();
    }
    if start
        .jvm_flags
        .iter()
        .any(|flag| OWN_FLAGS.iter().any(|own| flag.contains(own)))
    {
        return Vec::new();
    }
    let key = key(start);
    remove_all_but(&dir, Some(&key));
    let cache = dir.join(format!("{PREFIX}{key}.aot"));
    let tries = dir.join(format!("{PREFIX}{key}.tries"));
    match whole(&cache) {
        Some(true) => {
            let _ = fs::remove_file(&tries);
            log::info!("class cache: using {}", cache.display());
            return vec![format!("-XX:AOTCache={}", path_arg(&cache))];
        }
        Some(false) => {
            log::warn!(
                "class cache: {} is not a cache; recording again",
                cache.display()
            );
            let _ = fs::remove_file(&cache);
        }
        None => {}
    }
    let tried = fs::read_to_string(&tries)
        .ok()
        .and_then(|t| t.trim().parse::<u32>().ok())
        .unwrap_or(0);
    if tried >= MAX_TRIES {
        log::info!("class cache: {tried} starts wrote none; not recording again for this setup");
        return Vec::new();
    }
    if let Err(e) =
        fs::create_dir_all(&dir).and_then(|()| fs::write(&tries, format!("{}", tried + 1)))
    {
        log::info!("class cache: can't record ({e})");
        return Vec::new();
    }
    log::info!(
        "class cache: recording into {} as the game closes",
        cache.display()
    );
    vec![format!("-XX:AOTCacheOutput={}", path_arg(&cache))]
}

/// `Some(true)`: a whole cache file; `Some(false)`: a file that isn't one; `None`: no file.
fn whole(cache: &Path) -> Option<bool> {
    let mut file = fs::File::open(cache).ok()?;
    let big_enough = file.metadata().is_ok_and(|m| m.len() >= MIN_SIZE);
    let mut magic = [0; 4];
    Some(big_enough && file.read_exact(&mut magic).is_ok() && magic == MAGIC)
}

/// What the cache depends on: the Java (where and which build), the class path in order with
/// each jar's size and date, and the JVM flags (the garbage collector, the agent).
fn key(start: &Start) -> String {
    let mut hasher = Sha256::new();
    let stamp = |path: &Path| {
        let meta = fs::metadata(path).ok();
        let modified = meta
            .as_ref()
            .and_then(|m| m.modified().ok())
            .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
            .map_or(0, |d| d.as_nanos());
        format!(
            "{}|{}|{modified}\n",
            path.display(),
            meta.map_or(0, |m| m.len())
        )
    };
    hasher.update(stamp(start.java));
    for entry in start.classpath {
        hasher.update(stamp(entry));
    }
    for flag in start.jvm_flags {
        if let Some(agent) = flag.strip_prefix("-javaagent:") {
            hasher.update(stamp(Path::new(agent.split('=').next().unwrap_or(agent))));
        } else if flag.starts_with("-XX:") {
            hasher.update(flag.as_bytes());
            hasher.update(b"\n");
        }
    }
    hasher
        .finalize()
        .iter()
        .take(12)
        .map(|b| format!("{b:02x}"))
        .collect()
}

/// Delete the caches (and their try counts) of every other key: each is big.
fn remove_all_but(dir: &Path, key: Option<&str>) {
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().into_owned();
        let Some(rest) = name.strip_prefix(PREFIX) else {
            continue;
        };
        if key.is_some_and(|key| rest.starts_with(key)) {
            continue;
        }
        if let Err(e) = fs::remove_file(entry.path()) {
            log::debug!("class cache: couldn't delete {name}: {e}");
        }
    }
}

fn path_arg(path: &Path) -> String {
    // Forward slashes, as for the other paths in JVM options.
    path.to_string_lossy().replace('\\', "/")
}

#[cfg(test)]
mod tests {
    use super::*;

    struct Setup {
        dir: tempfile::TempDir,
        java: PathBuf,
        classpath: Vec<PathBuf>,
        flags: Vec<String>,
    }

    fn setup() -> Setup {
        let dir = tempfile::tempdir().unwrap();
        let java = dir.path().join("java");
        let lib = dir.path().join("lib.jar");
        fs::write(&java, b"java").unwrap();
        fs::write(&lib, b"lib").unwrap();
        Setup {
            java,
            classpath: vec![lib],
            flags: vec!["-XX:+UseG1GC".to_owned()],
            dir,
        }
    }

    impl Setup {
        fn game(&self) -> PathBuf {
            self.dir.path().join("game")
        }

        fn flags(&self, enabled: bool, major: u32) -> Vec<String> {
            flags(
                enabled,
                &Start {
                    game_dir: &self.game(),
                    java: &self.java,
                    java_major: Some(major),
                    classpath: &self.classpath,
                    jvm_flags: &self.flags,
                },
            )
        }

        /// What Java would leave as the game closes.
        fn write_cache(&self, recorded: &[String]) {
            let path = recorded[0].strip_prefix("-XX:AOTCacheOutput=").unwrap();
            let mut bytes = MAGIC.to_vec();
            bytes.resize(MIN_SIZE as usize, 0);
            fs::write(path, bytes).unwrap();
        }

        fn files(&self) -> Vec<String> {
            let mut names: Vec<_> = fs::read_dir(self.game().join(DIR))
                .map(|d| {
                    d.flatten()
                        .map(|e| e.file_name().to_string_lossy().into_owned())
                        .collect()
                })
                .unwrap_or_default();
            names.sort();
            names
        }
    }

    #[test]
    fn records_once_then_uses_the_cache() {
        let s = setup();
        let first = s.flags(true, 25);
        assert_eq!(first.len(), 1);
        assert!(first[0].starts_with("-XX:AOTCacheOutput="), "{first:?}");
        s.write_cache(&first);
        let next = s.flags(true, 25);
        assert_eq!(next, [first[0].replace("AOTCacheOutput", "AOTCache")]);
        // The try count went away with a whole cache.
        assert_eq!(s.files().len(), 1);
    }

    #[test]
    fn nothing_before_java_25_or_with_the_players_own_cache() {
        let mut s = setup();
        assert!(s.flags(true, 21).is_empty());
        assert!(s.flags(true, 8).is_empty());
        s.flags.push("-XX:SharedArchiveFile=mine.jsa".to_owned());
        assert!(s.flags(true, 25).is_empty());
        s.flags.pop();
        s.flags.push("-Xshare:off".to_owned());
        assert!(s.flags(true, 25).is_empty());
        assert!(s.files().is_empty());
    }

    #[test]
    fn a_file_that_is_not_a_cache_is_recorded_again() {
        let s = setup();
        let first = s.flags(true, 25);
        let path = first[0].strip_prefix("-XX:AOTCacheOutput=").unwrap();
        fs::write(path, b"cut off").unwrap();
        assert_eq!(s.flags(true, 25), first);
        assert!(!Path::new(path).exists());
    }

    #[test]
    fn recording_stops_after_starts_that_wrote_nothing() {
        let s = setup();
        assert!(!s.flags(true, 25).is_empty());
        assert!(!s.flags(true, 25).is_empty());
        assert!(s.flags(true, 25).is_empty());
    }

    #[test]
    fn a_changed_class_path_or_java_records_anew_and_drops_the_old_cache() {
        let mut s = setup();
        let first = s.flags(true, 25);
        s.write_cache(&first);
        fs::write(&s.classpath[0], b"lib, updated").unwrap();
        let after_update = s.flags(true, 25);
        assert!(after_update[0].starts_with("-XX:AOTCacheOutput="));
        assert_ne!(after_update, first);
        // The old cache is gone; only the new key's try count is left.
        assert_eq!(s.files().len(), 1, "{:?}", s.files());
        s.write_cache(&after_update);
        s.flags = vec!["-XX:+UseZGC".to_owned()];
        assert!(s.flags(true, 25)[0].starts_with("-XX:AOTCacheOutput="));
    }

    #[test]
    fn turning_it_off_deletes_the_cache() {
        let s = setup();
        let first = s.flags(true, 25);
        s.write_cache(&first);
        fs::write(s.game().join(DIR).join("classes.txt"), b"kept").unwrap();
        assert!(s.flags(false, 25).is_empty());
        // Only the class cache's files: the startup list beside them stays.
        assert_eq!(s.files(), ["classes.txt"]);
    }
}
