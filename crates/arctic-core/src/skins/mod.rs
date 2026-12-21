//! Skins: a local library of skin files per profile, plus the Mojang API
//! for changing the account's real skin and cape (see [`api`]).

pub mod api;
pub mod capes;
pub mod gif_cape;
pub mod optifine;

use std::fs;
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};

use crate::storage::{load_json, save_json};
use crate::{Error, Result};

/// Why a name isn't accepted for a skin shared to the gallery, or None when it is: at least 3 characters with a
/// letter in them, and not a hash or a keyboard smash ("a3f9c2e81b", "qwrtpsdfg"). The server checks the same.
pub fn name_problem(name: &str) -> Option<&'static str> {
    gallery_name_problem(
        name,
        "That looks like a file code: call the skin what it is",
        "That does not look like a name: call the skin what it is",
    )
}

/// Same name check as [`name_problem`], phrased for a shared cape.
pub fn cape_name_problem(name: &str) -> Option<&'static str> {
    gallery_name_problem(
        name,
        "That looks like a file code: call the cape what it is",
        "That does not look like a name: call the cape what it is",
    )
}

fn gallery_name_problem(
    name: &str,
    file_code_msg: &'static str,
    smash_msg: &'static str,
) -> Option<&'static str> {
    let name = name.trim();
    let chars = name.chars().count();
    if chars < 3 {
        return Some("Give it a name of at least 3 letters");
    }
    if !name.chars().any(char::is_alphabetic) {
        return Some("A name needs letters in it");
    }
    let one_word = !name.chars().any(char::is_whitespace);
    if one_word && chars >= 8 && name.chars().all(|c| c.is_ascii_hexdigit()) {
        return Some(file_code_msg);
    }
    let vowels = name
        .chars()
        .any(|c| "aeiouyAEIOUY\u{e0}\u{e1}\u{e2}\u{e4}\u{e8}\u{e9}\u{ea}\u{ed}\u{ee}\u{f2}\u{f3}\u{f4}\u{f6}\u{f9}\u{fa}\u{fc}\u{131}\u{130}".contains(c));
    if one_word && chars >= 6 && name.chars().all(|c| c.is_ascii_alphabetic()) && !vowels {
        return Some(smash_msg);
    }
    None
}

/// Largest skin file accepted: 1 MiB, like the server (HD skins are up to 512×512).
pub const MAX_SKIN_BYTES: usize = 1024 * 1024;
const LIBRARY_FILE: &str = "library.json";

/// Arm width: Classic (Steve, 4 px) or Slim (Alex, 3 px).
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Variant {
    #[default]
    Classic,
    Slim,
}

impl Variant {
    pub fn label(self) -> &'static str {
        match self {
            Variant::Classic => "Classic",
            Variant::Slim => "Slim",
        }
    }

    /// Value the Mojang API expects.
    pub fn api_name(self) -> &'static str {
        match self {
            Variant::Classic => "classic",
            Variant::Slim => "slim",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SkinEntry {
    pub id: String,
    pub name: String,
    pub variant: Variant,
    /// Unix seconds.
    pub added: u64,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct Library {
    pub skins: Vec<SkinEntry>,
}

/// A decoded skin, normalized to 64×64 RGBA for preview (legacy 64×32 skins are expanded, HD skins are sampled
/// down). The file itself is never re-encoded: the library and the server keep the original bytes.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SkinImage {
    pub rgba: Vec<u8>,
    /// Legacy source (half as tall as wide: no second layer on body and limbs).
    pub legacy: bool,
    /// The outer arm columns were transparent in the file (slim arms).
    slim_arms: bool,
    /// Width of the source file (64, 128, 256 or 512).
    pub source_width: u32,
    /// Hash of the full-resolution pixels, so two HD skins that only differ in detail are not "the same".
    fingerprint: u64,
}

impl SkinImage {
    pub const SIZE: usize = 64;

    pub fn pixel(&self, x: usize, y: usize) -> [u8; 4] {
        let i = (y * Self::SIZE + x) * 4;
        [
            self.rgba[i],
            self.rgba[i + 1],
            self.rgba[i + 2],
            self.rgba[i + 3],
        ]
    }

    /// Source is bigger than 64 wide.
    pub fn is_hd(&self) -> bool {
        self.source_width > 64
    }

    /// Whether both decoded skins have the same pixels, at full resolution.
    pub fn same_pixels(&self, other: &SkinImage) -> bool {
        self.source_width == other.source_width
            && self.fingerprint == other.fingerprint
            && self.rgba == other.rgba
    }

    /// Slim skins leave the outer arm columns transparent.
    pub fn guess_variant(&self) -> Variant {
        if self.slim_arms {
            Variant::Slim
        } else {
            Variant::Classic
        }
    }
}

/// Is `w`×`h` a skin size: 64, 128, 256 or 512 wide, as tall (modern) or half as tall (legacy)?
pub fn is_skin_size(w: u32, h: u32) -> bool {
    matches!(w, 64 | 128 | 256 | 512) && (h == w || w / 2 == h)
}

/// Decode and check a skin PNG (64, 128, 256 or 512 square, or the legacy half-height layout of each).
pub fn decode(png_bytes: &[u8]) -> Result<SkinImage> {
    let bad = |e: String| Error::Other(format!("Not a Minecraft skin: {e}"));
    if png_bytes.len() > MAX_SKIN_BYTES {
        return Err(bad("the file is too large".into()));
    }
    let mut decoder = png::Decoder::new(std::io::Cursor::new(png_bytes));
    decoder.set_transformations(png::Transformations::normalize_to_color8());
    let mut reader = decoder.read_info().map_err(|e| bad(e.to_string()))?;
    // Check the declared size before allocating for it: a tiny file can
    // claim to be gigapixels.
    let (w, h) = (reader.info().width, reader.info().height);
    if !is_skin_size(w, h) {
        return Err(bad(format!(
            "it is {w}×{h}, skins are 64, 128, 256 or 512 wide and as tall or half as tall"
        )));
    }
    let (w, h) = (w as usize, h as usize);
    let mut buf = vec![0; reader.output_buffer_size().unwrap_or(0)];
    let info = reader
        .next_frame(&mut buf)
        .map_err(|e| bad(e.to_string()))?;
    if info.width as usize != w || info.height as usize != h {
        return Err(bad("the image is damaged".into()));
    }
    let channels = info.color_type.samples();
    if !(3..=4).contains(&channels) {
        return Err(bad("unsupported color format".into()));
    }
    if buf.len() < w * h * channels {
        return Err(bad("the image is damaged".into()));
    }
    // Full-resolution RGBA, kept for the slim check and the fingerprint.
    let mut full = vec![255u8; w * h * 4];
    for (i, src) in buf.chunks_exact(channels).take(w * h).enumerate() {
        let dst = &mut full[i * 4..i * 4 + 4];
        dst[..3].copy_from_slice(&src[..3]);
        if channels == 4 {
            dst[3] = src[3];
        }
    }
    let scale = w / 64;
    let legacy = w / 2 == h;
    // Slim arms: the two outer arm columns (54,20) and (55,31) at 64 wide are transparent. At HD, check the whole
    // block of source pixels each of them covers.
    let block_clear = |bx: usize, by: usize| {
        (by * scale..(by + 1) * scale)
            .all(|y| (bx * scale..(bx + 1) * scale).all(|x| full[(y * w + x) * 4 + 3] == 0))
    };
    let slim_arms = !legacy && block_clear(54, 20) && block_clear(55, 31);
    let fingerprint = {
        use std::hash::{Hash, Hasher};
        let mut hasher = std::collections::hash_map::DefaultHasher::new();
        (w, h).hash(&mut hasher);
        full.hash(&mut hasher);
        hasher.finish()
    };
    // Normalize for the preview: 64 wide, the same height ratio. HD pixels are sampled from the middle of each
    // block, which is exact for 64 wide.
    let out_h = if legacy { 32 } else { 64 };
    let mut rgba = vec![0u8; 64 * 64 * 4];
    for y in 0..out_h {
        for x in 0..64 {
            let s = ((y * scale + scale / 2) * w + x * scale + scale / 2) * 4;
            let d = (y * 64 + x) * 4;
            rgba[d..d + 4].copy_from_slice(&full[s..s + 4]);
        }
    }
    if legacy {
        expand_legacy(&mut rgba);
        clear_opaque_hat(&mut rgba);
    }
    // Like the game: base layers are always opaque.
    for (x0, y0, x1, y1) in [(0, 0, 32, 16), (0, 16, 64, 32), (16, 48, 48, 64)] {
        for y in y0..y1 {
            for x in x0..x1 {
                rgba[(y * 64 + x) * 4 + 3] = 255;
            }
        }
    }
    Ok(SkinImage {
        rgba,
        legacy,
        slim_arms,
        source_width: w as u32,
        fingerprint,
    })
}

/// Old skins often fill the hat layer with solid color; the game treats a
/// fully opaque hat layer as absent.
fn clear_opaque_hat(rgba: &mut [u8]) {
    let hat = |f: &mut dyn FnMut(usize)| {
        for y in 0..16 {
            for x in 32..64 {
                f((y * 64 + x) * 4 + 3);
            }
        }
    };
    let mut opaque = true;
    hat(&mut |i| opaque &= rgba[i] == 255);
    if opaque {
        hat(&mut |i| rgba[i] = 0);
    }
}

/// Legacy skins have one arm and one leg; the left limbs mirror the right.
fn expand_legacy(rgba: &mut [u8]) {
    // (source x, source y, dest x, dest y) for a 16×16 limb block.
    for (sx, sy, dx, dy) in [(0, 16, 16, 48), (40, 16, 32, 48)] {
        for y in 0..16 {
            for x in 0..16 {
                let s = ((sy + y) * 64 + sx + x) * 4;
                let d = ((dy + y) * 64 + dx + x) * 4;
                for c in 0..4 {
                    rgba[d + c] = rgba[s + c];
                }
            }
        }
    }
}

impl Library {
    pub fn dir(profile_root: &Path) -> PathBuf {
        profile_root.join("skins")
    }

    pub fn load(dir: &Path) -> Result<Self> {
        Ok(load_json::<Self>(&dir.join(LIBRARY_FILE))?.unwrap_or_default())
    }

    pub fn save(&self, dir: &Path) -> Result<()> {
        save_json(&dir.join(LIBRARY_FILE), self)
    }

    pub fn png_path(dir: &Path, id: &str) -> PathBuf {
        dir.join(format!("{id}.png"))
    }

    /// Remove skins with the same pixels as an earlier one (older versions
    /// could add copies). Returns how many were removed.
    pub fn dedupe(&mut self, dir: &Path) -> Result<usize> {
        let mut seen: Vec<SkinImage> = Vec::new();
        let mut copies = Vec::new();
        for entry in &self.skins {
            let Some(image) = Self::read_png(dir, &entry.id)
                .ok()
                .and_then(|bytes| decode(&bytes).ok())
            else {
                continue;
            };
            if seen.iter().any(|other| image.same_pixels(other)) {
                copies.push(entry.id.clone());
            } else {
                seen.push(image);
            }
        }
        for id in &copies {
            self.remove(dir, id)?;
        }
        Ok(copies.len())
    }

    /// The library skin with the same pixels as `png_bytes`, if any.
    pub fn find_same(&self, dir: &Path, png_bytes: &[u8]) -> Option<&SkinEntry> {
        let wanted = decode(png_bytes).ok()?;
        self.find_image(dir, &wanted)
    }

    fn find_image(&self, dir: &Path, wanted: &SkinImage) -> Option<&SkinEntry> {
        self.skins.iter().find(|entry| {
            Self::read_png(dir, &entry.id)
                .ok()
                .and_then(|bytes| decode(&bytes).ok())
                .is_some_and(|image| image.same_pixels(wanted))
        })
    }

    /// Validate and store a skin file; returns the new entry, or the
    /// existing one when the library already has this skin.
    pub fn add(
        &mut self,
        dir: &Path,
        name: &str,
        png_bytes: &[u8],
        variant: Option<Variant>,
    ) -> Result<SkinEntry> {
        let image = decode(png_bytes)?;
        if let Some(existing) = self.find_image(dir, &image) {
            return Ok(existing.clone());
        }
        fs::create_dir_all(dir).map_err(|e| Error::io(dir, e))?;
        let id = uuid::Uuid::new_v4().simple().to_string();
        let path = Self::png_path(dir, &id);
        fs::write(&path, png_bytes).map_err(|e| Error::io(&path, e))?;
        let name = name.trim();
        let entry = SkinEntry {
            id,
            name: if name.is_empty() {
                "Skin".into()
            } else {
                name.chars().take(48).collect()
            },
            variant: variant.unwrap_or_else(|| image.guess_variant()),
            added: crate::auth::now_secs(),
        };
        self.skins.insert(0, entry.clone());
        self.save(dir)?;
        Ok(entry)
    }

    pub fn remove(&mut self, dir: &Path, id: &str) -> Result<()> {
        self.skins.retain(|s| s.id != id);
        let path = Self::png_path(dir, id);
        if path.exists() {
            fs::remove_file(&path).map_err(|e| Error::io(&path, e))?;
        }
        self.save(dir)
    }

    pub fn update(
        &mut self,
        dir: &Path,
        id: &str,
        change: impl FnOnce(&mut SkinEntry),
    ) -> Result<()> {
        if let Some(entry) = self.skins.iter_mut().find(|s| s.id == id) {
            change(entry);
        }
        self.save(dir)
    }

    pub fn read_png(dir: &Path, id: &str) -> Result<Vec<u8>> {
        let path = Self::png_path(dir, id);
        fs::read(&path).map_err(|e| Error::io(&path, e))
    }

    /// The library for the game's skin picker (JSON):
    /// `[{"id", "name", "slim", "png"}]`, each PNG in base64.
    pub fn for_game(dir: &Path) -> Result<String> {
        use base64::Engine as _;
        let library = Self::load(dir)?;
        let list: Vec<serde_json::Value> = library
            .skins
            .iter()
            .filter_map(|skin| {
                let png = Self::read_png(dir, &skin.id).ok()?;
                Some(serde_json::json!({
                    "id": skin.id,
                    "name": skin.name,
                    "slim": skin.variant == Variant::Slim,
                    "png": base64::engine::general_purpose::STANDARD.encode(png),
                }))
            })
            .collect();
        Ok(serde_json::Value::Array(list).to_string())
    }
}

#[cfg(test)]
mod tests;
