//! Knowing that there is no internet, so a launch from files already on disk never waits on a
//! network step.
//!
//! The launcher always tries the normal path first. [`detect`] is only consulted right before a
//! launch, or after a login refresh failed to reach the network, and it answers "offline" only
//! when two checks agree:
//! 1. EVERY quick probe fails definitively (a failed name lookup, or "network unreachable"). A
//!    probe that connects, is refused by a host that answered, or merely times out (a captive
//!    portal, a slow link) means online.
//! 2. The real endpoints a launch needs (Mojang's version list and login, Arctic's server) also
//!    fail to connect through the launcher's own HTTP client, with its DNS fallbacks and proxy.
//!    A network that only filters DNS or rejects the public probe addresses still reaches them,
//!    so it is never taken for offline.
//!
//! The answer never turns into a process-wide refusal. A launch that found it holds an
//! [`OfflineLaunch`]: only that launch's thread (and the workers it hands its [`Context`] to)
//! refuse non-local requests at once (see `resolver`), so each of its network steps falls back
//! to its cache instead of waiting out timeouts. Logins, Modrinth, skins, update checks and other
//! launches keep using the network normally. The remembered answer is dropped when the launch
//! that used it ends, and on any successful lookup, so a retry checks again.

use std::cell::Cell;
use std::io;
use std::marker::PhantomData;
use std::net::{TcpStream, ToSocketAddrs};
use std::sync::{Mutex, PoisonError, mpsc};
use std::time::{Duration, Instant};

/// How long one connection attempt may take.
const CONNECT: Duration = Duration::from_millis(1500);
/// The longest each of the two checks takes (a name lookup that hangs cannot hold it longer, and
/// such a check counts as online).
const BUDGET: Duration = Duration::from_millis(2500);

/// Hosts that answer when the machine is online: Mojang's own (a lookup and a connection), then
/// public addresses (no lookup, for a machine whose DNS alone is broken).
const TARGETS: [&str; 4] = [
    "piston-meta.mojang.com:443",
    "api.minecraftservices.com:443",
    "1.1.1.1:443",
    "8.8.8.8:443",
];

/// What a launch needs, asked through the real HTTP client: any HTTP answer at all means online.
const ENDPOINTS: [&str; 3] = [
    crate::versions::MANIFEST_URL,
    "https://api.minecraftservices.com/",
    crate::cosmetics::DEFAULT_URL,
];

/// An answer this recent is not asked for again (the app checks just before a launch starts,
/// and the launch itself right after).
const FRESH_FOR: Duration = Duration::from_secs(10);

/// The last [`detect`] answer (true: offline) and when it was found. Only a cache of the check:
/// nothing is refused because of it.
static LAST: Memory = Memory(Mutex::new(None));

struct Memory(Mutex<Option<(Instant, bool)>>);

impl Memory {
    fn get(&self) -> Option<(Instant, bool)> {
        *self.0.lock().unwrap_or_else(PoisonError::into_inner)
    }

    fn set(&self, answer: Option<(Instant, bool)>) {
        *self.0.lock().unwrap_or_else(PoisonError::into_inner) = answer;
    }

    /// The remembered answer while fresh, else `check()`.
    fn recent_or(&self, check: impl FnOnce() -> bool) -> bool {
        match self.get() {
            Some((at, offline)) if at.elapsed() < FRESH_FOR => offline,
            _ => check(),
        }
    }

    /// Drop a remembered "offline"; true when there was one.
    fn forget_offline(&self) -> bool {
        let mut last = self.0.lock().unwrap_or_else(PoisonError::into_inner);
        let was = matches!(*last, Some((_, true)));
        if was {
            *last = None;
        }
        was
    }
}

thread_local! {
    /// True on a thread working for a launch that found no connection.
    static HERE: Cell<bool> = const { Cell::new(false) };
}

/// True when this thread works for a launch that is running without a connection.
pub fn is_offline() -> bool {
    HERE.with(Cell::get)
}

/// Whether the current thread works for an offline launch, to hand to the threads it starts.
#[derive(Clone, Copy, Debug)]
pub struct Context(bool);

/// This thread's [`Context`]; a worker thread calls [`Context::enter`] with it.
pub fn context() -> Context {
    Context(is_offline())
}

impl Context {
    /// Work for the same launch on this thread until the guard is dropped.
    #[must_use]
    pub fn enter(self) -> Entered {
        let prev = HERE.with(|here| here.replace(self.0));
        Entered {
            prev,
            _thread: PhantomData,
        }
    }
}

/// Restores the thread's previous [`Context`] when dropped.
pub struct Entered {
    prev: bool,
    // Bound to the thread that entered.
    _thread: PhantomData<*const ()>,
}

impl Drop for Entered {
    fn drop(&mut self) {
        HERE.with(|here| here.set(self.prev));
    }
}

/// One launch's view of the connection, held for its preparation. When offline, this thread's
/// requests (and its workers') are refused at once; nothing else in the process is affected.
pub struct OfflineLaunch {
    offline: bool,
    _entered: Entered,
}

impl OfflineLaunch {
    /// Check the connection (reusing an answer from the last few seconds) and scope the answer
    /// to this launch.
    pub fn begin(dirs: &crate::storage::DataDirs) -> Self {
        let offline = detect_recent(dirs);
        Self::with(offline)
    }

    fn with(offline: bool) -> Self {
        // An enclosing offline launch on this thread stays offline.
        let offline = offline || is_offline();
        Self {
            offline,
            _entered: Context(offline).enter(),
        }
    }

    pub fn is_offline(&self) -> bool {
        self.offline
    }
}

impl Drop for OfflineLaunch {
    fn drop(&mut self) {
        // A retry right after this launch checks again instead of reusing the answer.
        if self.offline {
            LAST.forget_offline();
        }
    }
}

/// A non-local name was looked up: the connection works, so a remembered "offline" is dropped.
pub fn note_success() {
    if LAST.forget_offline() {
        log::info!("internet connection is back");
    }
}

/// What one probe found.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub(crate) enum Probe {
    /// Connected, or the host answered (even by refusing): there is a network.
    Up,
    /// The lookup failed or the network is unreachable: definitely no route.
    Down,
    /// No answer yet (a timeout, a slow link, a portal that swallows packets): not proof of anything.
    Unsure,
}

/// Check the connection and remember the answer; true when offline. Takes at most twice
/// [`BUDGET`]. `via` is the proxy's `host:port` when traffic goes through one: that is what has
/// to be reachable, not the internet directly.
pub fn detect(via: Option<&str>) -> bool {
    let targets: Vec<String> = match via {
        Some(proxy) => vec![proxy.to_owned()],
        None => TARGETS.iter().map(|t| (*t).to_owned()).collect(),
    };
    let endpoints: Vec<String> = ENDPOINTS.iter().map(|e| (*e).to_owned()).collect();
    let offline = offline_by(
        &targets,
        &endpoints,
        BUDGET,
        |target| probe(target, CONNECT),
        |url| endpoint(url, BUDGET),
    );
    LAST.set(Some((Instant::now(), offline)));
    if offline {
        log::info!("no internet connection: launching from files on disk");
    }
    offline
}

/// True only when every probe target AND every endpoint fail definitively. The endpoints are
/// asked only once all probes failed.
pub(crate) fn offline_by(
    targets: &[String],
    endpoints: &[String],
    budget: Duration,
    probe: impl Fn(&str) -> Probe + Send + Sync + Clone + 'static,
    endpoint: impl Fn(&str) -> Probe + Send + Sync + Clone + 'static,
) -> bool {
    all_down(targets, budget, probe) && all_down(endpoints, budget, endpoint)
}

/// [`detect`] for this profile's proxy settings.
pub fn detect_for(dirs: &crate::storage::DataDirs) -> bool {
    let proxy = crate::proxy::ProxySettings::load(dirs);
    detect(proxy_address(Some(&proxy)).as_deref())
}

/// [`detect_for`], unless that was done within the last few seconds; returns whether offline.
#[cfg(not(test))]
pub fn detect_recent(dirs: &crate::storage::DataDirs) -> bool {
    LAST.recent_or(|| detect_for(dirs))
}

/// Unit tests never probe the real network: they say what the check finds (see
/// [`assume_offline`]).
#[cfg(test)]
pub fn detect_recent(_dirs: &crate::storage::DataDirs) -> bool {
    TEST_ANSWER.with(Cell::get)
}

/// The proxy to check instead of the internet: the launcher's own setting, else one from the
/// environment (`ALL_PROXY`, `HTTPS_PROXY`) or the OS that the HTTP client also honors.
pub fn proxy_address(settings: Option<&crate::proxy::ProxySettings>) -> Option<String> {
    if let Some(proxy) = settings.and_then(crate::proxy::ProxySettings::active) {
        return Some(format!("{}:{}", proxy.host.trim(), proxy.port));
    }
    if let Some(env) = ureq::Proxy::try_from_env() {
        return Some(format!("{}:{}", env.host(), env.port()));
    }
    super::sysproxy::host_port()
}

/// True only when EVERY item is [`Probe::Down`] within `budget`. One that answers, one that is
/// unsure, or one still waiting when the budget is spent means online. Each runs on a thread of
/// its own, outside any launch's [`Context`].
pub(crate) fn all_down(
    items: &[String],
    budget: Duration,
    check: impl Fn(&str) -> Probe + Send + Sync + Clone + 'static,
) -> bool {
    let (tx, rx) = mpsc::channel();
    for item in items {
        let (tx, item, check) = (tx.clone(), item.clone(), check.clone());
        std::thread::spawn(move || {
            let _ = tx.send(check(&item));
        });
    }
    drop(tx);
    let deadline = Instant::now() + budget;
    let mut down = 0;
    while down < items.len() {
        let Some(left) = deadline.checked_duration_since(Instant::now()) else {
            return false;
        };
        match rx.recv_timeout(left) {
            Ok(Probe::Down) => down += 1,
            Ok(Probe::Up | Probe::Unsure) | Err(_) => return false,
        }
    }
    !items.is_empty()
}

fn probe(target: &str, connect: Duration) -> Probe {
    let addrs = match target.to_socket_addrs() {
        Ok(addrs) => addrs.collect::<Vec<_>>(),
        // A failed lookup: no DNS answer at all.
        Err(_) => return Probe::Down,
    };
    if addrs.is_empty() {
        return Probe::Down;
    }
    let mut result = Probe::Down;
    for addr in addrs {
        match TcpStream::connect_timeout(&addr, connect) {
            Ok(_) => return Probe::Up,
            Err(e) => match connect_failure(&e) {
                Probe::Down => {}
                other => result = other,
            },
        }
    }
    result
}

/// One endpoint asked through the launcher's HTTP client (its DNS fallbacks, remembered
/// addresses and proxy). Any HTTP status is an answer.
fn endpoint(url: &str, budget: Duration) -> Probe {
    let result = super::agent()
        .head(url)
        .config()
        .timeout_global(Some(budget))
        .build()
        .call();
    match result {
        Ok(_) | Err(ureq::Error::StatusCode(_)) => Probe::Up,
        Err(e) => endpoint_failure(&crate::Error::from(e)),
    }
}

/// How to read a failed endpoint request: only failing to reach the host at all is "down".
fn endpoint_failure(e: &crate::Error) -> Probe {
    if e.is_connect_failure() {
        Probe::Down
    } else {
        Probe::Unsure
    }
}

/// How to read a failed connect: only "no route" kinds are proof of no network. A refusal means
/// a host answered; a timeout (or anything unfamiliar) proves nothing.
fn connect_failure(e: &io::Error) -> Probe {
    use io::ErrorKind::{AddrNotAvailable, HostUnreachable, NetworkDown, NetworkUnreachable};
    match e.kind() {
        NetworkUnreachable | HostUnreachable | NetworkDown | AddrNotAvailable => Probe::Down,
        io::ErrorKind::ConnectionRefused | io::ErrorKind::ConnectionReset => Probe::Up,
        _ => Probe::Unsure,
    }
}

/// What a refused request says (the launch looks for it to tell "never downloaded" apart).
pub(crate) const REFUSED: &str = "no internet connection (offline)";

/// The error a request gets while offline.
pub(crate) fn refused() -> io::Error {
    io::Error::new(io::ErrorKind::NetworkUnreachable, REFUSED)
}

/// True for an error that is a request this offline launch refused.
pub(crate) fn is_refused(e: &crate::Error) -> bool {
    is_offline() && e.chain().contains(REFUSED)
}

/// True for a name that is this machine: never refused, whatever the state.
pub(crate) fn is_local_host(host: &str) -> bool {
    let host = host.trim_start_matches('[').trim_end_matches(']');
    host.eq_ignore_ascii_case("localhost")
        || host
            .parse::<std::net::IpAddr>()
            .is_ok_and(|ip| ip.is_loopback())
}

#[cfg(test)]
thread_local! {
    static TEST_ANSWER: Cell<bool> = const { Cell::new(false) };
}

/// In a unit test: make [`detect_recent`] on this thread find `offline`, and run this thread as
/// an offline launch's while the guard lives.
#[cfg(test)]
pub(crate) fn assume_offline() -> Entered {
    TEST_ANSWER.with(|answer| answer.set(true));
    Context(true).enter()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;
    use std::sync::Arc;
    use std::sync::atomic::{AtomicUsize, Ordering};

    fn names(items: &[&str]) -> Vec<String> {
        items.iter().map(|i| (*i).to_owned()).collect()
    }

    /// A fake check: "up", "down" or "unsure" by name; "hang" never answers.
    fn fake(item: &str) -> Probe {
        match item {
            "up" => Probe::Up,
            "down" => Probe::Down,
            "unsure" => Probe::Unsure,
            _ => loop {
                std::thread::park();
            },
        }
    }

    const LONG: Duration = Duration::from_secs(60);

    #[test]
    fn offline_only_when_every_probe_and_every_endpoint_fail() {
        let down = names(&["down", "down", "down"]);
        assert!(offline_by(&down, &down, LONG, fake, fake));
        // One probe answers: online, and the endpoints are not even asked.
        let asked = Arc::new(AtomicUsize::new(0));
        let counted = {
            let asked = asked.clone();
            move |item: &str| {
                asked.fetch_add(1, Ordering::Relaxed);
                fake(item)
            }
        };
        assert!(!offline_by(
            &names(&["down", "up"]),
            &down,
            LONG,
            fake,
            counted
        ));
        assert_eq!(asked.load(Ordering::Relaxed), 0);
        // Every probe failed (DNS filtered, ICMP rejects) but a real endpoint answers: online.
        assert!(!offline_by(
            &down,
            &names(&["down", "up", "down"]),
            LONG,
            fake,
            fake
        ));
        assert!(!offline_by(
            &down,
            &names(&["down", "unsure"]),
            LONG,
            fake,
            fake
        ));
        // Nothing to ask proves nothing.
        assert!(!offline_by(&[], &down, LONG, fake, fake));
    }

    #[test]
    fn an_unsure_or_silent_target_is_never_proof_of_offline() {
        assert!(!all_down(&names(&["down", "unsure"]), LONG, fake));
        // A check that never answers runs out of budget: online.
        assert!(!all_down(
            &names(&["down", "hang"]),
            Duration::from_millis(50),
            fake
        ));
    }

    #[test]
    fn a_local_listener_is_up_and_failed_endpoints_read_conservatively() {
        // Loopback only: no outside network.
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let target = listener.local_addr().unwrap().to_string();
        assert_eq!(probe(&target, Duration::from_secs(5)), Probe::Up);
        let http = |m: &str| endpoint_failure(&crate::Error::Http(m.into()));
        assert_eq!(
            http("io: failed to lookup address information"),
            Probe::Down
        );
        assert_eq!(
            http("io: Network is unreachable (os error 101)"),
            Probe::Down
        );
        assert_eq!(http(REFUSED), Probe::Down);
        assert_eq!(http("timeout: global"), Probe::Unsure);
        assert_eq!(http("tls: bad certificate"), Probe::Unsure);
    }

    #[test]
    fn connect_failures_are_read_conservatively() {
        use io::ErrorKind::*;
        let kind = |k| connect_failure(&io::Error::from(k));
        assert_eq!(kind(NetworkUnreachable), Probe::Down);
        assert_eq!(kind(HostUnreachable), Probe::Down);
        assert_eq!(kind(ConnectionRefused), Probe::Up);
        assert_eq!(kind(TimedOut), Probe::Unsure);
        assert_eq!(kind(WouldBlock), Probe::Unsure);
        assert_eq!(kind(Other), Probe::Unsure);
    }

    #[test]
    fn the_offline_answer_belongs_to_one_launch_thread() {
        let launch = OfflineLaunch::with(true);
        assert!(launch.is_offline() && is_offline());
        // A worker handed the launch's context is offline too; any other thread is not.
        let ctx = context();
        assert!(
            std::thread::spawn(move || {
                let _entered = ctx.enter();
                is_offline()
            })
            .join()
            .unwrap()
        );
        assert!(!std::thread::spawn(is_offline).join().unwrap());
        // A second launch on another thread finds the network and ends without touching this one.
        std::thread::spawn(|| {
            let other = OfflineLaunch::with(false);
            assert!(!other.is_offline() && !is_offline());
        })
        .join()
        .unwrap();
        assert!(is_offline());
        // A nested launch on the same thread stays offline and leaves it so.
        drop(OfflineLaunch::with(false));
        assert!(is_offline());
        drop(launch);
        assert!(!is_offline());
    }

    #[test]
    fn the_remembered_answer_is_reused_briefly_and_dropped_by_a_working_lookup() {
        let memory = Memory(Mutex::new(None));
        let checked = std::cell::Cell::new(0);
        let check = || {
            checked.set(checked.get() + 1);
            false
        };
        // Fresh: reused without a new check.
        memory.set(Some((Instant::now(), true)));
        assert!(memory.recent_or(check));
        assert_eq!(checked.get(), 0);
        // Dropped (the launch ended, or a lookup worked): a retry checks again at once.
        assert!(memory.forget_offline());
        assert!(!memory.recent_or(check));
        assert_eq!(checked.get(), 1);
        // A remembered "online" is not dropped, an old answer is not reused.
        memory.set(Some((Instant::now(), false)));
        assert!(!memory.forget_offline());
        memory.set(Some((
            Instant::now() - FRESH_FOR - Duration::from_secs(1),
            true,
        )));
        assert!(!memory.recent_or(check));
        assert_eq!(checked.get(), 2);
    }

    #[test]
    fn an_offline_launch_ending_drops_the_global_answer() {
        // Other tests only ever clear the global answer, so this stays true however they run.
        LAST.set(Some((Instant::now(), true)));
        drop(OfflineLaunch::with(true));
        assert!(LAST.get().is_none());
    }

    #[test]
    fn requests_are_refused_at_once_on_an_offline_launch_thread() {
        let _offline = assume_offline();
        let json = crate::net::get_json::<serde_json::Value>("https://piston-meta.mojang.com/x");
        let download = crate::net::download_all(
            "t",
            vec![crate::net::DownloadJob {
                url: "https://libraries.minecraft.net/a.jar".into(),
                dest: std::env::temp_dir().join("arctic-offline-test-never-written.jar"),
                sha1: None,
                size: None,
                lzma: None,
                md5: None,
            }],
            &|_| {},
        );
        let text = json.unwrap_err().chain();
        assert!(text.contains(REFUSED), "{text}");
        // The download workers were handed the launch's context: refused too, not tried.
        let text = download.unwrap_err().chain();
        assert!(text.contains(REFUSED), "{text}");
    }

    #[test]
    fn local_hosts_are_never_refused() {
        assert!(is_local_host("localhost"));
        assert!(is_local_host("127.0.0.1"));
        assert!(is_local_host("[::1]"));
        assert!(!is_local_host("piston-meta.mojang.com"));
        assert!(!is_local_host("1.1.1.1"));
    }
}
