//! Linux pre-launch display probe for LWJGL 2 versions (<= 1.12.2).
//!
//! LWJGL 2 reads its display modes from `xrandr`; when that yields nothing the game dies with
//! "No modes available". The probe runs `xrandr -q` once with a short timeout and returns one
//! log line (`LOG_PREFIX ...`) that the crash diagnosis reads back. It runs nothing else, sends
//! nothing anywhere and logs only the session type, whether the display variables are set (a
//! plain `:0` style name is kept, anything else is just "set") and a few truncated lines of
//! xrandr output.

use std::io::Read;
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};

/// Stable prefix of the log line; `crash.rs` looks for it.
pub const LOG_PREFIX: &str = "[Arctic] Linux display probe:";

const TIMEOUT: Duration = Duration::from_secs(2);
const MAX_LINES: usize = 4;
const MAX_LINE_CHARS: usize = 100;
const MAX_TOTAL_CHARS: usize = 360;

/// How the probed command ended.
#[derive(Debug, PartialEq, Eq)]
pub(crate) enum Outcome {
    Exited {
        code: Option<i32>,
        stdout: String,
        stderr: String,
    },
    TimedOut,
    SpawnFailed(std::io::ErrorKind),
}

/// Whether a launch argument list belongs to an LWJGL 2 game (Minecraft 1.12.2 and older).
pub fn uses_lwjgl2(args: &[String]) -> bool {
    args.iter().any(|a| {
        let a = a.replace('\\', "/");
        a.contains("lwjgl-2.") || a.contains("lwjgl_util-2.") || a.contains("/lwjgl/lwjgl/2.")
    })
}

/// The probe line, or `None` when it does not apply (not Linux, or not LWJGL 2).
pub fn line_for(args: &[String]) -> Option<String> {
    if !cfg!(target_os = "linux") || !uses_lwjgl2(args) {
        return None;
    }
    let outcome = run("xrandr", &["-q"], TIMEOUT);
    Some(format_line(
        std::env::var("XDG_SESSION_TYPE").ok().as_deref(),
        std::env::var("DISPLAY").ok().as_deref(),
        std::env::var("WAYLAND_DISPLAY").ok().as_deref(),
        &outcome,
    ))
}

/// Run `program`, kill it after `timeout`. Never blocks longer and never panics.
pub(crate) fn run(program: &str, args: &[&str], timeout: Duration) -> Outcome {
    let mut child = match Command::new(program)
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
    {
        Ok(child) => child,
        Err(e) => return Outcome::SpawnFailed(e.kind()),
    };
    // Read on threads (bounded) so a chatty child can't fill a pipe and stall.
    let drain = |stream: Option<Box<dyn Read + Send>>| {
        std::thread::spawn(move || {
            let mut buf = Vec::new();
            if let Some(stream) = stream {
                let _ = stream.take(16 * 1024).read_to_end(&mut buf);
            }
            String::from_utf8_lossy(&buf).into_owned()
        })
    };
    let out = drain(child.stdout.take().map(|s| Box::new(s) as _));
    let err = drain(child.stderr.take().map(|s| Box::new(s) as _));
    let started = Instant::now();
    let status = loop {
        match child.try_wait() {
            Ok(Some(status)) => break Some(status),
            Ok(None) if started.elapsed() >= timeout => break None,
            Ok(None) => std::thread::sleep(Duration::from_millis(5)),
            Err(_) => break None,
        }
    };
    let Some(status) = status else {
        let _ = child.kill();
        let _ = child.wait();
        // The pipes close with the child; the readers end on their own.
        return Outcome::TimedOut;
    };
    Outcome::Exited {
        code: status.code(),
        stdout: out.join().unwrap_or_default(),
        stderr: err.join().unwrap_or_default(),
    }
}

/// A display name that is safe to log: `:0`, `:1.0` or `wayland-0`; anything else is "set".
pub(crate) fn sanitize_display(value: Option<&str>) -> String {
    let Some(v) = value.filter(|v| !v.is_empty()) else {
        return "unset".into();
    };
    let digits = |s: &str, max: usize| {
        !s.is_empty() && s.len() <= max && s.bytes().all(|b| b.is_ascii_digit())
    };
    let x11 = v.strip_prefix(':').is_some_and(|rest| {
        let (n, screen) = rest.split_once('.').unwrap_or((rest, "0"));
        digits(n, 3) && digits(screen, 2)
    });
    let wayland = v.strip_prefix("wayland-").is_some_and(|n| digits(n, 3));
    if x11 || wayland {
        v.to_owned()
    } else {
        "set".into()
    }
}

fn sanitize_session(value: Option<&str>) -> &'static str {
    match value.map(str::trim) {
        None | Some("") => "unset",
        Some("x11") => "x11",
        Some("wayland") => "wayland",
        Some("tty") => "tty",
        Some("mir") => "mir",
        Some("unspecified") => "unspecified",
        Some(_) => "other",
    }
}

/// The first few non-empty lines, each and the whole cut short, joined with " | ".
pub(crate) fn cap_output(text: &str) -> String {
    let mut out = String::new();
    for line in text
        .lines()
        .map(str::trim)
        .filter(|l| !l.is_empty())
        .take(MAX_LINES)
    {
        if !out.is_empty() {
            out.push_str(" | ");
        }
        out.extend(
            line.chars()
                .filter(|c| !c.is_control())
                .take(MAX_LINE_CHARS),
        );
    }
    if out.chars().count() > MAX_TOTAL_CHARS {
        out = out.chars().take(MAX_TOTAL_CHARS).collect();
        out.push_str("...");
    }
    out
}

pub(crate) fn format_line(
    session: Option<&str>,
    display: Option<&str>,
    wayland: Option<&str>,
    outcome: &Outcome,
) -> String {
    let xrandr = match outcome {
        Outcome::Exited {
            code,
            stdout,
            stderr,
        } => {
            let ok = *code == Some(0);
            let code = code.map_or_else(|| "killed by signal".to_owned(), |c| format!("exit {c}"));
            // A failed run: its error text; a good run: the first lines of the mode list.
            let text = if ok || stderr.trim().is_empty() {
                stdout
            } else {
                stderr
            };
            let shown = cap_output(text);
            if shown.is_empty() {
                format!("{code}, no output")
            } else {
                format!("{code}, output: {shown}")
            }
        }
        Outcome::TimedOut => format!("timed out after {}s", TIMEOUT.as_secs()),
        Outcome::SpawnFailed(kind) => format!("could not run ({kind})"),
    };
    format!(
        "{LOG_PREFIX} session={}; DISPLAY={}; WAYLAND_DISPLAY={}; xrandr -q: {xrandr}",
        sanitize_session(session),
        sanitize_display(display),
        sanitize_display(wayland),
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    fn args(a: &[&str]) -> Vec<String> {
        a.iter().map(|s| (*s).to_owned()).collect()
    }

    #[test]
    fn detects_lwjgl2_classpaths() {
        assert!(uses_lwjgl2(&args(&[
            "-cp",
            "/g/libraries/org/lwjgl/lwjgl/lwjgl/2.9.4-nightly-20150209/lwjgl-2.9.4-nightly-20150209.jar:x.jar"
        ])));
        assert!(uses_lwjgl2(&args(&["C:\\l\\lwjgl_util-2.9.2.jar"])));
        assert!(!uses_lwjgl2(&args(&[
            "-cp",
            "/g/org/lwjgl/lwjgl/3.3.3/lwjgl-3.3.3.jar"
        ])));
    }

    #[test]
    fn display_names_are_sanitized() {
        assert_eq!(sanitize_display(None), "unset");
        assert_eq!(sanitize_display(Some("")), "unset");
        assert_eq!(sanitize_display(Some(":0")), ":0");
        assert_eq!(sanitize_display(Some(":10.1")), ":10.1");
        assert_eq!(sanitize_display(Some("wayland-0")), "wayland-0");
        assert_eq!(sanitize_display(Some("myhost.lan:0")), "set");
        assert_eq!(sanitize_display(Some("/run/user/1000/x")), "set");
        assert_eq!(sanitize_session(Some("Wayland")), "other");
        assert_eq!(sanitize_session(Some("wayland")), "wayland");
    }

    #[test]
    fn output_is_capped() {
        let many = (0..20)
            .map(|i| format!("line {i}"))
            .collect::<Vec<_>>()
            .join("\n");
        assert_eq!(cap_output(&many), "line 0 | line 1 | line 2 | line 3");
        let long = "x".repeat(500);
        assert_eq!(cap_output(&long).len(), MAX_LINE_CHARS);
        let wide = format!("{0}\n{0}\n{0}\n{0}", "y".repeat(100));
        let capped = cap_output(&wide);
        assert!(capped.ends_with("...") && capped.chars().count() <= MAX_TOTAL_CHARS + 3);
        assert_eq!(cap_output("a\u{1b}[31m\n\n  \n"), "a[31m");
        assert_eq!(cap_output(""), "");
    }

    #[test]
    fn spawn_failure_is_reported() {
        let out = run(
            "arctic-no-such-xrandr-binary",
            &["-q"],
            Duration::from_secs(1),
        );
        assert!(matches!(out, Outcome::SpawnFailed(_)));
        let line = format_line(Some("x11"), Some(":0"), None, &out);
        assert!(line.starts_with(LOG_PREFIX));
        assert!(line.contains("could not run"), "{line}");
    }

    #[cfg(unix)]
    #[test]
    fn slow_command_is_killed_at_the_timeout() {
        let started = Instant::now();
        let out = run("sh", &["-c", "sleep 30"], Duration::from_millis(150));
        assert_eq!(out, Outcome::TimedOut);
        assert!(started.elapsed() < Duration::from_secs(5));
    }

    #[cfg(unix)]
    #[test]
    fn exit_status_and_output_are_captured() {
        let out = run(
            "sh",
            &["-c", "echo 'Can not open display' >&2; exit 1"],
            Duration::from_secs(5),
        );
        let line = format_line(Some("wayland"), Some(":0"), Some("wayland-0"), &out);
        assert_eq!(
            line,
            "[Arctic] Linux display probe: session=wayland; DISPLAY=:0; WAYLAND_DISPLAY=wayland-0; xrandr -q: exit 1, output: Can not open display"
        );
        let ok = run(
            "sh",
            &["-c", "echo 'Screen 0: minimum 8 x 8'"],
            Duration::from_secs(5),
        );
        assert!(format_line(None, None, None, &ok).contains("exit 0, output: Screen 0"));
        let empty = run("sh", &["-c", "exit 0"], Duration::from_secs(5));
        assert!(format_line(None, None, None, &empty).ends_with("exit 0, no output"));
    }
}
