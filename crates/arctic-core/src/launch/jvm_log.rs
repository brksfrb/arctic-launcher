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

/// The path as `-Xlog` accepts it in `file=`: forward slashes, and `None` when it holds a
/// character the option syntax would split on (`,` `=` `"`, or a `:` other than a Windows drive
/// letter), so an odd game folder gets no log rather than a JVM that fails to start. Java 9 to 16
/// split on a drive letter's colon too (JDK-8215398, fixed in 17: "Invalid decorator", the JVM
/// refuses to start, crash #1027), so a drive-letter path gets no log there.
fn xlog_path(path: &str, java_major: u32) -> Option<String> {
    let path = path.replace('\\', "/");
    let bytes = path.as_bytes();
    let rest = if bytes.len() >= 2 && bytes[0].is_ascii_alphabetic() && bytes[1] == b':' {
        if java_major < 17 {
            return None;
        }
        &path[2..]
    } else {
        &path[..]
    };
    if rest.contains([',', '=', '"', ':']) || path.contains('\n') {
        return None;
    }
    Some(path)
}

/// JVM flags that write a small rotating safepoint/GC log to `logs_dir`. Empty when the Java
/// version is unknown (a custom Java), when the player configured their own logging, or when
/// the folder cannot be created.
pub fn flags(java_major: Option<u32>, logs_dir: &Path, user_args: &[String]) -> Vec<String> {
    let Some(major) = java_major else {
        return Vec::new();
    };
    if user_configured(user_args) || std::fs::create_dir_all(logs_dir).is_err() {
        return Vec::new();
    }
    let file = logs_dir.join(LOG_NAME);
    let file = file.display().to_string();
    if major >= 9 {
        let Some(file) = xlog_path(&file, major) else {
            return Vec::new();
        };
        // Unified logging: pauses at info level only, three 5 MB files.
        vec![format!(
            "-Xlog:safepoint*=info,gc*=info:file={file}:time,uptime,level,tags:filecount=3,filesize=5m"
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
        // Java 9-16 cannot take a drive-letter path (the Windows temp folder): no log there.
        let drive_letter = xlog_path(&tmp.path().display().to_string(), 16).is_none();
        for major in [9, 16] {
            assert_eq!(
                flags(Some(major), tmp.path(), &[]).is_empty(),
                drive_letter,
                "Java {major}"
            );
        }
        for major in [17, 21, 25] {
            let args = flags(Some(major), tmp.path(), &[]);
            assert_eq!(args.len(), 1);
            assert!(args[0].starts_with("-Xlog:safepoint*=info,gc*=info:file="));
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
            xlog_path(r"C:\Users\Ann Lee\arctic\logs\jvm-gc.log", 17).as_deref(),
            Some("C:/Users/Ann Lee/arctic/logs/jvm-gc.log")
        );
        assert_eq!(
            xlog_path("/home/a/logs/x.log", 9).as_deref(),
            Some("/home/a/logs/x.log")
        );
        for bad in [r"C:\a,b\x.log", r"D:\a=b\x.log", "/a:b/x.log", r"C:\a\C:x"] {
            assert!(xlog_path(bad, 21).is_none(), "{bad}");
        }
    }

    #[test]
    fn java_9_to_16_get_no_drive_letter_path() {
        // Crash #1027: Java 16 (Minecraft 1.17.x) read `C:` as the end of the file name.
        for major in [9, 11, 16] {
            assert!(
                xlog_path(r"C:\Users\a\logs\jvm-gc.log", major).is_none(),
                "{major}"
            );
            assert!(
                xlog_path("/home/a/logs/jvm-gc.log", major).is_some(),
                "{major}"
            );
        }
        assert!(xlog_path(r"C:\Users\a\logs\jvm-gc.log", 17).is_some());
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
