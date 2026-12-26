//! Best-effort Windows native crash evidence. Never infer a culprit from loaded DLLs.

#[cfg(any(windows, test))]
mod wer;

#[cfg(windows)]
use std::time::{Duration, Instant, SystemTime};

pub(crate) fn is_native(code: i32) -> bool {
    matches!(
        code as u32,
        0xC0000005 | 0xC0000409 | 0xC0000374 | 0xC000001D
    )
}

/// Whether to look up Windows' crash record for this exit. Native exit statuses always qualify.
/// Any other nonzero status (such as -1 from fail-fast, or a small code like 77 that nothing
/// called `System.exit` for) qualifies only when the tracer saw the JVM skip its shutdown hook,
/// so ordinary Java exits never pay for the lookup.
#[cfg(any(windows, test))]
pub(crate) fn should_collect(
    code: i32,
    hook: crate::crash::ShutdownHook,
    killed: bool,
    crash_files: bool,
) -> bool {
    if killed || crash_files || code == 0 {
        return false;
    }
    is_native(code) || hook == crate::crash::ShutdownHook::DidNotRun
}

#[cfg(any(windows, test))]
#[derive(Debug, PartialEq, Eq)]
struct Fault {
    module: String,
    version: String,
    exception: String,
    offset: String,
}

#[cfg(any(windows, test))]
fn java_exe(name: &str) -> bool {
    ["javaw.exe", "java.exe", "Arctic Client.exe"]
        .iter()
        .any(|exe| exe.eq_ignore_ascii_case(name))
}

#[cfg(any(windows, test))]
fn file_name(path: &str) -> &str {
    path.rsplit(['\\', '/']).next().unwrap_or("").trim()
}

#[cfg(any(windows, test))]
fn process_id(value: &str) -> Option<u32> {
    match value
        .strip_prefix("0x")
        .or_else(|| value.strip_prefix("0X"))
    {
        Some(hex) => u32::from_str_radix(hex, 16).ok(),
        None => value.parse().ok(),
    }
}

#[cfg(any(windows, test))]
fn parse(text: &str, pid: u32, exe: &str) -> Option<Fault> {
    // /l:en-US makes the rendered Application Error fields independent of OS language.
    for event in text.split("Event[") {
        let field = |name: &str| -> Option<&str> {
            event
                .lines()
                .find_map(|line| line.trim().strip_prefix(name))
                .map(str::trim)
        };
        // Real Application Error events always carry the process id; another instance of the
        // same executable crashing inside the time window must not be attributed to this one.
        if field("Faulting process id:").and_then(process_id) != Some(pid) {
            continue;
        }
        let Some(app) = field("Faulting application name:").and_then(|a| a.split(',').next())
        else {
            continue;
        };
        let app = app.trim();
        if !(java_exe(app) || (!exe.is_empty() && app.eq_ignore_ascii_case(file_name(exe)))) {
            continue;
        }
        let Some(module) = field("Faulting module name:") else {
            continue;
        };
        let Some((module, rest)) = module.split_once(", version:") else {
            continue;
        };
        let version = rest.split(',').next().unwrap_or("").trim();
        // Keep file names only: Windows event paths contain user names.
        let module = file_name(module);
        let (Some(exception), Some(offset)) = (field("Exception code:"), field("Fault offset:"))
        else {
            continue;
        };
        if module.is_empty() || module.contains(';') || module.chars().any(char::is_control) {
            continue;
        }
        return Some(Fault {
            module: module.into(),
            version: version.into(),
            exception: exception.into(),
            offset: offset.into(),
        });
    }
    None
}

/// Evidence from the Application log: Application Error 1000 (carries the PID) or, when
/// there is none, Windows Error Reporting 1001 (no PID).
#[cfg(any(windows, test))]
fn parse_events(text: &str, pid: u32, exe: &str) -> Option<(Fault, &'static str)> {
    if let Some(fault) = parse(text, pid, exe) {
        return Some((fault, ""));
    }
    parse_1001(text, pid, exe).map(|fault| (fault, "; source=Event1001"))
}

/// Event 1001 has no process id, so it is used only when the executable matches, the query
/// window already limits the time, and nothing else could have produced it: a single distinct
/// signature, and no Application Error 1000 from another process of the same executable.
#[cfg(any(windows, test))]
fn parse_1001(text: &str, pid: u32, exe: &str) -> Option<Fault> {
    let wanted = |app: &str| {
        let app = app.trim();
        java_exe(app) || (!exe.is_empty() && app.eq_ignore_ascii_case(file_name(exe)))
    };
    let mut found: Vec<Fault> = Vec::new();
    for event in text.split("Event[") {
        let field = |name: &str| -> Option<&str> {
            event
                .lines()
                .find_map(|line| line.trim().strip_prefix(name))
                .map(str::trim)
        };
        if let Some(app) = field("Faulting application name:") {
            // Another instance of the same program crashed in the window.
            let other = field("Faulting process id:").and_then(process_id) != Some(pid);
            if other && wanted(app.split(',').next().unwrap_or("")) {
                return None;
            }
            continue;
        }
        if field("Event Name:").is_none_or(|n| !n.eq_ignore_ascii_case("APPCRASH")) {
            continue;
        }
        let (Some(app), Some(module)) = (field("P1:"), field("P4:")) else {
            continue;
        };
        if !wanted(app) {
            continue;
        }
        let module = file_name(module);
        if module.is_empty() || module.contains(';') || module.chars().any(char::is_control) {
            continue;
        }
        let hex = |name: &str| {
            field(name)
                .map(|v| v.trim_start_matches("0x").trim_start_matches("0X"))
                .filter(|v| !v.is_empty() && u64::from_str_radix(v, 16).is_ok())
                .map_or_else(|| "unknown".to_owned(), |v| format!("0x{v}"))
        };
        let version = field("P5:")
            .filter(|v| !v.is_empty() && v.bytes().all(|b| b.is_ascii_digit() || b == b'.'))
            .unwrap_or("unknown");
        let fault = Fault {
            module: module.into(),
            version: version.into(),
            exception: hex("P7:"),
            offset: hex("P8:"),
        };
        if !found.contains(&fault) {
            found.push(fault);
        }
    }
    // Two different signatures could belong to different processes.
    if found.len() == 1 { found.pop() } else { None }
}

/// Moments after process exit, relative to the start of collection, at which the Application
/// log is queried. Windows often writes events a second or two after the process is gone.
#[cfg(any(windows, test))]
const ATTEMPTS_MS: [u64; 6] = [0, 500, 1500, 3000, 6000, 8000];
#[cfg(any(windows, test))]
const BUDGET: std::time::Duration = std::time::Duration::from_secs(10);

/// How long to wait before an attempt. A late attempt (after a slow query) is skipped, except
/// the first one, so retries stay spaced without accumulating sleeps.
#[cfg(any(windows, test))]
fn attempt_wait(
    offset_ms: u64,
    elapsed: std::time::Duration,
    budget: std::time::Duration,
) -> Option<std::time::Duration> {
    let at = std::time::Duration::from_millis(offset_ms);
    if (offset_ms > 0 && at < elapsed) || at >= budget || elapsed >= budget {
        return None;
    }
    Some(at.saturating_sub(elapsed))
}

#[cfg(any(windows, test))]
const UNKNOWN: &str = "[Arctic diagnostics] native fault: no matching Application Error 1000, Windows Error Reporting 1001 or WER report captured (checked Application events 1000 and 1001 and the WER ReportArchive and ReportQueue folders); cause unknown";

// Only attribute a DLL to a mod when exactly one enabled jar actually bundles it.
#[cfg(any(windows, test))]
fn bundled_owner(mods: &std::path::Path, module: &str) -> Option<String> {
    let mut owners = Vec::new();
    let deadline = std::time::Instant::now() + std::time::Duration::from_millis(500);
    for entry in std::fs::read_dir(mods).ok()?.flatten() {
        if std::time::Instant::now() >= deadline {
            return None;
        }
        let path = entry.path();
        if path.extension().is_none_or(|e| e != "jar") {
            continue;
        }
        let Ok(file) = std::fs::File::open(&path) else {
            continue;
        };
        let Ok(zip) = zip::ZipArchive::new(file) else {
            continue;
        };
        if zip.file_names().any(|name| {
            name.rsplit('/')
                .next()
                .is_some_and(|n| n.eq_ignore_ascii_case(module))
        }) {
            let name = crate::crash_conflicts::read_jar(&path)
                .map(|m| m.id)
                .unwrap_or_else(|| entry.file_name().to_string_lossy().into_owned());
            owners.push(name.replace(['\n', '\r', ';'], "_"));
        }
    }
    (owners.len() == 1).then(|| owners.remove(0))
}

#[cfg(windows)]
fn query_event(
    pid: u32,
    exe: &str,
    begin: SystemTime,
    end: SystemTime,
    deadline: Instant,
) -> Option<(Fault, &'static str)> {
    use std::os::windows::process::CommandExt;
    use std::process::{Command, Stdio};
    let begin: chrono::DateTime<chrono::Utc> = begin.into();
    let end: chrono::DateTime<chrono::Utc> = end.into();
    // Older Windows event schemas have unnamed EventData fields. Match PID and
    // executable in the rendered parser rather than relying on that schema.
    let filter = format!(
        "/q:*[System[((Provider[@Name='Application Error'] and EventID=1000) or (Provider[@Name='Windows Error Reporting'] and EventID=1001)) and TimeCreated[@SystemTime>='{}' and @SystemTime<='{}']]]",
        begin.to_rfc3339_opts(chrono::SecondsFormat::Millis, true),
        end.to_rfc3339_opts(chrono::SecondsFormat::Millis, true)
    );
    let mut child = Command::new("wevtutil.exe")
        .args([
            "qe",
            "Application",
            &filter,
            "/c:30",
            "/rd:true",
            "/f:text",
            "/l:en-US",
            "/uni:false",
        ])
        .creation_flags(0x08000000) // CREATE_NO_WINDOW
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .ok()?;
    // Drain concurrently so a full pipe cannot stall the subprocess. Bound retained output.
    let stdout = child.stdout.take()?;
    let reader = std::thread::spawn(move || {
        use std::io::Read;
        let mut bytes = Vec::new();
        let _ = stdout.take(256 * 1024).read_to_end(&mut bytes);
        bytes
    });
    loop {
        match child.try_wait() {
            Ok(Some(status)) if status.success() => break,
            Ok(Some(_)) | Err(_) => return None,
            Ok(None) if Instant::now() < deadline => std::thread::sleep(Duration::from_millis(20)),
            Ok(None) => {
                let _ = child.kill();
                let _ = child.wait();
                return None;
            }
        }
    }
    while !reader.is_finished() && Instant::now() < deadline {
        std::thread::sleep(Duration::from_millis(10));
    }
    if !reader.is_finished() {
        return None;
    }
    let bytes = reader.join().ok()?;
    parse_events(&String::from_utf8_lossy(&bytes), pid, exe)
}

#[cfg(windows)]
pub(crate) fn collect(
    pid: u32,
    exe: &std::path::Path,
    start: SystemTime,
    exit: SystemTime,
    mods: &std::path::Path,
) -> String {
    let now = Instant::now();
    let deadline = now + BUDGET;
    let begin = start.max(exit - Duration::from_secs(15));
    let exe_name = exe.file_name().and_then(|n| n.to_str()).unwrap_or("");
    let mut fault = None;
    for ms in ATTEMPTS_MS {
        let Some(wait) = attempt_wait(ms, now.elapsed(), BUDGET) else {
            continue;
        };
        std::thread::sleep(wait);
        let attempt = deadline.min(Instant::now() + Duration::from_secs(3));
        if let Some(found) = query_event(pid, exe_name, begin, SystemTime::now(), attempt) {
            fault = Some(found);
            break;
        }
        // The report folder can appear a moment after the event log entry, so look every round
        // from the second on rather than once at the very end.
        if ms >= 1500
            && let Some(found) = exe
                .to_str()
                .and_then(|e| wer::collect(e, pid, start, exit, deadline))
        {
            fault = Some((found, "; source=WER"));
            break;
        }
    }
    // WER is only tried on the later rounds above, so make sure it was looked at at least once.
    if fault.is_none()
        && Instant::now() < deadline
        && let Some(found) = exe
            .to_str()
            .and_then(|e| wer::collect(e, pid, start, exit, deadline))
    {
        fault = Some((found, "; source=WER"));
    }
    let Some((fault, source)) = fault else {
        return UNKNOWN.into();
    };
    let owner = bundled_owner(mods, &fault.module)
        .map(|name| format!("; bundled mod={name}"))
        .unwrap_or_default();
    format!(
        "[Arctic diagnostics] native fault: module={}; version={}; exception={}; offset={}{source}{owner}",
        fault.module, fault.version, fault.exception, fault.offset
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn bundled_dll_owner_requires_a_unique_enabled_jar() {
        use std::io::Write;
        let dir = tempfile::tempdir().unwrap();
        let jar = |name: &str| {
            let mut zip =
                zip::ZipWriter::new(std::fs::File::create(dir.path().join(name)).unwrap());
            zip.start_file(
                "native/windows/mod-native.dll",
                zip::write::SimpleFileOptions::default(),
            )
            .unwrap();
            zip.write_all(b"dll").unwrap();
            zip.finish().unwrap();
        };
        jar("voice.jar");
        assert_eq!(
            bundled_owner(dir.path(), "mod-native.dll").as_deref(),
            Some("voice.jar")
        );
        assert!(bundled_owner(dir.path(), "other.dll").is_none());
        jar("other.jar");
        assert!(bundled_owner(dir.path(), "mod-native.dll").is_none());
    }
    #[test]
    fn application_error_1000() {
        let text = "Event[0]:\n  Event ID: 1000\n  Description:\nFaulting application name: Arctic Client.exe, version: 21.0.1.0, time stamp: 0x123\nFaulting module name: C:\\Users\\Alice\\nvoglv64.dll, version: 32.0.15.8266, time stamp: 0x456\nException code: 0xc0000409\nFault offset: 0x0000000000123456\nFaulting process id: 0x1234\nFaulting application path: C:\\Users\\Alice\\Arctic Client.exe";
        let f = parse(text, 0x1234, "Arctic Client.exe").unwrap();
        assert_eq!(
            f,
            Fault {
                module: "nvoglv64.dll".into(),
                version: "32.0.15.8266".into(),
                exception: "0xc0000409".into(),
                offset: "0x0000000000123456".into()
            }
        );
        assert!(parse(text, 99, "Arctic Client.exe").is_none());
        let other = text.replace("0x1234", "0x9999");
        assert_eq!(
            parse(&format!("{other}\n{text}"), 0x1234, "Arctic Client.exe"),
            Some(f)
        );
        assert!(
            parse(
                &text.replace("Arctic Client.exe", "other.exe"),
                0x1234,
                "Arctic Client.exe"
            )
            .is_none()
        );
        assert!(parse("unavailable", 0x1234, "").is_none());
    }

    const AMD: &str = "Event[3]:\n  Log Name: Application\n  Event ID: 1000\n  Description:\nFaulting application name: Arctic Client.exe, version: 21.0.8.0, time stamp: 0x6a1\nFaulting module name: C:\\Windows\\System32\\DriverStore\\FileRepository\\u0384.inf_amd64\\B384\\atio6axx.dll, version: 31.0.12031.1004, time stamp: 0x640f\nException code: 0xc0000005\nFault offset: 0x00000000009f1e2a\nFaulting process id: 0x1c8c\nFaulting application path: C:\\Users\\Burak\\AppData\\Arctic Client.exe\n";

    #[test]
    fn event_1000_for_a_gpu_driver_module_strips_paths() {
        let f = parse(AMD, 0x1c8c, "Arctic Client.exe").unwrap();
        assert_eq!(f.module, "atio6axx.dll");
        assert_eq!(f.version, "31.0.12031.1004");
        assert_eq!(f.exception, "0xc0000005");
        assert_eq!(f.offset, "0x00000000009f1e2a");
        // Decimal process ids are accepted too.
        assert!(parse(&AMD.replace("0x1c8c", "7308"), 0x1c8c, "").is_some());
    }

    #[test]
    fn event_1000_rejects_pid_and_executable_mismatches() {
        assert!(parse(AMD, 0x1c8d, "Arctic Client.exe").is_none());
        let other = AMD.replace("Arctic Client.exe, version", "notepad.exe, version");
        assert!(parse(&other, 0x1c8c, "Arctic Client.exe").is_none());
        // The launched executable's own name is accepted even if it is not a Java name.
        assert!(parse(&other, 0x1c8c, r"C:\Games\notepad.exe").is_some());
    }

    #[test]
    fn event_1000_without_a_process_id_is_never_matched() {
        let pidless = AMD.replace("Faulting process id: 0x1c8c\n", "");
        assert!(parse(&pidless, 1, "Arctic Client.exe").is_none());
        assert!(parse(&pidless, 0x1c8c, "").is_none());
        // A mismatching id is skipped, and a later event with the right id still matches.
        let mixed = format!("{}{AMD}", AMD.replace("0x1c8c", "0x9"));
        assert_eq!(parse(&mixed, 0x1c8c, "").unwrap().module, "atio6axx.dll");
        assert!(parse(&AMD.replace("0x1c8c", "0x9"), 0x1c8c, "").is_none());
    }

    #[test]
    fn event_1000_rejects_incomplete_or_hostile_fields() {
        assert!(parse(&AMD.replace("Faulting module name", "Other"), 0x1c8c, "").is_none());
        assert!(parse(&AMD.replace("Exception code:", "Code:"), 0x1c8c, "").is_none());
        let semi = AMD.replace("atio6axx.dll,", "a;b.dll,");
        assert!(parse(&semi, 0x1c8c, "").is_none());
    }

    const E1001: &str = "Event[1]:\n  Log Name: Application\n  Source: Windows Error Reporting\n  Event ID: 1001\n  Description:\nFault bucket 1234567, type 5\nEvent Name: APPCRASH\nResponse: Not available\nCab Id: 0\n\nProblem signature:\nP1: Arctic Client.exe\nP2: 21.0.8.0\nP3: 6a1\nP4: C:\\Windows\\System32\\ntdll.dll\nP5: 10.0.19041.1\nP6: 0abc\nP7: c0000409\nP8: 000000000009f1e2\nP9: 0000000000000007\nP10: \n\nAttached files:\nC:\\Users\\Alice\\x.txt\n";

    #[test]
    fn event_1001_is_used_only_without_a_pid_match() {
        let (f, source) = parse_events(E1001, 0x1c8c, "Arctic Client.exe").unwrap();
        assert_eq!(source, "; source=Event1001");
        assert_eq!(f.module, "ntdll.dll");
        assert_eq!(f.version, "10.0.19041.1");
        assert_eq!(f.exception, "0xc0000409");
        assert_eq!(f.offset, "0x000000000009f1e2");
        // A 1000 with the right PID wins over 1001.
        let both = format!("{E1001}{AMD}");
        let (f, source) = parse_events(&both, 0x1c8c, "").unwrap();
        assert_eq!((f.module.as_str(), source), ("atio6axx.dll", ""));
    }

    #[test]
    fn event_1001_rejects_ambiguity_and_other_programs() {
        // Another process of the same executable crashed in the window.
        let both = format!("{E1001}{AMD}");
        assert!(parse_events(&both, 0x1c8d, "Arctic Client.exe").is_none());
        // Different executable, different event name, or two distinct signatures.
        assert!(
            parse_1001(
                &E1001.replace("P1: Arctic Client.exe", "P1: notepad.exe"),
                1,
                ""
            )
            .is_none()
        );
        assert!(parse_1001(&E1001.replace("APPCRASH", "AppHangB1"), 1, "").is_none());
        let two = format!("{E1001}{}", E1001.replace("ntdll.dll", "other.dll"));
        assert!(parse_1001(&two, 1, "").is_none());
        // The same signature logged twice is not ambiguous.
        assert!(parse_1001(&format!("{E1001}{E1001}"), 1, "").is_some());
        // A 1000 from an unrelated program does not block it.
        let unrelated = AMD.replace("Arctic Client.exe, version", "notepad.exe, version");
        assert!(parse_1001(&format!("{unrelated}{E1001}"), 1, "").is_some());
        assert!(parse_1001("unavailable", 1, "").is_none());
    }

    #[test]
    fn event_1001_strips_paths_and_bad_fields() {
        assert!(parse_1001(&E1001.replace("ntdll.dll", "a;b.dll"), 1, "").is_none());
        assert!(
            parse_1001(
                &E1001.replace("P4: C:\\Windows\\System32\\ntdll.dll", "P4: "),
                1,
                ""
            )
            .is_none()
        );
        let odd = E1001
            .replace("P7: c0000409", "P7: zz")
            .replace("P5: 10.0.19041.1", "P5: x\\y");
        let f = parse_1001(&odd, 1, "").unwrap();
        assert_eq!(
            (f.exception.as_str(), f.version.as_str()),
            ("unknown", "unknown")
        );
        // P1 must not match P10.
        assert!(
            parse_1001(
                &E1001.replace("P1: Arctic Client.exe", "P10: Arctic Client.exe"),
                1,
                ""
            )
            .is_none()
        );
    }

    #[test]
    fn retry_schedule_stays_inside_the_budget() {
        use std::time::Duration as D;
        assert!(ATTEMPTS_MS.windows(2).all(|w| w[0] < w[1]));
        assert!(ATTEMPTS_MS.iter().all(|&m| D::from_millis(m) < BUDGET));
        assert_eq!(attempt_wait(0, D::ZERO, BUDGET), Some(D::ZERO));
        assert_eq!(attempt_wait(0, D::from_secs(2), BUDGET), Some(D::ZERO));
        assert_eq!(
            attempt_wait(1500, D::from_millis(500), BUDGET),
            Some(D::from_secs(1))
        );
        // A slow query that overran an attempt skips it instead of stacking sleeps.
        assert_eq!(attempt_wait(1500, D::from_secs(2), BUDGET), None);
        assert_eq!(attempt_wait(8000, D::from_secs(10), BUDGET), None);
        assert_eq!(attempt_wait(12_000, D::ZERO, BUDGET), None);
    }

    #[test]
    fn unknown_line_lists_what_was_checked() {
        assert!(
            UNKNOWN.starts_with(
                "[Arctic diagnostics] native fault: no matching Application Error 1000"
            )
        );
        assert!(
            UNKNOWN.contains("1001")
                && UNKNOWN.contains("ReportArchive")
                && UNKNOWN.ends_with("cause unknown")
        );
        assert!(!UNKNOWN.contains("module="));
    }

    #[test]
    fn collection_is_gated_on_exit_evidence() {
        use crate::crash::ShutdownHook::{DidNotRun, NotInstalled, Ran};
        // Exit -1 with a hook that never ran, no crash files: look it up.
        assert!(should_collect(-1, DidNotRun, false, false));
        assert!(should_collect(0xC0000005u32 as i32, Ran, false, false));
        // Ordinary exits, an existing crash report/hs_err, kills and unknown hooks: skip.
        assert!(!should_collect(-1, Ran, false, false));
        assert!(!should_collect(-1, NotInstalled, false, false));
        assert!(should_collect(1, DidNotRun, false, false));
        assert!(should_collect(77, DidNotRun, false, false));
        assert!(!should_collect(77, Ran, false, false));
        assert!(!should_collect(77, NotInstalled, false, false));
        assert!(!should_collect(77, DidNotRun, true, false));
        assert!(!should_collect(77, DidNotRun, false, true));
        assert!(!should_collect(1, Ran, false, false));
        assert!(!should_collect(0, DidNotRun, false, false));
        assert!(!should_collect(-1, DidNotRun, true, false));
        assert!(!should_collect(-1, DidNotRun, false, true));
        assert!(!should_collect(
            0xC0000005u32 as i32,
            DidNotRun,
            false,
            true
        ));
    }
}
