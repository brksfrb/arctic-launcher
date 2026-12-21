//! Retry and IPv4 fallback for the launcher's small API requests (sign-in, manifests, JSON).
//!
//! Some networks reset connections (Windows error 10054) on one path and not another: a broken
//! IPv6 route a browser silently skips (it falls back to IPv4), a middlebox, a flaky link. When a
//! request fails with a transport error (a reset, an aborted or closed connection, a connection
//! that could not be made), it is tried once more over IPv4 only when the host has IPv6
//! addresses too, and a reset is retried up to twice more after a short pause.
//!
//! What is *not* retried: HTTP status errors, timeouts, requests refused because the launcher is
//! offline, and anything else that is not a transport failure.
//!
//! Retrying a POST is safe here because only a failure before any response arrived is retried
//! (the caller reads the body outside [`run`]). The calls made this way are idempotent in effect:
//! Xbox/XSTS/Minecraft logins just issue a new token, a refresh token or device code can be used
//! again, and an authorization code is exchanged once: when the connection dies after the server
//! used it, the repeat answers `invalid_grant`, the same sign-in failure the user would see anyway.

use std::io::ErrorKind;
use std::time::Duration;

use super::sysproxy::ProxySource;
use crate::{Error, Result};

/// What a request is for, for error messages and logs.
#[derive(Debug, Clone, Copy)]
pub(crate) struct Step {
    /// "Microsoft sign-in", "Xbox Live sign-in", ...
    pub service: &'static str,
    /// "token exchange", "xsts", "version manifest", ...
    pub name: &'static str,
}

impl Step {
    pub(crate) const fn new(service: &'static str, name: &'static str) -> Self {
        Self { service, name }
    }
}

/// The step for JSON documents with no better name.
pub(crate) const METADATA: Step = Step::new("Request", "metadata");

#[derive(Debug, Clone)]
pub(crate) struct Policy {
    /// Pauses before the repeats after a reset (also how many there are).
    pub backoffs: Vec<Duration>,
}

impl Policy {
    pub(crate) fn standard() -> Self {
        Self {
            backoffs: vec![Duration::from_millis(250), Duration::from_millis(750)],
        }
    }
}

/// A failure that may be a path problem rather than a verdict from the server.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Transport {
    /// The connection was reset, aborted, cut off or closed early.
    Reset,
    /// No connection could be made.
    Connect,
}

pub(crate) fn classify(e: &ureq::Error) -> Option<Transport> {
    match e {
        ureq::Error::Io(io) => match io.kind() {
            ErrorKind::ConnectionReset
            | ErrorKind::ConnectionAborted
            | ErrorKind::UnexpectedEof
            | ErrorKind::BrokenPipe => Some(Transport::Reset),
            _ => None,
        },
        ureq::Error::ConnectionFailed => Some(Transport::Connect),
        _ => None,
    }
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub(crate) struct State {
    pub backoffs_used: usize,
    pub ipv4_used: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Next {
    /// Again, over IPv4 only.
    Ipv4,
    /// Again after this pause.
    After(Duration),
    Stop,
}

/// The IPv4 try comes first (and only with IPv6 in the picture and no proxy resolving the name);
/// resets are then repeated with the pauses of the policy.
pub(crate) fn decide(
    failure: Transport,
    has_ipv6: bool,
    via_proxy: bool,
    state: State,
    policy: &Policy,
) -> Next {
    if !state.ipv4_used && has_ipv6 && !via_proxy {
        return Next::Ipv4;
    }
    if failure == Transport::Reset
        && let Some(pause) = policy.backoffs.get(state.backoffs_used)
    {
        return Next::After(*pause);
    }
    Next::Stop
}

pub(crate) fn host_of(url: &str) -> String {
    url.parse::<ureq::http::Uri>()
        .ok()
        .and_then(|u| u.host().map(str::to_owned))
        .unwrap_or_else(|| "unknown host".into())
}

/// `raw_os_error` and kind of a failure, for logs.
fn io_facts(e: &ureq::Error) -> (String, Option<i32>) {
    match e {
        ureq::Error::Io(io) => (format!("{:?}", io.kind()), io.raw_os_error()),
        ureq::Error::ConnectionFailed => ("ConnectionFailed".into(), None),
        _ => ("Other".into(), None),
    }
}

/// One log line for a failed attempt. Only the host is named, never the URL.
pub(crate) fn failure_line(
    step: Step,
    host: &str,
    ipv4_only: bool,
    proxy: Option<ProxySource>,
    kind: &str,
    os_error: Option<i32>,
    next: &str,
) -> String {
    format!(
        "{} ({}): request to {host} failed [family={}, proxy={}, kind={kind}, os_error={}]; {next}",
        step.service,
        step.name,
        if ipv4_only { "IPv4" } else { "default" },
        proxy.map_or("none", ProxySource::label),
        os_error.map_or_else(|| "none".to_owned(), |c| c.to_string()),
    )
}

/// The message the user sees for a transport failure.
pub(crate) fn final_message(
    step: Step,
    host: &str,
    cause: &str,
    retries: usize,
    ipv4: bool,
) -> String {
    format!(
        "{} failed at {host} ({}): {cause}{}",
        step.service,
        step.name,
        tried(retries, ipv4)
    )
}

/// "; retried 2x and over IPv4" and the like (empty when nothing was retried).
fn tried(retries: usize, ipv4: bool) -> String {
    match (retries, ipv4) {
        (0, false) => String::new(),
        (0, true) => "; retried over IPv4".to_owned(),
        (n, false) => format!("; retried {n}x"),
        (n, true) => format!("; retried {n}x and over IPv4"),
    }
}

/// Send a request with the retry rules above. `send` runs the request (and, for GETs, reads the
/// body) with the agent it is given.
pub(crate) fn run<T>(
    step: Step,
    url: &str,
    send: impl Fn(&ureq::Agent) -> std::result::Result<T, ureq::Error>,
) -> Result<T> {
    run_with(&Policy::standard(), &super::route(), step, url, send)
}

pub(crate) fn run_with<T>(
    policy: &Policy,
    route: &super::Route,
    step: Step,
    url: &str,
    send: impl Fn(&ureq::Agent) -> std::result::Result<T, ureq::Error>,
) -> Result<T> {
    let host = host_of(url);
    let pair = route.pair_for(&host);
    let proxy = route.proxy_for(&host);
    let mut state = State::default();
    loop {
        let agent = if state.ipv4_used {
            &pair.ipv4
        } else {
            &pair.any
        };
        let e = match send(agent) {
            Ok(v) => return Ok(v),
            Err(e) => e,
        };
        let Some(failure) = classify(&e) else {
            return Err(plain_error(step, &host, e, &state));
        };
        let (kind, os) = io_facts(&e);
        let next = if super::offline::is_offline() {
            Next::Stop
        } else {
            decide(
                failure,
                super::resolver::has_ipv6(&host),
                proxy.is_some(),
                state,
                policy,
            )
        };
        let what = match next {
            Next::Ipv4 => "trying again over IPv4".to_owned(),
            Next::After(p) => format!("trying again in {} ms", p.as_millis()),
            Next::Stop => "giving up".to_owned(),
        };
        log::warn!(
            "{}",
            failure_line(step, &host, state.ipv4_used, proxy, &kind, os, &what)
        );
        match next {
            Next::Stop => {
                let Error::Http(cause) = Error::from(e) else {
                    unreachable!("a ureq error converts to Error::Http")
                };
                return Err(Error::Http(final_message(
                    step,
                    &host,
                    &cause,
                    state.backoffs_used,
                    state.ipv4_used,
                )));
            }
            Next::Ipv4 => state.ipv4_used = true,
            Next::After(pause) => {
                state.backoffs_used += 1;
                std::thread::sleep(pause);
            }
        }
    }
}

/// Errors that are not path problems keep their old text, plus the host for the ones that fail to
/// reach it.
fn plain_error(step: Step, host: &str, e: ureq::Error, state: &State) -> Error {
    let named = matches!(
        e,
        ureq::Error::Io(_)
            | ureq::Error::Timeout(_)
            | ureq::Error::HostNotFound
            | ureq::Error::ConnectionFailed
    );
    let error = super::download::request_error(e);
    match error {
        // A refusal while offline keeps its exact text (the launch looks for it).
        // After a retry the text says what was tried (an IPv4-only retry can end in "host not found").
        Error::Http(cause) if named && !cause.contains(super::offline::REFUSED) => Error::Http(
            final_message(step, host, &cause, state.backoffs_used, state.ipv4_used),
        ),
        other => other,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn policy() -> Policy {
        Policy::standard()
    }

    #[test]
    fn only_transport_errors_qualify() {
        let io = |k| ureq::Error::Io(std::io::Error::from(k));
        for k in [
            ErrorKind::ConnectionReset,
            ErrorKind::ConnectionAborted,
            ErrorKind::UnexpectedEof,
            ErrorKind::BrokenPipe,
        ] {
            assert_eq!(classify(&io(k)), Some(Transport::Reset), "{k:?}");
        }
        assert_eq!(
            classify(&ureq::Error::ConnectionFailed),
            Some(Transport::Connect)
        );
        assert_eq!(classify(&io(ErrorKind::TimedOut)), None);
        assert_eq!(classify(&io(ErrorKind::PermissionDenied)), None);
        assert_eq!(classify(&ureq::Error::StatusCode(500)), None);
        assert_eq!(classify(&ureq::Error::HostNotFound), None);
        // The offline refusal is a NetworkUnreachable error and is never retried.
        assert_eq!(
            classify(&ureq::Error::Io(super::super::offline::refused())),
            None
        );
    }

    #[test]
    fn ipv4_comes_first_and_only_with_ipv6_and_no_proxy() {
        let s = State::default();
        assert_eq!(
            decide(Transport::Reset, true, false, s, &policy()),
            Next::Ipv4
        );
        assert_eq!(
            decide(Transport::Connect, true, false, s, &policy()),
            Next::Ipv4
        );
        // No IPv6 for the host: straight to the reset retries.
        assert_eq!(
            decide(Transport::Reset, false, false, s, &policy()),
            Next::After(Duration::from_millis(250))
        );
        // A proxy resolves the name itself.
        assert_eq!(
            decide(Transport::Reset, true, true, s, &policy()),
            Next::After(Duration::from_millis(250))
        );
    }

    #[test]
    fn a_connect_failure_is_not_repeated_without_ipv6() {
        assert_eq!(
            decide(
                Transport::Connect,
                false,
                false,
                State::default(),
                &policy()
            ),
            Next::Stop
        );
    }

    #[test]
    fn resets_are_repeated_twice_then_stop() {
        let mut s = State {
            ipv4_used: true,
            backoffs_used: 0,
        };
        assert_eq!(
            decide(Transport::Reset, true, false, s, &policy()),
            Next::After(Duration::from_millis(250))
        );
        s.backoffs_used = 1;
        assert_eq!(
            decide(Transport::Reset, true, false, s, &policy()),
            Next::After(Duration::from_millis(750))
        );
        s.backoffs_used = 2;
        assert_eq!(
            decide(Transport::Reset, true, false, s, &policy()),
            Next::Stop
        );
    }

    #[test]
    fn a_connect_failure_costs_at_most_two_attempts() {
        // A host with IPv6 whose connections cannot be made: the default try, then one IPv4 try
        // (no pauses for connect failures), so at most 2 x CONNECT_TIMEOUT (20 s) in the worst case.
        let mut s = State::default();
        let mut attempts = 1;
        while let next @ (Next::Ipv4 | Next::After(_)) =
            decide(Transport::Connect, true, false, s, &policy())
        {
            attempts += 1;
            match next {
                Next::Ipv4 => s.ipv4_used = true,
                _ => s.backoffs_used += 1,
            }
        }
        assert_eq!(attempts, 2);
        assert!(attempts * super::super::CONNECT_TIMEOUT <= Duration::from_secs(20));
    }

    #[test]
    fn the_added_wait_is_bounded() {
        let total: Duration = policy().backoffs.iter().sum();
        assert!(total <= Duration::from_secs(1));
    }

    #[test]
    fn user_message_names_host_step_and_what_was_tried() {
        let step = Step::new("Microsoft sign-in", "token exchange");
        let m = final_message(
            step,
            "login.microsoftonline.com",
            "io: connection reset (os error 10054)",
            2,
            true,
        );
        assert_eq!(
            m,
            "Microsoft sign-in failed at login.microsoftonline.com (token exchange): io: \
             connection reset (os error 10054); retried 2x and over IPv4"
        );
        assert!(final_message(step, "h", "c", 0, false).ends_with("(token exchange): c"));
        assert!(final_message(step, "h", "c", 0, true).ends_with("; retried over IPv4"));
        assert!(final_message(step, "h", "c", 2, false).ends_with("; retried 2x"));
    }

    #[test]
    fn logs_name_the_host_only() {
        let url = "https://login.microsoftonline.com/consumers/oauth2/v2.0/token?code=M.R3_secretcode&x=1";
        let host = host_of(url);
        assert_eq!(host, "login.microsoftonline.com");
        let line = failure_line(
            Step::new("Microsoft sign-in", "token exchange"),
            &host,
            true,
            Some(ProxySource::System),
            "ConnectionReset",
            Some(10054),
            "giving up",
        );
        assert!(line.contains("login.microsoftonline.com"));
        assert!(line.contains("os_error=10054") && line.contains("proxy=system"));
        assert!(line.contains("family=IPv4") && line.contains("ConnectionReset"));
        for secret in ["secretcode", "code=", "/token", "oauth2"] {
            assert!(!line.contains(secret), "{secret}");
        }
        assert_eq!(host_of("not a url"), "unknown host");
    }

    #[test]
    fn plain_errors_keep_status_and_refusal_text() {
        let step = Step::new("Request", "metadata");
        assert!(
            plain_error(step, "h", ureq::Error::StatusCode(404), &State::default())
                .to_string()
                .contains("404")
        );
        let refused = ureq::Error::Io(super::super::offline::refused());
        let text = plain_error(step, "h", refused, &State::default()).to_string();
        assert!(text.contains(super::super::offline::REFUSED));
        assert!(!text.contains("failed at"));
        let timeout = plain_error(
            step,
            "mojang.example",
            ureq::Error::HostNotFound,
            &State::default(),
        )
        .to_string();
        assert!(timeout.contains("failed at mojang.example"));
        assert!(!timeout.contains("retried"));
        // An IPv4-only retry that ends in "host not found" still says it was retried.
        let after = State {
            backoffs_used: 0,
            ipv4_used: true,
        };
        let text =
            plain_error(step, "mojang.example", ureq::Error::HostNotFound, &after).to_string();
        assert!(text.ends_with("; retried over IPv4"), "{text}");
    }

    /// A server that accepts and drops every connection without answering.
    fn dropping_server() -> (u16, std::sync::Arc<std::sync::atomic::AtomicUsize>) {
        use std::sync::atomic::{AtomicUsize, Ordering};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let count = std::sync::Arc::new(AtomicUsize::new(0));
        let seen = count.clone();
        std::thread::spawn(move || {
            for stream in listener.incoming().flatten() {
                seen.fetch_add(1, Ordering::SeqCst);
                drop(stream);
            }
        });
        (port, count)
    }

    #[test]
    fn a_connection_that_is_dropped_is_tried_three_times_then_reported() {
        use std::sync::atomic::Ordering;
        let (port, count) = dropping_server();
        let url = format!("http://127.0.0.1:{port}/x?code=topsecret");
        let policy = Policy {
            backoffs: vec![Duration::ZERO, Duration::ZERO],
        };
        let route = super::super::Route::new(None, None);
        let step = Step::new("Microsoft sign-in", "token exchange");
        let err = run_with(&policy, &route, step, &url, |agent| {
            agent.get(&url).call().map(|_| ())
        })
        .unwrap_err()
        .to_string();
        assert_eq!(count.load(Ordering::SeqCst), 3, "{err}");
        assert!(
            err.contains("Microsoft sign-in failed at 127.0.0.1 (token exchange)"),
            "{err}"
        );
        assert!(err.contains("retried 2x"), "{err}");
        assert!(!err.contains("topsecret"), "{err}");
    }

    #[test]
    fn a_status_error_is_not_retried() {
        use std::io::{Read, Write};
        use std::sync::atomic::{AtomicUsize, Ordering};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let hits = std::sync::Arc::new(AtomicUsize::new(0));
        let seen = hits.clone();
        std::thread::spawn(move || {
            for mut s in listener.incoming().flatten() {
                seen.fetch_add(1, Ordering::SeqCst);
                let mut buf = [0u8; 1024];
                let _ = s.read(&mut buf);
                let _ = s.write_all(
                    b"HTTP/1.1 500 Oops\r\ncontent-length: 0\r\nconnection: close\r\n\r\n",
                );
            }
        });
        let url = format!("http://127.0.0.1:{port}/");
        let route = super::super::Route::new(None, None);
        let err = run_with(&Policy::standard(), &route, METADATA, &url, |a| {
            a.get(&url).call().map(|_| ())
        });
        assert!(err.is_err());
        assert_eq!(hits.load(Ordering::SeqCst), 1);
    }
}
