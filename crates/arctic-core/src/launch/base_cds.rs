//! Java's own class-data archive for the launcher's Java runtimes.
//!
//! A JDK normally ships `lib/server/classes.jsa`: Java's own core classes, already parsed and
//! verified, mapped into each new JVM. Mojang's runtimes leave it out, so every game start reads
//! and checks those ~1 500 classes again. Making the archive takes one `java -Xshare:dump` (about
//! a third of a second, 13 to 16 MB); the launcher makes it once per runtime, in the background,
//! into its cache folder (the runtime's own folder is the launcher's copy of Mojang's files and
//! stays as it is), and later starts with that runtime map it. On 1.21.11 with the Arctic Client
//! that is about 65 ms of every start; slower PCs gain more.
//!
//! Java 16 to 24, and Java 25 when its fuller class cache (see `aot_cache`) isn't used: that
//! one already holds these classes. Java 8 has no such option for a file of the launcher's own.
//! An archive that doesn't fit (another Java build, settings Java can't map it with) is skipped
//! by Java itself without a word: the start is as before.

use std::collections::HashSet;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::Mutex;

use sha2::{Digest, Sha256};

/// Below this Java has no `-XX:SharedArchiveFile` for an archive of the launcher's own making.
const MIN_JAVA: u32 = 16;
/// Anything shorter is not a whole archive.
const MIN_SIZE: u64 = 1024 * 1024;
/// Java's notes when it can't map the archive stay out of the game's output.
const QUIET: &str = "-Xlog:cds*=off";
/// Flags the player set that choose class sharing themselves: theirs is used, not this.
const OWN_FLAGS: [&str; 5] = [
    "SharedArchiveFile",
    "-Xshare",
    "AOTCache",
    "AOTMode",
    "ArchiveClassesAtExit",
];

/// Archives being made by this launcher right now (one dump per archive at a time).
static MAKING: Mutex<Option<HashSet<PathBuf>>> = Mutex::new(None);

/// What a start needs to use the archive.
pub(super) struct Start<'a> {
    /// The launcher's cache folder (the archives go in `cds/` there).
    pub cache_dir: &'a Path,
    pub java: &'a Path,
    /// `None`: not known (the player's own Java), so no archive.
    pub java_major: Option<u32>,
    /// `false` for a Java that isn't one of the launcher's runtimes.
    pub managed: bool,
    /// The start's other JVM flags.
    pub jvm_flags: &'a [String],
}

/// JVM flags that map this runtime's archive: nothing when there is none yet (it is then made in
/// the background for the next start), for Java 8 to 15 or a Java that isn't the launcher's, or
/// when the player chose class sharing themselves.
pub(super) fn flags(start: &Start) -> Vec<String> {
    let Some(major) = start.java_major.filter(|&m| m >= MIN_JAVA) else {
        return Vec::new();
    };
    if !start.managed
        || start
            .jvm_flags
            .iter()
            .any(|flag| OWN_FLAGS.iter().any(|own| flag.contains(own)))
    {
        return Vec::new();
    }
    // Java 25 checks that the modules added at start match the archive's: a start with an agent
    // adds java.instrument. Older Javas turn the module part of the archive off for any added
    // module, so theirs is made without.
    let agent = major >= 25 && start.jvm_flags.iter().any(|f| f.starts_with("-javaagent:"));
    let archive = start.cache_dir.join("cds").join(format!(
        "{}-java{major}{}.jsa",
        key(start.java),
        if agent { "-agent" } else { "" }
    ));
    let usable = path_arg(&archive);
    let Some(usable) = usable else {
        return Vec::new();
    };
    if fs::metadata(&archive).is_ok_and(|m| m.is_file() && m.len() >= MIN_SIZE) {
        return vec![QUIET.to_owned(), format!("-XX:SharedArchiveFile={usable}")];
    }
    make_later(start.java.to_path_buf(), archive, agent);
    Vec::new()
}

/// The runtime: where its Java is and which build (size and date of the executable).
fn key(java: &Path) -> String {
    let meta = fs::metadata(java).ok();
    let modified = meta
        .as_ref()
        .and_then(|m| m.modified().ok())
        .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
        .map_or(0, |d| d.as_nanos());
    let text = format!(
        "{}|{}|{modified}",
        java.display(),
        meta.map_or(0, |m| m.len())
    );
    Sha256::digest(text.as_bytes())
        .iter()
        .take(10)
        .map(|b| format!("{b:02x}"))
        .collect()
}

/// The path as `-XX:SharedArchiveFile` takes it, or `None` when it holds the separator Java
/// splits that option on (`:` on Linux and macOS, `;` on Windows: a drive letter is fine).
fn path_arg(path: &Path) -> Option<String> {
    let text = path.to_string_lossy().replace('\\', "/");
    let split = if cfg!(windows) { ';' } else { ':' };
    (!text.contains(split)).then_some(text)
}

/// Make the archive on a thread of its own: Java writes it under a temporary name, which becomes
/// the archive only once Java finished well.
fn make_later(java: PathBuf, archive: PathBuf, agent: bool) {
    {
        let mut making = MAKING.lock().unwrap_or_else(|e| e.into_inner());
        if !making
            .get_or_insert_with(HashSet::new)
            .insert(archive.clone())
        {
            return;
        }
    }
    let spawned = std::thread::Builder::new()
        .name("class-archive".into())
        .spawn(move || {
            if let Err(e) = make(&java, &archive, agent) {
                log::info!("class archive for {}: not made ({e})", java.display());
            }
            if let Some(making) = MAKING.lock().unwrap_or_else(|e| e.into_inner()).as_mut() {
                making.remove(&archive);
            }
        });
    if spawned.is_err()
        && let Some(making) = MAKING.lock().unwrap_or_else(|e| e.into_inner()).as_mut()
    {
        making.clear();
    }
}

/// Wait (up to `limit`) for archives this launcher is making (for tools that exit right after
/// preparing a start).
pub fn wait_for_archives(limit: std::time::Duration) {
    let until = std::time::Instant::now() + limit;
    while std::time::Instant::now() < until
        && MAKING
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
            .is_some_and(|m| !m.is_empty())
    {
        std::thread::sleep(std::time::Duration::from_millis(20));
    }
}

/// Temporary files of dumps that never finished (a launcher closed in the middle).
fn remove_stale(dir: &Path) {
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    let hour = std::time::Duration::from_secs(3600);
    for entry in entries.flatten() {
        let stale = entry.file_name().to_string_lossy().ends_with(".tmp")
            && entry
                .metadata()
                .and_then(|m| m.modified())
                .is_ok_and(|t| t.elapsed().is_ok_and(|age| age > hour));
        if stale {
            let _ = fs::remove_file(entry.path());
        }
    }
}

fn make(java: &Path, archive: &Path, agent: bool) -> std::io::Result<()> {
    let dir = archive.parent().unwrap_or(Path::new("."));
    fs::create_dir_all(dir)?;
    remove_stale(dir);
    let temp = archive.with_extension(format!("{}.tmp", std::process::id()));
    let Some(temp_arg) = path_arg(&temp) else {
        return Err(std::io::Error::other(
            "the cache folder's path can't be passed to Java",
        ));
    };
    let mut cmd = Command::new(java);
    cmd.arg("-Xshare:dump")
        .arg(format!("-XX:SharedArchiveFile={temp_arg}"))
        .arg(QUIET);
    if agent {
        cmd.args(["--add-modules", "java.instrument"]);
    }
    cmd.current_dir(dir)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        // CREATE_NO_WINDOW | BELOW_NORMAL_PRIORITY_CLASS: no console, and the game or the
        // launcher's own work comes first.
        cmd.creation_flags(0x0800_0000 | 0x0000_4000);
    }
    let status = cmd.status();
    let whole = fs::metadata(&temp).is_ok_and(|m| m.len() >= MIN_SIZE);
    match status {
        Ok(status) if status.success() && whole => {
            fs::rename(&temp, archive)?;
            // Java makes it read-only: a cache folder the player clears must still go away.
            #[cfg(windows)]
            if let Ok(meta) = fs::metadata(archive) {
                let mut permissions = meta.permissions();
                #[allow(clippy::permissions_set_readonly_false)]
                permissions.set_readonly(false);
                let _ = fs::set_permissions(archive, permissions);
            }
            log::info!(
                "class archive for {}: {}",
                java.display(),
                archive.display()
            );
            Ok(())
        }
        Ok(status) => {
            let _ = fs::remove_file(&temp);
            Err(std::io::Error::other(format!("java ended with {status}")))
        }
        Err(e) => {
            let _ = fs::remove_file(&temp);
            Err(e)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn start<'a>(cache: &'a Path, java: &'a Path, major: u32, flags: &'a [String]) -> Start<'a> {
        Start {
            cache_dir: cache,
            java,
            java_major: Some(major),
            managed: true,
            jvm_flags: flags,
        }
    }

    fn archive_for(cache: &Path, java: &Path, major: u32, agent: bool) -> PathBuf {
        cache.join("cds").join(format!(
            "{}-java{major}{}.jsa",
            key(java),
            if agent { "-agent" } else { "" }
        ))
    }

    #[test]
    fn an_archive_that_is_there_is_mapped() {
        let dir = tempfile::tempdir().unwrap();
        let java = dir.path().join("java");
        fs::write(&java, b"not java").unwrap();
        let archive = archive_for(dir.path(), &java, 21, false);
        fs::create_dir_all(archive.parent().unwrap()).unwrap();
        fs::write(&archive, vec![0; MIN_SIZE as usize]).unwrap();
        let flags = flags(&start(dir.path(), &java, 21, &[]));
        assert_eq!(
            flags,
            [
                QUIET.to_owned(),
                format!("-XX:SharedArchiveFile={}", path_arg(&archive).unwrap())
            ]
        );
        // With an agent, Java 21 maps the same archive; Java 25 needs its own.
        let agent = ["-javaagent:/x/arctic-mod.jar".to_owned()];
        assert_eq!(flags, super::flags(&start(dir.path(), &java, 21, &agent)));
        assert!(super::flags(&start(dir.path(), &java, 25, &agent)).is_empty());
    }

    #[test]
    fn nothing_for_old_or_unknown_java_or_the_players_own_sharing() {
        let dir = tempfile::tempdir().unwrap();
        let java = dir.path().join("java");
        fs::write(&java, b"not java").unwrap();
        for major in [8, 21] {
            let archive = archive_for(dir.path(), &java, major, false);
            fs::create_dir_all(archive.parent().unwrap()).unwrap();
            fs::write(&archive, vec![0; MIN_SIZE as usize]).unwrap();
        }
        assert!(flags(&start(dir.path(), &java, 8, &[])).is_empty());
        let mut unknown = start(dir.path(), &java, 21, &[]);
        unknown.java_major = None;
        assert!(flags(&unknown).is_empty());
        let mut own_java = start(dir.path(), &java, 21, &[]);
        own_java.managed = false;
        assert!(flags(&own_java).is_empty());
        for own in [
            "-Xshare:off",
            "-XX:SharedArchiveFile=mine.jsa",
            "-XX:AOTCache=x.aot",
        ] {
            let user = [own.to_owned()];
            assert!(flags(&start(dir.path(), &java, 21, &user)).is_empty());
        }
    }

    #[test]
    fn a_missing_archive_is_made_for_later_and_a_failed_one_leaves_nothing() {
        let dir = tempfile::tempdir().unwrap();
        // Not a Java: the dump fails and nothing is left behind.
        let java = dir.path().join("java");
        fs::write(&java, b"not java").unwrap();
        let archive = archive_for(dir.path(), &java, 21, false);
        assert!(make(&java, &archive, false).is_err());
        assert!(!archive.exists());
        let left: Vec<_> = fs::read_dir(archive.parent().unwrap())
            .unwrap()
            .flatten()
            .collect();
        assert!(left.is_empty(), "{left:?}");
        assert!(flags(&start(dir.path(), &java, 21, &[])).is_empty());
    }

    #[test]
    fn paths_java_would_split_are_not_passed() {
        if cfg!(windows) {
            assert_eq!(
                path_arg(Path::new("C:\\Users\\a\\x.jsa")).as_deref(),
                Some("C:/Users/a/x.jsa")
            );
            assert!(path_arg(Path::new("C:\\a;b\\x.jsa")).is_none());
        } else {
            assert_eq!(path_arg(Path::new("/a/x.jsa")).as_deref(), Some("/a/x.jsa"));
            assert!(path_arg(Path::new("/a:b/x.jsa")).is_none());
        }
    }
}
