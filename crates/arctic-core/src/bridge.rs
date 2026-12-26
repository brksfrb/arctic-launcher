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
    fn arctic_signed_in(&self) -> bool {
        false
    }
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
    fn icon(&self, _url: &str, _size: u32, _shrink_only: bool) -> Result<Vec<u8>> {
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

    /// The player's uploaded capes (JSON): `[{"hash", "png"}]`, newest first.
    fn capes(&self) -> Result<String> {
        Err(crate::Error::Other("capes live in Arctic Launcher".into()))
    }

    /// Wear a library skin (`None`: back to the Minecraft skin) as the
    /// Arctic look, the same as picking it in the launcher.
    fn wear_skin(&self, _id: Option<&str>) -> Result<()> {
        Err(crate::Error::Other("skins live in Arctic Launcher".into()))
    }

    /// Add a skin file to the library under `name` and wear it, the same as "Add skin…" in the
    /// launcher. `slim`: the arm model picked in the game (`None`: by the file).
    fn add_skin(&self, _name: &str, _png: &[u8], _slim: Option<bool>) -> Result<()> {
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

    /// A captured panorama from the game: `{"dir": <its folder>, "action": "export"}` opens it on the
    /// launcher's Panoramas page, ready to make a video. Only folders that are captures are taken.
    fn media(&self, _spotify_only: bool) -> serde_json::Value {
        serde_json::json!({ "active": false })
    }
    fn media_art(&self) -> Option<String> {
        None
    }
    fn media_control(&self, _action: &str, _spotify_only: bool) -> bool {
        false
    }
    fn panorama(&self, _request: &[u8]) -> Result<()> {
        Err(crate::Error::Other(
            "panorama videos are made in Arctic Launcher".into(),
        ))
    }
}

/// What a session request fails with while the player has not answered the launcher's question
/// yet. The bridge replies `202 {"pending":true}` and the game asks again.
pub const WAITING: &str = "waiting for the player's answer in the launcher";

/// Longest side of an icon / gallery picture handed to the game (it reads at most 1024).
pub const MAX_ICON_REPLY: u32 = 1024;

/// The size a `w`x`h` picture is scaled to so it fits `size`x`size`, or `None` to
/// leave it as it is (`shrink_only` never enlarges: a small picture stays sharp).
pub fn icon_fit(w: u32, h: u32, size: u32, shrink_only: bool) -> Option<(u32, u32)> {
    if w == 0 || h == 0 || size == 0 || (shrink_only && w <= size && h <= size) {
        return None;
    }
    let (w, h, size) = (u64::from(w), u64::from(h), u64::from(size));
    let (nw, nh) = if w >= h {
        (size, (h * size / w).max(1))
    } else {
        ((w * size / h).max(1), size)
    };
    Some((nw as u32, nh as u32))
}

const READ_TIMEOUT: Duration = Duration::from_secs(5);
const MAX_HEADER_LINES: usize = 64;
const MAX_LINE: usize = 8 * 1024;
/// Voice state lists nearby players, so bodies can be a few KB.
const MAX_BODY: usize = 32 * 1024;
/// A skin file sent by the game: the largest skin the library takes, in base64, with its name.
const MAX_SKIN_BODY: usize = crate::skins::MAX_SKIN_BYTES * 4 / 3 + 4 * 1024;
const ADD_SKIN: &str = "/v1/skins/add";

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
    let limit = if path == ADD_SKIN {
        MAX_SKIN_BODY
    } else {
        MAX_BODY
    };
    if length > limit {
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
        ("GET", "/v1/accounts?state=1") => (
            "200 OK",
            serde_json::json!({
                "accounts": accounts.list(),
                "arctic_signed_in": accounts.arctic_signed_in(),
            })
            .to_string(),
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
            if accounts.arctic_signed_in() {
                return (
                    "409 Conflict",
                    serde_json::json!({
                        "error": "You are signed in to Arctic. Add names in Arctic Launcher.",
                        "arctic_signed_in": true,
                    })
                    .to_string(),
                );
            }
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
            // Icons are 64 px; the in-game pack page asks for bigger gallery images (capped),
            // and with `shrink_only` keeps small ones at their own size (no blurry upscale).
            let body = serde_json::from_slice::<serde_json::Value>(&request.body).ok();
            let size = body
                .as_ref()
                .and_then(|v| v.get("size").and_then(|n| n.as_u64()))
                .map_or(64, |n| n.clamp(16, MAX_ICON_REPLY as u64) as u32);
            let shrink_only = body
                .as_ref()
                .and_then(|v| v.get("shrink_only").and_then(|b| b.as_bool()))
                .unwrap_or(false);
            match url.map(|u| accounts.icon(&u, size, shrink_only)) {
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
        ("GET", "/v1/capes") => match accounts.capes() {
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
        ("POST", ADD_SKIN) => match skin_to_add(&request.body) {
            Ok((name, png, slim)) => match accounts.add_skin(&name, &png, slim) {
                Ok(()) => ("200 OK", "{}".to_owned()),
                Err(e) => error("501 Not Implemented", &e.to_string()),
            },
            Err(why) => error("400 Bad Request", why),
        },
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
        ("GET", "/v1/media") => ("200 OK", accounts.media(false).to_string()),
        ("GET", "/v1/media?spotify=1") => ("200 OK", accounts.media(true).to_string()),
        ("GET", "/v1/media/art") => match accounts.media_art() {
            Some(png) => ("200 OK", serde_json::json!({ "png": png }).to_string()),
            None => (
                "404 Not Found",
                serde_json::json!({ "error": "no art" }).to_string(),
            ),
        },
        ("POST", "/v1/media/control") => {
            #[derive(serde::Deserialize)]
            struct MediaControlReq {
                action: String,
                #[serde(default)]
                spotify_only: bool,
            }
            match serde_json::from_slice::<MediaControlReq>(&request.body) {
                Ok(req) => {
                    let ok = accounts.media_control(&req.action, req.spotify_only);
                    ("200 OK", serde_json::json!({ "ok": ok }).to_string())
                }
                Err(e) => error("400 Bad Request", &e.to_string()),
            }
        }
        ("POST", "/v1/panorama") => match accounts.panorama(&request.body) {
            Ok(()) => ("200 OK", "{}".to_owned()),
            Err(e) => error("400 Bad Request", &e.to_string()),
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

/// The name, file and arm model in an "add skin" request, checked: a real name (the rule for a
/// named skin) and a skin-sized PNG no larger than the library takes.
fn skin_to_add(body: &[u8]) -> std::result::Result<(String, Vec<u8>, Option<bool>), &'static str> {
    use base64::Engine as _;
    let body: serde_json::Value = serde_json::from_slice(body).map_err(|_| "not JSON")?;
    let name = body
        .get("name")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .unwrap_or_default();
    if let Some(problem) = crate::skins::name_problem(name) {
        return Err(problem);
    }
    let png = body
        .get("png")
        .and_then(|v| v.as_str())
        .and_then(|text| base64::engine::general_purpose::STANDARD.decode(text).ok())
        .ok_or("no skin file")?;
    if png.len() > crate::skins::MAX_SKIN_BYTES || crate::skins::decode(&png).is_err() {
        return Err("not a skin file");
    }
    let slim = body.get("slim").and_then(|v| v.as_bool());
    Ok((name.to_owned(), png, slim))
}

#[cfg(test)]
mod tests {
    #[test]
    fn icon_fit_keeps_small_pictures_when_shrink_only() {
        assert_eq!(super::icon_fit(259, 136, 1024, true), None);
        assert_eq!(super::icon_fit(259, 136, 64, false), Some((64, 33)));
        assert_eq!(super::icon_fit(32, 32, 64, false), Some((64, 64)));
        assert_eq!(super::icon_fit(2048, 1024, 1024, true), Some((1024, 512)));
        assert_eq!(super::icon_fit(1000, 2000, 1024, true), Some((512, 1024)));
        assert_eq!(super::icon_fit(0, 5, 64, false), None);
    }

    use super::*;

    #[derive(Default)]
    struct Fake {
        arctic_signed_in: bool,
    }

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

        fn arctic_signed_in(&self) -> bool {
            self.arctic_signed_in
        }

        fn add_offline(&self, _name: &str) -> Result<()> {
            assert!(!self.arctic_signed_in);
            Ok(())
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

    #[test]
    fn account_list_exposes_sign_in_state_and_offline_add_follows_it() {
        for arctic_signed_in in [false, true] {
            let accounts = Fake { arctic_signed_in };
            let mut request = Request {
                method: "GET".into(),
                path: "/v1/accounts".into(),
                authorized: true,
                body: Vec::new(),
            };
            let (_, legacy) = respond(&request, &accounts);
            let legacy: serde_json::Value = serde_json::from_str(&legacy).unwrap();
            request.path = "/v1/accounts?state=1".into();
            let (status, current) = respond(&request, &accounts);
            let current: serde_json::Value = serde_json::from_str(&current).unwrap();
            assert_eq!(status, "200 OK");
            assert!(legacy.is_array());
            assert_eq!(current["accounts"], legacy);
            assert_eq!(current["arctic_signed_in"], arctic_signed_in);

            request.method = "POST".into();
            request.path = "/v1/accounts/offline".into();
            request.body = br#"{"name":"Guest"}"#.to_vec();
            let (status, body) = respond(&request, &accounts);
            assert_eq!(
                status,
                if arctic_signed_in {
                    "409 Conflict"
                } else {
                    "200 OK"
                }
            );
            if arctic_signed_in {
                let conflict: serde_json::Value = serde_json::from_str(&body).unwrap();
                assert_eq!(conflict["arctic_signed_in"], true);
            }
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

    fn skin_png(w: u32, h: u32) -> Vec<u8> {
        let mut out = Vec::new();
        let mut enc = png::Encoder::new(&mut out, w, h);
        enc.set_color(png::ColorType::Rgba);
        enc.set_depth(png::BitDepth::Eight);
        let mut writer = enc.write_header().unwrap();
        writer
            .write_image_data(&vec![200u8; (w * h * 4) as usize])
            .unwrap();
        drop(writer);
        out
    }

    fn post(info: &BridgeInfo, path: &str, body: &str) -> String {
        let mut s = TcpStream::connect(("127.0.0.1", info.port)).unwrap();
        write!(
            s,
            "POST {path} HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer {}\r\nContent-Length: {}\r\n\r\n{body}",
            info.secret,
            body.len()
        )
        .unwrap();
        let mut out = String::new();
        s.read_to_string(&mut out).unwrap();
        out
    }

    #[test]
    fn add_skin_takes_a_named_skin_file_and_nothing_else() {
        use base64::Engine as _;
        type Added = Vec<(String, usize, Option<bool>)>;
        struct Library(std::sync::Arc<std::sync::Mutex<Added>>);
        impl Accounts for Library {
            fn list(&self) -> Vec<AccountEntry> {
                Vec::new()
            }
            fn session(&self, _id: &str, _force: bool) -> Result<SessionGrant> {
                Err(Error::Other("no".into()))
            }
            fn add_skin(&self, name: &str, png: &[u8], slim: Option<bool>) -> Result<()> {
                self.0
                    .lock()
                    .unwrap()
                    .push((name.to_owned(), png.len(), slim));
                Ok(())
            }
        }
        let added = std::sync::Arc::new(std::sync::Mutex::new(Vec::new()));
        let info = start(Library(added.clone())).unwrap();
        let skin = skin_png(64, 64);
        let b64 = |bytes: &[u8]| base64::engine::general_purpose::STANDARD.encode(bytes);
        let body = |name: &str, png: &[u8]| {
            serde_json::json!({ "name": name, "png": b64(png), "slim": true }).to_string()
        };
        let ok = post(&info, "/v1/skins/add", &body("  Ice Knight ", &skin));
        assert!(ok.starts_with("HTTP/1.1 200"), "{ok}");
        assert_eq!(
            *added.lock().unwrap(),
            vec![("Ice Knight".to_owned(), skin.len(), Some(true))]
        );
        // The name is required and must be a real one; the file must be a skin.
        for bad in [
            body("", &skin),
            body("ab", &skin),
            body("a3f9c2e81b", &skin),
            body("Ice Knight", &skin_png(32, 32)),
            body("Ice Knight", &skin_png(1024, 1024)),
            body("Ice Knight", &skin_png(128, 96)),
            body("Ice Knight", b"not a png"),
            r#"{"name":"Ice Knight"}"#.to_owned(),
        ] {
            let refused = post(&info, "/v1/skins/add", &bad);
            assert!(refused.starts_with("HTTP/1.1 400"), "{refused}");
        }
        assert_eq!(added.lock().unwrap().len(), 1);
        // HD skins arrive untouched.
        for (w, h) in [(128, 128), (256, 128), (512, 512)] {
            let hd = skin_png(w, h);
            let ok = post(&info, "/v1/skins/add", &body("Ice Knight", &hd));
            assert!(ok.starts_with("HTTP/1.1 200"), "{w}x{h}: {ok}");
            assert_eq!(added.lock().unwrap().last().unwrap().1, hd.len());
        }
        // A skin file larger than the 32 KB other requests may be still fits.
        let big = format!(
            r#"{{"name":"Ice Knight","png":"{}","pad":"{}"}}"#,
            b64(&skin),
            "x".repeat(200 * 1024)
        );
        assert!(post(&info, "/v1/skins/add", &big).starts_with("HTTP/1.1 200"));
        // A launcher side that has no library says so (the game then uploads the skin itself).
        let none = start(Fake::default()).unwrap();
        let unsupported = post(&none, "/v1/skins/add", &body("Ice Knight", &skin));
        assert!(unsupported.starts_with("HTTP/1.1 501"), "{unsupported}");
    }

    #[test]
    fn panorama_requests_reach_the_launcher_side() {
        struct Panoramas(std::sync::Arc<std::sync::Mutex<Vec<String>>>);
        impl Accounts for Panoramas {
            fn list(&self) -> Vec<AccountEntry> {
                Vec::new()
            }
            fn session(&self, _id: &str, _force: bool) -> Result<SessionGrant> {
                Err(Error::Other("no".into()))
            }
            fn panorama(&self, request: &[u8]) -> Result<()> {
                let body = String::from_utf8_lossy(request).into_owned();
                if !body.contains("\"dir\"") {
                    return Err(Error::Other("not a capture".into()));
                }
                self.0.lock().unwrap().push(body);
                Ok(())
            }
        }
        let got = std::sync::Arc::new(std::sync::Mutex::new(Vec::new()));
        let info = start(Panoramas(got.clone())).unwrap();
        let ok = post(&info, "/v1/panorama", r#"{"dir":"/x","action":"export"}"#);
        assert!(ok.starts_with("HTTP/1.1 200"), "{ok}");
        assert_eq!(got.lock().unwrap().len(), 1);
        let refused = post(&info, "/v1/panorama", r#"{"action":"export"}"#);
        assert!(refused.starts_with("HTTP/1.1 400"), "{refused}");
        assert!(call(&info, "POST", "/v1/panorama", "wrong").starts_with("HTTP/1.1 401"));
        // Without a launcher side for it the request is refused, not dropped silently.
        let none = start(Fake::default()).unwrap();
        assert!(post(&none, "/v1/panorama", r#"{"dir":"/x"}"#).starts_with("HTTP/1.1 400"));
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
        let info = start(Fake::default()).unwrap();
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
        let info = start(Fake::default()).unwrap();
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
