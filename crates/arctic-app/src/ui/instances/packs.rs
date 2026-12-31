//! Resource packs and shaders for an instance: what's installed (switch on
//! or off, delete) and a Modrinth browser to add more.

use std::collections::{HashMap, HashSet};
use std::path::PathBuf;

use arctic_core::instances::Instance;
use arctic_core::mods::iris_auto;
use arctic_core::mods::pack_groups::PackGroups;
use arctic_core::mods::pack_info::PackInfo;
use arctic_core::mods::pack_presets::PackPresets;
use arctic_core::mods::pack_updates::{PackUpdate, UpdateCheck, UpdateReport};
use arctic_core::mods::packs::{self, Pack, PackKind};
use arctic_core::mods::{ProjectHit, SearchPage, SearchQuery, SortBy};
use eframe::egui::{self, RichText, Sense, vec2};

use super::common::sort_combo;
use super::hub_cards::{GridMode, short_label};
use crate::app::ArcticApp;
use crate::art::icons::Icon;
use crate::theme;
use crate::toasts::Kind;
use crate::widgets;
use crate::{t, tf, tn};

const PAGE_SIZE: usize = 20;
const SEARCH_DELAY: f64 = 0.35;
const RESCAN_EVERY: f64 = 2.0;
const MB: f64 = 1024.0 * 1024.0;
/// An installed pack's row: a 16:9 thumbnail and its details.
const ROW_HEIGHT: f32 = 92.0;
const GROUP_HEIGHT: f32 = 26.0;
const THUMB: egui::Vec2 = egui::vec2(128.0, 72.0);
/// Room kept at a row's right for its buttons.
const CONTROLS_WIDTH: f32 = 370.0;

/// Where "Look for updates" stands for one instance and kind of pack.
pub(crate) enum PackUpdateState {
    Checking,
    Ready(UpdateCheck),
    /// Installing; the check stays so what's left can be shown afterwards.
    Applying(UpdateCheck),
    Failed(String),
}

/// What is known about an installed pack file (for its preview card).
#[derive(Clone)]
enum PackLook {
    Pending,
    /// The lookup couldn't be made: tried again the next time the page opens.
    Failed,
    /// Not a Modrinth pack (or a folder).
    Unknown,
    Known(PackInfo),
}

/// A pack file by folder, kind, name and size (a changed file is looked at again).
type PackKey = (PathBuf, PackKind, String, u64);

pub struct PacksUi {
    kind: PackKind,
    text: String,
    sort: SortBy,
    request: u64,
    results: Option<Result<SearchPage, String>>,
    /// The instance, pack kind and game folder the results and list are for.
    pub(super) showing: Option<(String, PackKind, std::path::PathBuf)>,
    rescan_at: f64,
    installed: Vec<Pack>,
    /// The groups the packs are filed under (shared with the game).
    groups: PackGroups,
    /// The name being typed for a new group.
    new_group: String,
    /// Saved resource pack stack presets for the current game folder.
    presets: PackPresets,
    /// The name being typed to save a new resource pack preset.
    new_preset: String,
    pub(super) installing: HashSet<String>,
    typed_at: Option<f64>,
    /// "Look for updates" per instance and kind.
    pub(super) updates: HashMap<(String, PackKind), PackUpdateState>,
    looks: HashMap<PackKey, PackLook>,
    /// URIs of the packs' own `pack.png` images.
    local_icons: HashMap<PackKey, String>,
}

impl PacksUi {
    pub(crate) fn show_shaders(&mut self) {
        self.kind = PackKind::Shader;
    }
}

impl Default for PacksUi {
    fn default() -> Self {
        Self {
            kind: PackKind::Resource,
            text: String::new(),
            sort: SortBy::Downloads,
            request: 0,
            results: None,
            showing: None,
            rescan_at: 0.0,
            installed: Vec::new(),
            groups: PackGroups::default(),
            new_group: String::new(),
            presets: PackPresets::default(),
            new_preset: String::new(),
            installing: HashSet::new(),
            typed_at: None,
            updates: HashMap::new(),
            looks: HashMap::new(),
            local_icons: HashMap::new(),
        }
    }
}

impl ArcticApp {
    /// The instance's Minecraft version (Vanilla follows the Play tab).
    pub(super) fn pack_game(&self, instance: &Instance) -> String {
        instance
            .version
            .clone()
            .or_else(|| self.settings.last_version.clone())
            .unwrap_or_default()
    }

    pub(super) fn packs_page(&mut self, ui: &mut egui::Ui, instance: &Instance) {
        let p = self.palette();
        let key = (
            instance.id.clone(),
            self.inst.packs.kind,
            instance.game_dir(&self.dirs),
        );
        let changed = self.inst.packs.showing.as_ref() != Some(&key);
        let now = ui.input(|i| i.time);
        // Files can be added in Explorer while this page is open, or the game can change
        // which packs are on. Re-read the local list without repeating the network search.
        if changed || now >= self.inst.packs.rescan_at {
            self.refresh_packs(instance);
            self.inst.packs.rescan_at = now + RESCAN_EVERY;
        }
        ui.ctx()
            .request_repaint_after(std::time::Duration::from_secs_f64(RESCAN_EVERY));
        if changed {
            self.inst.packs.showing = Some(key);
            self.inst
                .packs
                .looks
                .retain(|_, look| !matches!(look, PackLook::Failed));
            self.run_rp_search(instance);
        }
        self.request_pack_info(instance);
        ui.horizontal(|ui| {
            for kind in [PackKind::Resource, PackKind::Shader] {
                if ui
                    .selectable_label(self.inst.packs.kind == kind, kind.label())
                    .clicked()
                {
                    self.inst.packs.kind = kind;
                }
            }
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                if widgets::button(
                    ui,
                    p,
                    Some(Icon::Folder),
                    t!("instances.open_folder"),
                    false,
                )
                .clicked()
                {
                    let dir = instance
                        .game_dir(&self.dirs)
                        .join(self.inst.packs.kind.folder());
                    let _ = std::fs::create_dir_all(&dir);
                    let _ = open::that_detached(&dir);
                }
                let busy = matches!(
                    self.inst
                        .packs
                        .updates
                        .get(&(instance.id.clone(), self.inst.packs.kind)),
                    Some(PackUpdateState::Checking | PackUpdateState::Applying(_))
                );
                if !busy
                    && widgets::button(
                        ui,
                        p,
                        Some(Icon::Import),
                        t!("instances.look_for_updates"),
                        false,
                    )
                    .clicked()
                {
                    self.check_pack_updates(instance);
                }
            });
        });
        ui.add_space(6.0);
        self.pack_updates_card(ui, instance);
        if self.inst.packs.kind == PackKind::Resource {
            self.pack_presets_card(ui, instance);
        }
        self.installed_packs(ui, instance);
        ui.add_space(12.0);
        self.rp_search_bar(ui, instance);
        ui.add_space(8.0);
        self.rp_results(ui, instance);
        // Drop the textures of cards that scrolled away.
        self.inst.hub.banners.end_frame();
    }

    pub(super) fn refresh_packs(&mut self, instance: &Instance) {
        let game_dir = instance.game_dir(&self.dirs);
        self.inst.packs.installed =
            packs::list(self.inst.packs.kind, &game_dir, &self.pack_game(instance));
        self.inst.packs.groups = PackGroups::load(&game_dir);
        self.inst.packs.presets = PackPresets::load(&game_dir);
    }

    fn pack_presets_card(&mut self, ui: &mut egui::Ui, instance: &Instance) {
        let p = self.palette();
        let game_dir = instance.game_dir(&self.dirs);
        let game = self.pack_game(instance);
        let active_stack = packs::active_resource_packs(&game_dir, &game);
        let active_match = self
            .inst
            .packs
            .presets
            .active_match(&active_stack)
            .map(str::to_owned);
        let presets = self.inst.packs.presets.presets.clone();
        let mut apply_preset: Option<(String, Vec<String>)> = None;
        let mut delete_preset: Option<String> = None;
        let mut save_preset = false;

        theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.horizontal_wrapped(|ui| {
                ui.label(
                    RichText::new(t!("instances.presets"))
                        .strong()
                        .color(p.text),
                );
                if presets.is_empty() {
                    ui.label(
                        RichText::new(t!("instances.presets_hint"))
                            .small()
                            .color(p.muted),
                    );
                } else {
                    for preset in &presets {
                        let is_active = active_match.as_deref() == Some(preset.name.as_str());
                        let tip = if preset.packs.is_empty() {
                            t!("instances.preset_empty").to_owned()
                        } else {
                            preset.packs.join(
                                "
",
                            )
                        };
                        if widgets::button(ui, p, None, &preset.name, is_active)
                            .on_hover_text(tip)
                            .clicked()
                        {
                            apply_preset = Some((preset.name.clone(), preset.packs.clone()));
                        }
                        if widgets::icon_button(ui, p, Icon::Close, t!("instances.delete_preset"))
                            .clicked()
                        {
                            delete_preset = Some(preset.name.clone());
                        }
                    }
                }
                ui.add_space(6.0);
                let field = ui.add(
                    widgets::text_field(&mut self.inst.packs.new_preset)
                        .hint_text(t!("instances.preset_name"))
                        .char_limit(arctic_core::mods::pack_presets::MAX_NAME)
                        .desired_width(140.0),
                );
                let enter = field.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
                let can_save = !self.inst.packs.new_preset.trim().is_empty();
                if ui
                    .add_enabled_ui(can_save, |ui| {
                        widgets::button(ui, p, Some(Icon::Plus), t!("instances.save_preset"), false)
                    })
                    .inner
                    .clicked()
                    || (enter && can_save)
                {
                    save_preset = true;
                }
            });
        });
        ui.add_space(8.0);

        if save_preset {
            let raw = std::mem::take(&mut self.inst.packs.new_preset);
            if let Some(name) = self.inst.packs.presets.upsert(&raw, active_stack) {
                match self.inst.packs.presets.save(&game_dir) {
                    Ok(()) => self.toasts.push(
                        Kind::Success,
                        tf!("instances.preset_saved", name = name),
                        "",
                    ),
                    Err(e) => self
                        .toasts
                        .push(Kind::Error, t!("instances.presets"), e.to_string()),
                }
            }
        }
        if let Some((name, stack)) = apply_preset {
            match packs::apply_resource_pack_stack(&game_dir, &game, &stack) {
                Ok(_) => {
                    self.refresh_packs(instance);
                    self.toasts.push(
                        Kind::Success,
                        tf!("instances.preset_applied", name = name),
                        "",
                    );
                }
                Err(e) => self
                    .toasts
                    .push(Kind::Error, t!("instances.presets"), e.to_string()),
            }
        }
        if let Some(name) = delete_preset {
            if self.inst.packs.presets.remove(&name) {
                let _ = self.inst.packs.presets.save(&game_dir);
            }
        }
    }

    fn installed_packs(&mut self, ui: &mut egui::Ui, instance: &Instance) {
        let p = self.palette();
        let kind = self.inst.packs.kind;
        let game_dir = instance.game_dir(&self.dirs);
        let game = self.pack_game(instance);
        let list = self.inst.packs.installed.clone();
        theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            let hint: String = match kind {
                PackKind::Resource => t!("instances.switched_on_packs_stack_the_last_one").into(),
                // Truthful: Iris is added at the next start only where it exists.
                PackKind::Shader if !game.is_empty() && !iris_auto::iris_available(&game) => tf!(
                    "instances.shaders_arent_available_on_this_version_iris_has",
                    version = game
                ),
                PackKind::Shader => t!("instances.one_shader_at_a_time_shaders_run_through").into(),
            };
            ui.label(RichText::new(hint).small().color(p.muted));
            if list.is_empty() {
                ui.label(RichText::new(t!("instances.none_yet_find_some_below")).color(p.muted));
                return;
            }
            // Grouped packs sit together under the group's name; the rest come first.
            let groups = self.inst.packs.groups.clone();
            let mut ordered: Vec<&Pack> = list.iter().collect();
            ordered.sort_by_key(|pk| {
                groups
                    .group_of(kind, &pk.file_name)
                    .map(str::to_lowercase)
                    .unwrap_or_default()
            });
            let mut lines: Vec<Line> = Vec::new();
            let mut shown_group: Option<&str> = None;
            for pack in ordered {
                let group = groups.group_of(kind, &pack.file_name);
                if group != shown_group {
                    if let Some(name) = group {
                        lines.push(Line::Group(name));
                    }
                    shown_group = group;
                }
                lines.push(Line::Pack(pack, group));
            }
            let updates: Vec<PackUpdate> =
                match self.inst.packs.updates.get(&(instance.id.clone(), kind)) {
                    Some(PackUpdateState::Ready(check) | PackUpdateState::Applying(check)) => {
                        check.updates.clone()
                    }
                    _ => Vec::new(),
                };
            let applying = matches!(
                self.inst.packs.updates.get(&(instance.id.clone(), kind)),
                Some(PackUpdateState::Applying(_))
            );
            // Only the rows on screen are built (and ask for their images); the full height
            // keeps the scrollbar right.
            let total: f32 = lines.iter().map(Line::height).sum();
            let (area, _) =
                ui.allocate_exact_size(vec2(ui.available_width(), total), Sense::hover());
            let clip = ui.clip_rect();
            let mut y = 0.0;
            let mut pack_idx = 0usize;
            let line_count = lines.len();
            for (i, line) in lines.into_iter().enumerate() {
                let rect = egui::Rect::from_min_size(
                    area.min + vec2(0.0, y),
                    vec2(area.width(), line.height()),
                );
                y += line.height();
                match line {
                    Line::Group(name) => {
                        pack_idx = 0;
                        if !rect.intersects(clip) {
                            continue;
                        }
                        ui.put(
                            rect,
                            egui::Label::new(RichText::new(name).strong().color(p.accent)),
                        );
                    }
                    Line::Pack(pack, group) => {
                        let row_idx = pack_idx;
                        pack_idx += 1;
                        if !rect.intersects(clip) {
                            continue;
                        }
                        super::mods_page::paint_striped_row(
                            ui,
                            p,
                            rect,
                            row_idx,
                            i + 1 == line_count,
                        );
                        let inner_rect = rect.shrink2(vec2(6.0, 0.0));
                        let mut row = ui.new_child(
                            egui::UiBuilder::new()
                                .id_salt(("pack_row", &pack.file_name))
                                .max_rect(inner_rect),
                        );
                        let update = updates.iter().find(|u| u.file_name == pack.file_name);
                        self.installed_pack_row(
                            &mut row,
                            instance,
                            PackRow {
                                kind,
                                game_dir: &game_dir,
                                game: &game,
                                pack,
                                group,
                                update,
                                updates_locked: applying,
                            },
                        );
                    }
                }
            }
        });
    }

    /// One installed pack: its picture, what it is, and its buttons.
    fn installed_pack_row(&mut self, ui: &mut egui::Ui, instance: &Instance, row: PackRow) {
        let p = self.palette();
        let PackRow {
            kind,
            game_dir,
            game,
            pack,
            group,
            update,
            updates_locked,
        } = row;
        let rect = ui.max_rect();
        let key: PackKey = (
            game_dir.to_path_buf(),
            kind,
            pack.file_name.clone(),
            pack.size,
        );
        let info = match self.inst.packs.looks.get(&key) {
            Some(PackLook::Known(info)) => Some(info.clone()),
            _ => None,
        };
        let unknown = matches!(self.inst.packs.looks.get(&key), Some(PackLook::Unknown));
        // The picture: the project's gallery image, else its icon, else the pack's own icon.
        let thumb =
            egui::Rect::from_min_size(rect.min + vec2(0.0, (rect.height() - THUMB.y) / 2.0), THUMB);
        self.paint_pack_thumb(ui, thumb, &key, info.as_ref(), kind);
        let mut open = false;
        if info.is_some() {
            open |= ui
                .interact(thumb, ui.id().with("thumb"), Sense::click())
                .on_hover_cursor(egui::CursorIcon::PointingHand)
                .on_hover_text(t!("instances.preview_project"))
                .clicked();
        }
        // The text, between the picture and the buttons (which give way on a narrow window).
        let controls_width = CONTROLS_WIDTH.min((rect.width() - THUMB.x - 140.0).max(160.0));
        let text_left = thumb.right() + 12.0;
        let text_rect = egui::Rect::from_min_max(
            egui::pos2(text_left, rect.top()),
            egui::pos2(
                (rect.right() - controls_width).max(text_left + 120.0),
                rect.bottom(),
            ),
        );
        ui.scope_builder(egui::UiBuilder::new().max_rect(text_rect), |ui| {
            ui.set_clip_rect(ui.clip_rect().intersect(text_rect));
            ui.vertical(|ui| {
                ui.add_space(8.0);
                let title = info.as_ref().map_or(pack.file_name.as_str(), |i| &i.title);
                let title = egui::Label::new(RichText::new(title).strong().color(p.text))
                    .truncate()
                    .sense(if info.is_some() {
                        Sense::click()
                    } else {
                        Sense::hover()
                    });
                let response = ui.add(title);
                if info.is_some() {
                    open |= response
                        .on_hover_cursor(egui::CursorIcon::PointingHand)
                        .on_hover_text(t!("instances.preview_project"))
                        .clicked();
                }
                ui.horizontal(|ui| {
                    let size = if pack.size > 0 {
                        format!("{:.1} MB", pack.size as f64 / MB)
                    } else {
                        "folder".into()
                    };
                    let name = match &info {
                        Some(_) => format!("{} · {size}", pack.file_name),
                        None => size,
                    };
                    ui.add(egui::Label::new(RichText::new(name).small().color(p.muted)).truncate());
                });
                if let Some(update) = update {
                    ui.label(
                        RichText::new(format!(
                            "{} · {} → {}",
                            t!("instances.update_available_short"),
                            update.current,
                            update.latest
                        ))
                        .small()
                        .color(p.accent),
                    );
                } else if let Some(info) = &info {
                    short_label(ui, &info.description, egui::TextStyle::Small, p.muted, 2);
                } else if unknown && pack.size > 0 {
                    ui.label(
                        RichText::new(t!("instances.not_from_modrinth"))
                            .small()
                            .color(p.muted),
                    )
                    .on_hover_text(t!("instances.not_from_modrinth_hint"));
                }
            });
        });
        // The buttons, right-aligned and centered on the row.
        let controls = egui::Rect::from_min_max(
            egui::pos2(
                (rect.right() - controls_width).max(text_rect.right()),
                rect.top(),
            ),
            rect.max,
        );
        let game_dir = game_dir.to_path_buf();
        ui.scope_builder(
            egui::UiBuilder::new()
                .max_rect(controls)
                .layout(egui::Layout::right_to_left(egui::Align::Center)),
            |ui| {
                // Match ComboBox height to BUTTON_HEIGHT so On/Off, Group, and Delete sit on one line.
                ui.spacing_mut().interact_size.y = widgets::BUTTON_HEIGHT;
                if widgets::icon_button(ui, p, Icon::Trash, t!("instances.delete")).clicked() {
                    match packs::remove(kind, &game_dir, game, &pack.file_name) {
                        Ok(()) => self.refresh_packs(instance),
                        Err(e) => self.toasts.push(
                            Kind::Error,
                            t!("instances.couldnt_delete_it"),
                            e.to_string(),
                        ),
                    }
                }
                self.pack_group_menu(ui, instance, kind, &game_dir, pack, group);
                let label = if pack.active {
                    t!("common.on")
                } else {
                    t!("instances.off")
                };
                if widgets::button(ui, p, None, label, pack.active).clicked() {
                    match packs::set_active(kind, &game_dir, game, &pack.file_name, !pack.active) {
                        Ok(()) => self.refresh_packs(instance),
                        Err(e) => self.toasts.push(
                            Kind::Error,
                            t!("instances.couldnt_switch_it"),
                            e.to_string(),
                        ),
                    }
                }
                if let Some(update) = update {
                    let clicked = ui
                        .add_enabled_ui(!updates_locked, |ui| {
                            widgets::button(ui, p, Some(Icon::Import), t!("instances.update"), true)
                        })
                        .inner
                        .on_hover_text(tf!("instances.update_to", version = update.latest))
                        .clicked();
                    if clicked {
                        self.apply_pack_updates(instance, kind, vec![update.clone()]);
                    }
                }
            },
        );
        if open && let Some(info) = info {
            self.open_project_preview(ui.ctx(), hit_of(&info), Some(kind));
        }
    }

    /// An installed pack's picture. Only rows on screen get here, so images load lazily.
    fn paint_pack_thumb(
        &mut self,
        ui: &mut egui::Ui,
        rect: egui::Rect,
        key: &PackKey,
        info: Option<&PackInfo>,
        kind: PackKind,
    ) {
        let p = self.palette();
        ui.painter().rect_filled(rect, 8, p.surface_hover);
        let mut drawn = false;
        if let Some(info) = info {
            drawn =
                self.inst
                    .hub
                    .banners
                    .paint_project(ui, &self.tasks, &info.project_id, None, rect);
        }
        if !drawn {
            let uri = match info {
                Some(info) => info.icon_url.as_deref().and_then(|url| self.icon_uri(url)),
                None => self.inst.packs.local_icons.get(key).cloned(),
            };
            if let Some(uri) = uri {
                let side = rect.height() - 8.0;
                egui::Image::new(uri).corner_radius(6).paint_at(
                    ui,
                    egui::Rect::from_center_size(rect.center(), vec2(side, side)),
                );
                drawn = true;
            }
        }
        if !drawn {
            let glyph = match kind {
                PackKind::Resource => Icon::Layers,
                PackKind::Shader => Icon::Image,
            };
            crate::art::icons::draw(ui.painter(), glyph, rect.shrink(22.0), p.muted);
        }
    }

    /// Ask who made the listed packs (their project, name and picture), for the ones not yet
    /// asked about.
    fn request_pack_info(&mut self, instance: &Instance) {
        let kind = self.inst.packs.kind;
        let game_dir = instance.game_dir(&self.dirs);
        let packs = &mut self.inst.packs;
        let mut asking = Vec::new();
        for pack in &packs.installed {
            let zip = pack.size > 0 && pack.file_name.to_ascii_lowercase().ends_with(".zip");
            let key: PackKey = (game_dir.clone(), kind, pack.file_name.clone(), pack.size);
            if zip && !packs.looks.contains_key(&key) {
                packs.looks.insert(key, PackLook::Pending);
                asking.push((pack.file_name.clone(), pack.size));
            }
        }
        if !asking.is_empty() {
            self.tasks.pack_info(game_dir, kind, asking);
        }
    }

    pub(crate) fn on_pack_info(
        &mut self,
        ctx: &egui::Context,
        done: crate::pack_tasks::PackInfoDone,
    ) {
        for (name, size) in &done.requested {
            let key: PackKey = (done.game_dir.clone(), done.kind, name.clone(), *size);
            let look = match &done.result {
                Ok(infos) => infos
                    .iter()
                    .find(|info| info.file_name == *name)
                    .map_or(PackLook::Unknown, |info| PackLook::Known(info.clone())),
                Err(e) => {
                    log::info!("pack info for {name}: {e}");
                    PackLook::Failed
                }
            };
            if let Some((_, bytes)) = done.local_icons.iter().find(|(file, _)| file == name) {
                use std::hash::{Hash, Hasher};
                let mut hasher = std::collections::hash_map::DefaultHasher::new();
                key.hash(&mut hasher);
                let uri = format!("bytes://packicon/{:016x}.png", hasher.finish());
                ctx.include_bytes(uri.clone(), bytes.clone());
                self.inst.packs.local_icons.insert(key.clone(), uri);
            }
            self.inst.packs.looks.insert(key, look);
        }
    }

    // ---- look for updates

    fn check_pack_updates(&mut self, instance: &Instance) {
        let kind = self.inst.packs.kind;
        self.inst
            .packs
            .updates
            .insert((instance.id.clone(), kind), PackUpdateState::Checking);
        self.tasks
            .pack_updates_check(instance.clone(), kind, self.pack_game(instance));
    }

    fn apply_pack_updates(&mut self, instance: &Instance, kind: PackKind, list: Vec<PackUpdate>) {
        let key = (instance.id.clone(), kind);
        if let Some(PackUpdateState::Ready(check)) = self.inst.packs.updates.remove(&key) {
            self.inst
                .packs
                .updates
                .insert(key, PackUpdateState::Applying(check));
            self.tasks
                .pack_updates_apply(instance.clone(), kind, self.pack_game(instance), list);
        }
    }

    pub(crate) fn on_pack_updates_checked(
        &mut self,
        instance_id: String,
        kind: PackKind,
        result: Result<UpdateCheck, String>,
    ) {
        let state = match result {
            Ok(check) => PackUpdateState::Ready(check),
            Err(e) => PackUpdateState::Failed(e),
        };
        self.inst.packs.updates.insert((instance_id, kind), state);
    }

    pub(crate) fn on_pack_updates_applied(
        &mut self,
        instance_id: String,
        kind: PackKind,
        result: Result<UpdateReport, String>,
    ) {
        self.inst.install_progress = None;
        let key = (instance_id.clone(), kind);
        let previous = match self.inst.packs.updates.remove(&key) {
            Some(PackUpdateState::Applying(check)) => Some(check),
            _ => None,
        };
        match result {
            Ok(report) => {
                if let Some(mut check) = previous {
                    check
                        .updates
                        .retain(|u| !report.updated.contains(&u.file_name));
                    if !check.updates.is_empty() {
                        self.inst
                            .packs
                            .updates
                            .insert(key, PackUpdateState::Ready(check));
                    }
                }
                if !report.updated.is_empty() {
                    self.toasts.push(
                        Kind::Success,
                        tn!("instances.updated_file", report.updated.len()),
                        "",
                    );
                }
                if let Some((file, why)) = report.failed.first() {
                    let more = report.failed.len() - 1;
                    let mut body = tf!("instances.pack_update_failed", file = file, e = why);
                    if more > 0 {
                        body.push_str(&format!(" (+{more})"));
                    }
                    self.toasts
                        .push(Kind::Error, t!("instances.could_not_update_packs"), body);
                }
            }
            Err(e) => {
                if let Some(check) = previous {
                    self.inst
                        .packs
                        .updates
                        .insert(key, PackUpdateState::Ready(check));
                }
                self.toasts
                    .push(Kind::Error, t!("instances.could_not_update_packs"), e);
            }
        }
        if self
            .inst
            .packs
            .showing
            .as_ref()
            .is_some_and(|(id, _, _)| *id == instance_id)
            && let Some(instance) = self.instance_by_id(&instance_id).cloned()
        {
            self.refresh_packs(&instance);
        }
    }

    /// The result of "Look for updates": what has a newer file, with a button to update it all.
    fn pack_updates_card(&mut self, ui: &mut egui::Ui, instance: &Instance) {
        let p = self.palette();
        let kind = self.inst.packs.kind;
        let key = (instance.id.clone(), kind);
        let Some(state) = self.inst.packs.updates.get(&key) else {
            return;
        };
        let mut apply: Option<Vec<PackUpdate>> = None;
        let mut dismiss = false;
        theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            match state {
                PackUpdateState::Checking => {
                    ui.horizontal(|ui| {
                        ui.spinner();
                        ui.label(
                            RichText::new(t!("instances.looking_for_newer_builds")).color(p.muted),
                        );
                    });
                }
                PackUpdateState::Applying(_) => {
                    ui.horizontal(|ui| {
                        ui.spinner();
                        ui.label(RichText::new(t!("instances.updating_packs")).color(p.muted));
                    });
                }
                PackUpdateState::Failed(e) => {
                    ui.label(
                        RichText::new(tf!("instances.couldnt_look_for_updates", e = e))
                            .color(p.error),
                    );
                    if widgets::button(ui, p, None, t!("instances.close"), false).clicked() {
                        dismiss = true;
                    }
                }
                PackUpdateState::Ready(check) => {
                    if check.updates.is_empty() {
                        ui.label(
                            RichText::new(t!("instances.all_your_packs_are_up_to_date"))
                                .color(p.text),
                        );
                    } else {
                        ui.label(
                            RichText::new(tn!("instances.update_available", check.updates.len()))
                                .size(17.0)
                                .strong()
                                .color(p.text),
                        );
                        ui.add_space(4.0);
                        for update in &check.updates {
                            ui.horizontal(|ui| {
                                ui.label(RichText::new(&update.title).color(p.text));
                                ui.label(
                                    RichText::new(format!(
                                        "{} → {}",
                                        update.current, update.latest
                                    ))
                                    .small()
                                    .color(p.muted),
                                );
                            });
                        }
                    }
                    if check.not_on_modrinth > 0 {
                        ui.label(
                            RichText::new(tf!(
                                "instances.packs_not_from_modrinth",
                                count = check.not_on_modrinth
                            ))
                            .small()
                            .color(p.muted),
                        );
                    }
                    ui.add_space(6.0);
                    ui.horizontal(|ui| {
                        if !check.updates.is_empty()
                            && widgets::button(
                                ui,
                                p,
                                Some(Icon::Import),
                                t!("instances.update_all"),
                                true,
                            )
                            .clicked()
                        {
                            apply = Some(check.updates.clone());
                        }
                        let label = if check.updates.is_empty() {
                            t!("instances.close")
                        } else {
                            t!("instances.not_now")
                        };
                        if widgets::button(ui, p, None, label, false).clicked() {
                            dismiss = true;
                        }
                    });
                }
            }
        });
        ui.add_space(8.0);
        if dismiss {
            self.inst.packs.updates.remove(&key);
        }
        if let Some(list) = apply {
            self.apply_pack_updates(instance, kind, list);
        }
    }

    /// "Group" on a pack's row: file it under a group, a new one, or none.
    fn pack_group_menu(
        &mut self,
        ui: &mut egui::Ui,
        instance: &Instance,
        kind: PackKind,
        game_dir: &std::path::Path,
        pack: &Pack,
        current: Option<&str>,
    ) {
        let mut choice: Option<Option<String>> = None;
        let names = self.inst.packs.groups.names(kind);
        egui::ComboBox::from_id_salt(("pack_group", &pack.file_name))
            .selected_text(current.unwrap_or(t!("instances.group")))
            .width(110.0)
            // Only a click outside closes it: a click in the "New group…" field must not.
            .close_behavior(egui::PopupCloseBehavior::CloseOnClickOutside)
            .show_ui(ui, |ui| {
                if ui
                    .selectable_label(current.is_none(), t!("instances.no_group"))
                    .clicked()
                {
                    choice = Some(None);
                    ui.close();
                }
                for name in &names {
                    if ui
                        .selectable_label(current == Some(name.as_str()), name)
                        .clicked()
                    {
                        choice = Some(Some(name.clone()));
                        ui.close();
                    }
                }
                ui.separator();
                let field = ui.add(
                    widgets::text_field(&mut self.inst.packs.new_group)
                        .hint_text(t!("instances.new_group"))
                        .desired_width(120.0),
                );
                let typed = self.inst.packs.new_group.trim().to_owned();
                if field.lost_focus()
                    && ui.input(|i| i.key_pressed(egui::Key::Enter))
                    && !typed.is_empty()
                {
                    choice = Some(Some(typed));
                    self.inst.packs.new_group.clear();
                    ui.close();
                }
            });
        if let Some(group) = choice {
            let mut groups = PackGroups::load(game_dir);
            groups.set(kind, &pack.file_name, group.as_deref());
            match groups.save(game_dir) {
                Ok(()) => self.refresh_packs(instance),
                Err(e) => self.toasts.push(
                    Kind::Error,
                    t!("instances.couldnt_save_the_group"),
                    e.to_string(),
                ),
            }
        }
    }

    fn rp_search_bar(&mut self, ui: &mut egui::Ui, instance: &Instance) {
        let p = self.palette();
        let mut search = false;
        crate::widgets::row(ui, |ui| {
            let hint = match self.inst.packs.kind {
                PackKind::Resource => t!("instances.search_resource_packs_on_modrinth"),
                PackKind::Shader => t!("instances.search_shaders_on_modrinth"),
            };
            let field = ui.add(
                widgets::text_field(&mut self.inst.packs.text)
                    .hint_text(hint)
                    .desired_width(360.0),
            );
            let now = ui.input(|i| i.time);
            if field.changed() {
                self.inst.packs.typed_at = Some(now);
            }
            search |= field.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
            if let Some(at) = self.inst.packs.typed_at {
                if now - at >= SEARCH_DELAY {
                    search = true;
                } else {
                    ui.ctx()
                        .request_repaint_after(std::time::Duration::from_secs_f64(
                            SEARCH_DELAY - (now - at),
                        ));
                }
            }
            let before = self.inst.packs.sort;
            sort_combo(ui, "pack_sort", &mut self.inst.packs.sort);
            search |= self.inst.packs.sort != before;
            search |= widgets::button(ui, p, None, t!("instances.search"), true).clicked();
        });
        if search {
            self.inst.packs.typed_at = None;
            self.run_rp_search(instance);
        }
    }

    fn run_rp_search(&mut self, instance: &Instance) {
        let game = self.pack_game(instance);
        let packs = &mut self.inst.packs;
        packs.request += 1;
        packs.results = None;
        let query = SearchQuery {
            text: packs.text.trim().to_owned(),
            game_version: game,
            loader: None,
            sort: packs.sort,
            offset: 0,
            limit: PAGE_SIZE,
            project_type: packs.kind.project_type(),
            ..SearchQuery::default()
        };
        self.tasks.pack_search(packs.request, query);
    }

    fn rp_results(&mut self, ui: &mut egui::Ui, instance: &Instance) {
        let p = self.palette();
        let hits: Vec<ProjectHit> = match &self.inst.packs.results {
            None => {
                ui.horizontal(|ui| {
                    ui.spinner();
                    ui.label(RichText::new(t!("instances.searching_modrinth")).color(p.muted));
                });
                return;
            }
            Some(Err(e)) => {
                ui.label(RichText::new(tf!("instances.search_failed", e = e)).color(p.error));
                return;
            }
            Some(Ok(page)) if page.hits.is_empty() => {
                ui.label(RichText::new(t!("instances.nothing_found")).color(p.muted));
                return;
            }
            Some(Ok(page)) => page.hits.clone(),
        };
        // Image cards, like Discover's: only the cards on screen draw (and fetch) their pictures.
        let kind = self.inst.packs.kind;
        let game_dir = instance.game_dir(&self.dirs);
        let installed: HashSet<String> = self
            .inst
            .packs
            .looks
            .iter()
            .filter(|((dir, k, _, _), _)| *dir == game_dir && *k == kind)
            .filter_map(|(_, look)| match look {
                PackLook::Known(info) => Some(info.project_id.clone()),
                _ => None,
            })
            .collect();
        self.hub_card_grid(ui, kind, instance, &hits, &installed, GridMode::InstanceTab);
    }

    pub(crate) fn on_pack_search(&mut self, request: u64, result: Result<SearchPage, String>) {
        if request == self.inst.packs.request {
            self.inst.packs.results = Some(result);
        }
    }

    pub(crate) fn on_pack_installed(
        &mut self,
        instance_id: String,
        project: String,
        result: Result<crate::pack_tasks::PackDone, String>,
    ) {
        self.inst.packs.installing.remove(&project);
        match result {
            Ok(done) => {
                if done.shaders_switched_on {
                    self.update_instance(&instance_id, |i| i.shaders = true);
                }
                self.toasts.push(
                    Kind::Success,
                    tf!("instances.installed_5", file = done.file),
                    done.note,
                );
            }
            Err(e) => self
                .toasts
                .push(Kind::Error, t!("instances.couldnt_install_it"), e),
        }
        if self
            .inst
            .packs
            .showing
            .as_ref()
            .is_some_and(|(id, _, _)| *id == instance_id)
            && let Some(instance) = self.instance_by_id(&instance_id).cloned()
        {
            self.refresh_packs(&instance);
        }
    }
}

/// A line of the installed list.
enum Line<'a> {
    Group(&'a str),
    Pack(&'a Pack, Option<&'a str>),
}

impl Line<'_> {
    fn height(&self) -> f32 {
        match self {
            Line::Group(_) => GROUP_HEIGHT,
            Line::Pack(..) => ROW_HEIGHT,
        }
    }
}

/// What an installed pack's row shows.
struct PackRow<'a> {
    kind: PackKind,
    game_dir: &'a std::path::Path,
    game: &'a str,
    pack: &'a Pack,
    group: Option<&'a str>,
    update: Option<&'a PackUpdate>,
    /// An update is being installed: no second one can start.
    updates_locked: bool,
}

/// A project page's starting point for a pack Modrinth identified.
fn hit_of(info: &PackInfo) -> ProjectHit {
    ProjectHit {
        project_id: info.project_id.clone(),
        slug: String::new(),
        title: info.title.clone(),
        description: info.description.clone(),
        author: String::new(),
        downloads: 0,
        follows: 0,
        icon_url: info.icon_url.clone(),
        featured_gallery: None,
        categories: Vec::new(),
        game_versions: Vec::new(),
    }
}
