//! The launcher bridge: lets a running Arctic Client switch accounts in game.
//!
//! A tiny HTTP server on 127.0.0.1 (random port) answers only requests with
//! the secret written into that game's session file. The game can list the
//! accounts (names, never tokens) and ask for a fresh session for one; the
//! launcher refreshes the login through its usual path and hands back just
//! what Minecraft needs to play as that account.

use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::Arc;
use std::time::Duration;

use serde::Serialize;

use crate::auth::LaunchIdentity;
use crate::{Error, Result};

/// Where the game reaches the bridge.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct BridgeInfo {
    pub port: u16,
    pub secret: String,
    /// This launch's own token (see [`Accounts::join`]); `None` for the launcher-wide info.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub launch: Option<String>,
}

impl BridgeInfo {
    /// The same bridge for one game launch, with a fresh random token only that game knows.
    pub fn for_launch(&self) -> (Self, String) {
        let token =
            uuid::Uuid::new_v4().simple().to_string() + &uuid::Uuid::new_v4().simple().to_string();
        let info = Self {
            launch: Some(token.clone()),
            ..self.clone()
        };
        (info, token)
    }
}

/// An account the game may switch to (no secrets).
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct AccountEntry {
    pub id: String,
    pub name: String,
    pub uuid: String,
    pub microsoft: bool,
    pub active: bool,
}

/// What the game needs to play as an account.
#[derive(Clone)]
pub struct SessionGrant {
    pub identity: LaunchIdentity,
    pub minecraft_refresh_at: Option<u64>,
    /// A session for the Arctic cosmetics server, if one could be made.
    pub arctic_token: Option<String>,
}

/// The launcher side: its accounts and how to get a fresh session.
pub trait Accounts: Send + Sync + 'static {
    fn list(&self) -> Vec<AccountEntry>;
    fn session(&self, id: &str, force: bool) -> Result<SessionGrant>;
    /// Start adding an account: the launcher opens Microsoft's sign-in in
    /// the browser. Credentials never go through the game.
    fn add(&self) -> Result<()> {
        Err(crate::Error::Other(
            "add accounts in Arctic Launcher (or with `arctic accounts login`)".into(),
        ))
    }
    /// Add an offline account (a name, no sign-in) to the launcher's accounts.
    fn add_offline(&self, _name: &str) -> Result<()> {
        Err(crate::Error::Other(
            "add accounts in Arctic Launcher (or with `arctic accounts add`)".into(),
        ))
    }
    /// Remove an account from the launcher's accounts (the game asks after its own confirmation).
    fn remove(&self, _id: &str) -> Result<()> {
        Err(crate::Error::Other(
            "remove accounts in Arctic Launcher".into(),
        ))
    }
    /// The account's 8×8 head as a PNG (no secrets), for the game's account list.
    fn head(&self, _id: &str) -> Result<Vec<u8>> {
        Err(crate::Error::Other("no head".into()))
    }
    /// Put a screenshot (a `.png` in a game's `screenshots` folder) on the
    /// clipboard as a picture, which the game itself can't always do.
    fn copy_image(&self, _path: &str) -> Result<()> {
        Err(crate::Error::Other(
            "copying pictures needs Arctic Launcher".into(),
        ))
    }

    /// How the last [`Accounts::add`] is going (JSON): `{"state": "idle" |
    /// "waiting" | "done" | "failed", "name"?, "message"?}`.
    fn login(&self) -> String {
        r#"{"state":"idle"}"#.to_owned()
    }

    /// A small PNG of a web image (Modrinth icons are often WebP, which the
    /// game can't read). Only Modrinth's CDN is fetched.
    fn icon(&self, _url: &str) -> Result<Vec<u8>> {
        Err(crate::Error::Other(
            "icons come from Arctic Launcher".into(),
        ))
    }

    /// Proximity voice chat: the game reports where everyone is (JSON);
    /// the answer says who's speaking. Only the launcher does voice.
    fn voice(&self, _state: &[u8]) -> Result<String> {
        Err(crate::Error::Other(
            "voice chat runs in Arctic Launcher".into(),
        ))
    }

    /// FFmpeg for replay videos (JSON): `{"state": "ready" | "missing" |
    /// "downloading" | "failed" | "unavailable", "path"?, "progress"?, "error"?}`.
    /// `start` asks for the download.
    fn ffmpeg(&self, _start: bool) -> String {
        r#"{"state":"unavailable"}"#.to_owned()
    }

    /// Native FFmpeg supports the live screen recorder's segmented, copy-only MP4 saves.
    fn capture_encoder(&self, _start: bool) -> String {
        r#"{"state":"unavailable"}"#.to_owned()
    }

    /// The launcher's skin library (JSON): `[{"id", "name", "slim", "png"}]`,
    /// `png` in base64, for the game's skin picker.
    fn skins(&self) -> Result<String> {
        Err(crate::Error::Other("skins live in Arctic Launcher".into()))
    }

    /// Wear a library skin (`None`: back to the Minecraft skin) as the
    /// Arctic look, the same as picking it in the launcher.
    fn wear_skin(&self, _id: Option<&str>) -> Result<()> {
        Err(crate::Error::Other("skins live in Arctic Launcher".into()))
    }

    /// The game polls for a server to join (`launch` is the token from its session file). Returns
    /// the address the launcher queued for it, once; `None` when there is nothing.
    fn join(&self, _launch: &str) -> Option<String> {
        None
    }

    /// Play together from the game: `{"action": "host" | "join" | "stop" |
    /// "status", "code": …}`; the answer is the current state.
    fn together(&self, _request: &[u8]) -> Result<String> {
        Err(crate::Error::Other(
            "play together runs in Arctic Launcher".into(),
        ))
    }
}

/// What a session request fails with while the player has not answered the launcher's question
/// yet. The bridge replies `202 {"pending":true}` and the game asks again.
pub const WAITING: &str = "waiting for the player's answer in the launcher";

const READ_TIMEOUT: Duration = Duration::from_secs(5);
const MAX_HEADER_LINES: usize = 64;
const MAX_LINE: usize = 8 * 1024;
/// Voice state lists nearby players, so bodies can be a few KB.
const MAX_BODY: usize = 32 * 1024;

/// Start the bridge on a random local port.
pub fn start(accounts: impl Accounts) -> Result<BridgeInfo> {
    let listener =
        TcpListener::bind(("127.0.0.1", 0)).map_err(|e| Error::Other(format!("bridge: {e}")))?;
    let port = listener
        .local_addr()
        .map_err(|e| Error::Other(format!("bridge: {e}")))?
        .port();
    let secret =
        uuid::Uuid::new_v4().simple().to_string() + &uuid::Uuid::new_v4().simple().to_string();
    let accounts: Arc<dyn Accounts> = Arc::new(accounts);
    let expected = secret.clone();
    std::thread::Builder::new()
        .name("arctic-bridge".into())
        .spawn(move || {
            for stream in listener.incoming().flatten() {
                let accounts = Arc::clone(&accounts);
                let expected = expected.clone();
                std::thread::spawn(move || {
                    if let Err(e) = serve(stream, &*accounts, &expected) {
                        log::debug!("bridge request: {e}");
                    }
                });
            }
        })
        .map_err(|e| Error::Other(format!("bridge: {e}")))?;
    Ok(BridgeInfo {
        port,
        secret,
        launch: None,
    })
}

struct Request {
    method: String,
    path: String,
    authorized: bool,
    body: Vec<u8>,
}

fn serve(stream: TcpStream, accounts: &dyn Accounts, secret: &str) -> std::io::Result<()> {
    stream.set_read_timeout(Some(READ_TIMEOUT))?;
    stream.set_write_timeout(Some(READ_TIMEOUT))?;
    let mut reader = BufReader::new(stream.try_clone()?);
    let request = read_request(&mut reader, secret)?;
    let (status, body) = respond(&request, accounts);
    let mut out = stream;
    write!(
        out,
        "HTTP/1.1 {status}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    )?;
    out.flush()
}

fn read_request(reader: &mut impl BufRead, secret: &str) -> std::io::Result<Request> {
    let bad = || std::io::Error::new(std::io::ErrorKind::InvalidData, "bad request");
    let mut line = String::new();
    read_line(reader, &mut line)?;
    let mut parts = line.split_whitespace();
    let method = parts.next().ok_or_else(bad)?.to_owned();
    let path = parts.next().ok_or_else(bad)?.to_owned();
    let mut authorized = false;
    let mut length = 0usize;
    for _ in 0..MAX_HEADER_LINES {
        line.clear();
        read_line(reader, &mut line)?;
        let header = line.trim_end();
        if header.is_empty() {
            break;
        }
        let Some((name, value)) = header.split_once(':') else {
            return Err(bad());
        };
        let value = value.trim();
        if name.eq_ignore_ascii_case("authorization") {
            authorized = value
                .strip_prefix("Bearer ")
                .is_some_and(|token| same(token.as_bytes(), secret.as_bytes()));
        } else if name.eq_ignore_ascii_case("content-length") {
            length = value.parse().map_err(|_| bad())?;
        }
    }
    if length > MAX_BODY {
        return Err(bad());
    }
    let mut body = vec![0u8; length];
    reader.read_exact(&mut body)?;
    Ok(Request {
        method,
        path,
        authorized,
        body,
    })
}

fn read_line(reader: &mut impl BufRead, line: &mut String) -> std::io::Result<()> {
    let n = reader.take(MAX_LINE as u64).read_line(line)?;
    if n == 0 || !line.ends_with('\n') {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "line too long or cut off",
        ));
    }
    Ok(())
}

/// Comparison that takes the same time wherever the first difference is.
fn same(a: &[u8], b: &[u8]) -> bool {
    a.len() == b.len() && a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

fn respond(request: &Request, accounts: &dyn Accounts) -> (&'static str, String) {
    let error =
        |status, message: &str| (status, serde_json::json!({ "error": message }).to_string());
    if !request.authorized {
        return error("401 Unauthorized", "wrong secret");
    }
    match (request.method.as_str(), request.path.as_str()) {
        ("GET", "/v1/accounts") => (
            "200 OK",
            serde_json::to_string(&accounts.list()).unwrap_or_default(),
        ),
        ("GET", "/v1/accounts/login") => ("200 OK", accounts.login()),
        ("GET", path) if path.starts_with("/v1/accounts/") && path.ends_with("/head") => {
            let id = path
                .trim_start_matches("/v1/accounts/")
                .trim_end_matches("/head");
            match accounts.head(id) {
                Ok(png) => {
                    use base64::Engine as _;
                    let data = base64::engine::general_purpose::STANDARD.encode(png);
                    ("200 OK", serde_json::json!({ "png": data }).to_string())
                }
                Err(e) => error("404 Not Found", &e.to_string()),
            }
        }
        ("POST", "/v1/accounts/add") => match accounts.add() {
            Ok(()) => ("200 OK", "{}".to_owned()),
            Err(e) => error("501 Not Implemented", &e.to_string()),
        },
        ("POST", "/v1/accounts/offline") => {
            let name = serde_json::from_slice::<serde_json::Value>(&request.body)
                .ok()
                .and_then(|v| v.get("name").and_then(|n| n.as_str()).map(str::to_owned));
            match name.map(|n| accounts.add_offline(&n)) {
                Some(Ok(())) => ("200 OK", "{}".to_owned()),
                Some(Err(e)) => error("400 Bad Request", &e.to_string()),
                None => error("400 Bad Request", "no name"),
            }
        }
        ("POST", "/v1/clipboard") => {
            let path = serde_json::from_slice::<serde_json::Value>(&request.body)
                .ok()
                .and_then(|v| v.get("path").and_then(|p| p.as_str()).map(str::to_owned));
            match path.map(|p| accounts.copy_image(&p)) {
                Some(Ok(())) => ("200 OK", "{}".to_owned()),
                Some(Err(e)) => error("400 Bad Request", &e.to_string()),
                None => error("400 Bad Request", "no path"),
            }
        }
        ("POST", "/v1/icon") => {
            let url = serde_json::from_slice::<serde_json::Value>(&request.body)
                .ok()
                .and_then(|v| v.get("url").and_then(|u| u.as_str()).map(str::to_owned));
            match url.map(|u| accounts.icon(&u)) {
                Some(Ok(png)) => {
                    use base64::Engine as _;
                    let data = base64::engine::general_purpose::STANDARD.encode(png);
                    ("200 OK", serde_json::json!({ "png": data }).to_string())
                }
                Some(Err(e)) => error("502 Bad Gateway", &e.to_string()),
                None => error("400 Bad Request", "no url"),
            }
        }
        ("GET", "/v1/ffmpeg") => ("200 OK", accounts.ffmpeg(false)),
        ("POST", "/v1/ffmpeg") => ("200 OK", accounts.ffmpeg(true)),
        ("GET", "/v1/ffmpeg/capture") => ("200 OK", accounts.capture_encoder(false)),
        ("POST", "/v1/ffmpeg/capture") => ("200 OK", accounts.capture_encoder(true)),
        ("POST", "/v1/voice") => match accounts.voice(&request.body) {
            Ok(reply) => ("200 OK", reply),
            Err(e) => error("501 Not Implemented", &e.to_string()),
        },
        ("GET", "/v1/skins") => match accounts.skins() {
            Ok(list) => ("200 OK", list),
            Err(e) => error("501 Not Implemented", &e.to_string()),
        },
        ("POST", "/v1/skins/wear") => {
            let body =
                serde_json::from_slice::<serde_json::Value>(&request.body).unwrap_or_default();
            let id = body.get("id").and_then(|v| v.as_str());
            match accounts.wear_skin(id) {
                Ok(()) => ("200 OK", "{}".to_owned()),
                Err(e) => error("400 Bad Request", &e.to_string()),
            }
        }
        ("GET", path) if path.starts_with("/v1/join/") => {
            let launch = path.trim_start_matches("/v1/join/");
            let body = match accounts.join(launch) {
                Some(address) => serde_json::json!({ "address": address }),
                None => serde_json::json!({}),
            };
            ("200 OK", body.to_string())
        }
        ("POST", "/v1/together") => match accounts.together(&request.body) {
            Ok(reply) => ("200 OK", reply),
            Err(e) => error("501 Not Implemented", &e.to_string()),
        },
        ("POST", path) => {
            let (path, force) = match path.split_once('?') {
                Some((path, "force=1")) => (path, true),
                Some(_) => return error("404 Not Found", "not found"),
                None => (path, false),
            };
            if let Some(id) = path
                .strip_prefix("/v1/accounts/")
                .and_then(|rest| rest.strip_suffix("/remove"))
            {
                return match accounts.remove(id) {
                    Ok(()) => ("200 OK", "{}".to_owned()),
                    Err(e) => error("400 Bad Request", &e.to_string()),
                };
            }
            let Some(id) = path
                .strip_prefix("/v1/accounts/")
                .and_then(|rest| rest.strip_suffix("/session"))
            else {
                return error("404 Not Found", "not found");
            };
            match accounts.session(id, force) {
                Ok(grant) => (
                    "200 OK",
                    serde_json::json!({
                        "name": grant.identity.username,
                        "uuid": grant.identity.uuid,
                        "access_token": grant.identity.access_token,
                        "xuid": grant.identity.xuid,
                        "user_type": grant.identity.user_type,
                        "minecraft_refresh_at": grant.minecraft_refresh_at,
                        "arctic_token": grant.arctic_token,
                    })
                    .to_string(),
                ),
                Err(e) if e.to_string() == WAITING => {
                    ("202 Accepted", r#"{"pending":true}"#.to_owned())
                }
                Err(e @ Error::OfflineSessionRefresh) => error("400 Bad Request", &e.to_string()),
                Err(_) if force => error("502 Bad Gateway", "Microsoft session refresh failed"),
                Err(e) => error("502 Bad Gateway", &e.to_string()),
            }
        }
        _ => error("404 Not Found", "not found"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    struct Fake;

    impl Accounts for Fake {
        fn capture_encoder(&self, start: bool) -> String {
            serde_json::json!({ "state": if start { "downloading" } else { "ready" }, "builtin": false }).to_string()
        }
        fn list(&self) -> Vec<AccountEntry> {
            vec![
                AccountEntry {
                    id: "a1".into(),
                    name: "Alice".into(),
                    uuid: "u1".into(),
                    microsoft: true,
                    active: true,
                },
                AccountEntry {
                    id: "a2".into(),
                    name: "Bob".into(),
                    uuid: "u2".into(),
                    microsoft: false,
                    active: false,
                },
            ]
        }

        fn session(&self, id: &str, force: bool) -> Result<SessionGrant> {
            if id == "wait" {
                return Err(Error::Other(WAITING.into()));
            }
            if id != "a1" && id != "a2" {
                return Err(Error::Other("no such account".into()));
            }
            let microsoft = id == "a1";
            if force && !microsoft {
                return Err(Error::OfflineSessionRefresh);
            }
            Ok(SessionGrant {
                identity: LaunchIdentity {
                    username: if microsoft { "Alice" } else { "Bob" }.into(),
                    uuid: if microsoft { "u1" } else { "u2" }.into(),
                    access_token: if microsoft { "tok" } else { "0" }.into(),
                    user_type: if microsoft { "msa" } else { "legacy" },
                    xuid: "x".into(),
                },
                minecraft_refresh_at: microsoft.then_some(if force { 200 } else { 100 }),
                arctic_token: None,
            })
        }
    }

    fn call(info: &BridgeInfo, method: &str, path: &str, secret: &str) -> String {
        let mut s = TcpStream::connect(("127.0.0.1", info.port)).unwrap();
        write!(
            s,
            "{method} {path} HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer {secret}\r\nContent-Length: 0\r\n\r\n"
        )
        .unwrap();
        let mut out = String::new();
        s.read_to_string(&mut out).unwrap();
        out
    }

    #[test]
    fn join_hands_out_an_address_only_to_its_launch_token() {
        struct Queue(std::sync::Mutex<Option<String>>);
        impl Accounts for Queue {
            fn list(&self) -> Vec<AccountEntry> {
                Vec::new()
            }
            fn session(&self, _id: &str, _force: bool) -> Result<SessionGrant> {
                Err(Error::Other("no".into()))
            }
            fn join(&self, launch: &str) -> Option<String> {
                if launch == "mine" {
                    self.0.lock().unwrap().take()
                } else {
                    None
                }
            }
        }
        let info = start(Queue(std::sync::Mutex::new(Some(
            "play.example.net".into(),
        ))))
        .unwrap();
        let other = call(&info, "GET", "/v1/join/theirs", &info.secret);
        assert!(other.ends_with("{}"), "{other}");
        assert!(call(&info, "GET", "/v1/join/mine", "wrong").starts_with("HTTP/1.1 401"));
        let mine = call(&info, "GET", "/v1/join/mine", &info.secret);
        assert!(mine.contains(r#"{"address":"play.example.net"}"#), "{mine}");
        assert!(
            call(&info, "GET", "/v1/join/mine", &info.secret).ends_with("{}"),
            "handed out once"
        );
        let (launch, token) = info.for_launch();
        assert!(launch.launch.as_deref() == Some(token.as_str()));
        assert_eq!(token.len(), 64);
    }

    #[test]
    fn lists_and_grants_only_with_the_secret() {
        let info = start(Fake).unwrap();
        let listed = call(&info, "GET", "/v1/accounts", &info.secret);
        assert!(listed.starts_with("HTTP/1.1 200") && listed.contains("\"Alice\""));
        assert!(
            !listed.contains("token") && !listed.contains("tok"),
            "the list never has tokens"
        );
        let granted = call(&info, "POST", "/v1/accounts/a1/session", &info.secret);
        assert!(granted.contains("\"access_token\":\"tok\""));
        assert!(call(&info, "GET", "/v1/accounts", "wrong").starts_with("HTTP/1.1 401"));
        assert!(
            call(&info, "POST", "/v1/accounts/zz/session", &info.secret)
                .starts_with("HTTP/1.1 502")
        );
        let waiting = call(&info, "POST", "/v1/accounts/wait/session", &info.secret);
        assert!(waiting.starts_with("HTTP/1.1 202") && waiting.contains("\"pending\":true"));
        assert!(call(&info, "GET", "/v1/other", &info.secret).starts_with("HTTP/1.1 404"));
        let encoder = call(&info, "GET", "/v1/ffmpeg/capture", &info.secret);
        assert!(encoder.starts_with("HTTP/1.1 200") && encoder.contains("\"builtin\":false"));
        assert!(call(&info, "POST", "/v1/ffmpeg/capture", &info.secret).contains("downloading"));
        assert!(call(&info, "GET", "/v1/ffmpeg/capture", "wrong").starts_with("HTTP/1.1 401"));
    }

    #[test]
    fn force_session_refresh_is_explicit_and_microsoft_only() {
        let info = start(Fake).unwrap();
        let ordinary = call(&info, "POST", "/v1/accounts/a1/session", &info.secret);
        assert!(ordinary.contains(r#""minecraft_refresh_at":100"#));
        let forced = call(
            &info,
            "POST",
            "/v1/accounts/a1/session?force=1",
            &info.secret,
        );
        assert!(
            forced.starts_with("HTTP/1.1 200") && forced.contains(r#""minecraft_refresh_at":200"#)
        );
        let offline = call(&info, "POST", "/v1/accounts/a2/session", &info.secret);
        assert!(offline.starts_with("HTTP/1.1 200") && offline.contains(r#""access_token":"0""#));
        let forced = call(
            &info,
            "POST",
            "/v1/accounts/a2/session?force=1",
            &info.secret,
        );
        assert!(forced.starts_with("HTTP/1.1 400") && !forced.contains("access_token"));
        assert!(forced.contains("offline accounts have no session to refresh"));
    }

    #[test]
    fn secrets_compare_fully() {
        assert!(same(b"abc", b"abc"));
        assert!(!same(b"abc", b"abd") && !same(b"abc", b"ab"));
    }
}
