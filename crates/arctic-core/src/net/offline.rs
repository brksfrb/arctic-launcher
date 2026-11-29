//! Knowing that there is no internet, so a launch from files already on disk never waits on a
//! network step.
//!
//! The launcher always tries the normal path first. [`detect`] is only consulted after a
//! request failed or right before a launch, and it answers "offline" only when EVERY probe fails
//! definitively (a failed name lookup, or "network unreachable"). A probe that connects, is
//! refused by a host that answered, or merely times out (a captive portal, a slow link) means
//! online. The "offline" answer is short-lived and scoped to the launch that found it (see
//! [`Scope`]): it ends when that launch's preparation ends, after [`OFFLINE_FOR`], and on any
//! successful request. While it holds, the HTTP client refuses non-local requests at once (see
//! `resolver`), so each network step falls back to its cache instead of waiting out timeouts.

use std::io;
use std::net::{TcpStream, ToSocketAddrs};
use std::sync::{Mutex, PoisonError, mpsc};
use std::time::{Duration, Instant};

/// How long one connection attempt may take.
const CONNECT: Duration = Duration::from_millis(1500);
/// The longest the whole check takes (a name lookup that hangs cannot hold it longer, and such a
/// check counts as online).
const BUDGET: Duration = Duration::from_millis(2500);
/// The longest an "offline" answer holds: a safety net, in case nothing else clears it.
const OFFLINE_FOR: Duration = Duration::from_secs(30);

/// Hosts that answer when the machine is online: Mojang's own (a lookup and a connection), then
/// public addresses (no lookup, for a machine whose DNS alone is broken).
const TARGETS: [&str; 4] = [
    "piston-meta.mojang.com:443",
    "api.minecraftservices.com:443",
    "1.1.1.1:443",
    "8.8.8.8:443",
];

/// An answer this recent is not asked for again (the app checks just before a launch starts).
const FRESH_FOR: Duration = Duration::from_secs(10);

static OFFLINE_SINCE: Mutex<Option<Instant>> = Mutex::new(None);
static CHECKED_AT: Mutex<Option<Instant>> = Mutex::new(None);

/// True while the last [`detect`] found no connection and nothing has cleared that since.
pub fn is_offline() -> bool {
    let mut since = OFFLINE_SINCE.lock().unwrap_or_else(PoisonError::into_inner);
    match *since {
        Some(at) if at.elapsed() < OFFLINE_FOR => true,
        Some(_) => {
            *since = None;
            false
        }
        None => false,
    }
}

/// Force the state (a test, or a caller that learned it another way).
pub fn set_offline(offline: bool) {
    *OFFLINE_SINCE.lock().unwrap_or_else(PoisonError::into_inner) = offline.then(Instant::now);
}

/// A request got through: the connection works, so any "offline" answer ends.
pub fn note_success() {
    let mut since = OFFLINE_SINCE.lock().unwrap_or_else(PoisonError::into_inner);
    if since.take().is_some() {
        log::info!("internet connection is back");
    }
}

/// Ends the "offline" answer when dropped: held for the length of one launch's preparation, so
/// the answer never outlives the launch that found it.
pub struct Scope;

impl Drop for Scope {
    fn drop(&mut self) {
        set_offline(false);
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

/// Check the connection and remember the answer; true when offline. Takes at most [`BUDGET`].
/// `via` is the proxy's `host:port` when traffic goes through one: that is what has to be
/// reachable, not the internet directly.
pub fn detect(via: Option<&str>) -> bool {
    let targets: Vec<String> = match via {
        Some(proxy) => vec![proxy.to_owned()],
        None => TARGETS.iter().map(|t| (*t).to_owned()).collect(),
    };
    // The answer replaces the old one in one step: nothing sees a half-way "online".
    let offline = all_down(&targets, CONNECT, BUDGET);
    set_offline(offline);
    *CHECKED_AT.lock().unwrap_or_else(PoisonError::into_inner) = Some(Instant::now());
    if offline {
        log::info!("no internet connection: launching from files on disk");
    }
    offline
}

/// [`detect`] for this profile's proxy settings.
pub fn detect_for(dirs: &crate::storage::DataDirs) -> bool {
    let proxy = crate::proxy::ProxySettings::load(dirs);
    detect(proxy_address(Some(&proxy)).as_deref())
}

/// [`detect_for`], unless that was done within the last few seconds; returns whether offline.
/// Once the recent answer has expired the connection is checked again, so an old "offline"
/// never carries over.
pub fn detect_recent(dirs: &crate::storage::DataDirs) -> bool {
    let fresh = CHECKED_AT
        .lock()
        .unwrap_or_else(PoisonError::into_inner)
        .is_some_and(|at| at.elapsed() < FRESH_FOR);
    if fresh {
        is_offline()
    } else {
        detect_for(dirs)
    }
}

/// The proxy to check instead of the internet: the launcher's own setting, else one from the
/// environment (`ALL_PROXY`, `HTTPS_PROXY`) that the HTTP client also honors.
pub fn proxy_address(settings: Option<&crate::proxy::ProxySettings>) -> Option<String> {
    if let Some(proxy) = settings.and_then(crate::proxy::ProxySettings::active) {
        return Some(format!("{}:{}", proxy.host.trim(), proxy.port));
    }
    let env = ureq::Proxy::try_from_env()?;
    Some(format!("{}:{}", env.host(), env.port()))
}

/// True only when EVERY `host:port` target fails definitively within `budget`. One that
/// connects, or one still waiting when the budget is spent, means online.
pub(crate) fn all_down(targets: &[String], connect: Duration, budget: Duration) -> bool {
    let (tx, rx) = mpsc::channel();
    for target in targets {
        let (tx, target) = (tx.clone(), target.clone());
        std::thread::spawn(move || {
            let _ = tx.send(probe(&target, connect));
        });
    }
    drop(tx);
    let deadline = Instant::now() + budget;
    let mut down = 0;
    while down < targets.len() {
        let Some(left) = deadline.checked_duration_since(Instant::now()) else {
            return false;
        };
        match rx.recv_timeout(left) {
            Ok(Probe::Down) => down += 1,
            Ok(Probe::Up | Probe::Unsure) | Err(_) => return false,
        }
    }
    !targets.is_empty()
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

/// True for an error that is a request refused for lack of a connection.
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

/// Serializes tests that change the process-wide state.
#[cfg(test)]
pub(crate) static TEST_LOCK: Mutex<()> = Mutex::new(());

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;

    fn bad_name() -> String {
        "not a host:1".to_owned()
    }

    #[test]
    fn one_reachable_target_means_online() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let target = listener.local_addr().unwrap().to_string();
        assert!(!all_down(
            &[bad_name(), target],
            Duration::from_millis(500),
            Duration::from_secs(2),
        ));
    }

    #[test]
    fn only_failed_lookups_everywhere_is_offline_and_quick() {
        let started = Instant::now();
        assert!(all_down(
            &[bad_name(), "also not a host:2".to_owned()],
            Duration::from_millis(500),
            Duration::from_secs(2),
        ));
        assert!(started.elapsed() < Duration::from_secs(2));
    }

    #[test]
    fn a_host_that_refuses_the_connection_is_online() {
        // Something answered (with a refusal): that is a working network.
        let closed = TcpListener::bind("127.0.0.1:0").unwrap();
        let target = closed.local_addr().unwrap().to_string();
        drop(closed);
        assert!(!all_down(
            &[target, bad_name()],
            Duration::from_millis(500),
            Duration::from_secs(2),
        ));
    }

    #[test]
    fn a_slow_or_silent_target_is_never_proof_of_offline() {
        // 192.0.2.0/24 is reserved for documentation: connecting just hangs (or fails at once).
        let started = Instant::now();
        let offline = all_down(
            &["192.0.2.1:443".to_owned(), bad_name()],
            Duration::from_secs(30),
            Duration::from_millis(300),
        );
        assert!(!offline);
        assert!(started.elapsed() < Duration::from_secs(2));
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
    fn offline_state_is_cleared_by_success_scope_and_expiry() {
        let _guard = TEST_LOCK.lock().unwrap_or_else(PoisonError::into_inner);
        set_offline(true);
        assert!(is_offline());
        note_success();
        assert!(!is_offline());
        set_offline(true);
        drop(Scope);
        assert!(!is_offline());
        // Past its lifetime the answer is gone on its own.
        *OFFLINE_SINCE.lock().unwrap() =
            Some(Instant::now() - OFFLINE_FOR - Duration::from_secs(1));
        assert!(!is_offline());
    }

    #[test]
    fn detect_replaces_the_answer_without_a_false_gap() {
        let _guard = TEST_LOCK.lock().unwrap_or_else(PoisonError::into_inner);
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let up = listener.local_addr().unwrap().to_string();
        set_offline(true);
        // Another thread watching during the check never sees "online" while the answer is "offline".
        let stop = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
        let seen_online = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
        let watcher = {
            let (stop, seen) = (stop.clone(), seen_online.clone());
            std::thread::spawn(move || {
                while !stop.load(std::sync::atomic::Ordering::Relaxed) {
                    if !is_offline() {
                        seen.store(true, std::sync::atomic::Ordering::Relaxed);
                    }
                }
            })
        };
        assert!(detect(Some(&bad_name())));
        stop.store(true, std::sync::atomic::Ordering::Relaxed);
        watcher.join().unwrap();
        assert!(!seen_online.load(std::sync::atomic::Ordering::Relaxed));
        assert!(is_offline());
        assert!(!detect(Some(&up)));
        assert!(!is_offline());
    }

    #[test]
    fn requests_are_refused_at_once_while_offline() {
        let _guard = TEST_LOCK.lock().unwrap_or_else(PoisonError::into_inner);
        set_offline(true);
        let started = Instant::now();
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
        set_offline(false);
        let text = json.unwrap_err().chain();
        assert!(text.contains(REFUSED), "{text}");
        assert!(download.is_err());
        // Neither waited on a connect timeout or a retry delay.
        assert!(
            started.elapsed() < Duration::from_secs(5),
            "{:?}",
            started.elapsed()
        );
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
