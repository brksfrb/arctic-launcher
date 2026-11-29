//! Knowing quickly that there is no internet, so a launch from files already on disk never waits
//! on a network step.
//!
//! [`detect`] tries a few well-known hosts at once with a short timeout. While the answer is
//! "offline" (for [`OFFLINE_FOR`]), the launcher's HTTP client refuses every non-local request
//! at once (see `resolver`), so each network step falls back to its cache within milliseconds
//! instead of waiting out connect timeouts and retries.

use std::io;
use std::net::{TcpStream, ToSocketAddrs};
use std::sync::{Mutex, PoisonError, mpsc};
use std::time::{Duration, Instant};

/// How long one connection attempt may take.
const CONNECT: Duration = Duration::from_millis(1500);
/// The longest the whole check takes (a name lookup that hangs cannot hold it longer).
const BUDGET: Duration = Duration::from_millis(2500);
/// How long an "offline" answer holds before requests are tried normally again.
const OFFLINE_FOR: Duration = Duration::from_secs(90);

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

/// True while the last [`detect`] found no connection (and not longer than [`OFFLINE_FOR`] ago).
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

/// Check the connection and remember the answer; true when offline. Takes at most [`BUDGET`].
/// `via` is the proxy's `host:port` when traffic goes through one: that is what has to be
/// reachable, not the internet directly.
pub fn detect(via: Option<&str>) -> bool {
    // Requests made during the check must not be refused by an earlier answer.
    set_offline(false);
    let targets: Vec<String> = match via {
        Some(proxy) => vec![proxy.to_owned()],
        None => TARGETS.iter().map(|t| (*t).to_owned()).collect(),
    };
    let offline = !any_reachable(&targets, CONNECT, BUDGET);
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

/// True as soon as one of the `host:port` targets accepts a connection; false when none does
/// within `budget`.
pub(crate) fn any_reachable(targets: &[String], connect: Duration, budget: Duration) -> bool {
    let (tx, rx) = mpsc::channel();
    for target in targets {
        let (tx, target) = (tx.clone(), target.clone());
        std::thread::spawn(move || {
            let _ = tx.send(reachable(&target, connect));
        });
    }
    drop(tx);
    let deadline = Instant::now() + budget;
    while let Some(left) = deadline.checked_duration_since(Instant::now()) {
        match rx.recv_timeout(left) {
            Ok(true) => return true,
            Ok(false) => {}
            // Every attempt has answered, or the budget is spent.
            Err(_) => return false,
        }
    }
    false
}

fn reachable(target: &str, connect: Duration) -> bool {
    target
        .to_socket_addrs()
        .map(|mut addrs| addrs.any(|addr| TcpStream::connect_timeout(&addr, connect).is_ok()))
        .unwrap_or(false)
}

/// What a refused request says (the launch looks for it to tell "never downloaded" apart).
pub(crate) const REFUSED: &str = "no internet connection (offline)";

/// The error a request gets while offline.
pub(crate) fn refused() -> io::Error {
    io::Error::new(io::ErrorKind::NetworkUnreachable, REFUSED)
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

    #[test]
    fn a_listening_target_is_online() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let target = listener.local_addr().unwrap().to_string();
        assert!(any_reachable(
            &[
                "127.0.0.1:1".to_owned(), // refused at once
                target
            ],
            Duration::from_millis(500),
            Duration::from_secs(2),
        ));
    }

    #[test]
    fn nothing_reachable_is_offline_and_quick() {
        let closed = TcpListener::bind("127.0.0.1:0").unwrap();
        let target = closed.local_addr().unwrap().to_string();
        drop(closed);
        let started = Instant::now();
        assert!(!any_reachable(
            &[target, "not a host:1".to_owned()],
            Duration::from_millis(500),
            Duration::from_secs(2),
        ));
        assert!(started.elapsed() < Duration::from_secs(2));
    }

    #[test]
    fn a_hung_lookup_cannot_hold_the_check_past_its_budget() {
        // 192.0.2.0/24 is reserved for documentation: connecting just hangs (or fails at once).
        let started = Instant::now();
        let _ = any_reachable(
            &["192.0.2.1:443".to_owned()],
            Duration::from_secs(30),
            Duration::from_millis(300),
        );
        assert!(started.elapsed() < Duration::from_secs(2));
    }

    #[test]
    fn offline_state_is_remembered_and_cleared() {
        let _guard = TEST_LOCK.lock().unwrap_or_else(PoisonError::into_inner);
        set_offline(true);
        assert!(is_offline());
        set_offline(false);
        assert!(!is_offline());
    }

    #[test]
    fn detect_through_a_proxy_checks_the_proxy() {
        let _guard = TEST_LOCK.lock().unwrap_or_else(PoisonError::into_inner);
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let up = listener.local_addr().unwrap().to_string();
        assert!(!detect(Some(&up)));
        assert!(!is_offline());
        drop(listener);
        assert!(detect(Some(&up)));
        assert!(is_offline());
        set_offline(false);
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
