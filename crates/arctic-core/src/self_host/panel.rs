//! The web panel: the local servers in a browser on this PC.
//!
//! A small HTTP/1.1 server on 127.0.0.1 with a random port, made of a thread per request and one
//! embedded page. Every API call needs the token that only the opened address carries, and requests
//! that name another host are refused (a web page that points its own name at 127.0.0.1).

use std::collections::HashMap;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{Ipv4Addr, TcpListener, TcpStream};
use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::mpsc::RecvTimeoutError;
use std::time::Duration;

use serde::Deserialize;
use serde::de::DeserializeOwned;
use serde_json::{Value, json};

use super::{Fields, Host, Line, NewServer, Settings, Software};
use crate::{Error, Result, system};

const PAGE: &str = include_str!("panel.html");
/// Between two reads or writes; an upload may take as long as it keeps moving.
const IO_TIMEOUT: Duration = Duration::from_secs(20);
const HEARTBEAT: Duration = Duration::from_secs(15);
const MAX_HEADERS: usize = 64;
const MAX_LINE: u64 = 8 * 1024;
const MAX_JSON: u64 = 1024 * 1024;
const MAX_CONNECTIONS: usize = 64;
/// How much of a refused upload is read so the browser gets to see the answer.
const MAX_DRAIN: u64 = 64 * 1024 * 1024;

/// The page's texts in the player's language, asked for each time the page loads:
/// `{"start": "Start", …}`.
pub type Strings = Box<dyn Fn() -> Value + Send + Sync>;

/// A running panel. It runs until the launcher ends.
#[derive(Debug, Clone)]
pub struct Panel {
    port: u16,
    token: String,
}

struct Shared {
    host: Host,
    token: String,
    port: u16,
    strings: Strings,
    connections: AtomicUsize,
}

impl Panel {
    pub fn start(host: Host, strings: Strings) -> Result<Self> {
        let failed =
            |e: std::io::Error| Error::Other(format!("The web panel could not be opened: {e}"));
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).map_err(failed)?;
        let port = listener.local_addr().map_err(failed)?.port();
        let token = format!(
            "{}{}",
            uuid::Uuid::new_v4().simple(),
            uuid::Uuid::new_v4().simple()
        );
        let shared = Arc::new(Shared {
            host,
            token: token.clone(),
            port,
            strings,
            connections: AtomicUsize::new(0),
        });
        std::thread::Builder::new()
            .name("server-panel".into())
            .spawn(move || {
                for stream in listener.incoming().flatten() {
                    accept(stream, &shared);
                }
            })
            .map_err(failed)?;
        Ok(Self { port, token })
    }

    /// The address to open, on `server`'s page when given. It holds the token: never log it.
    pub fn url(&self, server: Option<&str>) -> String {
        let page = server.map(|id| format!("#{id}")).unwrap_or_default();
        format!("http://127.0.0.1:{}/?token={}{page}", self.port, self.token)
    }

    pub fn port(&self) -> u16 {
        self.port
    }
}

fn accept(stream: TcpStream, shared: &Arc<Shared>) {
    /// Counts a connection for as long as it is served.
    struct Slot(Arc<Shared>);
    impl Drop for Slot {
        fn drop(&mut self) {
            self.0.connections.fetch_sub(1, Ordering::Relaxed);
        }
    }
    let before = shared.connections.fetch_add(1, Ordering::Relaxed);
    let slot = Slot(Arc::clone(shared));
    if before >= MAX_CONNECTIONS {
        return;
    }
    let spawned = std::thread::Builder::new()
        .name("server-panel-request".into())
        .spawn(move || {
            if let Err(e) = serve(&stream, &slot.0) {
                log::debug!("server panel: {e}");
            }
        });
    if let Err(e) = spawned {
        log::warn!("server panel: {e}");
    }
}

struct Request<'a> {
    method: String,
    /// Decoded parts of the path.
    path: Vec<String>,
    query: HashMap<String, String>,
    headers: HashMap<String, String>,
    length: u64,
    body: std::io::Take<&'a mut dyn BufRead>,
}

/// What to answer: a status, and JSON.
struct Reply(u16, Value);

impl From<Error> for Reply {
    fn from(e: Error) -> Self {
        Self::error(400, &e.to_string())
    }
}

impl Reply {
    fn error(status: u16, message: &str) -> Self {
        Self(status, json!({ "error": message }))
    }

    fn done() -> Self {
        Self(200, json!({ "ok": true }))
    }

    fn json<T: serde::Serialize>(value: &T) -> Self {
        match serde_json::to_value(value) {
            Ok(value) => Self(200, value),
            Err(e) => Self::error(500, &e.to_string()),
        }
    }
}

impl Request<'_> {
    fn authorized(&self, token: &str) -> bool {
        let given = self
            .headers
            .get("authorization")
            .and_then(|v| v.strip_prefix("Bearer "))
            // EventSource can't send headers.
            .or(self.query.get("token").map(String::as_str));
        given.is_some_and(|given| same(given.as_bytes(), token.as_bytes()))
    }

    fn json<T: DeserializeOwned>(&mut self) -> std::result::Result<T, Reply> {
        if self.length > MAX_JSON {
            return Err(Reply::error(413, "That is too much data."));
        }
        let mut bytes = Vec::new();
        self.body
            .read_to_end(&mut bytes)
            .map_err(|_| Reply::error(400, "The request was cut off."))?;
        serde_json::from_slice(&bytes)
            .map_err(|e| Reply::error(400, &format!("The request is not valid: {e}")))
    }
}

fn serve(stream: &TcpStream, shared: &Shared) -> std::io::Result<()> {
    stream.set_read_timeout(Some(IO_TIMEOUT))?;
    stream.set_write_timeout(Some(IO_TIMEOUT))?;
    stream.set_nodelay(true)?;
    let mut out = stream;
    let mut reader = BufReader::new(stream);
    let mut request = match read_head(&mut reader) {
        Ok(request) => request,
        Err(e) if e.kind() == std::io::ErrorKind::InvalidData => {
            return send_json(out, &Reply::error(400, "Bad request"));
        }
        Err(e) => return Err(e),
    };
    let here = |host: &str| {
        host == format!("127.0.0.1:{}", shared.port) || host == format!("localhost:{}", shared.port)
    };
    if !request.headers.get("host").is_some_and(|h| here(h)) {
        return send_json(out, &Reply::error(403, "Wrong host"));
    }
    if request.path.is_empty() {
        // The page itself holds nothing: what it shows comes from the API.
        return if request.method == "GET" {
            send(out, 200, "text/html; charset=utf-8", PAGE.as_bytes())
        } else {
            send_json(out, &Reply::error(405, "Method not allowed"))
        };
    }
    if request.path[0] != "api" {
        return send_json(out, &Reply::error(404, "Not found"));
    }
    if !request.authorized(&shared.token) {
        return send_json(
            out,
            &Reply::error(401, "Open the panel from Arctic Launcher."),
        );
    }
    if request
        .headers
        .get("expect")
        .is_some_and(|e| e.eq_ignore_ascii_case("100-continue"))
    {
        out.write_all(b"HTTP/1.1 100 Continue\r\n\r\n")?;
    }
    let path: Vec<String> = std::mem::take(&mut request.path);
    let path: Vec<&str> = path.iter().skip(1).map(String::as_str).collect();
    if let ("GET", ["servers", id, "console", "stream"]) =
        (request.method.as_str(), path.as_slice())
    {
        let since = request
            .headers
            .get("last-event-id")
            .or(request.query.get("since"))
            .and_then(|v| v.parse().ok())
            .unwrap_or(0);
        return stream_console(out, shared, id, since);
    }
    let reply = route(shared, &mut request, &path).unwrap_or_else(|reply| reply);
    // Closing with unread data resets the connection, and the browser never sees the answer.
    if request.body.limit() <= MAX_DRAIN {
        let _ = std::io::copy(&mut request.body, &mut std::io::sink());
    }
    send_json(out, &reply)
}

#[derive(Deserialize)]
struct CommandBody {
    command: String,
}

#[derive(Deserialize)]
struct InstallBody {
    project_id: String,
}

#[derive(Deserialize)]
struct PropertiesBody {
    raw: Option<String>,
    fields: Option<Fields>,
}

fn route(
    shared: &Shared,
    request: &mut Request<'_>,
    path: &[&str],
) -> std::result::Result<Reply, Reply> {
    let host = &shared.host;
    let method = request.method.clone();
    Ok(match (method.as_str(), path) {
        ("GET", ["meta"]) => Reply(
            200,
            json!({
                "strings": (shared.strings)(),
                "total_ram_mb": system::total_memory_mb(),
                "software": Software::ALL
                    .map(|s| json!({ "id": s.id(), "label": s.label() })),
                "launcher_version": crate::APP_VERSION,
            }),
        ),
        ("GET", ["software", software, "versions"]) => {
            let software =
                Software::from_id(software).ok_or_else(|| Reply::error(404, "Not found"))?;
            Reply::json(&host.versions(software)?)
        }
        ("GET", ["servers"]) => Reply::json(&host.list()),
        ("POST", ["servers"]) => {
            let new: NewServer = request.json()?;
            let Reply(_, value) = Reply::json(&host.create(&new)?);
            Reply(201, value)
        }
        (_, ["servers", id, rest @ ..]) => {
            // One place that tells an unknown server from a bad request.
            let view = host
                .view(id)
                .map_err(|e| Reply::error(404, &e.to_string()))?;
            match (method.as_str(), rest) {
                ("GET", []) => Reply::json(&view),
                ("PATCH", []) => {
                    let settings: Settings = request.json()?;
                    Reply::json(&host.update(id, &settings)?)
                }
                ("POST", ["start"]) => {
                    host.start(id)?;
                    Reply::done()
                }
                ("POST", ["stop"]) => {
                    host.stop(id)?;
                    Reply::done()
                }
                ("POST", ["restart"]) => {
                    host.restart(id)?;
                    Reply::done()
                }
                ("POST", ["kill"]) => {
                    host.kill(id)?;
                    Reply::done()
                }
                ("GET", ["stats"]) => Reply::json(&view.stats),
                ("POST", ["command"]) => {
                    let body: CommandBody = request.json()?;
                    host.command(id, &body.command)?;
                    Reply::done()
                }
                ("GET", ["properties"]) => Reply(
                    200,
                    json!({ "fields": host.fields(id)?, "raw": host.raw_properties(id)? }),
                ),
                ("PUT", ["properties"]) => {
                    let body: PropertiesBody = request.json()?;
                    match (body.raw, body.fields) {
                        (Some(raw), None) => host.set_raw_properties(id, &raw)?,
                        (None, Some(fields)) => host.set_fields(id, &fields)?,
                        _ => return Err(Reply::error(400, "Send either fields or raw.")),
                    }
                    Reply::done()
                }
                ("GET", ["addons"]) => Reply::json(&host.addons(id)?),
                ("POST", ["addons", "upload"]) => {
                    if request.length > super::MAX_UPLOAD_BYTES {
                        return Err(Reply::error(413, "That file is too large."));
                    }
                    let name = request.query.get("name").cloned().unwrap_or_default();
                    let mut body = WholeBody(&mut request.body);
                    host.add_addon(id, &name, &mut body)?;
                    Reply(201, json!({ "ok": true }))
                }
                ("GET", ["addons", "search"]) => {
                    let text = request.query.get("q").map_or("", String::as_str);
                    let page = host.search_addons(id, text)?;
                    let hits: Vec<Value> = page
                        .hits
                        .iter()
                        .map(|h| {
                            json!({
                                "project_id": h.project_id, "title": h.title,
                                "description": h.description, "author": h.author,
                                "downloads": h.downloads,
                            })
                        })
                        .collect();
                    Reply(200, json!({ "hits": hits, "total": page.total }))
                }
                ("POST", ["addons", "install"]) => {
                    let body: InstallBody = request.json()?;
                    Reply::json(&host.install_addon(id, &body.project_id)?)
                }
                ("POST", ["addons", name, "toggle"]) => {
                    Reply(200, json!({ "enabled": host.toggle_addon(id, name)? }))
                }
                ("DELETE", ["addons", name]) => {
                    host.delete_addon(id, name)?;
                    Reply::done()
                }
                ("GET", ["backups"]) => Reply::json(&host.backups(id)?),
                ("POST", ["backups"]) => {
                    let Reply(_, value) = Reply::json(&host.backup(id)?);
                    Reply(201, value)
                }
                ("POST", ["backups", name, "restore"]) => {
                    host.restore_backup(id, name)?;
                    Reply::done()
                }
                ("DELETE", ["backups", name]) => {
                    host.delete_backup(id, name)?;
                    Reply::done()
                }
                _ => Reply::error(404, "Not found"),
            }
        }
        _ => Reply::error(404, "Not found"),
    })
}

/// Fails when the connection ends before the announced length: half an upload is not a jar.
struct WholeBody<'a, 'b>(&'a mut std::io::Take<&'b mut dyn BufRead>);

impl Read for WholeBody<'_, '_> {
    fn read(&mut self, buffer: &mut [u8]) -> std::io::Result<usize> {
        let n = self.0.read(buffer)?;
        if n == 0 && !buffer.is_empty() && self.0.limit() > 0 {
            return Err(std::io::ErrorKind::UnexpectedEof.into());
        }
        Ok(n)
    }
}

/// Server-sent events: one per console line, numbered so a reconnect continues where it was.
fn stream_console(
    mut out: &TcpStream,
    shared: &Shared,
    id: &str,
    since: u64,
) -> std::io::Result<()> {
    let Ok((past, live)) = shared.host.with_console(id, |c| {
        // Numbers start over with the launcher; a page from before starts over too.
        c.watch(if since > c.last_seq() { 0 } else { since })
    }) else {
        return send_json(out, &Reply::error(404, "That server no longer exists."));
    };
    head(out, 200, "text/event-stream", None)?;
    let event = |line: &Line| {
        let text = Value::from(&*line.text);
        format!("id: {}\ndata: {text}\n\n", line.seq)
    };
    out.write_all(past.iter().map(event).collect::<String>().as_bytes())?;
    // The page shows what it has once this arrives, even with an empty console.
    out.write_all(b": ready\n\n")?;
    loop {
        match live.recv_timeout(HEARTBEAT) {
            Ok(line) => {
                // Whatever else is waiting goes in the same write.
                let mut text = event(&line);
                live.try_iter().take(500).for_each(|l| text += &event(&l));
                out.write_all(text.as_bytes())?;
            }
            // Also how a closed page is noticed.
            Err(RecvTimeoutError::Timeout) => out.write_all(b": ping\n\n")?,
            Err(RecvTimeoutError::Disconnected) => return Ok(()),
        }
    }
}

fn reason(status: u16) -> &'static str {
    match status {
        200 => "OK",
        201 => "Created",
        400 => "Bad Request",
        401 => "Unauthorized",
        403 => "Forbidden",
        404 => "Not Found",
        405 => "Method Not Allowed",
        413 => "Content Too Large",
        _ => "Internal Server Error",
    }
}

fn head(
    mut out: &TcpStream,
    status: u16,
    content_type: &str,
    length: Option<usize>,
) -> std::io::Result<()> {
    let length = length
        .map(|n| format!("Content-Length: {n}\r\n"))
        .unwrap_or_default();
    let reason = reason(status);
    // The page is one file and only ever talks to this server.
    let head = format!(
        "HTTP/1.1 {status} {reason}\r\n\
         Content-Type: {content_type}\r\n\
         {length}\
         Connection: close\r\n\
         Cache-Control: no-store\r\n\
         X-Content-Type-Options: nosniff\r\n\
         X-Frame-Options: DENY\r\n\
         Referrer-Policy: no-referrer\r\n\
         Content-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; \
         style-src 'unsafe-inline'; img-src data:; connect-src 'self'; \
         base-uri 'none'; form-action 'none'; frame-ancestors 'none'\r\n\r\n"
    );
    out.write_all(head.as_bytes())
}

fn send(mut out: &TcpStream, status: u16, content_type: &str, body: &[u8]) -> std::io::Result<()> {
    head(out, status, content_type, Some(body.len()))?;
    out.write_all(body)?;
    out.flush()
}

fn send_json(out: &TcpStream, reply: &Reply) -> std::io::Result<()> {
    send(
        out,
        reply.0,
        "application/json",
        reply.1.to_string().as_bytes(),
    )
}

fn read_head(reader: &mut dyn BufRead) -> std::io::Result<Request<'_>> {
    let bad = || std::io::Error::new(std::io::ErrorKind::InvalidData, "bad request");
    let mut line = String::new();
    read_line(reader, &mut line)?;
    let mut parts = line.split_whitespace();
    let method = parts.next().ok_or_else(bad)?.to_owned();
    let target = parts.next().ok_or_else(bad)?.to_owned();
    let mut headers = HashMap::new();
    loop {
        read_line(reader, &mut line)?;
        let header = line.trim_end();
        if header.is_empty() {
            break;
        }
        let (name, value) = header.split_once(':').ok_or_else(bad)?;
        headers.insert(name.to_ascii_lowercase(), value.trim().to_owned());
        if headers.len() > MAX_HEADERS {
            return Err(bad());
        }
    }
    // Browsers always send a length; a body without one would be taken for the next request.
    if headers.contains_key("transfer-encoding") {
        return Err(bad());
    }
    let length = match headers.get("content-length") {
        Some(n) => n.parse().map_err(|_| bad())?,
        None => 0,
    };
    let (path, query) = target.split_once('?').unwrap_or((&target, ""));
    let path = path
        .split('/')
        .filter(|part| !part.is_empty())
        .map(|part| decode(part, false).ok_or_else(bad))
        .collect::<std::io::Result<_>>()?;
    let query = query
        .split('&')
        .filter(|pair| !pair.is_empty())
        .map(|pair| {
            let (key, value) = pair.split_once('=').unwrap_or((pair, ""));
            Some((decode(key, true)?, decode(value, true)?))
        })
        .collect::<Option<_>>()
        .ok_or_else(bad)?;
    Ok(Request {
        method,
        path,
        query,
        headers,
        length,
        body: reader.take(length),
    })
}

fn read_line(reader: &mut dyn BufRead, line: &mut String) -> std::io::Result<()> {
    line.clear();
    reader.take(MAX_LINE).read_line(line)?;
    if line.ends_with('\n') {
        Ok(())
    } else if line.is_empty() {
        Err(std::io::ErrorKind::UnexpectedEof.into())
    } else {
        Err(std::io::ErrorKind::InvalidData.into())
    }
}

/// Percent-decoding; `None` for broken escapes and text that is not UTF-8.
fn decode(text: &str, plus_is_blank: bool) -> Option<String> {
    let mut out = Vec::with_capacity(text.len());
    let mut bytes = text.bytes();
    while let Some(b) = bytes.next() {
        out.push(match b {
            b'%' => {
                let digit = |b: u8| char::from(b).to_digit(16);
                let (high, low) = (digit(bytes.next()?)?, digit(bytes.next()?)?);
                (high * 16 + low) as u8
            }
            b'+' if plus_is_blank => b' ',
            b => b,
        });
    }
    String::from_utf8(out).ok()
}

/// Comparison that takes the same time wherever the first difference is.
fn same(a: &[u8], b: &[u8]) -> bool {
    a.len() == b.len() && a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

#[cfg(test)]
mod tests {
    use super::super::addons::tests::jar_bytes;
    use super::super::tests::test_host;
    use super::*;

    struct Client {
        panel: Panel,
        host: Host,
        _dir: tempfile::TempDir,
    }

    fn client() -> Client {
        let (dir, host) = test_host();
        let panel = Panel::start(host.clone(), Box::new(|| json!({ "start": "Başlat" }))).unwrap();
        Client {
            panel,
            host,
            _dir: dir,
        }
    }

    impl Client {
        fn raw(&self, request: &[u8]) -> (u16, String) {
            let mut stream = TcpStream::connect(("127.0.0.1", self.panel.port)).unwrap();
            stream
                .set_read_timeout(Some(Duration::from_secs(10)))
                .unwrap();
            stream.write_all(request).unwrap();
            let mut answer = String::new();
            stream.read_to_string(&mut answer).unwrap();
            let status = answer.split(' ').nth(1).unwrap().parse().unwrap();
            let body = answer.split_once("\r\n\r\n").unwrap().1.to_owned();
            (status, body)
        }

        fn send(&self, method: &str, path: &str, body: &[u8]) -> (u16, Value) {
            let mut request = format!(
                "{method} /api/{path} HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nAuthorization: Bearer {}\r\nContent-Length: {}\r\n\r\n",
                self.panel.port,
                self.panel.token,
                body.len()
            )
            .into_bytes();
            request.extend_from_slice(body);
            let (status, body) = self.raw(&request);
            (status, serde_json::from_str(&body).unwrap())
        }

        fn get(&self, path: &str) -> (u16, Value) {
            self.send("GET", path, b"")
        }

        fn create(&self) -> String {
            let new = json!({
                "name": "Test", "software": "paper", "mc_version": "1.21.8",
                "ram_mb": 1024, "cpu_percent_cap": 50, "eula_accepted": true
            });
            let (status, made) = self.send("POST", "servers", new.to_string().as_bytes());
            assert_eq!(status, 201, "{made}");
            made["id"].as_str().unwrap().to_owned()
        }
    }

    #[test]
    fn the_page_is_open_and_the_api_needs_the_token() {
        let c = client();
        let port = c.panel.port;
        let (status, page) =
            c.raw(format!("GET / HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\n\r\n").as_bytes());
        assert_eq!(status, 200);
        assert!(page.contains("<!doctype html>") && !page.contains(&c.panel.token));
        let ask = |head: &str| c.raw(format!("{head}\r\n\r\n").as_bytes()).0;
        let host = format!("Host: localhost:{port}");
        let token = &c.panel.token;
        assert_eq!(ask(&format!("GET /api/servers HTTP/1.1\r\n{host}")), 401);
        assert_eq!(
            ask(&format!("GET /api/servers?token=x HTTP/1.1\r\n{host}")),
            401
        );
        assert_eq!(
            ask(&format!(
                "GET /api/servers?token={token} HTTP/1.1\r\n{host}"
            )),
            200
        );
        // DNS rebinding: another name for this address.
        assert_eq!(
            ask(&format!(
                "GET /api/servers?token={token} HTTP/1.1\r\nHost: evil.example:{port}"
            )),
            403
        );
        assert_eq!(
            ask(&format!("GET /api/servers?token={token} HTTP/1.1")),
            403
        );
        assert_eq!(ask("nonsense"), 400);
        assert_eq!(ask(&format!("GET /etc/passwd HTTP/1.1\r\n{host}")), 404);
    }

    #[test]
    fn servers_are_made_listed_and_changed() {
        let c = client();
        assert_eq!(c.get("servers"), (200, json!([])));
        let id = c.create();
        let (_, list) = c.get("servers");
        assert_eq!(list[0]["id"], id);
        assert_eq!(list[0]["stats"]["state"], "offline");
        assert_eq!(list[0]["join_address"], "localhost:25565");
        assert_eq!(list[0]["tunnel"]["state"], "local_only");
        let refused = json!({ "name": "x", "software": "paper", "mc_version": "1.21.8" });
        let (status, answer) = c.send("POST", "servers", refused.to_string().as_bytes());
        assert_eq!(status, 400);
        assert!(answer["error"].as_str().unwrap().contains("EULA"));
        let (status, changed) = c.send("PATCH", &format!("servers/{id}"), br#"{"ram_mb": 1536}"#);
        assert_eq!((status, &changed["ram_mb"]), (200, &json!(1536)));
        assert_eq!(
            c.send("PATCH", &format!("servers/{id}"), br#"{"ram_mb": 1}"#)
                .0,
            400
        );
        let (_, stats) = c.get(&format!("servers/{id}/stats"));
        assert_eq!(stats["state"], "offline");
        assert_eq!(c.get("servers/nope/stats").0, 404);
        assert_eq!(c.get(&format!("servers/{id}/nope")).0, 404);
        let command = br#"{"command": "say hi"}"#;
        assert_eq!(
            c.send("POST", &format!("servers/{id}/command"), command).0,
            400
        );
        for order in ["stop", "kill"] {
            assert_eq!(c.send("POST", &format!("servers/{id}/{order}"), b"").0, 200);
        }
        assert_eq!(c.get("meta").1["strings"]["start"], "Başlat");
    }

    #[test]
    fn properties_are_edited_by_field_and_raw() {
        let c = client();
        let path = format!("servers/{}/properties", c.create());
        let (_, mut now) = c.get(&path);
        assert_eq!(now["fields"]["motd"], "Test");
        now["fields"]["motd"] = "Çok iyi §b❄".into();
        now["fields"]["server-port"] = 25599.into();
        let body = json!({ "fields": now["fields"] }).to_string();
        assert_eq!(c.send("PUT", &path, body.as_bytes()).0, 200);
        let (_, after) = c.get(&path);
        assert_eq!(after["fields"], now["fields"]);
        assert_eq!(c.get("servers").1[0]["port"], 25599);
        let raw = json!({ "raw": "# mine\npvp=false\n" }).to_string();
        assert_eq!(c.send("PUT", &path, raw.as_bytes()).0, 200);
        let (_, after) = c.get(&path);
        assert_eq!(after["raw"], "# mine\npvp=false\n");
        assert_eq!(after["fields"]["pvp"], false);
        assert_eq!(c.send("PUT", &path, b"{}").0, 400);
        assert_eq!(c.send("PUT", &path, b"{").0, 400);
    }

    #[test]
    fn addons_are_uploaded_switched_and_deleted() {
        let c = client();
        let base = format!("servers/{}/addons", c.create());
        let upload = |name: &str, body: &[u8]| {
            c.send("POST", &format!("{base}/upload?name={name}"), body)
                .0
        };
        assert_eq!(upload("My%20Plugin%2B1.jar", &jar_bytes()), 201);
        assert_eq!(upload("..%2F..%2Fevil.jar", &jar_bytes()), 400);
        assert_eq!(upload("fake.jar", b"no zip"), 400);
        let (_, list) = c.get(&base);
        assert_eq!(list.as_array().unwrap().len(), 1);
        assert_eq!(list[0]["file_name"], "My Plugin+1.jar");
        let one = format!("{base}/My%20Plugin%2B1.jar");
        let (_, toggled) = c.send("POST", &format!("{one}/toggle"), b"");
        assert_eq!(toggled["enabled"], false);
        assert_eq!(c.send("DELETE", &one, b"").0, 200);
        assert_eq!(c.get(&base).1, json!([]));
        assert_eq!(
            c.send("DELETE", &format!("{base}/..%2Fserver.json"), b"").0,
            400
        );
    }

    #[test]
    fn a_cut_off_upload_is_not_kept() {
        let c = client();
        let base = format!("servers/{}/addons", c.create());
        let body = jar_bytes();
        let mut stream = TcpStream::connect(("127.0.0.1", c.panel.port)).unwrap();
        write!(
            stream,
            "POST /api/{base}/upload?name=a.jar HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nAuthorization: Bearer {}\r\nContent-Length: {}\r\n\r\n",
            c.panel.port, c.panel.token, body.len() + 100
        )
        .unwrap();
        stream.write_all(&body).unwrap();
        stream.shutdown(std::net::Shutdown::Write).unwrap();
        let mut answer = String::new();
        stream.read_to_string(&mut answer).unwrap();
        assert!(answer.starts_with("HTTP/1.1 400"), "{answer}");
        assert_eq!(c.get(&base).1, json!([]));
    }

    #[test]
    fn backups_are_made_restored_and_deleted() {
        let c = client();
        let id = c.create();
        let base = format!("servers/{id}/backups");
        assert_eq!(c.send("POST", &base, b"").0, 400, "no world yet");
        let level = c.host.folder(&id).unwrap().join("world/level.dat");
        std::fs::create_dir_all(level.parent().unwrap()).unwrap();
        std::fs::write(&level, "one").unwrap();
        let (status, made) = c.send("POST", &base, b"");
        assert_eq!(status, 201);
        std::fs::write(&level, "two").unwrap();
        let name = made["name"].as_str().unwrap();
        assert_eq!(c.get(&base).1[0]["name"], name);
        assert_eq!(
            c.send("POST", &format!("{base}/{name}/restore"), b"").0,
            200
        );
        assert_eq!(std::fs::read_to_string(&level).unwrap(), "one");
        assert_eq!(c.send("DELETE", &format!("{base}/{name}"), b"").0, 200);
        assert_eq!(c.get(&base).1, json!([]));
    }

    #[test]
    fn the_console_streams_the_past_then_the_present() {
        let c = client();
        let id = c.create();
        let push = |text: &str| {
            c.host
                .with_console(&id, |console| console.push(text))
                .unwrap()
        };
        push("first");
        push("two \"quoted\" \u{1b}[31mred");
        let mut stream = TcpStream::connect(("127.0.0.1", c.panel.port)).unwrap();
        stream
            .set_read_timeout(Some(Duration::from_secs(10)))
            .unwrap();
        write!(
            stream,
            "GET /api/servers/{id}/console/stream?token={} HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nLast-Event-ID: 1\r\n\r\n",
            c.panel.token, c.panel.port
        )
        .unwrap();
        let mut lines = BufReader::new(stream)
            .lines()
            .map(std::result::Result::unwrap);
        let head: Vec<String> = lines.by_ref().take_while(|l| !l.is_empty()).collect();
        assert!(head.iter().any(|l| l == "Content-Type: text/event-stream"));
        let mut next = |start: &str| lines.find(|l| l.starts_with(start)).unwrap();
        assert_eq!(next("id:"), "id: 2");
        let text: String = serde_json::from_str(&next("data:")["data: ".len()..]).unwrap();
        assert_eq!(text, "two \"quoted\" \u{1b}[31mred");
        next(": ready");
        push("live");
        assert_eq!(next("data:"), "data: \"live\"");
    }

    #[test]
    fn escapes_are_decoded_strictly() {
        assert_eq!(decode("a%20b+c", false).as_deref(), Some("a b+c"));
        assert_eq!(decode("a%20b+c", true).as_deref(), Some("a b c"));
        for bad in ["%", "%2", "%zz", "%+1", "%ff"] {
            assert_eq!(decode(bad, false), None, "{bad}");
        }
    }
}
