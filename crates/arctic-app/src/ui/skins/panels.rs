//! Layout of the Cosmetics tab: a large live preview with what you're
//! wearing under it, and on the right a rail of categories (skins, capes,
//! each cosmetic slot) next to the list for the one picked. Pointing at
//! something tries it on in the preview; clicking wears it.

use std::collections::{HashMap, HashSet};

use arctic_core::skins::Variant;
use eframe::egui::{
    self, Align2, Color32, CornerRadius, FontId, Rect, RichText, Sense, Stroke, StrokeKind, pos2,
    vec2,
};

use super::model::{self, Pose};
use super::{Hover, Section, SkinsView};
use crate::app::ArcticApp;
use crate::art::icons::Icon;
use crate::art::lerp_color;
use crate::skin_tasks::{CosmeticCatalog, SkinChange};
use crate::theme::{self, Palette};
use crate::widgets;
use crate::{t, tf};
const PREVIEW_W: f32 = 300.0;
const PREVIEW_H: f32 = 380.0;
const RAIL_W: f32 = 150.0;
const RAIL_ROW: f32 = 34.0;
/// How long "Saved" shows after a change is saved.
const SAVED_NOTE_SECS: f64 = 3.0;
/// The preview turns by itself this long after it was last dragged.
const AUTO_TURN_AFTER: f64 = 4.0;
const AUTO_TURN_SPEED: f32 = 0.35;
const ZOOM: std::ops::RangeInclusive<f32> = 0.4..=4.0;
/// Zooming in grows the figure around its face (skin pixels above the feet), so close up you look
/// at the face and what's worn there, not the belt.
const ZOOM_FOCUS: f32 = 28.0;
/// Cosmetic slots in the order they're listed.
pub(super) const SLOTS: [&str; 8] = [
    "head",
    "face",
    "cape",
    "back",
    "shoulders",
    "arms",
    "body",
    "aura",
];

/// How far the idle auto-turn moves the preview this frame: nothing while locked, or until
/// `AUTO_TURN_AFTER` seconds after the last drag (`dragged_at < 0` = never auto-turn yet).
fn auto_turn_step(locked: bool, now: f64, dragged_at: f64, dt: f32) -> f32 {
    if locked || dragged_at < 0.0 || now - dragged_at <= AUTO_TURN_AFTER {
        0.0
    } else {
        dt * AUTO_TURN_SPEED
    }
}

/// Overlay the lock without allocating space again: the preview already advanced the cursor.
fn preview_lock_button(
    ui: &mut egui::Ui,
    rect: Rect,
    p: &Palette,
    icon: Icon,
    tip: &str,
) -> egui::Response {
    let button = Rect::from_min_size(
        pos2(rect.right() - 36.0, rect.top() + 8.0),
        vec2(28.0, 28.0),
    );
    let mut overlay = ui.new_child(egui::UiBuilder::new().max_rect(button));
    widgets::icon_button(&mut overlay, p, icon, tip)
}

/// What "you" look like to others: Arctic skin first, then Minecraft's.
/// Changes still being saved are already in it.
pub(super) struct CurrentLook {
    pub skin_key: Option<String>,
    pub variant: Option<Variant>,
    pub cape_key: Option<String>,
    pub arctic_skin: bool,
}

impl ArcticApp {
    pub(super) fn skins_page(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        widgets::page_header_with_action(
            ui,
            p,
            t!("skins.cosmetics"),
            t!("skins.skins_capes_and_cosmetics_every_arctic"),
            |ui| {
                if self.skin_state_busy() {
                    ui.add_sized([28.0, 28.0], egui::Spinner::new());
                } else if widgets::icon_button(ui, p, Icon::Refresh, t!("skins.refresh")).clicked()
                {
                    self.request_skin_state(true);
                }
            },
        );
        self.account_notice(ui, p);
        self.minecraft_skin_sync_controls(ui);
        if self.skins.cosmetic_catalog.error.is_some() {
            ui.horizontal_wrapped(|ui| {
                ui.label(RichText::new(t!("skins.couldnt_load_cosmetics")).color(p.muted));
                if ui
                    .add_enabled(!self.skin_state_busy(), egui::Link::new(t!("skins.retry")))
                    .clicked()
                {
                    self.request_skin_state(true);
                }
            });
            ui.add_space(6.0);
        }
        // What was pointed at last frame is tried on in the preview now.
        let hover = self.skins.hover.take();
        ui.horizontal_top(|ui| {
            theme::card(p).show(ui, |ui| {
                ui.set_width(PREVIEW_W);
                // Stays put; scrolls on its own only when the window is too short for it.
                egui::ScrollArea::vertical()
                    .id_salt("cosmetics_preview")
                    .auto_shrink([false, true])
                    .show(ui, |ui| {
                        ui.vertical(|ui| {
                            self.preview_panel(ui, hover.as_ref());
                            ui.add_space(10.0);
                            self.equipped_panel(ui);
                        });
                    });
            });
            ui.add_space(12.0);
            theme::card(p).show(ui, |ui| {
                ui.set_width(ui.available_width());
                ui.horizontal_top(|ui| {
                    ui.vertical(|ui| {
                        ui.set_width(RAIL_W);
                        self.category_rail(ui);
                    });
                    ui.add_space(14.0);
                    // Only the cards scroll; the categories, title and search stay in view.
                    ui.vertical(|ui| {
                        match self.skins.section {
                            Section::Skins => self.skins_header(ui),
                            Section::Capes => self.capes_header(ui),
                            Section::Slot(slot) => self.cosmetics_header(ui, slot_name(slot)),
                            Section::Legacy => self.cosmetics_header(ui, t!("skins.legacy")),
                        }
                        egui::ScrollArea::vertical()
                            .id_salt((
                                "cosmetics_items",
                                format!("{:?}", self.skins.section),
                                self.skins.view == super::SkinsView::Gallery,
                                self.skins.capes_view == super::CapesView::Gallery,
                            ))
                            .auto_shrink(false)
                            .show(ui, |ui| {
                                ui.vertical(|ui| match self.skins.section {
                                    Section::Skins => self.skins_body(ui),
                                    Section::Capes => self.capes_body(ui),
                                    section @ (Section::Slot(_) | Section::Legacy) => {
                                        self.cosmetics_body(ui, section)
                                    }
                                });
                            });
                    });
                });
            });
        });
    }

    fn account_notice(&mut self, ui: &mut egui::Ui, p: &Palette) {
        let Some(account) = self.accounts.active() else {
            ui.label(
                RichText::new(t!("skins.explore_the_collection_below_add_an_account"))
                    .color(p.muted),
            );
            ui.add_space(6.0);
            return;
        };
        let error = self
            .skins
            .arctic
            .get(&account.id)
            .and_then(|r| r.as_ref().err().cloned());
        if let Some(e) = error {
            ui.horizontal(|ui| {
                // Connection problems get a plain message; details go to the log.
                let text = if e.starts_with("network error") {
                    "Can't reach the Arctic looks server right now.".to_owned()
                } else {
                    tf!("skins.arctic_looks_are_unavailable", e = e)
                };
                ui.label(RichText::new(text).color(p.muted));
                if ui.link(t!("skins.retry")).clicked() {
                    self.request_skin_state(true);
                }
            });
            ui.add_space(6.0);
        } else if self.arctic_state().is_none() {
            // The collection is already there (the public catalog), but nothing can be worn until
            // this account's own look is: say so, or a click looks like it did nothing.
            ui.horizontal(|ui| {
                ui.spinner();
                ui.label(
                    RichText::new(t!("skins.signing_in_to_arctic_you_can_look_around"))
                        .color(p.muted),
                );
            });
            ui.add_space(6.0);
        }
        // Logins can't be saved (the data folder isn't writable): they work until the launcher closes.
        if let Some(problem) = arctic_core::secret::problem() {
            ui.label(
                RichText::new(tf!("skins.logins_arent_being_saved", problem = problem))
                    .color(p.muted),
            );
            ui.add_space(6.0);
        }
    }

    pub(super) fn current_look(&self) -> CurrentLook {
        let arctic = self.arctic_state();
        let mc = self
            .accounts
            .active()
            .and_then(|a| self.skins.account.get(&a.id))
            .and_then(|r| r.as_ref().ok());
        let minecraft_skin = || match mc {
            Some(mc) if mc.skin_png.is_some() => (
                Some("mc".to_owned()),
                mc.profile.active_skin().map(|s| s.variant()),
            ),
            _ => (None, None),
        };
        let (skin_key, variant, arctic_skin) = match &self.skins.trying.skin {
            Some(Some((key, v))) => (Some(key.clone()), Some(*v), true),
            Some(None) => {
                let (k, v) = minecraft_skin();
                (k, v, false)
            }
            None => match arctic.and_then(|s| s.look.skin.clone()) {
                Some(hash) => (
                    Some(format!("askin:{hash}")),
                    arctic.map(|s| s.look.variant()),
                    true,
                ),
                None => {
                    let (k, v) = minecraft_skin();
                    (k, v, false)
                }
            },
        };
        let minecraft_cape = || {
            mc.and_then(|m| m.profile.active_cape())
                .map(|c| format!("mccape:{}", c.id))
        };
        let cape_key = match &self.skins.trying.cape {
            Some(Some(key)) => Some(key.clone()),
            Some(None) => minecraft_cape(),
            None => match arctic.and_then(|s| s.look.cape.clone()) {
                Some(hash) => Some(format!("acape:{hash}")),
                None => minecraft_cape(),
            },
        };
        CurrentLook {
            skin_key,
            variant,
            cape_key,
            arctic_skin,
        }
    }

    /// Worn cosmetic ids, including a change still being saved.
    pub(super) fn worn_ids(&self) -> Vec<String> {
        // Debug builds: ARCTIC_DEVSHOT_WEAR=id,id wears those cosmetics (screenshots).
        if crate::devshot::enabled()
            && let Ok(ids) = std::env::var("ARCTIC_DEVSHOT_WEAR")
        {
            return ids.split(',').map(str::to_owned).collect();
        }
        match (&self.skins.trying.cosmetics, self.arctic_state()) {
            (Some(ids), _) => ids.clone(),
            (None, Some(state)) => state.look.cosmetics.clone(),
            (None, None) => Vec::new(),
        }
    }

    /// You, large: drag to turn, scroll to zoom; turns by itself when left alone.
    fn preview_panel(&mut self, ui: &mut egui::Ui, hover: Option<&Hover>) {
        let p = self.palette();
        let ctx = ui.ctx().clone();
        let now = ui.input(|i| i.time);
        let mut current = self.current_look();
        let mut worn_ids = self.worn_ids();
        // Trying on what's pointed at.
        match hover {
            Some(Hover::Skin(key, variant)) => {
                current.skin_key = Some(key.clone());
                current.variant = Some(*variant);
            }
            Some(Hover::Cape(key)) => {
                current.cape_key = key.clone();
                self.without_cape_cosmetics(&mut worn_ids);
            }
            Some(Hover::Cosmetics(ids)) => worn_ids = ids.clone(),
            None => {}
        }
        let (rect, response) =
            ui.allocate_exact_size(vec2(PREVIEW_W, PREVIEW_H), Sense::click_and_drag());
        if response.dragged() {
            let d = response.drag_delta();
            self.skins.yaw += d.x * 0.012;
            self.skins.pitch = model::clamp_pitch(self.skins.pitch + d.y * 0.008);
            self.skins.dragged_at = now;
        } else {
            let dt = ui.input(|i| i.stable_dt).min(0.1);
            self.skins.yaw += auto_turn_step(
                self.settings.lock_preview_rotation,
                now,
                self.skins.dragged_at,
                dt,
            );
        }
        if response.double_clicked() {
            self.skins.yaw = 0.5;
            self.skins.pitch = 0.12;
            self.skins.zoom = 1.0;
        }
        if response.hovered() {
            let scroll = ui.input(|i| i.smooth_scroll_delta.y);
            if scroll != 0.0 {
                let zoom = if self.skins.zoom == 0.0 {
                    1.0
                } else {
                    self.skins.zoom
                };
                self.skins.zoom = (zoom * (1.0 + scroll * 0.002)).clamp(*ZOOM.start(), *ZOOM.end());
                // The wheel was for the figure: the page behind it doesn't scroll too.
                ui.input_mut(|i| {
                    i.smooth_scroll_delta = egui::Vec2::ZERO;
                });
            }
        }
        stage(ui.painter(), rect, p);
        let zoom = if self.skins.zoom == 0.0 {
            1.0
        } else {
            self.skins.zoom
        };
        // Head and face details need an upper-body camera. A full-body view
        // makes glasses, crowns and small masks almost impossible to judge.
        let head_focus = matches!(self.skins.section, Section::Slot("head" | "face"));
        let (base_zoom, y_offset) = match self.skins.section {
            // Hats may extend several pixels above the player's head. Leave
            // space for their full silhouette while keeping the head close.
            Section::Slot("head") => (1.55, rect.height() * 0.42),
            Section::Slot("face") => (1.55, rect.height() * 0.29),
            _ => (1.0, 6.0),
        };
        let model_rect =
            Rect::from_center_size(rect.center() + vec2(0.0, y_offset), rect.size() * base_zoom);
        // Out from the middle, in toward the face.
        let focus = if zoom >= 1.0 { ZOOM_FOCUS } else { 16.0 };
        let camera = model::Zoom {
            factor: zoom,
            focus,
        };
        let painter = ui.painter().with_clip_rect(rect);
        // No skin yet: a display model, so a cape or cosmetics still show.
        let key = current
            .skin_key
            .clone()
            .unwrap_or_else(|| super::MANNEQUIN.to_owned());
        let cape = current.cape_key.as_deref().and_then(|k| {
            // The big preview gets the cape at native resolution (cards use a smaller copy).
            let hd = format!("{k}{}", super::HD);
            if let Some(t) = self.skin_texture(&ctx, &hd) {
                return Some(t.id_at(now));
            }
            // Until it has decoded, whatever card copy is already loaded (no gap).
            let cards = [k.to_owned(), format!("{k}{}", super::STILL)];
            cards
                .iter()
                .find_map(|c| self.skins.textures.get(c))
                .map(|t| t.id_at(now))
        });
        let pose = Pose {
            yaw: self.skins.yaw,
            pitch: self.skins.pitch,
            swing: model::idle_swing(now),
        };
        let wearing = self.cosmetic_models(&ctx, &worn_ids);
        let motion = (!arctic_core::cosmetics::reduce_cape_motion()).then_some(now);
        let worn: Vec<model::Worn> = wearing
            .cuboids
            .iter()
            .map(|cuboid| cuboid.preview(motion, pose.swing))
            .collect();
        let worn_meshes: Vec<model::WornMesh> = wearing
            .meshes
            .iter()
            .map(|(mesh, textures, fit)| model::WornMesh {
                mesh,
                textures,
                white: wearing.white,
                time: motion,
                swing: pose.swing,
                fit: *fit,
            })
            .collect();
        match self.skin_texture(&ctx, &key) {
            Some(tex) => {
                let variant = current.variant.unwrap_or(tex.guessed);
                model::paint_zoomed(
                    &painter,
                    model_rect,
                    tex.handle.id(),
                    variant,
                    tex.overlay,
                    cape,
                    &worn,
                    &worn_meshes,
                    pose,
                    camera,
                );
                ctx.request_repaint();
            }
            None => {
                let text = if self.skins.arctic_busy || self.skins.busy {
                    t!("skins.loading")
                } else {
                    t!("skins.no_skin_yet")
                };
                painter.text(
                    rect.center(),
                    Align2::CENTER_CENTER,
                    text,
                    FontId::proportional(15.0),
                    p.muted,
                );
            }
        }
        if hover.is_some() {
            painter.text(
                rect.left_top() + vec2(12.0, 10.0),
                Align2::LEFT_TOP,
                t!("skins.trying_on"),
                FontId::proportional(12.0),
                p.accent,
            );
        } else if current.skin_key.is_none() && !head_focus {
            painter.text(
                rect.left_top() + vec2(12.0, 10.0),
                Align2::LEFT_TOP,
                t!("skins.display_model"),
                FontId::proportional(12.0),
                p.muted,
            );
        }
        let hint = if current.skin_key.is_none() {
            t!("skins.display_model_drag_to_turn_scroll_to_zoom")
        } else {
            t!("skins.drag_to_turn_scroll_to_zoom_double_click_to")
        };
        response.on_hover_text(hint);
        // Lock toggle in the top-right corner; its own click target, so it never turns the figure.
        let locked = self.settings.lock_preview_rotation;
        let tip = if locked {
            t!("skins.unlock_rotation")
        } else {
            t!("skins.lock_rotation")
        };
        let icon = if locked { Icon::Lock } else { Icon::Unlock };
        let toggled = preview_lock_button(ui, rect, p, icon, tip).clicked();
        if toggled {
            self.settings.lock_preview_rotation = !locked;
            self.persist_settings();
        }
    }

    /// What you're wearing, each with a way to take it off, and how saving goes.
    fn equipped_panel(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let current = self.current_look();
        ui.horizontal(|ui| {
            ui.label(RichText::new(t!("skins.equipped")).strong().color(p.text));
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                self.save_note(ui, p);
            });
        });
        ui.add_space(4.0);
        let skin = if current.arctic_skin {
            t!("skins.arctic_skin")
        } else if current.skin_key.is_some() {
            t!("skins.minecraft_skin")
        } else {
            t!("skins.none")
        };
        if equipped_row(ui, p, t!("skins.skin"), skin, current.arctic_skin) {
            self.stop_wearing_skin();
        }
        let (cape, arctic_cape) = self.equipped_cape_name();
        if equipped_row(ui, p, t!("skins.cape"), &cape, arctic_cape) {
            self.set_arctic_cape(None, None);
        }
        // An animated cape can be switched to its still image.
        if let Some(preset) = self.worn_animated_cape() {
            let on = !self.settings.capes_still.contains(&preset.id);
            let mut flip = false;
            ui.horizontal(|ui| {
                ui.add_sized(
                    [70.0, 20.0],
                    egui::Label::new(RichText::new(t!("skins.animate")).small().color(p.muted)),
                );
                flip = switch(ui, p, on)
                    .on_hover_text(if on {
                        t!("skins.on_turn_off_to_show_this_capes_still_image")
                    } else {
                        t!("skins.off_everyone_sees_this_capes_still_image")
                    })
                    .clicked();
            });
            if flip {
                self.set_cape_animate(&preset, !on);
            }
        }
        let worn = self.worn_ids();
        let names: Vec<(String, String, String)> = match self.cosmetic_catalog() {
            Some(state) => {
                let entries = super::cards::cosmetic_entries(state);
                worn.iter()
                    .filter_map(|id| entries.iter().find(|e| &e.id == id))
                    .map(|e| (e.id.clone(), slot_name(&e.slot).to_owned(), e.name.clone()))
                    .collect()
            }
            None => Vec::new(),
        };
        let mut remove: Option<String> = None;
        for (id, slot, name) in &names {
            if equipped_row(ui, p, slot, name, true) {
                remove = Some(id.clone());
            }
        }
        if let Some(id) = remove {
            self.set_cosmetics(worn.iter().filter(|w| **w != id).cloned().collect());
        }
        ui.add_space(8.0);
        ui.horizontal_wrapped(|ui| {
            if names.len() > 1
                && widgets::button(ui, p, Some(Icon::Close), t!("skins.remove_all"), false)
                    .clicked()
            {
                self.set_cosmetics(Vec::new());
            }
            if let Some(key) = &current.skin_key
                && let Some(png) = self.skin_png(key)
                && ui
                    .small_button(t!("skins.save_to_library"))
                    .on_hover_text(t!("skins.keep_a_copy_of_the_skin_youre_wearing"))
                    .clicked()
            {
                let name = self
                    .accounts
                    .active()
                    .map_or(t!("skins.skin").to_owned(), |a| a.username.clone());
                let _ = self.add_skin(&name, &png, current.variant);
            }
            if self.can_change_minecraft_skin()
                && ui
                    .small_button(t!("skins.reset_minecraft_skin"))
                    .on_hover_text(t!("skins.go_back_to_the_default_minecraft_skin_seen"))
                    .clicked()
            {
                self.change_minecraft_skin(SkinChange::Reset);
            }
        });
    }

    /// The worn Arctic cape, when it can animate (it has a still to switch to).
    pub(super) fn worn_animated_cape(&self) -> Option<arctic_core::cosmetics::Preset> {
        let state = self.arctic_state()?;
        let hash = match &self.skins.trying.cape {
            Some(Some(key)) => super::cape_hash(key).map(str::to_owned),
            Some(None) => None,
            None => state.look.cape.clone(),
        }?;
        state
            .presets
            .iter()
            .find(|p| p.is_texture(&hash) && p.has_still())
            .cloned()
    }

    /// The cape's name for the Equipped list, and whether it's an Arctic one
    /// (which can be taken off here).
    fn equipped_cape_name(&self) -> (String, bool) {
        let state = self.arctic_state();
        let hash = match &self.skins.trying.cape {
            Some(Some(key)) => super::cape_hash(key).map(str::to_owned),
            Some(None) => None,
            None => state.and_then(|s| s.look.cape.clone()),
        };
        match hash {
            Some(hash) => {
                let name = state
                    .and_then(|s| s.presets.iter().find(|p| p.is_texture(&hash)))
                    .map_or(t!("skins.your_cape_2").to_owned(), |p| p.name.clone());
                (name, true)
            }
            None => {
                let mc = self
                    .accounts
                    .active()
                    .and_then(|a| self.skins.account.get(&a.id))
                    .and_then(|r| r.as_ref().ok())
                    .and_then(|m| m.profile.active_cape())
                    .map(|c| format!("{} (Minecraft)", c.alias));
                (mc.unwrap_or_else(|| t!("skins.none").to_owned()), false)
            }
        }
    }

    /// "Saving…" while a change is on its way, "Saved" for a moment after.
    fn save_note(&self, ui: &mut egui::Ui, p: &Palette) {
        if self.skins.arctic_busy && self.skins.intended.is_some() {
            ui.spinner();
            ui.label(RichText::new(t!("skins.saving")).small().color(p.muted));
            return;
        }
        let Some(at) = self.skins.saved_at else {
            return;
        };
        let age = super::now_secs_f64() - at;
        if age < SAVED_NOTE_SECS {
            ui.label(RichText::new(t!("skins.saved")).small().color(p.accent));
            ui.ctx()
                .request_repaint_after(std::time::Duration::from_secs_f64(SAVED_NOTE_SECS - age));
        }
    }

    /// Skins, Capes, the cosmetic slots, and the Legacy category.
    fn category_rail(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let catalog = self.cosmetic_catalog();
        let has_catalog = catalog.is_some();
        let counts = catalog.map(section_counts).unwrap_or_default();
        let capes = self.catalog_state().map(|s| s.presets.len());
        let mut pick = None;
        let mut view = None;
        let mut capes_view = None;
        let on_skins = self.skins.section == Section::Skins;
        let on_capes = self.skins.section == Section::Capes;
        ui.label(RichText::new(t!("skins.looks")).small().color(p.muted));
        ui.add_space(2.0);
        // The gallery has its own row: as a toggle inside Skins it went unnoticed.
        for (skins_view, name) in [
            (SkinsView::Library, t!("skins.skins")),
            (SkinsView::Gallery, t!("skins.skin_gallery")),
        ] {
            if rail_row(ui, p, name, None, on_skins && self.skins.view == skins_view) {
                pick = Some(Section::Skins);
                view = Some(skins_view);
            }
        }
        if rail_row(
            ui,
            p,
            t!("skins.capes"),
            capes,
            on_capes && self.skins.capes_view == super::CapesView::Collection,
        ) {
            pick = Some(Section::Capes);
            capes_view = Some(super::CapesView::Collection);
        }
        if self.skins.cape_gallery.supported != Some(false)
            && rail_row(
                ui,
                p,
                t!("skins.cape_gallery"),
                None,
                on_capes && self.skins.capes_view == super::CapesView::Gallery,
            )
        {
            pick = Some(Section::Capes);
            capes_view = Some(super::CapesView::Gallery);
        }
        if let Some(view) = view {
            self.skins.view = view;
        }
        if let Some(view) = capes_view {
            self.skins.capes_view = view;
        }
        ui.add_space(10.0);
        ui.label(
            RichText::new(t!("skins.cosmetics_2"))
                .small()
                .color(p.muted),
        );
        ui.add_space(2.0);
        let categories = SLOTS
            .into_iter()
            .map(|slot| (Section::Slot(slot), slot_name(slot)))
            .chain([(Section::Legacy, t!("skins.legacy"))]);
        for (section, name) in categories {
            if rail_row(
                ui,
                p,
                name,
                has_catalog.then(|| counts.get(&section).copied().unwrap_or_default()),
                self.skins.section == section,
            ) {
                pick = Some(section);
            }
        }
        if let Some(section) = pick
            && section != self.skins.section
        {
            self.skins.section = section;
            self.skins.search.clear();
        }
    }

    pub(super) fn can_change_minecraft_skin(&self) -> bool {
        !self.skins.busy
            && self.accounts.active().is_some_and(|a| {
                a.is_microsoft() && matches!(self.skins.account.get(&a.id), Some(Ok(_)))
            })
    }
}

/// A soft spotlight and floor shadow behind the preview.
fn stage(painter: &egui::Painter, rect: Rect, p: &Palette) {
    painter.rect_filled(
        rect,
        CornerRadius::same(12),
        lerp_color(p.bg, p.surface, 0.35),
    );
    let glow = Color32::from_rgba_unmultiplied(p.accent.r(), p.accent.g(), p.accent.b(), 14);
    for r in [150.0, 115.0, 80.0] {
        painter.circle_filled(rect.center() - vec2(0.0, 20.0), r, glow);
    }
    let floor = Rect::from_center_size(
        pos2(rect.center().x, rect.bottom() - 34.0),
        vec2(150.0, 22.0),
    );
    painter.add(egui::Shape::ellipse_filled(
        floor.center(),
        floor.size() / 2.0,
        Color32::from_black_alpha(70),
    ));
    painter.rect_stroke(
        rect,
        CornerRadius::same(12),
        Stroke::new(1.0, p.card_stroke),
        StrokeKind::Inside,
    );
}

/// One line of the Equipped list; true when its × was clicked.
/// An on/off switch.
fn switch(ui: &mut egui::Ui, p: &Palette, on: bool) -> egui::Response {
    let (rect, response) = ui.allocate_exact_size(vec2(34.0, 18.0), Sense::click());
    let t = ui.ctx().animate_bool(response.id, on);
    let fill = p.surface_hover.lerp_to_gamma(p.accent, t);
    ui.painter().rect_filled(rect, CornerRadius::same(9), fill);
    let x = egui::lerp(rect.left() + 9.0..=rect.right() - 9.0, t);
    ui.painter()
        .circle_filled(pos2(x, rect.center().y), 7.0, Color32::WHITE);
    response.on_hover_cursor(egui::CursorIcon::PointingHand)
}

fn equipped_row(ui: &mut egui::Ui, p: &Palette, what: &str, name: &str, removable: bool) -> bool {
    let mut clicked = false;
    ui.horizontal(|ui| {
        ui.add_sized(
            [70.0, 20.0],
            egui::Label::new(RichText::new(what).small().color(p.muted)),
        );
        ui.label(RichText::new(name).color(p.text));
        if removable {
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                clicked =
                    widgets::icon_button(ui, p, Icon::Close, t!("skins.take_it_off")).clicked();
            });
        }
    });
    clicked
}

/// A category in the rail: name, count, highlighted while picked.
fn rail_row(
    ui: &mut egui::Ui,
    p: &Palette,
    name: &str,
    count: Option<usize>,
    selected: bool,
) -> bool {
    let (rect, response) = ui.allocate_exact_size(vec2(RAIL_W, RAIL_ROW), Sense::click());
    let hover = ui
        .ctx()
        .animate_bool(response.id.with("h"), response.hovered());
    let fill = if selected {
        Color32::from_rgba_unmultiplied(p.accent.r(), p.accent.g(), p.accent.b(), 38)
    } else {
        // (lerp_color is opaque: it would turn "no fill" black.)
        p.surface_hover.gamma_multiply(0.8 * hover)
    };
    ui.painter().rect_filled(rect, CornerRadius::same(8), fill);
    if selected {
        let bar = Rect::from_min_size(rect.min + vec2(0.0, 8.0), vec2(3.0, rect.height() - 16.0));
        ui.painter()
            .rect_filled(bar, CornerRadius::same(2), p.accent);
    }
    let color = if selected {
        p.text
    } else {
        lerp_color(p.muted, p.text, hover)
    };
    ui.painter().text(
        pos2(rect.left() + 14.0, rect.center().y),
        Align2::LEFT_CENTER,
        name,
        FontId::proportional(14.0),
        color,
    );
    if let Some(n) = count {
        ui.painter().text(
            pos2(rect.right() - 10.0, rect.center().y),
            Align2::RIGHT_CENTER,
            n.to_string(),
            FontId::proportional(12.0),
            p.muted,
        );
    }
    response
        .on_hover_cursor(egui::CursorIcon::PointingHand)
        .clicked()
}

/// How many cosmetics each rail category holds: legacy ones all under Legacy, the rest under
/// their slot; an id that is both a mesh and a cuboid counts once.
pub(super) fn section_counts(catalog: &CosmeticCatalog) -> HashMap<Section, usize> {
    let mut counts = HashMap::new();
    let mut seen = HashSet::new();
    let meshes = catalog
        .meshes
        .iter()
        .map(|(item, _)| (&item.id, &item.slot, item.legacy));
    let cuboids = catalog.items.iter().map(|asset| {
        let item = &asset.item;
        (&item.id, &item.slot, item.legacy)
    });
    for (id, slot, legacy) in meshes.chain(cuboids) {
        if seen.insert(id) {
            *counts
                .entry(Section::for_cosmetic(slot, legacy))
                .or_default() += 1;
        }
    }
    counts
}

/// The slot a catalog slot name belongs to (unknown ones count as body).
pub(super) fn slot_key(slot: &str) -> &'static str {
    SLOTS.into_iter().find(|s| *s == slot).unwrap_or("body")
}

/// Words for a cosmetic slot.
pub(super) fn slot_name(slot: &str) -> &'static str {
    match slot {
        "head" => t!("skins.head"),
        "face" => t!("skins.face"),
        "back" => t!("skins.back"),
        "cape" => t!("skins.capes_3d"),
        "aura" => t!("skins.auras"),
        "shoulders" => t!("skins.shoulders"),
        "arms" => t!("skins.arms"),
        _ => t!("skins.body"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lock_overlay_keeps_equipped_below_preview() {
        for size in [
            vec2(640.0, 360.0),
            vec2(1024.0, 576.0),
            vec2(1920.0, 1080.0),
        ] {
            let ctx = egui::Context::default();
            let output = ctx.run_ui(
                egui::RawInput {
                    screen_rect: Some(Rect::from_min_size(egui::Pos2::ZERO, size)),
                    ..Default::default()
                },
                |ui| {
                    theme::card(&theme::DARK).show(ui, |ui| {
                        ui.set_width(PREVIEW_W);
                        egui::ScrollArea::vertical()
                            .auto_shrink([false, true])
                            .show(ui, |ui| {
                                ui.vertical(|ui| {
                                    let (preview, _) = ui.allocate_exact_size(
                                        vec2(PREVIEW_W, PREVIEW_H),
                                        Sense::click_and_drag(),
                                    );
                                    let before = ui.cursor();
                                    for icon in [Icon::Lock, Icon::Unlock] {
                                        let lock = preview_lock_button(
                                            ui,
                                            preview,
                                            &theme::DARK,
                                            icon,
                                            "Rotation",
                                        );
                                        assert!(preview.contains_rect(lock.rect));
                                        assert_eq!(ui.cursor(), before);
                                    }
                                    ui.add_space(10.0);
                                    let equipped = ui.label("Equipped");
                                    assert!(equipped.rect.top() >= preview.bottom() + 10.0);
                                });
                            });
                    });
                },
            );
            output.drop_without_applying_deltas();
        }
    }

    #[test]
    fn auto_turn_waits_after_a_drag_and_never_runs_locked() {
        assert!(auto_turn_step(false, 10.0, 0.0, 0.016) > 0.0);
        assert_eq!(auto_turn_step(false, 2.0, 0.0, 0.016), 0.0, "just dragged");
        assert_eq!(
            auto_turn_step(false, 10.0, -1.0, 0.016),
            0.0,
            "devshot still"
        );
        assert_eq!(auto_turn_step(true, 10.0, 0.0, 0.016), 0.0, "locked");
    }
}
