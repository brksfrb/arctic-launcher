//! This PC's address in its own network, for friends on the same Wi-Fi.

use std::net::{IpAddr, Ipv4Addr, UdpSocket};
use std::sync::{Mutex, PoisonError};
use std::time::{Duration, Instant};

/// The network may change while the launcher runs; the pages ask many times a second.
const KEPT: Duration = Duration::from_secs(10);

/// Where the way out is looked up. Usual home routers too: with a VPN, the default way leads
/// into the VPN while the home network is still there.
const TARGETS: [Ipv4Addr; 5] = [
    Ipv4Addr::new(1, 1, 1, 1),
    Ipv4Addr::new(192, 168, 1, 1),
    Ipv4Addr::new(192, 168, 0, 1),
    Ipv4Addr::new(192, 168, 178, 1),
    Ipv4Addr::new(10, 0, 0, 1),
];

/// The IPv4 address other devices at home reach this PC at; `None` without a network.
pub fn address() -> Option<Ipv4Addr> {
    static LAST: Mutex<Option<(Instant, Option<Ipv4Addr>)>> = Mutex::new(None);
    let mut last = LAST.lock().unwrap_or_else(PoisonError::into_inner);
    if let Some((at, found)) = *last
        && at.elapsed() < KEPT
    {
        return found;
    }
    let found = pick(TARGETS.into_iter().filter_map(local_for));
    *last = Some((Instant::now(), found));
    found
}

/// The own address the system would use towards `target`. Connecting a UDP socket only looks up
/// the route: nothing is sent.
fn local_for(target: Ipv4Addr) -> Option<Ipv4Addr> {
    let socket = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0)).ok()?;
    socket.connect((target, 9)).ok()?;
    match socket.local_addr().ok()?.ip() {
        IpAddr::V4(ip) => Some(ip),
        IpAddr::V6(_) => None,
    }
}

/// Home networks are nearly always 192.168.x.x; VPNs prefer 10.x and 172.16.x.
fn pick(found: impl Iterator<Item = Ipv4Addr>) -> Option<Ipv4Addr> {
    let private: Vec<Ipv4Addr> = found.filter(Ipv4Addr::is_private).collect();
    private
        .iter()
        .find(|ip| ip.octets()[0] == 192)
        .or(private.first())
        .copied()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_home_address_is_preferred_and_public_ones_are_never_shown() {
        let ip = |s: &str| s.parse::<Ipv4Addr>().unwrap();
        let of = |all: &[&str]| pick(all.iter().map(|s| ip(s)));
        assert_eq!(of(&["10.8.0.2", "192.168.1.5"]), Some(ip("192.168.1.5")));
        assert_eq!(of(&["10.0.0.7"]), Some(ip("10.0.0.7")));
        assert_eq!(of(&["85.1.2.3", "127.0.0.1", "169.254.3.4"]), None);
        assert_eq!(of(&[]), None);
    }
}
