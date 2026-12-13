//! Logs which network path a tunnel uses (direct or through a relay) and
//! how fast it is, so a laggy session can be told apart from a bad route.
//! Only the kind of path, the relay's address and the round-trip time are
//! logged: never a key, ticket, invite code or the friend's IP address.

use std::time::{Duration, Instant};

use iroh::TransportAddr;
use iroh::endpoint::Connection;

/// How often a session that is up logs its path again.
const REPORT_EVERY: Duration = Duration::from_secs(30);
/// How often the selected path is looked at to notice a change.
const CHECK_EVERY: Duration = Duration::from_secs(1);

/// "relayed via https://host/": the relay's public URL as plain text (not the Debug form).
fn relay_text(addr: &TransportAddr) -> String {
    match addr {
        TransportAddr::Relay(url) => format!("relayed via {url}"),
        _ => "relayed".to_owned(),
    }
}

/// The selected path of a connection: "direct", "relay <url>" or "none yet".
fn selected(conn: &Connection) -> (String, Option<Duration>) {
    let paths = conn.paths();
    for path in paths.iter() {
        if !path.is_selected() {
            continue;
        }
        let rtt = Some(path.rtt());
        return if path.is_relay() {
            (relay_text(path.remote_addr()), rtt)
        } else if path.is_ip() {
            ("direct".to_owned(), rtt)
        } else {
            ("custom transport".to_owned(), rtt)
        };
    }
    ("no path selected yet".to_owned(), None)
}

fn line(role: &str, conn: &Connection, why: &str) -> (String, String) {
    let (kind, rtt) = selected(conn);
    let open = conn.paths().len();
    let text = match rtt {
        Some(rtt) => format!(
            "share: {role} path {why}: {kind}, rtt {} ms, {open} path(s) open",
            rtt.as_millis()
        ),
        None => format!("share: {role} path {why}: {kind}, {open} path(s) open"),
    };
    (kind, text)
}

/// Logs the path at connect, when the selected path changes, and every 30 s
/// until the connection closes. Run it as a task next to the session.
pub async fn watch(role: &'static str, conn: Connection) {
    let (mut last, text) = line(role, &conn, "at connect");
    log::info!("{text}");
    let mut reported = Instant::now();
    loop {
        tokio::select! {
            _ = conn.closed() => return,
            _ = tokio::time::sleep(CHECK_EVERY) => {}
        }
        let (kind, _) = selected(&conn);
        if kind != last {
            let (k, text) = line(role, &conn, "changed");
            log::info!("{text}");
            last = k;
            reported = Instant::now();
        } else if reported.elapsed() >= REPORT_EVERY {
            let (_, text) = line(role, &conn, "update");
            log::info!("{text}");
            reported = Instant::now();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn relay_url_is_plain() {
        let url = "https://euc1-1.relay.n0.iroh.link/".parse().unwrap();
        assert_eq!(
            relay_text(&TransportAddr::Relay(url)),
            "relayed via https://euc1-1.relay.n0.iroh.link/"
        );
    }
}
