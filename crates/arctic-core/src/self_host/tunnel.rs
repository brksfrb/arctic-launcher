//! The way from `<name>.arcticlauncher.com` to a server on this PC.
//!
//! The relay that will carry `*.arcticlauncher.com:25565` is not running yet. [`LocalOnly`] stands
//! in for it: servers are reachable on this PC and its network, and nothing here ever talks to the
//! internet. A relay client implements [`TunnelClient`] and is handed to
//! [`Host::with_tunnel`](super::Host::with_tunnel); nothing else has to change. Whatever a tunnel
//! does, the server itself keeps running and stays reachable locally.

use serde::Serialize;

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[serde(tag = "state", content = "message", rename_all = "snake_case")]
pub enum TunnelState {
    /// Only this PC and its network can join.
    #[default]
    LocalOnly,
    Connecting,
    /// Friends can join by the server's name.
    Connected,
    Error(String),
}

/// What a relay needs to know to carry one server.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TunnelRequest {
    pub server_id: String,
    /// The whole name, e.g. `frost-wolf-42.arcticlauncher.com`.
    pub hostname: String,
    pub local_port: u16,
}

/// Opens and closes tunnels. Neither call may block: they are made while a server starts and stops.
pub trait TunnelClient: Send + Sync {
    /// The server can be joined now. Opening one that is open already does nothing.
    fn open(&self, request: &TunnelRequest);
    /// The server has stopped.
    fn close(&self, server_id: &str);
    fn state(&self, server_id: &str) -> TunnelState;
}

/// No relay: everything stays on this PC.
#[derive(Debug, Default)]
pub struct LocalOnly;

impl TunnelClient for LocalOnly {
    fn open(&self, _request: &TunnelRequest) {}
    fn close(&self, _server_id: &str) {}
    fn state(&self, _server_id: &str) -> TunnelState {
        TunnelState::LocalOnly
    }
}

/// The address that works right now: the public name only while its tunnel is up.
pub fn join_address(state: &TunnelState, hostname: &str, port: u16) -> String {
    match state {
        TunnelState::Connected => hostname.to_owned(),
        _ => format!("localhost:{port}"),
    }
}

/// Default public Arctic relay control endpoint (`coolify-vps`, port 25566; MC players connect on 25565).
pub const DEFAULT_RELAY_ADDR: &str = "45.85.146.94:25566";

struct ActiveTunnel {
    stop: std::sync::Arc<std::sync::atomic::AtomicBool>,
    state: std::sync::Arc<std::sync::Mutex<TunnelState>>,
}

/// Live TCP tunnel client connecting to `arctic-relay` so `<random>.arcticlauncher.com:25565`
/// forwards directly to `127.0.0.1:<local_port>`.
pub struct RelayClient {
    relay_addr: String,
    active: std::sync::Mutex<std::collections::HashMap<String, ActiveTunnel>>,
}

impl Default for RelayClient {
    fn default() -> Self {
        let addr = std::env::var("ARCTIC_RELAY_ADDR")
            .ok()
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| DEFAULT_RELAY_ADDR.to_owned());
        Self {
            relay_addr: addr,
            active: std::sync::Mutex::new(std::collections::HashMap::new()),
        }
    }
}

impl TunnelClient for RelayClient {
    fn open(&self, request: &TunnelRequest) {
        let mut map = self.active.lock().unwrap();
        if map.contains_key(&request.server_id) {
            return;
        }
        let stop = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
        let state = std::sync::Arc::new(std::sync::Mutex::new(TunnelState::Connecting));
        map.insert(
            request.server_id.clone(),
            ActiveTunnel {
                stop: stop.clone(),
                state: state.clone(),
            },
        );
        drop(map);

        let relay_addr = self.relay_addr.clone();
        let req = request.clone();
        let _ = std::thread::Builder::new()
            .name(format!("arctic-tunnel-{}", req.server_id))
            .spawn(move || run_relay_loop(relay_addr, req, stop, state));
    }

    fn close(&self, server_id: &str) {
        if let Some(entry) = self.active.lock().unwrap().remove(server_id) {
            entry.stop.store(true, std::sync::atomic::Ordering::Relaxed);
            *entry.state.lock().unwrap() = TunnelState::LocalOnly;
        }
    }

    fn state(&self, server_id: &str) -> TunnelState {
        self.active
            .lock()
            .unwrap()
            .get(server_id)
            .map(|e| e.state.lock().unwrap().clone())
            .unwrap_or(TunnelState::LocalOnly)
    }
}

fn run_relay_loop(
    relay_addr: String,
    req: TunnelRequest,
    stop: std::sync::Arc<std::sync::atomic::AtomicBool>,
    state: std::sync::Arc<std::sync::Mutex<TunnelState>>,
) {
    use std::io::{BufRead, BufReader, Write};
    use std::net::{TcpStream, ToSocketAddrs};
    use std::sync::atomic::Ordering;
    use std::time::{Duration, Instant};

    while !stop.load(Ordering::Relaxed) {
        *state.lock().unwrap() = TunnelState::Connecting;
        let sock_addr = match relay_addr
            .to_socket_addrs()
            .ok()
            .and_then(|mut it| it.next())
        {
            Some(a) => a,
            None => {
                *state.lock().unwrap() = TunnelState::Error("relay DNS failed".into());
                std::thread::sleep(Duration::from_secs(5));
                continue;
            }
        };
        let Ok(mut stream) = TcpStream::connect_timeout(&sock_addr, Duration::from_secs(5)) else {
            *state.lock().unwrap() = TunnelState::Error("relay unreachable".into());
            std::thread::sleep(Duration::from_secs(4));
            continue;
        };
        let _ = stream.set_nodelay(true);
        let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
        if writeln!(stream, "REGISTER {}", req.hostname).is_err() {
            std::thread::sleep(Duration::from_secs(3));
            continue;
        }
        let Ok(read_clone) = stream.try_clone() else {
            break;
        };
        let mut reader = BufReader::new(read_clone);
        let mut line = String::new();
        match reader.read_line(&mut line) {
            Ok(n) if n > 0 && line.trim() == "OK" => {
                *state.lock().unwrap() = TunnelState::Connected;
            }
            Ok(_) => {
                *state.lock().unwrap() = TunnelState::Error(line.trim().to_owned());
                std::thread::sleep(Duration::from_secs(5));
                continue;
            }
            Err(_) => {
                std::thread::sleep(Duration::from_secs(3));
                continue;
            }
        }

        let _ = reader
            .get_ref()
            .set_read_timeout(Some(Duration::from_secs(1)));
        let mut last_ping = Instant::now();
        while !stop.load(Ordering::Relaxed) {
            if last_ping.elapsed() >= Duration::from_secs(15) {
                if writeln!(stream, "PING").is_err() {
                    break;
                }
                last_ping = Instant::now();
            }
            line.clear();
            match reader.read_line(&mut line) {
                Ok(0) => break,
                Ok(_) => {
                    let trimmed = line.trim();
                    if let Some(id_str) = trimmed.strip_prefix("DIAL ") {
                        let stream_id = id_str.split_whitespace().next().unwrap_or("").to_owned();
                        let r_addr = sock_addr;
                        let local_port = req.local_port;
                        let _ = std::thread::Builder::new()
                            .name("arctic-tunnel-pipe".into())
                            .spawn(move || bridge_stream(r_addr, stream_id, local_port));
                    }
                }
                Err(ref e)
                    if e.kind() == std::io::ErrorKind::WouldBlock
                        || e.kind() == std::io::ErrorKind::TimedOut =>
                {
                    continue;
                }
                Err(_) => break,
            }
        }
        if !stop.load(Ordering::Relaxed) {
            std::thread::sleep(Duration::from_secs(2));
        }
    }
}

fn bridge_stream(relay_addr: std::net::SocketAddr, stream_id: String, local_port: u16) {
    use std::io::Write;
    use std::net::{Shutdown, TcpStream};
    use std::time::Duration;

    let Ok(mut remote) = TcpStream::connect_timeout(&relay_addr, Duration::from_secs(5)) else {
        return;
    };
    let _ = remote.set_nodelay(true);
    if writeln!(remote, "ACCEPT {stream_id}").is_err() {
        return;
    }
    let Ok(local) = TcpStream::connect_timeout(
        &std::net::SocketAddr::from(([127, 0, 0, 1], local_port)),
        Duration::from_secs(3),
    ) else {
        return;
    };
    let _ = local.set_nodelay(true);

    let (Ok(mut r_in), Ok(mut l_out)) = (remote.try_clone(), local.try_clone()) else {
        return;
    };
    let mut l_in = local;
    let mut r_out = remote;

    let t1 = std::thread::spawn(move || {
        let _ = std::io::copy(&mut r_in, &mut l_out);
        let _ = l_out.shutdown(Shutdown::Write);
    });
    let _ = std::io::copy(&mut l_in, &mut r_out);
    let _ = r_out.shutdown(Shutdown::Write);
    let _ = t1.join();
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_public_name_is_only_offered_while_it_works() {
        let at = |state| join_address(&state, "frost-wolf-42.arcticlauncher.com", 25566);
        assert_eq!(at(TunnelState::LocalOnly), "localhost:25566");
        assert_eq!(at(TunnelState::Connecting), "localhost:25566");
        assert_eq!(at(TunnelState::Error("x".into())), "localhost:25566");
        assert_eq!(
            at(TunnelState::Connected),
            "frost-wolf-42.arcticlauncher.com"
        );
    }

    #[test]
    fn states_are_tagged_for_the_panel() {
        let json = |s| serde_json::to_string(&s).unwrap();
        assert_eq!(json(TunnelState::LocalOnly), r#"{"state":"local_only"}"#);
        assert_eq!(
            json(TunnelState::Error("x".into())),
            r#"{"state":"error","message":"x"}"#
        );
    }
}
