//! Running the game: spawn, tee output to the log file, detect when the
//! window is up, and report the exit, all on background threads so the
//! launcher UI never waits on the game.

use std::fs::File;
use std::io::{self, BufRead, BufReader, Read, Seek, Write};
use std::path::{Path, PathBuf};
use std::process::{Command, ExitStatus, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime};

use super::LaunchPlan;
use super::ansi_paths;
use super::exit_diagnostics::{ChildOutput, ExitDiagnostics};
use super::logparse::{LogLine, LogParser};
use super::session::GameSession;
use super::{priority, runtime_repair};
use crate::Result;
use crate::error::IoContext;
use crate::java;
use crate::storage::location::is_document_portal_path;

/// How often the watcher checks for exit or a kill request.
const WATCH_INTERVAL: Duration = Duration::from_millis(50);

/// Log lines printed right around the moment the game window opens:
/// modern versions (1.13+), LWJGL 2 era, and a late fallback.
const WINDOW_MARKERS: [&str; 3] = ["Backend library:", "LWJGL Version:", "Sound engine started"];

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum GameEvent {
    /// The game window is (about to be) visible.
    WindowReady,
    /// The process ended. `killed` means the launcher requested a force close;
    /// its nonzero exit code must not be treated as a crash.
    Exited {
        code: Option<i32>,
        killed: bool,
        played: Duration,
        ended_at: SystemTime,
        diagnostics: ExitDiagnostics,
    },
    /// Parsed output lines (one raw line may expand to several).
    Output(Vec<LogLine>),
}

/// Handle to a running game. Dropping it does not stop the game.
#[derive(Debug, Clone)]
pub struct GameHandle {
    pid: u32,
    kill: Arc<AtomicBool>,
    game_dir: PathBuf,
    started_at: SystemTime,
}

impl GameHandle {
    pub fn pid(&self) -> u32 {
        self.pid
    }

    pub fn game_dir(&self) -> &Path {
        &self.game_dir
    }

    pub fn started_at(&self) -> SystemTime {
        self.started_at
    }

    /// End the game now, without waiting for the watcher (the launcher is
    /// quitting and its threads go with it).
    pub fn terminate(&self) {
        self.kill();
        terminate(self.pid);
    }

    /// Ask the watcher to terminate the game (Force close).
    pub fn kill(&self) {
        self.kill.store(true, Ordering::Relaxed);
    }
}

/// Game logs kept per instance and copy: the last run's and the runs before it.
const KEPT_GAME_LOGS: usize = 5;

/// `game-vanilla.log` becomes `game-vanilla.1.log`, that one `game-vanilla.2.log`, and so on; the
/// oldest goes. A new run starts a fresh file without losing the run before it.
fn rotate_game_log(file: &Path) {
    let Some(stem) = file.file_stem().and_then(|s| s.to_str()) else {
        return;
    };
    let numbered = |n: usize| file.with_file_name(format!("{stem}.{n}.log"));
    let _ = std::fs::remove_file(numbered(KEPT_GAME_LOGS - 1));
    for n in (1..KEPT_GAME_LOGS - 1).rev() {
        let _ = std::fs::rename(numbered(n), numbered(n + 1));
    }
    let _ = std::fs::rename(file, numbered(1));
}

/// Start the game. Output is written to `plan.log_file`; `on_event` is
/// called from background threads.
pub fn spawn(
    plan: &LaunchPlan,
    on_event: impl Fn(GameEvent) + Send + Sync + 'static,
) -> Result<GameHandle> {
    spawn_with_session(plan, None, on_event)
}

pub(super) fn spawn_with_session(
    plan: &LaunchPlan,
    session: Option<GameSession>,
    on_event: impl Fn(GameEvent) + Send + Sync + 'static,
) -> Result<GameHandle> {
    spawn_in(plan, session, on_event, &ansi_paths::Native)
}

/// [`spawn_with_session`] on a PC whose paths behave as `paths` says (the tests take junctions away).
fn spawn_in(
    plan: &LaunchPlan,
    session: Option<GameSession>,
    on_event: impl Fn(GameEvent) + Send + Sync + 'static,
    paths: &dyn ansi_paths::AnsiPaths,
) -> Result<GameHandle> {
    let mut timer = super::timing::StepTimer::new();
    log::info!("launching: {}", plan.redacted_command());
    let (cwd, canonical_cwd) = validated_game_cwd(&plan.game_dir)?;
    let runtime_lock = lock_launch_runtime(plan)?;
    timer.step("game folder + runtime lock");
    // Before the log is rotated and before the argfile (it holds the access token) exists: a refusal must
    // leave neither an empty log nor a token file behind.
    let (mut exe, versions) = game_exe(plan)?;
    timer.step("java runtime check");
    // What Java is started as: the path itself or a mirror of its runtime (or a refusal, before anything is written).
    let (mut run, mut exe_rewrites) = ansi_exe_in(&exe, paths)?;
    if run != exe {
        crate::gpu_preference::apply(&run, plan.high_performance_gpu);
    }
    // The folder Java starts in: through a junction when its path is non-ANSI (relative paths follow it).
    let (run_cwd, cwd_rewrites) = ansi_cwd(&cwd, paths);
    exe_rewrites.merge(&cwd_rewrites);
    if let Some(parent) = plan.log_file.parent() {
        std::fs::create_dir_all(parent).at(parent)?;
    }
    rotate_game_log(&plan.log_file);
    let log = Arc::new(Mutex::new(File::create(&plan.log_file).at(&plan.log_file)?));
    let launch_id = super::instance_probe::new_launch_id();
    let (args, argfile, mut ansi) = command_line(plan, &run_cwd, &launch_id, paths)?;
    ansi.merge(&exe_rewrites);
    let temp = ansi_temp(paths);
    timer.step("paths + command line");
    let other_instance = super::instance_probe::running_on(&plan.game_dir);
    timer.step("other game check");
    let start = |run: &Path| {
        let mut cmd = Command::new(run);
        cmd.args(&args)
            .envs(crate::gpu_preference::env(plan.high_performance_gpu))
            .envs(plan.mesa_dir.as_deref().into_iter().flat_map(super::mesa::env))
            .envs(temp.iter().flat_map(TempFolder::env))
            .current_dir(&run_cwd)
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        priority::boost(&mut cmd);
        cmd.spawn()
    };
    writeln!(log.lock().unwrap(), "{versions}").ok();
    for line in path_lines(&ansi, &exe, &cwd, &plan.args, temp.as_ref()) {
        log::info!("{line}");
        writeln!(log.lock().unwrap(), "{line}").ok();
    }
    // LWJGL 2 on Linux: record what xrandr says (bounded by a 2 s timeout) for crash diagnosis.
    if let Some(probe) = super::display_probe::line_for(&plan.args) {
        log::info!("{probe}");
        writeln!(log.lock().unwrap(), "{probe}").ok();
    }
    timer.step("diagnostics");
    let started = std::time::Instant::now();
    let launched_at = std::time::SystemTime::now();
    let mut child = match start(&run) {
        Ok(child) => child,
        // The branded copy would not start: run the runtime's own Java.
        Err(e) if exe != plan.java => {
            log::warn!(
                "{} did not start ({e}); using {}",
                exe.display(),
                plan.java.display()
            );
            exe = plan.java.clone();
            crate::gpu_preference::apply(&exe, plan.high_performance_gpu);
            // The runtime's own Java gets the same treatment (it is a different path from the branded copy's).
            let started = ansi_exe_in(&exe, paths).and_then(|(path, _)| {
                run = path;
                start(&run).at(&plan.java)
            });
            match started {
                Ok(child) => child,
                Err(e) => {
                    if let Some(file) = &argfile {
                        let _ = std::fs::remove_file(file);
                    }
                    return Err(e);
                }
            }
        }
        Err(e) => {
            // The argument file holds the access token: not left behind when the game did not start.
            if let Some(file) = &argfile {
                let _ = std::fs::remove_file(file);
            }
            return Err(crate::Error::io(&plan.java, e));
        }
    };
    drop(runtime_lock);
    let cwd_diagnostics = game_cwd_diagnostics(&cwd, &canonical_cwd, &exe, &run, &run_cwd);
    timer.step("creating the process");
    log::info!(
        "{} (pid {})",
        timer.summary("[startup] Java process started"),
        child.id()
    );
    super::instance_probe::record(&plan.game_dir, child.id(), &launch_id);
    let ids = launch_ids_line(&launch_id, child.id(), &plan.args, other_instance.as_ref());
    if let Some(other) = &other_instance {
        log::warn!(
            "game pid {} (launch {launch_id}) started while game pid {} (launch {}) was still running on {}",
            child.id(),
            other.pid,
            other.launch,
            plan.game_dir.display()
        );
    }
    writeln!(log.lock().unwrap(), "{ids}").ok();
    on_event(GameEvent::Output(vec![LogLine {
        level: super::logparse::Level::Info,
        text: ids,
    }]));
    let launch_context = format!(
        "[Arctic diagnostics] runtime: agent={}; executable={}; high_performance_gpu={}",
        plan.args
            .iter()
            .any(|a| a.starts_with("-javaagent:") && a.contains("arctic")),
        if exe == plan.java {
            "runtime java"
        } else {
            "branded Arctic Client"
        },
        plan.high_performance_gpu
    );
    let launch_context = format!(
        "{launch_context}; {}",
        crate::gpu_preference::diagnostics(&exe)
    );
    writeln!(log.lock().unwrap(), "{cwd_diagnostics}\n{launch_context}").ok();
    on_event(GameEvent::Output(
        [cwd_diagnostics, launch_context]
            .into_iter()
            .map(|text| LogLine {
                level: super::logparse::Level::Info,
                text,
            })
            .collect(),
    ));
    super::game_window::on_spawn(child.id(), plan.maximize_window);

    let on_event = Arc::new(on_event);
    let window_seen = Arc::new(AtomicBool::new(false));
    let ready_seen = Arc::new(AtomicBool::new(false));
    priority::settle_when_ready(child.id(), ready_seen.clone(), window_seen.clone());
    let secrets: Arc<[String]> = plan.log_secrets().into();
    let output = Arc::new(Mutex::new(ChildOutput::default()));
    let tee = |stream: Box<dyn Read + Send>, name| {
        let output = output.clone();
        let (log, seen, on_event) = (log.clone(), window_seen.clone(), on_event.clone());
        let (ready, secrets) = (ready_seen.clone(), secrets.clone());
        std::thread::spawn(move || {
            let seen = Seen {
                window: &seen,
                ready: &ready,
            };
            tee_output(stream, (&output, name), &log, seen, &secrets, &*on_event)
        })
    };
    let out_reader = child.stdout.take().map(|out| tee(Box::new(out), "stdout"));
    let err_reader = child.stderr.take().map(|err| tee(Box::new(err), "stderr"));

    let kill = Arc::new(AtomicBool::new(false));
    let handle = GameHandle {
        pid: child.id(),
        kill: kill.clone(),
        game_dir: plan.game_dir.clone(),
        started_at: launched_at,
    };
    let game_dir = plan.game_dir.clone();
    let managed_runtime = plan.managed_runtime.clone();
    let log_path = plan.log_file.clone();
    let (game_pid, watcher_window) = (child.id(), window_seen.clone());
    #[cfg(windows)]
    let (source, high_performance_gpu) = (plan.java.clone(), plan.high_performance_gpu);
    std::thread::spawn(move || {
        let mut killed = false;
        let code = loop {
            if kill.swap(false, Ordering::Relaxed) {
                killed = true;
                let message = "[Arctic diagnostics] launcher force-close requested";
                writeln!(log.lock().unwrap(), "{message}").ok();
                on_event(GameEvent::Output(vec![LogLine {
                    level: super::logparse::Level::Info,
                    text: message.into(),
                }]));
                let _ = child.kill();
            }
            match child.try_wait() {
                Ok(Some(status)) => break exit_code(&status),
                Ok(None) => std::thread::sleep(WATCH_INTERVAL),
                Err(e) => {
                    log::error!("lost track of the game process: {e}");
                    break None;
                }
            }
        };
        let runtime = started.elapsed();
        let exited_at = SystemTime::now();
        // Save settings before slower crash diagnostics or pipe drainage can reorder exits.
        if let Some(session) = session
            && let Err(e) = session.finish()
        {
            log::warn!("saving game settings: {e}");
        }
        let drain_limit = if code == Some(0) {
            Duration::from_millis(250)
        } else {
            Duration::from_secs(2)
        };
        drain_readers_for(
            [out_reader, err_reader].into_iter().flatten().collect(),
            drain_limit,
        );
        killed |= kill.load(Ordering::Relaxed);
        let hook = if code.is_some() {
            read_log_tail(&log_path, 64 * 1024)
                .map(|log| crate::crash::ShutdownHook::from_log(&log))
                .unwrap_or(crate::crash::ShutdownHook::NotInstalled)
        } else {
            crate::crash::ShutdownHook::NotInstalled
        };
        if let Some(c) = code {
            let summary = ended_line(
                runtime.as_millis(),
                c,
                game_pid,
                &launch_id,
                hook,
                watcher_window.load(Ordering::Relaxed),
            );
            log::info!("{summary} (game folder {})", game_dir.display());
            writeln!(log.lock().unwrap(), "{summary}").ok();
            on_event(GameEvent::Output(vec![LogLine {
                level: super::logparse::Level::Info,
                text: summary,
            }]));
        }
        #[cfg(windows)]
        if let Some(code) = code.filter(|&c| c != 0 && !killed) {
            let fresh = |dir: &std::path::Path, prefix: &str| {
                std::fs::read_dir(dir)
                    .ok()
                    .into_iter()
                    .flatten()
                    .flatten()
                    .any(|e| {
                        e.file_name().to_string_lossy().starts_with(prefix)
                            && e.metadata()
                                .and_then(|m| m.modified())
                                .is_ok_and(|t| t >= launched_at)
                    })
            };
            let crash_files =
                fresh(&game_dir, "hs_err_pid") || fresh(&game_dir.join("crash-reports"), "crash-");
            if crate::native_crash::should_collect(code, hook, killed, crash_files) {
                // Finish on the watcher before Exited triggers the UI's diagnosis.
                let evidence = crate::native_crash::collect(
                    child.id(),
                    &exe,
                    launched_at,
                    exited_at,
                    &game_dir.join("mods"),
                );
                writeln!(log.lock().unwrap(), "{evidence}").ok();
                on_event(GameEvent::Output(vec![LogLine {
                    level: super::logparse::Level::Info,
                    text: evidence,
                }]));
            }
        }
        let missing_dll = cfg!(windows) && code == Some(super::exit_diagnostics::DLL_NOT_FOUND);
        if !killed
            && !missing_dll
            && code.is_some_and(|c| c != 0)
            && runtime < Duration::from_secs(5)
        {
            let probe = runtime_probe_diagnostic(&exe);
            writeln!(log.lock().unwrap(), "{probe}").ok();
            on_event(GameEvent::Output(vec![LogLine {
                level: super::logparse::Level::Info,
                text: probe,
            }]));
        }
        if !killed && code.is_some_and(|c| c != 0) {
            super::startup_cache::drop_pack(&game_dir);
            super::aot_cache::drop_after_fatal_error(&game_dir, launched_at);
            if let Some(runtime) = &managed_runtime
                && let Some(line) =
                    runtime_repair::mark_after_crash(runtime, &log_path, &game_dir, launched_at)
            {
                let evidence = format!("[Arctic diagnostics] Java runtime failure: {line}");
                writeln!(log.lock().unwrap(), "{evidence}").ok();
                on_event(GameEvent::Output(vec![LogLine {
                    level: super::logparse::Level::Error,
                    text: evidence,
                }]));
            }
        }
        super::instance_probe::clear(&game_dir, &launch_id);
        if let Some(file) = argfile {
            // It holds the access token: gone with the game.
            let _ = std::fs::remove_file(file);
        }
        // Keep startup output and diagnostic markers even after the UI's ring buffer rolls over.
        if let Ok(file) = File::open(&log_path) {
            let mut evidence = String::new();
            let mut initial = 0;
            for line in BufReader::new(file)
                .lines()
                .map_while(std::result::Result::ok)
            {
                let keep = line.contains("[Arctic diagnostics]")
                    || line.contains("pack metadata")
                    || line.contains("Missing metadata in pack")
                    || line.contains("MalformedJsonException") && line.contains("$.pack");
                if initial < 2048 || keep {
                    initial += line.len();
                    if evidence.len() < 64 * 1024 {
                        evidence.push_str(&line);
                        evidence.push('\n');
                    }
                }
            }
            let _ = std::fs::write(game_dir.join("arctic-launch-diagnostics.txt"), &evidence);
            on_event(GameEvent::Output(vec![LogLine {
                level: super::logparse::Level::Info,
                text: evidence,
            }]));
        }
        let mut diagnostics = ExitDiagnostics::default();
        if !killed && code.is_some_and(|c| c != 0) {
            diagnostics.output = std::mem::take(&mut *output.lock().unwrap());
            #[cfg(windows)]
            if missing_dll {
                diagnostics.check_dlls(&source, &exe, |path| {
                    let mut probe = Command::new(path);
                    probe
                        .current_dir(&game_dir)
                        .envs(crate::gpu_preference::env(high_performance_gpu));
                    probe
                });
            }
        }
        on_event(GameEvent::Exited {
            code,
            killed,
            played: runtime,
            ended_at: exited_at,
            diagnostics,
        });
    });
    Ok(handle)
}

/// Descendants may inherit pipes: EOF is not guaranteed when the game exits.
fn read_log_tail(path: &Path, max_bytes: u64) -> io::Result<String> {
    let mut file = File::open(path)?;
    let len = file.metadata()?.len();
    if len > max_bytes {
        file.seek(std::io::SeekFrom::Start(len - max_bytes))?;
    }
    let mut buf = Vec::with_capacity(len.min(max_bytes) as usize);
    file.read_to_end(&mut buf)?;
    Ok(String::from_utf8_lossy(&buf).into_owned())
}

#[cfg(test)]
fn drain_readers(readers: Vec<std::thread::JoinHandle<()>>) {
    drain_readers_for(readers, Duration::from_secs(2));
}

fn drain_readers_for(readers: Vec<std::thread::JoinHandle<()>>, timeout: Duration) {
    let deadline = std::time::Instant::now() + timeout;
    while readers.iter().any(|reader| !reader.is_finished()) && std::time::Instant::now() < deadline
    {
        std::thread::sleep(Duration::from_millis(10));
    }
    for reader in readers {
        if reader.is_finished() {
            let _ = reader.join();
        }
        // Dropping an unfinished handle detaches it; exit reporting must proceed.
    }
}

/// Bounded and invisible: same executable, no game or account arguments.
fn runtime_probe(exe: &Path) -> io::Result<Option<(ExitStatus, String)>> {
    // The same path the game was started with: a probe through the plain path fails (exit code 2) on a PC
    // where only the mirrored runtime works, and says nothing about the game.
    runtime_probe_command(Command::new(ansi_exe(exe).map_err(io::Error::other)?.0))
}

pub(super) fn runtime_probe_command(mut cmd: Command) -> io::Result<Option<(ExitStatus, String)>> {
    // A wrapper can leave a child holding stdout or stderr open. A file lets us
    // read the completed probe's output without waiting for that child.
    let mut output = tempfile::tempfile()?;
    cmd.arg("-version")
        .stdin(Stdio::null())
        .stdout(output.try_clone()?)
        .stderr(output.try_clone()?);
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(0x0800_0000);
    }
    let mut probe = cmd.spawn()?;
    let deadline = std::time::Instant::now() + Duration::from_secs(3);
    loop {
        if let Some(status) = probe.try_wait()? {
            output.rewind()?;
            let mut bytes = Vec::new();
            output.take(8 * 1024).read_to_end(&mut bytes)?;
            return Ok(Some((status, String::from_utf8_lossy(&bytes).into_owned())));
        }
        if std::time::Instant::now() >= deadline {
            let _ = probe.kill();
            let _ = probe.wait();
            return Ok(None);
        }
        std::thread::sleep(Duration::from_millis(50));
    }
}

const RUNTIME_PROBE_PREFIX: &str = "[Arctic diagnostics] same-runtime java -version: ";

fn runtime_probe_diagnostic(exe: &Path) -> String {
    let result = match runtime_probe(exe) {
        Ok(Some((status, output))) => {
            // The scrubber can mistake a four-part Java version for an IP address.
            let major = status
                .success()
                .then(|| parse_java_major_version(&output))
                .flatten()
                .map_or_else(String::new, |major| format!("Java {major}; "));
            format!(
                "{major}status={status}; {}",
                crate::crash::scrubbed_tail(&output, 2048).replace('\n', " | ")
            )
        }
        Ok(None) => "timed out after 3 s".into(),
        Err(e) => format!("failed: {e}"),
    };
    format!("{RUNTIME_PROBE_PREFIX}{result}")
}

pub(crate) fn diagnosed_runtime_major(line: &str) -> Option<u32> {
    let (status, output) = line.strip_prefix(RUNTIME_PROBE_PREFIX)?.split_once("; ")?;
    status
        .strip_prefix("Java ")
        .and_then(|major| major.parse().ok())
        .or_else(|| output.split(" | ").find_map(parse_java_major_version))
}

pub(crate) fn runtime_major_version(exe: &Path) -> Option<u32> {
    let (status, output) = runtime_probe(exe).ok()??;
    if !status.success() {
        return None;
    }
    parse_java_major_version(&output)
}

fn parse_java_major_version(output: &str) -> Option<u32> {
    output.lines().find_map(|line| {
        let line = line.trim_start();
        let (version, _) = line
            .strip_prefix("openjdk version \"")
            .or_else(|| line.strip_prefix("java version \""))?
            .split_once('"')?;
        let version = version.strip_prefix("1.").unwrap_or(version);
        version.split(['.', '-', '+']).next()?.parse().ok()
    })
}

/// The game's exit code; a game the system stopped with a signal (Linux, macOS) counts as 128 plus the
/// signal, like a shell reports it: 137 is the system killing it for running out of memory.
fn exit_code(status: &std::process::ExitStatus) -> Option<i32> {
    if let Some(code) = status.code() {
        return Some(code);
    }
    #[cfg(unix)]
    {
        use std::os::unix::process::ExitStatusExt;
        if let Some(signal) = status.signal() {
            log::warn!(
                "the game was stopped by signal {signal}{}",
                if signal == 9 {
                    " (the system killed it, usually because it ran out of memory)"
                } else {
                    ""
                }
            );
            return Some(128 + signal);
        }
    }
    None
}

/// Start the game fully detached from this process: output goes straight
/// to `plan.log_file` (no pipes), so the game keeps running and logging
/// after a short-lived caller (e.g. the CLI) exits. Returns the pid.
pub fn spawn_detached(plan: &LaunchPlan) -> Result<u32> {
    log::info!("launching (detached): {}", plan.redacted_command());
    let (cwd, canonical_cwd) = validated_game_cwd(&plan.game_dir)?;
    let runtime_lock = lock_launch_runtime(plan)?;
    // A refusal for the Java path comes before the log is rotated and created.
    let (exe, versions) = game_exe(plan)?;
    let (run, mut exe_rewrites) = ansi_exe(&exe)?;
    if run != exe {
        crate::gpu_preference::apply(&run, plan.high_performance_gpu);
    }
    let (run_cwd, cwd_rewrites) = ansi_cwd(&cwd, &ansi_paths::Native);
    exe_rewrites.merge(&cwd_rewrites);
    if let Some(parent) = plan.log_file.parent() {
        std::fs::create_dir_all(parent).at(parent)?;
    }
    rotate_game_log(&plan.log_file);
    let mut log = File::create(&plan.log_file).at(&plan.log_file)?;
    if plan.managed_runtime.is_some() {
        let id = uuid::Uuid::new_v4();
        let at = std::time::UNIX_EPOCH
            .elapsed()
            .unwrap_or_default()
            .as_millis();
        writeln!(log, "{}{id} {at}", runtime_repair::DETACHED).at(&plan.log_file)?;
    }
    writeln!(log, "{versions}").at(&plan.log_file)?;
    // LWJGL 2 on Linux: record what xrandr says (bounded by a 2 s timeout) for crash diagnosis.
    if let Some(probe) = super::display_probe::line_for(&plan.args) {
        log::info!("{probe}");
        writeln!(log, "{probe}").at(&plan.log_file)?;
    }
    let log_err = log.try_clone().at(&plan.log_file)?;
    let launch_id = super::instance_probe::new_launch_id();
    let (args, argfile, mut ansi) = command_line(plan, &run_cwd, &launch_id, &ansi_paths::Native)?;
    ansi.merge(&exe_rewrites);
    let temp = ansi_temp(&ansi_paths::Native);
    for line in path_lines(&ansi, &exe, &cwd, &plan.args, temp.as_ref()) {
        writeln!(log, "{line}").at(&plan.log_file)?;
    }
    let other_instance = super::instance_probe::running_on(&plan.game_dir);
    let start = |exe: &Path| {
        // The same resolved path for the log line and the process (the fallback Java is resolved on its own).
        let (run, _) = ansi_exe(exe).map_err(io::Error::other)?;
        writeln!(
            &log,
            "{}",
            game_cwd_diagnostics(&cwd, &canonical_cwd, exe, &run, &run_cwd)
        )?;
        Command::new(&run)
            .args(&args)
            .envs(crate::gpu_preference::env(plan.high_performance_gpu))
            .envs(temp.iter().flat_map(TempFolder::env))
            .current_dir(&run_cwd)
            .stdin(Stdio::null())
            .stdout(log.try_clone()?)
            .stderr(log_err.try_clone()?)
            .spawn()
    };
    let spawned = start(&exe).or_else(|e| {
        if exe == plan.java {
            return Err(e);
        }
        // The branded copy would not start: run the runtime's own Java.
        log::warn!(
            "{} did not start ({e}); using {}",
            exe.display(),
            plan.java.display()
        );
        start(&plan.java)
    });
    drop(runtime_lock);
    if let Ok(child) = &spawned {
        super::instance_probe::record(&plan.game_dir, child.id(), &launch_id);
        let ids = launch_ids_line(&launch_id, child.id(), &plan.args, other_instance.as_ref());
        if let Some(other) = &other_instance {
            log::warn!(
                "game pid {} (launch {launch_id}) started while game pid {} (launch {}) was still running on {}",
                child.id(),
                other.pid,
                other.launch,
                plan.game_dir.display()
            );
        }
        writeln!(log, "{ids}").ok();
        // Grant foreground permission before waiting for Java to read its argument file.
        super::game_window::on_spawn(child.id(), plan.maximize_window);
    }
    if let Some(file) = &argfile {
        // Java reads it while it starts. It holds the access token, so it does not stay (the caller may
        // exit before the game does, so nothing waits for the game itself).
        if spawned.is_ok() {
            std::thread::sleep(ARGFILE_READ_TIME);
        }
        let _ = std::fs::remove_file(file);
    }
    let child = spawned.at(&plan.java)?;
    Ok(child.id())
}

/// End process `pid` (and, on Windows, what it started).
pub fn terminate(pid: u32) {
    let mut cmd = if cfg!(windows) {
        let mut c = Command::new("taskkill");
        c.args(["/PID", &pid.to_string(), "/T", "/F"]);
        c
    } else {
        let mut c = Command::new("kill");
        c.arg(pid.to_string());
        c
    };
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        // CREATE_NO_WINDOW: no console flashing up.
        cmd.creation_flags(0x0800_0000);
    }
    if let Err(e) = cmd
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status()
    {
        log::warn!("couldn't end the game ({pid}): {e}");
    }
}

/// What the game's process is called on Windows and macOS.
const CLIENT_PROCESS: &str = if cfg!(windows) {
    "Arctic Client.exe"
} else {
    "arctic-client"
};

/// Discord marks any `javaw.exe` (macOS: `java`) running Minecraft as
/// "Playing Minecraft", which buries the launcher's own presence. A copy of
/// the Java launcher under the client's name, next to the original (it finds
/// the rest of Java from its own folder), keeps that from happening and
/// shows "Arctic Client" in Task Manager. Falls back to `java` on any error
/// (a read-only Java folder, say).
/// The executable the game runs as, set to the graphics card the player wants.
/// CreateProcess refuses a command line over 32 767 characters; stay below it with room for the program.
const MAX_COMMAND_CHARS: usize = 30_000;
/// How long a detached start gives Java to read its argument file before it is deleted.
const ARGFILE_READ_TIME: Duration = Duration::from_secs(5);

/// The arguments to start Java with, and the `@argfile` that holds them when the command line would be too
/// long for Windows (a Forge or NeoForge classpath of 100+ libraries under a long data folder). Java 9+ reads
/// `@file`; Java 8 can't, and gets a message about moving the data folder instead of an obscure spawn error.
/// The ids and launch-time signals: which game this is, its heap, and whether another game was
/// still running on the same directory. No account data.
fn launch_ids_line(
    launch_id: &str,
    pid: u32,
    args: &[String],
    other: Option<&super::instance_probe::OtherInstance>,
) -> String {
    let heap = args
        .iter()
        .rev()
        .find_map(|a| a.strip_prefix("-Xmx"))
        .map_or_else(
            || "JVM default".to_owned(),
            |size| match super::args::heap_size_mb(size) {
                Some(mb) => format!("{mb} MB"),
                None => size.to_owned(),
            },
        );
    let other = other.map_or_else(
        || "none".to_owned(),
        |o| format!("pid {} (launch {})", o.pid, o.launch),
    );
    format!(
        "[Arctic diagnostics] launch id={launch_id} pid={pid} heap={}; other game instance on this directory: {other}",
        heap.replace(' ', "_")
    )
}

/// The exit summary, tagged with the game pid and launch id and the shutdown-hook verdict.
fn ended_line(
    ms: u128,
    code: i32,
    pid: u32,
    launch_id: &str,
    hook: crate::crash::ShutdownHook,
    window_opened: bool,
) -> String {
    format!(
        "[Arctic diagnostics] process ended after {ms} ms; exit code {}; pid={pid} launch={launch_id}; shutdown hook: {}; window {}",
        crate::crash::exit_description(code),
        hook.describe(),
        if window_opened {
            "opened"
        } else {
            "not opened"
        }
    )
}

/// `exe` as Java can find its own runtime from it (see [`ansi_paths`]), or a refusal.
pub(crate) fn ansi_exe(exe: &Path) -> Result<(PathBuf, ansi_paths::Rewrites)> {
    ansi_exe_in(exe, &ansi_paths::Native)
}

fn ansi_exe_in(
    exe: &Path,
    env: &dyn ansi_paths::AnsiPaths,
) -> Result<(PathBuf, ansi_paths::Rewrites)> {
    let (path, rewrites) = ansi_paths::rewrite_exe(&exe.to_string_lossy(), env)?;
    let path = if rewrites.is_empty() {
        exe.to_path_buf()
    } else {
        PathBuf::from(path)
    };
    Ok((path, rewrites))
}

/// The folder to start Java in (see [`ansi_paths::rewrite_dir`]): the same folder, through a junction when
/// its own path is non-ANSI.
fn ansi_cwd(cwd: &Path, env: &dyn ansi_paths::AnsiPaths) -> (PathBuf, ansi_paths::Rewrites) {
    let (path, rewrites) = ansi_paths::rewrite_dir(&cwd.to_string_lossy(), env);
    if path == cwd.to_string_lossy() {
        (cwd.to_path_buf(), rewrites)
    } else {
        (PathBuf::from(path), rewrites)
    }
}

/// The game's own folder for temporary files (see [`ansi_paths::temp_folder`]), on a PC that needs one.
enum TempFolder {
    Ready(String),
    Failed,
}

impl TempFolder {
    fn env(&self) -> Vec<(&'static str, String)> {
        match self {
            Self::Ready(dir) => vec![("TMP", dir.clone()), ("TEMP", dir.clone())],
            Self::Failed => Vec::new(),
        }
    }
}

/// `None` when the usual temp folder is fine.
fn ansi_temp(env: &dyn ansi_paths::AnsiPaths) -> Option<TempFolder> {
    if !cfg!(windows) {
        return None;
    }
    let temp = std::env::temp_dir();
    let real = temp.canonicalize().unwrap_or_else(|_| temp.clone());
    let (temp, real) = (temp.to_string_lossy(), real.to_string_lossy());
    if ansi_paths::readable(env, &temp) && ansi_paths::readable(env, &real) {
        return None;
    }
    Some(ansi_paths::temp_folder(&temp, &real, env).map_or(TempFolder::Failed, TempFolder::Ready))
}

/// The log lines about non-ANSI paths: what was rewritten, or that a non-ASCII path needed nothing.
fn path_lines(
    ansi: &ansi_paths::Rewrites,
    exe: &Path,
    cwd: &Path,
    args: &[String],
    temp: Option<&TempFolder>,
) -> Vec<String> {
    let mut lines = Vec::new();
    let plain = exe.to_string_lossy().is_ascii()
        && cwd.to_string_lossy().is_ascii()
        && args.iter().all(|a| a.is_ascii());
    if !ansi.is_empty() {
        lines.push(ansi.log_line());
    } else if ansi.code_page != 0 && !plain {
        lines.push(format!(
            "[Arctic diagnostics] launch paths: ANSI code page {}; not all ASCII, but Java can read them: unchanged",
            ansi.code_page
        ));
    }
    if let Some(temp) = temp {
        lines.push(format!(
            "[Arctic diagnostics] temp folder: not readable for Java, {}",
            match temp {
                TempFolder::Ready(_) => "an ANSI-safe one is used",
                TempFolder::Failed => "and no ANSI-safe one could be made",
            }
        ));
    }
    if cfg!(windows)
        && let Ok(source) = crate::storage::root_source()
    {
        lines.push(format!(
            "[Arctic diagnostics] data folder: {}",
            source.kind()
        ));
    }
    lines
}

#[cfg(test)]
fn command_args(plan: &LaunchPlan, launch_id: &str) -> Result<(Vec<String>, Option<PathBuf>)> {
    command_line(plan, &plan.game_dir, launch_id, &ansi_paths::Native)
        .map(|(args, file, _)| (args, file))
}

/// [`command_args`] with the paths Java can't read (see [`ansi_paths`]) made readable, and a log line
/// saying so when any were.
fn command_line(
    plan: &LaunchPlan,
    cwd: &Path,
    launch_id: &str,
    env: &dyn ansi_paths::AnsiPaths,
) -> Result<(Vec<String>, Option<PathBuf>, ansi_paths::Rewrites)> {
    // Portal instances run with home as cwd; keep diagnostics in the instance.
    let dir = std::path::absolute(&plan.game_dir).at(&plan.game_dir)?;
    let mut args = vec![
        format!(
            "-Darctic.diagnostics.hangFile={}",
            dir.join("arctic-hang.txt").display()
        ),
        format!("-Darctic.launch.id={launch_id}"),
    ];
    if !plan.args.iter().any(|a| a.starts_with("-XX:ErrorFile=")) {
        args.push(format!(
            "-XX:ErrorFile={}",
            dir.join("hs_err_pid%p.log").display()
        ));
    }
    args.extend_from_slice(&plan.args);
    // Relative paths are resolved by Java against the directory it is started in: the very `cwd` passed to
    // `current_dir` (not the game folder, which differs when the game starts in the home folder).
    let base_dir = std::path::absolute(cwd).at(cwd)?;
    let base = base_dir.to_string_lossy();
    // Before the argfile (it holds the access token) is written: a refusal leaves none behind.
    let (direct, mut rewrites) =
        ansi_paths::rewrite_args(&args, &base, env, ansi_paths::Use::Launch)?;
    let length =
        direct.iter().map(|a| a.chars().count() + 3).sum::<usize>() + plan.java.as_os_str().len();
    if !cfg!(windows) || length <= MAX_COMMAND_CHARS {
        return Ok((direct, None, rewrites));
    }
    if !java_reads_argfiles(&plan.java) {
        return Err(crate::Error::Other(format!(
            "The game's command line is {length} characters, more than Windows allows (32 767), and \
             this Java can't read it from a file. Move the data folder to a shorter path, like \
             C:\\ArcticData (Settings > Storage)."
        )));
    }
    let file = plan.log_file.with_extension("args");
    // Java reads the file's bytes in the ANSI code page: its text must be ASCII (or the code page UTF-8).
    let (in_file, file_rewrites) =
        ansi_paths::rewrite_args(&args, &base, env, ansi_paths::Use::ArgFile)?;
    // Only this pass is applied (the direct one is dropped), so its counts replace the earlier ones.
    rewrites = file_rewrites;
    let token = format!("@{}", file.display());
    let (token, token_rewrites) = ansi_paths::rewrite_args(
        std::slice::from_ref(&token),
        &base,
        env,
        ansi_paths::Use::Launch,
    )?;
    rewrites.merge(&token_rewrites);
    std::fs::write(&file, argfile_text(&in_file)).at(&file)?;
    log::info!(
        "command line of {length} characters: arguments passed in {}",
        file.display()
    );
    Ok((token, Some(file), rewrites))
}

/// One quoted argument per line; inside quotes a backslash starts an escape, so paths need theirs doubled.
fn argfile_text(args: &[String]) -> String {
    let mut text = String::new();
    for arg in args {
        text.push('"');
        for c in arg.chars() {
            match c {
                '\\' => text.push_str("\\\\"),
                '"' => text.push_str("\\\""),
                '\n' => text.push_str("\\n"),
                '\r' => text.push_str("\\r"),
                c => text.push(c),
            }
        }
        text.push_str("\"\n");
    }
    text
}

/// Whether the Java at `java` (`<runtime>/bin/java`) is version 9 or newer, from the runtime's `release` file.
fn java_reads_argfiles(java: &Path) -> bool {
    read_release(java)
        .and_then(|release| java_major(&release))
        .is_some_and(|major| major >= 9)
}

/// The major version in a runtime's `release` file (`JAVA_VERSION="1.8.0_402"` is 8, `"17.0.9"` is 17).
fn java_major(release: &str) -> Option<u32> {
    let version = java_version(release)?;
    let mut parts = version.split(['.', '-', '+', '_']);
    let first: u32 = parts.next()?.parse().ok()?;
    if first == 1 {
        parts.next()?.parse().ok()
    } else {
        Some(first)
    }
}

fn java_version(release: &str) -> Option<&str> {
    release.lines().find_map(|line| {
        line.strip_prefix("JAVA_VERSION=")
            .map(|v| v.trim().trim_matches('"'))
    })
}

fn read_release(java: &Path) -> Option<String> {
    let release = java.parent()?.parent()?.join("release");
    java::file_metadata(&release).ok()??;
    std::fs::read_to_string(release).ok()
}

#[cfg(all(test, any(windows, target_os = "linux")))]
fn release_version(java: &Path) -> String {
    read_release(java)
        .and_then(|release| java_version(&release).map(str::to_owned))
        .unwrap_or_else(|| "unknown".into())
}

/// Minecraft gets its folders as absolute arguments. On a document-portal mount, Java can still
/// fail to resolve its own working directory, so start it in the home folder when available.
fn validated_game_cwd(game_dir: &Path) -> Result<(PathBuf, PathBuf)> {
    let canonical = listable_canonical_dir(game_dir)?;
    if is_document_portal_path(game_dir) || is_document_portal_path(&canonical) {
        let home = std::env::var_os("HOME").map(PathBuf::from);
        if let Some(home) = home.filter(|h| h.is_dir()) {
            let canonical_home = listable_canonical_dir(&home)?;
            log::warn!(
                "{} is a document-portal folder; starting the game in {} so Java can read its working directory",
                game_dir.display(),
                home.display()
            );
            return Ok((home, canonical_home));
        }
    }
    Ok((game_dir.to_path_buf(), canonical))
}

fn listable_canonical_dir(path: &Path) -> Result<PathBuf> {
    let folder_error = |source| crate::Error::GameWorkingDirectory {
        path: path.to_path_buf(),
        source,
    };
    let canonical = path.canonicalize().map_err(folder_error)?;
    // A trailing "." also checks search permission on Unix, even for an empty directory.
    std::fs::read_dir(path.join("."))
        .and_then(|mut entries| entries.next().transpose())
        .map_err(folder_error)?;
    Ok(canonical)
}

fn game_cwd_diagnostics(
    cwd: &Path,
    canonical: &Path,
    exe: &Path,
    run: &Path,
    run_cwd: &Path,
) -> String {
    let major = exe
        .canonicalize()
        .ok()
        .as_deref()
        .and_then(read_release)
        .or_else(|| read_release(exe))
        .and_then(|release| java_major(&release))
        .map_or_else(|| "unknown".to_owned(), |major| major.to_string());
    // `started as` is the path Java really got (it differs from `exe` when that is not ANSI-safe); it
    // comes before `Java major` because the major-version line is matched to its end.
    let started = if run == exe {
        String::new()
    } else {
        format!("; started as={}", run.display())
    };
    let started_in = if run_cwd == cwd {
        String::new()
    } else {
        format!("; started in={}", run_cwd.display())
    };
    format!(
        "[Arctic diagnostics] cwd={}; canonical cwd={}; Java executable={}{started}{started_in}; Java major={major}",
        cwd.display(),
        canonical.display(),
        exe.display()
    )
    .replace(['\r', '\n'], " ")
}

fn lock_launch_runtime(plan: &LaunchPlan) -> Result<Option<File>> {
    plan.managed_runtime
        .as_deref()
        .map(|runtime| {
            let lock = java::lock_runtime(runtime)?;
            java::check_runtime_ready(runtime)?;
            Ok(lock)
        })
        .transpose()
}

fn game_exe(plan: &LaunchPlan) -> Result<(PathBuf, String)> {
    // A runtime whose files are of two builds can't start Java: it is queued for reinstalling
    // (once for these files) and this launch stops, so the next one runs on a whole runtime.
    if let Some(runtime) = &plan.managed_runtime
        && let super::runtime_identity::Source::Damaged(reason) =
            super::runtime_identity::check_source(runtime, &plan.java, || {
                java::request_repair_locked(runtime, &uuid::Uuid::new_v4().to_string())
            })
    {
        #[cfg(windows)]
        super::named_runtime::invalidate(runtime);
        return Err(crate::Error::Other(format!(
            "The Java runtime is damaged (mixed versions: {reason}). Arctic will reinstall it: press Play again."
        )));
    }
    let chosen = choose_game_exe(plan);
    crate::gpu_preference::apply(&chosen.exe, plan.high_performance_gpu);
    let source = super::runtime_identity::Identity::of_java(&plan.java);
    let used = super::runtime_identity::Identity::of_java(&chosen.exe);
    let versions = format!(
        "[Arctic diagnostics] runtime release: managed={}; source JAVA_VERSION={}; source JAVA_RUNTIME_VERSION={}; named JAVA_VERSION={}; named JAVA_RUNTIME_VERSION={}; named rebuilt={}; rebuild reason={}; java executable={}; source build: {}; used build: {}",
        plan.managed_runtime.is_some(),
        source.version(),
        source.runtime_version(),
        chosen.version(&used),
        chosen.runtime_version(&used),
        chosen.rebuilt.is_some(),
        chosen.rebuilt.as_deref().unwrap_or("none"),
        chosen.exe.display(),
        source.summary(),
        used.summary(),
    )
    .replace(['\r', '\n'], " ");
    log::info!("{versions}");
    Ok((chosen.exe, versions))
}

/// The executable the game starts with, and what is known of how it was prepared.
struct ChosenExe {
    exe: PathBuf,
    /// Why the named copy was rebuilt for this launch, `None` if it was not.
    rebuilt: Option<String>,
    /// The named copy was wanted but could not be used.
    unavailable: bool,
    /// Whether `exe` belongs to a named copy (rather than the runtime itself).
    named: bool,
}

impl ChosenExe {
    fn version(&self, used: &super::runtime_identity::Identity) -> String {
        if self.unavailable {
            "unavailable".into()
        } else if self.named {
            used.version()
        } else {
            "none".into()
        }
    }

    fn runtime_version(&self, used: &super::runtime_identity::Identity) -> String {
        if self.unavailable {
            "unavailable".into()
        } else if self.named {
            used.runtime_version()
        } else {
            "none".into()
        }
    }
}

fn choose_game_exe(plan: &LaunchPlan) -> ChosenExe {
    #[cfg(windows)]
    if let Some(runtime) = &plan.managed_runtime {
        let started = std::time::Instant::now();
        return match super::named_runtime::prepare(runtime, &plan.java) {
            Ok((exe, rebuilt)) => {
                log::info!(
                    "[startup] named Java runtime {} in {} ms",
                    if rebuilt.is_some() {
                        "rebuilt"
                    } else {
                        "checked"
                    },
                    started.elapsed().as_millis()
                );
                ChosenExe {
                    exe,
                    rebuilt,
                    unavailable: false,
                    named: true,
                }
            }
            Err(e) => {
                // The previous copy stays as it was (it may be locked by a running game, which is
                // why it can't be replaced) and is tried again next launch.
                log::warn!(
                    "named copy of the Java runtime unavailable, using {} (will retry next launch): {e}",
                    plan.java.display()
                );
                ChosenExe {
                    exe: plan.java.clone(),
                    rebuilt: None,
                    unavailable: true,
                    named: false,
                }
            }
        };
    }
    ChosenExe {
        exe: branded_java(&plan.java),
        rebuilt: None,
        unavailable: false,
        named: false,
    }
}

fn branded_java(java: &Path) -> PathBuf {
    let is_java = java
        .file_name()
        .and_then(|n| n.to_str())
        .is_some_and(|n| matches!(n, "javaw.exe" | "java"));
    // On Windows we keep the executable named `javaw.exe` (via `named_runtime` + `arctic-javaw`)
    // so Discord's Minecraft game detection and playtime tracking continue working.
    if !is_java || !cfg!(target_os = "macos") {
        return java.to_path_buf();
    }
    let copy = java.with_file_name(CLIENT_PROCESS);
    let refresh = || -> std::io::Result<()> {
        let bin = java.parent().unwrap();
        java::require_directory(bin)?;
        let source = java::file_metadata(java)?.ok_or(std::io::ErrorKind::NotFound)?;
        if java::file_metadata(&copy)?.is_some_and(|dest| {
            source.len() == dest.len() && source.modified().ok() <= dest.modified().ok()
        }) {
            return Ok(());
        }
        let staged = tempfile::NamedTempFile::new_in(bin)?;
        std::fs::copy(java, staged.path())?;
        staged.persist(&copy).map_err(|e| e.error)?;
        Ok(())
    };
    match refresh() {
        Ok(()) => copy,
        Err(e) => {
            log::info!("running the game as {}: {e}", java.display());
            java.to_path_buf()
        }
    }
}

/// What the output readers of both streams have seen so far.
#[derive(Clone, Copy)]
struct Seen<'a> {
    window: &'a AtomicBool,
    /// The Arctic Client said the game is ready.
    ready: &'a AtomicBool,
}

/// Copy a child stream into the log line by line, firing `WindowReady` the
/// first time a marker shows up (on either stream). `secrets` never reach
/// the log or the launcher (1.8 prints its session token, for one).
fn tee_output(
    stream: Box<dyn Read + Send>,
    output: (&Mutex<ChildOutput>, &str),
    log: &Mutex<File>,
    seen: Seen,
    secrets: &[String],
    on_event: &(dyn Fn(GameEvent) + Send + Sync),
) {
    let mut reader = BufReader::new(stream);
    let mut parser = LogParser::default();
    let mut line = Vec::new();
    loop {
        line.clear();
        match reader.read_until(b'\n', &mut line) {
            Ok(0) | Err(_) => {
                let rest = parser.finish();
                if !rest.is_empty() {
                    on_event(GameEvent::Output(rest));
                }
                return;
            }
            Ok(_) => {}
        }
        redact(&mut line, secrets);
        let text = String::from_utf8_lossy(&line);
        output.0.lock().unwrap().push(output.1, &text);
        if let Ok(mut file) = log.lock() {
            let _ = file.write_all(&line);
        }
        // `swap` makes the check-and-set atomic: stdout and stderr are read
        // by separate threads and must not both fire.
        if is_window_marker(&line) && !seen.window.swap(true, Ordering::Relaxed) {
            on_event(GameEvent::WindowReady);
        }
        if text.contains(priority::READY_MARKER) {
            seen.ready.store(true, Ordering::Relaxed);
        }
        let parsed = parser.feed(&text);
        if !parsed.is_empty() {
            on_event(GameEvent::Output(parsed));
        }
    }
}

/// Replace every secret in `line` with `<redacted>`.
fn redact(line: &mut Vec<u8>, secrets: &[String]) {
    for secret in secrets.iter().map(String::as_bytes) {
        while let Some(at) = line.windows(secret.len()).position(|w| w == secret) {
            line.splice(at..at + secret.len(), b"<redacted>".iter().copied());
        }
    }
}

fn is_window_marker(line: &[u8]) -> bool {
    let text = String::from_utf8_lossy(line);
    WINDOW_MARKERS.iter().any(|m| text.contains(m))
}

#[cfg(test)]
mod tests {
    #[test]
    fn exit_and_launch_lines_carry_ids_heap_and_other_instance() {
        use crate::crash::ShutdownHook;
        let other = super::super::instance_probe::OtherInstance {
            pid: 99,
            launch: "old-1".into(),
        };
        let ids = launch_ids_line(
            "new-2",
            100,
            &[
                "-Xms256M".into(),
                "-Xmx512M".into(),
                "--accessToken=SECRET".into(),
            ],
            Some(&other),
        );
        assert!(ids.contains("launch id=new-2 pid=100 heap=512_MB"), "{ids}");
        assert!(ids.contains("other game instance on this directory: pid 99 (launch old-1)"));
        assert!(!ids.contains("SECRET"));
        assert!(launch_ids_line("a", 1, &[], None).contains("directory: none"));
        let ended = ended_line(8000, 77, 100, "new-2", ShutdownHook::DidNotRun, false);
        assert!(ended.contains("exit code 77"), "{ended}");
        assert!(ended.contains("pid=100 launch=new-2"));
        assert!(ended.contains("shutdown hook: did not run"));
        assert!(ended.contains("window not opened"));
        let ran = ended_line(8000, 0, 100, "new-2", ShutdownHook::Ran, true);
        assert!(ran.contains("shutdown hook: ran;") && ran.contains("window opened"));
    }

    #[test]
    fn parses_java_major_versions() {
        use super::parse_java_major_version;

        for (output, major) in [
            (r#"openjdk version "1.8.0_452""#, 8),
            (r#"java version "1.8.0_452""#, 8),
            (r#"openjdk version "11.0.26""#, 11),
            (r#"openjdk version "17.0.15""#, 17),
            (r#"openjdk version "21.0.7" 2025-04-15 LTS"#, 21),
            (r#"openjdk version "25.0.1""#, 25),
            (r#"openjdk version "27-ea""#, 27),
        ] {
            assert_eq!(parse_java_major_version(output), Some(major));
        }
        assert_eq!(
            parse_java_major_version("wrapper warning\r\nopenjdk version \"21.0.7\"\r\n"),
            Some(21)
        );
        for output in [
            "",
            "Java(TM) Runtime Environment (build 21.0.7)",
            "openjdk version \"17",
        ] {
            assert_eq!(parse_java_major_version(output), None);
        }
    }

    #[cfg(unix)]
    #[test]
    fn runtime_version_requires_a_successful_probe() {
        use std::os::unix::fs::PermissionsExt;

        let dir = tempfile::tempdir().unwrap();
        let exe = dir.path().join("java");
        assert_eq!(super::runtime_major_version(&exe), None);
        for (exit, major) in [(0, Some(21)), (1, None)] {
            std::fs::write(
                &exe,
                format!(
                    "#!/bin/sh\nprintf '%s\\n' 'openjdk version \"21.0.7.1\"' >&2\nexit {exit}\n"
                ),
            )
            .unwrap();
            std::fs::set_permissions(&exe, std::fs::Permissions::from_mode(0o700)).unwrap();
            assert_eq!(super::runtime_major_version(&exe), major);
            if exit == 0 {
                let diagnostic = super::runtime_probe_diagnostic(&exe);
                assert!(diagnostic.contains("openjdk version \"<ip>\""));
                assert_eq!(super::diagnosed_runtime_major(&diagnostic), major);
            }
        }
    }

    #[cfg(unix)]
    fn test_process(
        script: &str,
    ) -> (
        tempfile::TempDir,
        GameHandle,
        std::sync::mpsc::Receiver<GameEvent>,
    ) {
        use std::os::unix::fs::PermissionsExt;

        let dir = tempfile::tempdir().unwrap();
        let exe = dir.path().join("test-game");
        std::fs::write(&exe, format!("#!/bin/sh\n{script}\n")).unwrap();
        std::fs::set_permissions(&exe, std::fs::Permissions::from_mode(0o700)).unwrap();
        let plan = LaunchPlan {
            java: exe,
            args: Vec::new(),
            game_dir: dir.path().into(),
            log_file: dir.path().join("game.log"),
            high_performance_gpu: false,
            mesa_dir: None,
            maximize_window: false,
            managed_runtime: None,
            custom_max_heap: false,
            shaders_switched_on: false,
            secrets: Vec::new(),
        };
        let (tx, rx) = std::sync::mpsc::channel();
        let game = spawn(&plan, move |event| {
            let _ = tx.send(event);
        })
        .unwrap();
        (dir, game, rx)
    }

    #[cfg(unix)]
    fn process_exit(rx: &std::sync::mpsc::Receiver<GameEvent>) -> (Option<i32>, bool) {
        let deadline = std::time::Instant::now() + Duration::from_secs(10);
        loop {
            if let GameEvent::Exited { code, killed, .. } = rx
                .recv_timeout(deadline.saturating_duration_since(std::time::Instant::now()))
                .expect("the watcher must report an exit")
            {
                return (code, killed);
            }
        }
    }

    #[cfg(unix)]
    #[test]
    fn crash_report_includes_output_from_both_child_pipes() {
        use crate::crash::{Report, ReportRun};

        let (_dir, _game, rx) = test_process(
            "printf 'first line\\n\\nsecond line\\n'; printf 'error one\\nerror two' >&2; exit 1",
        );
        let diagnostics = loop {
            if let GameEvent::Exited { diagnostics, .. } =
                rx.recv_timeout(Duration::from_secs(10)).unwrap()
            {
                break diagnostics;
            }
        };
        assert_eq!(diagnostics.output.count(), 5);
        let report = Report::build_with_run(
            "26.3",
            "",
            "",
            &["Launcher banner"],
            &[],
            None,
            ReportRun {
                diagnostics: Some(&diagnostics),
                ..Default::default()
            },
        );
        assert!(report.log.contains("---- child stdout/stderr ----"));
        for line in [
            "[stdout] first line",
            "[stdout] \n",
            "[stdout] second line",
            "[stderr] error one",
            "[stderr] error two",
        ] {
            assert!(
                report.log.contains(line),
                "{line:?} missing from {}",
                report.log
            );
        }
    }

    #[cfg(unix)]
    #[test]
    fn force_close_is_preserved_by_the_process_watcher() {
        let (dir, game, rx) = test_process("exec sleep 30");
        game.kill();
        let (code, killed) = process_exit(&rx);
        assert!(killed);
        assert_eq!(code, Some(137));
        let log = std::fs::read_to_string(dir.path().join("game.log")).unwrap();
        assert!(log.contains("launcher force-close requested"));
        assert!(!log.contains("same-runtime java -version"));
    }

    #[cfg(unix)]
    #[test]
    fn force_close_only_stops_the_requested_process() {
        let (_first_dir, first, first_rx) = test_process("exec sleep 30");
        let (_second_dir, second, second_rx) = test_process("exec sleep 30");
        assert_ne!(first.pid(), second.pid());
        first.kill();
        assert_eq!(process_exit(&first_rx), (Some(137), true));
        assert!(
            second_rx
                .try_iter()
                .all(|event| !matches!(event, GameEvent::Exited { .. }))
        );
        second.kill();
        assert_eq!(process_exit(&second_rx), (Some(137), true));
    }

    #[test]
    fn the_startup_diagnostics_line_names_the_path_java_was_started_as() {
        let (cwd, exe) = (Path::new("/g"), Path::new("/rt/bin/java"));
        let same = game_cwd_diagnostics(cwd, cwd, exe, exe, cwd);
        assert!(!same.contains("started as"), "{same}");
        let short = game_cwd_diagnostics(cwd, cwd, exe, Path::new("/short/bin/java"), cwd);
        assert!(
            short.contains("Java executable=/rt/bin/java; started as=/short/bin/java; Java major="),
            "{short}"
        );
        // The line keeps ending in the major version, which the crash report reads back.
        assert!(short.ends_with("Java major=unknown"), "{short}");
    }

    #[test]
    fn an_ansi_safe_java_path_is_started_as_it_is() {
        // The probe and the game take the path through the same function: unchanged where it is readable.
        let exe = Path::new("/rt/bin/java");
        let (path, rewrites) = ansi_exe(exe).unwrap();
        assert_eq!(path, exe);
        assert!(rewrites.is_empty());
        // No line about it on a system without an ANSI code page.
        #[cfg(not(windows))]
        assert!(path_lines(&rewrites, Path::new("/josé/java"), exe, &[], None).is_empty());
    }

    #[test]
    fn the_log_says_what_happened_to_non_ansi_paths() {
        let (exe, cwd) = (
            Path::new("C:\\j\\bin\\java.exe"),
            Path::new("C:\\Users\\José"),
        );
        let mut ansi = ansi_paths::Rewrites {
            code_page: 1252,
            ..Default::default()
        };
        let first = |ansi: &ansi_paths::Rewrites, cwd: &Path| {
            path_lines(ansi, exe, cwd, &[], None).into_iter().next()
        };
        let line = first(&ansi, cwd).unwrap();
        assert!(line.contains("ANSI code page 1252") && line.contains("unchanged"));
        assert!(!line.starts_with(ansi_paths::LOG_PREFIX) && !line.contains("José"));
        // A working directory that stayed non-ANSI is said too, not only what was rewritten.
        ansi.kept = 1;
        ansi.cwd = Some("no (kept)");
        let line = first(&ansi, cwd).unwrap();
        assert!(
            line.starts_with(ansi_paths::LOG_PREFIX) && line.contains("cwd rewritten=no (kept)")
        );
        for (temp, said) in [
            (
                TempFolder::Ready("C:\\t".into()),
                "an ANSI-safe one is used",
            ),
            (TempFolder::Failed, "no ANSI-safe one could be made"),
        ] {
            let lines = path_lines(&ansi, exe, cwd, &[], Some(&temp));
            assert!(lines[1].contains(said), "{lines:?}");
            assert_eq!(temp.env().is_empty(), matches!(temp, TempFolder::Failed));
        }
    }

    #[cfg(unix)]
    #[test]
    fn launcher_shutdown_is_also_a_requested_stop() {
        let (_dir, game, rx) = test_process("exec sleep 30");
        game.terminate();
        assert!(process_exit(&rx).1);
    }

    #[cfg(unix)]
    #[test]
    fn nonzero_exit_is_not_marked_as_a_requested_stop() {
        let (dir, _game, rx) = test_process("exit 1");
        assert_eq!(process_exit(&rx), (Some(1), false));
        let log = std::fs::read_to_string(dir.path().join("game.log")).unwrap();
        assert!(log.contains(&format!(
            "[Arctic diagnostics] cwd={}; canonical cwd={}; Java executable={}; Java major=unknown",
            dir.path().display(),
            dir.path().canonicalize().unwrap().display(),
            dir.path().join("test-game").display()
        )));
    }

    #[cfg(unix)]
    #[test]
    fn inherited_pipe_does_not_block_exit_drain() {
        let mut child = Command::new("sh")
            .args(["-c", "sleep 8 & exit 0"])
            .stdout(Stdio::piped())
            .spawn()
            .unwrap();
        let mut out = child.stdout.take().unwrap();
        let reader = std::thread::spawn(move || {
            let mut bytes = Vec::new();
            out.read_to_end(&mut bytes).unwrap();
        });
        child.wait().unwrap();
        let started = std::time::Instant::now();
        drain_readers(vec![reader]);
        assert!(started.elapsed() < Duration::from_secs(5));
    }

    #[test]
    fn hang_and_fatal_error_logs_stay_in_the_instance() {
        let game_dir = std::env::temp_dir().join("portal instance");
        let mut plan = LaunchPlan {
            java: PathBuf::from("java"),
            args: vec!["net.minecraft.client.Main".into()],
            game_dir: game_dir.clone(),
            log_file: game_dir.join("game.log"),
            high_performance_gpu: false,
            mesa_dir: None,
            maximize_window: false,
            managed_runtime: None,
            custom_max_heap: false,
            shaders_switched_on: false,
            secrets: Vec::new(),
        };
        let (args, file) = command_args(&plan, "test-launch").unwrap();
        assert!(file.is_none());
        assert_eq!(
            args[0],
            format!(
                "-Darctic.diagnostics.hangFile={}",
                game_dir.join("arctic-hang.txt").display()
            )
        );
        assert_eq!(args[1], "-Darctic.launch.id=test-launch");
        assert_eq!(
            args[2],
            format!(
                "-XX:ErrorFile={}",
                game_dir.join("hs_err_pid%p.log").display()
            )
        );
        assert_eq!(args[3], "net.minecraft.client.Main");

        plan.args
            .insert(0, "-XX:ErrorFile=custom file-%p.log".into());
        let (args, _) = command_args(&plan, "test-launch").unwrap();
        assert_eq!(
            &args[2..],
            [
                "-XX:ErrorFile=custom file-%p.log",
                "net.minecraft.client.Main"
            ]
        );
    }

    /// Windows-style paths on a code page that holds only ASCII, with no 8.3 names.
    struct AsciiOnly;

    impl ansi_paths::AnsiPaths for AsciiOnly {
        fn code_page(&self) -> u32 {
            1252
        }
        fn representable(&self, text: &str) -> bool {
            text.is_ascii()
        }
        fn short_path(&self, _: &str) -> Option<String> {
            None
        }
    }

    fn plain_plan(game_dir: &Path, args: Vec<String>) -> LaunchPlan {
        LaunchPlan {
            java: PathBuf::from("java"),
            args,
            game_dir: game_dir.to_path_buf(),
            log_file: game_dir.join("game.log"),
            high_performance_gpu: false,
            mesa_dir: None,
            maximize_window: false,
            managed_runtime: None,
            custom_max_heap: false,
            shaders_switched_on: false,
            secrets: Vec::new(),
        }
    }

    #[test]
    fn an_unreadable_path_stops_the_launch_before_any_argfile_exists() {
        let temp = tempfile::tempdir().unwrap();
        let plan = plain_plan(
            temp.path(),
            vec![
                "-cp".into(),
                "D:\\Games\u{1F339}\\lib\\a.jar".into(),
                "--accessToken".into(),
                "secret-token".into(),
            ],
        );
        let err = command_line(&plan, temp.path(), "test-launch", &AsciiOnly).unwrap_err();
        let text = err.to_string();
        assert!(text.contains("C:\\ArcticData"), "{text}");
        assert!(text.contains("Settings > Storage"), "{text}");
        assert!(!text.contains("Games"), "{text}");
        assert!(!temp.path().join("game.args").exists());
    }

    #[test]
    fn readable_launch_paths_are_not_rewritten() {
        let temp = tempfile::tempdir().unwrap();
        let plan = plain_plan(
            temp.path(),
            vec!["-cp".into(), "D:\\Games\\lib\\a.jar".into()],
        );
        let (args, file, rewrites) =
            command_line(&plan, temp.path(), "test-launch", &AsciiOnly).unwrap();
        assert!(file.is_none());
        assert!(rewrites.is_empty());
        assert_eq!(args[args.len() - 1], "D:\\Games\\lib\\a.jar");
    }

    #[test]
    fn a_path_under_the_game_folder_is_passed_relative_when_it_has_no_short_name() {
        let base = "C:\\Users\\Test\u{1F339}\\inst";
        let args = vec![format!("--assetsDir={base}\\assets")];
        let (out, rewrites) =
            ansi_paths::rewrite_args(&args, base, &AsciiOnly, ansi_paths::Use::Launch).unwrap();
        assert_eq!(out[0], "--assetsDir=assets");
        assert_eq!(rewrites.relative, 1);
    }

    /// Relative paths are measured from the directory Java is started in, not from the game folder.
    #[cfg(windows)]
    #[test]
    fn relative_paths_start_from_the_directory_java_runs_in() {
        // The unreadable character sits in a folder above both the game folder and the working
        // directory, so a path relative to the working directory no longer contains it.
        let temp = tempfile::tempdir().unwrap();
        let user = temp.path().join("TestUser\u{1F339}");
        let game = user.join("game");
        let home = user.join("home");
        std::fs::create_dir_all(game.join("assets")).unwrap();
        std::fs::create_dir_all(&home).unwrap();
        let assets = format!("{}\\assets", game.display());
        let plan = plain_plan(&game, vec![format!("--assetsDir={assets}")]);
        let (args, _, _) = command_line(&plan, &home, "test-launch", &AsciiOnly).unwrap();
        let last = args.last().unwrap();
        assert!(last.starts_with("--assetsDir=..\\"), "{last}");
        assert!(!last.contains('\u{1F339}'), "{last}");
    }

    /// [`ansi_paths::Native`] with its ANSI-safe folders under `root`, and without junctions or 8.3 names
    /// where a case takes them away.
    #[cfg(windows)]
    struct Pc {
        root: String,
        junctions: bool,
        short_names: bool,
    }

    #[cfg(windows)]
    impl ansi_paths::AnsiPaths for Pc {
        fn code_page(&self) -> u32 {
            ansi_paths::Native.code_page()
        }
        fn representable(&self, text: &str) -> bool {
            ansi_paths::Native.representable(text)
        }
        fn short_path(&self, path: &str) -> Option<String> {
            ansi_paths::Native
                .short_path(path)
                .filter(|_| self.short_names)
        }
        fn link_roots(&self) -> Vec<String> {
            vec![self.root.clone()]
        }
        fn ensure_folder(&self, path: &str) -> bool {
            ansi_paths::Native.ensure_folder(path)
        }
        fn link_state(&self, path: &str) -> ansi_paths::LinkState {
            ansi_paths::Native.link_state(path)
        }
        fn create_junction(&self, link: &str, target: &str) -> bool {
            self.junctions && ansi_paths::Native.create_junction(link, target)
        }
        fn remove_junction(&self, link: &str) -> bool {
            ansi_paths::Native.remove_junction(link)
        }
        fn is_dir(&self, path: &str) -> bool {
            ansi_paths::Native.is_dir(path)
        }
        fn is_file(&self, path: &str) -> bool {
            ansi_paths::Native.is_file(path)
        }
        fn file_stamp(&self, path: &str) -> Option<(u64, u64)> {
            ansi_paths::Native.file_stamp(path)
        }
        fn hard_link(&self, link: &str, source: &str) -> bool {
            ansi_paths::Native.hard_link(link, source)
        }
        fn copy_file(&self, link: &str, source: &str) -> bool {
            ansi_paths::Native.copy_file(link, source)
        }
        fn remove_file(&self, link: &str) -> bool {
            ansi_paths::Native.remove_file(link)
        }
        fn list_dir(&self, path: &str) -> Vec<(String, bool)> {
            ansi_paths::Native.list_dir(path)
        }
    }

    /// A JDK to run the launch test with: the newest of the CI's and the installed ones.
    #[cfg(windows)]
    fn test_jdk() -> Option<(PathBuf, u32)> {
        let mut homes: Vec<PathBuf> = std::env::vars_os()
            .filter(|(name, _)| name.to_string_lossy().starts_with("JAVA_HOME"))
            .map(|(_, home)| home.into())
            .collect();
        if let Some(path) = std::env::var_os("PATH") {
            homes.extend(
                std::env::split_paths(&path).filter_map(|bin| bin.parent().map(Path::to_path_buf)),
            );
        }
        for vendor in ["Eclipse Adoptium", "Java", "Microsoft", "Zulu"] {
            let dir = Path::new("C:\\Program Files").join(vendor);
            homes.extend(
                std::fs::read_dir(dir)
                    .into_iter()
                    .flatten()
                    .flatten()
                    .map(|e| e.path()),
            );
        }
        homes
            .into_iter()
            .filter(|home| home.join("bin").join("javac.exe").is_file())
            .filter_map(|home| {
                let release = std::fs::read_to_string(home.join("release")).ok()?;
                java_major(&release).map(|major| (home, major))
            })
            .max_by_key(|(_, major)| *major)
    }

    #[cfg(windows)]
    fn copy_runtime(from: &Path, to: &Path) {
        std::fs::create_dir_all(to).unwrap();
        for entry in std::fs::read_dir(from).unwrap().flatten() {
            let name = entry.file_name();
            if ["src.zip", "ct.sym", "jmods", "legal", "include"]
                .iter()
                .any(|n| name.eq_ignore_ascii_case(n))
            {
                continue;
            }
            if entry.file_type().unwrap().is_dir() {
                copy_runtime(&entry.path(), &to.join(name));
            } else {
                std::fs::copy(entry.path(), to.join(name)).unwrap();
            }
        }
    }

    #[cfg(windows)]
    fn write_jar(jar: &Path, manifest: &str, classes: &[PathBuf]) {
        let mut zip = zip::ZipWriter::new(File::create(jar).unwrap());
        let options = zip::write::SimpleFileOptions::default();
        zip.start_file("META-INF/MANIFEST.MF", options).unwrap();
        write!(zip, "Manifest-Version: 1.0\r\n{manifest}\r\n").unwrap();
        for class in classes {
            zip.start_file(class.file_name().unwrap().to_string_lossy(), options)
                .unwrap();
            zip.write_all(&std::fs::read(class).unwrap()).unwrap();
        }
        zip.finish().unwrap();
    }

    /// What the game needs of its paths, checked from inside Java. The canonical path is what class loading
    /// and `System.loadLibrary` use.
    #[cfg(windows)]
    const LAUNCH_CHECK: &str = r#"
        import java.io.File;
        import java.nio.file.*;
        public class LaunchCheck {
            static void ascii(String what, String path) throws Exception {
                for (String p : new String[] {path, new File(path).getCanonicalPath()})
                    if (!p.chars().allMatch(c -> c < 128)) throw new AssertionError(what + " is not ASCII");
            }
            public static void main(String[] args) throws Exception {
                ascii("java.home", System.getProperty("java.home"));
                for (String e : System.getProperty("java.class.path").split(";")) ascii("class path", e);
                ascii("natives", System.getProperty("java.library.path"));
                ascii("temp", System.getProperty("java.io.tmpdir"));
                System.loadLibrary("launchcheck");
                Class.forName("LaunchHelper");
                java.net.InetAddress.getLoopbackAddress().isReachable(1);
                java.nio.channels.Selector.open().close();
                if (!"yes".equals(System.getProperty("launch.agent"))) throw new AssertionError("agent");
                Files.writeString(Path.of("from-cwd.txt"), "x");
                Files.writeString(Path.of(args[1], "from-game-dir.txt"), "x");
                boolean plain = System.getProperty("user.dir").chars().allMatch(c -> c < 128);
                System.out.println("launch check passed, user.dir plain=" + plain);
                System.exit(0);
            }
        }
        class LaunchHelper {}
        class LaunchAgent {
            public static void premain(String options) { System.setProperty("launch.agent", options); }
        }
    "#;

    /// The real launch with the whole data folder under an emoji folder: Arctic's own `spawn` prepares and starts
    /// the branded copy of a real Java, and the program inside checks what it was given. With junctions, and
    /// on a PC where none can be made (ARC-VG74BS), down to one that has no 8.3 names either. It needs no
    /// particular code page: an emoji is rewritten on a UTF-8 one too (ARC-QC9ZED).
    #[cfg(windows)]
    #[test]
    fn java_runs_from_an_emoji_folder_with_and_without_junctions() {
        let ci = std::env::var_os("CI").is_some();
        let Some((jdk, major)) = test_jdk() else {
            assert!(!ci, "no JDK found: this test must run on CI");
            eprintln!("SKIPPED: no JDK found (JAVA_HOME, PATH, Program Files)");
            return;
        };
        assert!(
            major >= 24 || !ci,
            "Java {major} does not resolve junctions: CI needs 24 or newer"
        );
        eprintln!("launch test with Java {major}");

        let temp = tempfile::tempdir().unwrap();
        // The long form: a temp folder given as an 8.3 name is not what this is about.
        let base = temp.path().canonicalize().unwrap();
        let base = PathBuf::from(base.to_string_lossy().trim_start_matches("\\\\?\\"));
        let data = base.join("\u{1F339}Rose").join("ArcticLauncher");
        let runtime = data.join("runtimes").join("java-runtime-test");
        let (libs, natives) = (data.join("libraries"), data.join("natives"));
        for dir in [&libs, &natives] {
            std::fs::create_dir_all(dir).unwrap();
        }
        copy_runtime(&jdk, &runtime);
        std::fs::copy(
            runtime.join("bin").join("prefs.dll"),
            natives.join("launchcheck.dll"),
        )
        .unwrap();
        let classes = base.join("classes");
        std::fs::create_dir_all(&classes).unwrap();
        let source = classes.join("LaunchCheck.java");
        std::fs::write(&source, LAUNCH_CHECK).unwrap();
        let javac = Command::new(jdk.join("bin").join("javac.exe"))
            .arg("-d")
            .arg(&classes)
            .arg(&source)
            .output()
            .unwrap();
        assert!(javac.status.success(), "{javac:?}");
        let class = |name: &str| classes.join(format!("{name}.class"));
        let (main, helper, agent) = (
            libs.join("main.jar"),
            libs.join("helper.jar"),
            libs.join("agent.jar"),
        );
        write_jar(&main, "", &[class("LaunchCheck")]);
        write_jar(&helper, "", &[class("LaunchHelper")]);
        write_jar(
            &agent,
            "Premain-Class: LaunchAgent\r\n",
            &[class("LaunchAgent")],
        );

        // (junctions, 8.3 names, arguments too long for the command line)
        for (n, (junctions, short_names, long)) in [
            (true, true, false),
            (true, true, true),
            (false, true, false),
            (false, false, false),
            (false, false, true),
        ]
        .into_iter()
        .enumerate()
        {
            let case = format!("junctions={junctions} short_names={short_names} long={long}");
            let root = base.join(format!("public{n}"));
            std::fs::create_dir_all(&root).unwrap();
            let pc = Pc {
                root: root.to_string_lossy().into_owned(),
                junctions,
                short_names,
            };
            let game = data.join("instances").join(format!("test-instance-{n}"));
            std::fs::create_dir_all(&game).unwrap();
            let mut args = vec![
                format!("-javaagent:{}=yes", agent.display()),
                format!("-Djava.library.path={}", natives.display()),
                "-cp".into(),
                format!("{};{}", main.display(), helper.display()),
            ];
            if long {
                args.push(format!("-Dpadding={}", "x".repeat(MAX_COMMAND_CHARS)));
            }
            args.extend([
                "LaunchCheck".into(),
                "--gameDir".into(),
                game.to_string_lossy().into_owned(),
            ]);
            let mut plan = plain_plan(&game, args);
            plan.java = runtime.join("bin").join("javaw.exe");
            // Twice: the second launch finds everything the first one made.
            for run in 1..=2 {
                let (tx, rx) = std::sync::mpsc::channel();
                let started = spawn_in(
                    &plan,
                    None,
                    move |event| {
                        if let GameEvent::Exited { code, .. } = event {
                            let _ = tx.send(code);
                        }
                    },
                    &pc,
                );
                let log = || std::fs::read_to_string(&plan.log_file).unwrap_or_default();
                let game_handle = started.unwrap_or_else(|e| panic!("{case} run {run}: {e}"));
                let Ok(code) = rx.recv_timeout(Duration::from_secs(120)) else {
                    game_handle.terminate();
                    panic!("{case} run {run}: Java did not end\n{}", log());
                };
                let log = log();
                assert_eq!(code, Some(0), "{case} run {run}\n{log}");
                assert!(
                    log.contains("launch check passed"),
                    "{case} run {run}\n{log}"
                );
                assert!(
                    log.contains("exe rewritten=hard-linked runtime")
                        && log.contains("executable=branded Arctic Client"),
                    "{log}"
                );
                let started_as = log
                    .split("; started as=")
                    .nth(1)
                    .and_then(|rest| rest.split("; ").next())
                    .unwrap_or_else(|| panic!("{log}"));
                assert!(started_as.is_ascii(), "{started_as}");
                // No link of any kind on the way, and the canonical path is the same one.
                for part in Path::new(started_as)
                    .ancestors()
                    .take_while(|p| *p != root.as_path())
                {
                    assert!(
                        !std::fs::symlink_metadata(part).unwrap().is_symlink(),
                        "{} is a link",
                        part.display()
                    );
                }
                let canonical = std::fs::canonicalize(started_as).unwrap();
                assert!(canonical.to_string_lossy().is_ascii());
                let cwd = if junctions {
                    "cwd rewritten=junction"
                } else if short_names && log.contains("cwd rewritten=8.3") {
                    "cwd rewritten=8.3 short name"
                } else {
                    // Also a volume that keeps no 8.3 names.
                    "cwd rewritten=no (kept"
                };
                assert!(log.contains(cwd), "{case}\n{log}");
                let plain = !cwd.contains("kept");
                assert!(
                    log.contains(&format!("user.dir plain={plain}")),
                    "{case}\n{log}"
                );
                // What the game writes is in the real game folder, by either way to it.
                for file in ["from-cwd.txt", "from-game-dir.txt"] {
                    assert!(game.join(file).is_file(), "{case}: {file}");
                    std::fs::remove_file(game.join(file)).unwrap();
                }
            }
            // The links went into the ANSI-safe folder; the originals are where they were.
            assert!(main.is_file() && plan.java.is_file());
        }
    }

    #[test]
    fn a_damaged_runtime_leaves_no_argfile_with_the_token_behind() {
        let temp = tempfile::tempdir().unwrap();
        let runtime = temp.path().join("runtimes/java-runtime-epsilon");
        let java = java::java_executable(&runtime);
        let bin = java.parent().unwrap();
        let home = bin.parent().unwrap();
        let lib = if cfg!(windows) {
            home.join("bin/server/jvm.dll")
        } else if cfg!(target_os = "macos") {
            home.join("lib/server/libjvm.dylib")
        } else {
            home.join("lib/server/libjvm.so")
        };
        std::fs::create_dir_all(lib.parent().unwrap()).unwrap();
        std::fs::create_dir_all(bin).unwrap();
        std::fs::write(
            home.join("release"),
            "JAVA_VERSION=\"25.0.1\"\nJAVA_RUNTIME_VERSION=\"25.0.2+10-LTS\"\n",
        )
        .unwrap();
        std::fs::write(&lib, b"OpenJDK 64-Bit Server VM 25.0.1+8-LTS").unwrap();
        // An installed runtime: marker (a sha1) and its java executable.
        std::fs::write(
            runtime.join(".arctic-runtime"),
            "0123456789abcdef0123456789abcdef01234567",
        )
        .unwrap();
        std::fs::write(&java, b"").unwrap();
        let game_dir = temp.path().join("game");
        std::fs::create_dir_all(&game_dir).unwrap();
        let plan = LaunchPlan {
            java,
            // Long enough that Windows passes it in an argfile.
            args: vec!["--accessToken".into(), "x".repeat(40_000)],
            game_dir: game_dir.clone(),
            log_file: game_dir.join("game.log"),
            high_performance_gpu: false,
            mesa_dir: None,
            maximize_window: false,
            managed_runtime: Some(runtime),
            custom_max_heap: false,
            secrets: Vec::new(),
            shaders_switched_on: false,
        };
        let err = spawn(&plan, |_| {}).expect_err("refused");
        assert!(err.to_string().contains("damaged"), "{err}");
        assert!(!game_dir.join("game.args").exists());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn portal_folders_are_recognized() {
        assert!(is_document_portal_path(Path::new(
            "/run/user/1000/doc/AbC/Minecraft/Arctic Launcher"
        )));
        for path in [
            "run/user/1000/doc/x",
            "/run/user/alice/doc/x",
            "/run/user/1000/gvfs/x",
        ] {
            assert!(!is_document_portal_path(Path::new(path)));
        }
    }

    #[test]
    fn both_launch_paths_reject_a_missing_or_non_directory_cwd() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("file");
        std::fs::write(&file, "").unwrap();
        for game_dir in [dir.path().join("missing"), file] {
            let plan = LaunchPlan {
                java: dir.path().join("java"),
                args: Vec::new(),
                game_dir: game_dir.clone(),
                log_file: dir.path().join("game.log"),
                high_performance_gpu: false,
                mesa_dir: None,
                maximize_window: false,
                managed_runtime: None,
                custom_max_heap: false,
                shaders_switched_on: false,
                secrets: Vec::new(),
            };
            for error in [
                spawn(&plan, |_| {}).unwrap_err(),
                spawn_detached(&plan).unwrap_err(),
            ] {
                assert!(matches!(
                    error,
                    crate::Error::GameWorkingDirectory { path, .. } if path == game_dir
                ));
            }
            assert!(!plan.log_file.exists());
        }
    }

    #[test]
    fn argument_files_quote_and_escape() {
        let args = vec![r"-Dpath=C:\natives".to_owned(), "say \"hi\"".to_owned()];
        assert_eq!(
            argfile_text(&args),
            "\"-Dpath=C:\\\\natives\"\n\"say \\\"hi\\\"\"\n"
        );
    }

    /// A path with spaces and backslashes, written the way a Windows launch does and read back
    /// with OpenJDK's `@argfile` rules. Inside quotes `\` escapes the next character, so each
    /// path separator is doubled, and a newline ends a token even inside quotes. Unquoted, the
    /// space in `Forge 1.8.9` would split that path.
    #[test]
    fn argument_file_round_trips_a_windows_path_with_spaces() {
        let natives = r"C:\Users\me\AppData\Local\ArcticLauncher\profiles\default\instances\Forge 1.8.9\natives";
        let classpath = format!(
            r"C:\Users\me\AppData\Local\ArcticLauncher\shared\libraries\net\minecraft\launchwrapper\1.12\launchwrapper-1.12.jar;{natives}\client.jar"
        );
        let args = vec![
            format!("-Djava.library.path={natives}"),
            r"-javaagent:C:\Program Files\Arctic Launcher\agent.jar".to_owned(),
            "-cp".into(),
            classpath,
            "net.minecraft.launchwrapper.Launch".into(),
        ];
        let parsed = java_argfile_tokens(&argfile_text(&args));
        assert_eq!(parsed, args);
        assert!(!parsed.iter().any(|a| a == "Forge"));
        let cp = parsed.iter().position(|a| a == "-cp").unwrap();
        assert_eq!(parsed[cp + 2], "net.minecraft.launchwrapper.Launch");
    }

    /// `args.c` `nextToken` cases: doubled backslashes inside quotes, and `#` comments.
    #[test]
    fn java_argfile_parser_matches_openjdk() {
        assert_eq!(
            java_argfile_tokens("-version -cp \"c:\\\\java libs\\\\one.jar\" \n"),
            ["-version", "-cp", "c:\\java libs\\one.jar"]
        );
        assert_eq!(
            java_argfile_tokens(
                "line one #comment\n'line #2' #rest are comment\r\n#comment on line 3\nline 4 #comment to eof"
            ),
            ["line", "one", "line #2", "line", "4"]
        );
        assert_eq!(
            java_argfile_tokens("escaped chars testing \"\\a\\b\\c\\f\\n\\r\\t\\v\\9\""),
            ["escaped", "chars", "testing", "abc\u{000c}\n\r\tv9"]
        );
    }

    #[test]
    fn java_versions_come_from_the_release_file() {
        assert_eq!(java_major("JAVA_VERSION=\"1.8.0_402\"\n"), Some(8));
        assert_eq!(
            java_major("IMPLEMENTOR=\"x\"\nJAVA_VERSION=\"17.0.9\"\n"),
            Some(17)
        );
        assert_eq!(java_major("JAVA_VERSION=\"21\"\n"), Some(21));
        assert_eq!(java_major("nothing here"), None);
    }

    use super::*;

    /// Run against a real runtime (`ARCTIC_RUNTIME_DIR`) and a compiled `Hello` class
    /// (`ARCTIC_HELLO_DIR`) which initializes Java's native management library.
    #[cfg(any(windows, target_os = "linux"))]
    #[test]
    #[ignore = "needs a downloaded Mojang runtime"]
    fn named_runtime_without_system_dlls_starts_java() {
        let runtime = PathBuf::from(std::env::var_os("ARCTIC_RUNTIME_DIR").unwrap());
        let hello = PathBuf::from(std::env::var_os("ARCTIC_HELLO_DIR").unwrap());
        let bundled = |dir: &Path| {
            std::fs::read_dir(dir.join("bin"))
                .unwrap()
                .flatten()
                .filter(|e| super::super::named_runtime::is_system_dll(&e.file_name()))
                .count()
        };
        if cfg!(windows) {
            assert!(bundled(&runtime) > 0, "the runtime should ship the DLLs");
        }
        let java = runtime
            .join("bin")
            .join(if cfg!(windows) { "java.exe" } else { "java" });
        // Run twice: the second pass is the "already mirrored" launch.
        for launch in 0..2 {
            let (named, rebuilt) = super::super::named_runtime::prepare(&runtime, &java).unwrap();
            if launch == 1 {
                assert!(
                    rebuilt.is_none(),
                    "second launch should reuse the named runtime"
                );
            }
            assert_eq!(release_version(&java), release_version(&named));
            assert!(named.starts_with(runtime.parent().unwrap().join(".named")));
            assert_eq!(bundled(named.parent().unwrap().parent().unwrap()), 0);
            let version = Command::new(&named).arg("-version").output().unwrap();
            assert!(version.status.success(), "{version:?}");
            println!("{}", String::from_utf8_lossy(&version.stderr));
            let run = Command::new(&named)
                .arg("-cp")
                .arg(&hello)
                .arg("Hello")
                .output()
                .unwrap();
            assert!(run.status.success(), "{run:?}");
            assert_eq!(
                String::from_utf8_lossy(&run.stdout).trim(),
                "hello from java"
            );
        }
    }

    #[test]
    fn game_logs_keep_the_runs_before() {
        let dir = tempfile::tempdir().unwrap();
        let log = dir.path().join("game-vanilla.log");
        let read = |name: &str| std::fs::read_to_string(dir.path().join(name)).ok();
        for run in 1..=7 {
            rotate_game_log(&log);
            std::fs::write(&log, format!("run {run}")).unwrap();
        }
        assert_eq!(read("game-vanilla.log").as_deref(), Some("run 7"));
        assert_eq!(read("game-vanilla.1.log").as_deref(), Some("run 6"));
        assert_eq!(read("game-vanilla.4.log").as_deref(), Some("run 3"));
        assert_eq!(read("game-vanilla.5.log"), None);
    }

    #[test]
    #[cfg(target_os = "macos")]
    fn the_game_runs_as_arctic_client() {
        let dir = tempfile::tempdir().unwrap();
        let java = dir
            .path()
            .join(if cfg!(windows) { "javaw.exe" } else { "java" });
        std::fs::write(&java, b"java v1").unwrap();
        let first = branded_java(&java);
        assert!(first.ends_with(CLIENT_PROCESS), "{}", first.display());
        assert!(dir.path().join(CLIENT_PROCESS).is_file());
        assert_eq!(std::fs::read(&first).unwrap(), b"java v1");
        // A Java update is copied again.
        std::fs::write(&java, b"java v2 (longer)").unwrap();
        assert_eq!(
            std::fs::read(branded_java(&java)).unwrap(),
            b"java v2 (longer)"
        );
        // Anything that isn't the Java launcher is left alone.
        let other = dir.path().join("custom-java.exe");
        assert_eq!(branded_java(&other), other);
    }

    #[test]
    fn detects_window_markers_in_plain_and_xml_logs() {
        assert!(is_window_marker(
            b"[12:00:01] [Render thread/INFO]: Backend library: LWJGL version 3.3.3"
        ));
        assert!(is_window_marker(
            b"<log4j:Message><![CDATA[Backend library: LWJGL version 3.4.3+4]]></log4j:Message>"
        ));
        assert!(is_window_marker(
            b"2013-04-01 [CLIENT] [INFO] LWJGL Version: 2.9.0"
        ));
        assert!(!is_window_marker(b"Setting user: Steve"));
    }

    #[test]
    fn tee_writes_log_and_fires_once() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("game.log");
        let log = Mutex::new(File::create(&path).unwrap());
        let (window, ready_seen) = (AtomicBool::new(false), AtomicBool::new(false));
        let seen = Seen {
            window: &window,
            ready: &ready_seen,
        };
        let fired = Mutex::new(Vec::new());
        let input =
            b"a\nLWJGL Version: 2\nLWJGL Version: 2\n[Arctic startup] ready 9000 ms\nz".to_vec();
        let captured = Mutex::new(ChildOutput::default());
        tee_output(
            Box::new(std::io::Cursor::new(input.clone())),
            (&captured, "stdout"),
            &log,
            seen,
            &[],
            &|e| fired.lock().unwrap().push(e),
        );
        drop(log);
        assert_eq!(std::fs::read(&path).unwrap(), input);
        let fired = fired.into_inner().unwrap();
        let ready = fired
            .iter()
            .filter(|e| **e == GameEvent::WindowReady)
            .count();
        let lines: usize = fired
            .iter()
            .map(|e| match e {
                GameEvent::Output(l) => l.len(),
                _ => 0,
            })
            .sum();
        assert_eq!((ready, lines), (1, 5));
        assert!(ready_seen.load(Ordering::Relaxed));
    }

    #[test]
    fn session_tokens_stay_out_of_the_log() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("game.log");
        let log = Mutex::new(File::create(&path).unwrap());
        let (window, ready) = (AtomicBool::new(false), AtomicBool::new(false));
        let seen = Seen {
            window: &window,
            ready: &ready,
        };
        let input = b"[Client thread/INFO] (Session ID is token:eyJ.SECRET:15ca)
ok SECRET SECRET
"
        .to_vec();
        let shown = Mutex::new(Vec::new());
        let captured = Mutex::new(ChildOutput::default());
        tee_output(
            Box::new(std::io::Cursor::new(input)),
            (&captured, "stdout"),
            &log,
            seen,
            &["eyJ.SECRET".to_owned(), "SECRET".to_owned()],
            &|e| {
                if let GameEvent::Output(lines) = e {
                    shown
                        .lock()
                        .unwrap()
                        .extend(lines.into_iter().map(|l| l.text));
                }
            },
        );
        drop(log);
        let written = std::fs::read_to_string(&path).unwrap();
        assert!(!written.contains("SECRET"), "{written}");
        assert!(written.contains("token:<redacted>:15ca"));
        let captured = captured.into_inner().unwrap().report();
        assert!(!captured.contains("SECRET"));
        assert!(captured.contains("token:<redacted>:15ca"));
        assert!(
            shown
                .into_inner()
                .unwrap()
                .iter()
                .all(|l| !l.contains("SECRET"))
        );
    }

    /// OpenJDK's `@argfile` tokenizer (`src/java.base/share/native/libjli/args.c`, `nextToken`).
    /// Inside quotes `\` escapes the next character (`n`, `r`, `t`, `f` become those controls;
    /// anything else, including `\`, is kept as itself). A newline ends a token even inside a
    /// quote. Outside quotes `\` is just a character, and `#` starts a comment.
    fn java_argfile_tokens(text: &str) -> Vec<String> {
        let chars: Vec<char> = text.chars().collect();
        let mut parser = ArgParser {
            chars: &chars,
            i: 0,
            state: ArgState::FindNext,
            quote: '"',
            parts: Vec::new(),
        };
        let mut tokens = Vec::new();
        while let Some(token) = parser.next_token() {
            tokens.push(token);
        }
        if matches!(parser.state, ArgState::InToken | ArgState::InQuote) && !parser.parts.is_empty()
        {
            tokens.push(parser.parts.concat());
        }
        tokens
    }

    #[derive(Clone, Copy, PartialEq, Eq)]
    enum ArgState {
        FindNext,
        InComment,
        InQuote,
        InEscape,
        SkipLeadWs,
        InToken,
    }

    struct ArgParser<'a> {
        chars: &'a [char],
        i: usize,
        state: ArgState,
        quote: char,
        parts: Vec<String>,
    }

    impl ArgParser<'_> {
        fn next_token(&mut self) -> Option<String> {
            let n = self.chars.len();
            let mut anchor = self.i;
            while self.i < n {
                let ch = self.chars[self.i];
                if self.state == ArgState::FindNext || self.state == ArgState::SkipLeadWs {
                    if matches!(ch, ' ' | '\n' | '\r' | '\t' | '\u{000c}') {
                        self.i += 1;
                        continue;
                    }
                    self.state = if self.state == ArgState::FindNext {
                        ArgState::InToken
                    } else {
                        ArgState::InQuote
                    };
                    anchor = self.i;
                } else if self.state == ArgState::InEscape {
                    if ch == '\n' || ch == '\r' {
                        self.state = ArgState::SkipLeadWs;
                    } else {
                        let escaped = match ch {
                            'n' => '\n',
                            'r' => '\r',
                            't' => '\t',
                            'f' => '\u{000c}',
                            other => other,
                        };
                        self.parts.push(escaped.to_string());
                        self.state = ArgState::InQuote;
                    }
                    anchor = self.i + 1;
                    self.i += 1;
                    continue;
                } else if self.state == ArgState::InComment {
                    if ch != '\n' && ch != '\r' {
                        self.i += 1;
                        continue;
                    }
                    anchor = self.i + 1;
                    self.state = ArgState::FindNext;
                    self.i += 1;
                    continue;
                }

                match ch {
                    ' ' | '\t' | '\u{000c}' if self.state == ArgState::InQuote => self.i += 1,
                    ' ' | '\t' | '\u{000c}' | '\n' | '\r' => {
                        let token = self.finish(anchor, self.i);
                        self.i += 1;
                        self.state = ArgState::FindNext;
                        return Some(token);
                    }
                    '#' if self.state != ArgState::InQuote => {
                        self.state = ArgState::InComment;
                        anchor = self.i + 1;
                        self.i += 1;
                    }
                    '\\' if self.state != ArgState::InQuote => self.i += 1,
                    '\\' => {
                        self.push_span(anchor, self.i);
                        self.state = ArgState::InEscape;
                        anchor = self.i + 1;
                        self.i += 1;
                    }
                    '\'' | '"' if self.state == ArgState::InQuote && self.quote != ch => {
                        self.i += 1;
                    }
                    '\'' | '"' => {
                        self.push_span(anchor, self.i);
                        anchor = self.i + 1;
                        if self.state == ArgState::InToken {
                            self.quote = ch;
                            self.state = ArgState::InQuote;
                        } else {
                            self.state = ArgState::InToken;
                        }
                        self.i += 1;
                    }
                    _ => self.i += 1,
                }
            }
            if matches!(self.state, ArgState::InToken | ArgState::InQuote) {
                self.push_span(anchor, n);
            }
            None
        }

        fn push_span(&mut self, from: usize, to: usize) {
            if from < to {
                self.parts.push(self.chars[from..to].iter().collect());
            }
        }

        fn finish(&mut self, anchor: usize, end: usize) -> String {
            self.push_span(anchor, end);
            std::mem::take(&mut self.parts).concat()
        }
    }
}
