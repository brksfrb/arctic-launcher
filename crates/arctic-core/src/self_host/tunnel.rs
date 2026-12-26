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
