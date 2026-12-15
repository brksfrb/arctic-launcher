//! Safepoint and GC logging for game launches, so a whole-JVM stall leaves evidence.

use std::path::Path;

/// File name in the instance's `logs` folder (Java 8 and 9+ rotate it differently).
pub const LOG_NAME: &str = "jvm-gc.log";

/// Whether the player's own JVM arguments already configure GC or safepoint logging.
fn user_configured(user_args: &[String]) -> bool {
    user_args.iter().any(|arg| {
        arg.starts_with("-Xlog")
            || arg.starts_with("-Xloggc")
            || arg == "-verbose:gc"
            || arg.starts_with("-XX:Log")
            || [
                "PrintGC",
                "PrintSafepoint",
                "PrintApplicationStoppedTime",
                "UseGCLogFileRotation",
                "NumberOfGCLogFiles",
                "GCLogFileSize",
            ]
            .iter()
            .any(|flag| {
                arg.strip_prefix("-XX:")
                    .and_then(|rest| rest.strip_prefix(['+', '-']).or(Some(rest)))
                    .is_some_and(|rest| rest.starts_with(flag))
            })
    })
}

/// The path as `-Xlog` accepts it inside `file="..."`: forward slashes, and `None` when it holds a
/// character the option syntax would still split on (`,` `=` `"`, or a `:` other than a Windows
/// drive letter), so an odd game folder gets no log rather than a JVM that fails to start.
/// Non-ASCII characters and spaces are fine in the quoted form.
fn xlog_path(path: &str) -> Option<String> {
    let path = path.replace('\\', "/");
    let bytes = path.as_bytes();
    let drive = bytes.len() >= 2 && bytes[0].is_ascii_alphabetic() && bytes[1] == b':';
    let rest = if drive { &path[2..] } else { &path[..] };
    if rest.contains([',', '=', '"', ':']) || path.contains(['\n', '\r']) {
        return None;
    }
    Some(path)
}

/// Whether the JVM will be able to open `file` as its `-Xlog` output. Java 9+ refuses to start
/// when it cannot: something that is not a file sits at that path, the file cannot be written,
/// or the folder does not accept a new file. (A log it cannot rotate is only a warning.)
/// Looks only: no existing file is created, renamed, truncated or removed.
fn xlog_file_usable(file: &Path) -> bool {
    match std::fs::metadata(file) {
        // Opening for append changes neither the content nor the name.
        Ok(meta) => meta.is_file() && std::fs::OpenOptions::new().append(true).open(file).is_ok(),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
            file.parent().is_some_and(folder_accepts_new_files)
        }
        Err(_) => false,
    }
}

/// Whether a new file can be made in `dir`, tried with a file of our own: the name is unique to
/// this process and moment and it is only ever created new, so nothing that exists is touched.
fn folder_accepts_new_files(dir: &Path) -> bool {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos());
    let own = dir.join(format!(
        ".arctic-write-check-{}-{nanos}",
        std::process::id()
    ));
    let made = std::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&own)
        .is_ok();
    if made {
        let _ = std::fs::remove_file(&own);
    }
    made
}

/// JVM flags that write a small rotating safepoint/GC log to `logs_dir`. Empty when the Java
/// version is unknown (a custom Java), when the player configured their own logging, when the
/// folder cannot be created, or (Java 9+) when the JVM could not open the log file: a logging
/// flag must never be the reason the game does not start.
pub fn flags(java_major: Option<u32>, logs_dir: &Path, user_args: &[String]) -> Vec<String> {
    let Some(major) = java_major else {
        return Vec::new();
    };
    if user_configured(user_args) || std::fs::create_dir_all(logs_dir).is_err() {
        return Vec::new();
    }
    let path = logs_dir.join(LOG_NAME);
    let file = path.display().to_string();
    if major >= 9 {
        let Some(file) = xlog_path(&file) else {
            return Vec::new();
        };
        if !xlog_file_usable(&path) {
            return Vec::new();
        }
        // Unified logging: pauses at info level only, three 5 MB files.
        // The file name is quoted: unquoted, the JVM splits `C:/Users/...` at the drive colon,
        // reads the rest of the path as decorators and refuses to start (crash #1027).
        vec![format!(
            "-Xlog:safepoint*=info,gc*=info:file=\"{file}\":time,uptime,level,tags:filecount=3,filesize=5m"
        )]
    } else {
        // Java 8 has no safepoint log of its own; "application threads were stopped" covers it.
        // PrintSafepointStatistics is left out: it writes to stdout and slows every safepoint.
        vec![
            format!("-Xloggc:{file}"),
            "-XX:+PrintGCDetails".into(),
            "-XX:+PrintGCDateStamps".into(),
            "-XX:+PrintGCApplicationStoppedTime".into(),
            "-XX:+UseGCLogFileRotation".into(),
            "-XX:NumberOfGCLogFiles=3".into(),
            "-XX:GCLogFileSize=5M".into(),
        ]
    }
}

/// The end of the newest GC log file this run wrote, as a report section (empty if none).
pub fn report_section(
    logs_dir: &Path,
    since: std::time::SystemTime,
    max_bytes: usize,
) -> Option<String> {
    let newest = std::fs::read_dir(logs_dir)
        .ok()?
        .filter_map(Result::ok)
        .filter(|e| e.file_name().to_string_lossy().starts_with(LOG_NAME))
        .filter_map(|e| {
            let meta = e.metadata().ok()?;
            let modified = meta.modified().ok()?;
            (meta.is_file() && modified >= since).then(|| (modified, e.path()))
        })
        .max_by_key(|(modified, _)| *modified)?
        .1;
    let bytes = std::fs::read(&newest).ok()?;
    let mut start = bytes.len().saturating_sub(max_bytes);
    // Begin on a line boundary.
    if start > 0
        && let Some(nl) = bytes[start..].iter().position(|&b| b == b'\n')
    {
        start += nl + 1;
    }
    let tail = String::from_utf8_lossy(&bytes[start..]);
    let name = newest.file_name()?.to_string_lossy().into_owned();
    Some(format!("---- logs/{name} (tail) ----\n{}", tail.trim_end()))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn dir() -> tempfile::TempDir {
        tempfile::tempdir().unwrap()
    }

    #[test]
    fn java_9_plus_uses_one_rotating_unified_log() {
        let tmp = dir();
        for major in [9, 17, 21, 25] {
            let args = flags(Some(major), tmp.path(), &[]);
            assert_eq!(args.len(), 1);
            // Quoted, so a Windows drive colon is not read as an option separator (#1027).
            assert!(args[0].starts_with("-Xlog:safepoint*=info,gc*=info:file=\""));
            assert!(args[0].contains("jvm-gc.log\":time"));
            assert!(args[0].contains(LOG_NAME));
            assert!(args[0].ends_with(":time,uptime,level,tags:filecount=3,filesize=5m"));
        }
    }

    #[test]
    fn java_8_uses_rotating_gc_log_flags() {
        let tmp = dir();
        let args = flags(Some(8), tmp.path(), &[]);
        assert!(args[0].starts_with("-Xloggc:") && args[0].contains(LOG_NAME));
        for want in [
            "-XX:+PrintGCDetails",
            "-XX:+PrintGCDateStamps",
            "-XX:+PrintGCApplicationStoppedTime",
            "-XX:+UseGCLogFileRotation",
            "-XX:NumberOfGCLogFiles=3",
            "-XX:GCLogFileSize=5M",
        ] {
            assert!(args.iter().any(|a| a == want), "{want}");
        }
        assert!(!args.iter().any(|a| a.starts_with("-Xlog:")));
    }

    #[test]
    fn xlog_path_handles_windows_paths() {
        assert_eq!(
            xlog_path(r"C:\Users\Test User\arctic\logs\jvm-gc.log").as_deref(),
            Some("C:/Users/Test User/arctic/logs/jvm-gc.log")
        );
        assert_eq!(
            xlog_path("/home/a/logs/x.log").as_deref(),
            Some("/home/a/logs/x.log")
        );
        for bad in [r"C:\a,b\x.log", r"D:\a=b\x.log", "/a:b/x.log", r"C:\a\C:x"] {
            assert!(xlog_path(bad).is_none(), "{bad}");
        }
    }

    #[test]
    fn xlog_path_keeps_non_ascii_paths() {
        assert_eq!(
            xlog_path("C:\\Users\\Üñï Çødé\\arctic\\logs\\jvm-gc.log").as_deref(),
            Some("C:/Users/Üñï Çødé/arctic/logs/jvm-gc.log")
        );
        assert_eq!(
            xlog_path("D:\\Игры\\目录\\logs\\jvm-gc.log").as_deref(),
            Some("D:/Игры/目录/logs/jvm-gc.log")
        );
        assert_eq!(
            xlog_path("/home/üñï/logs/jvm-gc.log").as_deref(),
            Some("/home/üñï/logs/jvm-gc.log")
        );
    }

    #[test]
    fn a_non_ascii_game_folder_still_gets_the_quoted_log_flag() {
        let tmp = dir();
        let logs = tmp.path().join("Üñï Çødé 目录").join("logs");
        let args = flags(Some(21), &logs, &[]);
        assert_eq!(args.len(), 1, "{args:?}");
        assert!(
            args[0].contains("/Üñï Çødé 目录/logs/jvm-gc.log\":time"),
            "{}",
            args[0]
        );
    }

    /// The real JVM takes the quoted flag for a folder with spaces and non-ASCII letters,
    /// starts, and writes the log there. Skipped when no `java` (9+) is installed.
    #[test]
    fn a_real_jvm_starts_with_the_flag_for_a_non_ascii_folder() {
        let version = std::process::Command::new("java").arg("-version").output();
        let Ok(version) = version else { return };
        let banner = String::from_utf8_lossy(&version.stderr).into_owned();
        if !version.status.success() || banner.contains("version \"1.") {
            return;
        }
        let tmp = dir();
        // java.exe takes its command line in the system code page, so on Windows the folder
        // keeps to letters of the usual Western one; elsewhere anything goes.
        let folder = if cfg!(windows) {
            "Üñï Çødé"
        } else {
            "Üñï Çødé 目录"
        };
        let logs = tmp.path().join(folder).join("logs");
        let args = flags(Some(17), &logs, &[]);
        assert_eq!(args.len(), 1);
        let run = std::process::Command::new("java")
            .args(&args)
            .arg("-version")
            .output()
            .unwrap();
        assert!(
            run.status.success(),
            "{}{}",
            String::from_utf8_lossy(&run.stdout),
            String::from_utf8_lossy(&run.stderr)
        );
        assert!(logs.join(LOG_NAME).is_file());
    }

    #[test]
    fn java_9_plus_gets_no_flags_when_the_log_file_cannot_be_opened() {
        let tmp = dir();
        // Something that is not a file sits where the log goes.
        std::fs::create_dir(tmp.path().join(LOG_NAME)).unwrap();
        assert!(flags(Some(17), tmp.path(), &[]).is_empty());
        // Java 8 only warns about a log it cannot open, so it keeps its flags.
        assert!(!flags(Some(8), tmp.path(), &[]).is_empty());
    }

    #[test]
    fn the_usable_check_leaves_the_folder_as_it_found_it() {
        let tmp = dir();
        let log = tmp.path().join(LOG_NAME);
        assert_eq!(flags(Some(21), tmp.path(), &[]).len(), 1);
        assert!(!log.exists(), "no empty file for the JVM to rotate");
        std::fs::write(&log, "old run\n").unwrap();
        assert_eq!(flags(Some(21), tmp.path(), &[]).len(), 1);
        assert_eq!(std::fs::read_to_string(&log).unwrap(), "old run\n");
        let names: Vec<_> = std::fs::read_dir(tmp.path())
            .unwrap()
            .map(|e| e.unwrap().file_name())
            .collect();
        assert_eq!(names, [std::ffi::OsString::from(LOG_NAME)]);
    }

    /// The check used to move the log to `jvm-gc.log.probe` and back, which replaced whatever
    /// already had that name. Nothing next to the log may be touched.
    #[test]
    fn the_usable_check_never_touches_other_files() {
        let tmp = dir();
        let log = tmp.path().join(LOG_NAME);
        let probe = tmp.path().join(format!("{LOG_NAME}.probe"));
        std::fs::write(&log, "old run\n").unwrap();
        std::fs::write(&probe, "somebody's file\n").unwrap();
        assert_eq!(flags(Some(21), tmp.path(), &[]).len(), 1);
        assert_eq!(
            std::fs::read_to_string(&probe).unwrap(),
            "somebody's file\n"
        );
        assert_eq!(std::fs::read_to_string(&log).unwrap(), "old run\n");
    }

    /// With the old move-and-move-back check a folder that stops accepting renames half way
    /// stranded the log under another name. A folder that cannot be written is only looked at.
    #[cfg(unix)]
    #[test]
    fn a_read_only_folder_gets_no_flags_and_keeps_its_log() {
        use std::os::unix::fs::PermissionsExt;
        let tmp = dir();
        let logs = tmp.path().join("logs");
        std::fs::create_dir(&logs).unwrap();
        let read_only = |on: bool| {
            let mode = if on { 0o555 } else { 0o755 };
            std::fs::set_permissions(&logs, std::fs::Permissions::from_mode(mode)).unwrap();
        };
        read_only(true);
        // root ignores permissions; nothing to check then.
        if std::fs::write(logs.join("x"), "").is_ok() {
            read_only(false);
            return;
        }
        // No log yet and none can be made: Java 9+ would not start.
        assert!(flags(Some(21), &logs, &[]).is_empty());
        read_only(false);
        std::fs::write(logs.join(LOG_NAME), "old run\n").unwrap();
        read_only(true);
        // An existing writable log is appended to even when it cannot be rotated.
        assert_eq!(flags(Some(21), &logs, &[]).len(), 1);
        read_only(false);
        let names: Vec<_> = std::fs::read_dir(&logs)
            .unwrap()
            .map(|e| e.unwrap().file_name())
            .collect();
        assert_eq!(names, [std::ffi::OsString::from(LOG_NAME)]);
        assert_eq!(
            std::fs::read_to_string(logs.join(LOG_NAME)).unwrap(),
            "old run\n"
        );
    }

    #[test]
    fn unknown_java_gets_no_flags() {
        assert!(flags(None, dir().path(), &[]).is_empty());
    }

    #[test]
    fn own_logging_arguments_win() {
        let tmp = dir();
        for own in [
            "-Xlog:gc:file=x.log",
            "-Xlog:disable",
            "-Xloggc:gc.log",
            "-verbose:gc",
            "-XX:+PrintGCDetails",
            "-XX:-PrintGCDateStamps",
            "-XX:+UseGCLogFileRotation",
            "-XX:GCLogFileSize=1M",
            "-XX:+PrintSafepointStatistics",
        ] {
            for major in [8, 17] {
                assert!(
                    flags(Some(major), tmp.path(), &[own.to_owned()]).is_empty(),
                    "{own} on Java {major}"
                );
            }
        }
        let unrelated = ["-XX:+UseG1GC".to_owned(), "-Xmx4G".to_owned()];
        assert!(!flags(Some(17), tmp.path(), &unrelated).is_empty());
    }

    #[test]
    fn report_section_takes_the_newest_file_tail_from_a_line_start() {
        let tmp = dir();
        let before = std::time::SystemTime::now() - std::time::Duration::from_secs(5);
        assert!(report_section(tmp.path(), before, 100).is_none());
        std::fs::write(
            tmp.path().join("jvm-gc.log"),
            "first line\nsecond line\nthird line\n",
        )
        .unwrap();
        let section = report_section(tmp.path(), before, 20).unwrap();
        assert_eq!(section, "---- logs/jvm-gc.log (tail) ----\nthird line");
        let later = std::time::SystemTime::now() + std::time::Duration::from_secs(60);
        assert!(report_section(tmp.path(), later, 100).is_none());
    }
}
