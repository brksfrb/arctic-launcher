//! One server's life: preparing, starting, running and ending its Java process.

use std::collections::VecDeque;
use std::io::{BufReader, Write};
use std::path::{Path, PathBuf};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::mpsc::{Receiver, Sender, channel};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};

use serde::Serialize;

use super::config::ServerConfig;
use super::console::Console;
use super::guard::{self, Guard, Meter};
use super::players::{self, Player};
use super::tunnel::TunnelRequest;
use super::{Inner, access, backups, jvm, properties, software};
use crate::error::IoContext;
use crate::{Error, ProgressInfo, Result};

/// How long a server may take to save and stop before it is ended.
pub const STOP_WAIT: Duration = Duration::from_secs(15);
/// After SIGTERM, where there is such a thing.
const TERM_WAIT: Duration = Duration::from_secs(5);
const POLL: Duration = Duration::from_millis(100);
const SPEED_EVERY: Duration = Duration::from_millis(400);
/// How long a running server may take to carry out a change of its player lists; the name may have
/// to be looked up at Mojang first.
const LIST_WAIT: Duration = Duration::from_secs(5);
const SAMPLE_EVERY: Duration = Duration::from_secs(1);
/// How long a running server may take to write its worlds out for a backup.
const SAVE_WAIT: Duration = Duration::from_secs(30);

/// Servers of this launcher that are not offline.
static ACTIVE: AtomicUsize = AtomicUsize::new(0);

/// Whether any local server is starting, running or stopping, for code without a [`super::Host`].
pub fn any_active() -> bool {
    ACTIVE.load(Ordering::Relaxed) > 0
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum State {
    #[default]
    Offline,
    Starting,
    Running,
    Stopping,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Serialize)]
pub struct Stats {
    pub state: State,
    /// Of the whole CPU, 0 to 100.
    pub cpu_percent: f32,
    /// Resident memory.
    pub ram_mb: u64,
    pub uptime_seconds: u64,
}

/// What a server used in one second.
#[derive(Debug, Clone, Copy, PartialEq, Serialize)]
pub struct Sample {
    pub cpu_percent: f32,
    pub ram_mb: u64,
}

/// How many samples are kept, one a second.
pub const HISTORY: usize = 60;

/// Something slow that is going on (a download, a backup).
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct Activity {
    /// English; the launcher translates it.
    pub stage: String,
    pub percent: Option<u8>,
    /// Downloaded and to download; 0 when it is no download or the size is unknown.
    pub bytes_done: u64,
    pub bytes_total: u64,
    /// 0 until it is known.
    pub bytes_per_second: u64,
}

impl Activity {
    pub(super) fn stage(stage: &str) -> Self {
        Self {
            stage: stage.to_owned(),
            percent: None,
            bytes_done: 0,
            bytes_total: 0,
            bytes_per_second: 0,
        }
    }
}

/// How fast a download goes, over the last moments.
#[derive(Default)]
struct Speed {
    stage: String,
    last: Option<(Instant, u64)>,
    per_second: u64,
}

impl Speed {
    fn at(&mut self, stage: &str, now: Instant, bytes: u64) -> u64 {
        if self.stage != stage {
            *self = Self {
                stage: stage.to_owned(),
                ..Self::default()
            };
        }
        let Some((since, before)) = self.last else {
            self.last = Some((now, bytes));
            return 0;
        };
        let passed = now.duration_since(since);
        if passed >= SPEED_EVERY {
            let new = (bytes.saturating_sub(before) as f64 / passed.as_secs_f64()) as u64;
            self.per_second = match self.per_second {
                0 => new,
                old => (old + new) / 2,
            };
            self.last = Some((now, bytes));
        }
        self.per_second
    }
}

#[derive(Clone, Copy, Default, PartialEq, Eq)]
enum Order {
    #[default]
    None,
    Stop,
    Kill,
}

#[derive(Default)]
pub(super) struct Live {
    pub stats: Stats,
    pub activity: Option<Activity>,
    speed: Speed,
    pub error: Option<String>,
    /// The port the process was started with.
    pub port: Option<u16>,
    pub players: Vec<Player>,
    /// Oldest first.
    pub history: VecDeque<Sample>,
    order: Order,
    restart: bool,
    /// Deleted: it must not start again from a page that still shows it.
    retired: bool,
    /// The process's input, while there is one.
    input: Option<Sender<String>>,
}

pub(super) struct Server {
    pub id: String,
    pub dir: PathBuf,
    pub config: Mutex<ServerConfig>,
    pub console: Console,
    pub live: Mutex<Live>,
    /// Held while the server's files are being changed or packed: one such job at a time.
    pub files: Mutex<()>,
}

pub(super) fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

/// Clears the shown activity when the job ends, however it ends.
pub(super) struct Busy<'a>(&'a Server);

impl Drop for Busy<'_> {
    fn drop(&mut self) {
        lock(&self.0.live).activity = None;
    }
}

impl Server {
    pub fn new(dir: PathBuf, config: ServerConfig) -> Self {
        Self {
            id: config.id.clone(),
            dir,
            config: Mutex::new(config),
            console: Console::default(),
            live: Mutex::default(),
            files: Mutex::default(),
        }
    }

    pub fn config(&self) -> ServerConfig {
        lock(&self.config).clone()
    }

    pub fn state(&self) -> State {
        lock(&self.live).stats.state
    }

    /// Whether a Java process of this server is alive.
    pub fn has_process(&self) -> bool {
        lock(&self.live).input.is_some()
    }

    pub fn busy(&self, stage: &str) -> Busy<'_> {
        self.show(&ProgressInfo::stage(stage));
        Busy(self)
    }

    pub fn show(&self, p: &ProgressInfo<'_>) {
        let (done, total) = if p.bytes_total > 0 {
            (p.bytes_done, p.bytes_total)
        } else {
            (p.done, p.total)
        };
        let percent = done
            .saturating_mul(100)
            .checked_div(total)
            .map(|n| n.min(100) as u8);
        let mut live = lock(&self.live);
        let bytes_per_second = if p.bytes_total > 0 {
            live.speed.at(p.stage, Instant::now(), p.bytes_done)
        } else {
            0
        };
        live.activity = Some(Activity {
            stage: p.stage.to_owned(),
            percent,
            bytes_done: p.bytes_done,
            bytes_total: p.bytes_total,
            bytes_per_second,
        });
    }

    /// Get the server ready to start: its jar, its Java and its log configuration.
    /// The caller holds `files`.
    pub fn prepare(&self, host: &Inner) -> Result<(PathBuf, u32, Option<&'static str>)> {
        let _busy = self.busy(software::PREPARING);
        let show = |p: ProgressInfo<'_>| self.show(&p);
        let config = self.config();
        if config.build.is_none() || !self.dir.join(software::JAR).is_file() {
            let build = software::install(&host.dirs, &config, &self.dir, &show)?;
            let mut config = lock(&self.config);
            config.build = Some(build);
            config.save(&self.dir)?;
        }
        let (java, major) = software::ensure_java(&host.dirs, &config.mc_version, &show)?;
        show(ProgressInfo::stage(software::PREPARING));
        let log4j = software::ensure_log4j(&config, &self.dir)?;
        Ok((java, major, log4j))
    }

    pub fn start(self: &Arc<Self>, host: &Arc<Inner>) -> Result<()> {
        if !lock(&self.config).eula_accepted {
            return Err(Error::Other(
                "Accept the Minecraft EULA to start this server.".into(),
            ));
        }
        {
            let mut live = lock(&self.live);
            if live.retired {
                return Err(super::no_server());
            }
            if live.stats.state != State::Offline {
                return Err(Error::Other("The server is already running.".into()));
            }
            *live = Live {
                stats: Stats {
                    state: State::Starting,
                    ..Stats::default()
                },
                activity: live.activity.take(),
                ..Live::default()
            };
            ACTIVE.fetch_add(1, Ordering::Relaxed);
        }
        let (server, host) = (Arc::clone(self), Arc::clone(host));
        // This thread starts the process and stays until it has ended (see `guard::configure`).
        let spawned = std::thread::Builder::new()
            .name(format!("server-{}", self.id))
            .spawn(move || server.live_through(&host));
        spawned.map(|_| ()).map_err(|e| {
            lock(&self.live).stats = Stats::default();
            ACTIVE.fetch_sub(1, Ordering::Relaxed);
            Error::Other(format!("The server could not be started: {e}"))
        })
    }

    fn live_through(self: &Arc<Self>, host: &Inner) {
        loop {
            let result = self.run(host);
            host.tunnel.close(&self.id);
            let mut live = lock(&self.live);
            let again = live.restart && live.order != Order::Kill;
            let error = result.err().map(|e| e.to_string());
            if let Some(error) = &error {
                log::warn!("local server {}: {error}", self.id);
            }
            let again = again && error.is_none();
            *live = Live {
                error,
                ..Live::default()
            };
            if again {
                live.stats.state = State::Starting;
                continue;
            }
            // Under the lock, so the count and the state never disagree for long.
            ACTIVE.fetch_sub(1, Ordering::Relaxed);
            return;
        }
    }

    fn run(self: &Arc<Self>, host: &Inner) -> Result<()> {
        let files = lock(&self.files);
        let (java, major, log4j) = {
            // Without internet, a server that is all there starts from its files at once.
            let _online = crate::net::offline::OfflineLaunch::begin(&host.dirs);
            #[cfg(test)]
            let _offline = (!host.prefetch).then(crate::net::offline::assume_offline);
            self.prepare(host)?
        };
        let config = host.sync_port(self)?;
        if lock(&self.live).order != Order::None {
            return Ok(());
        }
        if config.auto_backup && backups::has_worlds(&self.dir) {
            let _busy = self.busy("Backing up the world");
            match backups::create(&self.dir, true) {
                Ok(backup) => self.note(&format!("World backed up: {}", backup.name)),
                Err(e) => self.note(&format!("The world could not be backed up: {e}")),
            }
        }
        write_eula(&self.dir)?;
        std::net::TcpListener::bind(("0.0.0.0", config.port)).map_err(|_| {
            Error::Other(format!(
                "Port {} is in use by another program. Close it or change the server's port.",
                config.port
            ))
        })?;
        let mut cmd = command(&config, &self.dir, &java, major, log4j);
        let (mut child, process) = {
            // Under the lock: a stop from here on finds the process to stop.
            let mut live = lock(&self.live);
            if live.order != Order::None {
                return Ok(());
            }
            let mut child = cmd.spawn().map_err(|e| {
                Error::Other(format!("Java could not be started for the server: {e}"))
            })?;
            let process = match Guard::attach(&child, config.cpu_percent_cap) {
                Ok(process) => process,
                Err(e) => {
                    let _ = child.kill();
                    let _ = child.wait();
                    return Err(Error::Other(format!(
                        "The server could not be kept under control, so it was not started: {e}"
                    )));
                }
            };
            let (tx, rx) = channel();
            if let Some(stdin) = child.stdin.take() {
                std::thread::spawn(move || feed(stdin, &rx));
            }
            live.input = Some(tx);
            live.port = Some(config.port);
            (child, process)
        };
        log::info!(
            "local server {} started (pid {}, {} {}, port {})",
            self.id,
            child.id(),
            config.software.id(),
            config.mc_version,
            config.port
        );
        drop(files);
        let tunnel = TunnelRequest {
            server_id: self.id.clone(),
            hostname: config.subdomain.clone(),
            local_port: config.port,
            extra_udp_ports: config.extra_ports.iter().map(|p| p.local_port).collect(),
        };
        if let Some(out) = child.stdout.take() {
            let (server, host) = (Arc::clone(self), Arc::clone(&host.tunnel));
            std::thread::spawn(move || {
                server.console.pump(BufReader::new(out), |line| {
                    server.follow_players(line);
                    if is_ready_line(line) && server.set_running() {
                        host.open(&tunnel);
                    }
                });
            });
        }
        if let Some(err) = child.stderr.take() {
            let server = Arc::clone(self);
            std::thread::spawn(move || server.console.pump(BufReader::new(err), |_| {}));
        }
        self.watch(&mut child, &process)
    }

    fn follow_players(&self, line: &str) {
        players::event(line, |event| {
            let now = crate::auth::now_secs();
            players::follow(&mut lock(&self.live).players, &event, now);
        });
    }

    fn set_running(&self) -> bool {
        let mut live = lock(&self.live);
        let starting = live.stats.state == State::Starting;
        if starting {
            live.stats.state = State::Running;
        }
        starting
    }

    /// Follow the process until it ends: carry out orders and sample what it uses.
    fn watch(&self, child: &mut Child, process: &Guard) -> Result<()> {
        let started = Instant::now();
        let cores = guard::cores();
        let mut meter = Meter::default();
        let mut sampled: Option<Instant> = None;
        // When the next, harder step towards the end is due.
        let mut deadline: Option<Instant> = None;
        let mut asked = false;
        loop {
            let ended = child
                .try_wait()
                .map_err(|e| Error::Other(format!("The server's process was lost: {e}")))?;
            let now = Instant::now();
            if let Some(status) = ended {
                let live = lock(&self.live);
                let expected = live.order != Order::None
                    || (status.success() && live.stats.state == State::Running);
                let state = live.stats.state;
                drop(live);
                self.note("The server has stopped.");
                if expected {
                    return Ok(());
                }
                let code = status
                    .code()
                    .map_or_else(|| status.to_string(), |c| c.to_string());
                return Err(Error::Other(if state == State::Starting {
                    format!("The server stopped while starting ({code}). The console says why.")
                } else {
                    format!("The server stopped unexpectedly ({code}). The console says why.")
                }));
            }
            if sampled.is_none_or(|at| now.duration_since(at) >= SAMPLE_EVERY) {
                sampled = Some(now);
                let usage = process.usage(child);
                let mut live = lock(&self.live);
                live.stats.uptime_seconds = started.elapsed().as_secs();
                if let Some(usage) = usage {
                    live.stats.cpu_percent = meter.percent(now, usage.cpu, cores);
                    live.stats.ram_mb = usage.memory_bytes / (1024 * 1024);
                    let sample = Sample {
                        cpu_percent: live.stats.cpu_percent,
                        ram_mb: live.stats.ram_mb,
                    };
                    if live.history.len() == HISTORY {
                        live.history.pop_front();
                    }
                    live.history.push_back(sample);
                }
            }
            let order = lock(&self.live).order;
            match (order, deadline) {
                (Order::None, _) => {}
                (Order::Kill, _) => process.kill(),
                (Order::Stop, None) => {
                    // A backup that is reading the worlds finishes first.
                    if let Ok(_files) = self.files.try_lock() {
                        self.send("stop");
                        deadline = Some(now + STOP_WAIT);
                    }
                }
                (Order::Stop, Some(at)) if now >= at => {
                    if !asked && process.ask_to_end() {
                        asked = true;
                        deadline = Some(now + TERM_WAIT);
                    } else {
                        self.note("The server did not stop in time and was ended.");
                        process.kill();
                        deadline = Some(now + TERM_WAIT);
                    }
                }
                (Order::Stop, Some(_)) => {}
            }
            std::thread::sleep(POLL);
        }
    }

    /// Stop the server (and start it again with `restart`). Offline is fine.
    pub fn stop(&self, restart: bool) {
        let mut live = lock(&self.live);
        if live.stats.state == State::Offline {
            return;
        }
        live.restart = restart;
        if live.order == Order::None {
            live.order = Order::Stop;
        }
        live.stats.state = State::Stopping;
    }

    /// Keep an offline server from ever starting again.
    pub fn retire(&self) -> Result<()> {
        let mut live = lock(&self.live);
        if live.stats.state != State::Offline {
            return Err(Error::Other("Stop the server before deleting it.".into()));
        }
        live.retired = true;
        Ok(())
    }

    pub fn unretire(&self) {
        lock(&self.live).retired = false;
    }

    pub fn kill(&self) {
        let mut live = lock(&self.live);
        if live.stats.state != State::Offline {
            live.restart = false;
            live.order = Order::Kill;
            live.stats.state = State::Stopping;
        }
    }

    /// A line from the launcher itself among the server's.
    pub fn note(&self, text: &str) {
        self.console
            .push(&format!("\u{1b}[36m[Arctic] {text}\u{1b}[0m"));
    }

    fn send(&self, command: &str) -> bool {
        lock(&self.live)
            .input
            .as_ref()
            .is_some_and(|input| input.send(command.to_owned()).is_ok())
    }

    /// Run a console command, as typed (a leading `/` is dropped).
    pub fn command(&self, text: &str) -> Result<()> {
        let text = text.trim();
        let text = text.strip_prefix('/').unwrap_or(text);
        if text.is_empty() || text.len() > 4096 || text.chars().any(char::is_control) {
            return Err(Error::Other("Type a single command.".into()));
        }
        if text.eq_ignore_ascii_case("stop") {
            // Typed or clicked, a stop is expected and has its time limit.
            if !self.has_process() {
                return Err(offline());
            }
            self.console.push("> stop");
            self.stop(false);
            return Ok(());
        }
        if !self.send(text) {
            return Err(offline());
        }
        self.console.push(&format!("> {text}"));
        Ok(())
    }

    /// Put `name` on a player list or take it off. A running server does it itself.
    pub fn change_list(
        &self,
        list: access::List,
        name: &str,
        reason: &str,
        on: bool,
    ) -> Result<()> {
        if !players::valid_name(name) {
            return Err(Error::Other("That isn't a valid Minecraft name.".into()));
        }
        let reason = access::check_reason(reason)?;
        access::check_version(&self.config().mc_version)?;
        match self.state() {
            State::Running => {
                // Read while the server may be writing it: a damaged file is one to look at again.
                let done = || access::has(&self.dir, list, name).is_ok_and(|has| has == on);
                if done() {
                    return Ok(());
                }
                self.command(&if on {
                    list.add_command(name, &reason)
                } else {
                    list.remove_command(name)
                })?;
                let until = Instant::now() + LIST_WAIT;
                while !done() {
                    if Instant::now() >= until {
                        return Err(Error::Other(
                            "The server did not confirm that. The console says why.".into(),
                        ));
                    }
                    std::thread::sleep(POLL);
                }
                Ok(())
            }
            State::Offline => {
                // Looked up before the files are held: it may take a while.
                let who = on
                    .then(|| access::identify(&self.dir, name, crate::skins::api::find_player))
                    .transpose()?;
                let _files = self.files.try_lock().map_err(|_| in_use())?;
                if self.state() != State::Offline {
                    return Err(wait_for_it());
                }
                match who {
                    Some((name, uuid)) => access::add(&self.dir, list, &name, uuid, &reason),
                    None => access::remove(&self.dir, list, name),
                }
            }
            State::Starting | State::Stopping => Err(wait_for_it()),
        }
    }

    /// Pack the worlds. A running server writes them out first and leaves them alone meanwhile.
    pub fn backup(&self) -> Result<backups::Backup> {
        let _files = self.files.try_lock().map_err(|_| in_use())?;
        let state = self.state();
        if matches!(state, State::Starting | State::Stopping) {
            return Err(wait_for_it());
        }
        let _busy = self.busy("Backing up the world");
        let running = state == State::Running;
        if running {
            let (_, lines) = self.console.watch(u64::MAX);
            self.send("save-off");
            self.send("save-all flush");
            if !wait_for_save(&lines) {
                log::warn!(
                    "local server {}: no word of a finished save; backing up anyway",
                    self.id
                );
            }
        }
        let result = backups::create(&self.dir, false);
        if running {
            self.send("save-on");
        }
        result
    }

    pub fn restore(&self, name: &str) -> Result<()> {
        let _files = self.files.try_lock().map_err(|_| in_use())?;
        if self.state() != State::Offline {
            return Err(Error::Other(
                "Stop the server before restoring a backup.".into(),
            ));
        }
        let _busy = self.busy("Restoring the backup");
        backups::restore(&self.dir, name)
    }
}

fn wait_for_save(lines: &Receiver<super::console::Line>) -> bool {
    let until = Instant::now() + SAVE_WAIT;
    loop {
        let left = until.saturating_duration_since(Instant::now());
        match lines.recv_timeout(left) {
            // "Saved the world" up to 1.12.
            Ok(line) if line.text.contains("Saved the game") => return true,
            Ok(line) if line.text.contains("Saved the world") => return true,
            Ok(_) => {}
            Err(_) => return false,
        }
    }
}

fn offline() -> Error {
    Error::Other("The server is not running.".into())
}

fn wait_for_it() -> Error {
    Error::Other("Wait until the server has started or stopped.".into())
}

pub(super) fn in_use() -> Error {
    Error::Other("The server's files are in use right now. Try again in a moment.".into())
}

/// Writes commands to the process. A thread of its own: a server that hangs stops reading.
fn feed(mut stdin: ChildStdin, commands: &Receiver<String>) {
    for command in commands {
        if writeln!(stdin, "{command}")
            .and_then(|()| stdin.flush())
            .is_err()
        {
            return;
        }
    }
}

/// `Done (12.345s)! For help, type "help"`, in every version.
fn is_ready_line(line: &str) -> bool {
    line.split_once("Done (")
        .is_some_and(|(_, rest)| rest.contains(")! For help"))
}

/// Only ever called for a server whose creator accepted the EULA.
pub(super) fn write_eula(dir: &Path) -> Result<()> {
    let path = dir.join("eula.txt");
    std::fs::write(
        &path,
        "#Accepted in Arctic Launcher (https://aka.ms/MinecraftEULA)\neula=true\n",
    )
    .at(&path)
}

fn command(
    config: &ServerConfig,
    dir: &Path,
    java: &Path,
    major: u32,
    log4j: Option<&str>,
) -> Command {
    let mut cmd = Command::new(java);
    cmd.current_dir(dir).args(jvm::flags(config, major));
    if let Some(file) = log4j {
        cmd.arg(format!("-Dlog4j.configurationFile={file}"));
    }
    // Elsewhere the process itself is limited.
    if cfg!(target_os = "macos") && config.cpu_percent_cap < 100 {
        let cores = guard::cores_for(config.cpu_percent_cap, guard::cores());
        cmd.arg(format!("-XX:ActiveProcessorCount={cores}"));
    }
    cmd.args(["-jar", software::JAR, "nogui"])
        // Flags someone set for every Java on this PC could undo the limits.
        .env_remove("JAVA_TOOL_OPTIONS")
        .env_remove("JDK_JAVA_OPTIONS")
        .env_remove("_JAVA_OPTIONS")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    guard::configure(&mut cmd, config.cpu_priority, config.cpu_percent_cap);
    cmd
}

impl Inner {
    /// The port the server will use. `server.properties` may have been edited by hand: its port
    /// counts when it is free, else the manifest's is written back.
    fn sync_port(&self, server: &Server) -> Result<ServerConfig> {
        let path = server.dir.join(properties::FILE);
        let mut file = properties::Properties::load(&path)?;
        let config = server.config();
        let wanted = file
            .get("server-port")
            .and_then(|p| p.trim().parse::<u16>().ok())
            .filter(|p| *p != config.port);
        if let Some(port) = wanted
            && self.set_port(server, port).is_ok()
        {
            return Ok(server.config());
        }
        if file.get("server-port") != Some(config.port.to_string().as_str()) {
            file.set("server-port", &config.port.to_string());
            file.save(&path)?;
        }
        Ok(config)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_speed_follows_the_last_moments_and_starts_over_with_a_new_stage() {
        let start = Instant::now();
        let mut speed = Speed::default();
        let ms = |n| start + Duration::from_millis(n);
        assert_eq!(speed.at("a", ms(0), 0), 0);
        assert_eq!(speed.at("a", ms(100), 5_000), 0, "too soon to tell");
        assert_eq!(speed.at("a", ms(1000), 10_000), 10_000);
        assert_eq!(speed.at("a", ms(2000), 40_000), 20_000);
        assert_eq!(speed.at("a", ms(2100), 41_000), 20_000);
        assert_eq!(speed.at("b", ms(2200), 50), 0);
    }

    #[test]
    fn the_ready_line_is_recognized_in_every_style() {
        for line in [
            "[12:00:00 INFO]: Done (12.345s)! For help, type \"help\"",
            "2015-12-09 12:00:00 [INFO] Done (3,2s)! For help, type \"help\" or \"?\"",
            "\u{1b}[m[12:00:00] [Server thread/INFO]: Done (1.0s)! For help, type \"help\"\u{1b}[m",
        ] {
            assert!(is_ready_line(line), "{line}");
        }
        assert!(!is_ready_line(
            "[INFO]: Done preparing level \"world\" (2.1s)"
        ));
        assert!(!is_ready_line("<Steve> Done (it)"));
    }
}
