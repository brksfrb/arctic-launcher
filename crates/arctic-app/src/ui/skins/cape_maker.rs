//! Interactive cape maker: pick any PNG, JPEG, WebP, or GIF, crop the
//! region you want (on a 10:16 cape back or full 2:1 layout), choose HD
//! resolution up to 1024×512, preview live (including animated GIF frames),
//! and export a valid Arctic cape PNG strip.

use std::collections::HashMap;
use std::io::Cursor;
use std::sync::Arc;

use arctic_core::cosmetics::{
    self, CAPE_FRAME_SECS, MAX_CAPE_FRAMES, MAX_CAPE_STRIP_HEIGHT, MAX_CAPE_WIDTH,
};
use arctic_core::skins::gif_cape::{self, MAX_CAPE_BYTES};
use eframe::egui::{
    self, Color32, ColorImage, CornerRadius, Rect, RichText, Sense, Stroke, TextureHandle,
    TextureOptions, pos2, vec2,
};
use image::imageops::FilterType;

use crate::app::ArcticApp;
use crate::tasks::Event;
use crate::toasts::Kind;
use crate::{t, tf, widgets};

const RESOLUTIONS: [u32; 5] = [64, 128, 256, 512, 1024];

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum CapeCropMode {
    /// Crop a 10:16 image directly onto the visible back of the cape (and fill edges cleanly).
    #[default]
    BackArtwork,
    /// Crop a 2:1 image to fill the entire unfolded Minecraft cape texture.
    FullSheet,
}

impl CapeCropMode {
    fn aspect(self) -> f32 {
        match self {
            Self::BackArtwork => 10.0 / 16.0,
            Self::FullSheet => 2.0,
        }
    }
}

/// Longest side of a preview frame (further limited by the GPU's largest texture).
pub const MAX_PREVIEW_SIDE: usize = 2048;
/// Most pixels of preview frames in all (the GPU keeps a copy of each).
const MAX_PREVIEW_PIXELS: u64 = 24 * 1024 * 1024;

/// Decoded RGBA source frames ready for cropping, and smaller copies for the GPU preview.
/// Never cloned: it is shared as an `Arc` between the dialog and the export job.
#[derive(Debug)]
pub struct CapeMakerSource {
    pub width: u32,
    pub height: u32,
    /// Timeline tick indices (1 entry for static images; up to 32 at 8 fps for GIFs).
    pub timeline: Vec<usize>,
    /// Unique RGBA8 frames (`width * height * 4` bytes each); the crop and export read these.
    pub frames: Vec<Vec<u8>>,
    pub is_gif: bool,
    /// The same frames shrunk to fit the GPU (made off the UI thread); the dialog shows these.
    pub preview: Vec<Arc<ColorImage>>,
}

#[derive(Debug, Clone)]
pub struct CapeCropSpec {
    pub cx: f32,
    pub cy: f32,
    pub zoom: f32,
    pub mode: CapeCropMode,
    pub target_width: u32,
    pub crisp: bool,
}

impl Default for CapeCropSpec {
    fn default() -> Self {
        Self {
            cx: 0.5,
            cy: 0.5,
            zoom: 1.0,
            mode: CapeCropMode::BackArtwork,
            target_width: 512,
            crisp: false,
        }
    }
}

impl CapeCropSpec {
    /// Clamp `zoom` and `(cx, cy)` so the crop rectangle always fits inside `[0, 1]²`.
    pub fn clamp(&mut self, src_w: u32, src_h: u32) {
        self.zoom = self.zoom.clamp(1.0, 8.0);
        let (hw, hh) = half_extents(src_w, src_h, self.mode.aspect(), self.zoom);
        self.cx = self.cx.clamp(hw, 1.0 - hw);
        self.cy = self.cy.clamp(hh, 1.0 - hh);
    }

    /// Normalized `[u0, v0, u1, v1]` crop rectangle inside the source image.
    pub fn norm_rect(&self, src_w: u32, src_h: u32) -> (f32, f32, f32, f32) {
        let zoom = self.zoom.clamp(1.0, 8.0);
        let (hw, hh) = half_extents(src_w, src_h, self.mode.aspect(), zoom);
        let cx = self.cx.clamp(hw, 1.0 - hw);
        let cy = self.cy.clamp(hh, 1.0 - hh);
        (
            (cx - hw).max(0.0),
            (cy - hh).max(0.0),
            (cx + hw).min(1.0),
            (cy + hh).min(1.0),
        )
    }

    /// Integer pixel region `[x, y, w, h]` clipped safely to source bounds.
    pub fn pixel_rect(&self, src_w: u32, src_h: u32) -> (u32, u32, u32, u32) {
        let (u0, v0, u1, v1) = self.norm_rect(src_w, src_h);
        let x = ((u0 * src_w as f32).round() as u32).min(src_w.saturating_sub(1));
        let y = ((v0 * src_h as f32).round() as u32).min(src_h.saturating_sub(1));
        let w = (((u1 - u0) * src_w as f32).round() as u32)
            .max(1)
            .min(src_w - x);
        let h = (((v1 - v0) * src_h as f32).round() as u32)
            .max(1)
            .min(src_h - y);
        (x, y, w, h)
    }
}

fn half_extents(src_w: u32, src_h: u32, aspect: f32, zoom: f32) -> (f32, f32) {
    let sw = src_w.max(1) as f32;
    let sh = src_h.max(1) as f32;
    let (max_w, max_h) = if sw / sh > aspect {
        (sh * aspect, sh)
    } else {
        (sw, sw / aspect)
    };
    let hw = (max_w / (2.0 * zoom * sw)).clamp(0.001, 0.5);
    let hh = (max_h / (2.0 * zoom * sh)).clamp(0.001, 0.5);
    (hw, hh)
}

pub struct CapeMakerState {
    pub source: Arc<CapeMakerSource>,
    pub spec: CapeCropSpec,
    pub building: bool,
    textures: Vec<TextureHandle>,
    opened_at: f64,
}

impl CapeMakerState {
    pub fn new(source: CapeMakerSource, now: f64) -> Self {
        let source = Arc::new(source);
        let crisp = source.width <= 128 && source.height <= 128;
        let default_w = if source.is_gif { 256 } else { 512 };
        let spec = CapeCropSpec {
            target_width: default_w,
            crisp,
            ..Default::default()
        };
        Self {
            source,
            spec,
            building: false,
            textures: Vec::new(),
            opened_at: now,
        }
    }

    fn current_tick(&self, now: f64) -> usize {
        if self.source.timeline.len() <= 1 || cosmetics::reduce_cape_motion() {
            0
        } else {
            let elapsed = (now - self.opened_at).max(0.0);
            ((elapsed / CAPE_FRAME_SECS) as usize) % self.source.timeline.len()
        }
    }

    fn texture_for_tick(&mut self, ctx: &egui::Context, tick: usize) -> Option<egui::TextureId> {
        let filter = if self.spec.crisp {
            TextureOptions::NEAREST
        } else {
            TextureOptions::LINEAR
        };
        if self.textures.is_empty() {
            // The shared, already shrunk frames: nothing is converted or copied here.
            for (i, frame) in self.source.preview.iter().enumerate() {
                self.textures.push(ctx.load_texture(
                    format!("cape_maker_src_{i}"),
                    Arc::clone(frame),
                    filter,
                ));
            }
        }
        let frame_idx = *self.source.timeline.get(tick).unwrap_or(&0);
        self.textures.get(frame_idx).map(TextureHandle::id)
    }

    fn reload_textures_filter(&mut self, ctx: &egui::Context) {
        self.textures.clear();
        let _ = self.texture_for_tick(ctx, 0);
    }
}

/// The size preview frames are made at: the source's, shrunk (same aspect) to fit the GPU's
/// largest texture (`max_side`, never more than [`MAX_PREVIEW_SIDE`]) and the preview pixel budget.
pub fn preview_size(w: u32, h: u32, frames: usize, max_side: usize) -> (u32, u32) {
    let side = max_side.clamp(1, MAX_PREVIEW_SIDE) as f64;
    let (wf, hf) = (f64::from(w.max(1)), f64::from(h.max(1)));
    let by_side = side / wf.max(hf);
    let by_total = (MAX_PREVIEW_PIXELS as f64 / (wf * hf * frames.max(1) as f64)).sqrt();
    let scale = by_side.min(by_total).min(1.0);
    if scale >= 1.0 {
        return (w.max(1), h.max(1));
    }
    (
        ((wf * scale).floor() as u32).max(1),
        ((hf * scale).floor() as u32).max(1),
    )
}

/// Preview images for `frames` (each `width`×`height` RGBA), at most `max_side` on a side.
fn make_preview(
    width: u32,
    height: u32,
    frames: &[Vec<u8>],
    max_side: usize,
) -> Result<Vec<Arc<ColorImage>>, String> {
    let bad = || t!("skins.could_not_decode_image").to_owned();
    let (pw, ph) = preview_size(width, height, frames.len(), max_side);
    frames
        .iter()
        .map(|raw| {
            if (pw, ph) == (width, height) {
                return Ok(Arc::new(ColorImage::from_rgba_unmultiplied(
                    [pw as usize, ph as usize],
                    raw,
                )));
            }
            let view = image::ImageBuffer::<image::Rgba<u8>, &[u8]>::from_raw(
                width,
                height,
                raw.as_slice(),
            )
            .ok_or_else(bad)?;
            let small = image::imageops::resize(&view, pw, ph, FilterType::Triangle);
            Ok(Arc::new(ColorImage::from_rgba_unmultiplied(
                [pw as usize, ph as usize],
                small.as_raw(),
            )))
        })
        .collect()
}

/// Decode any PNG, JPEG, WebP, or GIF image into RGBA frames for the cape maker. Meant for a
/// background thread: `max_side` is the GPU's largest texture side, the preview is made to fit it.
pub fn decode_cape_source(bytes: &[u8], max_side: usize) -> Result<CapeMakerSource, String> {
    if gif_cape::is_gif(bytes) {
        let gif = gif_cape::decode_frames(bytes)?;
        let preview = make_preview(gif.width, gif.height, &gif.frames, max_side)?;
        return Ok(CapeMakerSource {
            width: gif.width,
            height: gif.height,
            timeline: gif.timeline,
            frames: gif.frames,
            is_gif: true,
            preview,
        });
    }
    if bytes.len() > gif_cape::MAX_CROP_SOURCE_BYTES {
        return Err(t!("skins.cape_source_too_large").to_owned());
    }
    let mut reader = image::ImageReader::new(Cursor::new(bytes))
        .with_guessed_format()
        .map_err(|_| t!("skins.could_not_decode_image").to_owned())?;
    let mut limits = image::Limits::default();
    limits.max_image_width = Some(8192);
    limits.max_image_height = Some(8192);
    limits.max_alloc = Some(128 * 1024 * 1024);
    reader.limits(limits);
    let img = reader
        .decode()
        .map_err(|_| t!("skins.could_not_decode_image").to_owned())?
        .to_rgba8();
    let (width, height) = img.dimensions();
    if width == 0 || height == 0 {
        return Err(t!("skins.could_not_decode_image").to_owned());
    }
    let frames = vec![img.into_raw()];
    let preview = make_preview(width, height, &frames, max_side)?;
    Ok(CapeMakerSource {
        width,
        height,
        timeline: vec![0],
        frames,
        is_gif: false,
        preview,
    })
}

/// Crop and encode `source` according to `spec` into a valid Arctic cape PNG strip (<= 2 MiB).
pub fn build_cape_png(source: &CapeMakerSource, spec: &CapeCropSpec) -> Result<Vec<u8>, String> {
    let (cx, cy, cw, ch) = spec.pixel_rect(source.width, source.height);
    let mut width = spec
        .target_width
        .clamp(64, MAX_CAPE_WIDTH)
        .next_power_of_two()
        .min(MAX_CAPE_WIDTH);
    let filter = if spec.crisp {
        FilterType::Nearest
    } else {
        FilterType::Lanczos3
    };
    loop {
        let fh = width / 2;
        let max_frames = MAX_CAPE_FRAMES.min(MAX_CAPE_STRIP_HEIGHT / fh) as usize;
        let picks = sample_timeline(&source.timeline, max_frames.max(1));
        let mut rendered: HashMap<usize, Vec<u8>> = HashMap::new();
        let mut strip = Vec::with_capacity(picks.len() * (width * fh * 4) as usize);
        for &idx in &picks {
            let frame_buf = if let Some(existing) = rendered.get(&idx) {
                existing
            } else {
                let raw = source
                    .frames
                    .get(idx)
                    .ok_or_else(|| t!("skins.could_not_decode_image").to_owned())?;
                // Cropped straight from the shared frame: no copy of the whole source.
                let cropped = crop_rgba(raw, source.width, source.height, (cx, cy, cw, ch))
                    .ok_or_else(|| t!("skins.could_not_decode_image").to_owned())?;
                let cape_frame = render_cape_frame(&cropped, width, spec.mode, filter);
                rendered.insert(idx, cape_frame);
                &rendered[&idx]
            };
            strip.extend_from_slice(frame_buf);
        }
        let png = encode_png(width, fh * picks.len() as u32, &strip)?;
        if png.len() <= MAX_CAPE_BYTES {
            debug_assert!(cosmetics::is_cape_png(&png));
            return Ok(png);
        }
        if width <= 64 {
            return Err(t!("skins.cape_file_too_large").to_owned());
        }
        width /= 2;
    }
}

/// The `[x, y, w, h]` region of an RGBA frame as its own image (only that region is copied).
fn crop_rgba(
    raw: &[u8],
    width: u32,
    height: u32,
    (x, y, w, h): (u32, u32, u32, u32),
) -> Option<image::RgbaImage> {
    if raw.len() != width as usize * height as usize * 4 || x + w > width || y + h > height {
        return None;
    }
    let mut out = Vec::with_capacity(w as usize * h as usize * 4);
    for row in y..y + h {
        let start = (row as usize * width as usize + x as usize) * 4;
        out.extend_from_slice(&raw[start..start + w as usize * 4]);
    }
    image::RgbaImage::from_raw(w, h, out)
}

fn sample_timeline(timeline: &[usize], max_frames: usize) -> Vec<usize> {
    if timeline.is_empty() {
        return vec![0];
    }
    if timeline.len() <= max_frames {
        return timeline.to_vec();
    }
    (0..max_frames)
        .map(|i| timeline[i * timeline.len() / max_frames])
        .collect()
}

fn render_cape_frame(
    cropped: &image::RgbaImage,
    width: u32,
    mode: CapeCropMode,
    filter: FilterType,
) -> Vec<u8> {
    let height = width / 2;
    match mode {
        CapeCropMode::FullSheet => {
            image::imageops::resize(cropped, width, height, filter).into_raw()
        }
        CapeCropMode::BackArtwork => {
            let scale = width / 64;
            let face_w = 10 * scale;
            let face_h = 16 * scale;
            let back = image::imageops::resize(cropped, face_w, face_h, filter);
            let mut canvas = vec![0u8; (width * height * 4) as usize];
            let put = |buf: &mut [u8], x: u32, y: u32, rgba: [u8; 4]| {
                if x < width && y < height {
                    let o = ((y * width + x) * 4) as usize;
                    buf[o..o + 4].copy_from_slice(&rgba);
                }
            };
            let shade = |p: image::Rgba<u8>, factor: f32| -> [u8; 4] {
                [
                    (f32::from(p[0]) * factor).round().clamp(0.0, 255.0) as u8,
                    (f32::from(p[1]) * factor).round().clamp(0.0, 255.0) as u8,
                    (f32::from(p[2]) * factor).round().clamp(0.0, 255.0) as u8,
                    p[3],
                ]
            };
            // Back face (1..11, 1..17) and darker mirrored inside face (12..22, 1..17).
            for y in 0..face_h {
                for x in 0..face_w {
                    let p = *back.get_pixel(x, y);
                    put(&mut canvas, scale + x, scale + y, p.0);
                    let mx = face_w - 1 - x;
                    put(&mut canvas, 12 * scale + mx, scale + y, shade(p, 0.72));
                }
            }
            // Left (0..1, 1..17) and right (11..12, 1..17) edges.
            for y in 0..face_h {
                let left = shade(*back.get_pixel(0, y), 0.85);
                let right = shade(*back.get_pixel(face_w - 1, y), 0.85);
                for dx in 0..scale {
                    put(&mut canvas, dx, scale + y, left);
                    put(&mut canvas, 11 * scale + dx, scale + y, right);
                }
            }
            // Top (1..11, 0..1) and bottom (11..21, 0..1) edges.
            for x in 0..face_w {
                let top = shade(*back.get_pixel(x, 0), 0.85);
                let bottom = shade(*back.get_pixel(x, face_h - 1), 0.85);
                for dy in 0..scale {
                    put(&mut canvas, scale + x, dy, top);
                    put(&mut canvas, 11 * scale + x, dy, bottom);
                }
            }
            canvas
        }
    }
}

fn encode_png(w: u32, h: u32, rgba: &[u8]) -> Result<Vec<u8>, String> {
    use image::ImageEncoder;
    let mut out = Vec::new();
    image::codecs::png::PngEncoder::new_with_quality(
        &mut out,
        image::codecs::png::CompressionType::Best,
        image::codecs::png::FilterType::Adaptive,
    )
    .write_image(rgba, w, h, image::ExtendedColorType::Rgba8)
    .map_err(|e| e.to_string())?;
    Ok(out)
}

impl ArcticApp {
    /// Interactive modal to crop any image or GIF into a custom HD/animated cape.
    pub(crate) fn cape_maker_dialog(&mut self, ctx: &egui::Context) {
        let Some(mut state) = self.skins.cape_maker.take() else {
            return;
        };
        let p = self.palette();
        let now = ctx.input(|i| i.time);
        let tick = state.current_tick(now);
        let prev_crisp = state.spec.crisp;
        let tex_id = state.texture_for_tick(ctx, tick);
        if state.source.timeline.len() > 1 && !cosmetics::reduce_cape_motion() {
            ctx.request_repaint_after(std::time::Duration::from_secs_f64(CAPE_FRAME_SECS));
        }

        let mut build = false;
        let mut cancel = false;
        let modal = egui::Modal::new(egui::Id::new("cape_maker_modal"))
            .frame(crate::ui::dialogs::dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(660.0);
                ui.label(
                    RichText::new(t!("skins.make_your_cape"))
                        .size(20.0)
                        .strong(),
                );
                ui.label(
                    RichText::new(t!("skins.drag_to_position_scroll_or_zoom_to_crop"))
                        .color(p.muted),
                );
                ui.add_space(12.0);
                let building = state.building;
                ui.horizontal_top(|ui| {
                    // Left: interactive source crop canvas.
                    let canvas_size = vec2(380.0, 320.0);
                    let (outer, _) = ui.allocate_exact_size(canvas_size, Sense::hover());
                    ui.painter().rect_filled(outer, CornerRadius::same(8), p.bg);
                    if let Some(id) = tex_id {
                        let aspect_src = (state.source.width as f32) / (state.source.height as f32);
                        let (iw, ih) = if canvas_size.x / canvas_size.y > aspect_src {
                            (canvas_size.y * aspect_src, canvas_size.y)
                        } else {
                            (canvas_size.x, canvas_size.x / aspect_src)
                        };
                        let img_rect = Rect::from_center_size(outer.center(), vec2(iw, ih));
                        let full_uv = Rect::from_min_max(pos2(0.0, 0.0), pos2(1.0, 1.0));
                        ui.painter().image(id, img_rect, full_uv, Color32::WHITE);

                        let (u0, v0, u1, v1) = state
                            .spec
                            .norm_rect(state.source.width, state.source.height);
                        let crop_rect = Rect::from_min_max(
                            pos2(
                                egui::lerp(img_rect.left()..=img_rect.right(), u0),
                                egui::lerp(img_rect.top()..=img_rect.bottom(), v0),
                            ),
                            pos2(
                                egui::lerp(img_rect.left()..=img_rect.right(), u1),
                                egui::lerp(img_rect.top()..=img_rect.bottom(), v1),
                            ),
                        );

                        // Dark scrim around the selected crop area.
                        let scrim = Color32::from_black_alpha(150);
                        ui.painter().rect_filled(
                            Rect::from_min_max(
                                img_rect.left_top(),
                                pos2(img_rect.right(), crop_rect.top()),
                            ),
                            CornerRadius::ZERO,
                            scrim,
                        );
                        ui.painter().rect_filled(
                            Rect::from_min_max(
                                pos2(img_rect.left(), crop_rect.bottom()),
                                img_rect.right_bottom(),
                            ),
                            CornerRadius::ZERO,
                            scrim,
                        );
                        ui.painter().rect_filled(
                            Rect::from_min_max(
                                pos2(img_rect.left(), crop_rect.top()),
                                pos2(crop_rect.left(), crop_rect.bottom()),
                            ),
                            CornerRadius::ZERO,
                            scrim,
                        );
                        ui.painter().rect_filled(
                            Rect::from_min_max(
                                pos2(crop_rect.right(), crop_rect.top()),
                                pos2(img_rect.right(), crop_rect.bottom()),
                            ),
                            CornerRadius::ZERO,
                            scrim,
                        );
                        ui.painter().rect_stroke(
                            crop_rect,
                            CornerRadius::same(2),
                            Stroke::new(2.0, p.accent),
                            egui::StrokeKind::Outside,
                        );

                        let drag_resp = ui
                            .interact(
                                img_rect,
                                egui::Id::new("cape_maker_crop_drag"),
                                Sense::drag(),
                            )
                            .on_hover_cursor(egui::CursorIcon::Grab);
                        if !building {
                            if drag_resp.dragged() {
                                let d = drag_resp.drag_delta();
                                state.spec.cx += d.x / img_rect.width().max(1.0);
                                state.spec.cy += d.y / img_rect.height().max(1.0);
                                state.spec.clamp(state.source.width, state.source.height);
                            }
                            if drag_resp.hovered() {
                                let scroll = ui.input(|i| i.smooth_scroll_delta.y);
                                if scroll.abs() > 0.1 {
                                    state.spec.zoom *= 1.0 + scroll * 0.0025;
                                    state.spec.clamp(state.source.width, state.source.height);
                                }
                            }
                        }
                    }

                    ui.add_space(16.0);

                    // Right: live cape back preview + options.
                    ui.vertical(|ui| {
                        ui.label(RichText::new(t!("skins.cape_preview")).strong());
                        ui.add_space(6.0);
                        let card_rect =
                            ui.allocate_exact_size(vec2(140.0, 224.0), Sense::hover()).0;
                        ui.painter().rect_filled(
                            card_rect.translate(vec2(4.0, 5.0)),
                            CornerRadius::same(4),
                            Color32::from_black_alpha(70),
                        );
                        if let Some(id) = tex_id {
                            let (u0, v0, u1, v1) = state
                                .spec
                                .norm_rect(state.source.width, state.source.height);
                            let uv = match state.spec.mode {
                                CapeCropMode::BackArtwork => {
                                    Rect::from_min_max(pos2(u0, v0), pos2(u1, v1))
                                }
                                CapeCropMode::FullSheet => {
                                    let uw = u1 - u0;
                                    let vh = v1 - v0;
                                    Rect::from_min_max(
                                        pos2(u0 + uw * (1.0 / 64.0), v0 + vh * (1.0 / 32.0)),
                                        pos2(u0 + uw * (11.0 / 64.0), v0 + vh * (17.0 / 32.0)),
                                    )
                                }
                            };
                            ui.painter().image(id, card_rect, uv, Color32::WHITE);
                        }
                        let (_, _, cw, ch) = state
                            .spec
                            .pixel_rect(state.source.width, state.source.height);
                        ui.add_space(6.0);
                        ui.label(
                            RichText::new(tf!("skins.cape_crop_pixels", w = cw, h = ch))
                                .small()
                                .color(p.muted),
                        );
                    });
                });

                ui.add_space(12.0);
                ui.add_enabled_ui(!building, |ui| {
                    ui.horizontal_wrapped(|ui| {
                        ui.label(RichText::new(t!("skins.zoom")).color(p.muted));
                        if ui
                            .add(
                                egui::Slider::new(&mut state.spec.zoom, 1.0..=8.0)
                                    .logarithmic(true)
                                    .show_value(false),
                            )
                            .changed()
                        {
                            state.spec.clamp(state.source.width, state.source.height);
                        }
                        if ui.button(t!("skins.reset")).clicked() {
                            state.spec.cx = 0.5;
                            state.spec.cy = 0.5;
                            state.spec.zoom = 1.0;
                        }
                        ui.separator();
                        ui.label(RichText::new(t!("skins.cape_layout")).color(p.muted));
                        if ui
                            .selectable_value(
                                &mut state.spec.mode,
                                CapeCropMode::BackArtwork,
                                t!("skins.cape_layout_back"),
                            )
                            .changed()
                            | ui.selectable_value(
                                &mut state.spec.mode,
                                CapeCropMode::FullSheet,
                                t!("skins.cape_layout_full"),
                            )
                            .changed()
                        {
                            state.spec.clamp(state.source.width, state.source.height);
                        }
                    });

                    ui.add_space(6.0);
                    ui.horizontal_wrapped(|ui| {
                        ui.label(RichText::new(t!("skins.cape_resolution")).color(p.muted));
                        for w in RESOLUTIONS {
                            let label = format!("{w}×{}", w / 2);
                            ui.selectable_value(&mut state.spec.target_width, w, label);
                        }
                        ui.separator();
                        ui.checkbox(&mut state.spec.crisp, t!("skins.cape_crisp_pixels"));
                    });
                });

                if state.spec.crisp != prev_crisp {
                    state.reload_textures_filter(ctx);
                }

                ui.add_space(12.0);
                widgets::row(ui, |ui| {
                    if ui
                        .add_enabled_ui(!building, |ui| {
                            widgets::button(ui, p, None, t!("skins.cancel"), false)
                        })
                        .inner
                        .clicked()
                    {
                        cancel = true;
                    }
                    if building {
                        ui.spinner();
                    }
                    if ui
                        .add_enabled_ui(!building, |ui| {
                            widgets::button(ui, p, None, t!("skins.use_this_cape"), true)
                        })
                        .inner
                        .clicked()
                    {
                        build = true;
                    }
                });
            });

        if (cancel || modal.should_close()) && !state.building {
            return;
        }
        if build && !state.building {
            state.building = true;
            self.tasks
                .build_custom_cape(Arc::clone(&state.source), state.spec.clone());
        }
        self.skins.cape_maker = Some(state);
    }

    pub(super) fn on_cape_maker_event(&mut self, event: Event) {
        match event {
            Event::CapeMakerFile(Ok(Some(source))) => {
                let now = self.skins.cape_gallery.now_or_zero();
                self.skins.cape_maker = Some(CapeMakerState::new(source, now));
            }
            Event::CapeMakerFile(Ok(None)) => {}
            Event::CapeMakerFile(Err(e)) => {
                self.toasts
                    .push(Kind::Error, t!("skins.could_not_read_file"), e);
            }
            Event::CapeMakerBuilt(Ok(png)) => {
                self.skins.cape_maker = None;
                self.wear_cape_image(png);
            }
            Event::CapeMakerBuilt(Err(e)) => {
                if let Some(state) = &mut self.skins.cape_maker {
                    state.building = false;
                }
                self.toasts
                    .push(Kind::Error, t!("skins.could_not_make_cape"), e);
            }
            _ => {}
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn norm_rect_keeps_exact_aspect_and_bounds() {
        let mut spec = CapeCropSpec {
            cx: 0.99,
            cy: 0.01,
            zoom: 1.5,
            mode: CapeCropMode::BackArtwork,
            ..Default::default()
        };
        spec.clamp(1920, 1080);
        let (x, y, w, h) = spec.pixel_rect(1920, 1080);
        assert!(x + w <= 1920);
        assert!(y + h <= 1080);
        let aspect = w as f32 / h as f32;
        assert!((aspect - 10.0 / 16.0).abs() < 0.02, "aspect was {aspect}");

        spec.mode = CapeCropMode::FullSheet;
        spec.clamp(800, 800);
        let (_, _, fw, fh) = spec.pixel_rect(800, 800);
        assert!(((fw as f32 / fh as f32) - 2.0).abs() < 0.05);
    }

    #[test]
    fn build_cape_png_creates_valid_hd_and_standard_capes() {
        let img = image::RgbaImage::from_fn(200, 300, |x, y| {
            image::Rgba([(x % 255) as u8, (y % 255) as u8, 220, 255])
        });
        let source = CapeMakerSource {
            width: 200,
            height: 300,
            timeline: vec![0],
            frames: vec![img.into_raw()],
            is_gif: false,
            preview: Vec::new(),
        };
        for target_width in [64, 512] {
            let spec = CapeCropSpec {
                target_width,
                ..Default::default()
            };
            let png = build_cape_png(&source, &spec).unwrap();
            assert!(cosmetics::is_cape_png(&png));
            let (w, h) = cosmetics::png_size(&png).unwrap();
            assert_eq!((w, h), (target_width, target_width / 2));
            let decoded = image::load_from_memory(&png).unwrap().to_rgba8();
            let scale = target_width / 64;
            // Inside the back face and 1px border must be opaque, not blank.
            assert_eq!(decoded.get_pixel(scale, scale)[3], 255);
            assert_eq!(decoded.get_pixel(0, scale)[3], 255);
            assert_eq!(decoded.get_pixel(12 * scale, scale)[3], 255);
        }
    }

    #[test]
    fn preview_fits_the_gpu_and_the_pixel_budget() {
        // Small sources are kept as they are.
        assert_eq!(preview_size(640, 480, 1, 4096), (640, 480));
        // A big photo shrinks to the texture limit, aspect kept (never below 1 px).
        assert_eq!(preview_size(8192, 4096, 1, 4096), (2048, 1024));
        assert_eq!(preview_size(8192, 4096, 1, 1024), (1024, 512));
        assert_eq!(preview_size(10, 4000, 1, 2048), (5, 2048));
        // Many frames stay within the total.
        for (w, h, n, max) in [(2048, 2048, 32, 16384), (4096, 2048, 15, 8192)] {
            let (pw, ph) = preview_size(w, h, n, max);
            assert!(pw.max(ph) as usize <= MAX_PREVIEW_SIDE);
            assert!(u64::from(pw) * u64::from(ph) * n as u64 <= MAX_PREVIEW_PIXELS);
        }
    }

    #[test]
    fn a_large_still_gets_a_small_preview_but_keeps_full_size_frames() {
        let img = image::RgbaImage::from_pixel(3000, 1500, image::Rgba([10, 20, 30, 255]));
        let mut png = Vec::new();
        img.write_to(&mut Cursor::new(&mut png), image::ImageFormat::Png)
            .unwrap();
        let source = decode_cape_source(&png, 1024).unwrap();
        assert_eq!((source.width, source.height), (3000, 1500));
        assert_eq!(source.frames[0].len(), 3000 * 1500 * 4);
        let preview = &source.preview[0];
        assert_eq!(preview.size, [1024, 512]);
        assert!(preview.size.iter().all(|&s| s <= 1024));
        // The export still reads the full-size frame.
        let out = build_cape_png(&source, &CapeCropSpec::default()).unwrap();
        assert!(cosmetics::is_cape_png(&out));
    }

    #[test]
    fn big_gif_frames_and_previews_stay_under_the_caps() {
        let mut gif_bytes = Vec::new();
        {
            let mut enc = image::codecs::gif::GifEncoder::new(&mut gif_bytes);
            let frames = (0..10u8).map(|i| {
                let img =
                    image::RgbaImage::from_pixel(3000, 3000, image::Rgba([i * 20, 40, 9, 255]));
                image::Frame::from_parts(img, 0, 0, image::Delay::from_numer_denom_ms(125, 1))
            });
            enc.encode_frames(frames).unwrap();
        }
        let source = decode_cape_source(&gif_bytes, 1024).unwrap();
        let stored: usize = source.frames.iter().map(Vec::len).sum();
        assert!(
            stored as u64 <= gif_cape::MAX_CROP_TOTAL_PIXELS * 4,
            "{stored}"
        );
        assert!(source.width.max(source.height) <= gif_cape::MAX_CROP_FRAME_SIDE);
        assert_eq!(source.preview.len(), source.frames.len());
        assert!(
            source
                .preview
                .iter()
                .all(|p| p.size[0].max(p.size[1]) <= 1024)
        );
        let png = build_cape_png(&source, &CapeCropSpec::default()).unwrap();
        assert!(cosmetics::is_cape_png(&png));
    }

    #[test]
    fn arbitrary_square_gif_crops_into_valid_animated_cape_strip() {
        // Encode a 100x100 square 2-frame animated GIF (not 2:1!)
        let mut gif_bytes = Vec::new();
        {
            let mut enc = image::codecs::gif::GifEncoder::new(&mut gif_bytes);
            let frames = [(255u8, 0u8), (0u8, 255u8)].into_iter().map(|(r, b)| {
                let img = image::RgbaImage::from_pixel(100, 100, image::Rgba([r, 40, b, 255]));
                image::Frame::from_parts(img, 0, 0, image::Delay::from_numer_denom_ms(250, 1))
            });
            enc.encode_frames(frames).unwrap();
        }
        let source = decode_cape_source(&gif_bytes, 2048).unwrap();
        assert!(source.is_gif);
        assert_eq!((source.width, source.height), (100, 100));
        assert!(source.timeline.len() >= 2);

        let png = build_cape_png(
            &source,
            &CapeCropSpec {
                target_width: 128,
                ..Default::default()
            },
        )
        .unwrap();
        assert!(cosmetics::is_cape_png(&png));
        let (w, h) = cosmetics::png_size(&png).unwrap();
        assert_eq!(w, 128);
        assert!(cosmetics::cape_frames(w, h).unwrap() > 1);
    }
}
