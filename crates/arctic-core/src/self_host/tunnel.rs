//! The way from `<name>.arcticlauncher.com` to a server on this PC.
//!
//! [`RelayClient`] connects to `arctic-relay` (`45.85.146.94:25566`) so
//! `<random>.arcticlauncher.com:25565` forwards Minecraft Java TCP connections directly to
//! `127.0.0.1:<local_port>`, and optional extra UDP allocations (e.g. Simple Voice Chat, GeyserMC)
//! forward public ephemeral UDP ports back to `127.0.0.1:<udp_port>`.

use std::collections::{HashMap, HashSet};
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{Shutdown, SocketAddr, TcpStream, ToSocketAddrs, UdpSocket};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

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

/// Live UDP allocation granted by `arctic-relay`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct UdpAllocation {
    pub local_port: u16,
    pub public_port: u16,
}

/// What a relay needs to know to carry one server.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TunnelRequest {
    pub server_id: String,
    /// The whole name, e.g. `frost-wolf-42.arcticlauncher.com`.
    pub hostname: String,
    pub local_port: u16,
    /// Extra local UDP ports to allocate through the relay (e.g. Simple Voice Chat 24454).
    pub extra_udp_ports: Vec<u16>,
}

/// Opens and closes tunnels. Neither call may block: they are made while a server starts and stops.
pub trait TunnelClient: Send + Sync {
    /// The server can be joined now. Opening one that is open already does nothing.
    fn open(&self, request: &TunnelRequest);
    /// The server has stopped.
    fn close(&self, server_id: &str);
    fn state(&self, server_id: &str) -> TunnelState;
    /// Update desired extra local UDP ports on an active tunnel without restarting the server.
    fn set_udp_ports(&self, _server_id: &str, _local_ports: Vec<u16>) {}
    /// Currently allocated public UDP ports for this server.
    fn udp_allocations(&self, _server_id: &str) -> Vec<UdpAllocation> {
        Vec::new()
    }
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
const MAX_UDP_PACKET_BYTES: usize = 1472;

struct ActiveTunnel {
    stop: Arc<AtomicBool>,
    state: Arc<Mutex<TunnelState>>,
    desired_udp: Arc<Mutex<Vec<u16>>>,
    /// Map of `local_port -> public_port` currently granted by the relay.
    allocated_udp: Arc<Mutex<HashMap<u16, u16>>>,
}

/// Live TCP + UDP tunnel client connecting to `arctic-relay` so `<random>.arcticlauncher.com:25565`
/// forwards directly to `127.0.0.1:<local_port>` and extra UDP ports forward to `127.0.0.1:<udp_port>`.
pub struct RelayClient {
    relay_addr: String,
    active: Mutex<HashMap<String, ActiveTunnel>>,
}

impl Default for RelayClient {
    fn default() -> Self {
        let addr = std::env::var("ARCTIC_RELAY_ADDR")
            .ok()
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| DEFAULT_RELAY_ADDR.to_owned());
        Self {
            relay_addr: addr,
            active: Mutex::new(HashMap::new()),
        }
    }
}

impl TunnelClient for RelayClient {
    fn open(&self, request: &TunnelRequest) {
        let mut map = self.active.lock().unwrap();
        if let Some(existing) = map.get(&request.server_id) {
            *existing.desired_udp.lock().unwrap() = request.extra_udp_ports.clone();
            return;
        }
        let stop = Arc::new(AtomicBool::new(false));
        let state = Arc::new(Mutex::new(TunnelState::Connecting));
        let desired_udp = Arc::new(Mutex::new(request.extra_udp_ports.clone()));
        let allocated_udp = Arc::new(Mutex::new(HashMap::new()));
        map.insert(
            request.server_id.clone(),
            ActiveTunnel {
                stop: stop.clone(),
                state: state.clone(),
                desired_udp: desired_udp.clone(),
                allocated_udp: allocated_udp.clone(),
            },
        );
        drop(map);

        let relay_addr = self.relay_addr.clone();
        let req = request.clone();
        let _ = std::thread::Builder::new()
            .name(format!("arctic-tunnel-{}", req.server_id))
            .spawn(move || run_relay_loop(relay_addr, req, stop, state, desired_udp, allocated_udp));
    }

    fn close(&self, server_id: &str) {
        if let Some(entry) = self.active.lock().unwrap().remove(server_id) {
            entry.stop.store(true, Ordering::Relaxed);
            *entry.state.lock().unwrap() = TunnelState::LocalOnly;
            entry.allocated_udp.lock().unwrap().clear();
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

    fn set_udp_ports(&self, server_id: &str, local_ports: Vec<u16>) {
        if let Some(entry) = self.active.lock().unwrap().get(server_id) {
            *entry.desired_udp.lock().unwrap() = local_ports;
        }
    }

    fn udp_allocations(&self, server_id: &str) -> Vec<UdpAllocation> {
        let map = self.active.lock().unwrap();
        let Some(entry) = map.get(server_id) else {
            return Vec::new();
        };
        let mut list: Vec<UdpAllocation> = entry
            .allocated_udp
            .lock()
            .unwrap()
            .iter()
            .map(|(&local_port, &public_port)| UdpAllocation {
                local_port,
                public_port,
            })
            .collect();
        list.sort_by_key(|a| a.local_port);
        list
    }
}

fn run_relay_loop(
    relay_addr: String,
    req: TunnelRequest,
    stop: Arc<AtomicBool>,
    state: Arc<Mutex<TunnelState>>,
    desired_udp: Arc<Mutex<Vec<u16>>>,
    allocated_udp: Arc<Mutex<HashMap<u16, u16>>>,
) {
    while !stop.load(Ordering::Relaxed) {
        *state.lock().unwrap() = TunnelState::Connecting;
        allocated_udp.lock().unwrap().clear();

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

        let session_stop = Arc::new(AtomicBool::new(false));
        let udp_pipe_started = Arc::new(AtomicBool::new(false));
        let mut pending_alloc: HashSet<u16> = HashSet::new();

        let _ = reader
            .get_ref()
            .set_read_timeout(Some(Duration::from_millis(500)));
        let mut last_ping = Instant::now();

        while !stop.load(Ordering::Relaxed) {
            // Reconcile desired vs allocated UDP ports.
            let desired: Vec<u16> = desired_udp.lock().unwrap().clone();
            let mut to_alloc = Vec::new();
            let mut to_free = Vec::new();
            {
                let allocs = allocated_udp.lock().unwrap();
                for &lp in &desired {
                    if !allocs.contains_key(&lp) && !pending_alloc.contains(&lp) {
                        to_alloc.push(lp);
                    }
                }
                for (&lp, &pp) in allocs.iter() {
                    if !desired.contains(&lp) {
                        to_free.push((lp, pp));
                    }
                }
            }
            let mut write_failed = false;
            for lp in to_alloc {
                if writeln!(stream, "ALLOC_UDP {lp}").is_err() {
                    write_failed = true;
                    break;
                }
                pending_alloc.insert(lp);
            }
            if !write_failed {
                for (lp, pp) in to_free {
                    allocated_udp.lock().unwrap().remove(&lp);
                    if writeln!(stream, "FREE_UDP {pp}").is_err() {
                        write_failed = true;
                        break;
                    }
                }
            }
            if write_failed {
                break;
            }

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
                    if let Some(id_str) = trimmed
                        .strip_prefix("DIAL ")
                        .or_else(|| trimmed.strip_prefix("OPEN "))
                    {
                        let stream_id = id_str.split_whitespace().next().unwrap_or("").to_owned();
                        let r_addr = sock_addr;
                        let local_port = req.local_port;
                        let _ = std::thread::Builder::new()
                            .name("arctic-tunnel-pipe".into())
                            .spawn(move || bridge_stream(r_addr, stream_id, local_port));
                    } else if let Some(rest) = trimmed.strip_prefix("UDP_OK ") {
                        let mut parts = rest.split_whitespace();
                        if let (Some(pp), Some(lp)) = (
                            parts.next().and_then(|s| s.parse::<u16>().ok()),
                            parts.next().and_then(|s| s.parse::<u16>().ok()),
                        ) {
                            pending_alloc.remove(&lp);
                            allocated_udp.lock().unwrap().insert(lp, pp);
                            if !udp_pipe_started.swap(true, Ordering::Relaxed) {
                                let r_addr = sock_addr;
                                let host = req.hostname.clone();
                                let s_stop = session_stop.clone();
                                let t_stop = stop.clone();
                                let allocs = allocated_udp.clone();
                                let flag = udp_pipe_started.clone();
                                let _ = std::thread::Builder::new()
                                    .name(format!("arctic-udp-pipe-{}", req.server_id))
                                    .spawn(move || {
                                        run_udp_pipe(r_addr, host, s_stop, t_stop, allocs);
                                        flag.store(false, Ordering::Relaxed);
                                    });
                            }
                        }
                    } else if trimmed.starts_with("UDP_ERR ") {
                        pending_alloc.clear();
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

        session_stop.store(true, Ordering::Relaxed);
        allocated_udp.lock().unwrap().clear();
        if !stop.load(Ordering::Relaxed) {
            std::thread::sleep(Duration::from_secs(2));
        }
    }
}

fn run_udp_pipe(
    relay_addr: SocketAddr,
    hostname: String,
    session_stop: Arc<AtomicBool>,
    tunnel_stop: Arc<AtomicBool>,
    allocated_udp: Arc<Mutex<HashMap<u16, u16>>>,
) {
    while !session_stop.load(Ordering::Relaxed) && !tunnel_stop.load(Ordering::Relaxed) {
        if allocated_udp.lock().unwrap().is_empty() {
            return;
        }
        let Ok(mut stream) = TcpStream::connect_timeout(&relay_addr, Duration::from_secs(5)) else {
            std::thread::sleep(Duration::from_secs(2));
            continue;
        };
        let _ = stream.set_nodelay(true);
        let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
        if writeln!(stream, "UDP_PIPE {hostname}").is_err() {
            std::thread::sleep(Duration::from_secs(2));
            continue;
        }
        let mut resp = String::new();
        let mut br = BufReader::new(stream);
        if !matches!(br.read_line(&mut resp), Ok(n) if n > 0 && resp.trim() == "OK") {
            std::thread::sleep(Duration::from_secs(2));
            continue;
        }
        let mut raw = br.into_inner();
        let _ = raw.set_read_timeout(Some(Duration::from_millis(500)));
        let Ok(writer_raw) = raw.try_clone() else {
            return;
        };
        let pipe_writer = Arc::new(Mutex::new(writer_raw));
        let pipe_dead = Arc::new(AtomicBool::new(false));
        let peers: Arc<Mutex<HashMap<(u16, u32), UdpSocket>>> = Arc::new(Mutex::new(HashMap::new()));

        let mut hdr = [0u8; 8];
        let mut payload = [0u8; MAX_UDP_PACKET_BYTES];
        while !session_stop.load(Ordering::Relaxed)
            && !tunnel_stop.load(Ordering::Relaxed)
            && !pipe_dead.load(Ordering::Relaxed)
        {
            match raw.read_exact(&mut hdr) {
                Ok(()) => {}
                Err(ref e)
                    if e.kind() == std::io::ErrorKind::WouldBlock
                        || e.kind() == std::io::ErrorKind::TimedOut =>
                {
                    continue;
                }
                Err(_) => break,
            }
            let pub_port = u16::from_be_bytes([hdr[0], hdr[1]]);
            let peer_id = u32::from_be_bytes([hdr[2], hdr[3], hdr[4], hdr[5]]);
            let len = u16::from_be_bytes([hdr[6], hdr[7]]) as usize;
            if len == 0 || len > MAX_UDP_PACKET_BYTES {
                break;
            }
            let _ = raw.set_read_timeout(Some(Duration::from_secs(2)));
            if raw.read_exact(&mut payload[..len]).is_err() {
                break;
            }
            let _ = raw.set_read_timeout(Some(Duration::from_millis(500)));

            let local_port = allocated_udp
                .lock()
                .unwrap()
                .iter()
                .find_map(|(&lp, &pp)| (pp == pub_port).then_some(lp));
            let Some(local_port) = local_port else {
                continue;
            };

            let sock = {
                let mut map = peers.lock().unwrap();
                if let Some(existing) = map.get(&(pub_port, peer_id)) {
                    existing.try_clone().ok()
                } else if let Ok(s) = UdpSocket::bind("127.0.0.1:0") {
                    let _ = s.set_read_timeout(Some(Duration::from_secs(1)));
                    if let Ok(reader_sock) = s.try_clone() {
                        let pw = pipe_writer.clone();
                        let pd = pipe_dead.clone();
                        let ss = session_stop.clone();
                        let ts = tunnel_stop.clone();
                        let pm = peers.clone();
                        let _ = std::thread::Builder::new()
                            .name("arctic-udp-peer".into())
                            .spawn(move || {
                                let mut rbuf = [0u8; MAX_UDP_PACKET_BYTES];
                                let mut last_active = Instant::now();
                                while !ss.load(Ordering::Relaxed)
                                    && !ts.load(Ordering::Relaxed)
                                    && !pd.load(Ordering::Relaxed)
                                {
                                    match reader_sock.recv(&mut rbuf) {
                                        Ok(n) if n > 0 => {
                                            last_active = Instant::now();
                                            let mut frame = Vec::with_capacity(8 + n);
                                            frame.extend_from_slice(&pub_port.to_be_bytes());
                                            frame.extend_from_slice(&peer_id.to_be_bytes());
                                            frame.extend_from_slice(&(n as u16).to_be_bytes());
                                            frame.extend_from_slice(&rbuf[..n]);
                                            if pw.lock().unwrap().write_all(&frame).is_err() {
                                                pd.store(true, Ordering::Relaxed);
                                                break;
                                            }
                                        }
                                        Ok(_) => {}
                                        Err(ref e)
                                            if e.kind() == std::io::ErrorKind::WouldBlock
                                                || e.kind() == std::io::ErrorKind::TimedOut =>
                                        {
                                            if last_active.elapsed() > Duration::from_secs(60) {
                                                break;
                                            }
                                        }
                                        Err(_) => break,
                                    }
                                }
                                pm.lock().unwrap().remove(&(pub_port, peer_id));
                            });
                    }
                    let cloned = s.try_clone().ok();
                    map.insert((pub_port, peer_id), s);
                    cloned
                } else {
                    None
                }
            };

            if let Some(sock) = sock {
                let _ = sock.send_to(&payload[..len], ("127.0.0.1", local_port));
            }
        }
        pipe_dead.store(true, Ordering::Relaxed);
        let _ = raw.shutdown(Shutdown::Both);
        if !session_stop.load(Ordering::Relaxed) && !tunnel_stop.load(Ordering::Relaxed) {
            std::thread::sleep(Duration::from_secs(2));
        }
    }
}

fn bridge_stream(relay_addr: SocketAddr, stream_id: String, local_port: u16) {
    let Ok(mut remote) = TcpStream::connect_timeout(&relay_addr, Duration::from_secs(5)) else {
        return;
    };
    let _ = remote.set_nodelay(true);
    if writeln!(remote, "ACCEPT {stream_id}").is_err() {
        return;
    }
    let Ok(local) = TcpStream::connect_timeout(
        &SocketAddr::from(([127, 0, 0, 1], local_port)),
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
