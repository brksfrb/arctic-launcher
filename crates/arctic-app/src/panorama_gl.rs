//! A bundled or captured panorama that spins like Minecraft's title screen: behind
//! the launcher (Settings → Background → Panorama) and as the preview on the Panoramas page.
//!
//! One OpenGL paint callback per area. The fragment shader casts each pixel's ray exactly like
//! `arctic_panorama::CubeMap::render` (vanilla `CubeMap.render`: 85° vertical field of view,
//! pitched 10° down, yaw = -spin) and samples the six faces, packed 3×2 into one texture. Faces are
//! decoded off the UI thread.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, PoisonError};

use eframe::egui::{self, Rect};
use eframe::egui_glow;
use eframe::glow::{self, HasContext};

use crate::glass;

/// Faces are scaled to at most this many pixels a side (captures are 1024): the atlas stays
/// 3072×2048, within every driver's texture limit.
const MAX_FACE: u32 = 1024;
/// Panoramas kept on the GPU at once (the background and a preview or two).
const KEEP: usize = 3;

/// The six faces packed into one RGBA image: faces 0-2 on the top row, 3-5 below.
struct Atlas {
    face: u32,
    rgba: Vec<u8>,
}

enum Load {
    Decoding,
    /// Decoded, waiting for its upload (the next frame that draws it).
    Ready(Arc<Atlas>),
    /// On the GPU; the pixels were let go. Dropped from the GPU later, it is decoded again.
    Uploaded,
    Failed,
}

#[derive(Clone, Debug, Eq, Hash, PartialEq)]
pub enum Source {
    Capture(PathBuf),
    Bundled,
    Aurora,
}

impl Source {
    pub fn capture(dir: &Path) -> Self {
        Self::Capture(arctic_panorama::cube::normalize_dir(dir))
    }

    pub fn background(settings: &arctic_core::settings::Settings) -> Option<Self> {
        use arctic_core::settings::Backdrop;
        if !settings.uses_panorama_background() {
            return None;
        }
        Some(match settings.backdrop {
            Backdrop::Aurora => Self::Aurora,
            _ => settings
                .panorama_background()
                .map_or(Self::Bundled, Self::capture),
        })
    }

    fn fallback(&self) -> Option<Self> {
        match self {
            Self::Capture(_) => Some(Self::Bundled),
            Self::Bundled => Some(Self::Aurora),
            Self::Aurora => None,
        }
    }

    fn available(self, failed: impl Fn(&Self) -> bool) -> Option<Self> {
        if failed(&self) {
            self.fallback()?.available(failed)
        } else {
            Some(self)
        }
    }

    pub fn available_source(self) -> Option<Self> {
        self.available(failed)
    }
}

static IMAGES: Mutex<Option<HashMap<Source, Load>>> = Mutex::new(None);
static GL: Mutex<Option<Result<Renderer, ()>>> = Mutex::new(None);

/// Keep the background visible while a capture is loading.
pub fn paint_background(
    ctx: &egui::Context,
    painter: &egui::Painter,
    rect: Rect,
    source: Source,
    spin: f32,
) -> bool {
    let Some(source) = source.available_source() else {
        return false;
    };
    if let Source::Capture(_) = source {
        if paint(ctx, painter, rect, source, spin) {
            return true;
        }
        return Source::Bundled
            .available_source()
            .is_some_and(|fallback| paint(ctx, painter, rect, fallback, spin));
    }
    paint(ctx, painter, rect, source, spin)
}

/// Paint the selected faces when ready and request a repaint when decoding finishes.
pub fn paint(
    ctx: &egui::Context,
    painter: &egui::Painter,
    rect: Rect,
    source: Source,
    spin: f32,
) -> bool {
    if !rect.is_positive() || renderer_failed() {
        return false;
    }
    let atlas = {
        let mut images = IMAGES.lock().unwrap_or_else(PoisonError::into_inner);
        let images = images.get_or_insert_with(HashMap::new);
        match images.get(&source) {
            Some(Load::Ready(atlas)) => Some(Arc::clone(atlas)),
            Some(Load::Uploaded) => None,
            Some(Load::Decoding | Load::Failed) => return false,
            None => {
                images.insert(source.clone(), Load::Decoding);
                decode(ctx.clone(), source);
                return false;
            }
        }
    };
    let aspect = rect.width() / rect.height();
    let ctx = ctx.clone();
    painter.add(egui::PaintCallback {
        rect,
        callback: Arc::new(egui_glow::CallbackFn::new(move |_info, painter| {
            let gl = painter.gl();
            let mut slot = GL.lock().unwrap_or_else(PoisonError::into_inner);
            let renderer = slot.get_or_insert_with(|| {
                unsafe { Renderer::new(gl) }.map_err(|e| {
                    log::warn!("panorama background unavailable: {e}");
                    ctx.request_repaint();
                })
            });
            if let Ok(r) = renderer
                && !unsafe { r.draw(gl, &source, atlas.as_deref(), aspect, spin) }
            {
                ctx.request_repaint();
            }
        })),
    });
    true
}

fn renderer_failed() -> bool {
    matches!(
        *GL.lock().unwrap_or_else(PoisonError::into_inner),
        Some(Err(()))
    )
}

/// Whether the source failed to load or render.
pub fn failed(source: &Source) -> bool {
    renderer_failed()
        || IMAGES
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .as_ref()
            .is_some_and(|m| matches!(m.get(source), Some(Load::Failed)))
}

/// The panorama's spin `seconds` in at `dps` degrees a second, wrapped to a turn.
pub fn spin_at(seconds: f64, dps: f64) -> f32 {
    // Dev builds: a fixed angle, to compare a screenshot with `arctic_panorama`'s own frame.
    if crate::devshot::enabled()
        && let Some(spin) = std::env::var("ARCTIC_DEVSHOT_PANORAMA_SPIN")
            .ok()
            .and_then(|v| v.parse::<f32>().ok())
    {
        return spin;
    }
    arctic_panorama::cube::spin_at(seconds, dps) as f32
}

/// Clear the cache entry so its faces can be read again.
fn forget(source: &Source) {
    if let Some(images) = IMAGES
        .lock()
        .unwrap_or_else(PoisonError::into_inner)
        .as_mut()
    {
        images.remove(source);
    }
}

fn decode(ctx: egui::Context, source: Source) {
    std::thread::spawn(move || {
        let result = atlas(&source);
        if let Err(e) = &result {
            log::warn!("panorama {source:?}: {e}");
        }
        let mut images = IMAGES.lock().unwrap_or_else(PoisonError::into_inner);
        images.get_or_insert_with(HashMap::new).insert(
            source,
            match result {
                Ok(a) => Load::Ready(Arc::new(a)),
                Err(_) => Load::Failed,
            },
        );
        ctx.request_repaint();
    });
}

macro_rules! faces {
    ($dir:literal) => {{
        macro_rules! face {
            ($i:literal) => {
                include_bytes!(concat!(
                    "../../../mod/core/src/main/resources/assets/arctic/panorama/",
                    $dir,
                    "panorama_",
                    $i,
                    ".png"
                ))
            };
        }
        [face!(0), face!(1), face!(2), face!(3), face!(4), face!(5)]
    }};
}
const BUNDLED_FACES: [&[u8]; 6] = faces!("");
const AURORA_FACES: [&[u8]; 6] = faces!("aurora/");

fn atlas(source: &Source) -> Result<Atlas, String> {
    let mut faces = Vec::with_capacity(6);
    for i in 0..6 {
        let img = match source {
            Source::Capture(dir) => {
                let path = dir.join(arctic_panorama::face_file(i));
                image::open(&path).map_err(|e| format!("{}: {e}", path.display()))?
            }
            Source::Bundled | Source::Aurora => {
                let bundled = if *source == Source::Aurora {
                    AURORA_FACES
                } else {
                    BUNDLED_FACES
                };
                image::load_from_memory(bundled[i]).map_err(|e| format!("face {i}: {e}"))?
            }
        };
        faces.push(img.to_rgba8());
    }
    let face = faces
        .iter()
        .map(|f| f.width().min(f.height()))
        .min()
        .unwrap_or(1)
        .clamp(1, MAX_FACE);
    let (w, h) = (face as usize * 3, face as usize * 2);
    let mut rgba = vec![0u8; w * h * 4];
    for (i, img) in faces.into_iter().enumerate() {
        let img = if img.width() == face && img.height() == face {
            img
        } else {
            image::imageops::resize(&img, face, face, image::imageops::FilterType::Triangle)
        };
        let (x0, y0) = ((i % 3) * face as usize, (i / 3) * face as usize);
        for (y, row) in img.as_raw().chunks_exact(face as usize * 4).enumerate() {
            let at = ((y0 + y) * w + x0) * 4;
            rgba[at..at + row.len()].copy_from_slice(row);
        }
    }
    Ok(Atlas { face, rgba })
}

/// Vanilla's camera for spin `spin` (degrees) as the matrix that turns a view ray into a cube
/// direction: `RotY(yaw)ᵀ · RotX(pitch)ᵀ` with pitch 10°, yaw = -spin (as `CubeMap::render`),
/// column-major for GL.
fn camera(spin: f32) -> [f32; 9] {
    let (sp, cp) = (arctic_panorama::VANILLA_PITCH as f32)
        .to_radians()
        .sin_cos();
    let (sy, cy) = (-spin).to_radians().sin_cos();
    // Row-major Rx = [[1,0,0],[0,c,-s],[0,s,c]], Ry = [[c,0,s],[0,1,0],[-s,0,c]].
    let rx_t = [[1.0, 0.0, 0.0], [0.0, cp, sp], [0.0, -sp, cp]];
    let ry_t = [[cy, 0.0, -sy], [0.0, 1.0, 0.0], [sy, 0.0, cy]];
    let mut m = [[0.0f32; 3]; 3];
    for (r, row) in m.iter_mut().enumerate() {
        for (c, v) in row.iter_mut().enumerate() {
            *v = (0..3).map(|k| ry_t[r][k] * rx_t[k][c]).sum();
        }
    }
    [
        m[0][0], m[1][0], m[2][0], m[0][1], m[1][1], m[2][1], m[0][2], m[1][2], m[2][2],
    ]
}

const FRAGMENT: &str = "
uniform sampler2D u_tex;
uniform mat3 u_camera;
uniform float u_aspect;
uniform float u_tan;
uniform float u_edge;
VARY_IN vec2 v_uv;
void main() {
    vec2 ndc = v_uv * 2.0 - 1.0;
    vec3 d = u_camera * vec3(ndc.x * u_tan * u_aspect, -ndc.y * u_tan, 1.0);
    vec3 a = abs(d);
    float face;
    vec2 uv;
    if (a.x >= a.y && a.x >= a.z) {
        vec3 p = d / a.x;
        if (d.x > 0.0) { face = 1.0; uv = vec2((1.0 - p.z) * 0.5, (p.y + 1.0) * 0.5); }
        else { face = 3.0; uv = vec2((p.z + 1.0) * 0.5, (p.y + 1.0) * 0.5); }
    } else if (a.y >= a.z) {
        vec3 p = d / a.y;
        if (d.y > 0.0) { face = 5.0; uv = vec2((p.x + 1.0) * 0.5, (1.0 - p.z) * 0.5); }
        else { face = 4.0; uv = vec2((p.x + 1.0) * 0.5, (p.z + 1.0) * 0.5); }
    } else {
        vec3 p = d / a.z;
        if (d.z > 0.0) { face = 0.0; uv = vec2((p.x + 1.0) * 0.5, (p.y + 1.0) * 0.5); }
        else { face = 2.0; uv = vec2((1.0 - p.x) * 0.5, (p.y + 1.0) * 0.5); }
    }
    // Stay half a texel inside the face so its neighbour in the atlas never bleeds in.
    uv = clamp(uv, vec2(u_edge), vec2(1.0 - u_edge));
    float row = floor(face / 3.0);
    vec2 st = vec2((face - row * 3.0 + uv.x) / 3.0, (row + uv.y) / 2.0);
    FRAG = vec4(TEX(u_tex, st).rgb, 1.0);
}";

struct Uploaded {
    texture: glow::Texture,
    face: u32,
    used: u64,
}

struct Renderer {
    program: glow::Program,
    quad: glow::Buffer,
    vao: glow::VertexArray,
    textures: HashMap<Source, Uploaded>,
    frame: u64,
    max_size: i32,
}

impl Renderer {
    unsafe fn new(gl: &glow::Context) -> Result<Self, String> {
        unsafe {
            let program = glass::program(gl, egui_glow::ShaderVersion::get(gl), FRAGMENT)?;
            let quad = gl.create_buffer()?;
            gl.bind_buffer(glow::ARRAY_BUFFER, Some(quad));
            let corners: [f32; 8] = [0.0, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
            gl.buffer_data_u8_slice(
                glow::ARRAY_BUFFER,
                glass::bytes(&corners),
                glow::STATIC_DRAW,
            );
            let vao = gl.create_vertex_array()?;
            gl.bind_vertex_array(Some(vao));
            if let Some(at) = gl.get_attrib_location(program, "pos") {
                gl.enable_vertex_attrib_array(at);
                gl.vertex_attrib_pointer_f32(at, 2, glow::FLOAT, false, 8, 0);
            }
            gl.bind_vertex_array(None);
            gl.bind_buffer(glow::ARRAY_BUFFER, None);
            Ok(Self {
                program,
                quad,
                vao,
                textures: HashMap::new(),
                frame: 0,
                max_size: gl.get_parameter_i32(glow::MAX_TEXTURE_SIZE),
            })
        }
    }

    /// The atlas texture for `source`, uploaded on first use; the least recently used ones beyond
    /// [`KEEP`] are dropped.
    unsafe fn texture(
        &mut self,
        gl: &glow::Context,
        source: &Source,
        atlas: Option<&Atlas>,
    ) -> Option<(glow::Texture, u32)> {
        unsafe {
            self.frame += 1;
            if let Some(t) = self.textures.get_mut(source) {
                t.used = self.frame;
                return Some((t.texture, t.face));
            }
            // Uploaded once but dropped since: read the faces again.
            let Some(atlas) = atlas else {
                forget(source);
                return None;
            };
            let (w, h) = (atlas.face as i32 * 3, atlas.face as i32 * 2);
            let texture = if w > self.max_size || h > self.max_size {
                log::warn!(
                    "panorama: {w}x{h} is over the GPU's {} limit",
                    self.max_size
                );
                None
            } else {
                gl.create_texture().ok()
            };
            let Some(texture) = texture.filter(|&texture| self.upload(gl, texture, atlas, w, h))
            else {
                if let Some(images) = IMAGES
                    .lock()
                    .unwrap_or_else(PoisonError::into_inner)
                    .as_mut()
                {
                    images.insert(source.clone(), Load::Failed);
                }
                return None;
            };
            while self.textures.len() >= KEEP {
                let Some(oldest) = self
                    .textures
                    .iter()
                    .min_by_key(|(_, t)| t.used)
                    .map(|(k, _)| k.clone())
                else {
                    break;
                };
                if let Some(t) = self.textures.remove(&oldest) {
                    gl.delete_texture(t.texture);
                    forget(&oldest);
                }
            }
            self.textures.insert(
                source.clone(),
                Uploaded {
                    texture,
                    face: atlas.face,
                    used: self.frame,
                },
            );
            // The GPU has the pixels now.
            if let Some(images) = IMAGES
                .lock()
                .unwrap_or_else(PoisonError::into_inner)
                .as_mut()
            {
                images.insert(source.clone(), Load::Uploaded);
            }
            Some((texture, atlas.face))
        }
    }

    unsafe fn upload(
        &self,
        gl: &glow::Context,
        texture: glow::Texture,
        atlas: &Atlas,
        w: i32,
        h: i32,
    ) -> bool {
        unsafe {
            // Clear prior errors so a failure elsewhere does not invalidate this texture.
            loop {
                match gl.get_error() {
                    glow::NO_ERROR => break,
                    glow::CONTEXT_LOST => {
                        gl.delete_texture(texture);
                        return false;
                    }
                    _ => {}
                }
            }
            gl.bind_texture(glow::TEXTURE_2D, Some(texture));
            gl.pixel_store_i32(glow::UNPACK_ALIGNMENT, 4);
            gl.tex_image_2d(
                glow::TEXTURE_2D,
                0,
                glow::RGBA8 as i32,
                w,
                h,
                0,
                glow::RGBA,
                glow::UNSIGNED_BYTE,
                glow::PixelUnpackData::Slice(Some(&atlas.rgba)),
            );
            for (p, v) in [
                (glow::TEXTURE_MIN_FILTER, glow::LINEAR),
                (glow::TEXTURE_MAG_FILTER, glow::LINEAR),
                (glow::TEXTURE_WRAP_S, glow::CLAMP_TO_EDGE),
                (glow::TEXTURE_WRAP_T, glow::CLAMP_TO_EDGE),
            ] {
                gl.tex_parameter_i32(glow::TEXTURE_2D, p, v as i32);
            }
            let error = gl.get_error();
            if error == glow::NO_ERROR {
                true
            } else {
                log::warn!("panorama: {w}x{h} atlas upload failed (GL error {error:#x})");
                gl.delete_texture(texture);
                false
            }
        }
    }

    /// Draw into the callback's viewport (egui sets it to the callback's rectangle and clip).
    unsafe fn draw(
        &mut self,
        gl: &glow::Context,
        source: &Source,
        atlas: Option<&Atlas>,
        aspect: f32,
        spin: f32,
    ) -> bool {
        unsafe {
            let Some((texture, face)) = self.texture(gl, source, atlas) else {
                return false;
            };
            gl.disable(glow::BLEND);
            gl.use_program(Some(self.program));
            gl.bind_vertex_array(Some(self.vao));
            gl.bind_buffer(glow::ARRAY_BUFFER, Some(self.quad));
            gl.active_texture(glow::TEXTURE0);
            gl.bind_texture(glow::TEXTURE_2D, Some(texture));
            glass::set_sampler(gl, self.program);
            glass::set_rect(gl, self.program, [-1.0, -1.0, 1.0, 1.0]);
            gl.uniform_matrix_3_f32_slice(
                gl.get_uniform_location(self.program, "u_camera").as_ref(),
                false,
                &camera(spin),
            );
            glass::set1(gl, self.program, "u_aspect", aspect);
            glass::set1(
                gl,
                self.program,
                "u_tan",
                (arctic_panorama::cube::FOV_Y as f32 / 2.0).tan(),
            );
            glass::set1(gl, self.program, "u_edge", 0.5 / face as f32);
            gl.draw_arrays(glow::TRIANGLE_STRIP, 0, 4);
            gl.bind_buffer(glow::ARRAY_BUFFER, None);
            gl.bind_vertex_array(None);
            true
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bundled_title_faces_decode_into_the_shared_atlas() {
        for (source, size) in [(Source::Bundled, 768), (Source::Aurora, 512)] {
            let atlas = atlas(&source).unwrap();
            assert_eq!(atlas.face, size);
            assert_eq!(atlas.rgba.len(), (size * size * 6 * 4) as usize);
        }
    }

    #[test]
    fn capture_loads_with_mixed_separators() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = tmp.path().join("captures").join("existing");
        std::fs::create_dir_all(&dir).unwrap();
        let mixed = tmp.path().join(r"captures\existing");
        let source = Source::capture(&mixed);
        assert!(atlas(&source).is_err());
        let image = image::RgbImage::from_pixel(2, 2, image::Rgb([10, 20, 30]));
        for i in 0..6 {
            image.save(dir.join(arctic_panorama::face_file(i))).unwrap();
        }
        let atlas = atlas(&source).unwrap();
        assert_eq!(atlas.face, 2);
        assert_eq!(&atlas.rgba[..4], &[10, 20, 30, 255]);
    }

    #[test]
    fn background_falls_back_through_the_bundled_faces() {
        let capture = Source::capture(Path::new("capture"));
        assert_eq!(capture.clone().available(|_| false), Some(capture.clone()));
        assert_eq!(
            capture.clone().available(|source| *source == capture),
            Some(Source::Bundled)
        );
        assert_eq!(
            capture
                .clone()
                .available(|source| *source != Source::Aurora),
            Some(Source::Aurora)
        );
        assert_eq!(Source::Bundled.available(|_| true), None);
        assert_eq!(Source::Aurora.available(|_| true), None);
    }

    /// The shader's camera matrix is the CPU renderer's `RotYᵀ·RotXᵀ`: the centre ray of a frame
    /// lands on the same face as `CubeMap::render` says.
    #[test]
    fn camera_matches_the_cpu_renderer() {
        let apply = |m: &[f32; 9], v: [f32; 3]| {
            [
                m[0] * v[0] + m[3] * v[1] + m[6] * v[2],
                m[1] * v[0] + m[4] * v[1] + m[7] * v[2],
                m[2] * v[0] + m[5] * v[1] + m[8] * v[2],
            ]
        };
        for spin in [0.0f32, 37.0, 90.0, 180.0, 271.0] {
            let d = apply(&camera(spin), [0.0, 0.0, 1.0]);
            let (face, _, _) = arctic_panorama::cube::cast(
                [0.0; 3],
                [f64::from(d[0]), f64::from(d[1]), f64::from(d[2])],
            );
            let solid = |c: u8| arctic_panorama::Face {
                w: 2,
                h: 2,
                rgb: vec![c; 12],
            };
            let cube = arctic_panorama::CubeMap {
                faces: std::array::from_fn(|i| solid(i as u8 * 40)),
            };
            let frame = cube.render_spin(65, 65, f64::from(spin), false);
            assert_eq!(frame[(32 * 65 + 32) * 3], face as u8 * 40, "spin {spin}");
        }
    }
}
