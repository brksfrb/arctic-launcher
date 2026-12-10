//! Panoramas (on the Screenshots page): the title-screen panoramas captured in game with the
//! Arctic Client's "Capture panorama" key, from every instance. Each has a live preview spinning
//! like the title screen, an MP4 export made here (OpenH264, no FFmpeg; see `arctic_panorama`),
//! and "Set as background" for the launcher and for the game's title screen.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, PoisonError};

use arctic_core::panoramas::{self, Panorama};
use arctic_core::settings::Backdrop;
use eframe::egui::{self, CornerRadius, RichText, Sense, vec2};

use crate::app::ArcticApp;
use crate::art::icons::Icon;
use crate::theme;
use crate::toasts::Kind;
use crate::widgets;
use crate::{t, tf};

const THUMB_W: f32 = 240.0;
const THUMB_H: f32 = 135.0;
const PREVIEW_W: f32 = 400.0;
const PREVIEW_H: f32 = 225.0;
/// New captures show up within this many seconds while the page is open.
const RESCAN_EVERY: f64 = 3.0;
/// Thumbnails made at once.
const MAX_THUMBS_AT_ONCE: usize = 2;
/// Video sizes offered (16:9).
const SIZES: [(usize, usize); 4] = [(1280, 720), (1920, 1080), (2560, 1440), (3840, 2160)];
const FRAME_RATES: [u32; 3] = [24, 30, 60];

/// How the next video is made. The defaults are vanilla: 2°/s (a turn in 180 s), 1080p, 30 fps,
/// one full turn (so it loops seamlessly), no blur.
#[derive(Debug, Clone, PartialEq)]
pub(crate) struct VideoSettings {
    pub dps: f64,
    pub size: (usize, usize),
    pub fps: u32,
    /// One full turn; otherwise `seconds` long.
    pub full_turn: bool,
    pub seconds: f64,
    pub blur: bool,
}

impl Default for VideoSettings {
    fn default() -> Self {
        Self {
            dps: arctic_panorama::VANILLA_DPS,
            size: (1920, 1080),
            fps: 30,
            full_turn: true,
            seconds: 30.0,
            blur: false,
        }
    }
}

impl VideoSettings {
    fn params(&self) -> arctic_panorama::ExportParams {
        let turn = arctic_panorama::cube::dps_to_secs_per_rotation(self.dps);
        arctic_panorama::ExportParams {
            width: self.size.0,
            height: self.size.1,
            fps: self.fps,
            dps: self.dps,
            seconds: if self.full_turn { turn } else { self.seconds },
            full_rotation: self.full_turn,
            blur: self.blur,
        }
    }

    /// The file a capture's video goes to: in the capture's own folder, named by its size.
    fn output(&self, dir: &Path) -> PathBuf {
        dir.join(format!(
            "panorama-{}x{}-{}fps.mp4",
            self.size.0, self.size.1, self.fps
        ))
    }
}

/// A video being made in the background.
struct Export {
    dir: PathBuf,
    out: PathBuf,
    done: Arc<AtomicUsize>,
    total: usize,
    cancel: Arc<AtomicBool>,
    result: Arc<Mutex<Option<Result<(), String>>>>,
}

enum Thumb {
    Making,
    Ready(egui::TextureHandle),
    Failed,
}

type Made = Arc<Mutex<Vec<(PathBuf, Result<egui::ColorImage, String>)>>>;

#[derive(Default)]
pub struct PanoramasUi {
    /// The Screenshots page shows panoramas instead of screenshots.
    pub(crate) showing: bool,
    list: Option<Vec<Panorama>>,
    listed: Arc<Mutex<Option<Vec<Panorama>>>>,
    listing: bool,
    asked: f64,
    thumbs: HashMap<PathBuf, Thumb>,
    made: Made,
    /// The open capture (its folder).
    selected: Option<PathBuf>,
    pub(crate) video: VideoSettings,
    export: Option<Export>,
    /// The last video made, per capture folder.
    videos: HashMap<PathBuf, PathBuf>,
    /// Dev builds: `ARCTIC_DEVSHOT_PANORAMA=<capture folder>` was opened.
    dev_opened: bool,
}

impl ArcticApp {
    /// Open the Panoramas page at the capture in `dir` (the game's "Export video").
    pub(crate) fn open_panorama(&mut self, dir: PathBuf, now: f64) {
        self.panos.showing = true;
        self.panos.selected = Some(dir);
        self.panos.asked = f64::MIN;
        self.set_tab(crate::app::Tab::Screenshots, now);
        crate::window::show();
    }

    /// Requests from the game (its Panorama card's "Export video").
    pub(crate) fn panorama_bridge(&mut self, now: f64) {
        if let Some(dir) = self.bridge.take_panorama_request() {
            self.open_panorama(dir, now);
        }
        // Dev builds: open a capture the way the game's request does, for screenshots.
        if crate::devshot::enabled() && !self.panos.dev_opened {
            self.panos.dev_opened = true;
            if let Some(dir) = std::env::var_os("ARCTIC_DEVSHOT_PANORAMA") {
                self.open_panorama(PathBuf::from(dir), now);
            }
        }
    }

    /// "Screenshots | Panoramas" above the Screenshots page.
    pub(crate) fn screenshots_switch(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        widgets::row(ui, |ui| {
            for (panoramas, label) in [
                (false, t!("settings.screenshots")),
                (true, t!("settings.panoramas")),
            ] {
                let on = self.panos.showing == panoramas;
                if widgets::button(ui, p, None, label, on).clicked() {
                    self.panos.showing = panoramas;
                }
            }
        });
        ui.add_space(8.0);
    }

    pub(crate) fn panoramas_page(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let ctx = ui.ctx().clone();
        let now = ui.input(|i| i.time);
        self.poll_panoramas(&ctx, now);
        ctx.request_repaint_after(std::time::Duration::from_secs_f64(RESCAN_EVERY));
        widgets::page_header(
            ui,
            p,
            t!("settings.panoramas"),
            t!("settings.panoramas_subtitle"),
        );
        let Some(list) = self.panos.list.clone() else {
            ui.horizontal(|ui| {
                ui.spinner();
                ui.label(RichText::new(t!("settings.looking_for_panoramas")).color(p.muted));
            });
            return;
        };
        if list.is_empty() {
            ui.label(RichText::new(t!("settings.no_panoramas_yet")).color(p.muted));
            return;
        }
        if let Some(open) = self
            .panos
            .selected
            .clone()
            .and_then(|d| list.iter().find(|x| x.dir == d).cloned())
        {
            self.panorama_detail(ui, &open, now);
            ui.add_space(12.0);
        }
        ui.horizontal_wrapped(|ui| {
            ui.spacing_mut().item_spacing = vec2(10.0, 10.0);
            for pano in &list {
                self.panorama_thumb(ui, pano);
            }
        });
    }

    /// Lists again now and then; takes in finished lists, thumbnails and videos.
    fn poll_panoramas(&mut self, ctx: &egui::Context, now: f64) {
        if let Some(list) = self
            .panos
            .listed
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .take()
        {
            self.panos.list = Some(list);
            self.panos.listing = false;
        }
        if !self.panos.listing
            && (self.panos.list.is_none() || now - self.panos.asked >= RESCAN_EVERY)
        {
            self.panos.listing = true;
            self.panos.asked = now;
            let (dirs, out, ctx) = (
                self.dirs.clone(),
                Arc::clone(&self.panos.listed),
                ctx.clone(),
            );
            std::thread::spawn(move || {
                let list = panoramas::list(&dirs);
                *out.lock().unwrap_or_else(PoisonError::into_inner) = Some(list);
                ctx.request_repaint();
            });
        }
        let made: Vec<_> = self
            .panos
            .made
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .drain(..)
            .collect();
        for (dir, result) in made {
            let thumb = match result {
                Ok(image) => Thumb::Ready(ctx.load_texture(
                    format!("panorama-thumb:{}", dir.display()),
                    image,
                    egui::TextureOptions::LINEAR,
                )),
                Err(e) => {
                    log::warn!("panorama thumbnail {}: {e}", dir.display());
                    Thumb::Failed
                }
            };
            self.panos.thumbs.insert(dir, thumb);
        }
        let finished = self.panos.export.as_ref().and_then(|job| {
            job.result
                .lock()
                .unwrap_or_else(PoisonError::into_inner)
                .take()
        });
        if let Some(result) = finished
            && let Some(job) = self.panos.export.take()
        {
            match result {
                Ok(()) => {
                    self.toasts.push(
                        Kind::Success,
                        t!("settings.panorama_video_saved"),
                        job.out.display().to_string(),
                    );
                    self.panos.videos.insert(job.dir, job.out);
                }
                Err(e) if e == arctic_panorama::export::CANCELLED => {}
                Err(e) => self
                    .toasts
                    .push(Kind::Error, t!("settings.panorama_video_failed"), e),
            }
        }
    }

    fn panorama_thumb(&mut self, ui: &mut egui::Ui, pano: &Panorama) {
        let p = self.palette();
        let (rect, response) = ui.allocate_exact_size(vec2(THUMB_W, THUMB_H), Sense::click());
        let radius = CornerRadius::same(8);
        let making = self
            .panos
            .thumbs
            .values()
            .filter(|t| matches!(t, Thumb::Making))
            .count();
        if ui.is_rect_visible(rect)
            && !self.panos.thumbs.contains_key(&pano.dir)
            && making < MAX_THUMBS_AT_ONCE
        {
            self.panos.thumbs.insert(pano.dir.clone(), Thumb::Making);
            let (dir, made, ctx) = (
                pano.dir.clone(),
                Arc::clone(&self.panos.made),
                ui.ctx().clone(),
            );
            std::thread::spawn(move || {
                let result = thumbnail(&dir);
                made.lock()
                    .unwrap_or_else(PoisonError::into_inner)
                    .push((dir, result));
                ctx.request_repaint();
            });
        }
        match self.panos.thumbs.get(&pano.dir) {
            Some(Thumb::Ready(tex)) => {
                egui::Image::new(tex)
                    .corner_radius(radius)
                    .fit_to_exact_size(rect.size())
                    .paint_at(ui, rect);
            }
            _ => {
                ui.painter().rect_filled(rect, radius, p.surface_hover);
            }
        }
        let selected = self.panos.selected.as_deref() == Some(pano.dir.as_path());
        if response.hovered() || selected {
            ui.painter().rect_stroke(
                rect,
                radius,
                egui::Stroke::new(2.0, p.accent),
                egui::StrokeKind::Inside,
            );
        }
        let response = response
            .on_hover_cursor(egui::CursorIcon::PointingHand)
            .on_hover_text(format!(
                "{} · {} · {}",
                pano.name(),
                pano.instance_name,
                super::screenshots::when(pano.taken)
            ));
        if response.clicked() {
            self.panos.selected = if selected {
                None
            } else {
                Some(pano.dir.clone())
            };
        }
    }

    /// The open capture: a live preview, the video settings and export, and the background buttons.
    fn panorama_detail(&mut self, ui: &mut egui::Ui, pano: &Panorama, now: f64) {
        let p = self.palette();
        let spin = crate::panorama_gl::spin_at(now, self.panos.video.dps);
        theme::card(p).show(ui, |ui| {
            let preview = |ui: &mut egui::Ui| {
                let width = ui.available_width().min(PREVIEW_W);
                let (rect, _) = ui.allocate_exact_size(
                    vec2(width, width * PREVIEW_H / PREVIEW_W),
                    Sense::hover(),
                );
                ui.painter()
                    .rect_filled(rect, CornerRadius::same(6), p.surface_hover);
                if crate::panorama_gl::paint(ui.ctx(), ui.painter(), rect, Some(&pano.dir), spin) {
                    ui.ctx().request_repaint();
                } else if crate::panorama_gl::failed(&pano.dir) {
                    ui.painter().text(
                        rect.center(),
                        egui::Align2::CENTER_CENTER,
                        t!("settings.panorama_unreadable"),
                        egui::FontId::proportional(13.0),
                        p.muted,
                    );
                }
            };
            let mut controls = |ui: &mut egui::Ui| {
                ui.label(RichText::new(pano.name()).strong().size(16.0));
                ui.label(
                    RichText::new(format!(
                        "{} · {}",
                        pano.instance_name,
                        super::screenshots::when(pano.taken)
                    ))
                    .color(p.muted),
                );
                ui.add_space(8.0);
                self.panorama_video_controls(ui);
            };
            if ui.available_width() >= PREVIEW_W + 375.0 {
                ui.horizontal_top(|ui| {
                    preview(ui);
                    ui.add_space(14.0);
                    ui.vertical(controls);
                });
            } else {
                preview(ui);
                ui.add_space(8.0);
                controls(ui);
            }
            ui.add_space(10.0);
            widgets::field_row_wrapped(ui, |ui| {
                self.panorama_export_actions(ui, pano);
                self.panorama_background_buttons(ui, pano);
            });
            if let Some(video) = self.panos.videos.get(&pano.dir) {
                ui.label(
                    RichText::new(tf!("settings.panorama_saved_to", path = video.display()))
                        .small()
                        .color(p.muted),
                );
            }
        });
    }

    fn panorama_video_controls(&mut self, ui: &mut egui::Ui) {
        let busy = self.panos.export.is_some();
        ui.add_enabled_ui(!busy, |ui| {
            let v = &mut self.panos.video;
            let font = egui::TextStyle::Body.resolve(ui.style());
            let label_width = [
                t!("settings.panorama_speed"),
                t!("settings.panorama_size"),
                t!("settings.panorama_length"),
            ]
            .iter()
            .map(|&label| {
                ui.painter()
                    .layout_no_wrap(label.to_owned(), font.clone(), egui::Color32::WHITE)
                    .size()
                    .x
            })
            .fold(0.0, f32::max);
            let field_label = |ui: &mut egui::Ui, label| {
                ui.allocate_ui_with_layout(
                    vec2(label_width, ui.spacing().interact_size.y),
                    egui::Layout::left_to_right(egui::Align::Center),
                    |ui| {
                        ui.set_min_width(label_width);
                        ui.add(egui::Label::new(label).extend());
                    },
                );
            };
            widgets::field_row_wrapped(ui, |ui| {
                field_label(ui, t!("settings.panorama_speed"));
                ui.add(
                    egui::DragValue::new(&mut v.dps)
                        .range(0.1..=90.0)
                        .speed(0.05)
                        .fixed_decimals(1)
                        .suffix(" °/s"),
                );
                let mut turn = arctic_panorama::cube::dps_to_secs_per_rotation(v.dps);
                if ui
                    .add(
                        egui::DragValue::new(&mut turn)
                            .range(4.0..=3600.0)
                            .speed(0.5)
                            .fixed_decimals(0)
                            .suffix(format!(" {}", t!("settings.panorama_s_per_turn"))),
                    )
                    .changed()
                {
                    v.dps = arctic_panorama::cube::secs_per_rotation_to_dps(turn);
                }
                if ui
                    .add_enabled(
                        (v.dps - arctic_panorama::VANILLA_DPS).abs() > 1e-9,
                        egui::Button::new(t!("settings.panorama_vanilla_speed")),
                    )
                    .clicked()
                {
                    v.dps = arctic_panorama::VANILLA_DPS;
                }
            });
            widgets::field_row_wrapped(ui, |ui| {
                field_label(ui, t!("settings.panorama_size"));
                egui::ComboBox::from_id_salt("panorama_size")
                    .selected_text(format!("{}×{}", v.size.0, v.size.1))
                    .show_ui(ui, |ui| {
                        for s in SIZES {
                            ui.selectable_value(&mut v.size, s, format!("{}×{}", s.0, s.1));
                        }
                    });
                egui::ComboBox::from_id_salt("panorama_fps")
                    .selected_text(tf!("settings.panorama_fps", n = v.fps))
                    .show_ui(ui, |ui| {
                        for f in FRAME_RATES {
                            ui.selectable_value(&mut v.fps, f, tf!("settings.panorama_fps", n = f));
                        }
                    });
            });
            widgets::field_row_wrapped(ui, |ui| {
                field_label(ui, t!("settings.panorama_length"));
                ui.checkbox(&mut v.full_turn, t!("settings.panorama_one_turn"))
                    .on_hover_text(t!("settings.panorama_one_turn_hint"));
                if !v.full_turn {
                    ui.add(
                        egui::DragValue::new(&mut v.seconds)
                            .range(1.0..=600.0)
                            .speed(0.5)
                            .fixed_decimals(0)
                            .suffix(" s"),
                    );
                }
            });
            widgets::field_row_wrapped(ui, |ui| {
                field_label(ui, "");
                ui.checkbox(&mut v.blur, t!("settings.panorama_blur"))
                    .on_hover_text(t!("settings.panorama_blur_hint"));
            });
        });
    }

    fn panorama_export_actions(&mut self, ui: &mut egui::Ui, pano: &Panorama) {
        let p = self.palette();
        if let Some(job) = &self.panos.export {
            let done = job.done.load(Ordering::Relaxed);
            let here = job.dir == pano.dir;
            ui.add(
                egui::ProgressBar::new(done as f32 / job.total.max(1) as f32)
                    .desired_width(220.0)
                    .desired_height(widgets::BUTTON_HEIGHT)
                    .text(if here {
                        tf!("settings.panorama_frames", done = done, total = job.total)
                    } else {
                        t!("settings.panorama_busy").to_owned()
                    }),
            );
            if widgets::button(ui, p, Some(Icon::Stop), t!("settings.cancel"), false).clicked() {
                job.cancel.store(true, Ordering::Relaxed);
            }
            ui.ctx()
                .request_repaint_after(std::time::Duration::from_millis(200));
        } else {
            if widgets::button(
                ui,
                p,
                Some(Icon::Play),
                t!("settings.panorama_export_mp4"),
                true,
            )
            .clicked()
            {
                self.start_panorama_export(ui.ctx(), pano);
            }
            if let Some(video) = self.panos.videos.get(&pano.dir)
                && widgets::button(
                    ui,
                    p,
                    Some(Icon::External),
                    t!("settings.panorama_open_video"),
                    false,
                )
                .clicked()
            {
                let _ = open::that_detached(video);
            }
        }
        if widgets::button(
            ui,
            p,
            Some(Icon::Folder),
            t!("settings.show_in_folder"),
            false,
        )
        .clicked()
        {
            let _ = open::that_detached(&pano.dir);
        }
    }

    fn start_panorama_export(&mut self, ctx: &egui::Context, pano: &Panorama) {
        let params = self.panos.video.params();
        let out = self.panos.video.output(&pano.dir);
        let job = Export {
            dir: pano.dir.clone(),
            out: out.clone(),
            done: Arc::new(AtomicUsize::new(0)),
            total: params.frame_count(),
            cancel: Arc::new(AtomicBool::new(false)),
            result: Arc::new(Mutex::new(None)),
        };
        let (dir, done, cancel, result, ctx) = (
            pano.dir.clone(),
            Arc::clone(&job.done),
            Arc::clone(&job.cancel),
            Arc::clone(&job.result),
            ctx.clone(),
        );
        std::thread::spawn(move || {
            let outcome = arctic_panorama::cube::load_dir(&dir)
                .and_then(|cube| {
                    arctic_panorama::export_mp4(&cube, &params, &out, &cancel, &|d, _| {
                        done.store(d, Ordering::Relaxed);
                    })
                })
                .map_err(|e| e.to_string());
            *result.lock().unwrap_or_else(PoisonError::into_inner) = Some(outcome);
            ctx.request_repaint();
        });
        self.panos.export = Some(job);
    }

    /// "Set as background" for the launcher and for the game's title screen (and their resets).
    fn panorama_background_buttons(&mut self, ui: &mut egui::Ui, pano: &Panorama) {
        let p = self.palette();
        let launcher_on = self.settings.panorama_background() == Some(pano.dir.as_path());
        let game_on = self.settings.title_panorama.as_deref() == Some(pano.dir.as_path());
        if launcher_on {
            if widgets::button(
                ui,
                p,
                Some(Icon::Close),
                t!("settings.panorama_reset_launcher"),
                false,
            )
            .clicked()
            {
                self.settings.backdrop = Backdrop::Panorama;
                self.settings.panorama_backdrop = None;
                self.settings.panorama_backdrop_on = false;
                self.persist_settings();
            }
        } else if widgets::button(
            ui,
            p,
            Some(Icon::Image),
            t!("settings.panorama_set_launcher"),
            false,
        )
        .on_hover_text(t!("settings.panorama_set_launcher_hint"))
        .clicked()
        {
            self.settings.use_panorama_background(pano.dir.clone());
            self.persist_settings();
        }
        let set_game = |app: &mut ArcticApp, dir: Option<PathBuf>| {
            app.settings.title_panorama = dir;
            app.settings.title_panorama_set = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map_or(1, |d| d.as_secs())
                .max(app.settings.title_panorama_set.saturating_add(1));
            app.persist_settings();
            app.toasts.push(
                Kind::Success,
                t!("settings.panorama_title_set"),
                t!("settings.panorama_title_next_start"),
            );
        };
        if game_on {
            if widgets::button(
                ui,
                p,
                Some(Icon::Close),
                t!("settings.panorama_reset_title"),
                false,
            )
            .clicked()
            {
                set_game(self, None);
            }
        } else if widgets::button(
            ui,
            p,
            Some(Icon::Cube),
            t!("settings.panorama_set_title"),
            false,
        )
        .on_hover_text(t!("settings.panorama_set_title_hint"))
        .clicked()
        {
            set_game(self, Some(pano.dir.clone()));
        }
    }
}

/// A small frame of the panorama (as the title screen starts), for the list.
fn thumbnail(dir: &Path) -> Result<egui::ColorImage, String> {
    let cube = arctic_panorama::cube::load_dir(dir).map_err(|e| e.to_string())?;
    let (w, h) = (THUMB_W as usize * 2, THUMB_H as usize * 2);
    let rgb = cube.render_spin(w, h, 0.0, false);
    Ok(egui::ColorImage::from_rgb([w, h], &rgb))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn action_buttons_stay_aligned_and_inside_the_card_when_wrapped() {
        for language in crate::i18n::LANGUAGES {
            let path = Path::new(env!("CARGO_MANIFEST_DIR"))
                .join("locales")
                .join(language.code)
                .join("settings.json");
            let labels: HashMap<String, String> =
                serde_json::from_slice(&std::fs::read(path).unwrap()).unwrap();
            let ctx = egui::Context::default();
            crate::fonts::install_ui(&ctx);
            crate::fonts::ensure_for(&ctx, language.name);
            for width in [320.0, 1000.0] {
                let raw = egui::RawInput {
                    screen_rect: Some(egui::Rect::from_min_size(
                        egui::Pos2::ZERO,
                        vec2(width, 300.0),
                    )),
                    ..Default::default()
                };
                let mut output = ctx.run_ui(raw, |ui| {
                    let p = &theme::DEFAULT;
                    let right = ui.max_rect().right();
                    let rects = widgets::field_row_wrapped(ui, |ui| {
                        [
                            (Icon::Play, "settings.panorama_export_mp4"),
                            (Icon::Folder, "settings.show_in_folder"),
                            (Icon::Image, "settings.panorama_set_launcher"),
                            (Icon::Cube, "settings.panorama_set_title"),
                        ]
                        .map(|(icon, key)| {
                            widgets::button(ui, p, Some(icon), &labels[key], false).rect
                        })
                    })
                    .inner;
                    for rect in rects {
                        assert_eq!(rect.height(), widgets::BUTTON_HEIGHT);
                        assert!(
                            rect.right() <= right,
                            "{} at {width}: {rect:?}",
                            language.code
                        );
                    }
                    for pair in rects.windows(2) {
                        if pair[1].left() > pair[0].left() {
                            assert_eq!(
                                pair[0].top(),
                                pair[1].top(),
                                "{} at {width}",
                                language.code
                            );
                        } else {
                            assert!(pair[1].top() >= pair[0].bottom());
                        }
                    }
                });
                output.textures_delta.clear();
            }
        }
    }

    #[test]
    fn video_defaults_are_vanilla_and_loop() {
        let v = VideoSettings::default();
        let params = v.params();
        assert_eq!(params.dps, 2.0);
        assert_eq!((params.width, params.height, params.fps), (1920, 1080, 30));
        assert!(params.full_rotation);
        assert_eq!(params.frame_count(), 180 * 30);
        assert_eq!(
            v.output(Path::new("/x/2026-12-10_08.00.00")),
            Path::new("/x/2026-12-10_08.00.00/panorama-1920x1080-30fps.mp4")
        );
        let short = VideoSettings {
            full_turn: false,
            seconds: 12.0,
            fps: 24,
            ..v
        };
        assert_eq!(short.params().frame_count(), 12 * 24);
        assert!(!short.params().full_rotation);
    }
}
