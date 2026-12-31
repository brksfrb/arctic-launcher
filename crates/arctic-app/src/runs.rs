//! Games started from the launcher, tracked by launch ID. Each copy keeps its
//! own log, can be stopped on its own, and gets its crash explained when it ends badly.

use std::borrow::Cow;
use std::collections::VecDeque;
use std::path::PathBuf;
use std::time::{Instant, SystemTime};

use arctic_core::crash::{self, Diagnosis};
use arctic_core::launch::exit_diagnostics::{DLL_NOT_FOUND, ExitDiagnostics};
use arctic_core::launch::logparse::{Level, LogLine};
use arctic_core::launch::startup::Stage;
use arctic_core::launch::{GameEvent, GameHandle};
use arctic_core::settings::{CrashReports, GameStartAction};
use eframe::egui;

use crate::app::{ArcticApp, LogSource};
use crate::motion::RateMeter;
use crate::tasks::{Event, LaunchId, ProgressSnapshot, Tasks};
use crate::toasts::{Kind, ToastAction};
use crate::{t, tf};
/// Game log lines kept in memory per run (older ones are dropped).
const LOG_LINES: usize = 20_000;
/// Log lines searched for a crash cause (the end is where it is).
const DIAGNOSE_LINES: usize = 4000;

pub enum RunState {
    Preparing {
        progress: ProgressSnapshot,
        meter: RateMeter,
    },
    /// Process started, waiting for the game window.
    Starting {
        game: GameHandle,
        /// What the game's log says it's doing.
        stage: Stage,
        since: Instant,
    },
    Running {
        game: GameHandle,
    },
    /// Finished; its log stays readable until the instance runs again.
    Ended,
}

pub struct Run {
    pub id: LaunchId,
    pub instance_id: String,
    copy: u32,
    /// The Minecraft version it runs (Vanilla can run several at once).
    pub version: String,
    /// "Vanilla · 26.3", for lists and the Logs tab.
    pub title: String,
    pub state: RunState,
    pub log: VecDeque<LogLine>,
    /// Bumped whenever `log` changes (for the Logs tab cache).
    pub log_rev: u64,
    pub game_dir: PathBuf,
    /// The launcher's folder for the instance (mod index, update history), once known.
    pub instance_dir: Option<PathBuf>,
    pub log_file: Option<PathBuf>,
    pub started: SystemTime,
    /// Launcher log lines logged before this launch began (see `logbook::lines_since`).
    pub launcher_mark: u64,
    /// Game events that overtook their `Launched` event.
    early: Vec<GameEvent>,
    /// The crash, ready to send if the player agrees.
    crash_report: Option<crash::Report>,
    exit_diagnostics: ExitDiagnostics,
    /// How Java was started (flags, classpath files), for the crash report.
    pub java: Option<String>,
    /// The player requested a stop; the resulting exit is not a crash.
    killed: bool,
    /// When the game process ended (for the final freeze/hang snapshot window).
    ended_at: Option<SystemTime>,
}

impl Run {
    pub fn is_active(&self) -> bool {
        !matches!(self.state, RunState::Ended)
    }

    /// The game process, once it's started and until it exits.
    pub fn game(&self) -> Option<&GameHandle> {
        match &self.state {
            RunState::Starting { game, .. } | RunState::Running { game } => Some(game),
            _ => None,
        }
    }

    pub fn clear_log(&mut self) {
        self.log.clear();
        self.log_rev += 1;
    }

    /// End the game and remember the player's intent before handling its exit.
    pub fn force_close(&mut self) {
        if let Some(game) = self.game() {
            game.kill();
            self.killed = true;
        }
    }

    /// Windows kills exit with 1, Unix kills with 137. Both mean "was stopped"
    /// when requested by the launcher, including requests seen only by the watcher.
    fn reported_exit_code(&mut self, code: Option<i32>, killed: bool) -> Option<i32> {
        self.killed |= killed;
        if self.killed { None } else { code }
    }

    pub fn push_log(&mut self, lines: impl IntoIterator<Item = LogLine>) {
        self.log_rev += 1;
        self.log.extend(lines);
        let excess = self.log.len().saturating_sub(LOG_LINES);
        self.log.drain(..excess);
    }

    /// Minecraft's own shutdown watchdog fired: quitting took too long
    /// (typically network threads hanging without internet).
    fn shutdown_watchdog_fired(&self) -> bool {
        self.log
            .iter()
            .rev()
            .take(400)
            .any(|l| l.text.contains("Client shutdown from post-main"))
    }

    /// The crash as a report, from the game log's end and the crash report it wrote.
    fn crash_report(&self, title: &str, code: Option<i32>) -> crash::Report {
        let mut lines: Vec<&str> = self.log.iter().map(|l| l.text.as_str()).collect();
        let mixin =
            fresh_diagnostic_sidecar(&self.game_dir, self.started, "arctic-mixin-failure.txt");
        if let Some(context) = &mixin {
            lines.push(context);
        }
        let hang = fresh_hang_dump(&self.game_dir, self.started);
        if let Some(dump) = &hang {
            lines.push(dump);
        }
        // Short freezes the in-game watchdog recorded this run (the same report, consent and scrubbing).
        let freezes = fresh_freeze_files(&self.game_dir, self.started);
        let gc_log = fresh_gc_log(&self.game_dir, self.started);
        // The game's own log file often says more than what it printed (a mod that quits quietly writes
        // only there), and Java writes a file of its own when it dies.
        let own_log = latest_log_tail(&self.game_dir, self.started);
        if !own_log.is_empty() {
            lines.push("---- logs/latest.log ----");
            lines.extend(own_log.iter().map(String::as_str));
        }
        // Keep both bounded snapshots and the fatal hang summary within the report's 8 KB log tail.
        // Put the newest render snapshot last so its stacks have priority in the report tail.
        // Before the freezes, so their summaries stay last. Pauses of the whole JVM: shows whether a freeze was a long safepoint or GC pause.
        if !freezes.is_empty() {
            lines.extend(gc_log.iter().map(String::as_str));
        }
        for freeze in freezes.iter().rev() {
            lines.push(freeze);
        }
        let hang_at_exit = freezes.first().and_then(|text| freeze_at_exit(text));
        if let Some(summary) = &hang_at_exit {
            lines.push(summary);
        }
        let written = newest_hs_err(&self.game_dir, self.started)
            .or_else(|| newest_crash_report(&self.game_dir, self.started));
        // What the launcher itself logged (a failed sign-in, a download, a launch step) often explains
        // a crash the game's own log doesn't.
        let launcher = crate::logbook::snapshot_if_changed(0)
            .map(|(_, lines)| lines)
            .unwrap_or_default();
        let launcher: Vec<&str> = launcher.iter().map(|l| l.text.as_str()).collect();
        // How it ended: a game that wrote nothing at all is otherwise a report with nothing in it.
        let java = self.java.as_deref().map(|j| match code {
            Some(c) => format!(
                "{j}\n(exit code {})\n{}",
                crash::exit_description(c),
                self.run_summary(written.is_some())
            ),
            None => format!("{j}\n{}", self.run_summary(written.is_some())),
        });
        let final_snapshot = self.final_snapshot(code);
        let instance_dir = self.instance_dir.as_deref();
        let index = instance_dir
            .map(arctic_core::mods::index_path)
            .unwrap_or_default();
        let mods = crash::instance_mod_files(&self.game_dir.join("mods"), &index);
        let mod_updates = instance_dir.map(arctic_core::mods::history::report_lines);
        crash::Report::build_with_run(
            &self.version,
            "",
            title,
            &lines,
            &launcher,
            written.as_deref(),
            crash::ReportRun {
                java: java.as_deref(),
                diagnostics: Some(&self.exit_diagnostics),
                mods: Some(&mods),
                mod_updates: mod_updates.as_deref(),
                final_snapshot: final_snapshot.as_deref(),
            },
        )
    }

    /// The last freeze snapshot or hang dump before a hang kill (exit 0xCFFFFFFF, or the shutdown
    /// hook did not run), for the report's priority part, which the log-tail trimming never cuts.
    fn final_snapshot(&self, code: Option<i32>) -> Option<String> {
        let log = self
            .log
            .iter()
            .map(|l| l.text.as_str())
            .collect::<Vec<_>>()
            .join("\n");
        let hook_missing = crash::ShutdownHook::from_log(&log) == crash::ShutdownHook::DidNotRun;
        let killed_by_os = code.is_some_and(|c| c as u32 == 0xCFFF_FFFF);
        if !(killed_by_os || hook_missing) {
            return None;
        }
        let ended = self.ended_at.unwrap_or_else(SystemTime::now);
        final_snapshot_before(&self.game_dir, self.started, ended)
    }

    /// How the run went, for a crash that left no error text: how long the game lived, how much it
    /// printed and whether it wrote a log of its own. Tells a game that died on start from one that
    /// died mid-play.
    fn run_summary(&self, has_report: bool) -> String {
        let lived = self.started.elapsed().map_or(0, |d| d.as_secs());
        let latest = self.game_dir.join("logs").join("latest.log");
        let own = match std::fs::metadata(&latest) {
            Err(_) => "none".to_owned(),
            Ok(m) if m.modified().is_ok_and(|t| t < self.started) => {
                "left over from an earlier run".to_owned()
            }
            Ok(m) => format!("{count} bytes", count = m.len()), // i18n-ignore
        };
        format!(
            "run: ended after {lived} s; {count} lines printed; logs/latest.log: {own}; crash report or hs_err: {value}", // i18n-ignore: diagnostics
            lived = lived,
            count = self.exit_diagnostics.output.count(),
            own = own,
            value = if has_report { "yes" } else { "none" }
        )
    }

    /// Memory a big pack was started with, if it was too little for it: the warning to show.
    pub fn memory_warning(&self) -> Option<String> {
        let given = crash::max_memory_mb(self.java.as_deref()?)?;
        let mods = arctic_core::launch::mod_count(&self.game_dir.join("mods"));
        crash::memory_warning(given, mods, arctic_core::system::total_memory_mb())
    }

    /// Why the game crashed, from its log and the crash report it wrote.
    #[cfg(test)]
    fn diagnose(&self) -> Option<Diagnosis> {
        arctic_core::crash_conflicts::diagnose_in(&self.crash_text(), &self.game_dir.join("mods"))
    }

    fn exit_diagnosis(&self, code: Option<i32>, shutdown_watchdog: bool) -> Option<Diagnosis> {
        if shutdown_watchdog {
            return None;
        }
        let code = code?;
        if code == 0 {
            let d = arctic_core::crash::diagnose(&self.crash_text())?;
            return (d.title == crash::OPENGL_UNAVAILABLE_TITLE).then_some(d);
        }
        if code == DLL_NOT_FOUND {
            return Some(self.exit_diagnostics.dll_diagnosis());
        }
        arctic_core::crash_conflicts::diagnose_exit_in_with_java(
            &self.crash_text(),
            code,
            &self.game_dir.join("mods"),
            self.java.as_deref(),
        )
    }

    /// The end of the game's log and the crash report it wrote, as one text.
    fn crash_text(&self) -> String {
        let skip = self.log.len().saturating_sub(DIAGNOSE_LINES);
        let mut text: String = self
            .log
            .iter()
            .skip(skip)
            .map(|l| l.text.as_str())
            .collect::<Vec<_>>()
            .join("\n");
        let own_log = latest_log_tail(&self.game_dir, self.started);
        if !own_log.is_empty() {
            text.push('\n');
            text.push_str(&own_log.join("\n"));
        }
        if let Some(hang) = fresh_hang_dump(&self.game_dir, self.started) {
            text.push_str(&format!("\n{hang}"));
        }
        let freezes = fresh_freeze_files(&self.game_dir, self.started);
        if !freezes.is_empty()
            && let Some(gc_log) = fresh_gc_log(&self.game_dir, self.started)
        {
            text.push_str(&format!("\n{gc_log}"));
        }
        for freeze in freezes.iter().rev() {
            text.push_str(&format!("\n{freeze}"));
        }
        if let Some(summary) = freezes.first().and_then(|f| freeze_at_exit(f)) {
            text.push_str(&format!("\n{summary}"));
        }
        if let Some((_, launcher)) = crate::logbook::snapshot_if_changed(0) {
            for line in launcher.iter().filter(|l| {
                l.text
                    .contains("is more than this computer can spare: using")
            }) {
                text.push_str(&format!("\n{}", line.text));
            }
        }
        if let Some(report) = newest_hs_err(&self.game_dir, self.started)
            .or_else(|| newest_crash_report(&self.game_dir, self.started))
        {
            text.push('\n');
            text.push_str(&report);
        }
        text
    }
}

/// How long before the process ended a freeze/hang file can have been written and still be blamed.
const FINAL_SNAPSHOT_WINDOW: std::time::Duration = std::time::Duration::from_secs(60);
/// Clock slack for files written while the process was going down.
const FINAL_SNAPSHOT_GRACE: std::time::Duration = std::time::Duration::from_secs(5);

/// The newest of `arctic-hang.txt` and `logs/arctic-freezes/freeze-*.txt` (this run's only) that was
/// written within 60 s before `ended`. A stale snapshot is never returned: it describes something else.
fn final_snapshot_before(
    game_dir: &std::path::Path,
    since: SystemTime,
    ended: SystemTime,
) -> Option<String> {
    let earliest = ended
        .checked_sub(FINAL_SNAPSHOT_WINDOW)
        .unwrap_or(since)
        .max(since);
    let latest = ended + FINAL_SNAPSHOT_GRACE;
    let mut best: Option<(SystemTime, std::path::PathBuf, bool)> = None;
    let mut consider = |path: std::path::PathBuf, hang: bool| {
        let Ok(meta) = std::fs::metadata(&path) else {
            return;
        };
        let Ok(modified) = meta.modified() else {
            return;
        };
        if !meta.is_file()
            || meta.len() > 4 * 1024 * 1024
            || modified < earliest
            || modified > latest
        {
            return;
        }
        if best.as_ref().is_none_or(|(t, _, _)| modified > *t) {
            best = Some((modified, path, hang));
        }
    };
    consider(game_dir.join("arctic-hang.txt"), true);
    if let Ok(entries) = std::fs::read_dir(game_dir.join("logs").join("arctic-freezes")) {
        for e in entries.filter_map(Result::ok) {
            let name = e.file_name();
            let name = name.to_string_lossy();
            if name.starts_with("freeze-") && name.ends_with(".txt") {
                consider(e.path(), false);
            }
        }
    }
    let (_, path, hang) = best?;
    let text = std::fs::read_to_string(&path).ok()?;
    let name = path.file_name()?.to_string_lossy().into_owned();
    Some(if hang {
        format!("---- {name} ----\n{text}")
    } else {
        format!(
            "---- logs/arctic-freezes/{name} ----\n{}",
            freeze_snapshot(&text)
        )
    })
}

/// The sidecar survives long sessions and resource reloads that push the dump out of the UI log.
fn fresh_hang_dump(game_dir: &std::path::Path, since: SystemTime) -> Option<String> {
    fresh_diagnostic_sidecar(game_dir, since, "arctic-hang.txt")
}

fn fresh_diagnostic_sidecar(
    game_dir: &std::path::Path,
    since: SystemTime,
    name: &str,
) -> Option<String> {
    let path = game_dir.join(name);
    let meta = std::fs::metadata(&path).ok()?;
    if meta.modified().ok()? < since || meta.len() > 4 * 1024 * 1024 {
        return None;
    }
    std::fs::read_to_string(path).ok()
}

/// The newest short-freeze files this run wrote. Snapshots are 3 KB (10 KB for a still-frozen
/// hang-at-exit one) and the report reserves room for them next to the hang-at-exit summary; the full files remain in `logs/arctic-freezes/`.
fn fresh_freeze_files(game_dir: &std::path::Path, since: SystemTime) -> Vec<String> {
    let Ok(entries) = std::fs::read_dir(game_dir.join("logs").join("arctic-freezes")) else {
        return Vec::new();
    };
    let mut files: Vec<(SystemTime, std::path::PathBuf)> = entries
        .filter_map(Result::ok)
        .filter(|e| {
            let name = e.file_name();
            let name = name.to_string_lossy();
            name.starts_with("freeze-") && name.ends_with(".txt")
        })
        .filter_map(|e| {
            let meta = e.metadata().ok()?;
            if !meta.is_file() || meta.len() > 4 * 1024 * 1024 {
                return None;
            }
            let modified = meta.modified().ok()?;
            (modified >= since).then(|| (modified, e.path()))
        })
        .collect();
    files.sort_by(|(a_time, a_path), (b_time, b_path)| (b_time, b_path).cmp(&(a_time, a_path)));
    let mut render = Vec::new();
    let mut server = None;
    for (_, path) in files {
        let Some(name) = path.file_name().and_then(|name| name.to_str()) else {
            continue;
        };
        let is_server = name.ends_with("-server.txt");
        if (is_server && server.is_some()) || (!is_server && render.len() == 2) {
            continue;
        }
        let Ok(text) = std::fs::read_to_string(&path) else {
            continue;
        };
        let head = freeze_snapshot(&text);
        let snapshot = format!("---- logs/arctic-freezes/{name} ----\n{head}");
        if is_server {
            server = Some(snapshot);
        } else {
            render.push(snapshot);
        }
        if render.len() == 2 && server.is_some() {
            break;
        }
    }
    // Keep the newest render capture first, with one slot for the latest server capture.
    if let Some(server) = server {
        render.truncate(1);
        render.push(server);
    }
    render
}

/// The end of this run's GC/safepoint log, small enough to share the report's log tail.
fn fresh_gc_log(game_dir: &std::path::Path, since: SystemTime) -> Option<String> {
    arctic_core::launch::jvm_log::report_section(&game_dir.join("logs"), since, 2 * 1024)
}

/// Keep the header and lock/deadlock evidence before spending bytes on sampled stacks.
/// The first distinct stack (with its mod/Arctic caller chain) is reserved before the other
/// sections spend the rest. For a parked client without a known owner, retain likely worker stacks.
fn freeze_snapshot(text: &str) -> String {
    let text = &*without_minor_arctic_attribution(text);
    // The hang-at-exit snapshot is the last evidence of a hang the player gave up on (crash 1110),
    // so it gets a larger budget and keeps its full client stack.
    let still_frozen = still_frozen_duration(text).is_some()
        && !text
            .lines()
            .any(|line| line.starts_with("server evidence: "));
    let limit = if still_frozen {
        STILL_FROZEN_SNAPSHOT_BYTES
    } else {
        SNAPSHOT_BYTES
    };
    if text.len() <= limit {
        return text.to_owned();
    }
    let compacted = compact_frames(text, still_frozen);
    freeze_snapshot_limited(&compacted, limit)
}

const STILL_FROZEN: &str = " (still frozen when written)";
const SNAPSHOT_BYTES: usize = arctic_core::crash::FREEZE_SNAPSHOT_BYTES;
const STILL_FROZEN_SNAPSHOT_BYTES: usize = arctic_core::crash::FREEZE_STILL_FROZEN_BYTES;
const DISTINCT_HEADING: &str = "\n== Distinct client-thread stacks";

/// The `duration: ` of a snapshot that was written while the game was still frozen. Only the
/// header (everything before the first `== ` section) is searched; FreezeWatchdog writes it there.
fn still_frozen_duration(text: &str) -> Option<&str> {
    text.lines()
        .take_while(|line| !line.starts_with("== "))
        .find_map(|line| line.strip_prefix("duration: ")?.strip_suffix(STILL_FROZEN))
}

/// Runtime and library frames: the game, the JDK, and the loaders/libraries it runs on.
fn is_runtime_frame(frame: &str) -> bool {
    let call = frame.split('(').next().unwrap_or(frame);
    let class = call.rsplit('/').next().unwrap_or(call);
    // A mixin handler injected into a game class is mod code, whatever class it sits in.
    let method = class.rsplit('.').next().unwrap_or(class);
    if [
        "handler$",
        "redirect$",
        "wrapOperation$",
        "wrapWithCondition$",
        "modifyArg$",
        "modifyArgs$",
        "modifyVariable$",
        "modifyConstant$",
        "modifyExpressionValue$",
    ]
    .iter()
    .any(|prefix| method.starts_with(prefix))
    {
        return false;
    }
    [
        "java.",
        "jdk.",
        "javax.",
        "sun.",
        "net.minecraft.",
        "net.minecraftforge.",
        "net.neoforged.",
        "net.fabricmc.",
        "cpw.mods.",
        "com.mojang.",
        "org.lwjgl.",
        "org.spongepowered.",
    ]
    .iter()
    .any(|prefix| class.starts_with(prefix))
}

/// The frame text of a stack line (`    at frame` or a `  %3d%%  frame` hot-frame line).
fn stack_line_frame(line: &str) -> Option<&str> {
    if let Some(frame) = line.strip_prefix("    at ") {
        return Some(frame.trim_end());
    }
    let (percent, frame) = line.strip_prefix("  ")?.split_once("%  ")?;
    let percent = percent.trim_start();
    (!percent.is_empty() && percent.bytes().all(|b| b.is_ascii_digit())).then(|| frame.trim_end())
}

/// Elide the middle of long stacks, keeping the top frames and the first non-vanilla caller chain
/// (a mod or Arctic frame) so the report names who called into the game (crashes 725/747/879/1110).
/// With `keep_first_stack`, the first distinct client-thread stack is left whole.
fn compact_frames(text: &str, keep_first_stack: bool) -> String {
    const TOP: usize = 6;
    const AFTER_MOD: usize = 6;
    let mut out = String::with_capacity(text.len());
    let mut run: Vec<&str> = Vec::new();
    let mut in_distinct = false;
    let mut stacks_seen = 0;
    let flush = |out: &mut String, run: &mut Vec<&str>, whole: bool| {
        let first_mod = run
            .iter()
            .position(|line| stack_line_frame(line).is_some_and(|f| !is_runtime_frame(f)));
        match first_mod {
            Some(first) if !whole && run.len() > TOP + AFTER_MOD => {
                let keep_from = first.saturating_sub(1).max(TOP);
                let keep_to = (first + AFTER_MOD).min(run.len());
                let omitted = keep_from.saturating_sub(TOP);
                for line in &run[..TOP.min(run.len())] {
                    out.push_str(line);
                    out.push('\n');
                }
                if omitted > 1 {
                    let indent = if run[0].starts_with("    at ") {
                        "    "
                    } else {
                        "  "
                    };
                    out.push_str(&format!("{indent}... {omitted} frames omitted\n"));
                    for line in &run[keep_from..keep_to] {
                        out.push_str(line);
                        out.push('\n');
                    }
                } else {
                    for line in &run[TOP..keep_to] {
                        out.push_str(line);
                        out.push('\n');
                    }
                }
                // Frames after the kept chain (and no later mod frame is lost: the first one
                // plus its callers is what identifies the origin).
                let rest = run.len() - keep_to;
                if rest > 0 {
                    let indent = if run[0].starts_with("    at ") {
                        "    "
                    } else {
                        "  "
                    };
                    out.push_str(&format!("{indent}... {rest} frames omitted\n"));
                }
            }
            _ => {
                for line in run.iter() {
                    out.push_str(line);
                    out.push('\n');
                }
            }
        }
        run.clear();
    };
    for line in text.split_inclusive('\n') {
        let Some(content) = line.strip_suffix('\n') else {
            // An unterminated last line stays as written.
            let whole = keep_first_stack && in_distinct && stacks_seen <= 1;
            flush(&mut out, &mut run, whole);
            out.push_str(line);
            break;
        };
        if stack_line_frame(content).is_some() {
            run.push(content);
            continue;
        }
        let whole = keep_first_stack && in_distinct && stacks_seen <= 1;
        flush(&mut out, &mut run, whole);
        if content.starts_with("== ") {
            in_distinct = content.starts_with("== Distinct client-thread stacks");
            stacks_seen = 0;
        } else if in_distinct && content.starts_with('[') && content.contains("x] stack") {
            stacks_seen += 1;
        }
        out.push_str(content);
        out.push('\n');
    }
    let whole = keep_first_stack && in_distinct && stacks_seen <= 1;
    flush(&mut out, &mut run, whole);
    out
}

/// Fewest percent of the samples that must contain an Arctic frame before the headline may name it.
const ARCTIC_CODE_MIN_SHARE: usize = 25;

/// The headline's `(Arctic code: ...)` is the most common Arctic frame, however rare it is. Drop it
/// when that frame is in under a quarter of the samples, so a stack that dominates the freeze (here
/// OpenAL's `alcDestroyContext`) is not blamed on a handful of unrelated Arctic samples.
fn without_minor_arctic_attribution(text: &str) -> Cow<'_, str> {
    const MARKER: &str = " (Arctic code: ";
    let Some(headline) = text.lines().next() else {
        return Cow::Borrowed(text);
    };
    let Some((before, rest)) = headline.split_once(MARKER) else {
        return Cow::Borrowed(text);
    };
    // The frame itself ends in `(File.java:N)`; the attribution's own `)` is the last one before the tag.
    let close = rest.find(") [").map_or_else(|| rest.rfind(')'), Some);
    let Some((frame, after)) = close.map(|i| (&rest[..i], &rest[i + 1..])) else {
        return Cow::Borrowed(text);
    };
    let total = text
        .lines()
        .find_map(|line| {
            line.strip_prefix("samples: ")?
                .split_whitespace()
                .next()?
                .parse::<usize>()
                .ok()
        })
        .unwrap_or(0);
    let mut with_frame = 0usize;
    let mut current: Option<(usize, bool)> = None;
    let mut in_distinct = false;
    for line in text.lines().skip(1) {
        if line.starts_with("== ") {
            in_distinct = line.starts_with("== Distinct client-thread stacks");
        } else if in_distinct && line.starts_with('[') {
            if let Some((count, true)) = current.take() {
                with_frame += count;
            }
            current = line
                .strip_prefix('[')
                .and_then(|l| l.split_once("x]"))
                .and_then(|(n, _)| n.parse().ok())
                .map(|n| (n, false));
        } else if let Some((_, found)) = current.as_mut()
            && in_distinct
            && line.trim_start().strip_prefix("at ") == Some(frame)
        {
            *found = true;
        }
    }
    if let Some((count, true)) = current {
        with_frame += count;
    }
    // Only the first 50 distinct stacks are listed, so the count is a lower bound; a frame that is
    // really common still shows up in them.
    if total > 0 && with_frame * 100 >= total * ARCTIC_CODE_MIN_SHARE {
        return Cow::Borrowed(text);
    }
    let mut out = String::with_capacity(text.len());
    out.push_str(before);
    out.push_str(after);
    out.push_str(&text[headline.len()..]);
    Cow::Owned(out)
}

fn freeze_snapshot_limited(text: &str, limit: usize) -> String {
    // i18n-ignore: crash-report diagnostic, not UI text
    const TRUNCATED: &str = "\n[snapshot truncated; full file saved locally]";
    const WORKER_HEADING: &str = "\n== Likely awaited threads (from the first sample) ==\n"; // i18n-ignore: diagnostics
    const MIN_WORKER_BYTES: usize = 128;
    if text.len() <= limit {
        return text.to_owned();
    }
    let budget = limit - TRUNCATED.len();
    let header_end = text.find("\n== ").unwrap_or(text.len());
    let (header, body) = text.split_at(header_end);
    if let Some((_, paired)) = freeze_section(body, "\n== Server and client threads ==")
        && let Some(client_start) = paired
            .match_indices("\nthread \"")
            .nth(1)
            .map(|(i, _)| i + 1)
    {
        let mut snapshot = String::with_capacity(limit);
        append_snapshot_part(&mut snapshot, header, 700);
        let (server, client) = paired.split_at(client_start);
        let locks = freeze_section(body, "\n== Blocked on ==").map_or("", |(_, locks)| locks);
        // The client stack (with its mod/Arctic callers) outranks the server stack; both keep a
        // share of the budget and the lock evidence keeps a quarter of what is left.
        let avail = budget - snapshot.len();
        let locks_reserve = locks.len().min(avail / 4);
        let server_min = server.len().min(avail / 6);
        let client_take = client.len().min(avail - locks_reserve - server_min);
        let server_limit = snapshot.len() + (avail - locks_reserve - client_take);
        append_snapshot_lines(&mut snapshot, server, server_limit);
        let client_limit = snapshot.len() + client_take;
        append_snapshot_lines(&mut snapshot, client, client_limit);
        append_snapshot_lines(&mut snapshot, locks, budget);
        snapshot.push_str(TRUNCATED);
        return snapshot;
    }
    let blocked = freeze_section(body, "\n== Blocked on ==");
    let mut snapshot = String::with_capacity(limit);
    // Keep both in full whenever they fit; reserve lock evidence for oversized headers/stacks.
    let header_limit = if blocked.is_some_and(|(_, section)| header.len() + section.len() > budget)
    {
        1024
    } else {
        budget
    };
    append_snapshot_part(&mut snapshot, header, header_limit);
    if let Some((_, section)) = blocked {
        append_snapshot_part(&mut snapshot, section, budget);
    }
    // The first distinct stack (and its mod/Arctic chain) is reserved ahead of the hot frames
    // and everything else, then written in its usual place.
    let distinct = freeze_section(body, DISTINCT_HEADING).map(|(start, section)| {
        let end = section
            .match_indices("\n[")
            .nth(1)
            .map_or(section.len(), |(i, _)| i + 1);
        (start, &section[..end])
    });
    let mut reserve = String::new();
    if let Some((_, first)) = distinct {
        append_snapshot_lines(&mut reserve, first, budget.saturating_sub(snapshot.len()));
    }
    let avail = budget - reserve.len();
    // A JVM-wide stall header names the client's last frame instead of where it mostly was.
    let parked = header.lines().next().is_some_and(|line| {
        line.split_once(", mostly in ")
            .or_else(|| line.split_once("; client thread last seen in "))
            .is_some_and(|(_, frame)| {
                frame.contains(".Unsafe.park(") || frame.contains(".LockSupport.park")
            })
    });
    let owner_known = blocked.is_some_and(|(_, section)| section.contains("\n  Owner \""));
    if parked
        && !owner_known
        && avail.saturating_sub(snapshot.len()) >= 2 * (WORKER_HEADING.len() + MIN_WORKER_BYTES)
        && let Some(workers) = freeze_section(body, "\n== All other threads")
            .map(|(_, others)| awaited_worker_stacks(others))
            .filter(|workers| !workers.is_empty())
    {
        let hot = freeze_section(body, "\n== Where the time went");
        if let Some((_, section)) = hot {
            let hot_limit = snapshot.len() + (avail - snapshot.len()).div_ceil(2);
            append_snapshot_lines(&mut snapshot, section, hot_limit);
        }
        snapshot.push_str(WORKER_HEADING);
        let worker_bytes = avail.saturating_sub(snapshot.len());
        let worker_count = workers.len().min(worker_bytes / MIN_WORKER_BYTES);
        if let Some(worker_budget) = worker_bytes.checked_div(worker_count) {
            for worker in workers.into_iter().take(worker_count) {
                let limit = snapshot.len() + worker_budget;
                append_snapshot_lines(&mut snapshot, worker, limit);
            }
        }
        snapshot.push_str(&reserve);
    } else {
        // Everything except the lock section, with the reserved stack in its own place.
        let mut cuts = Vec::new();
        if let Some((start, section)) = blocked {
            cuts.push((start, start + section.len(), false));
        }
        if let Some((start, first)) = distinct {
            cuts.push((start, start + first.len(), true));
        }
        cuts.sort_unstable();
        let mut pos = 0;
        let mut complete = true;
        for (start, end, is_distinct) in cuts {
            if complete && start > pos {
                let before = snapshot.len();
                append_snapshot_lines(&mut snapshot, &body[pos..start], avail);
                let piece = &body[pos..start];
                complete = snapshot.len() - before >= piece.len();
            }
            if is_distinct {
                snapshot.push_str(&reserve);
            }
            pos = end;
        }
        if complete {
            append_snapshot_lines(&mut snapshot, &body[pos..], avail);
        }
    }
    snapshot.push_str(TRUNCATED);
    snapshot
}

fn freeze_section<'a>(body: &'a str, heading: &str) -> Option<(usize, &'a str)> {
    let start = body.find(heading)?;
    let end = body[start + 1..]
        .find("\n== ")
        .map_or(body.len(), |offset| start + 1 + offset);
    Some((start, &body[start..end]))
}

fn awaited_worker_stacks(others: &str) -> Vec<&str> {
    let mut workers = Vec::new();
    for (start, _) in others.match_indices("\nthread \"") {
        let rest = &others[start + 1..];
        let stack = rest
            .find("\nthread \"")
            .map_or(rest, |end| &rest[..end + 1]);
        let Some((header, frames)) = stack.split_once('\n') else {
            continue;
        };
        let Some((name, state)) = header
            .strip_prefix("thread \"")
            .and_then(|header| header.rsplit_once("\" "))
        else {
            continue;
        };
        // Polarium's helpers first: the render thread waits for them in Workers.join (crash 1061).
        let kind = if name == "Polarium Worker" {
            0
        } else if name.starts_with("Worker-Main") {
            1
        } else if name == "Server thread" {
            2
        } else if name.starts_with("Download")
            || name.starts_with("IO-Worker")
            || name.starts_with("Worker-IO")
        {
            3
        } else {
            continue;
        };
        if frames.is_empty()
            || ["ForkJoinPool.awaitWork(", "ThreadPoolExecutor.getTask("]
                .iter()
                .any(|idle| frames.contains(idle))
            // An idle Polarium helper parks in its run loop; a busy one is inside a batch.
            || (kind == 0 && !frames.contains("Workers$Batch.drain("))
        {
            continue;
        }
        workers.push((state != "RUNNABLE", kind, name, stack));
    }
    workers.sort_unstable();
    let mut seen = [false; 4];
    let mut selected = Vec::new();
    // Keep one from each pool first, then use any slots left for additional workers.
    workers.retain(|&(_, kind, _, stack)| {
        if std::mem::replace(&mut seen[kind], true) {
            return true;
        }
        selected.push(stack);
        false
    });
    selected.extend(
        workers
            .into_iter()
            .take(3usize.saturating_sub(selected.len()))
            .map(|(_, _, _, stack)| stack),
    );
    selected
}

/// Append whole lines of `part` that fit. Sections end where the next `\n== ` starts, so a
/// section's last line has no newline of its own; it counts as a line unless it is cut off.
fn append_snapshot_lines(snapshot: &mut String, part: &str, limit: usize) {
    let terminated;
    let part = if part.is_empty() || part.ends_with('\n') {
        part
    } else {
        terminated = format!("{part}\n");
        &terminated
    };
    for line in part
        .split_inclusive('\n')
        .take_while(|line| line.ends_with('\n'))
    {
        if snapshot.len() + line.len() > limit {
            break;
        }
        snapshot.push_str(line);
    }
}

fn append_snapshot_part(snapshot: &mut String, part: &str, limit: usize) {
    let mut end = part.len().min(limit.saturating_sub(snapshot.len()));
    while !part.is_char_boundary(end) {
        end -= 1;
    }
    snapshot.push_str(&part[..end]);
}

/// An unfinished snapshot is a lower bound on the hang, not its final duration.
/// Use the newest render freeze. A later recovered render freeze supersedes an older one.
fn freeze_at_exit(text: &str) -> Option<String> {
    // Server snapshots already describe their subject and duration in the header.
    if text
        .lines()
        .any(|line| line.starts_with("server evidence: "))
    {
        return None;
    }
    let duration = still_frozen_duration(text)?;
    let top = text.lines().find_map(|line| {
        line.strip_prefix("Arctic: game froze for ")?
            .split_once(", mostly in ")
            .map(|(_, frame)| {
                frame
                    .split(" (Arctic code:")
                    .next()
                    .unwrap_or(frame)
                    .split(" [")
                    .next()
                    .unwrap_or(frame)
            })
    });
    Some(match top {
        Some(frame) => tf!(
            "tasks.hang_at_exit_client_hung_for_at_least_in",
            duration = duration,
            frame = frame
        ),
        None => tf!(
            "tasks.hang_at_exit_client_hung_for_at_least",
            duration = duration
        ),
    })
}

/// Lines of `logs/latest.log` that are looked at.
const LATEST_LOG_LINES: usize = 120;

/// Recent registry errors plus the end of this run's own log. Forge's detailed ID warnings
/// precede its crash report/mod inventory, often falling outside the ordinary 120-line tail.
fn latest_log_tail(game_dir: &std::path::Path, since: SystemTime) -> Vec<String> {
    let path = game_dir.join("logs").join("latest.log");
    let fresh = std::fs::metadata(&path)
        .and_then(|m| m.modified())
        .is_ok_and(|modified| modified >= since);
    if !fresh {
        return Vec::new();
    }
    let Ok(bytes) = std::fs::read(&path) else {
        return Vec::new();
    };
    let text = String::from_utf8_lossy(&bytes);
    let lines = log_without_html(&text);
    let skip = lines.len().saturating_sub(LATEST_LOG_LINES);
    let registry = crash::registry_failure_evidence(&lines[..skip].join("\n"));
    registry
        .lines()
        .chain(lines[skip..].iter().copied())
        .map(str::to_owned)
        .collect()
}

fn log_without_html(text: &str) -> Vec<&str> {
    let mut in_html = false;
    text.lines()
        .filter_map(|line| {
            // Resume at the next log record even if the HTTP body was cut off.
            if in_html
                && line.starts_with('[')
                && line
                    .split_once("]: ")
                    .is_some_and(|(header, _)| header.contains('/'))
            {
                in_html = false;
            }
            if !in_html && !line.contains('<') {
                return Some(line);
            }
            let lower = line.to_ascii_lowercase();
            if in_html {
                in_html = !lower.contains("</html>");
                return None;
            }
            let Some(start) = lower
                .find("<!doctype html")
                .into_iter()
                .chain(
                    ["<html>", "<html "]
                        .iter()
                        .filter_map(|tag| lower.find(tag)),
                )
                .min()
            else {
                return Some(line);
            };
            in_html = !lower[start..].contains("</html>");
            let header = line[..start].trim_end();
            (!header.is_empty()).then_some(header)
        })
        .collect()
}

/// The file Java writes when it dies (`hs_err_pid<number>.log`, in the game's folder), if this run made one.
fn newest_hs_err(game_dir: &std::path::Path, since: SystemTime) -> Option<String> {
    let newest = std::fs::read_dir(game_dir)
        .ok()?
        .flatten()
        .filter(|e| {
            let name = e.file_name();
            let name = name.to_string_lossy();
            name.starts_with("hs_err_pid") && name.ends_with(".log")
        })
        .filter_map(|e| {
            let modified = e.metadata().ok()?.modified().ok()?;
            (modified >= since).then(|| (modified, e.path()))
        })
        .max_by_key(|(modified, _)| *modified)?;
    std::fs::read_to_string(newest.1)
        .ok()
        .map(|text| crash::trim_hs_err(&text))
}

/// The crash report Minecraft wrote after `since`, if any.
fn newest_crash_report(game_dir: &std::path::Path, since: SystemTime) -> Option<String> {
    let entries = std::fs::read_dir(game_dir.join("crash-reports")).ok()?;
    let newest = entries
        .flatten()
        .filter_map(|e| {
            let modified = e.metadata().ok()?.modified().ok()?;
            (modified >= since).then(|| (modified, e.path()))
        })
        .max_by_key(|(modified, _)| *modified)?;
    std::fs::read_to_string(newest.1).ok()
}

#[derive(Default)]
pub struct Runs {
    pub list: Vec<Run>,
    next_id: LaunchId,
}

impl Runs {
    /// Start tracking a launch; an older, finished run of the instance goes.
    pub fn start(
        &mut self,
        instance_id: &str,
        version: &str,
        title: String,
        game_dir: PathBuf,
    ) -> LaunchId {
        self.next_id += 1;
        let copy = self.next_copy(instance_id);
        self.list
            .retain(|r| r.is_active() || r.instance_id != instance_id);
        self.list.push(Run {
            id: self.next_id,
            instance_id: instance_id.to_owned(),
            copy,
            version: version.to_owned(),
            title,
            state: RunState::Preparing {
                progress: ProgressSnapshot {
                    stage: t!("tasks.starting").into(),
                    ..ProgressSnapshot::default()
                },
                meter: RateMeter::default(),
            },
            log: VecDeque::new(),
            log_rev: 0,
            game_dir,
            instance_dir: None,
            log_file: None,
            started: SystemTime::now(),
            launcher_mark: crate::logbook::total(),
            early: Vec::new(),
            crash_report: None,
            exit_diagnostics: ExitDiagnostics::default(),
            java: None,
            killed: false,
            ended_at: None,
        });
        self.next_id
    }

    pub fn cancel(&mut self, id: LaunchId) {
        self.list.retain(|run| run.id != id);
    }

    pub fn get(&self, id: LaunchId) -> Option<&Run> {
        self.list.iter().find(|r| r.id == id)
    }

    pub fn get_mut(&mut self, id: LaunchId) -> Option<&mut Run> {
        self.list.iter_mut().find(|r| r.id == id)
    }

    /// The latest run of an instance (active or finished).
    pub fn for_instance(&self, instance_id: &str) -> Option<&Run> {
        self.list
            .iter()
            .rev()
            .find(|r| r.instance_id == instance_id)
    }

    /// The newest running copy of an instance, of `version` when given.
    pub fn active_for(&self, instance_id: &str, version: Option<&str>) -> Option<&Run> {
        self.list.iter().rev().find(|r| {
            r.is_active() && r.instance_id == instance_id && version.is_none_or(|v| r.version == v)
        })
    }

    pub fn active(&self) -> impl Iterator<Item = &Run> {
        self.list.iter().filter(|r| r.is_active())
    }

    pub fn next_copy(&self, instance_id: &str) -> u32 {
        let mut active = self.active().filter(|r| r.instance_id == instance_id);
        if active.next().is_none() {
            return 0;
        }
        // A count can't identify a slot: an earlier copy may have finished.
        (1..)
            .find(|copy| {
                !self
                    .active()
                    .any(|r| r.instance_id == instance_id && r.copy == *copy)
            })
            .expect("a free game copy slot")
    }

    pub fn any_active(&self) -> bool {
        self.active().next().is_some()
    }

    /// A game process is up (not just preparing).
    pub fn any_game(&self) -> bool {
        self.list.iter().any(|r| r.game().is_some())
    }

    /// A game process of this instance is up (not just preparing).
    pub fn game_running(&self, instance_id: &str) -> bool {
        self.list
            .iter()
            .any(|r| r.instance_id == instance_id && r.game().is_some())
    }

    pub fn instance_active(&self, instance_id: &str) -> bool {
        self.active_for(instance_id, None).is_some()
    }

    /// The newest run, for "View logs" defaults.
    pub fn latest(&self) -> Option<&Run> {
        self.list.last()
    }

    /// Forget every run (profile switch; only allowed when none is active).
    pub fn clear(&mut self) {
        self.list.clear();
    }
}

impl ArcticApp {
    pub(crate) fn on_launch_progress(
        &mut self,
        id: LaunchId,
        snapshot: ProgressSnapshot,
        now: f64,
    ) {
        if let Some(Run {
            state: RunState::Preparing { progress, meter },
            ..
        }) = self.runs.get_mut(id)
        {
            meter.push(now, snapshot.bytes_done);
            *progress = snapshot;
        }
    }

    pub(crate) fn on_launched(
        &mut self,
        id: LaunchId,
        result: Result<GameHandle, String>,
        ctx: &egui::Context,
    ) {
        if self.runs.get(id).is_none() {
            return;
        }
        match result {
            Ok(game) => {
                let Some(run) = self.runs.get_mut(id) else {
                    return;
                };
                run.started = game.started_at();
                run.state = RunState::Starting {
                    game,
                    stage: Stage::Java,
                    since: Instant::now(),
                };
                let early = std::mem::take(&mut run.early);
                // Replay events from a game that was faster than our bookkeeping.
                for event in early {
                    self.on_game_event(id, event, ctx);
                }
            }
            Err(e) => {
                if let Some(run) = self.runs.get_mut(id) {
                    run.state = RunState::Ended;
                }
                // The same text as the toast, including every cause. This used to
                // reach the screen and never `logs/launcher.log`.
                log::error!("Launch failed: {e}");
                self.toasts.push(Kind::Error, t!("tasks.launch_failed"), e);
            }
        }
    }

    pub(crate) fn on_game_event(&mut self, id: LaunchId, event: GameEvent, ctx: &egui::Context) {
        let Some(run) = self.runs.get_mut(id) else {
            return;
        };
        if matches!(run.state, RunState::Preparing { .. }) {
            run.early.push(event);
            return;
        }
        match event {
            GameEvent::WindowReady => {
                let RunState::Starting { game, .. } = &run.state else {
                    return;
                };
                run.state = RunState::Running { game: game.clone() };
                if self.settings.on_game_start == GameStartAction::Minimize
                    && !self.minimized_for_game
                {
                    ctx.send_viewport_cmd(egui::ViewportCommand::Minimized(true));
                    self.minimized_for_game = true;
                    self.trim_now(ctx);
                }
            }
            GameEvent::Output(lines) => {
                if let RunState::Starting { stage, .. } = &mut run.state {
                    *stage = lines.iter().fold(*stage, |s, l| s.advance(&l.text));
                }
                run.push_log(lines);
            }
            GameEvent::Exited {
                code,
                killed,
                played,
                ended_at,
                diagnostics,
            } => {
                if run.game().is_none() {
                    return;
                }
                let code = run.reported_exit_code(code, killed);
                run.ended_at = Some(ended_at);
                run.exit_diagnostics = diagnostics;
                run.state = RunState::Ended;
                let instance_id = run.instance_id.clone();
                self.bridge.forget_launch(id);
                // The game threw its unfinished recording away itself unless it crashed or
                // was killed; either way nothing is writing it now (unless another copy of
                // the instance still runs in the same folder).
                let game_dir = run.game_dir.clone();
                let still_running = self.runs.game_running(&instance_id);
                self.inst
                    .restart_pending
                    .exited(&instance_id, still_running);
                if !self
                    .runs
                    .list
                    .iter()
                    .any(|other| other.id != id && other.is_active() && other.game_dir == game_dir)
                {
                    std::thread::spawn(move || {
                        arctic_core::replays::clear_temp(&game_dir);
                    });
                }
                let Some(run) = self.runs.get_mut(id) else {
                    return;
                };
                let watchdog = run.shutdown_watchdog_fired();
                let title = run.title.clone();
                let instance_id = run.instance_id.clone();
                let ended_at = ended_at
                    .duration_since(SystemTime::UNIX_EPOCH)
                    .unwrap_or_default();
                if let Err(e) = arctic_core::playtime::record(
                    &self.dirs,
                    &instance_id,
                    played.as_secs(),
                    ended_at.as_secs(),
                ) {
                    log::warn!("play time: {e}");
                }
                // What this process recorded: stretches in servers, worlds and menus.
                if let Err(e) =
                    arctic_core::playtime::ingest_game_log(&self.dirs, &instance_id, &run.game_dir)
                {
                    log::warn!("play time from the game: {e}");
                }
                self.playtime = arctic_core::playtime::Stats::load(&self.dirs);
                let diagnosis = run.exit_diagnosis(code, watchdog);
                let shader_loading = diagnosis
                    .as_ref()
                    .is_some_and(|d| d.title == crash::IRIS_SHADER_LOADING_TITLE);
                if let Some(d) = &diagnosis {
                    run.push_log([LogLine {
                        level: if shader_loading {
                            Level::Warn
                        } else {
                            Level::Error
                        },
                        text: format!("──── Arctic: {} — {} ────", d.title, d.detail),
                    }]);
                    if d.repair {
                        arctic_core::launch::files::request_repair(&self.dirs);
                        // The loader failed before any mod ran: the next start also goes without the
                        // client's startup agent, the one thing Arctic adds to the loader's start.
                        arctic_core::launch::startup_cache::turn_off(&run.game_dir);
                    }
                }
                let reportable = matches!(code, Some(c) if c != 0 && !watchdog);
                let crashed = reportable && !shader_loading;
                let native_place = crashed
                    .then(|| arctic_core::stability::place(&run.crash_text()))
                    .flatten();
                if crashed {
                    run.push_log([LogLine {
                        level: Level::Info,
                        text: "Need help with this crash? Join our Discord: https://discord.arcticlauncher.com"
                            .into(),
                    }]);
                }
                if reportable {
                    let report =
                        run.crash_report(diagnosis.as_ref().map_or("", |d| d.title.as_str()), code);
                    self.offer_crash_report(id, report);
                }
                // Native crashes in several different places point at the computer, not a mod.
                if let Some(place) = native_place {
                    match arctic_core::stability::record(
                        &self.dirs,
                        arctic_core::auth::now_secs(),
                        &place,
                    ) {
                        Ok(Some(hint)) => self.toasts.push(
                            Kind::Info,
                            t!("tasks.this_may_be_a_problem_with_your_pc"),
                            hint,
                        ),
                        Ok(None) => {}
                        Err(e) => log::warn!("crash history: {e}"),
                    }
                }
                // Back to the launcher once the last game is closed.
                if self.minimized_for_game && !self.runs.any_game() {
                    self.minimized_for_game = false;
                    ctx.send_viewport_cmd(egui::ViewportCommand::Minimized(false));
                    ctx.send_viewport_cmd(egui::ViewportCommand::Focus);
                }
                self.report_exit(id, &title, &instance_id, code, watchdog, diagnosis);
            }
        }
    }

    /// Player-facing text for a diagnosis. Crash reports keep the English title from core
    /// so uploaded groups stay stable; the toast is translated.
    fn localized_diagnosis(d: &Diagnosis) -> (String, String) {
        if let Some((name, ours)) = arctic_core::crash_suspect::named(d) {
            let detail = if ours {
                tf!("tasks.arctic_part_crashed", name = name)
            } else {
                tf!("tasks.update_or_remove_the_crashing_mod", name = name)
            };
            return (tf!("tasks.mod_crashed_the_game", name = name), detail);
        }
        match d.title.as_str() {
            crash::IRIS_SHADER_LOADING_TITLE => {
                let mut detail = t!("tasks.iris_shader_loading_detail").to_string();
                if let Some(extra) = d.detail.strip_prefix(crash::IRIS_SHADER_LOADING_DETAIL) {
                    detail.push_str(extra);
                }
                (
                    t!("tasks.closed_while_iris_was_loading_shaders").into(),
                    detail,
                )
            }
            crash::COOKIE_REQUEST_TITLE => (
                t!("tasks.cookie_request_title").into(),
                t!("tasks.cookie_request_detail").into(),
            ),
            "Java couldn't open the game folder" => (
                t!("tasks.java_couldnt_open_the_game_folder").into(),
                t!("tasks.java_game_folder_help").into(),
            ),
            "Minecraft ran out of memory and froze" => {
                let mut detail = t!("tasks.the_game_froze_with_memory_pressure").to_string();
                if d.detail.contains("Arctic capped the memory") {
                    detail.push(' ');
                    detail.push_str(t!("tasks.arctic_capped_the_memory"));
                }
                if let Some((_, hint)) = d.detail.split_once("\n\n") {
                    detail.push_str("\n\n");
                    detail.push_str(hint);
                }
                (
                    t!("tasks.minecraft_ran_out_of_memory_and_froze").into(),
                    detail,
                )
            }
            "The game froze and was closed" => {
                let detail = if d.detail == "The run contains an unrecovered watchdog freeze." {
                    t!("tasks.the_run_contains_an_unrecovered_watchdog_freeze").into()
                } else {
                    d.detail.clone()
                };
                (t!("tasks.the_game_froze_and_was_closed").into(), detail)
            }
            title => {
                if let [name, dependency] = d.mods.as_slice()
                    && title == format!("{name} needs {dependency}")
                {
                    return (
                        tf!(
                            "tasks.needs_dependency",
                            name = name,
                            dependency = dependency
                        ),
                        tf!(
                            "tasks.install_dependency_or_remove_mod",
                            name = name,
                            dependency = dependency
                        ),
                    );
                }
                (d.title.clone(), d.detail.clone())
            }
        }
    }

    fn report_exit(
        &mut self,
        id: LaunchId,
        title: &str,
        instance_id: &str,
        code: Option<i32>,
        watchdog: bool,
        diagnosis: Option<Diagnosis>,
    ) {
        // Auto-enable Software OpenGL (Mesa) when an older GPU fails with GLFW 65542/65543
        // (including exit code 0 after clicking OK on Minecraft's GLFW error dialog).
        if diagnosis
            .as_ref()
            .is_some_and(|d| d.title == crash::OPENGL_UNAVAILABLE_TITLE)
        {
            let mut switched = false;
            self.update_instance(instance_id, |i| {
                if !i.software_opengl {
                    i.software_opengl = true;
                    switched = true;
                }
            });
            if switched {
                self.toasts.push(
                    Kind::Info,
                    "Software OpenGL (Mesa) enabled",
                    "Your GPU driver doesn't support OpenGL 3.2+. Switched this instance to Software OpenGL (Mesa) — click Play again to launch.",
                );
            }
        }
        match code {
            Some(0) => {}
            Some(_) if watchdog => self.toasts.push(
                Kind::Info,
                tf!("tasks.closed", title = title),
                t!("tasks.it_was_slow_to_shut_down_which_happens"),
            ),
            Some(c) => {
                // A crash the launcher can fix gets a "Fix it" button instead of the logs one.
                let fix = diagnosis.as_ref().and_then(|d| d.fix.clone());
                let (kind, heading, body) = match diagnosis {
                    Some(d) => {
                        let (title2, body) = Self::localized_diagnosis(&d);
                        if d.title == crash::IRIS_SHADER_LOADING_TITLE {
                            (Kind::Info, title2, body)
                        } else {
                            (
                                Kind::Error,
                                tf!("tasks.crashed", title = title, title2 = title2),
                                body,
                            )
                        }
                    }
                    None => (
                        Kind::Error,
                        tf!("tasks.closed_unexpectedly", title = title),
                        tf!("tasks.exit_code", c = c),
                    ),
                };
                let action = match fix {
                    Some(fix) => ToastAction::Fix {
                        instance: instance_id.to_owned(),
                        fix,
                    },
                    None => ToastAction::ShowLogs(id),
                };
                self.toasts
                    .push_with_action(kind, heading, body, Some(action));
            }
            None => self
                .toasts
                .push(Kind::Info, tf!("tasks.was_stopped", title = title), ""),
        }
    }

    /// What to do with a crash report, by the player's setting: nothing,
    /// send it, or ask with a button on a toast.
    fn offer_crash_report(&mut self, id: LaunchId, mut report: crash::Report) {
        report.contact = self
            .settings
            .crash_contact
            .trim()
            .chars()
            .take(80)
            .collect();
        match self.settings.crash_reports {
            CrashReports::Never => {}
            CrashReports::Always => self.tasks.send_crash_report(report),
            CrashReports::Ask => {
                let heading = if report.title == crash::IRIS_SHADER_LOADING_TITLE {
                    t!("tasks.help_diagnose_this_freeze")
                } else {
                    t!("tasks.help_fix_this_crash")
                };
                if let Some(run) = self.runs.get_mut(id) {
                    run.crash_report = Some(report);
                }
                self.toasts.push_with_action(
                    Kind::Info,
                    heading,
                    t!("tasks.send_the_log_to_arctic_your_name_folders_and"),
                    Some(ToastAction::SendCrash(id)),
                );
            }
        }
    }

    /// The player said yes to sending this run's crash report.
    pub(crate) fn send_crash_report(&mut self, id: LaunchId) {
        if let Some(report) = self.runs.get_mut(id).and_then(|r| r.crash_report.take()) {
            self.tasks.send_crash_report(report);
        }
    }

    /// Note a line in a run's log (launch banners and the like).
    pub(crate) fn run_note(&mut self, id: LaunchId, text: String) {
        if let Some(run) = self.runs.get_mut(id) {
            run.push_log([LogLine {
                level: Level::Info,
                text,
            }]);
        }
    }

    /// Show a run's log in the Logs tab.
    pub(crate) fn show_run_log(&mut self, id: LaunchId, now: f64) {
        self.log_source = LogSource::Game(id);
        self.set_tab(crate::app::Tab::Logs, now);
    }
}

impl ArcticApp {
    /// The proxy covers Minecraft's login services for every game, but server
    /// connections only through the Arctic Client (Fabric/Quilt and Vanilla
    /// instances that have it on). Say so when a game that skips it starts.
    pub(crate) fn warn_if_proxy_misses_servers(
        &mut self,
        instance: &arctic_core::instances::Instance,
        version_id: &str,
    ) {
        if arctic_core::proxy::ProxySettings::load(&self.dirs)
            .active()
            .is_none()
        {
            return;
        }
        let forge = matches!(
            instance.loader.kind(),
            Some(
                arctic_core::loaders::LoaderKind::Forge
                    | arctic_core::loaders::LoaderKind::NeoForge
            )
        );
        let client = if forge {
            arctic_core::arctic_mod::supports_forge(version_id)
                && instance.loader.kind() == Some(arctic_core::loaders::LoaderKind::Forge)
        } else {
            arctic_core::arctic_mod::supports(version_id)
        };
        if instance.arctic_mod && client {
            return;
        }
        self.toasts.push(
            crate::toasts::Kind::Error,
            t!("tasks.the_proxy_wont_cover_this_games_servers"),
            t!("tasks.only_minecrafts_login_goes_through_it"),
        );
    }
}

impl Tasks {
    /// Send a crash report in the background; says so when it's done.
    pub fn send_crash_report(&self, report: crash::Report) {
        self.run(move |t| {
            let base = arctic_core::cosmetics::base_url();
            let result = arctic_core::cosmetics::send_crash_report(&base, &report)
                .map_err(|e| e.to_string());
            t.send(Event::CrashReportSent(result));
        });
    }
}

#[cfg(test)]
mod tests {
    fn freeze_1205(arctic_samples: usize) -> String {
        const GFX: &str = "knot//com.arcticlauncher.mod.GfxImpl.clearTextWidths(GfxImpl.java:345)";
        format!(
            "Arctic: game froze for 162.8s, mostly in knot//org.lwjgl.system.JNI.invokePV(JNI.java:1740) (Arctic code: {GFX}) [not in a world (menu/loading) - may be normal]\nstarted: 2026-12-24 22:12:31.348\nduration: 162.82s\nsamples: 198 client-thread stacks, one per ~500 ms; thread state at last sample RUNNABLE\n\n== Distinct client-thread stacks (count of samples) ==\n\n[44x] stack 1\n    at knot//org.lwjgl.system.JNI.invokePV(JNI.java:1740)\n    at knot//org.lwjgl.openal.ALC10.alcDestroyContext(ALC10.java:158)\n    at knot//net.minecraft.client.sounds.SoundEngine.reload(SoundEngine.java:108)\n\n[{arctic_samples}x] stack 2\n    at knot//org.lwjgl.system.JNI.invokePV(JNI.java:1740)\n    at knot//{}\n",
            GFX.trim_start_matches("knot//")
        )
    }

    #[test]
    fn rare_arctic_frame_does_not_hijack_the_freeze_headline_1205() {
        let fixed = freeze_snapshot(&freeze_1205(3));
        let headline = fixed.lines().next().unwrap();
        assert!(!headline.contains("Arctic code"), "{headline}");
        assert!(headline.contains(
            "mostly in knot//org.lwjgl.system.JNI.invokePV(JNI.java:1740) [not in a world"
        ));
        assert!(fixed.contains("alcDestroyContext"));
    }

    #[test]
    fn common_arctic_frame_stays_in_the_freeze_headline() {
        let kept = freeze_snapshot(&freeze_1205(60));
        assert!(
            kept.lines()
                .next()
                .unwrap()
                .contains("(Arctic code: knot//com.arcticlauncher.mod.GfxImpl.clearTextWidths")
        );
    }

    use super::*;
    use std::time::Duration;

    #[test]
    fn server_snapshot_keeps_both_thread_stacks_and_lock_details() {
        let server = "    at example.Server.run(Server.java:42)\n".repeat(100);
        let client = "    at example.Client.draw(Client.java:9)\n".repeat(100);
        let snapshot = format!(
            "Arctic: server tick stall for 12.0s\nduration: 12.00s (still frozen when written)\n\
             server evidence: server tick exceeded 10 seconds\n\n\
             == Server and client threads ==\nthread \"Server thread\" BLOCKED\n{server}\
             thread \"Render thread\" RUNNABLE\n{client}\n== Blocked on ==\n  Owner \"world worker\"\n"
        );
        let bounded = freeze_snapshot(&snapshot);
        assert!(bounded.len() <= 3 * 1024);
        assert!(bounded.contains("example.Server.run"));
        assert!(bounded.contains("example.Client.draw"));
        assert!(bounded.contains("Owner \"world worker\""));
        assert!(freeze_at_exit(&bounded).is_none());
    }

    #[test]
    fn newest_server_snapshot_wins_over_a_watchdog_warning() {
        let dir = tempfile::tempdir().unwrap();
        let freezes = dir.path().join("logs/arctic-freezes");
        std::fs::create_dir_all(&freezes).unwrap();
        let server = "    at example.Server.atWarning(Server.java:42)\n".repeat(100);
        let render = "    at example.Render.atWarning(Render.java:9)\n".repeat(100);
        let fatal = freezes.join("freeze-fatal-watchdog-server.txt");
        std::fs::write(
            &fatal,
            format!(
                "server evidence: server watchdog warning\n\n== Server and client threads ==\n\
                 thread \"Server thread\" BLOCKED\n{server}thread \"Render thread\" RUNNABLE\n{render}\
                 \n== Blocked on ==\n  Owner \"world worker\"\n"
            ),
        )
        .unwrap();
        std::fs::OpenOptions::new()
            .write(true)
            .open(fatal)
            .unwrap()
            .set_modified(SystemTime::UNIX_EPOCH + Duration::from_secs(1))
            .unwrap();

        let snapshots = fresh_freeze_files(dir.path(), SystemTime::UNIX_EPOCH);
        assert_eq!(snapshots.len(), 1);
        assert!(snapshots[0].contains("example.Server.atWarning"));
        assert!(snapshots[0].contains("example.Render.atWarning"));
        assert!(snapshots[0].contains("Owner \"world worker\""));

        std::fs::write(freezes.join("freeze-sampler-server.txt"), "recovered pair").unwrap();
        let snapshots = fresh_freeze_files(dir.path(), SystemTime::UNIX_EPOCH);
        assert_eq!(snapshots.len(), 1);
        assert!(snapshots[0].contains("recovered pair"));
    }

    #[test]
    fn unreadable_game_log_keeps_the_process_output_available() {
        let dir = tempfile::tempdir().unwrap();
        // Reading a directory as a file fails on every platform.
        std::fs::create_dir_all(dir.path().join("logs/latest.log")).unwrap();
        let mut runs = Runs::default();
        let id = runs.start("vanilla", "1.8.9", "Vanilla".into(), dir.path().into());
        let run = runs.get_mut(id).unwrap();
        run.started = SystemTime::UNIX_EPOCH;
        run.push_log([LogLine {
            level: Level::Error,
            text: "output from this process".into(),
        }]);
        assert!(latest_log_tail(dir.path(), run.started).is_empty());
        assert!(run.crash_text().contains("output from this process"));
    }

    #[cfg(windows)]
    #[test]
    fn latest_log_held_by_another_process_is_skipped() {
        use std::os::windows::fs::OpenOptionsExt;

        let dir = tempfile::tempdir().unwrap();
        std::fs::create_dir(dir.path().join("logs")).unwrap();
        let path = dir.path().join("logs/latest.log");
        std::fs::write(&path, "game output\n").unwrap();
        let lock = std::fs::File::options()
            .read(true)
            .share_mode(0)
            .open(path)
            .unwrap();
        assert!(latest_log_tail(dir.path(), SystemTime::UNIX_EPOCH).is_empty());
        drop(lock);
        assert_eq!(
            latest_log_tail(dir.path(), SystemTime::UNIX_EPOCH),
            ["game output"]
        );
    }

    #[test]
    fn latest_log_html_body_does_not_evict_startup_error() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::create_dir_all(dir.path().join("logs")).unwrap();
        let fixture = include_str!("../../arctic-core/tests/fixtures/crash-398-vanilla-exit.log");
        let (latest, _) = fixture.split_once("\n\n---- diagnostics ----").unwrap();
        let latest = latest.replace("<body>\n", &format!("<body>\n{}", "    body\n".repeat(120)));
        let error = "[19:23:13] [main/ERROR]: Startup error";
        let started = SystemTime::now() - Duration::from_secs(60);
        for latest in [latest.clone(), latest.replace("</html>", "")] {
            std::fs::write(
                dir.path().join("logs/latest.log"),
                format!("{error}\n{latest}"),
            )
            .unwrap();
            let tail = latest_log_tail(dir.path(), started).join("\n");
            assert!(tail.contains(error));
            assert!(tail.contains("Got an error with a html body connecting to"));
            assert!(tail.contains("MinecraftClientHttpException: Status: 429"));
            assert!(!tail.contains("<!DOCTYPE"));
            assert!(!tail.contains("    body"));
        }
    }

    #[test]
    fn threading_dump_and_crash_stacks_survive_a_busy_run_upload() {
        let dir = tempfile::tempdir().unwrap();
        let reports = dir.path().join("crash-reports");
        std::fs::create_dir(&reports).unwrap();
        let written =
            include_str!("../../arctic-core/tests/fixtures/threading-detector-with-worker.log")
                .replace(
                    "Caused by: java.lang.IllegalStateException: Example inner cause",
                    &format!(
                        "{}Caused by: java.lang.IllegalStateException: Example inner cause",
                        "\tat knot//net.minecraft.class_638.method_2941(class_638.java:364)\r\n"
                            .repeat(400)
                    ),
                )
                .replace(
                    "-- Thread dumps --",
                    &format!(
                        "-- Affected level --\nDetails:\n\t{}\n\n-- Thread dumps --",
                        "verbose world state 💠 ".repeat(4000)
                    ),
                );
        std::fs::write(reports.join("crash.txt"), written).unwrap();

        let mut runs = Runs::default();
        let id = runs.start("pack", "1.20.1", "Pack".into(), dir.path().into());
        let run = runs.get_mut(id).unwrap();
        run.started = SystemTime::now() - Duration::from_secs(60);
        run.java = Some(format!(
            "Java java, flags: -Xmx4096M {}",
            "flag ".repeat(1500)
        ));
        let noise = format!("[Render thread/INFO]: {}", "frame 💠 ".repeat(140));
        run.push_log((0..600).map(|_| LogLine {
            level: Level::Info,
            text: noise.clone(),
        }));

        let diagnosis = run.exit_diagnosis(Some(-1), false).unwrap();
        assert_eq!(diagnosis.mods, ["spark_particles"]);
        let report = run.crash_report(&diagnosis.title, Some(-1));
        assert!(report.log.len() <= 47 * 1024);
        let (_, attachment) = report.log.split_once("---- crash report ----\n").unwrap();
        for required in [
            "Description: Accessing PalettedContainer from multiple threads",
            "Caused by: java.lang.IllegalStateException: Accessing PalettedContainer from multiple threads",
            "Caused by: java.lang.IllegalStateException: Example inner cause",
            "class_638.method_2943(class_638.java:383)",
            "-- Head --\nThread: Render thread\nStacktrace:",
            "-- Thread dumps --",
            "BlockSampler.sample(BlockSampler.java:17)",
            "Mixins in Stacktrace:",
            "ClientWorldMixin (render.mixins.json)",
            "Suspected Mods: Render Hooks (render_hooks)",
        ] {
            assert!(attachment.contains(required), "missing {required}");
        }
        assert_eq!(attachment.matches("method_2941").count(), 400);
        assert!(!attachment.contains("verbose world state"));
        assert!(!attachment.contains("Operating System:"));
        assert!(!attachment.contains("Fabric Mods:"));
        assert!(report.log.contains("spark_particles 2.0.0"));
        assert_eq!(
            crash::diagnose(&report.log).unwrap().mods,
            ["spark_particles"]
        );
    }

    #[test]
    fn registry_warnings_before_latest_log_tail_reach_diagnosis_and_upload() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::create_dir_all(dir.path().join("logs")).unwrap();
        std::fs::create_dir_all(dir.path().join("crash-reports")).unwrap();
        let error = "[Render thread/WARN] [net.minecraftforge.registries.ForgeRegistry/REGISTRIES]: Registry minecraft:item: Object did not get ID it asked for. Name: example:widget Expected: 24 Got: 25";
        let log = format!(
            "{}\n{error}\n{}",
            "startup noise\n".repeat(200),
            "mod inventory line\n".repeat(500)
        );
        std::fs::write(dir.path().join("logs/latest.log"), log).unwrap();
        let written = include_str!("../../arctic-core/tests/fixtures/crash-314-registry-sync.log");
        std::fs::write(dir.path().join("crash-reports/crash.txt"), written).unwrap();
        let mut runs = Runs::default();
        let id = runs.start("pack", "1.20.1", "Pack".into(), dir.path().into());
        let run = runs.get_mut(id).unwrap();
        run.started = SystemTime::now() - Duration::from_secs(60);
        let tail = latest_log_tail(dir.path(), run.started);
        assert!(tail.iter().any(|line| line == error));
        assert_eq!(tail.len(), LATEST_LOG_LINES + 1);
        let diagnosis = run.exit_diagnosis(Some(-1), false).unwrap();
        assert_eq!(diagnosis.title, "Forge registry IDs did not sync");
        assert_eq!(diagnosis.mods, ["example"]);
        let report = run.crash_report(&diagnosis.title, Some(-1));
        assert!(report.log.contains("---- registry failure context ----"));
        assert!(
            report
                .log
                .contains("Name: example:widget Expected: 24 Got: 25")
        );
        assert!(report.log.contains("matched: java.lang.RuntimeException:"));
        assert!(report.log.len() < 48 * 1024);
        // An old latest.log must not contribute attribution or evidence to the next run.
        assert!(
            latest_log_tail(dir.path(), SystemTime::now() + Duration::from_secs(60)).is_empty()
        );
    }

    #[test]
    fn report_414_uses_the_jvm_crash_over_the_pehkui_warning() {
        let dir = tempfile::tempdir().unwrap();
        let mut runs = Runs::default();
        let id = runs.start("pack", "1.16.5", "Pack".into(), dir.path().into());
        let run = runs.get_mut(id).unwrap();
        run.started = SystemTime::now() - Duration::from_secs(60);
        let warning = "[16:53:41] [main/WARN]: @Mixin target net.minecraft.block.entity.LecternBlockEntity$1 was not found pehkui.mixins.json:reach.LecternBlockEntityMixin";
        run.push_log([LogLine {
            level: Level::Warn,
            text: warning.into(),
        }]);

        std::fs::create_dir(dir.path().join("logs")).unwrap();
        std::fs::write(
            dir.path().join("logs/latest.log"),
            format!(
                "[16:53:40] [main/WARN]: Error loading class: slimeknights/mantle/client/model/connected/ConnectedModel$Baked (java.lang.ClassNotFoundException: null)\n{warning}"
            ),
        )
        .unwrap();
        let hs_err = r#"#
# A fatal error has been detected by the Java Runtime Environment:
#
#  EXCEPTION_ACCESS_VIOLATION (0xc0000005) at pc=0x0000004c206fb350, pid=6832, tid=0x0000000000001efc
#
# JRE version: OpenJDK Runtime Environment (8.0_512-b09) (build 1.8.0_512-b09)
# Problematic frame:
# C  0x0000004c206fb350
#
---------------  T H R E A D  ---------------

Current thread (0x000001ad6162a800):  JavaThread "C2 CompilerThread5" daemon [_thread_in_native, id=7932]

Current CompileTask:
C2:  13971 9500       4       org.objectweb.asm.tree.AnnotationNode::accept (134 bytes)
"#;
        std::fs::write(dir.path().join("hs_err_pid6832.log"), hs_err).unwrap();
        std::fs::create_dir_all(dir.path().join("mods")).unwrap();
        std::fs::write(dir.path().join("mods/mantle-1.8.9.jar"), []).unwrap();

        let diagnosis = run.exit_diagnosis(Some(1), false).unwrap();
        assert_eq!(diagnosis.title, "Java's JIT compiler crashed");
        assert!(diagnosis.mods.is_empty());
        assert!(!diagnosis.detail.to_lowercase().contains("pehkui"));
        assert!(
            diagnosis
                .detail
                .contains("org.objectweb.asm.tree.AnnotationNode::accept")
        );
        let report = run.crash_report(&diagnosis.title, Some(1));
        assert_eq!(report.title, diagnosis.title);
        assert!(
            report.log.starts_with(
                "\n---- first error ----\n#  EXCEPTION_ACCESS_VIOLATION (0xc0000005)\n"
            )
        );
        assert!(
            report
                .log
                .contains("matched: #  EXCEPTION_ACCESS_VIOLATION")
        );
        assert!(report.log.contains(warning));
        assert!(report.log.contains(
            "---- instance mods (file name | mod version, when known) ----\nmantle-1.8.9.jar\n"
        ));
    }

    #[test]
    fn report_441_uses_the_mod_native_crash_over_earlier_log_errors() {
        let fixture = include_str!("../../arctic-core/tests/fixtures/crash-441-native-mod.log");
        let (log, hs_err) = fixture.split_once("\n---- crash report ----\n").unwrap();
        let dir = tempfile::tempdir().unwrap();
        let mut runs = Runs::default();
        let id = runs.start("pack", "1.21.11", "Pack".into(), dir.path().into());
        let run = runs.get_mut(id).unwrap();
        run.started = SystemTime::now() - Duration::from_secs(60);
        std::fs::create_dir(dir.path().join("logs")).unwrap();
        std::fs::write(dir.path().join("logs/latest.log"), log).unwrap();
        std::fs::write(dir.path().join("hs_err_pid11989.log"), hs_err).unwrap();

        let diagnosis = run.exit_diagnosis(Some(134), false).unwrap();
        assert_eq!(
            diagnosis.title,
            "super_resolution crashed in native library libSuperResolution+linux64+release.so"
        );
        assert_eq!(diagnosis.mods, ["super_resolution"]);
        assert!(
            diagnosis
                .detail
                .contains("Intel(R) Pentium(R) Silver N5000")
        );
        assert!(diagnosis.detail.contains("doesn't support"));
        assert!(
            diagnosis
                .detail
                .contains("Remove super_resolution or replace it")
        );

        let report = run.crash_report("oωo failed to change the game", Some(134));
        assert_eq!(report.title, diagnosis.title);
        assert!(report.log.starts_with(
            "\n---- first error ----\n#  SIGILL (0x4) in libSuperResolution+linux64+release.so\nJava frame: io.homo.superresolution.thirdparty.nanovg.NanoVGContext.nCreateContextEx\n"
        ));
        assert!(report.log.contains("matched: #  SIGILL"));
    }

    #[test]
    fn a_force_close_is_not_a_crash() {
        let mut runs = Runs::default();
        let id = runs.start("x", "1.0", "X".into(), PathBuf::new());
        let run = runs.get_mut(id).unwrap();
        run.force_close();
        assert!(!run.killed, "nothing to kill while still preparing");
        // Crash-like output must not override an intentional stop.
        run.push_log([LogLine {
            level: Level::Error,
            text: "java.lang.OutOfMemoryError: Java heap space".into(),
        }]);
        // The UI remembers its request even before the watcher sees it.
        run.killed = true;
        for code in [Some(1), Some(137), Some(0), None] {
            let reported = run.reported_exit_code(code, false);
            assert_eq!(reported, None, "a requested stop: {code:?}");
            assert!(run.exit_diagnosis(reported, false).is_none());
        }
    }

    #[test]
    fn a_watcher_force_close_is_not_a_crash() {
        let mut runs = Runs::default();
        let id = runs.start("x", "1.0", "X".into(), PathBuf::new());
        let run = runs.get_mut(id).unwrap();
        // A direct handle kill or launcher shutdown bypassed Run::force_close.
        let code = run.reported_exit_code(Some(1), true);
        assert_eq!(code, None);
        assert!(run.killed);
        assert!(run.exit_diagnosis(code, false).is_none());
    }

    fn set_mtime(path: &std::path::Path, at: SystemTime) {
        std::fs::File::options()
            .write(true)
            .open(path)
            .unwrap()
            .set_modified(at)
            .unwrap();
    }

    #[test]
    fn final_snapshot_takes_fresh_freeze_and_hang_but_never_stale_ones() {
        let dir = tempfile::tempdir().unwrap();
        let freezes = dir.path().join("logs").join("arctic-freezes");
        std::fs::create_dir_all(&freezes).unwrap();
        let ended = SystemTime::now();
        let started = ended - Duration::from_secs(3600);
        let freeze = freezes.join("freeze-20261226-130445-223.txt");
        let hang = dir.path().join("arctic-hang.txt");
        std::fs::write(
            &freeze,
            "Arctic: game froze for 2.3s, mostly in a.B.c\nsamples: 1",
        )
        .unwrap();
        std::fs::write(&hang, "hang dump text").unwrap();

        // Fresh: 10 s before the exit.
        set_mtime(&freeze, ended - Duration::from_secs(10));
        set_mtime(&hang, ended - Duration::from_secs(40));
        let text = final_snapshot_before(dir.path(), started, ended).unwrap();
        assert!(text.contains("freeze-20261226-130445-223.txt"), "{text}");
        assert!(!text.contains("hang dump text"), "newest wins: {text}");

        // The hang dump is newer than the freeze.
        set_mtime(&hang, ended - Duration::from_secs(2));
        let text = final_snapshot_before(dir.path(), started, ended).unwrap();
        assert!(text.contains("hang dump text"), "{text}");

        // Stale: both more than 60 s before the exit.
        set_mtime(&freeze, ended - Duration::from_secs(61));
        set_mtime(&hang, ended - Duration::from_secs(300));
        assert!(final_snapshot_before(dir.path(), started, ended).is_none());
        // Stale freeze alone, stale hang alone.
        std::fs::remove_file(&hang).unwrap();
        assert!(final_snapshot_before(dir.path(), started, ended).is_none());
        std::fs::remove_file(&freeze).unwrap();
        std::fs::write(&hang, "hang dump text").unwrap();
        set_mtime(&hang, ended - Duration::from_secs(90));
        assert!(final_snapshot_before(dir.path(), started, ended).is_none());
        // Fresh by the clock but from before this run started.
        set_mtime(&hang, ended - Duration::from_secs(10));
        assert!(final_snapshot_before(dir.path(), ended - Duration::from_secs(5), ended).is_none());
    }

    #[test]
    fn hang_kill_report_carries_the_final_snapshot_past_the_log_tail() {
        let dir = tempfile::tempdir().unwrap();
        let freezes = dir.path().join("logs").join("arctic-freezes");
        std::fs::create_dir_all(&freezes).unwrap();
        let mut runs = Runs::default();
        let id = runs.start("x", "26.3", "X".into(), dir.path().into());
        let run = runs.get_mut(id).unwrap();
        let ended = SystemTime::now();
        run.started = ended - Duration::from_secs(720);
        run.ended_at = Some(ended);
        let freeze = freezes.join("freeze-20261226-130445-223.txt");
        std::fs::write(
            &freeze,
            "Arctic: game froze for 2.3s, mostly in net.minecraft.Final.marker\nsamples: 1 client-thread stacks",
        )
        .unwrap();
        set_mtime(&freeze, ended - Duration::from_secs(5));
        // A long log pushes everything else out of the report's tail.
        run.push_log((0..400).map(|i| LogLine {
            level: Level::Info,
            text: format!("[Render thread/INFO]: filler line {i} {}", "x".repeat(80)),
        }));
        let report = run.crash_report("Game exited with code -805306369", Some(-805306369));
        assert!(report.log.contains("final freeze or hang before exit"));
        assert!(report.log.contains("net.minecraft.Final.marker"));

        // A normal crash exit (hook ran, other code) gets no such section.
        let mut runs = Runs::default();
        let id = runs.start("x", "26.3", "X".into(), dir.path().into());
        let run = runs.get_mut(id).unwrap();
        run.started = ended - Duration::from_secs(720);
        run.ended_at = Some(ended);
        assert!(run.final_snapshot(Some(1)).is_none());
        assert!(run.final_snapshot(Some(-805306369)).is_some());
        // The same dump is stale for an exit a day later.
        run.ended_at = Some(ended + Duration::from_secs(86400));
        assert!(run.final_snapshot(Some(-805306369)).is_none());
    }

    #[test]
    fn a_nonzero_exit_without_force_close_is_still_a_crash() {
        let mut runs = Runs::default();
        let id = runs.start("x", "1.0", "X".into(), PathBuf::new());
        let run = runs.get_mut(id).unwrap();
        run.push_log([LogLine {
            level: Level::Error,
            text: "java.lang.OutOfMemoryError: Java heap space".into(),
        }]);
        for code in [1, 137] {
            let reported = run.reported_exit_code(Some(code), false);
            assert_eq!(reported, Some(code));
            assert!(run.exit_diagnosis(reported, false).is_some());
        }
        assert!(run.exit_diagnosis(Some(0), false).is_none());
        assert!(run.exit_diagnosis(Some(1), true).is_none());
    }

    #[test]
    fn game_exit_explains_the_custom_heap_limit() {
        let dir = tempfile::tempdir().unwrap();
        let mut runs = Runs::default();
        let id = runs.start("pack", "1.20.1", "Pack".into(), dir.path().into());
        let run = runs.get_mut(id).unwrap();
        run.java = Some(
            "Java javaw.exe (maximum heap set by custom JVM arguments), flags: -Xms512M -Xmx3584M"
                .into(),
        );
        run.push_log([LogLine {
            level: Level::Error,
            text: "java.lang.OutOfMemoryError: Java heap space".into(),
        }]);
        let diagnosis = run.exit_diagnosis(Some(1), false).unwrap();
        let (_, detail) = ArcticApp::localized_diagnosis(&diagnosis);
        assert!(detail.contains("heap to 3584 MB"));
        assert!(detail.contains("Remove the custom -Xmx"));
    }

    #[test]
    fn mixin_sidecar_survives_log_eviction_and_ignores_previous_runs() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("arctic-mixin-failure.txt");
        let started = SystemTime::now() - Duration::from_secs(1);
        std::fs::write(&path, "[Arctic mixin] class=example.Item; role=preloader\n[Arctic mixin] tick()V\n[Arctic mixin mod] last_mod 1.2.3").unwrap();
        assert!(
            fresh_diagnostic_sidecar(dir.path(), started, "arctic-mixin-failure.txt").is_some()
        );
        assert!(
            fresh_diagnostic_sidecar(
                dir.path(),
                SystemTime::now() + Duration::from_secs(1),
                "arctic-mixin-failure.txt"
            )
            .is_none()
        );
        let mut runs = Runs::default();
        let id = runs.start("pack", "26.3", "Pack".into(), dir.path().into());
        let run = runs.get_mut(id).unwrap();
        run.started = started;
        let report = run.crash_report("Crash", Some(1));
        assert!(report.log.contains("class=example.Item; role=preloader"));
        assert!(report.log.contains("last_mod 1.2.3"));
        std::fs::File::create(&path)
            .unwrap()
            .set_len(5 * 1024 * 1024)
            .unwrap();
        assert!(
            fresh_diagnostic_sidecar(dir.path(), started, "arctic-mixin-failure.txt").is_none()
        );
    }

    #[test]
    fn this_runs_freeze_files_ride_along_with_the_crash_report() {
        let dir = tempfile::tempdir().unwrap();
        let freezes = dir.path().join("logs").join("arctic-freezes");
        std::fs::create_dir_all(&freezes).unwrap();
        let before = SystemTime::now() - std::time::Duration::from_secs(60);
        std::fs::write(
            freezes.join("freeze-20260101-000000.txt"),
            "Arctic: game froze for 5.1s",
        )
        .unwrap();
        std::fs::write(freezes.join("notes.txt"), "not a freeze file").unwrap();
        std::fs::write(freezes.join("freeze-partial.tmp"), "unfinished write").unwrap();
        std::fs::create_dir(freezes.join("freeze-directory.txt")).unwrap();
        let found = fresh_freeze_files(dir.path(), before);
        assert_eq!(found.len(), 1);
        assert!(found[0].contains("game froze for 5.1s"));
        // A freeze from an earlier run is not this run's.
        let after = SystemTime::now() + std::time::Duration::from_secs(60);
        assert!(fresh_freeze_files(dir.path(), after).is_empty());
    }

    #[test]
    fn freeze_snapshot_keeps_the_busy_polarium_worker_of_a_stalled_join() {
        let dir = tempfile::tempdir().unwrap();
        let freezes = dir.path().join("logs/arctic-freezes");
        std::fs::create_dir_all(&freezes).unwrap();
        let fixture =
            include_str!("../../arctic-core/tests/fixtures/crash-1061-polarium-extract-hang.log");
        // Crash 1061: the freeze file as written, with enough other threads that it must be cut.
        let freeze = fixture
            .split_once("---- logs/arctic-freezes/freeze-20261217-064347-333.txt ----\n")
            .unwrap()
            .1
            .split_once("\nHang at exit:")
            .unwrap()
            .0;
        // These exercise the 3 KB budget of an ordinary snapshot, not the larger hang-at-exit one.
        let freeze = freeze.replace(STILL_FROZEN, "");
        let full = format!(
            "{freeze}{}",
            "thread \"Reference Handler\" RUNNABLE\n    at java.base/java.lang.ref.Reference.waitForReferencePendingList(Native Method)\n".repeat(40),
        );
        assert!(full.len() > 4 * 1024);
        std::fs::write(freezes.join("freeze-20261217-064347-333.txt"), full).unwrap();

        let snapshots = fresh_freeze_files(dir.path(), SystemTime::now() - Duration::from_secs(60));
        let (_, snapshot) = snapshots[0].split_once('\n').unwrap();
        assert!(snapshot.len() <= 3 * 1024);
        assert!(snapshot.contains("== Likely awaited threads"), "{snapshot}");
        assert!(
            snapshot.contains("thread \"Polarium Worker\" RUNNABLE"),
            "{snapshot}"
        );
        assert!(
            snapshot.contains("handler$bpd000$healthindicators$onExtractRenderState"),
            "{snapshot}"
        );
        // The idle helper is left out.
        assert_eq!(snapshot.matches("thread \"Polarium Worker\"").count(), 1);
        assert!(!snapshot.contains("Reference Handler"));
    }

    /// Crash 1110: vanilla frames at the top, the mod/Arctic callers far below them.
    fn crash_1110_snapshot(duration: &str, vanilla_depth: usize) -> String {
        let mut frames = vec![
            "    at knot//net.minecraft.class_11228.method_70001(GuiRenderState.java:90)"
                .to_owned(),
            "    at knot//net.minecraft.class_332.method_25294(GuiGraphicsExtractor.java:55)"
                .to_owned(),
        ];
        for i in 0..vanilla_depth {
            frames.push(format!(
                "    at knot//net.minecraft.class_{i}.method_{i}(Screen.java:{i})"
            ));
        }
        frames.extend([
            "    at knot//com.arcticlauncher.overlay.WorldOverlay.fill(WorldOverlay.java:77)"
                .to_owned(),
            "    at knot//com.example.axiom.Gui.draw(Gui.java:12)".to_owned(),
            "    at knot//net.minecraft.class_310.method_1523(Minecraft.java:1)".to_owned(),
        ]);
        let stack = frames.join("\n");
        let hot = frames
            .iter()
            .map(|f| format!("  100%  {}", f.trim_start_matches("    at ")))
            .collect::<Vec<_>>()
            .join("\n");
        format!(
            "Arctic: game froze for 20.0s, mostly in net.minecraft.class_11228.method_70001\nstarted: x\nduration: {duration}\ncontext: screen: class_526\nsamples: 40 client-thread stacks\n\n== Where the time went (frames present in the most samples) ==\n{hot}\n\n== Distinct client-thread stacks (count of samples) ==\n\n[40x] stack 1\n{stack}\n\n== All other threads (captured once, at the first sample) ==\n{}",
            "thread \"Reference Handler\" RUNNABLE\n    at java.base/java.lang.ref.Reference.waitForReferencePendingList(Native Method)\n".repeat(300),
        )
    }

    #[test]
    fn freeze_snapshot_keeps_mod_callers_below_deep_vanilla_frames() {
        let text = crash_1110_snapshot("20.00s", 120);
        let snapshot = freeze_snapshot(&text);
        assert!(snapshot.len() <= 3 * 1024, "{}", snapshot.len());
        assert!(snapshot.contains("GuiRenderState.java:90"));
        assert!(
            snapshot.contains("com.arcticlauncher.overlay.WorldOverlay.fill"),
            "{snapshot}"
        );
        assert!(snapshot.contains("com.example.axiom.Gui.draw"));
        assert!(snapshot.contains("frames omitted"));
        assert!(snapshot.ends_with("[snapshot truncated; full file saved locally]"));
    }

    /// FreezeWatchdog's real header lines (about 650 bytes), for the 3 KB path.
    fn realistic_freeze_header(summary_tail: &str, extra: &str) -> String {
        format!(
            "Arctic: game froze for 20.0s{summary_tail}\nstarted: 2026-12-19 12:00:00.000\nduration: 20.00s\njvm uptime at start: 412.337s\ncontext: window focused, in a world, screen: net.minecraft.class_526\n{extra}samples: 40 client-thread stacks, one per ~500 ms; thread state at last sample RUNNABLE\nsampler: slowest getStackTrace 12 ms, largest gap between samples 640 ms\njvm stall: 3.2s of 20.0s lost to JVM-wide pauses (whole game paused)\ngc during freeze: 14 collections, 2210 ms\nheap: 3890 MB used of 4096 MB max, 3011 MB at end\n"
        )
    }

    /// FreezeWatchdog's hot-frame lines (`  %3d%%  frame`, so under 100% they are space padded).
    fn crash_1110_hot(stack: &str) -> String {
        stack
            .lines()
            .take(12)
            .enumerate()
            .map(|(i, f)| format!("  {:3}%  {}", 100 - i * 2, f.trim_start_matches("    at ")))
            .collect::<Vec<_>>()
            .join("\n")
    }

    fn crash_1110_stack(depth: usize) -> String {
        let text = crash_1110_snapshot("1.00s", depth);
        let (_, rest) = text.split_once("[40x] stack 1\n").unwrap();
        rest.split_once("\n\n== All other").unwrap().0.to_owned()
    }

    fn assert_mod_chain_kept(snapshot: &str) {
        assert!(
            snapshot.contains("com.arcticlauncher.overlay.WorldOverlay.fill"),
            "{snapshot}"
        );
        assert!(
            snapshot.contains("com.example.axiom.Gui.draw"),
            "{snapshot}"
        );
        assert!(snapshot.contains("GuiRenderState.java:90"), "{snapshot}");
    }

    #[test]
    fn hot_frame_lines_under_100_percent_are_stack_lines() {
        assert_eq!(
            stack_line_frame("   94%  a.B.c(B.java:1)"),
            Some("a.B.c(B.java:1)")
        );
        assert_eq!(
            stack_line_frame("  100%  a.B.c(B.java:1)"),
            Some("a.B.c(B.java:1)")
        );
        assert_eq!(
            stack_line_frame("    5%  a.B.c(B.java:1)"),
            Some("a.B.c(B.java:1)")
        );
        assert_eq!(stack_line_frame("  x%  a.B.c"), None);
    }

    #[test]
    fn runtime_libraries_and_mixin_handlers_are_classified_for_the_caller_chain() {
        for frame in [
            "com.mojang.blaze3d.systems.RenderSystem.flip(RenderSystem.java:1)",
            "org.lwjgl.glfw.GLFW.glfwSwapBuffers(GLFW.java:1)",
            "org.spongepowered.asm.mixin.injection.Foo.run(Foo.java:1)",
            "knot//net.fabricmc.fabric.api.Event.invoke(Event.java:1)",
            "net.minecraft.class_332.method_1(GuiGraphics.java:1)",
        ] {
            assert!(is_runtime_frame(frame), "{frame}");
        }
        for frame in [
            "net.minecraft.class_332.handler$zzz000$mymod$onFill(GuiGraphics.java:1)",
            "net.minecraft.class_332.redirect$zzz000$mymod$fill(GuiGraphics.java:1)",
            "com.example.axiom.Gui.draw(Gui.java:1)",
        ] {
            assert!(!is_runtime_frame(frame), "{frame}");
        }
    }

    #[test]
    fn paired_server_client_snapshot_keeps_the_client_mod_chain() {
        let stack = crash_1110_stack(120);
        let server = "    at java.base/java.lang.Thread.sleep(Native Method)\n".repeat(30);
        let text = format!(
            "{}\n== Server and client threads ==\nthread \"Server thread\" RUNNABLE\n{server}\nthread \"Render thread\" RUNNABLE\n{stack}\n\n== Blocked on ==\n  Waiting on example.Lock@1\n  Owner unavailable\n\n== All other threads (captured once, at the first sample) ==\n{}",
            realistic_freeze_header(", no stack", "server evidence: server tick stall for 20.0s\n"),
            "thread \"Reference Handler\" RUNNABLE\n    at java.base/java.lang.ref.Reference.waitForReferencePendingList(Native Method)\n".repeat(100),
        );
        let snapshot = freeze_snapshot(&text);
        assert!(snapshot.len() <= SNAPSHOT_BYTES, "{}", snapshot.len());
        assert!(snapshot.contains("server evidence: "));
        assert!(snapshot.contains("thread \"Render thread\""));
        assert_mod_chain_kept(&snapshot);
        assert!(snapshot.contains("== Blocked on =="), "{snapshot}");
    }

    #[test]
    fn blocked_snapshot_with_a_realistic_header_keeps_the_mod_chain() {
        let stack = crash_1110_stack(120);
        let text = format!(
            "{}\n== Blocked on ==\n  Waiting on example.SoundSystem@1234 (held by Sound worker)\n  Owner unavailable (no lock owner reported by the JVM)\n  Client thread state: RUNNABLE\n\n== Where the time went (frames present in the most samples) ==\n{}\n\n== Distinct client-thread stacks (count of samples) ==\n\n[38x] stack 1\n{stack}\n\n[2x] stack 2\n{stack}\n\n== All other threads (captured once, at the first sample) ==\n{}",
            realistic_freeze_header(", mostly in net.minecraft.class_11228.method_70001", ""),
            crash_1110_hot(&stack),
            "thread \"Reference Handler\" RUNNABLE\n    at java.base/java.lang.ref.Reference.waitForReferencePendingList(Native Method)\n".repeat(100),
        );
        let snapshot = freeze_snapshot(&text);
        assert!(snapshot.len() <= SNAPSHOT_BYTES, "{}", snapshot.len());
        assert!(snapshot.contains("== Blocked on =="));
        assert_mod_chain_kept(&snapshot);
        assert!(snapshot.contains("frames omitted"), "{snapshot}");
        assert!(snapshot.find("== Blocked on ==") < snapshot.find("== Distinct"));
        assert!(snapshot.find("== Where the time went") < snapshot.find("== Distinct"));
    }

    #[test]
    fn parked_worker_snapshot_with_a_realistic_header_keeps_the_mod_chain() {
        let stack = crash_1110_stack(120);
        let text = format!(
            "{}\n== Blocked on ==\n  Waiting on example.Lock@1\n  Owner unavailable\n\n== Where the time went (frames present in the most samples) ==\n{}\n\n== Distinct client-thread stacks (count of samples) ==\n\n[40x] stack 1\n{stack}\n\n== All other threads (captured once, at the first sample) ==\nthread \"Polarium Worker\" RUNNABLE\n    at net.polarium.Workers$Batch.drain(Workers.java:1)\n    at example.Extract.run(Extract.java:1)\n{}",
            realistic_freeze_header(
                "; client thread last seen in jdk.internal.misc.Unsafe.park(Native Method)",
                ""
            ),
            crash_1110_hot(&stack),
            "thread \"Reference Handler\" RUNNABLE\n    at java.base/java.lang.ref.Reference.waitForReferencePendingList(Native Method)\n".repeat(100),
        );
        let snapshot = freeze_snapshot(&text);
        assert!(snapshot.len() <= SNAPSHOT_BYTES, "{}", snapshot.len());
        assert_mod_chain_kept(&snapshot);
        assert!(snapshot.contains("== Distinct client-thread stacks"));
        assert!(snapshot.find("== Where the time went") < snapshot.find("== Distinct"));
    }

    #[test]
    fn still_frozen_snapshot_keeps_its_full_stack_and_is_bounded() {
        let still = crash_1110_snapshot("20.00s (still frozen when written)", 120);
        let snapshot = freeze_snapshot(&still);
        assert!(snapshot.len() <= STILL_FROZEN_SNAPSHOT_BYTES);
        assert!(snapshot.len() > 3 * 1024);
        for i in [0, 59, 119] {
            assert!(snapshot.contains(&format!("method_{i}(Screen.java:{i})")));
        }
        assert!(snapshot.contains("com.example.axiom.Gui.draw"));
        assert!(snapshot.contains("net.minecraft.class_310.method_1523"));
        assert!(snapshot.ends_with("[snapshot truncated; full file saved locally]"));

        // Huge multi-thread dumps and multi-byte text stay bounded and valid UTF-8.
        let huge = format!(
            "{still}{}",
            "thread \"é\" RUNNABLE\n    at com.é.Mod.run(Mod.java:1)\n".repeat(50_000)
        );
        assert!(freeze_snapshot(&huge).len() <= STILL_FROZEN_SNAPSHOT_BYTES);
        let huge = crash_1110_snapshot("1.00s", 5_000).replace("Mod", "é");
        assert!(freeze_snapshot(&huge).len() <= 3 * 1024);
    }

    #[test]
    fn report_keeps_mod_frames_of_freeze_snapshots_through_tail_trimming() {
        let dir = tempfile::tempdir().unwrap();
        let freezes = dir.path().join("logs/arctic-freezes");
        std::fs::create_dir_all(&freezes).unwrap();
        std::fs::write(
            freezes.join("freeze-1110.txt"),
            crash_1110_snapshot("20.00s (still frozen when written)", 120),
        )
        .unwrap();
        let mut runs = Runs::default();
        let id = runs.start("pack", "26.1.2", "Pack".into(), dir.path().into());
        let run = runs.get_mut(id).unwrap();
        run.started = SystemTime::now() - Duration::from_secs(60);
        run.java = Some("Java 25".into());
        run.push_log((0..400).map(|i| LogLine {
            level: Level::Info,
            text: format!(
                "[12:00:00] [Render thread/INFO]: filler line {i} {}",
                "x".repeat(60)
            ),
        }));
        let code = Some(-805306369);
        let diagnosis = run.exit_diagnosis(code, false).unwrap();
        let report = run.crash_report(&diagnosis.title, code);
        assert!(report.log.len() <= 47 * 1024);
        assert!(
            report
                .log
                .contains("com.arcticlauncher.overlay.WorldOverlay.fill")
        );
        assert!(report.log.contains("com.example.axiom.Gui.draw"));
        assert!(report.log.contains("method_119(Screen.java:119)"));
    }

    #[test]
    fn freeze_snapshot_prioritizes_lock_owner_and_deadlocks_over_sampled_stacks() {
        let header = "Arctic: game froze for 27.0s\nduration: 27.00s\ncontext: screen: example.OptionsScreen\n";
        let blocked = "\n== Blocked on ==\n  Waiting on paulscode.sound.SoundSystem@1234\n  Owner \"Sound worker\" id=42 state=BLOCKED\n  Deadlocks: cycle(s) detected\n    client id=1 -> owner id=42\n    Sound worker id=42 -> owner id=1\n  Owner stack (full, with locked monitors):\n    at example.SoundWorker.run(SoundWorker.java:123)\n      - locked paulscode.sound.SoundSystem@1234\n";
        // Even an older/relocated section beyond the old 120-line and 3 KB limits survives.
        let text = format!(
            "{header}\n== Distinct client-thread stacks ==\n{}{blocked}\n== All other threads ==\n{}",
            "    at example.Game.render(Game.java:42)\n".repeat(200),
            "é".repeat(5000)
        );
        let snapshot = freeze_snapshot(&text);
        assert!(snapshot.starts_with(header));
        assert!(snapshot.contains(blocked));
        assert!(snapshot.find("== Blocked on ==") < snapshot.find("== Distinct"));
        assert!(snapshot.contains("snapshot truncated"));
        assert!(snapshot.len() <= 3 * 1024);
        assert_eq!(freeze_snapshot(header), header);
        let verbose_header = format!("{header}{}", "header detail\n".repeat(80));
        let snapshot = freeze_snapshot(&text.replacen(header, &verbose_header, 1));
        assert!(snapshot.starts_with(&verbose_header));
        assert!(snapshot.contains(blocked));

        // Bound oversized owner stacks and cut only at UTF-8 boundaries, including old files.
        for text in [
            format!("{header}{blocked}{}", "é".repeat(5000)),
            "é".repeat(5000),
            format!("{header}{}", "extra header detail\n".repeat(200)),
        ] {
            let snapshot = freeze_snapshot(&text);
            assert!(snapshot.len() <= 3 * 1024);
            assert!(snapshot.ends_with("[snapshot truncated; full file saved locally]"));
        }
    }

    #[test]
    fn create_world_report_keeps_likely_workers_within_the_snapshot_budget() {
        let dir = tempfile::tempdir().unwrap();
        let freezes = dir.path().join("logs/arctic-freezes");
        std::fs::create_dir_all(&freezes).unwrap();
        let client =
            include_str!("../../arctic-core/tests/fixtures/crash-440-create-world-freeze.log");
        // Report 440 lost the worker section. Add representative first-sample stacks to replay
        // the upload path from the untrimmed sidecar.
        let idle = "thread \"Worker-Main-1\" WAITING\n    at java.base/java.util.concurrent.ForkJoinPool.awaitWork(ForkJoinPool.java:1726)\n";
        let workers = [
            (
                "Worker-Main-4",
                "    at example.PackLoader.read(PackLoader.java:42)",
            ),
            (
                "Server thread",
                "    at example.WorldSetup.start(WorldSetup.java:12)",
            ),
            (
                "Download-2",
                "    at example.Download.get(Download.java:42)",
            ),
        ];
        let mut full = format!(
            "{client}{}\n== All other threads (captured once, at the first sample) ==\n{idle}{}",
            "    at example.Game.open(Game.java:42)\n".repeat(50),
            "thread \"Reference Handler\" RUNNABLE\n    at java.base/java.lang.ref.Reference.waitForReferencePendingList(Native Method)\n".repeat(150),
        );
        for (name, frame) in workers {
            full.push_str(&format!("thread \"{name}\" RUNNABLE\n{frame}\n"));
        }
        std::fs::write(freezes.join("freeze-440.txt"), full).unwrap();
        let mut runs = Runs::default();
        let id = runs.start("pack", "1.21.11", "Pack".into(), dir.path().into());
        let run = runs.get_mut(id).unwrap();
        run.started = SystemTime::now() - Duration::from_secs(60);
        run.java = Some("Java 21".into());

        run.push_log((1..=3).map(|task| LogLine {
            level: Level::Error,
            text: format!(
                "[15:57:49] [Download-2/ERROR] Task {task} failed\n    java.io.IOException: background error\n{}",
                "    at example.downloads.BackgroundDownloadWorker.retryRequestAfterTransientFailure(BackgroundDownloadWorker.java:100)\n".repeat(25),
            ),
        }));
        run.push_log([LogLine {
            level: Level::Info,
            text: "[15:57:50] [Render thread/INFO] Returned to title screen".into(),
        }]);

        let snapshots = fresh_freeze_files(dir.path(), run.started);
        let (_, snapshot) = snapshots[0].split_once('\n').unwrap();
        assert!(snapshot.len() <= STILL_FROZEN_SNAPSHOT_BYTES);
        assert!(snapshot.contains("Owner unavailable"));
        assert!(
            snapshot.find("== Likely awaited threads").unwrap()
                < snapshot.find("== Distinct client-thread stacks").unwrap()
        );
        assert!(!snapshot.contains("Worker-Main-1"));
        assert!(!snapshot.contains("Reference Handler"));
        let code = Some(-805306369);
        let diagnosis = run.exit_diagnosis(code, false).unwrap();
        let report = run.crash_report(&diagnosis.title, code);
        assert!(report.title.contains("Create World"));
        assert!(
            report
                .log
                .contains("duration: 3.00s (still frozen when written)")
        );
        assert!(
            report
                .log
                .contains("Hang at exit: client hung for at least 3.00s")
        );
        for (name, frame) in workers {
            assert!(
                report
                    .log
                    .contains(&format!("thread \"{name}\" RUNNABLE\n{frame}"))
            );
        }
    }

    const UNFINISHED_FREEZE: &str = "Arctic: game froze for 3.1s, mostly in org.lwjgl.vulkan.VK10.vkQueuePresentKHR(Native Method) [not in a world (menu/loading) - may be normal]\nstarted: 2026-11-13 12:00:00.000\nduration: 3.12s (still frozen when written)\nsamples: 3 client-thread stacks\n== Distinct client-thread stacks (count of samples) ==\n[3x] stack 1\n    at org.lwjgl.vulkan.VK10.vkQueuePresentKHR(Native Method)\n    at example.Game.render(Game.java:42)\n== All other threads (captured once, at the first sample) ==\nthread \"worker\" WAITING\n";

    #[test]
    fn report_301_keeps_the_unknown_exit_title_in_the_uploaded_report() {
        use std::io::Write;

        let dir = tempfile::tempdir().unwrap();
        let mods = dir.path().join("mods");
        std::fs::create_dir(&mods).unwrap();
        for version in ["1.13.9+kotlin.2.3.10", "1.14.2+kotlin.2.4.21"] {
            let file = mods.join(format!("fabric-language-kotlin-{version}.jar"));
            let mut jar = zip::ZipWriter::new(std::fs::File::create(file).unwrap());
            jar.start_file("fabric.mod.json", zip::write::SimpleFileOptions::default())
                .unwrap();
            write!(jar, r#"{{"id":"fabric-language-kotlin","name":"Fabric Language Kotlin","version":"{version}"}}"#).unwrap();
            jar.finish().unwrap();
        }
        let mut runs = Runs::default();
        let id = runs.start("pvp-map", "1.21.11", "Pvp map".into(), dir.path().into());
        let run = runs.get_mut(id).unwrap();
        run.started = SystemTime::now() - Duration::from_secs(51);
        run.java = Some("Java java-runtime-delta -Xmx2048M".into());
        run.push_log(
            include_str!("../../arctic-core/tests/fixtures/crash-301-kotlin-hang.log")
                .lines()
                .map(|line| LogLine {
                    level: Level::Info,
                    text: line.into(),
                }),
        );
        let diagnosis = run.exit_diagnosis(Some(-805306369), false).unwrap();
        assert_eq!(
            diagnosis.title,
            "Game exited with code -805306369 (0xCFFFFFFF)"
        );
        assert!(diagnosis.detail.contains("possible mods-folder clash"));
        assert!(diagnosis.fix.is_none());
        let report = run.crash_report(&diagnosis.title, Some(-805306369));
        assert_eq!(
            report.title,
            "Game exited with code -805306369 (0xCFFFFFFF)"
        );
        assert!(!report.title.contains("installed twice"));
        assert!(!report.title.contains("resource-pack"));
        assert!(run.exit_diagnosis(Some(0), false).is_none());
        assert!(run.exit_diagnosis(Some(-805306369), true).is_none());

        run.push_log([LogLine {
            level: Level::Error,
            text: "Hang at exit: client hung for 12s; no recovery recorded\nheap: 2000 MB used of 2048 MB max at start".into(),
        }]);
        let diagnosis = run.exit_diagnosis(Some(-805306369), false).unwrap();
        assert_eq!(diagnosis.title, "Minecraft ran out of memory and froze");
        let (_, localized_detail) = ArcticApp::localized_diagnosis(&diagnosis);
        assert!(localized_detail.contains("possible mods-folder clash"));
    }

    #[test]
    fn logged_version_error_then_memory_hang_is_not_a_version_crash() {
        let dir = tempfile::tempdir().unwrap();
        let freezes = dir.path().join("logs/arctic-freezes");
        std::fs::create_dir_all(&freezes).unwrap();
        std::fs::write(
            freezes.join("freeze-now.txt"),
            format!("{UNFINISHED_FREEZE}\nheap: 3868 MB used of 4100 MB max at start\n"),
        )
        .unwrap();
        std::fs::write(dir.path().join("logs/latest.log"),
            "[main/ERROR] Optional integration failed\njava.lang.NoSuchMethodError: optional.mod()\n[Render thread/INFO] JEI finished").unwrap();
        let mut runs = Runs::default();
        let id = runs.start("pack", "1.21.1", "Pack".into(), dir.path().into());
        let run = runs.get_mut(id).unwrap();
        run.started = SystemTime::now() - Duration::from_secs(60);
        run.java = Some("Java 21 -Xmx4100M".into());
        let diagnosis = run.exit_diagnosis(Some(-805306369), false).unwrap();
        assert_eq!(diagnosis.title, "Minecraft ran out of memory and froze");
        let report = run.crash_report(&diagnosis.title, Some(-805306369));
        assert_eq!(report.title, diagnosis.title);
        assert!(report.log.contains("matched: heap: 3868 MB"));
        run.force_close();
        run.killed = true;
        let code = run.reported_exit_code(Some(-805306369), true);
        assert!(run.exit_diagnosis(code, false).is_none());
    }

    #[test]
    fn report_436_resolves_the_sampled_package_to_the_installed_mod() {
        use std::io::Write;

        let dir = tempfile::tempdir().unwrap();
        let mods = dir.path().join("mods");
        let freezes = dir.path().join("logs/arctic-freezes");
        std::fs::create_dir(&mods).unwrap();
        std::fs::create_dir_all(&freezes).unwrap();
        let mut jar = zip::ZipWriter::new(
            std::fs::File::create(mods.join("customrecipe-1.5.2+26.3.jar")).unwrap(),
        );
        let options = zip::write::SimpleFileOptions::default();
        jar.start_file("fabric.mod.json", options).unwrap();
        jar.write_all(br#"{"id":"customrecipe","name":"Custom Recipe","version":"1.5.2+26.3"}"#)
            .unwrap();
        jar.start_file(
            "fr/zazac1/customrecipe/client/VanillaRecipesScreen.class",
            options,
        )
        .unwrap();
        jar.finish().unwrap();

        let fixture =
            include_str!("../../arctic-core/tests/fixtures/crash-436-customrecipe-hang.log");
        let (_, log) = fixture.split_once("---- game log ----\n").unwrap();
        let (log, snapshot) = log
            .split_once("---- logs/arctic-freezes/freeze-436.txt ----\n")
            .unwrap();
        let (snapshot, _) = snapshot.split_once("Hang at exit:").unwrap();
        std::fs::write(freezes.join("freeze-436.txt"), snapshot).unwrap();
        let mut runs = Runs::default();
        let id = runs.start("pack", "26.3", "Pack".into(), dir.path().into());
        let run = runs.get_mut(id).unwrap();
        run.started = SystemTime::now() - Duration::from_secs(60);
        run.push_log([LogLine {
            level: Level::Warn,
            text: log.trim().into(),
        }]);
        let code = Some(-805306369);
        let diagnosis = run.exit_diagnosis(code, false).unwrap();
        assert_eq!(diagnosis.title, "Custom Recipe froze the game");
        assert_eq!(diagnosis.mods, ["customrecipe"]);
        assert!(
            diagnosis
                .detail
                .contains("VanillaRecipesScreen.findLocalRecipes")
        );
        let report = run.crash_report(&diagnosis.title, code);
        assert_eq!(report.title, diagnosis.title);
        assert!(!report.title.contains("c2me"));
    }

    #[test]
    fn report_487_explains_iris_loading_from_the_freeze_file() {
        let dir = tempfile::tempdir().unwrap();
        let freezes = dir.path().join("logs/arctic-freezes");
        std::fs::create_dir_all(&freezes).unwrap();
        let fixture =
            include_str!("../../arctic-core/tests/fixtures/crash-487-iris-shader-hang.log");
        let (log, snapshot) = fixture
            .split_once("---- logs/arctic-freezes/freeze-20261122-080544.txt ----\n")
            .unwrap();
        let (snapshot, _) = snapshot.split_once("Hang at exit:").unwrap();
        std::fs::write(freezes.join("freeze-20261122-080544.txt"), snapshot).unwrap();
        std::fs::write(dir.path().join("logs/latest.log"), log).unwrap();

        let mut runs = Runs::default();
        let id = runs.start("pack", "1.21.11", "Pack".into(), dir.path().into());
        let run = runs.get_mut(id).unwrap();
        run.started = SystemTime::now() - Duration::from_secs(60);
        run.java = Some("Java 21".into());
        let code = Some(-805306369);
        let diagnosis = run.exit_diagnosis(code, false).unwrap();
        assert_eq!(diagnosis.title, crash::IRIS_SHADER_LOADING_TITLE);
        let (heading, detail) = ArcticApp::localized_diagnosis(&diagnosis);
        assert_eq!(heading, crash::IRIS_SHADER_LOADING_TITLE);
        assert_eq!(detail, crash::IRIS_SHADER_LOADING_DETAIL);

        let report = run.crash_report(&diagnosis.title, code);
        assert_eq!(report.title, diagnosis.title);
        assert!(
            report
                .log
                .contains("Hang at exit: client hung for at least 7.01s")
        );
        assert!(!report.log.contains("---- first error ----"));
    }

    #[test]
    fn windows_kill_with_an_unfinished_freeze_reports_the_hang_at_exit() {
        let dir = tempfile::tempdir().unwrap();
        let freezes = dir.path().join("logs/arctic-freezes");
        std::fs::create_dir_all(&freezes).unwrap();
        std::fs::write(
            freezes.join("freeze-20261113-120000.txt"),
            UNFINISHED_FREEZE,
        )
        .unwrap();
        let render = freezes.join("freeze-20261113-120000.txt");
        std::fs::File::options()
            .write(true)
            .open(render)
            .unwrap()
            .set_times(
                std::fs::FileTimes::new().set_modified(SystemTime::now() - Duration::from_secs(30)),
            )
            .unwrap();
        for name in [
            "freeze-20261113-120010-server.txt",
            "freeze-20261113-120020-server.txt",
        ] {
            std::fs::write(
                freezes.join(name),
                "duration: 0.00s\nserver evidence: server fell behind",
            )
            .unwrap();
        }
        let mut runs = Runs::default();
        let id = runs.start("pack", "1.21.11", "Pack".into(), dir.path().into());
        let run = runs.get_mut(id).unwrap();
        run.started = SystemTime::now() - Duration::from_secs(60);
        run.java = Some("Java 21".into());
        let diagnosis = run.exit_diagnosis(Some(-805306369), false).unwrap();
        assert_eq!(diagnosis.title, "The game froze and was closed");
        assert!(diagnosis.detail.contains(
            "hung for at least 3.12s in org.lwjgl.vulkan.VK10.vkQueuePresentKHR(Native Method)"
        ));
        assert!(!diagnosis.detail.contains("may be normal"));
        assert!(!diagnosis.repair);
        let report = run.crash_report(&diagnosis.title, Some(-805306369));
        assert_eq!(report.title, diagnosis.title);
        assert!(
            report
                .log
                .contains("Hang at exit: client hung for at least 3.12s")
        );
        assert!(report.log.contains("still frozen when written"));
        assert!(report.log.contains("at example.Game.render(Game.java:42)"));
        assert!(report.log.contains("thread \"worker\" WAITING"));
        assert!(report.log.contains("0xCFFFFFFF"));
        assert!(run.exit_diagnosis(Some(0), false).is_none());
        assert!(run.exit_diagnosis(Some(-805306369), true).is_none());

        for name in [
            "freeze-20261113-120010-server.txt",
            "freeze-20261113-120020-server.txt",
        ] {
            std::fs::remove_file(freezes.join(name)).unwrap();
        }

        // Two large snapshots and a verbose on-disk log must retain the fatal stack and summary
        // within Report's byte limit, including when truncation lands inside a UTF-8 character.
        let lock_evidence = "\n== Blocked on ==\n  Waiting on paulscode.sound.SoundSystem@1234\n  Owner \"Sound worker\" id=42 state=WAITING\n  Deadlocks: none detected\n  Owner stack:\n    at example.SoundWorker.run(SoundWorker.java:123)\n";
        let with_lock = UNFINISHED_FREEZE.replacen(
            "\n== Distinct",
            &format!("{lock_evidence}\n== Distinct"),
            1,
        );
        let large_snapshot = format!(
            "{with_lock}{}",
            format!("extra snapshot detail: {}\n", "é".repeat(2000)).repeat(120)
        );
        let old = freezes.join("freeze-20261113-115930.txt");
        std::fs::write(
            &old,
            large_snapshot.replace(" (still frozen when written)", ""),
        )
        .unwrap();
        std::fs::File::options()
            .write(true)
            .open(&old)
            .unwrap()
            .set_times(
                std::fs::FileTimes::new().set_modified(SystemTime::now() - Duration::from_secs(30)),
            )
            .unwrap();
        std::fs::write(freezes.join("freeze-20261113-120000.txt"), large_snapshot).unwrap();
        std::fs::write(
            dir.path().join("logs/latest.log"),
            format!("verbose log line {}\n", "x".repeat(300)).repeat(3000),
        )
        .unwrap();
        let large_report = run.crash_report(&diagnosis.title, Some(-805306369));
        assert!(
            large_report
                .log
                .contains("Hang at exit: client hung for at least 3.12s")
        );
        assert!(large_report.log.contains("freeze-20261113-120000.txt"));
        assert!(
            large_report
                .log
                .contains("at example.Game.render(Game.java:42)"),
            "{}",
            large_report.log
        );
        assert!(large_report.log.contains("snapshot truncated"));
        assert!(large_report.log.contains(lock_evidence));
        assert!(
            large_report
                .log
                .contains("duration: 3.12s (still frozen when written)")
        );

        // A specific error still takes priority over the freeze evidence.
        run.push_log([LogLine {
            level: Level::Error,
            text: "java.lang.OutOfMemoryError: Java heap space".into(),
        }]);
        assert_eq!(
            run.exit_diagnosis(Some(-805306369), false).unwrap().title,
            "Minecraft ran out of memory"
        );
        run.clear_log();

        // A finished snapshot alone does not prove an ongoing stall, but together with the
        // Windows hang termination code it still explains why this run ended.
        std::fs::write(
            freezes.join("freeze-20261113-120000.txt"),
            UNFINISHED_FREEZE.replace(" (still frozen when written)", ""),
        )
        .unwrap();
        assert_eq!(
            run.exit_diagnosis(Some(-805306369), false).unwrap().title,
            "The game froze and was closed"
        );
        assert!(run.exit_diagnosis(Some(1), false).is_none());
        assert!(
            !run.crash_report("", Some(-805306369))
                .log
                .contains("Hang at exit:")
        );

        // No snapshot from a previous run can diagnose this run.
        std::fs::write(
            freezes.join("freeze-20261113-120000.txt"),
            UNFINISHED_FREEZE,
        )
        .unwrap();
        run.started = SystemTime::now() + Duration::from_secs(60);
        assert_ne!(
            run.exit_diagnosis(Some(-805306369), false).unwrap().title,
            diagnosis.title
        );
        assert!(
            !run.crash_report("", Some(-805306369))
                .log
                .contains("still frozen when written")
        );
    }

    #[test]
    fn a_later_recovered_freeze_rules_out_an_older_unfinished_snapshot_at_exit() {
        let dir = tempfile::tempdir().unwrap();
        let freezes = dir.path().join("logs/arctic-freezes");
        std::fs::create_dir_all(&freezes).unwrap();
        let old = freezes.join("freeze-20261113-120000.txt");
        std::fs::write(&old, UNFINISHED_FREEZE).unwrap();
        std::fs::File::options()
            .write(true)
            .open(&old)
            .unwrap()
            .set_times(
                std::fs::FileTimes::new().set_modified(SystemTime::now() - Duration::from_secs(30)),
            )
            .unwrap();
        std::fs::write(
            freezes.join("freeze-20261113-120020.txt"),
            UNFINISHED_FREEZE.replace(" (still frozen when written)", ""),
        )
        .unwrap();
        let found = fresh_freeze_files(dir.path(), SystemTime::now() - Duration::from_secs(60));
        assert_eq!(found.len(), 2);
        assert!(freeze_at_exit(&found[0]).is_none());
        assert!(freeze_at_exit(&found[1]).is_some());
        assert!(
            freeze_at_exit("duration: 3.00s (still frozen when written)\n")
                .unwrap()
                .contains("hung for at least 3.00s;")
        );
    }

    #[test]
    fn a_small_heap_does_not_hide_a_missing_library_or_disable_repair() {
        let dir = tempfile::tempdir().unwrap();
        let mods = dir.path().join("mods");
        std::fs::create_dir(&mods).unwrap();
        for n in 0..80 {
            std::fs::write(mods.join(format!("mod-{n}.jar")), b"").unwrap();
        }
        let mut runs = Runs::default();
        let id = runs.start("pack", "1.21.4", "Pack".into(), dir.path().into());
        let run = runs.get_mut(id).unwrap();
        run.java = Some("Java java-runtime-delta, flags: -Xms512M -Xmx1918M".into());
        run.push_log([LogLine {
            level: Level::Error,
            text: "java.lang.NoClassDefFoundError: org/spongepowered/asm/mixin/throwables/MixinError\nCaused by: java.lang.ClassNotFoundException: org.spongepowered.asm.mixin.throwables.MixinError".into(),
        }]);
        assert!(run.memory_warning().is_some());
        let diagnosis = run.diagnose().unwrap();
        assert_eq!(diagnosis.title, "A game library couldn't be loaded");
        assert!(diagnosis.repair);
        run.clear_log();
        run.push_log([LogLine {
            level: Level::Error,
            text: "java.lang.OutOfMemoryError: Java heap space".into(),
        }]);
        assert_eq!(run.diagnose().unwrap().title, "Minecraft ran out of memory");
    }

    #[test]
    fn old_logs_make_way_when_an_instance_launches_again() {
        let mut runs = Runs::default();
        let a = runs.start("vanilla", "26.3", "Vanilla · 26.3".into(), PathBuf::new());
        let b = runs.start("pack", "1.21.6", "Pack · 1.21.6".into(), PathBuf::new());
        assert!(runs.instance_active("vanilla") && runs.instance_active("pack"));
        assert_eq!(runs.active().count(), 2);
        assert!(!runs.any_game(), "still preparing");
        runs.get_mut(a).unwrap().state = RunState::Ended;
        assert!(!runs.instance_active("vanilla"));
        assert_eq!(
            runs.for_instance("vanilla").unwrap().id,
            a,
            "finished runs keep their log"
        );
        let a2 = runs.start("vanilla", "26.3", "Vanilla · 26.3".into(), PathBuf::new());
        assert!(
            runs.get(a).is_none(),
            "the old finished run of the same instance goes"
        );
        assert_eq!(runs.for_instance("vanilla").unwrap().id, a2);
        assert!(runs.get(b).is_some());
        assert_eq!(runs.latest().unwrap().id, a2);
    }

    #[test]
    fn vanilla_runs_tell_versions_apart() {
        let mut runs = Runs::default();
        let a = runs.start("vanilla", "26.3", "Vanilla · 26.3".into(), PathBuf::new());
        let b = runs.start("vanilla", "1.8.9", "Vanilla · 1.8.9".into(), PathBuf::new());
        assert_eq!(runs.active_for("vanilla", Some("26.3")).unwrap().id, a);
        assert_eq!(runs.active_for("vanilla", Some("1.8.9")).unwrap().id, b);
        assert!(runs.active_for("vanilla", Some("1.21.1")).is_none());
        assert_eq!(runs.active_for("vanilla", None).unwrap().id, b);
        runs.get_mut(b).unwrap().state = RunState::Ended;
        assert_eq!(
            runs.active_for("vanilla", None).unwrap().id,
            a,
            "an older copy still running counts"
        );
    }

    #[test]
    fn same_instance_stays_active_until_both_copies_exit() {
        let mut runs = Runs::default();
        let a = runs.start("vanilla", "1.8.9", "Vanilla".into(), PathBuf::new());
        let b = runs.start("vanilla", "1.8.9", "Vanilla".into(), PathBuf::new());
        assert_ne!(a, b);
        assert_eq!(runs.active().count(), 2);
        assert_eq!(runs.next_copy("vanilla"), 2);

        runs.get_mut(a).unwrap().state = RunState::Ended;
        assert!(runs.instance_active("vanilla"));
        assert_eq!(runs.active_for("vanilla", Some("1.8.9")).unwrap().id, b);
        assert_eq!(runs.next_copy("vanilla"), 2);

        runs.get_mut(b).unwrap().state = RunState::Ended;
        assert!(!runs.instance_active("vanilla"));
        assert_eq!(runs.next_copy("vanilla"), 0);
    }

    #[test]
    fn logs_are_capped() {
        let mut runs = Runs::default();
        let id = runs.start("x", "1.0", "X".into(), PathBuf::new());
        let run = runs.get_mut(id).unwrap();
        run.push_log((0..LOG_LINES + 10).map(|i| LogLine {
            level: Level::Info,
            text: i.to_string(),
        }));
        assert_eq!(run.log.len(), LOG_LINES);
        assert_eq!(run.log.front().unwrap().text, "10");
    }
}
