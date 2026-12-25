//! Java's ahead-of-time class cache (JEP 483/514, Java 25 and newer), per game folder: the first
//! start records the classes it loads and, as the game closes, writes them ready-parsed and
//! linked into one file; later starts map that file instead of reading and verifying the same
//! classes again. On 26.2 with the Arctic Client that takes the start to the main menu from about
//! 4.2 s to 3.4 s.
//!
//! On by default (Settings > Launching turns it off), except:
//! - only Java 25 has it (26.1 and newer). Java 8 (1.8.9 to 1.16) has no class cache for a game's
//!   own jars, and the older dynamic one (Java 13 to 24, `-XX:ArchiveClassesAtExit`) needs the base
//!   archive that Mojang's runtimes don't ship, and a test-only flag next to a Java agent;
//! - not on PCs with less than [`MIN_MEMORY_MB`] of memory: the start that records it writes the
//!   file as the game closes, with a second Java beside the closing game for some seconds;
//! - it only holds classes of Java and of the loader's own libraries. Fabric, Forge and Mixin load
//!   the game and its mods through their own class loaders, which the cache skips;
//! - the file is big (about 150 MB for 26.2 with the Arctic Client), so only the newest one of a
//!   game folder is kept.
//!
//! A file that doesn't fit is never a failed start: Java checks the file against the start
//! (its own build, the class path, the jars' sizes and dates) and runs without it if anything
//! differs. The launcher also keys the file by the Java and the class path, so a change records
//! anew, throws away a file that isn't one, and stops recording after [`MAX_TRIES`] starts that
//! wrote nothing (a game that never closes normally). After Java itself failed ([`drop`]) the
//! file is thrown away and recorded again.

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

/// Less installed memory than this: no cache (see the module comment).
const MIN_MEMORY_MB: u64 = 6 * 1024;
/// Java's notes about the cache (thousands of "Skipping ..." lines as it writes one) stay out of
/// the game's output.
const QUIET: &str = "-Xlog:aot*=off,cds*=off";
/// The cache holds the classes only, not the methods' run-time profiles Java 25 can keep in it
/// too ("training data"): replaying those crashed Java 25.0.5's C1 compiler on 26.4
/// (`ciTypeStackSlotEntries::translate_type_data_from`). Without them a start is as fast within
/// the noise. Both switches are diagnostic options.
const UNLOCK: &str = "-XX:+UnlockDiagnosticVMOptions";
const NO_RECORDED_PROFILES: &str = "-XX:-AOTRecordTraining";
const NO_REPLAYED_PROFILES: &str = "-XX:-AOTReplayTraining";
/// Part of the key: caches written before a change to what they hold are recorded anew.
const FORMAT: &str = "classes-only-1";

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

/// Whether this PC records and uses the cache when the setting is on.
pub(super) fn suits_this_pc(total_memory_mb: Option<u64>) -> bool {
    total_memory_mb.is_some_and(|mb| mb >= MIN_MEMORY_MB)
}

/// JVM flags for this start: use the cache when there is one, else record one. Nothing when
/// it is off (the setting, or a PC it doesn't suit: a cache left from when it was on is
/// deleted), for Java before 25, or when the player set a class cache themselves.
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
            return vec![
                QUIET.to_owned(),
                UNLOCK.to_owned(),
                NO_REPLAYED_PROFILES.to_owned(),
                format!("-XX:AOTCache={}", path_arg(&cache)),
            ];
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
    vec![
        QUIET.to_owned(),
        UNLOCK.to_owned(),
        NO_RECORDED_PROFILES.to_owned(),
        format!("-XX:AOTCacheOutput={}", path_arg(&cache)),
    ]
}

/// Java itself failed in this game folder: its cache is not used again (the next start records a
/// new one).
pub(crate) fn drop(game_dir: &Path) {
    remove_all_but(&game_dir.join(DIR), None);
}

/// The game ended badly: when Java itself crashed (it left an `hs_err_pid*.log` in the game
/// folder since `since`), the cache goes, in case it had a part in it. Returns whether it did.
pub(crate) fn drop_after_fatal_error(game_dir: &Path, since: std::time::SystemTime) -> bool {
    let Ok(entries) = fs::read_dir(game_dir) else {
        return false;
    };
    let fatal = entries.flatten().any(|entry| {
        let name = entry.file_name().to_string_lossy().into_owned();
        name.starts_with("hs_err_pid")
            && name.ends_with(".log")
            && entry
                .metadata()
                .and_then(|m| m.modified())
                .is_ok_and(|at| at >= since)
    });
    if fatal {
        log::warn!("class cache: Java crashed; the next start records a new one");
        drop(game_dir);
    }
    fatal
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
    hasher.update(FORMAT);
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
            let path = recorded
                .last()
                .unwrap()
                .strip_prefix("-XX:AOTCacheOutput=")
                .unwrap();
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
        assert_eq!(first[..3], [QUIET, UNLOCK, NO_RECORDED_PROFILES]);
        assert!(
            first.last().unwrap().starts_with("-XX:AOTCacheOutput="),
            "{first:?}"
        );
        s.write_cache(&first);
        let next = s.flags(true, 25);
        assert_eq!(
            next,
            [
                QUIET.to_owned(),
                UNLOCK.to_owned(),
                NO_REPLAYED_PROFILES.to_owned(),
                first.last().unwrap().replace("AOTCacheOutput", "AOTCache")
            ]
        );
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
        let path = first
            .last()
            .unwrap()
            .strip_prefix("-XX:AOTCacheOutput=")
            .unwrap();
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
        assert!(
            after_update
                .last()
                .unwrap()
                .starts_with("-XX:AOTCacheOutput=")
        );
        assert_ne!(after_update, first);
        // The old cache is gone; only the new key's try count is left.
        assert_eq!(s.files().len(), 1, "{:?}", s.files());
        s.write_cache(&after_update);
        s.flags = vec!["-XX:+UseZGC".to_owned()];
        assert!(
            s.flags(true, 25)
                .last()
                .unwrap()
                .starts_with("-XX:AOTCacheOutput=")
        );
    }

    #[test]
    fn only_on_pcs_with_enough_memory() {
        assert!(suits_this_pc(Some(8 * 1024)));
        assert!(suits_this_pc(Some(6 * 1024)));
        assert!(!suits_this_pc(Some(4 * 1024)));
        assert!(!suits_this_pc(None));
    }

    #[test]
    fn a_java_failure_drops_the_cache() {
        let s = setup();
        let first = s.flags(true, 25);
        s.write_cache(&first);
        fs::write(s.game().join(DIR).join("classes.txt"), b"kept").unwrap();
        drop(&s.game());
        assert_eq!(s.files(), ["classes.txt"]);
        assert!(
            s.flags(true, 25)
                .last()
                .unwrap()
                .starts_with("-XX:AOTCacheOutput=")
        );
    }

    #[test]
    fn a_fresh_java_crash_report_drops_the_cache_an_old_one_does_not() {
        let s = setup();
        let first = s.flags(true, 25);
        s.write_cache(&first);
        let game = s.game();
        fs::write(game.join("hs_err_pid1.log"), b"old").unwrap();
        let later = std::time::SystemTime::now() + std::time::Duration::from_secs(60);
        assert!(!drop_after_fatal_error(&game, later));
        // The cache and the recording start's try count are still there.
        assert_eq!(s.files().len(), 2, "{:?}", s.files());
        assert!(drop_after_fatal_error(&game, std::time::UNIX_EPOCH));
        assert!(s.files().is_empty());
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
