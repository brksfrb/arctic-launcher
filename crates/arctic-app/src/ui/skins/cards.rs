//! The lists of the Cosmetics tab: skins (your library and the gallery),
//! capes and each cosmetic slot, as cards. Pointing at a card tries it on
//! in the preview ([`Hover`]); clicking wears it (again: takes it off).

use crate::skin_tasks::CuboidAsset;
use arctic_core::cosmetic_models::Mesh;
use arctic_core::cosmetics::{CapeChoice, FIT_FORWARD, FIT_UP, Fit};
use arctic_core::skins::{SkinEntry, Variant};
use eframe::egui::{
    self, Align2, Color32, CornerRadius, FontId, Rect, RichText, Sense, pos2, vec2,
};

use super::model::{self, Pose};
use super::{CapesView, Hover, Section, SkinsView};
use crate::app::ArcticApp;
use crate::art::icons::Icon;
use crate::art::lerp_color;
use crate::theme::Palette;
use crate::widgets;
use crate::{t, tf};
const SKIN_CARD: [f32; 2] = [132.0, 176.0];
const CAPE_CARD: [f32; 2] = [112.0, 168.0];
const COSMETIC_CARD: [f32; 2] = [150.0, 170.0];
pub(super) const GAP: f32 = 12.0;
/// A card's fixed three-quarter angle; the one pointed at turns.
const CARD_YAW: f32 = 0.65;
const TURN_SPEED: f64 = 1.4;

/// What happened to an Arctic cape card this frame.
#[derive(Default)]
pub(super) struct PresetClick {
    pub hovered: Option<String>,
    pub pick: Option<(Option<CapeChoice>, Option<String>)>,
    pub blocked: bool,
    /// The card itself, for the menu.
    pub card: Option<egui::Response>,
}

impl ArcticApp {
    // ---- Headers -------------------------------------------------------------------

    /// A list's title, a line about it and (optionally) the search box.
    fn list_header(&mut self, ui: &mut egui::Ui, title: &str, about: &str, search: bool) {
        let p = self.palette();
        ui.horizontal(|ui| {
            ui.vertical(|ui| {
                ui.label(RichText::new(title).size(20.0).strong().color(p.text));
                ui.label(RichText::new(about).small().color(p.muted));
            });
            if search {
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    ui.add(
                        widgets::text_field(&mut self.skins.search)
                            .hint_text(t!("skins.search"))
                            .desired_width(200.0),
                    );
                });
            }
        });
        ui.add_space(12.0);
    }

    fn matches_search(&self, name: &str) -> bool {
        let q = self.skins.search.trim();
        q.is_empty() || name.to_lowercase().contains(&q.to_lowercase())
    }

    // ---- Skins ---------------------------------------------------------------------

    /// Everything above the cards: title, search, tabs, the player-name and gallery search rows.
    pub(super) fn skins_header(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let library = self.skins.view == SkinsView::Library;
        let (title, about) = if library {
            (
                t!("skins.skins"),
                t!("skins.arctic_players_see_the_skin_you_pick_here"),
            )
        } else {
            (
                t!("skins.skin_gallery"),
                t!("skins.skins_arctic_players_have_shared_free_for"),
            )
        };
        self.list_header(ui, title, about, library);
        if library {
            // Wraps instead of overlapping when the window is narrow.
            ui.horizontal_wrapped(|ui| {
                if widgets::icon_button(ui, p, Icon::Folder, t!("skins.open_skins_folder"))
                    .clicked()
                {
                    let dir = self.skins_dir();
                    let _ = std::fs::create_dir_all(&dir);
                    let _ = open::that_detached(&dir);
                }
            });
            ui.add_space(10.0);
        }
        self.review_banner(ui);
        match self.skins.view {
            SkinsView::Library => self.library_header(ui),
            SkinsView::Gallery => self.gallery_header(ui),
        }
    }

    /// The skin cards (the part that scrolls).
    pub(super) fn skins_body(&mut self, ui: &mut egui::Ui) {
        match self.skins.view {
            SkinsView::Library => self.library_body(ui),
            SkinsView::Gallery => self.gallery_body(ui),
        }
    }

    fn library_header(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        crate::widgets::row(ui, |ui| {
            let field = ui.add(
                widgets::text_field(&mut self.skins.player_name)
                    .hint_text(t!("skins.copy_a_players_skin_by_name"))
                    .char_limit(16)
                    .desired_width(240.0),
            );
            let enter = field.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
            let ready = !self.skins.player_name.trim().is_empty() && !self.skins.looking_up;
            let get = ui
                .add_enabled_ui(ready, |ui| {
                    crate::widgets::button(ui, p, None, t!("skins.get"), false)
                })
                .inner;
            if ready && (get.clicked() || enter) {
                self.skins.looking_up = true;
                self.tasks
                    .player_skin(self.skins.player_name.trim().to_owned());
            }
            if self.skins.looking_up {
                ui.spinner();
            }
        });
        self.rename_row(ui);
        ui.add_space(10.0);
    }

    fn library_body(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let entries: Vec<SkinEntry> = self
            .skins
            .library
            .skins
            .clone()
            .into_iter()
            .filter(|e| self.matches_search(&e.name))
            .collect();
        let current = self.current_look();
        let can_wear = self.arctic_state().is_some();
        let worn_hash = self
            .arctic_state()
            .and_then(|s| s.look.skin.clone())
            .filter(|_| self.skins.trying.skin.is_none());
        let trying_key = match &self.skins.trying.skin {
            Some(Some((key, _))) => Some(key.clone()),
            _ => None,
        };
        let mut wear: Option<SkinEntry> = None;
        let mut stop = false;
        let mut blocked = false;
        ui.horizontal_wrapped(|ui| {
            ui.spacing_mut().item_spacing = vec2(GAP, GAP);
            // Your Minecraft skin: wearing it means no Arctic skin.
            let mc_key = if current.arctic_skin || current.skin_key.is_none() {
                self.skin_png("mc").map(|_| "mc".to_owned())
            } else {
                current.skin_key.clone()
            };
            let key = mc_key.as_deref().unwrap_or(super::MANNEQUIN);
            if self.matches_search(t!("skins.minecraft_skin")) {
                let tile = self.skin_tile(
                    ui,
                    key,
                    t!("skins.minecraft_skin"),
                    None,
                    !current.arctic_skin,
                );
                let tile =
                    tile.on_hover_text(t!("skins.your_own_minecraft_skin_for_arctic_players"));
                if mc_key.is_some() {
                    card_menu(ui, p, &tile, |ui| {
                        self.skin_download_item(ui, key, t!("skins.minecraft_skin"));
                    });
                }
                if tile.clicked() && current.arctic_skin {
                    if can_wear {
                        stop = true;
                    } else {
                        blocked = true;
                    }
                }
            }
            // Adding one sits with the skins, where you look for it.
            if add_card(ui, p, SKIN_CARD, t!("skins.add_skin"))
                .on_hover_text(t!("skins.a_png_skin_file_64_64_or_64_32_you_can_also"))
                .clicked()
            {
                self.tasks.pick_skin_file();
            }
            for e in &entries {
                let worn = trying_key.as_deref() == Some(format!("lib:{}", e.id).as_str())
                    || (worn_hash.is_some() && self.library_hash(&e.id) == worn_hash);
                let tile =
                    self.skin_tile(ui, &format!("lib:{}", e.id), &e.name, Some(e.variant), worn);
                if tile.clicked() && !worn {
                    if can_wear {
                        wear = Some(e.clone());
                    } else {
                        blocked = true;
                    }
                }
                card_menu(ui, p, &tile, |ui| self.skin_menu(ui, e));
            }
        });
        if stop {
            self.stop_wearing_skin();
        }
        if let Some(entry) = wear {
            self.wear_skin(&entry);
        }
        if blocked {
            self.explain_wear_blocked();
        }
        ui.add_space(8.0);
        if self.skins.library.skins.is_empty() {
            ui.label(
                RichText::new(t!("skins.drop_png_skin_files_here_add_one_with_the"))
                    .small()
                    .color(p.muted),
            );
        }
    }

    /// Renaming a library skin (started from its right-click menu).
    fn rename_row(&mut self, ui: &mut egui::Ui) {
        let Some((id, mut name)) = self.skins.renaming.clone() else {
            return;
        };
        let p = self.palette();
        ui.add_space(6.0);
        crate::widgets::row(ui, |ui| {
            ui.label(t!("skins.name"));
            let field = ui.add(
                widgets::text_field(&mut name)
                    .char_limit(48)
                    .desired_width(240.0),
            );
            let enter = field.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
            let save = crate::widgets::button(ui, p, None, t!("skins.save"), false).clicked();
            let cancel = crate::widgets::button(ui, p, None, t!("skins.cancel"), false).clicked();
            if save || enter {
                let trimmed = name.trim().to_owned();
                if !trimmed.is_empty() {
                    self.update_skin(&id, |e| e.name = trimmed);
                }
                self.skins.renaming = None;
            } else if cancel {
                self.skins.renaming = None;
            } else {
                self.skins.renaming = Some((id, name));
                if !field.has_focus() && !field.lost_focus() {
                    field.request_focus();
                }
            }
        });
    }

    /// A library skin's right-click menu.
    fn skin_menu(&mut self, ui: &mut egui::Ui, entry: &SkinEntry) {
        let id = entry.id.clone();
        if ui.button(t!("skins.rename")).clicked() {
            self.skins.renaming = Some((id.clone(), entry.name.clone()));
            ui.close();
        }
        for v in [Variant::Classic, Variant::Slim] {
            let label = t!(match v {
                Variant::Classic => "skins.classic_arms",
                Variant::Slim => "skins.slim_arms",
            });
            if ui.radio(entry.variant == v, label).clicked() && entry.variant != v {
                self.update_skin(&id, |e| e.variant = v);
                ui.close();
            }
        }
        ui.separator();
        if self.can_change_minecraft_skin()
            && ui
                .button(t!("skins.set_as_minecraft_skin"))
                .on_hover_text(t!("skins.changes_your_real_minecraft_skin_seen_by"))
                .clicked()
        {
            self.set_minecraft_skin(entry);
            ui.close();
        }
        if self.share_button(ui, entry) {
            ui.close();
        }
        self.skin_download_item(ui, &format!("lib:{id}"), &entry.name);
        ui.separator();
        if ui.button(t!("skins.delete")).clicked() {
            self.remove_skin(&id);
            ui.close();
        }
    }

    pub(super) fn skin_download_item(&self, ui: &mut egui::Ui, key: &str, name: &str) {
        if ui.button(t!("skins.download_as_png")).clicked() {
            self.tasks.save_skin_png(
                name.to_owned(),
                self.skin_png(key),
                key.strip_prefix("gal:").map(str::to_owned),
            );
            ui.close();
        }
    }

    /// A skin card: the skin in 3D and its name, outlined while worn.
    /// Pointing at it tries it on.
    pub(super) fn skin_tile(
        &mut self,
        ui: &mut egui::Ui,
        key: &str,
        name: &str,
        variant: Option<Variant>,
        worn: bool,
    ) -> egui::Response {
        let p = self.palette();
        let ctx = ui.ctx().clone();
        let (rect, response) = ui.allocate_exact_size(SKIN_CARD.into(), Sense::click());
        let hover = card_back(ui, p, rect, &response);
        let model_rect = Rect::from_min_size(
            rect.min + vec2(10.0, 10.0),
            vec2(rect.width() - 20.0, rect.height() - 44.0),
        );
        let now = ui.input(|i| i.time);
        if let Some(tex) = self.skin_texture(&ctx, key) {
            let variant = variant.unwrap_or(tex.guessed);
            let yaw = if response.hovered() {
                CARD_YAW + ((now * TURN_SPEED).sin() as f32) * 0.5
            } else {
                CARD_YAW * 0.6
            };
            model::paint(
                ui.painter(),
                model_rect,
                tex.handle.id(),
                variant,
                tex.overlay,
                None,
                &[],
                &[],
                Pose {
                    yaw,
                    pitch: 0.1,
                    swing: 0.0,
                },
            );
            if response.hovered() {
                self.skins.hover_skin(key, variant);
                ctx.request_repaint();
            }
        }
        card_label(
            ui,
            p,
            rect,
            name,
            worn.then_some(t!("skins.wearing")),
            hover,
        );
        worn_frame(ui, p, rect, worn);
        response.on_hover_cursor(egui::CursorIcon::PointingHand)
    }

    // ---- Capes ---------------------------------------------------------------------

    pub(super) fn capes_header(&mut self, ui: &mut egui::Ui) {
        if self.skins.capes_view == CapesView::Gallery {
            self.list_header(
                ui,
                t!("skins.cape_gallery"),
                t!("skins.capes_arctic_players_have_shared_free_for"),
                false,
            );
            self.cape_review_banner(ui);
            self.cape_gallery_header(ui);
        } else {
            self.list_header(
                ui,
                t!("skins.capes"),
                t!("skins.arctic_players_see_an_arctic_cape_without"),
                false,
            );
            self.cape_review_banner(ui);
        }
    }

    pub(super) fn capes_body(&mut self, ui: &mut egui::Ui) {
        if self.skins.capes_view == CapesView::Gallery {
            self.cape_gallery_body(ui);
        } else {
            let top = ui.cursor().top();
            self.arctic_capes(ui);
            self.minecraft_capes(ui);
            // The OptiFine group rests on the panel's bottom edge when there is room left over;
            // otherwise it simply follows the capes and the panel scrolls. The group's own
            // height is last frame's (it settles after one repaint); the filler never makes the
            // content taller than the viewport (one spacing and a little slack stay free).
            let id = egui::Id::new("optifine_section_height");
            let last: f32 = ui.data(|d| d.get_temp(id)).unwrap_or(0.0);
            if last > 0.0 {
                let used = ui.cursor().top() - top;
                let slack = ui.spacing().item_spacing.y + 2.0;
                let gap = ui.clip_rect().height() - used - last - slack;
                if gap > 0.0 {
                    ui.add_space(gap);
                }
            }
            let start = ui.cursor().top();
            self.optifine_capes(ui);
            let height = ui.cursor().top() - start;
            if (height - last).abs() > 0.5 {
                ui.data_mut(|d| d.insert_temp(id, height));
                ui.ctx().request_repaint();
            }
        }
    }

    /// OptiFine capes of the accounts in this launcher: one click wears it as an Arctic cape, so
    /// Arctic players see it, OptiFine or not.
    fn optifine_capes(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let mut names: Vec<String> = self
            .accounts
            .accounts
            .iter()
            .map(|a| a.username.clone())
            .collect();
        for name in &self.skins.optifine_manual {
            if !names.contains(name) {
                names.push(name.clone());
            }
        }
        for name in &names {
            if self.skins.optifine_asked.insert(name.clone()) {
                self.tasks.optifine_cape(name.clone());
            }
        }
        section_label(ui, p, t!("skins.optifine_capes_from_your_accounts"));
        let found: Vec<(String, Vec<u8>)> = names
            .iter()
            .filter_map(|n| match self.skins.optifine.get(n) {
                Some(Ok(Some(png))) => Some((n.clone(), png.clone())),
                _ => None,
            })
            .collect();
        let mut pick: Option<Vec<u8>> = None;
        let mut blocked = false;
        if found.is_empty() {
            ui.label(
                RichText::new(t!("skins.no_optifine_cape_found_for_your_accounts")).color(p.muted),
            );
        } else {
            let worn_cape = self.catalog_state().and_then(|s| s.look.cape.clone());
            let can_wear = self.arctic_state().is_some();
            let ctx = ui.ctx().clone();
            let now = ui.input(|i| i.time);
            ui.horizontal_wrapped(|ui| {
                ui.spacing_mut().item_spacing = vec2(GAP, GAP);
                for (name, png) in &found {
                    let key = format!("ofcape:{name}");
                    let tex = self.cape_card_texture(&ctx, &key, None, now);
                    let hash = arctic_core::cosmetics::texture_hash(png);
                    let active = worn_cape.as_deref() == Some(hash.as_str());
                    let r = cape_card(ui, p, tex, Icon::Close, name, None, active);
                    if r.clicked() && !active {
                        if can_wear {
                            pick = Some(png.clone());
                        } else {
                            blocked = true;
                        }
                    }
                }
            });
        }
        ui.add_space(6.0);
        let mut look_up = false;
        ui.horizontal(|ui| {
            let edit = ui.add(
                widgets::text_field(&mut self.skins.optifine_name)
                    .hint_text(t!("skins.look_up_another_name"))
                    .char_limit(16)
                    .desired_width(180.0),
            );
            let enter = edit.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
            if widgets::field_button(ui, p, t!("skins.look_up"), false).clicked() || enter {
                look_up = true;
            }
        });
        if look_up {
            let name = self.skins.optifine_name.trim().to_owned();
            if !name.is_empty() {
                self.skins.optifine_name.clear();
                if !self.skins.optifine_manual.contains(&name) {
                    self.skins.optifine_manual.push(name.clone());
                }
                // Asked again, so a miss shows its note even for a name asked before.
                self.skins.optifine_asked.insert(name.clone());
                self.tasks.optifine_cape(name);
            }
        }
        ui.add_space(12.0);
        if let Some(png) = pick {
            self.wear_cape_image(png);
        }
        if blocked {
            self.explain_wear_blocked();
        }
    }

    /// No cape, your own image, the ones you made, and the cape you are wearing (an Arctic or
    /// gallery cape shows as one selected card). The Arctic capes are in the Cape gallery.
    fn arctic_capes(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let Some(state) = self.catalog_state() else {
            ui.label(RichText::new(t!("skins.arctic_capes_are_loading")).color(p.muted));
            return;
        };
        let all_presets = state.presets.clone();
        let worn_cape = state.look.cape.clone();
        let can_wear = self.arctic_state().is_some();
        let ctx = ui.ctx().clone();
        let worn = match &self.skins.trying.cape {
            Some(Some(key)) => super::cape_hash(key).map(str::to_owned),
            Some(None) => None,
            None => worn_cape,
        };
        let now = ui.input(|i| i.time);
        let mut pick: Option<(Option<CapeChoice>, Option<String>)> = None;
        let mut upload = false;
        let mut blocked = false;
        ui.horizontal_wrapped(|ui| {
            ui.spacing_mut().item_spacing = vec2(GAP, GAP);
            let r = cape_card(
                ui,
                p,
                None,
                Icon::Close,
                t!("skins.no_cape"),
                None,
                worn.is_none(),
            );
            if r.hovered() {
                self.skins.hover = Some(Hover::Cape(None));
            }
            if r.clicked() && worn.is_some() {
                if can_wear {
                    pick = Some((None, None));
                } else {
                    blocked = true;
                }
            }
            let mut hovered_card = None;
            // Your own, up front: add one, then the ones you've added (newest first).
            if can_wear {
                let r = add_card(ui, p, CAPE_CARD, t!("skins.your_own"))
                    .on_hover_text(t!("skins.crop_any_image_or_gif_into_a_cape"));
                if r.clicked() {
                    upload = true;
                }
            }
            let mut wear_own = None;
            let mut forget_own = None;
            let own = self.skins.own_capes.clone();
            for (i, hash) in own.iter().enumerate() {
                let key = format!("acape:{hash}");
                let tex = self.cape_card_texture(&ctx, &key, None, now);
                let active = worn.as_deref() == Some(hash.as_str());
                let r = cape_card(
                    ui,
                    p,
                    tex,
                    Icon::Close,
                    &tf!("skins.your_cape", i = own.len() - i),
                    None,
                    active,
                );
                if r.hovered() {
                    self.skins.hover = Some(Hover::Cape(Some(key.clone())));
                    hovered_card = Some(key.clone());
                }
                if r.clicked() && !active {
                    if can_wear {
                        wear_own = Some(hash.clone());
                    } else {
                        blocked = true;
                    }
                }
                card_menu(ui, p, &r, |ui| {
                    if self.cape_gallery_share_button(ui, hash) {
                        ui.close();
                    }
                    if ui.button(t!("skins.remove_from_my_capes")).clicked() {
                        forget_own = Some(hash.clone());
                        ui.close();
                    }
                });
            }
            // The worn cape when it is an Arctic one, or from the gallery or another PC: shown
            // selected, though it is not in the list above.
            if let Some(hash) = worn.as_ref().filter(|h| !own.iter().any(|o| o == *h)) {
                if let Some(preset) = all_presets.iter().find(|p| p.is_texture(hash)) {
                    let click = self.preset_card(ui, &ctx, now, preset, worn.as_deref(), can_wear);
                    hovered_card = click.hovered.or_else(|| hovered_card.take());
                    pick = click.pick.or_else(|| pick.take());
                    blocked |= click.blocked;
                } else {
                    let key = format!("acape:{hash}");
                    let tex = self.cape_card_texture(&ctx, &key, None, now);
                    let name = self.worn_cape_name(hash);
                    let r = cape_card(ui, p, tex, Icon::Close, &name, None, true);
                    if r.hovered() {
                        self.skins.hover = Some(Hover::Cape(Some(key.clone())));
                        hovered_card = Some(key);
                    }
                }
            }
            if let Some(hash) = wear_own {
                self.wear_own_cape(&hash);
            }
            if let Some(hash) = forget_own {
                self.forget_own_cape(&hash);
            }
            self.skins.animating = hovered_card;
        });
        ui.add_space(12.0);
        if upload {
            self.tasks
                .pick_cape_file(ui.ctx().input(|i| i.max_texture_side));
        }
        if let Some((choice, key)) = pick {
            self.set_arctic_cape(choice, key);
        }
        if blocked {
            self.explain_wear_blocked();
        }
    }

    /// The name shown on the worn cape's card when it is not an Arctic cape or one of yours: the
    /// gallery's name for it when it is listed, else "Your cape".
    fn worn_cape_name(&self, hash: &str) -> String {
        self.skins
            .cape_gallery
            .name_of(hash)
            .unwrap_or_else(|| t!("skins.your_cape_2").to_owned())
    }

    /// One Arctic cape card (used by the Cape gallery's Arctic section and for the worn cape):
    /// capes that can animate carry a small animation icon; the Animate switch is in the
    /// Equipped card. What was pointed at or clicked comes back.
    pub(super) fn preset_card(
        &mut self,
        ui: &mut egui::Ui,
        ctx: &egui::Context,
        now: f64,
        preset: &arctic_core::cosmetics::Preset,
        worn: Option<&str>,
        can_wear: bool,
    ) -> PresetClick {
        let p = self.palette();
        let mut out = PresetClick::default();
        let animate_on = !self.settings.capes_still.contains(&preset.id);
        let shown = match (&preset.still, animate_on) {
            (Some(still), false) if preset.animated() => still.clone(),
            _ => preset.texture.clone(),
        };
        let key = format!("acape:{shown}");
        let tex = self.cape_card_texture(ctx, &key, preset.still.as_deref(), now);
        let active = worn.is_some_and(|h| preset.is_texture(h));
        let r = cape_card(ui, p, tex, Icon::Close, &preset.name, None, active);
        if preset.has_still() {
            animation_badge(ui, p, r.rect, animate_on);
        }
        if r.hovered() {
            self.skins.hover = Some(Hover::Cape(Some(key.clone())));
            out.hovered = Some(key.clone());
        }
        if r.clicked() && !active {
            if can_wear {
                out.pick = Some((Some(preset.choice(animate_on)), Some(key)));
            } else {
                out.blocked = true;
            }
        }
        out.card = Some(r);
        out
    }

    /// Official Minecraft capes the account owns (Microsoft only).
    fn minecraft_capes(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let Some(Ok(state)) = self
            .accounts
            .active()
            .and_then(|a| self.skins.account.get(&a.id))
        else {
            return;
        };
        if state.profile.capes.is_empty() {
            return;
        }
        let capes: Vec<(String, String, bool)> = state
            .profile
            .capes
            .iter()
            .map(|c| (c.id.clone(), c.alias.clone(), c.state == "ACTIVE")) // i18n-ignore
            .collect();
        let none_active = !capes.iter().any(|c| c.2);
        ui.horizontal(|ui| {
            section_label(ui, p, t!("skins.minecraft_capes_seen_by_everyone"));
            if self.skins.busy {
                ui.spinner();
            }
        });
        let ctx = ui.ctx().clone();
        let mut pick: Option<Option<String>> = None;
        ui.horizontal_wrapped(|ui| {
            ui.spacing_mut().item_spacing = vec2(GAP, GAP);
            if cape_card(
                ui,
                p,
                None,
                Icon::Close,
                t!("skins.none"),
                None,
                none_active,
            )
            .clicked()
                && !none_active
            {
                pick = Some(None);
            }
            for (id, alias, active) in &capes {
                let key = format!("mccape:{id}");
                let tex = self.skin_texture(&ctx, &key).map(|t| t.handle.id());
                let r = cape_card(ui, p, tex, Icon::Close, alias, None, *active);
                if r.hovered() {
                    self.skins.hover = Some(Hover::Cape(Some(key)));
                }
                if r.clicked() && !active {
                    pick = Some(Some(id.clone()));
                }
            }
        });
        if let Some(choice) = pick
            && !self.skins.busy
        {
            self.change_minecraft_skin(crate::skin_tasks::SkinChange::Cape(choice));
        }
    }

    // ---- 3D cosmetics --------------------------------------------------------------

    /// These cosmetics' models, with textures (for the preview): the cuboid
    /// ones, the sculpted ones, and a white texel for the sculpted ones that
    /// are painted with vertex colors alone.
    pub(super) fn cosmetic_models(&mut self, ctx: &egui::Context, ids: &[String]) -> WornModels {
        if ids.is_empty() {
            return WornModels::default();
        }
        let Some(entries) = self.cosmetic_catalog().map(|state| {
            cosmetic_entries_matching(state, |id| ids.iter().any(|wanted| wanted == id))
        }) else {
            return WornModels::default();
        };
        let fits = self.current_fits();
        let mut out = WornModels::default();
        for entry in entries {
            if !ids.contains(&entry.id) {
                continue;
            }
            let fit = fits.get(&entry.id).copied().unwrap_or_default();
            match entry.shape {
                Shape3d::Cuboid(asset) => {
                    if let Some(cuboid) = self.cuboid_preview(ctx, asset, fit) {
                        out.cuboids.push(cuboid);
                    }
                }
                Shape3d::Mesh { mesh, hash } => {
                    let textures = self.mesh_textures(ctx, &hash, mesh.images.len());
                    out.meshes.push((mesh, textures, fit));
                }
            }
        }
        out.white = self
            .skin_texture(ctx, super::WHITE)
            .map_or(egui::TextureId::default(), |t| t.handle.id());
        out
    }

    fn cuboid_preview(
        &mut self,
        ctx: &egui::Context,
        asset: CuboidAsset,
        fit: Fit,
    ) -> Option<WornCuboid> {
        let texture = self
            .skin_texture(ctx, &format!("acos:{}", asset.item.texture))?
            .handle
            .id();
        let glow = asset.item.glow.as_ref().and_then(|hash| {
            self.skin_texture(ctx, &format!("acos:{hash}"))
                .map(|t| t.handle.id())
        });
        Some(WornCuboid {
            asset,
            texture,
            glow,
            fit,
        })
    }

    /// The textures embedded in a mesh cosmetic (a gap where one isn't ready).
    fn mesh_textures(
        &mut self,
        ctx: &egui::Context,
        hash: &str,
        count: usize,
    ) -> Vec<egui::TextureId> {
        (0..count)
            .map(|i| {
                self.skin_texture(ctx, &format!("amesh:{hash}:{i}"))
                    .map_or(egui::TextureId::default(), |t| t.handle.id())
            })
            .collect()
    }

    /// The category's cosmetics: pointing at one tries it on, clicking wears it
    /// (replacing what's in that slot) or takes it off.
    pub(super) fn cosmetics_header(&mut self, ui: &mut egui::Ui, title: &str) {
        let hint = match self.wear_blocked() {
            None => {
                t!("skins.one_per_slot_point_at_one_to_try_it_on_click")
            }
            // An account is there, the look isn't: say so instead of asking for an account again.
            Some(_) if self.accounts.active().is_some() => {
                t!("skins.point_at_one_to_try_it_on_wearing_needs_your")
            }
            Some(_) => t!("skins.point_at_one_to_try_it_on_add_an_account_to"),
        };
        self.list_header(ui, title, hint, true);
    }

    pub(super) fn cosmetics_body(&mut self, ui: &mut egui::Ui, section: Section) {
        let p = self.palette();
        let Some(entries) = self.cosmetic_catalog().map(cosmetic_entries) else {
            if self.skins.cosmetic_catalog.error.is_none() {
                ui.label(RichText::new(t!("skins.cosmetics_are_loading")).color(p.muted));
            }
            return;
        };
        let can_wear = self.arctic_state().is_some();
        let ctx = ui.ctx().clone();
        let now = ui.input(|i| i.time);
        let worn_ids = self.worn_ids();
        let items: Vec<&Entry3d> = entries
            .iter()
            .filter(|e| e.section() == section && self.matches_search(&e.name))
            .collect();
        if items.is_empty() {
            ui.label(RichText::new(t!("skins.nothing_here_yet")).color(p.muted));
            return;
        }
        for on in items.iter().filter(|e| worn_ids.contains(&e.id)) {
            self.fit_controls(ui, &on.slot, &on.id, &on.name);
        }
        let mut pick: Option<Vec<String>> = None;
        let mut blocked = false;
        ui.horizontal_wrapped(|ui| {
            ui.spacing_mut().item_spacing = vec2(GAP, GAP);
            for entry in items {
                let worn = worn_ids.contains(&entry.id);
                let still = match &entry.shape {
                    Shape3d::Cuboid(asset) => CardModel::Cuboid(
                        self.cuboid_preview(&ctx, asset.clone(), Fit::default())
                            .map(Box::new),
                    ),
                    Shape3d::Mesh { mesh, hash } => {
                        let textures = self.mesh_textures(&ctx, hash, mesh.images.len());
                        let white = self
                            .skin_texture(&ctx, super::WHITE)
                            .map_or(egui::TextureId::default(), |t| t.handle.id());
                        CardModel::Mesh(mesh.clone(), textures, white)
                    }
                };
                let r = cosmetic_card(ui, p, &still, &entry.name, worn, now);
                if r.hovered() {
                    self.skins.hover = Some(Hover::Cosmetics(wear_after(
                        &entries, &worn_ids, entry, worn,
                    )));
                    ctx.request_repaint();
                }
                if r.clicked() {
                    if can_wear {
                        pick = Some(wear_after(&entries, &worn_ids, entry, worn));
                    } else {
                        blocked = true;
                    }
                }
            }
        });
        if let Some(ids) = pick {
            self.set_cosmetics(ids);
        }
        if blocked {
            self.explain_wear_blocked();
        }
    }
}

impl ArcticApp {
    /// How the worn cosmetic of a slot sits: moved on the face (eyes differ from skin to skin),
    /// or on the other shoulder.
    fn fit_controls(&mut self, ui: &mut egui::Ui, slot: &str, id: &str, name: &str) {
        let p = self.palette();
        let fit = self.current_fits().get(id).copied().unwrap_or_default();
        let mut next = fit;
        match slot {
            "face" => {
                widgets::row(ui, |ui| {
                    ui.label(RichText::new(tf!("skins.fit", name = name)).color(p.text));
                    ui.add_space(8.0);
                    let step = |ui: &mut egui::Ui, label: &str, enabled: bool| {
                        ui.add_enabled_ui(enabled, |ui| widgets::button(ui, p, None, label, false))
                            .inner
                            .clicked()
                    };
                    if step(ui, "Up", fit.up < FIT_UP) {
                        next.up += 1;
                    }
                    if step(ui, t!("skins.down"), fit.up > -FIT_UP) {
                        next.up -= 1;
                    }
                    if step(ui, t!("skins.closer"), fit.forward < FIT_FORWARD) {
                        next.forward += 1;
                    }
                    if step(ui, t!("skins.farther"), fit.forward > -FIT_FORWARD) {
                        next.forward -= 1;
                    }
                    if step(ui, t!("skins.reset"), !fit.is_default()) {
                        next = Fit::default();
                    }
                });
                ui.label(
                    RichText::new(t!("skins.moves_it_half_a_pixel_at_a_time_to_sit_on"))
                        .small()
                        .color(p.muted),
                );
            }
            "shoulders" => {
                let mut other = fit.mirror;
                widgets::row(ui, |ui| {
                    if widgets::switch(ui, p, &mut other).changed() {
                        next.mirror = other;
                    }
                    ui.label(
                        RichText::new(tf!("skins.on_the_other_shoulder", name = name))
                            .color(p.text),
                    );
                });
            }
            _ => return,
        }
        ui.add_space(10.0);
        if next != fit {
            self.set_fit(id, next);
        }
    }
}

// ---- Card pieces -------------------------------------------------------------------

/// Keep the menu button above the card in egui's hit test so only one handles the click.
pub(super) fn card_menu(
    ui: &egui::Ui,
    p: &Palette,
    card: &egui::Response,
    menu: impl FnOnce(&mut egui::Ui),
) {
    let rect = Rect::from_min_size(card.rect.right_top() + vec2(-36.0, 4.0), vec2(32.0, 32.0));
    let label = t!("skins.card_options");
    let button = ui
        .interact(rect, card.id.with("options"), Sense::click())
        .on_hover_cursor(egui::CursorIcon::PointingHand)
        .on_hover_text(label);
    button.widget_info(|| {
        egui::WidgetInfo::labeled(egui::WidgetType::Button, button.enabled(), label)
    });

    let active = button.hovered() || button.has_focus();
    if active {
        ui.painter().rect_filled(rect, 8.0, p.surface_hover);
    }
    let color = if active || card.hovered() {
        p.text
    } else {
        p.muted
    };
    for y in [-5.0, 0.0, 5.0] {
        ui.painter()
            .circle_filled(rect.center() + vec2(0.0, y), 1.5, color);
    }

    let secondary_clicked = card.secondary_clicked() || button.secondary_clicked();
    let open = if secondary_clicked {
        Some(egui::SetOpenCommand::Bool(true))
    } else if button.clicked() {
        Some(egui::SetOpenCommand::Toggle)
    } else if card.clicked() {
        Some(egui::SetOpenCommand::Bool(false))
    } else {
        None
    };
    let popup_id = egui::Popup::default_response_id(&button);
    let popup = egui::Popup::menu(&button).open_memory(open);
    let popup = if secondary_clicked || egui::Popup::position_of_id(ui.ctx(), popup_id).is_some() {
        popup.at_pointer_fixed()
    } else {
        popup
    };
    popup.show(menu);
}

/// A card's background; returns how hovered it is (0..1, animated).
fn card_back(ui: &egui::Ui, p: &Palette, rect: Rect, response: &egui::Response) -> f32 {
    let hover = ui
        .ctx()
        .animate_bool(response.id.with("h"), response.hovered());
    let fill = lerp_color(lerp_color(p.bg, p.surface, 0.5), p.surface_hover, hover);
    ui.painter().rect_filled(rect, CornerRadius::same(12), fill);
    hover
}

/// Name (and a small badge like "Wearing") at the bottom of a card.
fn card_label(ui: &egui::Ui, p: &Palette, rect: Rect, name: &str, badge: Option<&str>, hover: f32) {
    let text = lerp_color(p.text, Color32::WHITE, hover * 0.3);
    widgets::text_elided(
        ui.painter(),
        pos2(
            rect.left() + 12.0,
            rect.bottom() - (if badge.is_some() { 34.0 } else { 22.0 }),
        ),
        name,
        FontId::proportional(13.5),
        text,
        rect.width() - 24.0,
    );
    if let Some(badge) = badge {
        ui.painter().text(
            pos2(rect.left() + 12.0, rect.bottom() - 14.0),
            Align2::LEFT_CENTER,
            badge,
            FontId::proportional(11.5),
            p.accent,
        );
    }
}

/// The accent outline on something worn.
fn worn_frame(ui: &egui::Ui, p: &Palette, rect: Rect, worn: bool) {
    if worn {
        ui.painter().rect_stroke(
            rect,
            CornerRadius::same(12),
            egui::Stroke::new(2.0, p.accent),
            egui::StrokeKind::Inside,
        );
    }
}

fn section_label(ui: &mut egui::Ui, p: &Palette, text: &str) {
    ui.label(RichText::new(text.to_uppercase()).small().color(p.muted));
    ui.add_space(4.0);
}

/// The frame to show now; keeps repainting while a cape is animated.
impl ArcticApp {
    /// A cape card's picture: standing still, or the whole animation while it's hovered (the
    /// still picture meanwhile, until the animation has loaded). An animated preset's own still
    /// image (`still`, a single frame) is used when it has one, so the frame stack is only
    /// decoded for the cape being pointed at.
    pub(super) fn cape_card_texture(
        &mut self,
        ctx: &egui::Context,
        key: &str,
        still: Option<&str>,
        now: f64,
    ) -> Option<egui::TextureId> {
        if self.skins.animating.as_deref() == Some(key)
            && let Some(t) = self.skin_texture(ctx, key)
        {
            return Some(animate(ctx, t, now));
        }
        if let Some(still) = still {
            let still_key = format!("acape:{still}");
            if self.skin_png(&still_key).is_some() {
                return self.skin_texture(ctx, &still_key).map(|t| t.handle.id());
            }
        }
        self.skin_texture(ctx, &format!("{key}{}", super::STILL))
            .map(|t| t.handle.id())
    }
}

fn animate(ctx: &egui::Context, texture: &super::SkinTexture, now: f64) -> egui::TextureId {
    if texture.animated() {
        ctx.request_repaint_after(std::time::Duration::from_secs_f64(texture.frame_secs));
    }
    texture.id_at(now)
}

/// A cape card: the cape's back, big, and its name; an icon for "none"
/// or "your own".
/// An empty card with a plus: adds something (a skin, a cape) to the list it starts.
fn add_card(ui: &mut egui::Ui, p: &Palette, size: [f32; 2], name: &str) -> egui::Response {
    let (rect, response) = ui.allocate_exact_size(size.into(), Sense::click());
    let hover = card_back(ui, p, rect, &response);
    let area = Rect::from_min_max(rect.min + vec2(10.0, 12.0), rect.max - vec2(10.0, 48.0));
    let r = Rect::from_center_size(area.center(), vec2(26.0, 26.0));
    crate::art::icons::draw(
        ui.painter(),
        Icon::Plus,
        r,
        lerp_color(p.muted, p.accent, hover),
    );
    card_label(ui, p, rect, name, None, hover);
    response.on_hover_cursor(egui::CursorIcon::PointingHand)
}

pub(super) fn cape_card(
    ui: &mut egui::Ui,
    p: &Palette,
    texture: Option<egui::TextureId>,
    empty_icon: Icon,
    name: &str,
    badge: Option<&str>,
    active: bool,
) -> egui::Response {
    let (rect, response) = ui.allocate_exact_size(CAPE_CARD.into(), Sense::click());
    let hover = card_back(ui, p, rect, &response);
    let area = Rect::from_min_max(rect.min + vec2(10.0, 12.0), rect.max - vec2(10.0, 48.0));
    // The back of the cape is 10×16 (it scales with HD capes).
    let h = area.height().min(area.width() * 1.6);
    let cape = Rect::from_center_size(area.center(), vec2(h / 1.6, h));
    match texture {
        Some(tex) => {
            let uv =
                Rect::from_min_max(pos2(1.0 / 64.0, 1.0 / 32.0), pos2(11.0 / 64.0, 17.0 / 32.0));
            ui.painter().rect_filled(
                cape.translate(vec2(3.0, 4.0)),
                CornerRadius::same(3),
                Color32::from_black_alpha(60),
            );
            ui.painter().image(tex, cape, uv, Color32::WHITE);
        }
        None => {
            let r = Rect::from_center_size(area.center(), vec2(22.0, 22.0));
            crate::art::icons::draw(ui.painter(), empty_icon, r, p.muted);
        }
    }
    let badge = if active {
        Some(t!("skins.wearing"))
    } else {
        badge
    };
    card_label(ui, p, rect, name, badge, hover);
    worn_frame(ui, p, rect, active);
    response.on_hover_cursor(egui::CursorIcon::PointingHand)
}

/// The "this cape can animate" mark in a card's corner: a play button that
/// glows in the accent color while the wearer's Animate switch is on, and
/// goes grey with a slash through it when it is off.
pub(super) fn animation_badge(ui: &egui::Ui, p: &Palette, card: Rect, on: bool) {
    let painter = ui.painter();
    let chip = Rect::from_min_size(card.left_top() + vec2(8.0, 8.0), vec2(20.0, 20.0));
    let round = CornerRadius::same(10);
    painter.rect_filled(
        chip,
        round,
        p.bg.gamma_multiply(if on { 0.92 } else { 0.8 }),
    );
    let ink = if on { p.accent } else { p.muted };
    painter.rect_stroke(
        chip,
        round,
        egui::Stroke::new(1.0, ink.gamma_multiply(if on { 0.85 } else { 0.5 })),
        egui::StrokeKind::Inside,
    );
    let c = chip.center() + vec2(0.7, 0.0);
    let (w, h) = (4.0, 4.5);
    painter.add(egui::Shape::convex_polygon(
        vec![
            pos2(c.x - w * 0.6, c.y - h),
            pos2(c.x - w * 0.6, c.y + h),
            pos2(c.x + w, c.y),
        ],
        ink,
        egui::Stroke::NONE,
    ));
    if !on {
        painter.line_segment(
            [
                chip.left_bottom() + vec2(4.5, -4.5),
                chip.right_top() + vec2(-4.5, 4.5),
            ],
            egui::Stroke::new(1.5, p.muted),
        );
    }
}

/// The 3D cosmetics, sculpted ones first, each once (a cuboid item that also
/// has a sculpted version is listed as the sculpted one).
#[derive(Debug, Clone)]
pub(super) struct Entry3d {
    pub id: String,
    pub name: String,
    pub slot: String,
    legacy: bool,
    pub shape: Shape3d,
}

impl Entry3d {
    fn section(&self) -> Section {
        Section::for_cosmetic(&self.slot, self.legacy)
    }
}

#[derive(Debug, Clone)]
pub(super) enum Shape3d {
    /// The model and the hash of its texture.
    Cuboid(CuboidAsset),
    /// The mesh and the hash it is stored under (its textures are keyed by it).
    Mesh {
        mesh: std::sync::Arc<Mesh>,
        hash: String,
    },
}

/// What you'd wear after clicking `item`: the rest, plus it in its own slot (replacing what
/// that slot held, in whichever tab it was picked), or nothing there when it is taken off.
pub(super) fn wear_after(
    entries: &[Entry3d],
    worn_ids: &[String],
    item: &Entry3d,
    worn: bool,
) -> Vec<String> {
    let slot_of = |id: &String| {
        entries
            .iter()
            .find(|e| &e.id == id)
            .map(|e| e.slot.as_str())
    };
    let mut next: Vec<String> = worn_ids
        .iter()
        .filter(|id| slot_of(id) != Some(item.slot.as_str()))
        .cloned()
        .collect();
    if !worn {
        next.push(item.id.clone());
    }
    next
}

pub(super) fn cosmetic_entries(state: &crate::skin_tasks::CosmeticCatalog) -> Vec<Entry3d> {
    cosmetic_entries_matching(state, |_| true)
}

fn cosmetic_entries_matching(
    state: &crate::skin_tasks::CosmeticCatalog,
    include: impl Fn(&str) -> bool,
) -> Vec<Entry3d> {
    let mut out: Vec<Entry3d> = state
        .meshes
        .iter()
        .filter(|(item, _)| include(&item.id))
        .map(|(item, mesh)| Entry3d {
            id: item.id.clone(),
            name: item.name.clone(),
            slot: item.slot.clone(),
            legacy: item.legacy,
            shape: Shape3d::Mesh {
                mesh: mesh.clone(),
                hash: item.mesh.clone(),
            },
        })
        .collect();
    for asset in &state.items {
        let item = &asset.item;
        if include(&item.id) && !out.iter().any(|e| e.id == item.id) {
            out.push(Entry3d {
                id: item.id.clone(),
                name: item.name.clone(),
                slot: item.slot.clone(),
                legacy: item.legacy,
                shape: Shape3d::Cuboid(asset.clone()),
            });
        }
    }
    out
}

/// What the preview wears: cuboid cosmetics and sculpted ones.
#[derive(Default)]
pub(super) struct WornModels {
    pub cuboids: Vec<WornCuboid>,
    pub meshes: Vec<(std::sync::Arc<Mesh>, Vec<egui::TextureId>, Fit)>,
    pub white: egui::TextureId,
}

pub(super) struct WornCuboid {
    asset: CuboidAsset,
    texture: egui::TextureId,
    glow: Option<egui::TextureId>,
    fit: Fit,
}

impl WornCuboid {
    pub(super) fn preview(&self, time: Option<f64>, swing: f32) -> model::Worn<'_> {
        model::Worn {
            geometry: &self.asset.geometry,
            texture: self.texture,
            glow: self.glow,
            animation: self.asset.animation.as_deref(),
            time,
            swing,
            fit: self.fit,
        }
    }
}

/// What a cosmetic card draws.
enum CardModel {
    Cuboid(Option<Box<WornCuboid>>),
    Mesh(std::sync::Arc<Mesh>, Vec<egui::TextureId>, egui::TextureId),
}

/// A cosmetic card: the model at a three-quarter angle (turning, and
/// moving as its idle animation does, while pointed at), its name, and
/// "Wearing" when worn.
fn cosmetic_card(
    ui: &mut egui::Ui,
    p: &Palette,
    model_to_draw: &CardModel,
    name: &str,
    worn: bool,
    now: f64,
) -> egui::Response {
    let (rect, response) = ui.allocate_exact_size(COSMETIC_CARD.into(), Sense::click());
    let hover = card_back(ui, p, rect, &response);
    let model_rect = Rect::from_min_max(rect.min + vec2(14.0, 12.0), rect.max - vec2(14.0, 48.0));
    let yaw = if response.hovered() {
        CARD_YAW + (now * TURN_SPEED) as f32
    } else {
        CARD_YAW
    };
    let moving = response.hovered() && !arctic_core::cosmetics::reduce_cape_motion();
    match model_to_draw {
        CardModel::Cuboid(Some(cuboid)) => model::paint_cosmetic(
            ui.painter(),
            model_rect,
            &format!("cube:{name}"),
            cuboid.preview(moving.then_some(now), 0.0),
            yaw,
        ),
        CardModel::Mesh(mesh, textures, white) => {
            model::paint_mesh_cosmetic(
                ui.painter(),
                model_rect,
                &format!("mesh:{name}"),
                model::WornMesh {
                    mesh,
                    textures,
                    white: *white,
                    time: moving.then_some(now),
                    swing: 0.0,
                    fit: Fit::default(),
                },
                yaw,
            );
        }
        CardModel::Cuboid(None) => {
            ui.painter()
                .circle_filled(model_rect.center(), 4.0, p.muted);
        }
    }
    card_label(
        ui,
        p,
        rect,
        name,
        worn.then_some(t!("skins.wearing")),
        hover,
    );
    worn_frame(ui, p, rect, worn);
    response.on_hover_cursor(egui::CursorIcon::PointingHand)
}

#[cfg(test)]
mod tests {
    use super::*;
    use arctic_core::cosmetic_models::{Catalog, Geometry};
    use egui::{Event, Modifiers, PointerButton, RawInput};
    use std::sync::Arc;

    /// A catalog as the server sends it (`model`/`texture`/`mesh` are placeholders): cuboid
    /// items for `cosmetics`, sculpted ones for `meshes`.
    fn fixture(json: &str) -> crate::skin_tasks::CosmeticCatalog {
        let catalog: Catalog = serde_json::from_str(json).unwrap();
        let geometry = Arc::new(
            Geometry::parse(
                br#"{"minecraft:geometry":[{"description":{"texture_width":32,"texture_height":32},
                    "bones":[{"name":"head","pivot":[0,24,0],"cubes":[{"origin":[-4,34,-5],"size":[8,1,1],"uv":[0,0]}]}]}]}"#,
            )
            .unwrap(),
        );
        crate::skin_tasks::CosmeticCatalog {
            textures: vec![],
            items: catalog
                .cosmetics
                .into_iter()
                .map(|item| CuboidAsset {
                    item,
                    geometry: geometry.clone(),
                    animation: None,
                })
                .collect(),
            meshes: catalog
                .meshes
                .into_iter()
                .map(|item| {
                    let mesh = arctic_core::cosmetic_models::mesh::sample_glb();
                    let mesh = arctic_core::cosmetic_models::mesh::parse(&mesh).unwrap();
                    (item, Arc::new(mesh))
                })
                .collect(),
        }
    }

    fn ids_in(entries: &[Entry3d], section: Section) -> Vec<&str> {
        entries
            .iter()
            .filter(|entry| entry.section() == section)
            .map(|entry| entry.id.as_str())
            .collect()
    }

    const MIXED: &str = r#"{"cosmetics":[
        {"id":"halo","name":"Halo","slot":"head","model":"m","texture":"t","legacy":true},
        {"id":"crown","name":"Crown","slot":"head","model":"m","texture":"t","legacy":false},
        {"id":"ring","name":"Ring","slot":"aura","model":"m","texture":"t"},
        {"id":"old_cape","name":"Old cape","slot":"cape","model":"m","texture":"t","legacy":true},
        {"id":"old_aura","name":"Old aura","slot":"aura","model":"m","texture":"t","legacy":true}
    ],"meshes":[{"id":"wings","name":"Wings","slot":"back","mesh":"m","legacy":true},
                {"id":"seraph","name":"Seraph","slot":"back","mesh":"m"}]}"#;

    #[test]
    fn catalog_cards_group_legacy_across_slots() {
        let entries = cosmetic_entries(&fixture(MIXED));
        // Every legacy item is in the Legacy tab, whatever its slot; sculpted ones first.
        assert_eq!(
            ids_in(&entries, Section::Legacy),
            ["wings", "halo", "old_cape", "old_aura"]
        );
        // The slot tabs hold only current items.
        assert_eq!(ids_in(&entries, Section::Slot("head")), ["crown"]);
        assert_eq!(ids_in(&entries, Section::Slot("aura")), ["ring"]);
        assert_eq!(ids_in(&entries, Section::Slot("back")), ["seraph"]);
        assert!(ids_in(&entries, Section::Slot("cape")).is_empty());
        // Nothing is dropped or listed twice.
        assert_eq!(entries.len(), 7);
    }

    #[test]
    fn rail_counts_match_the_tabs() {
        let catalog = fixture(MIXED);
        let counts = super::super::panels::section_counts(&catalog);
        let entries = cosmetic_entries(&catalog);
        for section in [
            Section::Legacy,
            Section::Slot("head"),
            Section::Slot("aura"),
            Section::Slot("back"),
            Section::Slot("cape"),
        ] {
            assert_eq!(
                counts.get(&section).copied().unwrap_or(0),
                ids_in(&entries, section).len(),
                "{section:?}"
            );
        }
        assert_eq!(counts[&Section::Legacy], 4);
    }

    #[test]
    fn clicking_in_legacy_wears_in_the_items_real_slot() {
        let entries = cosmetic_entries(&fixture(MIXED));
        let entry = |id: &str| entries.iter().find(|e| e.id == id).unwrap();
        let owned = |ids: &[&str]| ids.iter().map(|s| s.to_string()).collect::<Vec<_>>();
        // Wearing a legacy head item replaces the current head item, leaves other slots alone.
        assert_eq!(
            wear_after(&entries, &owned(&["crown", "ring"]), entry("halo"), false),
            owned(&["ring", "halo"])
        );
        // Wearing a legacy aura replaces the current aura only.
        assert_eq!(
            wear_after(
                &entries,
                &owned(&["crown", "ring"]),
                entry("old_aura"),
                false
            ),
            owned(&["crown", "old_aura"])
        );
        // Clicking the worn legacy item takes it off.
        assert_eq!(
            wear_after(&entries, &owned(&["halo", "ring"]), entry("halo"), true),
            owned(&["ring"])
        );
        // A current item replaces a worn legacy one in the same slot.
        assert_eq!(
            wear_after(&entries, &owned(&["halo"]), entry("crown"), false),
            owned(&["crown"])
        );
        // A worn id the catalog doesn't know (removed, or failed to load) is kept, not lost.
        assert_eq!(
            wear_after(&entries, &owned(&["mystery", "halo"]), entry("ring"), false),
            owned(&["mystery", "halo", "ring"])
        );
    }

    /// The real server catalog (arctic-server `assets/cosmetics.json`), when pointed at by
    /// `ARCTIC_SERVER_COSMETICS`: the 82 items before round 7 are legacy and everything
    /// after them is not, each is reachable in exactly one tab, one item per slot on wear.
    #[test]
    fn server_catalog_legacy_split() {
        let Ok(path) = std::env::var("ARCTIC_SERVER_COSMETICS") else {
            return;
        };
        let raw: Vec<serde_json::Value> =
            serde_json::from_slice(&std::fs::read(path).unwrap()).unwrap();
        let cut = raw
            .iter()
            .position(|v| v["id"] == "glacier_core_cape")
            .unwrap();
        assert_eq!(cut, 82);
        let catalog = fixture(
            &serde_json::json!({"cosmetics": raw.iter().map(|v| {
                let mut v = v.clone();
                v["model"] = "m".into();
                v["texture"] = "t".into();
                v
            }).collect::<Vec<_>>()})
            .to_string(),
        );
        let entries = cosmetic_entries(&catalog);
        assert_eq!(entries.len(), raw.len());
        let legacy = ids_in(&entries, Section::Legacy);
        let expected: Vec<&str> = raw[..cut]
            .iter()
            .map(|v| v["id"].as_str().unwrap())
            .collect();
        assert_eq!(legacy, expected);
        for v in &raw[cut..] {
            let e = entries.iter().find(|e| v["id"] == e.id.as_str()).unwrap();
            assert!(matches!(e.section(), Section::Slot(_)));
        }
        let counts = super::super::panels::section_counts(&catalog);
        assert_eq!(counts[&Section::Legacy], 82);
        assert_eq!(counts.values().sum::<usize>(), raw.len());
    }

    #[test]
    fn card_options_open_without_clicking_the_card() {
        for palette in [
            &crate::theme::LIGHT,
            &crate::theme::DARK,
            &crate::theme::DEFAULT,
        ] {
            for size in [SKIN_CARD, CAPE_CARD] {
                for (button, on_options, opens_menu) in [
                    (PointerButton::Primary, true, true),
                    (PointerButton::Secondary, false, true),
                    (PointerButton::Secondary, true, true),
                    (PointerButton::Primary, false, false),
                ] {
                    let ctx = egui::Context::default();
                    crate::theme::apply(&ctx, palette);
                    let mut rect = Rect::ZERO;
                    let mut card_clicked = false;
                    let mut menu_open = false;
                    let mut frame = |events| {
                        let raw = RawInput {
                            screen_rect: Some(Rect::from_min_size(
                                pos2(0.0, 0.0),
                                vec2(640.0, 480.0),
                            )),
                            events,
                            ..Default::default()
                        };
                        let mut output = ctx.run_ui(raw, |ui| {
                            let (card_rect, card) =
                                ui.allocate_exact_size(size.into(), Sense::click());
                            card_clicked |= card.clicked();
                            card_menu(ui, palette, &card, |ui| {
                                menu_open = true;
                                let _ = ui.button("Menu item");
                            });
                            rect = card_rect;
                        });
                        output.textures_delta.clear();
                        rect
                    };
                    frame(vec![]);
                    let rect = frame(vec![]);
                    let pos = if on_options {
                        rect.right_top() + vec2(-20.0, 20.0)
                    } else {
                        rect.center()
                    };
                    frame(vec![Event::PointerMoved(pos)]);
                    for pressed in [true, false] {
                        frame(vec![Event::PointerButton {
                            pos,
                            button,
                            pressed,
                            modifiers: Modifiers::NONE,
                        }]);
                    }
                    frame(vec![]);
                    assert_eq!(
                        menu_open, opens_menu,
                        "button {button:?}, options {on_options}"
                    );
                    assert_eq!(
                        card_clicked,
                        button == PointerButton::Primary && !on_options
                    );
                }
            }
        }
    }
}
