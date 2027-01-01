//! Client for the Arctic cosmetics server (see the `arctic-cosmetics`
//! crate). A player's look (skin, model, cape) is chosen locally and
//! published; every Arctic client then shows it. Nothing is locked: the
//! server only checks who is publishing, so nobody can change someone
//! else's look. Microsoft accounts prove it through Mojang's session server
//! (like a Minecraft server does); offline names are claimed with a key the
//! launcher keeps.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

use base64::Engine;
use base64::engine::general_purpose::STANDARD;
use serde::{Deserialize, Serialize};

use crate::auth::{Account, AccountKind, now_secs};
use crate::net::{agent, get_with_deadline};
use crate::skins::Variant;
use crate::storage::{DataDirs, load_json, save_json};
use crate::{Error, Result};

pub const DEFAULT_URL: &str = "https://cosmetics.arcticlauncher.com";
const JOIN_URL: &str = "https://sessionserver.mojang.com/session/minecraft/join";
const MAX_BYTES: u64 = 2 * 1024 * 1024;
const CREDENTIALS_FILE: &str = "cosmetics.json";
/// Reuse a session token until it's this close to expiring.
const TOKEN_MARGIN_SECS: u64 = 3600;

/// Server to use: `ARCTIC_COSMETICS_URL` or the default.
pub fn base_url() -> String {
    std::env::var(crate::arctic_mod::COSMETICS_URL_ENV)
        .ok()
        .filter(|u| u.starts_with("http://") || u.starts_with("https://"))
        .unwrap_or_else(|| DEFAULT_URL.to_owned())
        .trim_end_matches('/')
        .to_owned()
}

/// A cape offered to everyone.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
pub struct Preset {
    pub id: String,
    pub name: String,
    /// Texture hash.
    pub texture: String,
    /// Animation frames (1: a still cape; older servers don't say).
    #[serde(default = "one_frame")]
    pub frames: u32,
    /// Frames per second when animated (older servers don't say: 8).
    #[serde(default = "default_fps")]
    pub fps: u32,
    /// The still image (texture hash) shown when the wearer turns
    /// "Animate" off; only animated capes have one.
    #[serde(default)]
    pub still: Option<String>,
}

fn one_frame() -> u32 {
    1
}

fn default_fps() -> u32 {
    DEFAULT_CAPE_FPS
}

impl Preset {
    /// A cape that moves (more than one frame).
    pub fn animated(&self) -> bool {
        self.frames > 1
    }

    /// Whether an animated cape can be switched to a still one.
    pub fn has_still(&self) -> bool {
        self.animated() && self.still.is_some()
    }

    /// How long each frame shows.
    pub fn frame_secs(&self) -> f64 {
        1.0 / f64::from(self.fps.clamp(1, MAX_CAPE_FPS))
    }

    /// Whether `hash` is this cape, animated or its still.
    pub fn is_texture(&self, hash: &str) -> bool {
        self.texture == hash || self.still.as_deref() == Some(hash)
    }

    /// What to publish to wear this cape: the animated cape, or (when the
    /// wearer turned "Animate" off and the cape has a still) its still.
    pub fn choice(&self, animate: bool) -> CapeChoice {
        match (&self.still, animate) {
            (Some(still), false) if self.animated() => {
                CapeChoice::Custom(Texture::Hash(still.clone()))
            }
            _ => CapeChoice::Preset(self.id.clone()),
        }
    }
}

/// A published look; textures are hashes (`texture()` fetches them).
#[derive(Debug, Clone, Default, PartialEq, Eq, Deserialize)]
pub struct Look {
    pub skin: Option<String>,
    #[serde(default)]
    pub model: String,
    pub cape: Option<String>,
    /// Worn 3D cosmetics (catalog ids).
    #[serde(default)]
    pub cosmetics: Vec<String>,
    /// How some of them sit, by id.
    #[serde(default)]
    pub fit: std::collections::BTreeMap<String, Fit>,
    /// Custom nametag and animated badge styling (omitted when default/unset).
    #[serde(default)]
    pub nametag: Option<NametagStyle>,
}

/// Custom nametag & badge animation styling synced via `/v1/look` and `/v1/players`.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, Deserialize)]
#[serde(default)]
pub struct NametagStyle {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub badge_color: Option<u32>,
    pub badge_anim: String,
    pub name_mode: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub name_color: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub name_color2: Option<u32>,
    pub name_anim: String,
    pub speed: u8,
}

impl Default for NametagStyle {
    fn default() -> Self {
        Self {
            badge_color: None,
            badge_anim: "none".to_owned(),
            name_mode: "default".to_owned(),
            name_color: None,
            name_color2: None,
            name_anim: "none".to_owned(),
            speed: 1,
        }
    }
}

impl NametagStyle {
    pub fn is_default(&self) -> bool {
        *self == Self::default()
    }
}

/// Half pixels a face cosmetic can move up or down (the server keeps it within this).
pub const FIT_UP: i8 = 6;
/// Half pixels a face cosmetic can move forward or back.
pub const FIT_FORWARD: i8 = 4;

/// How a cosmetic sits: moved in half pixels (up; forward, toward the face), or worn on the other
/// side, mirrored (a shoulder pet).
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, serde::Serialize, Deserialize)]
pub struct Fit {
    #[serde(default)]
    pub up: i8,
    #[serde(default)]
    pub forward: i8,
    #[serde(default)]
    pub mirror: bool,
}

impl Fit {
    pub fn is_default(&self) -> bool {
        *self == Fit::default()
    }
}

impl Look {
    pub fn variant(&self) -> Variant {
        if self.model == "slim" {
            Variant::Slim
        } else {
            Variant::Classic
        }
    }
}

/// A texture to publish: a new image, or one the server already has.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Texture {
    Png(Vec<u8>),
    Hash(String),
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CapeChoice {
    Preset(String),
    Custom(Texture),
}

/// What to publish. `None` parts are removed.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct NewLook {
    pub skin: Option<(Texture, Variant)>,
    pub cape: Option<CapeChoice>,
    /// Cosmetics to wear; `None` leaves the current ones on.
    pub cosmetics: Option<Vec<String>>,
    /// How they sit; `None` leaves the current fits.
    pub fit: Option<std::collections::BTreeMap<String, Fit>>,
    /// Tri-state: `None` omits the field (keeps server copy); `Some(None)` resets; `Some(Some(s))` updates.
    pub nametag: Option<Option<NametagStyle>>,
}

impl NewLook {
    /// The look as currently published (references stored textures).
    pub fn from_look(look: &Look, presets: &[Preset]) -> Self {
        let skin = look
            .skin
            .clone()
            .map(|h| (Texture::Hash(h), look.variant()));
        let cape =
            look.cape
                .as_deref()
                .map(|hash| match presets.iter().find(|p| p.texture == hash) {
                    Some(p) => CapeChoice::Preset(p.id.clone()),
                    // A still image stays the still it is (never silently animated again).
                    None => CapeChoice::Custom(Texture::Hash(hash.to_owned())),
                });
        Self {
            skin,
            cape,
            cosmetics: None,
            fit: None,
            nametag: None,
        }
    }
}

fn texture_json(texture: &Texture) -> serde_json::Value {
    match texture {
        Texture::Png(png) => serde_json::json!({ "png": STANDARD.encode(png) }),
        Texture::Hash(hash) => serde_json::json!({ "hash": hash }),
    }
}

pub fn catalog(base: &str) -> Result<Vec<Preset>> {
    get(&format!("{base}/v1/catalog"), None)
}

pub fn catalog_before(base: &str, deadline: Instant) -> Result<Vec<Preset>> {
    let mut resp = get_with_deadline(&format!("{base}/v1/catalog"), Some(deadline))?;
    Ok(resp.body_mut().with_config().limit(MAX_BYTES).read_json()?)
}

/// The name the server stores a PNG under (its SHA-1), so an uploaded or
/// library image can be matched to a look without asking the server.
pub fn texture_hash(png: &[u8]) -> String {
    use sha1::Digest;
    hex::encode(sha1::Sha1::digest(png))
}

/// A texture by hash (PNG).
pub fn texture(base: &str, hash: &str) -> Result<Vec<u8>> {
    texture_with_deadline(base, hash, None)
}

pub fn texture_before(base: &str, hash: &str, deadline: Instant) -> Result<Vec<u8>> {
    texture_with_deadline(base, hash, Some(deadline))
}

fn texture_with_deadline(base: &str, hash: &str, deadline: Option<Instant>) -> Result<Vec<u8>> {
    if hash.len() != 40 || !hash.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err(Error::Other("bad texture hash".into()));
    }
    let mut resp = get_with_deadline(&format!("{base}/v1/textures/{hash}.png"), deadline)?;
    Ok(resp
        .body_mut()
        .with_config()
        .limit(MAX_BYTES)
        .read_to_vec()?)
}

pub fn my_look(base: &str, token: &str) -> Result<Look> {
    get(&format!("{base}/v1/look"), Some(token))
}

/// Replace the published look.
pub fn set_look(base: &str, token: &str, look: &NewLook) -> Result<Look> {
    set_look_before(base, token, look, Instant::now() + Duration::from_secs(25))
}

pub fn set_look_before(base: &str, token: &str, look: &NewLook, deadline: Instant) -> Result<Look> {
    put_look_before(&agent(), base, token, look, deadline)
}

fn put_look_before(
    agent: &ureq::Agent,
    base: &str,
    token: &str,
    look: &NewLook,
    deadline: Instant,
) -> Result<Look> {
    let skin = look.skin.as_ref().map(|(texture, variant)| {
        let mut part = texture_json(texture);
        part["model"] = variant.api_name().into();
        part
    });
    let cape = look.cape.as_ref().map(|c| match c {
        CapeChoice::Preset(id) => serde_json::json!({ "preset": id }),
        CapeChoice::Custom(texture) => texture_json(texture),
    });
    let remaining = deadline
        .checked_duration_since(Instant::now())
        .filter(|left| !left.is_zero())
        .ok_or(Error::ArcticRequestTimedOut)?;
    let mut resp = agent
        .put(&format!("{base}/v1/look"))
        .header("Authorization", &format!("Bearer {token}"))
        .config()
        .timeout_global(Some(remaining))
        .http_status_as_error(false)
        .build()
        .send_json({
            let mut body = serde_json::json!({ "skin": skin, "cape": cape });
            if let Some(ids) = &look.cosmetics {
                body["cosmetics"] = serde_json::json!(ids);
            }
            if let Some(fit) = &look.fit {
                body["fit"] = serde_json::json!(fit);
            }
            if let Some(nametag) = &look.nametag {
                body["nametag"] = serde_json::json!(nametag);
            }
            body
        })
        .map_err(crate::arctic_account::account_request_error)?;
    let status = resp.status().as_u16();
    if matches!(status, 401 | 403) {
        return Err(Error::Auth(server_error(&mut resp, status)));
    }
    if !(200..300).contains(&status) {
        return Err(Error::Other(server_error(&mut resp, status)));
    }
    resp.body_mut()
        .with_config()
        .limit(MAX_BYTES)
        .read_json()
        .map_err(crate::arctic_account::account_request_error)
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct ServerError {
    error: String,
    #[cfg(any(feature = "offline-accounts", test))]
    code: String,
}

fn read_server_error(resp: &mut ureq::http::Response<ureq::Body>) -> ServerError {
    resp.body_mut()
        .with_config()
        .limit(64 * 1024)
        .read_json()
        .unwrap_or_default()
}

fn server_error_text(status: u16, detail: String) -> String {
    match (status, detail.is_empty()) {
        (_, false) => format!("Arctic: {detail}"),
        (429, true) => "Too many changes at once. Wait a minute and try again.".into(),
        _ => format!("The Arctic server returned {status}."),
    }
}

pub(crate) fn server_error(resp: &mut ureq::http::Response<ureq::Body>, status: u16) -> String {
    server_error_text(status, read_server_error(resp).error)
}

// ---- Gallery ------------------------------------------------------------

/// A skin shared to the community gallery.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
pub struct GalleryItem {
    pub id: String,
    pub name: String,
    /// Texture hash.
    pub texture: String,
    pub model: String,
    #[serde(default)]
    pub category: String,
    pub author: String,
    #[serde(default)]
    pub downloads: i64,
}

impl GalleryItem {
    pub fn variant(&self) -> Variant {
        if self.model == "slim" {
            Variant::Slim
        } else {
            Variant::Classic
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Deserialize)]
pub struct GalleryPage {
    pub items: Vec<GalleryItem>,
    pub total: i64,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum GallerySort {
    #[default]
    Popular,
    New,
}

/// Skins asked for per request (the server allows 48).
pub const GALLERY_PAGE: usize = 48;

/// Browse the gallery (`query` matches names and authors); `offset` pages on.
pub fn gallery(base: &str, sort: GallerySort, query: &str, offset: usize) -> Result<GalleryPage> {
    gallery_in_collection(base, sort, query, "", offset)
}

/// Browse one curated skin collection; an empty category includes everything.
pub fn gallery_in_collection(
    base: &str,
    sort: GallerySort,
    query: &str,
    category: &str,
    offset: usize,
) -> Result<GalleryPage> {
    let sort = sort_param(sort);
    let q = percent_encode_query(query);
    get(
        &format!(
            "{base}/v1/gallery?sort={sort}&q={q}&category={category}&offset={offset}&limit={GALLERY_PAGE}"
        ),
        None,
    )
}

fn sort_param(sort: GallerySort) -> &'static str {
    match sort {
        GallerySort::Popular => "popular",
        GallerySort::New => "new",
    }
}

/// Percent-encode the UTF-8 bytes of everything but ASCII letters and digits.
fn percent_encode_query(query: &str) -> String {
    query
        .trim()
        .bytes()
        .map(|b| {
            if b.is_ascii_alphanumeric() {
                (b as char).to_string()
            } else {
                format!("%{b:02X}")
            }
        })
        .collect()
}

/// A cape shared to the community cape gallery.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
pub struct CapeGalleryItem {
    pub id: String,
    pub name: String,
    /// Texture hash.
    pub texture: String,
    pub author: String,
    #[serde(default)]
    pub downloads: i64,
    #[serde(default)]
    pub created: u64,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Deserialize)]
pub struct CapeGalleryPage {
    pub items: Vec<CapeGalleryItem>,
    pub total: i64,
}

/// What the server answered to a shared cape.
#[derive(Debug, Clone, Default, PartialEq, Eq, Deserialize)]
pub struct CapeShared {
    pub id: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub texture: String,
    #[serde(default)]
    pub author: String,
    #[serde(default)]
    pub pending: bool,
}

/// Source image when sharing a cape to the gallery.
pub enum CapeShareSource<'a> {
    /// PNG or animated GIF file bytes (`png` field in JSON).
    Bytes(&'a [u8]),
    /// Existing cape texture hash already stored on the cosmetics server (`hash` field).
    Hash(&'a str),
}

/// Browse the community cape gallery (`Ok(None)` when an older server answers 404).
pub fn cape_gallery(
    base: &str,
    sort: GallerySort,
    query: &str,
    offset: usize,
) -> Result<Option<CapeGalleryPage>> {
    let sort = sort_param(sort);
    let q = percent_encode_query(query);
    let url =
        format!("{base}/v1/cape-gallery?sort={sort}&q={q}&offset={offset}&limit={GALLERY_PAGE}");
    let mut resp = agent()
        .get(&url)
        .config()
        .http_status_as_error(false)
        .build()
        .call()?;
    let status = resp.status().as_u16();
    if status == 404 {
        return Ok(None);
    }
    if !(200..300).contains(&status) {
        return Err(Error::Other(server_error(&mut resp, status)));
    }
    Ok(Some(
        resp.body_mut().with_config().limit(MAX_BYTES).read_json()?,
    ))
}

/// Count a use of a gallery cape and get its texture hash.
pub fn cape_gallery_use(base: &str, id: &str) -> Result<String> {
    #[derive(Deserialize)]
    struct Used {
        texture: String,
    }
    let mut resp = agent()
        .post(&format!("{base}/v1/cape-gallery/{}/use", url_segment(id)))
        .config()
        .http_status_as_error(false)
        .build()
        .send_json(serde_json::json!({}))?;
    let status = resp.status().as_u16();
    if !(200..300).contains(&status) {
        return Err(Error::Other(server_error(&mut resp, status)));
    }
    let used: Used = resp.body_mut().with_config().limit(MAX_BYTES).read_json()?;
    Ok(used.texture)
}

/// Count a use of a gallery skin and get its texture hash.
pub fn gallery_use(base: &str, id: &str) -> Result<String> {
    #[derive(Deserialize)]
    struct Used {
        texture: String,
    }
    let used: Used = post(
        &format!("{base}/v1/gallery/{}/use", url_segment(id)),
        &serde_json::json!({}),
    )?;
    Ok(used.texture)
}

/// What the server answered to a shared skin.
#[derive(Debug, Clone, Default, PartialEq, Eq, Deserialize)]
pub struct GalleryShared {
    pub id: String,
    #[serde(default)]
    pub name: String,
    /// True while the skin waits for review.
    #[serde(default)]
    pub pending: bool,
}

/// Why sharing a skin failed.
#[derive(Debug)]
pub enum GalleryShareError {
    /// The server refused the skin with a 400: `code` is its machine-readable reason
    /// (`name_not_allowed`, `name_already_used`; empty for older format errors) and `message` its text.
    Refused { code: String, message: String },
    /// Anything else (network, auth, size, rate limit).
    Other(Error),
}

impl GalleryShareError {
    /// Build the error from a non-2xx answer's status and JSON body.
    pub fn from_response(status: u16, body: &[u8]) -> Self {
        #[derive(Deserialize, Default)]
        struct Body {
            #[serde(default)]
            error: String,
            #[serde(default)]
            code: String,
        }
        let parsed: Body = serde_json::from_slice(body).unwrap_or_default();
        if status == 400 && !(parsed.code.is_empty() && parsed.error.is_empty()) {
            return Self::Refused {
                code: parsed.code,
                message: parsed.error,
            };
        }
        Self::Other(Error::Other(match (status, parsed.error.is_empty()) {
            (_, false) => format!("Arctic: {}", parsed.error),
            (429, true) => "Too many changes at once. Wait a minute and try again.".into(),
            _ => format!("The Arctic server returned {status}."),
        }))
    }
}

impl std::fmt::Display for GalleryShareError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Refused { message, .. } if !message.is_empty() => write!(f, "Arctic: {message}"),
            Self::Refused { code, .. } => write!(f, "Arctic: {code}"),
            Self::Other(e) => write!(f, "{e}"),
        }
    }
}

impl From<Error> for GalleryShareError {
    fn from(e: Error) -> Self {
        Self::Other(e)
    }
}

impl From<ureq::Error> for GalleryShareError {
    fn from(e: ureq::Error) -> Self {
        Self::Other(e.into())
    }
}

impl From<GalleryShareError> for Error {
    fn from(e: GalleryShareError) -> Self {
        match e {
            GalleryShareError::Other(e) => e,
            refused => Error::Other(refused.to_string()),
        }
    }
}

/// Share a skin to the gallery under the name the player typed.
pub fn gallery_share(
    base: &str,
    token: &str,
    png: &[u8],
    variant: Variant,
    name: &str,
) -> std::result::Result<GalleryShared, GalleryShareError> {
    send_gallery_share(
        &format!("{base}/v1/gallery"),
        token,
        serde_json::json!({
            "png": STANDARD.encode(png),
            "model": variant.api_name(),
            "name": name,
        }),
    )
}

/// Share a PNG/GIF cape or an existing custom cape hash to the community cape gallery.
pub fn cape_gallery_share(
    base: &str,
    token: &str,
    source: CapeShareSource<'_>,
    name: &str,
) -> std::result::Result<CapeShared, GalleryShareError> {
    let payload = match source {
        CapeShareSource::Bytes(bytes) => serde_json::json!({
            "png": STANDARD.encode(bytes),
            "name": name,
        }),
        CapeShareSource::Hash(hash) => serde_json::json!({
            "hash": hash,
            "name": name,
        }),
    };
    send_gallery_share(&format!("{base}/v1/cape-gallery"), token, payload)
}

fn send_gallery_share<T: serde::de::DeserializeOwned + Default>(
    url: &str,
    token: &str,
    payload: serde_json::Value,
) -> std::result::Result<T, GalleryShareError> {
    let mut resp = agent()
        .post(url)
        .header("Authorization", &format!("Bearer {token}"))
        .config()
        .http_status_as_error(false)
        .build()
        .send_json(payload)?;
    let status = resp.status().as_u16();
    let body = resp
        .body_mut()
        .with_config()
        .limit(64 * 1024)
        .read_to_vec()
        .map_err(|e| Error::Http(e.to_string()))?;
    if (200..300).contains(&status) {
        // An older server answers with an empty or unrelated body: still shared.
        Ok(serde_json::from_slice(&body).unwrap_or_default())
    } else {
        Err(GalleryShareError::from_response(status, &body))
    }
}

/// Where a shared skin is in review.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum ReviewState {
    #[default]
    Pending,
    Approved,
    Rejected,
    /// A state this launcher does not know: treated as still pending.
    #[serde(other)]
    Unknown,
}

/// `GET /v1/gallery/{id}/status`.
#[derive(Debug, Clone, Default, PartialEq, Eq, Deserialize)]
pub struct GalleryStatus {
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub name: String,
    pub status: ReviewState,
}

/// The review state of a skin you shared (404 for anyone else's or a missing one).
pub fn gallery_status(base: &str, token: &str, id: &str) -> Result<GalleryStatus> {
    get_authed_status(
        &format!("{base}/v1/gallery/{}/status", url_segment(id)),
        token,
    )
}

/// The review state of a cape you shared (404 for anyone else's or a missing one).
pub fn cape_gallery_status(base: &str, token: &str, id: &str) -> Result<GalleryStatus> {
    get_authed_status(
        &format!("{base}/v1/cape-gallery/{}/status", url_segment(id)),
        token,
    )
}

fn get_authed_status(url: &str, token: &str) -> Result<GalleryStatus> {
    let mut resp = agent()
        .get(url)
        .header("Authorization", &format!("Bearer {token}"))
        .config()
        .http_status_as_error(false)
        .build()
        .call()?;
    let status = resp.status().as_u16();
    if !(200..300).contains(&status) {
        return Err(Error::Other(server_error(&mut resp, status)));
    }
    Ok(resp.body_mut().with_config().limit(MAX_BYTES).read_json()?)
}

/// Remove a pending, live, or rejected cape that you uploaded.
pub fn cape_gallery_delete(base: &str, token: &str, id: &str) -> Result<()> {
    let mut resp = agent()
        .delete(&format!("{base}/v1/cape-gallery/{}", url_segment(id)))
        .header("Authorization", &format!("Bearer {token}"))
        .config()
        .http_status_as_error(false)
        .build()
        .call()?;
    let status = resp.status().as_u16();
    if (200..300).contains(&status) {
        Ok(())
    } else {
        Err(Error::Other(server_error(&mut resp, status)))
    }
}

/// Send the optional "how did you hear about us?" answer from setup: just the answer (and, for
/// "other", a few words), nothing that identifies the player.
pub fn send_heard(base: &str, source: &str, other: &str) -> Result<()> {
    let _: serde_json::Value = post(
        &format!("{base}/v1/heard"),
        &serde_json::json!({ "source": source, "other": other }),
    )?;
    Ok(())
}

/// Send the optional "Why not Arctic?" answer from the other-client notice: the reason, a few
/// words for "other" and the kind of client, nothing that identifies the player.
pub fn send_why_not(base: &str, payload: &serde_json::Value) -> Result<()> {
    let _: serde_json::Value = post(&format!("{base}/v1/why-not"), payload)?;
    Ok(())
}

/// A log the player chose to send to the staff.
pub struct SharedLog<'a> {
    pub launcher: &'a str,
    pub game: &'a str,
    pub os: &'a str,
    /// Which log it is ("Minecraft 1.21.4", "Launcher").
    pub source: &'a str,
    pub log: &'a str,
}

/// Send a log to the staff; the answer is the short code the player gives in their ticket.
/// An empty log is never sent: the staff would get a code that shows nothing.
pub fn send_log(base: &str, log: &SharedLog) -> Result<String> {
    #[derive(Deserialize)]
    struct Sent {
        code: String,
    }
    if log.log.trim().is_empty() {
        return Err(Error::Other("the log is empty, nothing was sent".into()));
    }
    let sent: Sent = post(
        &format!("{base}/v1/logs"),
        &serde_json::json!({
            "launcher": log.launcher,
            "game": log.game,
            "os": log.os,
            "source": log.source,
            "log": log.log,
        }),
    )?;
    Ok(sent.code)
}

/// Send a crash report the player agreed to share.
pub fn send_crash_report(base: &str, report: &crate::crash::Report) -> Result<()> {
    let mut resp = agent()
        .post(&format!("{base}/v1/crash"))
        .config()
        .http_status_as_error(false)
        .build()
        .send_json(serde_json::json!({
            "launcher": report.launcher,
            "game": report.game,
            "loader": report.loader,
            "os": report.os,
            "title": report.title,
            "contact": report.contact,
            "log": report.log,
            "ram_total_mb": report.ram_total_mb,
            "ram_free_mb": report.ram_free_mb,
        }))?;
    let status = resp.status().as_u16();
    if (200..300).contains(&status) {
        Ok(())
    } else {
        Err(Error::Other(server_error(&mut resp, status)))
    }
}

/// An idea or bug report typed into the launcher.
pub struct Suggestion {
    /// `idea` or `bug`.
    pub kind: String,
    pub text: String,
    /// How to reach the sender, if they said.
    pub contact: String,
    /// Logs the sender chose to attach (already cleaned), or empty.
    pub log: String,
}

#[derive(Clone, Serialize, Deserialize)]
pub struct SuggestionReceipt {
    pub id: i64,
    reply_token: Option<String>,
}

impl SuggestionReceipt {
    pub fn can_receive_replies(&self) -> bool {
        self.reply_token.is_some()
    }
}

#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SuggestionReply {
    pub id: i64,
    pub text: String,
}

#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SuggestionReplies {
    pub done: bool,
    pub replies: Vec<SuggestionReply>,
}

/// A missing report or invalid receipt returns `None`; transient errors leave the cache usable.
pub fn suggestion_replies(
    base: &str,
    receipt: &SuggestionReceipt,
) -> Result<Option<SuggestionReplies>> {
    let Some(token) = &receipt.reply_token else {
        return Ok(None);
    };
    let mut response = agent()
        .get(&format!("{base}/v1/suggest/{}/replies", receipt.id))
        .header("Authorization", &format!("Bearer {token}"))
        .config()
        .http_status_as_error(false)
        .max_redirects(0)
        .build()
        .call()?;
    match response.status().as_u16() {
        200 => Ok(Some(
            response
                .body_mut()
                .with_config()
                .limit(MAX_BYTES)
                .read_json()?,
        )),
        404 => Ok(None),
        status => Err(Error::Other(server_error(&mut response, status))),
    }
}

/// Send a suggestion the player wrote.
pub fn send_suggestion(base: &str, suggestion: &Suggestion) -> Result<Option<SuggestionReceipt>> {
    let mut resp = agent()
        .post(&format!("{base}/v1/suggest"))
        .config()
        .http_status_as_error(false)
        .build()
        .send_json(serde_json::json!({
            "kind": suggestion.kind,
            "text": suggestion.text,
            "contact": suggestion.contact,
            "launcher": crate::APP_VERSION,
            "os": std::env::consts::OS,
            "log": suggestion.log,
        }))?;
    let status = resp.status().as_u16();
    if (200..300).contains(&status) {
        // A successful submission can come from an older server with no receipt.
        Ok(resp
            .body_mut()
            .with_config()
            .limit(MAX_BYTES)
            .read_json()
            .ok())
    } else {
        Err(Error::Other(server_error(&mut resp, status)))
    }
}

/// Report a gallery skin (hidden after several reports).
pub fn gallery_report(base: &str, token: &str, id: &str) -> Result<()> {
    post_report(
        &format!("{base}/v1/gallery/{}/report", url_segment(id)),
        token,
    )
}

/// Report a gallery cape (hidden after several reports).
pub fn cape_gallery_report(base: &str, token: &str, id: &str) -> Result<()> {
    post_report(
        &format!("{base}/v1/cape-gallery/{}/report", url_segment(id)),
        token,
    )
}

fn post_report(url: &str, token: &str) -> Result<()> {
    let mut resp = agent()
        .post(url)
        .header("Authorization", &format!("Bearer {token}"))
        .config()
        .http_status_as_error(false)
        .build()
        .send_empty()?;
    let status = resp.status().as_u16();
    if (200..300).contains(&status) {
        Ok(())
    } else {
        Err(Error::Other(server_error(&mut resp, status)))
    }
}

/// Gallery ids are hex, or `arctic-<hex>` for the built-in skins; keeping
/// only letters, digits and dashes means an id can't reach another path.
fn url_segment(id: &str) -> String {
    id.chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '-')
        .collect()
}

// ---- Sign-in ------------------------------------------------------------

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct Credential {
    /// Offline accounts: the key that claims the name on the server. Kept as it is, not encrypted: it
    /// only claims a name (names aren't identities), and an encrypted key stops reading when Windows'
    /// machine or user identity changes, which locks the name for good. (Older encrypted keys still read.)
    #[serde(default, with = "plain_key")]
    key: Option<String>,
    /// Offline accounts: the profile's recovery code, saved here so this PC can take its own name back
    /// if the key is ever lost.
    #[serde(default)]
    recovery: Option<String>,
    #[serde(default, with = "crate::secret::on_disk_opt")]
    token: Option<String>,
    #[serde(default)]
    expires: u64,
    /// The server that issued `token` (tokens only work there).
    #[serde(default)]
    server: String,
}

mod plain_key {
    use serde::{Deserializer, Serialize, Serializer};

    pub fn serialize<S: Serializer>(value: &Option<String>, s: S) -> Result<S::Ok, S::Error> {
        value.serialize(s)
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<Option<String>, D::Error> {
        crate::secret::plain_or_sealed_opt::deserialize(d)
    }
}

/// Per-profile store of cosmetics keys and tokens (`cosmetics.json`).
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct Credentials {
    accounts: HashMap<String, Credential>,
}

fn credentials_path(dirs: &DataDirs) -> PathBuf {
    dirs.profile_root().join(CREDENTIALS_FILE)
}

/// Signing in, saving a recovery code and recovering all read `cosmetics.json`, change it and write it
/// back: two at once (the friends page and a token refresh start together) lose each other's changes, and
/// a lost key locks an offline name. One at a time.
static CREDENTIALS_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

fn held() -> std::sync::MutexGuard<'static, ()> {
    CREDENTIALS_LOCK
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

/// Sessions of this run, by server and account. Where the secret key file can't be written a token can't
/// be saved, so the one just signed in is kept here and the next request doesn't sign in again.
type SessionKey = (String, String, Option<[u8; 32]>);
type Sessions = HashMap<SessionKey, (String, u64)>;

fn sessions() -> std::sync::MutexGuard<'static, Sessions> {
    static SESSIONS: std::sync::OnceLock<std::sync::Mutex<Sessions>> = std::sync::OnceLock::new();
    SESSIONS
        .get_or_init(Default::default)
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

/// What a session is kept under: a name inside an Arctic account by its id there (two accounts can hold
/// the same in-game name, which gives both the same offline UUID), every other account by its UUID.
fn session_id(account: &Account) -> &str {
    account.arctic.as_deref().unwrap_or(&account.uuid)
}

/// Throw away the session for `account` (the server refused it): the next [`token_for`] signs in again.
pub fn forget_token(dirs: &DataDirs, base: &str, account: &Account) {
    let _held = held();
    let id = session_id(account);
    sessions().retain(|(server, cached_id, _), _| server != base || cached_id != id);
    let path = credentials_path(dirs);
    if let Ok(Some(mut creds)) = load_json::<Credentials>(&path)
        && let Some(entry) = creds.accounts.get_mut(session_id(account))
        && entry.token.is_some()
    {
        entry.token = None;
        entry.expires = 0;
        if let Err(e) = save_json(&path, &creds) {
            log::warn!("couldn't clear the refused session: {e}");
        }
    }
    forget_failure(&format!("{base}|{}", session_id(account)));
}

/// Signed out of the Arctic account: throw away the cached sessions of its names (keyed by their
/// ids there), in memory and in `cosmetics.json`. Keys and recovery codes stay.
pub fn forget_arctic_tokens(dirs: &DataDirs, base: &str, ids: &[String]) {
    let _held = held();
    sessions().retain(|(server, id, _), _| server != base || !ids.contains(id));
    let path = credentials_path(dirs);
    if let Ok(Some(mut creds)) = load_json::<Credentials>(&path) {
        // Like forget_token: the session goes, the key and recovery code (which claim the name) stay.
        let mut changed = false;
        for (id, entry) in creds.accounts.iter_mut() {
            if entry.server == base
                && ids.contains(id)
                && (entry.token.is_some() || entry.expires != 0)
            {
                entry.token = None;
                entry.expires = 0;
                changed = true;
            }
        }
        if changed && let Err(e) = save_json(&path, &creds) {
            log::warn!("couldn't clear the signed-out sessions: {e}");
        }
    }
    for id in ids {
        forget_failure(&format!("{base}|{id}"));
    }
}

/// The server refused the session itself (not the request).
pub fn refused(error: &Error) -> bool {
    match error {
        Error::Auth(_) | Error::ArcticSignedOut => true,
        Error::Http(text) => text.contains("status: 401") || text.contains("status: 403"),
        _ => false,
    }
}

/// Run `request` with a session token; if the server refuses the session (401/403), sign in again once
/// and retry before giving up.
pub fn with_session<T>(
    dirs: &DataDirs,
    base: &str,
    account: &Account,
    request: impl Fn(&str) -> Result<T>,
) -> Result<T> {
    let token = token_for(dirs, base, account)?;
    match request(&token) {
        Err(e) if refused(&e) => {
            log::info!(
                "Arctic refused the session for {} ({e}); signing in again",
                account.username
            );
            forget_token(dirs, base, account);
            let token = token_for(dirs, base, account)?;
            request(&token).map_err(|e| {
                if refused(&e) {
                    Error::Auth(format!("Arctic refused a fresh sign-in too ({e})"))
                } else {
                    e
                }
            })
        }
        other => other,
    }
}

/// A session token for `account`, reusing a stored one while it's valid.
///
/// For background asks (friends and presence refresh, pages polling): after a failure it answers with
/// that failure until the cool-down runs out, without asking the server.
pub fn token_for(dirs: &DataDirs, base: &str, account: &Account) -> Result<String> {
    token_for_with(dirs, base, account, true)
}

/// [`token_for`] for a game launch: it ignores the background cool-down. The session file is written once
/// per launch, so skipping the sign-in here would leave that whole session without cosmetics or friends.
pub fn token_for_launch(dirs: &DataDirs, base: &str, account: &Account) -> Result<String> {
    token_for_with(dirs, base, account, false)
}

/// The player asked to try again (a Retry button): forget `account`'s remembered sign-in failure so the
/// next [`token_for`] asks the server at once.
pub fn retry_sign_in_now(base: &str, account: &Account) {
    forget_failure(&format!("{base}|{}", session_id(account)));
}

fn token_for_with(
    dirs: &DataDirs,
    base: &str,
    account: &Account,
    respect_cool_down: bool,
) -> Result<String> {
    if !account.on_arctic() {
        return Err(Error::Other(GUEST.into()));
    }
    let _held = held();
    #[cfg(any(feature = "offline-accounts", test))]
    if !account.is_microsoft()
        && account.arctic.is_none()
        && crate::arctic_account::legacy_name_moved(dirs, base, &account.uuid)
    {
        return Err(Error::Auth(
            "this name has moved into an Arctic account".into(),
        ));
    }
    let who = format!("{base}|{}", session_id(account));
    let credential = credential_fingerprint(account);
    if respect_cool_down && let Some(message) = cooling_down(&who, credential) {
        return Err(Error::Other(message));
    }
    #[cfg(any(feature = "offline-accounts", test))]
    let result = match &account.arctic {
        Some(id) => identity_token_for_locked(dirs, base, id),
        None => token_for_locked(dirs, base, account),
    };
    #[cfg(not(any(feature = "offline-accounts", test)))]
    let result = token_for_locked(dirs, base, account);
    match result {
        Ok(token) => {
            forget_failure(&who);
            Ok(token)
        }
        Err(e) => {
            let (count, wait) = remember_failure(&who, credential, &e);
            // The friends page and the token refresh keep asking: say it once per streak, not every try.
            if count == 1 {
                log::warn!("Arctic sign-in for {} failed: {e}", account.username);
            } else {
                log::debug!(
                    "Arctic sign-in for {} failed again ({count} in a row, next try in {wait} s): {e}",
                    account.username
                );
            }
            Err(e)
        }
    }
}

#[cfg(any(feature = "offline-accounts", test))]
fn identity_token_for_locked(dirs: &DataDirs, base: &str, id: &str) -> Result<String> {
    use crate::arctic_account::{identity_bearer, identity_session};
    use sha2::{Digest, Sha256};

    let bearer = identity_bearer(dirs, base, id)?;
    let key = (
        base.to_owned(),
        id.to_owned(),
        Some(Sha256::digest(bearer.as_bytes()).into()),
    );
    if let Some((token, expires)) = sessions().get(&key)
        && *expires > now_secs() + TOKEN_MARGIN_SECS
    {
        return Ok(token.clone());
    }
    let (token, expires) = identity_session(dirs, base, id, &bearer)?;
    if *identity_bearer(dirs, base, id)? != *bearer {
        return Err(Error::ArcticSignedOut);
    }
    sessions().insert(key, (token.clone(), expires));
    Ok(token)
}

/// What a guest name gets instead of a session: it never signs in anywhere.
pub const GUEST: &str =
    "Guests have no cosmetics or friends. Create an Arctic account to get them.";

/// How long a failed sign-in is not tried again, doubling with each failure in a row. The friends page
/// and the token refresh ask every few seconds; a name that is refused stays refused, and asking every
/// four seconds only fills the log and loads the server.
const RETRY_AFTER_SECS: [u64; 4] = [15, 30, 60, 60];

/// The same for Mojang refusing to vouch for the Microsoft session (a 401/403: multiplayer turned off for
/// the account, a ban, or a token Mojang no longer takes). Only those: a 429 or a 5xx from Mojang is
/// passing trouble and keeps the short steps. Trying again a minute later changes nothing, so it
/// backs off to half an hour; a new Microsoft token (signing in again, a refresh) is tried at once.
const MOJANG_RETRY_AFTER_SECS: [u64; 4] = [60, 300, 900, 1800];

struct Failure {
    at: Instant,
    count: usize,
    message: String,
    /// [`credential_fingerprint`] of the account the failure was for.
    credential: u64,
    mojang: bool,
}

type Failures = HashMap<String, Failure>;

fn failures() -> std::sync::MutexGuard<'static, Failures> {
    static FAILURES: std::sync::OnceLock<std::sync::Mutex<Failures>> = std::sync::OnceLock::new();
    FAILURES
        .get_or_init(Default::default)
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

/// Mojang itself refused the Microsoft session (a 401 or 403 from [`sign_in_microsoft`]); rate limits and
/// server errors are not refusals.
fn mojang_refusal(error: &Error) -> bool {
    let Error::Auth(text) = error else {
        return false;
    };
    text.strip_prefix(MOJANG_REFUSED)
        .is_some_and(|rest| matches!(rest.trim(), "(401)" | "(403)"))
}

/// Stands for the Microsoft access token (0 for other accounts): a refused session is retried at once
/// when the token changes. Kept in memory only.
fn credential_fingerprint(account: &Account) -> u64 {
    use std::hash::{Hash, Hasher};
    match &account.kind {
        AccountKind::Microsoft(ms) => {
            let mut hasher = std::collections::hash_map::DefaultHasher::new();
            ms.access_token.reveal().hash(&mut hasher);
            hasher.finish() | 1
        }
        #[allow(unreachable_patterns)]
        _ => 0,
    }
}

fn retry_after(count: usize, mojang: bool) -> u64 {
    let steps: &[u64] = if mojang {
        &MOJANG_RETRY_AFTER_SECS
    } else {
        &RETRY_AFTER_SECS
    };
    steps[count.saturating_sub(1).min(steps.len() - 1)]
}

/// The earlier failure's message while it's too soon to try again.
fn cooling_down(who: &str, credential: u64) -> Option<String> {
    let failures = failures();
    let failure = failures.get(who)?;
    if failure.credential != credential {
        return None;
    }
    (failure.at.elapsed().as_secs() < retry_after(failure.count, failure.mojang))
        .then(|| failure.message.clone())
}

/// Returns how many failures in a row this is and how long until the next try.
fn remember_failure(who: &str, credential: u64, error: &Error) -> (usize, u64) {
    let mut failures = failures();
    let mojang = mojang_refusal(error);
    // A different token or a different kind of failure starts a new streak.
    let count = failures
        .get(who)
        .filter(|f| f.credential == credential && f.mojang == mojang)
        .map_or(0, |f| f.count)
        + 1;
    failures.insert(
        who.to_owned(),
        Failure {
            at: Instant::now(),
            count,
            message: error.to_string(),
            credential,
            mojang,
        },
    );
    (count, retry_after(count, mojang))
}

fn forget_failure(who: &str) {
    failures().remove(who);
}

fn token_for_locked(dirs: &DataDirs, base: &str, account: &Account) -> Result<String> {
    let path = credentials_path(dirs);
    let mut creds: Credentials = match load_json(&path) {
        Ok(creds) => creds.unwrap_or_default(),
        Err(e) => {
            // Never overwritten: kept aside, and the offline key comes back from the ledgers.
            log::warn!("{} is unreadable ({e}); keeping it aside", path.display());
            crate::offline_keys::set_aside(&path);
            Credentials::default()
        }
    };
    // Files from before encryption: save them encrypted right away.
    if std::fs::read_to_string(&path).is_ok_and(|t| crate::secret::has_plain(&t, &["token"])) {
        save_json(&path, &creds)?;
    }
    let entry = creds
        .accounts
        .entry(session_id(account).to_owned())
        .or_default();
    // An empty token is no token: where the secret key file can't be written (read-only or missing data
    // folder) a saved token reads back empty, and sending `Bearer ` gets a 401 on every look request.
    if let Some(token) = entry.token.as_ref().filter(|t| !t.is_empty())
        && entry.expires > now_secs() + TOKEN_MARGIN_SECS
        && entry.server == base
    {
        return Ok(token.clone());
    }
    let session_key = (base.to_owned(), session_id(account).to_owned(), None);
    if let Some((token, expires)) = sessions().get(&session_key)
        && *expires > now_secs() + TOKEN_MARGIN_SECS
    {
        return Ok(token.clone());
    }
    log::info!(
        "Arctic sign-in for {} ({}) at {base}",
        account.username,
        if account.is_microsoft() {
            "Microsoft"
        } else {
            "offline"
        }
    );
    let session = match &account.kind {
        AccountKind::Microsoft(ms) => sign_in_microsoft(
            base,
            &ms.access_token.reveal(),
            &account.uuid,
            &account.username,
        )?,
        #[cfg(any(feature = "offline-accounts", test))]
        AccountKind::Offline => {
            let key = usable_key(dirs, &account.uuid, &account.username, entry)?;
            // Save the key before using it, so a claimed name is never lost.
            save_json(&path, &creds)?;
            // The name may be held by another key this PC has (an older one, one in another profile or
            // a backup): all are tried before the key counts as lost.
            let mut keys = vec![key.clone()];
            keys.extend(other_keys(dirs, &account.uuid, &key));
            let hint = crate::device::hint();
            let outcome = match sign_in_with_keys(base, &account.username, &keys, hint.as_deref()) {
                Ok((session, used)) => {
                    if used > 0 {
                        // This is the key that works: it becomes the newest everywhere.
                        let other = &keys[used];
                        if let Err(e) = crate::offline_keys::remember(
                            dirs,
                            &account.uuid,
                            &account.username,
                            other,
                        ) {
                            log::warn!("couldn't save the working offline key: {e}");
                        }
                        let mut fresh: Credentials = load_json(&path)?.unwrap_or_default();
                        fresh.accounts.entry(account.uuid.clone()).or_default().key =
                            Some(other.clone());
                        save_json(&path, &fresh)?;
                    }
                    Ok(session)
                }
                Err(e) => Err(e),
            };
            match outcome {
                Ok(session) => {
                    creds = load_json(&path)?.unwrap_or_default();
                    session
                }
                Err(e) => {
                    // token_for logs the failure (once per streak).
                    // The name is held by a key this PC no longer has, but this PC saved the profile's
                    // recovery code: it takes its own name back, no one has to do anything.
                    let saved = creds
                        .accounts
                        .get(&account.uuid)
                        .and_then(|c| c.recovery.clone());
                    let Some(code) = saved.filter(|_| e.to_string().contains("used by another"))
                    else {
                        return Err(e);
                    };
                    log::info!(
                        "Arctic: the key for {} is gone; using the recovery code saved on this PC",
                        account.username
                    );
                    recover_offline_locked(dirs, base, account, &code).map_err(|_| e)?;
                    let fresh: Credentials = load_json(&path)?.unwrap_or_default();
                    return fresh
                        .accounts
                        .get(&account.uuid)
                        .and_then(|c| c.token.clone())
                        .ok_or_else(|| {
                            Error::Other(
                                "the saved recovery code worked but left no session".into(),
                            )
                        });
                }
            }
        }
    };
    log::info!("Arctic sign-in for {} worked", account.username);
    sessions().insert(session_key, (session.token.clone(), session.expires));
    let entry = creds
        .accounts
        .entry(session_id(account).to_owned())
        .or_default();
    entry.token = Some(session.token.clone());
    entry.expires = session.expires;
    entry.server = base.to_owned();
    let needs_recovery =
        !account.is_microsoft() && account.arctic.is_none() && entry.recovery.is_none();
    save_json(&path, &creds)?;
    if needs_recovery {
        save_recovery_code_locked(dirs, base, account, &session.token);
    }
    Ok(session.token)
}

/// The offline key of an account: the stored one, or a new one when there's none or it can't be
/// used. A stored key that can't be decrypted (the file came from another PC or user, or the
/// system's machine id changed) reads as empty, and the server refuses an empty key as
/// "invalid name or key" for good; a new key at least gets a clear answer (the name is claimed:
/// use the recovery code) instead.
#[cfg(any(feature = "offline-accounts", test))]
fn usable_key(dirs: &DataDirs, uuid: &str, name: &str, entry: &mut Credential) -> Result<String> {
    let fine = |k: &str| (32..=128).contains(&k.len()) && k.bytes().all(|b| b.is_ascii_hexdigit());
    if let Some(key) = entry.key.clone().filter(|k| fine(k)) {
        // Make sure the extra copies have it too (older keys were only here).
        if let Err(e) = crate::offline_keys::remember(dirs, uuid, name, &key) {
            log::warn!("couldn't copy the offline key for {name} to the backup ledgers: {e}");
        }
        return Ok(key);
    }
    // Missing or unreadable here: the ledgers still have it, so the name is never lost.
    if let Some(key) = crate::offline_keys::recall(dirs, uuid).filter(|k| fine(k)) {
        log::warn!(
            "the stored offline key for {name} was missing: restored from the backup ledger"
        );
        entry.key = Some(key.clone());
        // The token went with this file; sign in again with the key.
        entry.token = None;
        return Ok(key);
    }
    log::warn!("no offline key for {name} anywhere: making a new one");
    let key =
        uuid::Uuid::new_v4().simple().to_string() + &uuid::Uuid::new_v4().simple().to_string();
    // Saved in the ledgers before it claims anything; with no place to save it, no name is claimed.
    crate::offline_keys::remember(dirs, uuid, name, &key).map_err(|e| {
        let reason = format!(
            "the data folder isn't writable, so the offline key for {name} can't be saved: {e}"
        );
        crate::secret::key_unsaved(reason.clone());
        Error::Other(format!(
            "{reason}. No name was claimed; fix the folder's permissions."
        ))
    })?;
    crate::secret::key_saved();
    entry.key = Some(key.clone());
    // Whatever token went with the old key is no good either.
    entry.token = None;
    Ok(key)
}

/// The most keys tried for one sign-in.
#[cfg(any(feature = "offline-accounts", test))]
const MAX_KEY_TRIES: usize = 8;

/// The key for `uuid` in a credentials file's text (readable, or the older encrypted kind).
#[cfg(any(feature = "offline-accounts", test))]
fn key_in_credentials(text: &str, uuid: &str) -> Option<String> {
    serde_json::from_str::<Credentials>(text)
        .ok()?
        .accounts
        .remove(uuid)?
        .key
}

/// Every offline key this PC may have held for `uuid` besides `first`: the ledgers' history, then every
/// `cosmetics.json` and ledger (backups and set-aside copies too) in the data folder and in every
/// profile, including removed ones. A key counts as lost only when none of these works.
#[cfg(any(feature = "offline-accounts", test))]
fn other_keys(dirs: &DataDirs, uuid: &str, first: &str) -> Vec<String> {
    let fine = |k: &str| (32..=128).contains(&k.len()) && k.bytes().all(|b| b.is_ascii_hexdigit());
    let mut found = crate::offline_keys::history(dirs, uuid);
    for file in crate::offline_keys::stored_files(dirs) {
        let Ok(text) = std::fs::read_to_string(&file) else {
            continue;
        };
        found.extend(key_in_credentials(&text, uuid));
        found.extend(crate::offline_keys::keys_in_ledger(&text, uuid));
    }
    let mut keys: Vec<String> = Vec::new();
    for key in found {
        if key != first && fine(&key) && !keys.contains(&key) {
            keys.push(key);
        }
    }
    keys.truncate(MAX_KEY_TRIES - 1);
    keys
}

/// The server says this name is held by another key (so another key may still be right).
#[cfg(any(feature = "offline-accounts", test))]
fn wrong_key(error: &Error) -> bool {
    let text = error.to_string();
    text.contains("used by another") || text.contains("invalid name or key")
}

/// Prove possession of a local offline identity for account adoption. Only the saved keys
/// go to the server. An unclaimed identity can accept its first key, but this path cannot
/// reclaim an enrolled device, redeem a recovery code, or substitute a different identity.
#[cfg(feature = "offline-accounts")]
pub(crate) fn offline_claim_proof(
    dirs: &DataDirs,
    base: &str,
    account: &Account,
) -> Result<String> {
    if account.is_microsoft() || account.arctic.is_some() {
        return Err(Error::Other("expected a local offline name".into()));
    }
    if crate::arctic_account::legacy_name_moved(dirs, base, &account.uuid) {
        return Err(Error::ArcticNameOwned);
    }
    let keys = {
        let _held = held();
        let path = credentials_path(dirs);
        let mut creds: Credentials = load_json(&path)?.unwrap_or_default();
        let entry = creds.accounts.entry(account.uuid.clone()).or_default();
        let key = usable_key(dirs, &account.uuid, &account.username, entry)?;
        save_json(&path, &creds)?;
        let mut keys = other_keys(dirs, &account.uuid, &key);
        keys.insert(0, key);
        keys
    };
    sign_in_with_keys(base, &account.username, &keys, None)
        .map(|(session, _)| session.token)
        .map_err(|error| match error {
            Error::Json(_) => {
                Error::ArcticRequestTransient("the server sent an unreadable offline proof".into())
            }
            error if wrong_key(&error) => Error::ArcticNameOwned,
            other => other,
        })
}

/// Keep the profile's recovery code on this PC, made now when the profile has none (a code the player
/// made themselves is never replaced behind their back). Quiet: it's retried at the next sign-in.
fn save_recovery_code_locked(dirs: &DataDirs, base: &str, account: &Account, token: &str) {
    let made = match crate::friends::profile(base, token) {
        Ok(profile) if !profile.has_recovery => crate::friends::new_recovery(base, token).ok(),
        _ => None,
    };
    if let Some(code) = made {
        remember_recovery_code_locked(dirs, account, &code);
    }
}

/// Save a recovery code on this PC for `account` (so the PC can heal a lost key by itself).
pub fn remember_recovery_code(dirs: &DataDirs, account: &Account, code: &str) {
    let _held = held();
    remember_recovery_code_locked(dirs, account, code);
}

fn remember_recovery_code_locked(dirs: &DataDirs, account: &Account, code: &str) {
    let path = credentials_path(dirs);
    // A file that can't be read is left alone: writing a fresh one over it could destroy a key.
    let mut creds: Credentials = match load_json(&path) {
        Ok(creds) => creds.unwrap_or_default(),
        Err(e) => {
            log::warn!(
                "couldn't save the recovery code: {} is unreadable ({e})",
                path.display()
            );
            return;
        }
    };
    creds
        .accounts
        .entry(account.uuid.clone())
        .or_default()
        .recovery = Some(code.to_owned());
    if let Err(e) = save_json(&path, &creds) {
        log::warn!("couldn't save the recovery code: {e}");
    }
}

/// An offline account on a new PC: the profile's recovery code moves its
/// name to a fresh key made here, and signs it in.
pub fn recover_offline(dirs: &DataDirs, base: &str, account: &Account, code: &str) -> Result<()> {
    let _held = held();
    let done = recover_offline_locked(dirs, base, account, code);
    if done.is_ok() {
        forget_failure(&format!("{base}|{}", account.uuid));
    }
    done
}

fn recover_offline_locked(
    dirs: &DataDirs,
    base: &str,
    account: &Account,
    code: &str,
) -> Result<()> {
    if account.is_microsoft() {
        return Err(Error::Other(
            "Microsoft accounts don't need recovering".into(),
        ));
    }
    let key =
        uuid::Uuid::new_v4().simple().to_string() + &uuid::Uuid::new_v4().simple().to_string();
    let mut resp = agent()
        .post(&format!("{base}/v1/profile/recover"))
        .config()
        .http_status_as_error(false)
        .build()
        .send_json(
            serde_json::json!({ "code": code.trim(), "name": account.username, "key": key }),
        )?;
    let status = resp.status().as_u16();
    if !(200..300).contains(&status) {
        return Err(Error::Other(server_error(&mut resp, status)));
    }
    let session: Session = resp.body_mut().with_config().limit(MAX_BYTES).read_json()?;
    store_recovered(dirs, base, account, key, session)
}

/// A new key for the offline account `account`, which the server has just moved to it: keep the key and
/// the session.
fn store_recovered(
    dirs: &DataDirs,
    base: &str,
    account: &Account,
    key: String,
    session: Session,
) -> Result<()> {
    // The name now belongs to this key: it goes in the ledgers before anything else can fail.
    crate::offline_keys::remember(dirs, &account.uuid, &account.username, &key)?;
    let path = credentials_path(dirs);
    let mut creds: Credentials = load_json(&path)?.unwrap_or_default();
    let entry = creds.accounts.entry(account.uuid.clone()).or_default();
    entry.key = Some(key);
    entry.token = Some(session.token);
    entry.expires = session.expires;
    entry.server = base.to_owned();
    save_json(&path, &creds)
}

#[derive(Deserialize)]
struct Session {
    token: String,
    expires: u64,
}

/// An offline account's move to this PC through a Discord login, in progress.
#[derive(Debug, Clone)]
pub struct DiscordRestore {
    pub login: crate::friends::DiscordLogin,
    key: String,
}

/// Start bringing an offline account to this PC with the Discord account linked to its profile.
pub fn discord_restore_start(base: &str, account: &Account) -> Result<DiscordRestore> {
    if account.is_microsoft() {
        return Err(Error::Other(
            "Microsoft accounts don't need recovering".into(),
        ));
    }
    let key =
        uuid::Uuid::new_v4().simple().to_string() + &uuid::Uuid::new_v4().simple().to_string();
    let login = crate::friends::discord_restore_start(base, &account.username, &key)?;
    Ok(DiscordRestore { login, key })
}

/// Whether the Discord login finished (the account is here now); false while the browser is still at it.
pub fn discord_restore_poll(
    dirs: &DataDirs,
    base: &str,
    account: &Account,
    restore: &DiscordRestore,
) -> Result<bool> {
    let Some(answer) = crate::friends::discord_result(base, &restore.login)? else {
        return Ok(false);
    };
    let session: Session = serde_json::from_value(answer)?;
    let _held = held();
    store_recovered(dirs, base, account, restore.key.clone(), session)?;
    forget_failure(&format!("{base}|{}", account.uuid));
    Ok(true)
}

const MOJANG_REFUSED: &str = "Mojang refused the session";

fn sign_in_microsoft(base: &str, access_token: &str, uuid: &str, name: &str) -> Result<Session> {
    #[derive(Deserialize)]
    struct Challenge {
        server_id: String,
    }
    let challenge: Challenge = post(&format!("{base}/v1/auth/challenge"), &serde_json::json!({}))?;
    let joined = agent()
        .post(JOIN_URL)
        .config()
        .http_status_as_error(false)
        .build()
        .send_json(serde_json::json!({
            "accessToken": access_token,
            "selectedProfile": uuid.replace('-', ""),
            "serverId": challenge.server_id,
        }))?;
    if !joined.status().is_success() {
        return Err(Error::Auth(format!(
            "{MOJANG_REFUSED} ({})",
            joined.status().as_u16()
        )));
    }
    post(
        &format!("{base}/v1/auth/verify"),
        &serde_json::json!({ "name": name, "server_id": challenge.server_id }),
    )
}

/// Sign in with the first of `keys` that the server accepts; returns the session and the key's index.
///
/// The device header makes the server swap the stored key for any non-matching key from an enrolled PC
/// (and counts a reclaim, 3 per name per day). So with several saved keys, all are tried WITHOUT the header
/// first; only when none matches, the first (newest) key is sent WITH it as the last attempt, which is the
/// reclaim. A key that matched headerless is sent once more with the header (best effort) to enroll this PC.
/// A single key is one request, with the header.
#[cfg(any(feature = "offline-accounts", test))]
fn sign_in_with_keys(
    base: &str,
    name: &str,
    keys: &[String],
    hint: Option<&str>,
) -> Result<(Session, usize)> {
    let keys = &keys[..keys.len().min(MAX_KEY_TRIES)];
    if keys.len() <= 1 {
        let key = keys.first().map_or("", String::as_str);
        return sign_in_offline_with(base, name, key, hint).map(|s| (s, 0));
    }
    let mut last = None;
    for (i, key) in keys.iter().enumerate() {
        if i > 0 {
            log::info!("Arctic: trying another saved key for {name}");
        }
        match sign_in_offline_with(base, name, key, None) {
            Ok(session) => {
                if hint.is_some() {
                    // Enrolls this PC; the session above is the one used.
                    let _ = sign_in_offline_with(base, name, key, hint);
                }
                return Ok((session, i));
            }
            Err(e) if wrong_key(&e) => last = Some(e),
            Err(e) => return Err(e),
        }
    }
    if hint.is_some() {
        // No saved key matches: the newest one with the header is the reclaim for an enrolled PC.
        return sign_in_offline_with(base, name, &keys[0], hint).map(|s| (s, 0));
    }
    Err(last.expect("at least two keys were tried"))
}

/// Offline sign-in, with the PC's device hint when there is one. Only this endpoint gets the header: the
/// server uses it to enroll this PC for the name and to give a lost key back to an enrolled PC. A server
/// that doesn't know the header ignores it.
#[cfg(any(feature = "offline-accounts", test))]
fn sign_in_offline_with(base: &str, name: &str, key: &str, hint: Option<&str>) -> Result<Session> {
    use crate::arctic_account::account_request_error;

    let request = agent().post(&format!("{base}/v1/auth/offline"));
    let request = match hint
        .filter(|h| h.len() == 64 && h.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f')))
    {
        Some(hint) => request.header("X-Arctic-Device", hint),
        None => request,
    };
    let mut resp = request
        .config()
        .http_status_as_error(false)
        .build()
        .send_json(serde_json::json!({ "name": name, "key": key }))
        .map_err(account_request_error)?;
    let status = resp.status().as_u16();
    if !(200..300).contains(&status) {
        let refusal = read_server_error(&mut resp);
        if status == 403 && refusal.code == "in_account" {
            return Err(Error::ArcticNameOwned);
        }
        let message = server_error_text(status, refusal.error);
        return Err(match status {
            408 | 429 | 500..=599 => Error::ArcticRequestTransient(message),
            _ => Error::Other(message),
        });
    }
    resp.body_mut()
        .with_config()
        .limit(MAX_BYTES)
        .read_json()
        .map_err(account_request_error)
}

/// What the Arctic mod gets from the launcher for one game session.
pub struct ModSession<'a> {
    pub base: &'a str,
    /// Cosmetics session, so looks picked in game publish as this player.
    pub token: Option<&'a str>,
    /// The launcher profile is signed in to an Arctic account.
    pub arctic_signed_in: bool,
    pub style: crate::settings::ClientStyle,
    pub fancy: bool,
    pub style_set: u64,
    pub proxy: &'a crate::proxy::ProxySettings,
    /// In-game account switching, while the launcher runs.
    pub bridge: Option<&'a crate::bridge::BridgeInfo>,
    pub minecraft_refresh_at: Option<u64>,
    /// The game may tell the Arctic server (for friends) which server it's on.
    pub share_server: bool,
    /// Server hosts/domains never shared with Friends.
    pub hidden_servers: &'a [String],
    /// A duel to start from the title screen (see `QuickPlay::Duel`).
    pub duel: Option<serde_json::Value>,
    /// A replay to watch from the title screen (see `QuickPlay::Replay`).
    pub replay: Option<serde_json::Value>,
    /// The language picked in the launcher ("tr"), or "" to follow the game's own.
    pub language: &'a str,
    /// The title screen's panorama picked in the launcher (`None`: back to the usual one) and when (Unix
    /// seconds); left out when it was never picked there (0).
    pub title_panorama: (Option<&'a Path>, u64),
}

/// Write the session file for the Arctic mod in `game_dir`.
pub fn write_mod_session(game_dir: &Path, session: &ModSession) -> Result<()> {
    let ModSession {
        base,
        token,
        arctic_signed_in,
        style,
        fancy,
        style_set,
        proxy,
        bridge,
        minecraft_refresh_at,
        share_server,
        hidden_servers,
        duel,
        replay,
        language,
        title_panorama,
    } = session;
    let path = game_dir.join("config").join("arctic-session.json");
    let contents = serde_json::json!({
        "url": base,
        "token": token,
        "arctic_signed_in": arctic_signed_in,
        "style": style.id(),
        "fancy": fancy,
        "style_set": style_set,
        // Server connections through the proxy (the Arctic Client does
        // that part; Minecraft only proxies its own web services).
        "proxy": {
            "enabled": proxy.active().is_some(),
            "type": match proxy.kind {
                crate::proxy::ProxyKind::Socks5 => "socks5",
                crate::proxy::ProxyKind::Http => "http",
            },
            "host": proxy.bare_host(),
            "port": proxy.port,
            "username": proxy.username,
            "password": proxy.password,
            "set": proxy.set,
        },
        "bridge": bridge,
        "minecraft_refresh_at": minecraft_refresh_at,
        "share_server": share_server,
        "hidden_servers": hidden_servers,
        "duel": duel,
        "replay": replay,
        "language": language,
        "title_panorama": match title_panorama {
            (_, 0) => serde_json::Value::Null,
            (dir, set) => serde_json::json!({
                "dir": dir.map(|d| d.to_string_lossy().into_owned()).unwrap_or_default(),
                "set": set,
            }),
        },
    });
    write_private(&path, &serde_json::to_vec_pretty(&contents)?)
}

/// Write `bytes` to `path` for this user only (the session file holds the Arctic token, the proxy password
/// and the bridge secret): through a temporary file, with no `.bak` of the previous contents, and without
/// group or other access on Unix. The Arctic Client deletes the file once it has read it.
fn write_private(path: &Path, bytes: &[u8]) -> Result<()> {
    use std::io::Write;
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent).map_err(|e| Error::io(parent, e))?;
    }
    let mut tmp_name = path.as_os_str().to_os_string();
    tmp_name.push(".tmp");
    let tmp = PathBuf::from(tmp_name);
    let mut options = std::fs::OpenOptions::new();
    options.write(true).create(true).truncate(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut file = options.open(&tmp).map_err(|e| Error::io(&tmp, e))?;
    file.write_all(bytes).map_err(|e| Error::io(&tmp, e))?;
    file.sync_all().map_err(|e| Error::io(&tmp, e))?;
    drop(file);
    std::fs::rename(&tmp, path).map_err(|e| Error::io(path, e))?;
    // Earlier launcher versions kept the previous contents (and so the previous token) next to it.
    let mut old = path.as_os_str().to_os_string();
    old.push(".bak");
    let _ = std::fs::remove_file(old);
    Ok(())
}

fn get<T: serde::de::DeserializeOwned>(url: &str, token: Option<&str>) -> Result<T> {
    let mut req = agent().get(url);
    if let Some(t) = token {
        req = req.header("Authorization", &format!("Bearer {t}"));
    }
    let mut resp = req.call()?;
    Ok(resp.body_mut().with_config().limit(MAX_BYTES).read_json()?)
}

fn post<T: serde::de::DeserializeOwned>(url: &str, body: &serde_json::Value) -> Result<T> {
    let mut resp = agent().post(url).send_json(body)?;
    Ok(resp.body_mut().with_config().limit(MAX_BYTES).read_json()?)
}

/// Animated capes stack up to this many 2:1 frames vertically...
pub const MAX_CAPE_FRAMES: u32 = 32;
/// ...in a strip at most this tall (as the server allows).
pub const MAX_CAPE_STRIP_HEIGHT: u32 = 12288;
/// Playback speed of capes that don't say (8 frames a second).
pub const DEFAULT_CAPE_FPS: u32 = 8;
/// Fastest playback a cape may ask for.
pub const MAX_CAPE_FPS: u32 = 30;
/// How long each frame of a cape shows at the default speed.
pub const CAPE_FRAME_SECS: f64 = 1.0 / DEFAULT_CAPE_FPS as f64;

static REDUCE_CAPE_MOTION: std::sync::atomic::AtomicBool =
    std::sync::atomic::AtomicBool::new(false);

/// The viewer's "reduce motion" choice: animated capes stand still on the
/// first frame (everywhere in the launcher, for every cape shown).
pub fn set_reduce_cape_motion(on: bool) {
    REDUCE_CAPE_MOTION.store(on, std::sync::atomic::Ordering::Relaxed);
}

pub fn reduce_cape_motion() -> bool {
    REDUCE_CAPE_MOTION.load(std::sync::atomic::Ordering::Relaxed)
}

/// Width and height from a PNG's header, without decoding the pixels.
pub fn png_size(png: &[u8]) -> Option<(u32, u32)> {
    let reader = png::Decoder::new(std::io::Cursor::new(png))
        .read_info()
        .ok()?;
    Some((reader.info().width, reader.info().height))
}

/// Widest cape accepted (HD capes, as the server allows).
pub const MAX_CAPE_WIDTH: u32 = 1024;

/// Whether a PNG is a cape the server would accept, judged from its header
/// before anything is decoded.
pub fn is_cape_png(png: &[u8]) -> bool {
    png_size(png).is_some_and(|(w, h)| {
        (64..=MAX_CAPE_WIDTH).contains(&w) && w.is_power_of_two() && cape_frames(w, h).is_some()
    })
}

/// Frames in a cape image of `width`×`height`: 1 for a plain cape, more
/// for animated ones, `None` if it isn't a cape layout.
pub fn cape_frames(width: u32, height: u32) -> Option<u32> {
    let frame = width / 2;
    if frame == 0 || !height.is_multiple_of(frame) {
        return None;
    }
    Some(height / frame)
        .filter(|n| (1..=MAX_CAPE_FRAMES).contains(n))
        .filter(|_| height <= MAX_CAPE_STRIP_HEIGHT)
}

#[cfg(test)]
mod tests {
    #[test]
    fn session_file_carries_the_title_panorama_only_once_picked() {
        let dir = tempfile::tempdir().unwrap();
        let proxy = crate::proxy::ProxySettings::default();
        let write = |title_panorama| {
            let session = super::ModSession {
                base: "https://example.invalid",
                token: None,
                arctic_signed_in: false,
                style: crate::settings::ClientStyle::default(),
                fancy: false,
                style_set: 0,
                proxy: &proxy,
                bridge: None,
                minecraft_refresh_at: None,
                share_server: false,
                hidden_servers: &[],
                duel: None,
                replay: None,
                language: "",
                title_panorama,
            };
            super::write_mod_session(dir.path(), &session).unwrap();
            let file = dir.path().join("config").join("arctic-session.json");
            serde_json::from_slice::<serde_json::Value>(&std::fs::read(file).unwrap()).unwrap()
        };
        assert!(write((None, 0))["title_panorama"].is_null());
        let set = write((Some(std::path::Path::new("/g/screenshots/panoramas/a")), 42));
        assert_eq!(set["title_panorama"]["dir"], "/g/screenshots/panoramas/a");
        assert_eq!(set["title_panorama"]["set"], 42);
        // A reset in the launcher: an empty folder, with its time, so the game drops its choice once.
        let reset = write((None, 43));
        assert_eq!(reset["title_panorama"]["dir"], "");
        assert_eq!(reset["title_panorama"]["set"], 43);
    }

    #[test]
    fn signing_out_of_arctic_keeps_the_name_key_and_recovery() {
        let dir = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(dir.path().join("data"));
        let mut creds = Credentials::default();
        creds.accounts.insert(
            "id-1".into(),
            Credential {
                key: Some("ab".repeat(32)),
                recovery: Some("abcd-efgh-ijkl-mnop".into()),
                token: Some("tok".into()),
                expires: 99,
                server: "https://example.invalid".into(),
            },
        );
        save_json(&credentials_path(&dirs), &creds).unwrap();
        forget_arctic_tokens(&dirs, "https://example.invalid", &["id-1".to_owned()]);
        let back: Credentials = load_json(&credentials_path(&dirs)).unwrap().unwrap();
        let entry = &back.accounts["id-1"];
        assert_eq!(entry.token, None);
        assert_eq!(entry.expires, 0);
        assert_eq!(entry.key.as_deref(), Some("ab".repeat(32).as_str()));
        assert_eq!(entry.recovery.as_deref(), Some("abcd-efgh-ijkl-mnop"));
    }

    #[test]
    fn an_empty_log_is_never_sent() {
        for log in ["", "  \n\t\n"] {
            let shared = super::SharedLog {
                launcher: "0.0.0",
                game: "1.8.9",
                os: "linux",
                source: "Minecraft 1.8.9",
                log,
            };
            // The base is unreachable: an attempt to send would fail with a network error instead.
            let err = super::send_log("http://127.0.0.1:9", &shared).unwrap_err();
            assert!(err.to_string().contains("the log is empty"), "{err}");
        }
    }

    #[test]
    fn a_refused_sign_in_is_not_asked_again_at_once() {
        let who = "https://example.invalid|test-account";
        assert_eq!(cooling_down(who, 0), None);
        let refused = Error::Auth("this name is used by another Arctic player".into());
        assert_eq!(remember_failure(who, 0, &refused), (1, 15));
        assert_eq!(
            cooling_down(who, 0).as_deref(),
            Some("authentication failed: this name is used by another Arctic player")
        );
        forget_failure(who);
        assert_eq!(cooling_down(who, 0), None);
    }

    #[test]
    fn a_mojang_refusal_backs_off_to_half_an_hour_until_the_token_changes() {
        // Player logs showed "Mojang refused the session (403)" every ~90 s for a whole session: the
        // friends refresh asked again as soon as the 60 s cool-down ran out.
        let who = "https://example.invalid|mojang-403";
        let refused = Error::Auth(format!("{MOJANG_REFUSED} (403)"));
        let waits: Vec<u64> = (0..6)
            .map(|_| remember_failure(who, 7, &refused).1)
            .collect();
        assert_eq!(waits, [60, 300, 900, 1800, 1800, 1800]);
        assert!(
            cooling_down(who, 7)
                .unwrap()
                .contains("Mojang refused the session")
        );
        // A new Microsoft token (a refresh, signing in again) is tried at once and starts a new streak.
        assert_eq!(cooling_down(who, 9), None);
        assert_eq!(remember_failure(who, 9, &refused), (1, 60));
        // Other failures keep the short steps.
        assert_eq!(
            remember_failure(who, 9, &Error::Other("timed out".into())),
            (1, 15)
        );
        forget_failure(who);
    }

    #[test]
    fn the_credential_fingerprint_follows_the_microsoft_token() {
        let offline = crate::auth::offline::create("Alex").unwrap();
        assert_eq!(credential_fingerprint(&offline), 0);
        let microsoft = |token: &str| Account {
            id: "local".into(),
            username: "Steve".into(),
            uuid: "00000000000000000000000000000001".into(),
            kind: AccountKind::Microsoft(crate::auth::MicrosoftSession {
                refresh_token: crate::secret::Secret::new("refresh"),
                access_token: crate::secret::Secret::new(token),
                expires_at: 0,
                xuid: None,
            }),
            arctic: None,
            guest: false,
            created_by_arctic: false,
        };
        let first = credential_fingerprint(&microsoft("token-one"));
        let second = credential_fingerprint(&microsoft("token-two"));
        assert_ne!(first, 0);
        assert_ne!(second, 0);
        assert_ne!(first, second);
        // The same token gives the same fingerprint, so its cool-down still applies.
        assert_eq!(credential_fingerprint(&microsoft("token-one")), first);
    }

    #[test]
    fn only_a_mojang_401_or_403_gets_the_long_backoff() {
        let who = "https://example.invalid|mojang-status";
        for status in [401, 403] {
            let refused = Error::Auth(format!("{MOJANG_REFUSED} ({status})"));
            assert!(mojang_refusal(&refused), "{status}");
            assert_eq!(remember_failure(who, 3, &refused), (1, 60), "{status}");
            assert_eq!(remember_failure(who, 3, &refused), (2, 300), "{status}");
            forget_failure(who);
        }
        for status in [429, 500, 502, 503] {
            let busy = Error::Auth(format!("{MOJANG_REFUSED} ({status})"));
            assert!(!mojang_refusal(&busy), "{status}");
            let waits: Vec<u64> = (0..5).map(|_| remember_failure(who, 3, &busy).1).collect();
            assert_eq!(
                waits,
                RETRY_AFTER_SECS
                    .iter()
                    .copied()
                    .chain([60])
                    .collect::<Vec<_>>(),
                "{status}"
            );
            forget_failure(who);
        }
    }

    #[test]
    fn a_launch_signs_in_during_a_cool_down() {
        // Nothing listens on port 9: a real sign-in fails with a network error, the cool-down answers
        // with the remembered failure without asking.
        let base = "http://127.0.0.1:9";
        let (_dir, dirs) = key_dirs();
        let account = crate::auth::offline::create("Coolingdown").unwrap();
        let who = format!("{base}|{}", session_id(&account));
        let remembered = Error::Auth(format!("{MOJANG_REFUSED} (403)"));
        remember_failure(&who, credential_fingerprint(&account), &remembered);

        let background = token_for(&dirs, base, &account).unwrap_err().to_string();
        assert!(background.contains(MOJANG_REFUSED), "{background}");
        let launch = token_for_launch(&dirs, base, &account)
            .unwrap_err()
            .to_string();
        assert!(
            !launch.contains(MOJANG_REFUSED),
            "the launch was held back: {launch}"
        );

        // A Retry from the player clears the cool-down for the background asks too.
        remember_failure(&who, credential_fingerprint(&account), &remembered);
        retry_sign_in_now(base, &account);
        assert_eq!(cooling_down(&who, credential_fingerprint(&account)), None);
        forget_failure(&who);
    }

    #[test]
    fn the_offline_key_and_recovery_code_are_stored_readably() {
        let key = "cd".repeat(32);
        let entry = Credential {
            key: Some(key.clone()),
            recovery: Some("abcd-efgh-ijkl-mnop".into()),
            ..Credential::default()
        };
        let json = serde_json::to_string(&entry).unwrap();
        // Not encrypted: it must keep reading if Windows' machine or user identity changes.
        assert!(json.contains(&key));
        let back: Credential = serde_json::from_str(&json).unwrap();
        assert_eq!(back.key.as_deref(), Some(key.as_str()));
        assert_eq!(back.recovery.as_deref(), Some("abcd-efgh-ijkl-mnop"));
    }

    fn key_dirs() -> (tempfile::TempDir, DataDirs) {
        let dir = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(dir.path().join("data"));
        (dir, dirs)
    }

    /// A tiny Arctic server: offline sign-in (numbered tokens, the keys it was given are recorded) and
    /// `/v1/look`, which refuses the tokens in `refuse`.
    /// A request's path and its `X-Arctic-Device` header.
    type DeviceSeen = std::sync::Arc<std::sync::Mutex<Vec<(String, Option<String>)>>>;

    struct FakeServer {
        base: String,
        keys: std::sync::Arc<std::sync::Mutex<Vec<String>>>,
        /// Every request's path and its `X-Arctic-Device` header (None when absent).
        device: DeviceSeen,
    }

    fn fake_server(refuse: &'static [&'static str]) -> FakeServer {
        use std::io::{BufRead, BufReader, Read, Write};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let keys = std::sync::Arc::new(std::sync::Mutex::new(Vec::new()));
        let seen = keys.clone();
        let device = std::sync::Arc::new(std::sync::Mutex::new(Vec::new()));
        let device_seen = device.clone();
        std::thread::spawn(move || {
            for stream in listener.incoming().flatten() {
                let mut reader = BufReader::new(stream);
                let mut line = String::new();
                reader.read_line(&mut line).unwrap_or(0);
                let (mut length, mut auth) = (0usize, String::new());
                let mut device_header = None;
                loop {
                    let mut header = String::new();
                    if reader.read_line(&mut header).unwrap_or(0) == 0 || header.trim().is_empty() {
                        break;
                    }
                    let lower = header.to_ascii_lowercase();
                    if let Some(v) = lower.strip_prefix("content-length:") {
                        length = v.trim().parse().unwrap_or(0);
                    }
                    if lower.starts_with("x-arctic-device:") {
                        device_header = Some(header["x-arctic-device:".len()..].trim().to_owned());
                    }
                    if lower.starts_with("authorization:") {
                        auth = header["authorization:".len()..].trim().to_owned();
                    }
                }
                let mut body = vec![0; length];
                reader.read_exact(&mut body).ok();
                device_seen.lock().unwrap().push((
                    line.split_whitespace().nth(1).unwrap_or("").to_owned(),
                    device_header,
                ));
                let (status, reply) = if line.starts_with("POST /v1/auth/offline") {
                    let sent: serde_json::Value = serde_json::from_slice(&body).unwrap();
                    let mut seen = seen.lock().unwrap();
                    seen.push(sent["key"].as_str().unwrap_or("").to_owned());
                    let token = format!("tok-{}", seen.len());
                    (
                        200,
                        format!(
                            r#"{{"token":"{token}","expires":{}}}"#,
                            now_secs() + 7 * 24 * 3600
                        ),
                    )
                } else if line.starts_with("GET /v1/look") {
                    if auth.len() <= "Bearer ".len() || refuse.iter().any(|t| auth.ends_with(t)) {
                        (401, "{}".to_owned())
                    } else {
                        (200, "{}".to_owned())
                    }
                } else {
                    (404, "{}".to_owned())
                };
                let text = if status == 200 { "OK" } else { "No" };
                let _ = write!(
                    reader.get_mut(),
                    "HTTP/1.1 {status} {text}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{reply}",
                    reply.len()
                );
            }
        });
        FakeServer { base, keys, device }
    }

    /// A server that behaves like the real one for offline keys: a mismatching key from an enrolled device
    /// swaps the stored key and counts a reclaim; from any other device it is a 403 "used by another".
    struct KeyServer {
        base: String,
        /// (key, had the device header) per request.
        requests: std::sync::Arc<std::sync::Mutex<Vec<(String, bool)>>>,
        reclaims: std::sync::Arc<std::sync::Mutex<u32>>,
        stored: std::sync::Arc<std::sync::Mutex<String>>,
    }

    fn key_server(stored: &str, enrolled: bool) -> KeyServer {
        use std::io::{BufRead, BufReader, Read, Write};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let requests = std::sync::Arc::new(std::sync::Mutex::new(Vec::new()));
        let reclaims = std::sync::Arc::new(std::sync::Mutex::new(0u32));
        let stored = std::sync::Arc::new(std::sync::Mutex::new(stored.to_owned()));
        let (r, c, st) = (requests.clone(), reclaims.clone(), stored.clone());
        std::thread::spawn(move || {
            let mut enrolled = enrolled;
            for stream in listener.incoming().flatten() {
                let mut reader = BufReader::new(stream);
                let mut line = String::new();
                reader.read_line(&mut line).unwrap_or(0);
                let (mut length, mut header_seen) = (0usize, false);
                loop {
                    let mut h = String::new();
                    if reader.read_line(&mut h).unwrap_or(0) == 0 || h.trim().is_empty() {
                        break;
                    }
                    let lower = h.to_ascii_lowercase();
                    if let Some(v) = lower.strip_prefix("content-length:") {
                        length = v.trim().parse().unwrap_or(0);
                    }
                    header_seen |= lower.starts_with("x-arctic-device:");
                }
                let mut body = vec![0; length];
                reader.read_exact(&mut body).ok();
                let sent: serde_json::Value = serde_json::from_slice(&body).unwrap();
                let key = sent["key"].as_str().unwrap_or("").to_owned();
                r.lock().unwrap().push((key.clone(), header_seen));
                let mut stored = st.lock().unwrap();
                let (status, reply) = if key == *stored {
                    enrolled |= header_seen;
                    (
                        200,
                        format!(r#"{{"token":"t","expires":{}}}"#, now_secs() + 86400),
                    )
                } else if header_seen && enrolled {
                    *c.lock().unwrap() += 1;
                    *stored = key;
                    (
                        200,
                        format!(r#"{{"token":"t","expires":{}}}"#, now_secs() + 86400),
                    )
                } else {
                    (
                        403,
                        r#"{"error":"this name is used by another Arctic player"}"#.to_owned(),
                    )
                };
                let _ = write!(
                    reader.get_mut(),
                    "HTTP/1.1 {status} X\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{reply}",
                    reply.len()
                );
            }
        });
        KeyServer {
            base,
            requests,
            reclaims,
            stored,
        }
    }

    fn keys_of(n: usize) -> Vec<String> {
        (0..n)
            .map(|i| format!("{i:x}").repeat(64)[..64].to_owned())
            .collect()
    }

    #[test]
    fn a_single_matching_key_is_one_request_with_the_header() {
        let keys = keys_of(1);
        let server = key_server(&keys[0], false);
        let hint = "ab".repeat(32);
        let (_, used) = sign_in_with_keys(&server.base, "Alex", &keys, Some(&hint)).unwrap();
        assert_eq!(used, 0);
        assert_eq!(
            *server.requests.lock().unwrap(),
            vec![(keys[0].clone(), true)]
        );
    }

    #[test]
    fn a_matching_backup_key_never_triggers_a_reclaim() {
        let keys = keys_of(3);
        // The server holds the last key; the PC is enrolled, so a headed mismatch would swap it.
        let server = key_server(&keys[2], true);
        let hint = "ab".repeat(32);
        let (_, used) = sign_in_with_keys(&server.base, "Alex", &keys, Some(&hint)).unwrap();
        assert_eq!(used, 2);
        assert_eq!(*server.reclaims.lock().unwrap(), 0);
        assert_eq!(*server.stored.lock().unwrap(), keys[2]);
        let seen = server.requests.lock().unwrap().clone();
        // Headerless tries first, then one headed request with the key that matched.
        assert_eq!(
            seen,
            vec![
                (keys[0].clone(), false),
                (keys[1].clone(), false),
                (keys[2].clone(), false),
                (keys[2].clone(), true)
            ]
        );
    }

    #[test]
    #[cfg(feature = "offline-accounts")]
    fn automatic_claim_never_reclaims_a_name_even_from_an_enrolled_pc() {
        let temp = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(temp.path());
        let local = crate::auth::offline::guest("Alex").unwrap();
        let held_key = "ff".repeat(32);
        let server = key_server(&held_key, true);

        assert!(offline_claim_proof(&dirs, &server.base, &local).is_err());
        assert_eq!(*server.reclaims.lock().unwrap(), 0);
        assert!(*server.stored.lock().unwrap() == held_key);
        let requests = server.requests.lock().unwrap();
        assert!(!requests.is_empty());
        assert!(requests.iter().all(|(_, has_device)| !has_device));
    }

    #[test]
    fn the_reclaim_is_only_the_last_attempt_and_uses_the_first_key() {
        let keys = keys_of(3);
        let server = key_server(&"ff".repeat(32), true);
        let hint = "ab".repeat(32);
        let (_, used) = sign_in_with_keys(&server.base, "Alex", &keys, Some(&hint)).unwrap();
        assert_eq!(used, 0);
        assert_eq!(*server.reclaims.lock().unwrap(), 1);
        let seen = server.requests.lock().unwrap().clone();
        assert_eq!(seen.len(), 4);
        assert!(seen[..3].iter().all(|(_, h)| !h));
        assert_eq!(seen[3], (keys[0].clone(), true));
    }

    #[test]
    fn an_unenrolled_pc_with_no_matching_key_gets_the_used_by_another_error() {
        let keys = keys_of(2);
        let server = key_server(&"ff".repeat(32), false);
        let hint = "ab".repeat(32);
        let Err(err) = sign_in_with_keys(&server.base, "Alex", &keys, Some(&hint)) else {
            panic!("no key matches")
        };
        assert!(err.to_string().contains("used by another"));
        assert_eq!(*server.reclaims.lock().unwrap(), 0);
    }

    #[test]
    fn the_device_hint_goes_to_offline_sign_in_only_and_only_when_there_is_one() {
        let server = fake_server(&[]);
        let hint = "ab".repeat(32);
        sign_in_offline_with(&server.base, "Alex", &"cd".repeat(32), Some(&hint)).unwrap();
        sign_in_offline_with(&server.base, "Alex", &"cd".repeat(32), None).unwrap();
        // Not a hint (wrong length, upper case): never sent.
        sign_in_offline_with(&server.base, "Alex", &"cd".repeat(32), Some("ABC")).unwrap();
        sign_in_offline_with(
            &server.base,
            "Alex",
            &"cd".repeat(32),
            Some(&hint.to_uppercase()),
        )
        .unwrap();
        // Other endpoints, whatever the hint is.
        look(&server.base, "tok").unwrap();
        let _ = sign_in_microsoft(&server.base, "mc-token", "uuid", "Alex");
        let _ = post::<serde_json::Value>(
            &format!("{}/v1/auth/recover", server.base),
            &serde_json::json!({}),
        );
        let seen = server.device.lock().unwrap().clone();
        assert_eq!(seen[0], ("/v1/auth/offline".to_owned(), Some(hint)));
        assert_eq!(seen[1], ("/v1/auth/offline".to_owned(), None));
        assert_eq!(seen[2], ("/v1/auth/offline".to_owned(), None));
        assert_eq!(seen[3], ("/v1/auth/offline".to_owned(), None));
        assert!(seen.len() > 4);
        for (path, header) in &seen[4..] {
            assert!(header.is_none(), "{path} must not get the device header");
        }
    }

    /// The real sign-in path sends whatever `device::hint()` says, and still works either way.
    #[test]
    fn a_full_sign_in_sends_the_machines_hint_when_it_has_one() {
        let (_dir, dirs) = key_dirs();
        let server = fake_server(&[]);
        let account = crate::auth::offline::create("Alex").unwrap();
        token_for_locked(&dirs, &server.base, &account).unwrap();
        let seen = server.device.lock().unwrap().clone();
        let (path, header) = seen
            .iter()
            .find(|(p, _)| p == "/v1/auth/offline")
            .expect("a sign-in");
        assert_eq!(path, "/v1/auth/offline");
        assert_eq!(*header, crate::device::hint());
    }

    fn look(base: &str, token: &str) -> Result<serde_json::Value> {
        get(&format!("{base}/v1/look"), Some(token))
    }

    /// The reported bug: the secret key file can't be written, so nothing can be saved encrypted.
    #[cfg(not(windows))]
    #[test]
    fn without_a_writable_secret_key_the_session_still_works_and_the_name_survives_a_relaunch() {
        let (dir, dirs) = key_dirs();
        crate::secret::break_key_file_for_this_thread(dir.path());
        let server = fake_server(&[]);
        let account = crate::auth::offline::create("Alex").unwrap();
        let first = token_for_locked(&dirs, &server.base, &account).unwrap();
        assert!(!first.is_empty());
        look(&server.base, &first).expect("a look request with the session works");
        // Not signed in again for every request (the token can't be saved, so it's kept in memory).
        assert_eq!(
            token_for_locked(&dirs, &server.base, &account).unwrap(),
            first
        );
        assert_eq!(server.keys.lock().unwrap().len(), 1);
        // The file never holds an empty sealed token.
        let saved = std::fs::read_to_string(credentials_path(&dirs)).unwrap();
        assert!(!saved.contains("local1:\""), "{saved}");
        // A relaunch: the memory is gone, the key is read back from the file and the same name works.
        sessions().clear();
        let second = token_for_locked(&dirs, &server.base, &account).unwrap();
        look(&server.base, &second).unwrap();
        let keys = server.keys.lock().unwrap();
        assert_eq!(keys.len(), 2);
        assert_eq!(keys[0], keys[1], "the same key claims the name again");
        assert_eq!(keys[0].len(), 64);
    }

    #[test]
    fn a_refused_session_signs_in_again_once() {
        let (_dir, dirs) = key_dirs();
        let server = fake_server(&["tok-1"]);
        let account = crate::auth::offline::create("Blake").unwrap();
        let result = with_session(&dirs, &server.base, &account, |t| look(&server.base, t));
        assert!(result.is_ok(), "{result:?}");
        assert_eq!(server.keys.lock().unwrap().len(), 2, "one new sign-in");
    }

    #[test]
    fn a_session_refused_twice_ends_in_a_clear_error_after_one_retry() {
        let (_dir, dirs) = key_dirs();
        let server = fake_server(&["tok-1", "tok-2", "tok-3"]);
        let account = crate::auth::offline::create("Casey").unwrap();
        let err =
            with_session(&dirs, &server.base, &account, |t| look(&server.base, t)).unwrap_err();
        assert!(matches!(err, Error::Auth(_)), "{err:?}");
        assert!(!err.to_string().starts_with("network error"), "{err}");
        assert_eq!(
            server.keys.lock().unwrap().len(),
            2,
            "retried once, not forever"
        );
    }

    #[cfg(not(windows))]
    #[test]
    fn an_offline_key_that_cannot_be_saved_claims_no_name_and_says_why() {
        let (dir, _) = key_dirs();
        // The data folder is under a plain file: nothing can be written there.
        let blocker = dir.path().join("blocker");
        std::fs::write(&blocker, b"x").unwrap();
        let dirs = DataDirs::new(blocker.join("data"));
        let server = fake_server(&[]);
        let account = crate::auth::offline::create("Drew").unwrap();
        let err = token_for_locked(&dirs, &server.base, &account)
            .unwrap_err()
            .to_string();
        assert!(
            err.contains("isn't writable") && err.contains("Drew"),
            "{err}"
        );
        assert!(server.keys.lock().unwrap().is_empty(), "no key was sent");
        assert!(crate::secret::problem().is_some());
    }

    #[test]
    fn a_saved_token_that_reads_back_empty_is_never_reused() {
        let (_dir, dirs) = key_dirs();
        let account = crate::auth::offline::create("Alex").unwrap();
        // Nothing listens here: any sign-in attempt fails, a reused token would not.
        let base = "http://127.0.0.1:1";
        let path = credentials_path(&dirs);
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        // What a token saved while the secret key file was unwritable looks like on disk:
        // this platform's sealed-value prefix with nothing sealed behind it.
        #[cfg(windows)]
        let empty_sealed = "dpapi2:";
        #[cfg(not(windows))]
        let empty_sealed = "local1:";
        let creds = format!(
            r#"{{"accounts":{{"{}":{{"token":"{empty_sealed}","expires":{},"server":"{base}"}}}}}}"#,
            account.uuid,
            now_secs() + 7 * 24 * 3600
        );
        std::fs::write(&path, creds).unwrap();
        let result = token_for_locked(&dirs, base, &account);
        assert!(
            result.is_err(),
            "an empty token was handed out as a session: {result:?}"
        );
    }

    #[test]
    fn a_new_key_is_made_only_when_none_exists_and_is_never_sent_empty() {
        for stored in [None, Some(String::new()), Some("not hex".to_owned())] {
            let (_dir, dirs) = key_dirs();
            let mut entry = Credential {
                key: stored,
                token: Some("old".into()),
                ..Credential::default()
            };
            let key = usable_key(&dirs, "u1", "Alex", &mut entry).unwrap();
            assert_eq!(key.len(), 64);
            assert!(key.bytes().all(|b| b.is_ascii_hexdigit()));
            assert_eq!(entry.token, None, "the old key's token goes too");
            // The new key is in the ledgers before it claims anything.
            assert_eq!(
                crate::offline_keys::recall(&dirs, "u1").as_deref(),
                Some(key.as_str())
            );
        }
        let (_dir, dirs) = key_dirs();
        let good = "ab".repeat(32);
        let mut entry = Credential {
            key: Some(good.clone()),
            token: Some("t".into()),
            ..Credential::default()
        };
        assert_eq!(usable_key(&dirs, "u1", "Alex", &mut entry).unwrap(), good);
        assert_eq!(
            entry.token.as_deref(),
            Some("t"),
            "a good key is left alone"
        );
    }

    #[test]
    fn a_key_lost_from_the_credentials_file_comes_back_from_the_ledger() {
        let (_dir, dirs) = key_dirs();
        let good = "ab".repeat(32);
        let mut entry = Credential {
            key: Some(good.clone()),
            ..Credential::default()
        };
        usable_key(&dirs, "u1", "Alex", &mut entry).unwrap();
        // cosmetics.json lost the key (a clobbered write, a reset, an unreadable file...).
        for lost in [None, Some(String::new()), Some("garbage".to_owned())] {
            let mut entry = Credential {
                key: lost,
                token: Some("t".into()),
                ..Credential::default()
            };
            assert_eq!(usable_key(&dirs, "u1", "Alex", &mut entry).unwrap(), good);
            assert_eq!(entry.key.as_deref(), Some(good.as_str()));
        }
    }

    #[test]
    fn keys_are_looked_for_in_every_profile_backup_and_ledger() {
        let (_dir, dirs) = key_dirs();
        let (a, b, c) = ("aa".repeat(32), "bb".repeat(32), "cc".repeat(32));
        let creds = |key: &str| format!(r#"{{"accounts":{{"u1":{{"key":"{key}"}}}}}}"#);
        // This profile's file has none; another profile and a set-aside copy have one each.
        let here = dirs.with_profile("main");
        std::fs::create_dir_all(here.profile_root()).unwrap();
        std::fs::write(
            here.profile_root().join("cosmetics.json"),
            r#"{"accounts":{}}"#,
        )
        .unwrap();
        let other = dirs.with_profile("old");
        std::fs::create_dir_all(other.profile_root()).unwrap();
        std::fs::write(other.profile_root().join("cosmetics.json"), creds(&b)).unwrap();
        std::fs::write(
            other.profile_root().join("cosmetics.json.unreadable-5"),
            creds(&c),
        )
        .unwrap();
        crate::offline_keys::remember(&here, "u1", "Alex", &a).unwrap();
        let found = other_keys(&here, "u1", &a);
        assert!(found.contains(&b), "another profile's file");
        assert!(found.contains(&c), "a set-aside copy");
        assert!(!found.contains(&a), "the first key isn't repeated");
        assert!(other_keys(&here, "someone-else", &a).is_empty());
    }

    use super::*;

    #[test]
    fn an_expired_look_save_does_not_send_a_put() {
        assert!(matches!(
            set_look_before("unused", "", &NewLook::default(), Instant::now()),
            Err(Error::ArcticRequestTimedOut)
        ));
    }

    #[test]
    fn a_stalled_look_put_body_times_out() {
        use ureq::unversioned::resolver::DefaultResolver;
        use ureq::unversioned::transport::{
            Buffers, ConnectionDetails, Connector, LazyBuffers, NextTimeout, Transport,
        };
        type TransportResult<T> = std::result::Result<T, ureq::Error>;

        #[derive(Debug)]
        struct StalledResponse {
            buffers: LazyBuffers,
            started: bool,
        }

        impl Transport for StalledResponse {
            fn buffers(&mut self) -> &mut dyn Buffers {
                &mut self.buffers
            }

            fn transmit_output(&mut self, _: usize, _: NextTimeout) -> TransportResult<()> {
                Ok(())
            }

            fn await_input(&mut self, timeout: NextTimeout) -> TransportResult<bool> {
                if self.started {
                    assert_eq!(timeout.reason, ureq::Timeout::Global);
                    assert!(*timeout.after <= Duration::from_secs(5));
                    return Err(ureq::Error::Timeout(timeout.reason));
                }
                self.started = true;
                let partial = b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{";
                self.buffers.input_append_buf()[..partial.len()].copy_from_slice(partial);
                self.buffers.input_appended(partial.len());
                Ok(true)
            }

            fn is_open(&mut self) -> bool {
                true
            }
        }

        #[derive(Debug)]
        struct StalledConnector;

        impl Connector for StalledConnector {
            type Out = StalledResponse;

            fn connect(
                &self,
                _: &ConnectionDetails,
                _: Option<()>,
            ) -> TransportResult<Option<Self::Out>> {
                Ok(Some(StalledResponse {
                    buffers: LazyBuffers::new(1024, 1024),
                    started: false,
                }))
            }
        }

        let config = ureq::Agent::config_builder().proxy(None).build();
        let agent = ureq::Agent::with_parts(config, StalledConnector, DefaultResolver::default());
        let result = put_look_before(
            &agent,
            "http://127.0.0.1:9",
            "",
            &NewLook::default(),
            Instant::now() + Duration::from_secs(5),
        );
        assert!(matches!(result, Err(Error::ArcticRequestTimedOut)));
    }

    #[test]
    fn gallery_ids_stay_whole_but_cannot_escape_the_path() {
        assert_eq!(
            url_segment("arctic-eb46302ea78bd2a1"),
            "arctic-eb46302ea78bd2a1"
        );
        assert_eq!(url_segment("003f9230304949ff"), "003f9230304949ff");
        assert_eq!(url_segment("../admin?x=1"), "adminx1");
    }

    fn png(w: u32, h: u32) -> Vec<u8> {
        let mut out = Vec::new();
        let mut enc = png::Encoder::new(&mut out, w, h);
        enc.set_color(png::ColorType::Rgba);
        let mut writer = enc.write_header().unwrap();
        writer
            .write_image_data(&vec![255u8; (w * h * 4) as usize])
            .unwrap();
        drop(writer);
        out
    }

    #[test]
    fn texture_hash_is_the_sha1_the_server_names_it_by() {
        // SHA-1 of the empty input.
        assert_eq!(
            texture_hash(b""),
            "da39a3ee5e6b4b0d3255bfef95601890afd80709"
        );
        assert_eq!(texture_hash(&png(64, 64)).len(), 40);
    }

    #[test]
    fn cape_pngs_are_judged_by_their_header() {
        assert!(is_cape_png(&png(64, 32)));
        assert!(is_cape_png(&png(128, 64 * 4)));
        assert!(is_cape_png(&png(1024, 512)));
        assert!(!is_cape_png(&png(2048, 1024)));
        assert!(!is_cape_png(&png(96, 48)));
        assert!(!is_cape_png(b"not a png"));
        // A small file claiming a huge size is refused before decoding.
        let mut huge = png(64, 32);
        huge[16..20].copy_from_slice(&65_536u32.to_be_bytes());
        huge[20..24].copy_from_slice(&32_768u32.to_be_bytes());
        assert!(!is_cape_png(&huge));
    }

    #[test]
    fn counts_cape_frames() {
        assert_eq!(cape_frames(64, 32), Some(1));
        assert_eq!(cape_frames(128, 64 * 6), Some(6));
        assert_eq!(cape_frames(64, 32 * 9), Some(9));
        assert_eq!(cape_frames(64, 32 * 33), None);
        // The strip may be at most 12288 tall: 24 frames of 1024×512, not 25.
        assert_eq!(cape_frames(1024, 512 * 24), Some(24));
        assert_eq!(cape_frames(1024, 512 * 25), None);
        assert_eq!(cape_frames(512, 256 * 32), Some(32));
        assert_eq!(cape_frames(64, 48), None);
        assert_eq!(cape_frames(0, 0), None);
    }

    fn preset(frames: u32, still: Option<&str>) -> Preset {
        Preset {
            id: "wolf".into(),
            name: "Wolf".into(),
            texture: "aa".into(),
            frames,
            fps: 12,
            still: still.map(str::to_owned),
        }
    }

    #[test]
    fn animate_off_wears_the_still_and_keeps_it_across_republishes() {
        let wolf = preset(16, Some("bb"));
        assert_eq!(wolf.choice(true), CapeChoice::Preset("wolf".into()));
        assert_eq!(
            wolf.choice(false),
            CapeChoice::Custom(Texture::Hash("bb".into()))
        );
        assert!((wolf.frame_secs() - 1.0 / 12.0).abs() < 1e-9);
        assert!(wolf.is_texture("aa") && wolf.is_texture("bb") && !wolf.is_texture("cc"));
        // A cape that doesn't move has no still to switch to.
        assert_eq!(
            preset(1, None).choice(false),
            CapeChoice::Preset("wolf".into())
        );
        // Re-publishing a look that wears the still keeps the still.
        let look = Look {
            cape: Some("bb".into()),
            ..Look::default()
        };
        let again = NewLook::from_look(&look, &[wolf]);
        assert_eq!(
            again.cape,
            Some(CapeChoice::Custom(Texture::Hash("bb".into())))
        );
    }

    #[test]
    fn older_servers_have_no_fps_or_still() {
        let p: Preset =
            serde_json::from_str(r#"{"id":"a","name":"A","texture":"t","frames":6}"#).unwrap();
        assert_eq!((p.fps, p.still.clone()), (8, None));
        assert!(p.animated() && !p.has_still());
    }

    #[test]
    fn parses_looks() {
        let look: Look =
            serde_json::from_str(r#"{"skin":"ab","model":"slim","cape":null}"#).unwrap();
        assert_eq!(look.variant(), Variant::Slim);
        assert_eq!(look.cape, None);
        assert_eq!(look.nametag, None);
        let with_tag: Look =
            serde_json::from_str(r#"{"skin":null,"cape":null,"nametag":{"name_mode":"rainbow"}}"#)
                .unwrap();
        let tag = with_tag.nametag.expect("nametag parsed");
        assert_eq!(tag.name_mode, "rainbow");
        assert_eq!(tag.badge_anim, "none");
        assert_eq!(tag.name_anim, "none");
        assert_eq!(tag.speed, 1);
        assert_eq!(tag.badge_color, None);
        let empty: Look = serde_json::from_str(r#"{"skin":null,"cape":null}"#).unwrap();
        assert_eq!(empty.variant(), Variant::Classic);
    }

    #[test]
    fn rejects_odd_hashes() {
        assert!(texture("http://127.0.0.1:1", "../x").is_err());
    }

    #[test]
    fn gallery_share_errors_keep_the_servers_code_and_text() {
        let e = GalleryShareError::from_response(
            400,
            br#"{"error":"name not allowed","code":"name_not_allowed"}"#,
        );
        assert!(matches!(&e, GalleryShareError::Refused { code, message }
            if code == "name_not_allowed" && message == "name not allowed"));
        let e = GalleryShareError::from_response(
            400,
            br#"{"error":"name already used","code":"name_already_used"}"#,
        );
        assert!(
            matches!(&e, GalleryShareError::Refused { code, .. } if code == "name_already_used")
        );
        // Older format errors have no code.
        let e = GalleryShareError::from_response(400, br#"{"error":"name too short"}"#);
        assert!(matches!(&e, GalleryShareError::Refused { code, message }
            if code.is_empty() && message == "name too short"));
        // Other statuses stay plain errors.
        let e = GalleryShareError::from_response(429, b"");
        assert!(matches!(e, GalleryShareError::Other(_)));
        let e = GalleryShareError::from_response(500, b"not json");
        assert_eq!(e.to_string(), "The Arctic server returned 500.");
    }

    #[test]
    fn review_states_parse_and_unknown_ones_stay_pending_like() {
        for (text, want) in [
            ("pending", ReviewState::Pending),
            ("approved", ReviewState::Approved),
            ("rejected", ReviewState::Rejected),
            ("removed", ReviewState::Unknown),
        ] {
            let s: GalleryStatus =
                serde_json::from_str(&format!(r#"{{"id":"a","name":"n","status":"{text}"}}"#))
                    .unwrap();
            assert_eq!(s.status, want);
        }
        let shared: GalleryShared =
            serde_json::from_str(r#"{"id":"a","name":"n","pending":true,"extra":1}"#).unwrap();
        assert_eq!((shared.id.as_str(), shared.pending), ("a", true));
    }

    /// One-shot server answering every request with `status` and `body`; returns its base URL and
    /// the request text it saw.
    fn one_reply(status: u16, body: &'static str) -> (String, std::sync::mpsc::Receiver<String>) {
        use std::io::{Read, Write};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let (tx, rx) = std::sync::mpsc::channel();
        std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut got = Vec::new();
            let mut buf = [0u8; 4096];
            loop {
                let n = stream.read(&mut buf).unwrap_or(0);
                got.extend_from_slice(&buf[..n]);
                let text = String::from_utf8_lossy(&got).to_string();
                if let Some(at) = text.find("\r\n\r\n") {
                    let length = text[..at]
                        .to_ascii_lowercase()
                        .lines()
                        .find_map(|l| {
                            l.strip_prefix("content-length:")
                                .map(|v| v.trim().parse().unwrap_or(0))
                        })
                        .unwrap_or(0usize);
                    if got.len() >= at + 4 + length || n == 0 {
                        break;
                    }
                } else if n == 0 {
                    break;
                }
            }
            tx.send(String::from_utf8_lossy(&got).to_string()).ok();
            let _ = write!(
                stream,
                "HTTP/1.1 {status} X\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                body.len()
            );
        });
        (base, rx)
    }

    #[test]
    fn gallery_share_sends_the_typed_name_and_reads_the_item() {
        let (base, seen) = one_reply(201, r#"{"id":"it1","name":"Ice Knight","pending":true}"#);
        let shared =
            gallery_share(&base, "tok", b"png", Variant::Slim, "Ice Knight").expect("shared");
        assert_eq!((shared.id.as_str(), shared.pending), ("it1", true));
        let request = seen.recv().unwrap();
        assert!(request.starts_with("POST /v1/gallery "), "{request}");
        let body: serde_json::Value =
            serde_json::from_str(request.split("\r\n\r\n").nth(1).unwrap()).unwrap();
        assert_eq!(body["name"], "Ice Knight");
        assert_eq!(body["model"], "slim");
    }

    #[test]
    fn gallery_share_surfaces_the_400_code() {
        let (base, _) = one_reply(
            400,
            r#"{"error":"name already used","code":"name_already_used"}"#,
        );
        let err = gallery_share(&base, "tok", b"png", Variant::Classic, "Ice Knight").unwrap_err();
        assert!(
            matches!(err, GalleryShareError::Refused { code, .. } if code == "name_already_used")
        );
    }

    #[test]
    fn gallery_status_reads_the_review_state() {
        let (base, seen) = one_reply(
            200,
            r#"{"id":"it1","name":"Ice Knight","status":"approved"}"#,
        );
        let status = gallery_status(&base, "tok", "it1").unwrap();
        assert_eq!(status.status, ReviewState::Approved);
        assert!(
            seen.recv()
                .unwrap()
                .starts_with("GET /v1/gallery/it1/status ")
        );
        let (base, _) = one_reply(404, r#"{"error":"not found"}"#);
        assert!(gallery_status(&base, "tok", "nope").is_err());
    }

    #[test]
    fn cape_gallery_browses_pages_and_returns_none_on_old_server_404() {
        let (base, seen) = one_reply(
            200,
            r#"{"items":[{"id":"c1","name":"Ice Wing","texture":"9a4c1e0f3b7d5a2c8e6f1d0b4c3a5e7f9d1b2c3a","author":"Notch","downloads":12,"created":1764700000}],"total":60}"#,
        );
        let page = cape_gallery(&base, GallerySort::New, "Ice _%", 48)
            .unwrap()
            .expect("cape gallery present");
        assert_eq!(page.total, 60);
        assert_eq!(page.items.len(), 1);
        assert_eq!(page.items[0].name, "Ice Wing");
        assert_eq!(page.items[0].downloads, 12);
        assert_eq!(page.items[0].created, 1764700000);
        let request = seen.recv().unwrap();
        assert!(
            request.starts_with("GET /v1/cape-gallery?sort=new&q=Ice%20%5F%25&offset=48&limit=48 "),
            "{request}"
        );

        let (base, _) = one_reply(404, r#"{"error":"not found"}"#);
        assert_eq!(
            cape_gallery(&base, GallerySort::Popular, "", 0).unwrap(),
            None
        );
    }

    #[test]
    fn cape_gallery_use_counts_and_surfaces_not_found() {
        let (base, seen) = one_reply(200, r#"{"texture":"9a4c"}"#);
        assert_eq!(cape_gallery_use(&base, "c1").unwrap(), "9a4c");
        let request = seen.recv().unwrap();
        assert!(
            request.starts_with("POST /v1/cape-gallery/c1/use "),
            "{request}"
        );
        let body: serde_json::Value =
            serde_json::from_str(request.split("\r\n\r\n").nth(1).unwrap()).unwrap();
        assert_eq!(body, serde_json::json!({}));

        let (base, _) = one_reply(404, r#"{"error":"not found"}"#);
        let err = cape_gallery_use(&base, "missing").unwrap_err().to_string();
        assert!(err.contains("not found"), "{err}");
    }

    #[test]
    fn cape_gallery_share_supports_bytes_hash_and_errors() {
        let (base, seen) = one_reply(
            200,
            r#"{"id":"c1","name":"Ice Wing","texture":"9a4c","author":"Notch","pending":true}"#,
        );
        let shared = cape_gallery_share(
            &base,
            "tok",
            CapeShareSource::Bytes(b"gifbytes"),
            "Ice Wing",
        )
        .expect("shared bytes");
        assert_eq!((shared.id.as_str(), shared.pending), ("c1", true));
        let request = seen.recv().unwrap();
        assert!(request.starts_with("POST /v1/cape-gallery "), "{request}");
        let body: serde_json::Value =
            serde_json::from_str(request.split("\r\n\r\n").nth(1).unwrap()).unwrap();
        assert_eq!(body["name"], "Ice Wing");
        assert_eq!(body["png"], STANDARD.encode(b"gifbytes"));
        assert!(body.get("model").is_none());

        let (base, seen) = one_reply(
            200,
            r#"{"id":"c2","name":"Frost","texture":"deadbeef","author":"Notch","pending":true}"#,
        );
        let shared = cape_gallery_share(&base, "tok", CapeShareSource::Hash("deadbeef"), "Frost")
            .expect("shared hash");
        assert_eq!(shared.id, "c2");
        let request = seen.recv().unwrap();
        let body: serde_json::Value =
            serde_json::from_str(request.split("\r\n\r\n").nth(1).unwrap()).unwrap();
        assert_eq!(body["hash"], "deadbeef");
        assert!(body.get("png").is_none());

        let (base, _) = one_reply(
            400,
            r#"{"error":"name already used","code":"name_already_used"}"#,
        );
        let err =
            cape_gallery_share(&base, "tok", CapeShareSource::Bytes(b"x"), "Ice Wing").unwrap_err();
        assert!(
            matches!(err, GalleryShareError::Refused { code, .. } if code == "name_already_used")
        );

        let (base, _) = one_reply(401, r#"{"error":"sign in first"}"#);
        let err =
            cape_gallery_share(&base, "bad", CapeShareSource::Bytes(b"x"), "Ice Wing").unwrap_err();
        assert_eq!(err.to_string(), "Arctic: sign in first");
    }

    #[test]
    fn cape_gallery_status_report_and_delete_round_trip() {
        let (base, seen) = one_reply(200, r#"{"id":"c1","name":"Ice Wing","status":"pending"}"#);
        let status = cape_gallery_status(&base, "tok", "c1").unwrap();
        assert_eq!(status.status, ReviewState::Pending);
        assert!(
            seen.recv()
                .unwrap()
                .starts_with("GET /v1/cape-gallery/c1/status ")
        );

        let (base, seen) = one_reply(200, r#"{"reported":true}"#);
        cape_gallery_report(&base, "tok", "c1").unwrap();
        assert!(
            seen.recv()
                .unwrap()
                .starts_with("POST /v1/cape-gallery/c1/report ")
        );

        let (base, seen) = one_reply(200, r#"{"deleted":true}"#);
        cape_gallery_delete(&base, "tok", "c1").unwrap();
        assert!(
            seen.recv()
                .unwrap()
                .starts_with("DELETE /v1/cape-gallery/c1 ")
        );

        let (base, _) = one_reply(401, r#"{"error":"sign in first"}"#);
        assert_eq!(
            cape_gallery_report(&base, "bad", "c1")
                .unwrap_err()
                .to_string(),
            "Arctic: sign in first"
        );
    }
}
