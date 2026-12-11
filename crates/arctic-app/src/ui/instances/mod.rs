//! Instances tab: grid of instances, per-instance pages (mods, browse,
//! settings), the create dialog and the icon picker.

mod clashes;
mod common;
mod content_install;
mod create;
mod detail;
mod hub;
mod hub_cards;
mod hub_installed;
mod icon_picker;
mod loader_switch;
mod modpacks;
mod mods_page;
mod pack_preview;
mod packs;
mod preview;
mod replays;
pub mod retarget;
mod trash;
mod worlds;

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};

use arctic_core::instances::{self, Instance};
use arctic_core::loaders::{LoaderKind, LoaderVersion};
use arctic_core::mods::SearchPage;
use eframe::egui::{self, Align2, FontId, RichText, vec2};

pub use create::CreateForm;
pub(crate) use detail::dialog_frame;
pub(crate) use hub::Section;

use crate::app::ArcticApp;
use crate::art::icons::Icon;
use crate::tasks::{Event, ProgressSnapshot};
use crate::toasts::Kind;
use crate::widgets;
use crate::{t, tf, tn};
const CARD: [f32; 2] = [260.0, 104.0];

/// Something fetched in the background.
#[derive(Debug, Clone)]
pub enum Load<T> {
    Loading,
    Ready(T),
    Failed(String),
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum IconState {
    Loading,
    /// Registered with egui under this URI.
    Ready(String),
    Failed,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum InstancePage {
    #[default]
    Mods,
    Packs,
    Worlds,
    Replays,
    Settings,
}

#[derive(Default)]
pub struct SearchState {
    /// Id of the newest request; older responses are dropped.
    pub request: u64,
    pub loading: bool,
    pub results: Option<Result<SearchPage, String>>,
    /// Where the page being fetched starts (0: a new search, which replaces the results; more:
    /// the next page, added to them).
    pub more_from: usize,
    /// Number of API hits consumed, including any repeated across pages.
    pub loaded: usize,
    /// Why the last next page failed; it's asked for again only on Retry, so a rate limit
    /// isn't hit again every frame.
    pub more_failed: Option<String>,
    /// Owner the results were fetched for (an instance id, or `SEARCH_OWNER` for Discover).
    pub instance: Option<String>,
    pub selected: Vec<arctic_core::mods::ProjectHit>,
}

/// Under a result list: when its end scrolls into view and there are more, the next page is
/// asked for. Returns where it starts, if it's time.
pub(super) fn more_on_scroll(
    ui: &mut egui::Ui,
    p: &crate::theme::Palette,
    search: &SearchState,
) -> Option<usize> {
    let shown = more_to_load(search)?;
    if let Some(e) = &search.more_failed {
        let retry = ui
            .horizontal_wrapped(|ui| {
                ui.label(
                    egui::RichText::new(tf!("instances.load_more_failed", e = e)).color(p.error),
                );
                crate::widgets::field_button(ui, p, t!("instances.retry"), true).clicked()
            })
            .inner;
        return next_page(search, shown, false, retry);
    }
    let end = ui
        .horizontal(|ui| {
            ui.spinner();
            ui.label(egui::RichText::new(t!("instances.loading_more")).color(p.muted));
        })
        .response;
    next_page(search, shown, ui.is_rect_visible(end.rect), false)
}

/// How many results are shown, when there are more to load.
fn more_to_load(search: &SearchState) -> Option<usize> {
    let Some(Ok(page)) = &search.results else {
        return None;
    };
    let loaded = search.loaded.max(page.hits.len());
    (loaded > 0 && loaded < page.total).then_some(loaded)
}

/// Whether to ask for the page after `shown`: when the list end comes into view, or after a
/// failed page only when the player presses Retry.
fn next_page(search: &SearchState, shown: usize, end_visible: bool, retry: bool) -> Option<usize> {
    let wanted = if search.more_failed.is_some() {
        retry
    } else {
        end_visible
    };
    (wanted && !search.loading).then_some(shown)
}

/// Stable, unique egui texture URI for a remote icon URL.
fn icon_texture_uri(url: &str) -> String {
    use std::hash::{Hash, Hasher};
    let mut hasher = std::collections::hash_map::DefaultHasher::new();
    url.hash(&mut hasher);
    format!("bytes://modicon/{:016x}", hasher.finish())
}

/// All Instances-tab UI state.
#[derive(Default)]
pub struct InstancesUi {
    pub preview: Option<preview::Preview>,
    /// Instance whose page is open (`None` = the grid).
    pub open: Option<String>,
    pub page: InstancePage,
    pub create: Option<CreateForm>,
    pub confirm_delete: bool,
    /// "Duplicate instance": copy the worlds too, and a copy is being made.
    pub dup_worlds: bool,
    pub duplicating: bool,
    pub rename: Option<String>,
    /// Cached lists and background checks, retained when switching instances.
    pub(crate) mod_scans: HashMap<String, crate::mod_tasks::ModScan>,
    /// Instances whose mods changed while their game ran; cleared when it exits.
    pub restart_pending: RestartPending,
    /// Installed-mod filter, kept separate from the Modrinth search.
    pub mod_filter: (String, String),
    /// Mods that won't start together, and a Play they stopped.
    pub clashes: clashes::ClashState,
    pub search: SearchState,
    pub installing: HashSet<String>,
    /// Where each instance's mod update check stands.
    pub mod_updates: HashMap<String, mods_page::UpdateState>,
    pub install_progress: Option<ProgressSnapshot>,
    pub icons: HashMap<String, IconState>,
    pub loader_games: HashMap<LoaderKind, Load<HashSet<String>>>,
    pub loader_versions: HashMap<(LoaderKind, String), Load<Vec<LoaderVersion>>>,
    /// Worlds of the open instance.
    pub worlds: Option<(String, Vec<arctic_core::worlds::World>)>,
    pub worlds_busy: bool,
    /// Starred worlds of the open instance.
    pub world_favorites: arctic_core::worlds::Favorites,
    /// The Worlds page shows the world trash, with what's in it and the one asked "delete for good?".
    pub worlds_trash_open: bool,
    pub worlds_trash: Vec<arctic_core::worlds::Trashed>,
    pub worlds_trash_confirm: Option<std::path::PathBuf>,
    /// Replays of the open instance.
    pub replays: Option<(String, Vec<arctic_core::replays::Replay>)>,
    pub import: Option<worlds::ImportDialog>,
    /// The trash dialog (removed instances).
    pub trash: trash::TrashUi,
    /// Project being installed ("" for an imported file).
    pub pack_installing: Option<String>,
    /// The modpack whose version list is open in the browser.
    pub pack_choosing: Option<String>,
    /// Versions of the modpacks looked at, by project id.
    pub pack_versions: HashMap<String, Load<Vec<arctic_core::mods::modpack::PackVersion>>>,
    /// The "View mods" dialog of a modpack.
    pub pack_preview: Option<pack_preview::PreviewUi>,
    /// What modpack versions contain, by version id (kept for the session).
    pub pack_previews:
        HashMap<String, Load<std::sync::Arc<arctic_core::mods::pack_preview::PackPreview>>>,
    /// Resource packs and shaders page.
    pub packs: packs::PacksUi,
    /// The discovery page.
    pub hub: hub::HubUi,
    pub(crate) content: content_install::ContentUi,
    /// Moving the open instance to another Minecraft version.
    pub retarget: Option<retarget::RetargetUi>,
    /// Moving the open instance to another mod loader.
    pub loader_switch: Option<loader_switch::LoaderUi>,
}

impl InstancesUi {
    /// Dismiss the innermost open view before leaving the Instances or Discover tab.
    pub(crate) fn go_back(&mut self, discover: bool) -> bool {
        if self.content.close_picker() || self.preview.take().is_some() {
            return true;
        }
        if self.pack_preview.take().is_some() {
            return true;
        }
        !discover && self.open.take().is_some()
    }
}

impl ArcticApp {
    pub(crate) fn instance_by_id(&self, id: &str) -> Option<&Instance> {
        if id == self.instance.id {
            return Some(&self.instance);
        }
        self.custom_instances.iter().find(|i| i.id == id)
    }

    pub(crate) fn instance_mut(&mut self, id: &str) -> Option<&mut Instance> {
        if id == self.instance.id {
            return Some(&mut self.instance);
        }
        self.custom_instances.iter_mut().find(|i| i.id == id)
    }

    /// Instance chosen on the Play tab (falls back to Arctic).
    pub(crate) fn selected_instance(&self) -> &Instance {
        self.settings
            .last_instance
            .as_deref()
            .and_then(|id| self.custom_instances.iter().find(|i| i.id == id))
            .unwrap_or(&self.instance)
    }

    /// Make `id` the instance shown on the Play page (Arctic itself is stored as `None`).
    pub(crate) fn select_instance(&mut self, id: &str) {
        self.settings.last_instance = (id != self.instance.id).then(|| id.to_owned());
    }

    /// "Fabric 0.16.9 · Minecraft 1.21.4" / "Plays any release".
    pub(crate) fn instance_subtitle(instance: &Instance) -> String {
        match (&instance.version, instance.loader.version()) {
            (Some(game), Some(loader)) => {
                tf!(
                    "instances.minecraft_2",
                    label = instance.loader.label(),
                    loader = loader,
                    game = game
                )
            }
            (Some(game), None) => tf!("instances.minecraft", game = game),
            (None, _) => t!("instances.plays_any_release").to_owned(),
        }
    }

    pub(crate) fn reload_instances(&mut self) {
        self.custom_instances = instances::list_custom(&self.dirs).unwrap_or_default();
    }

    pub(crate) fn instances_tab(&mut self, ui: &mut egui::Ui) {
        if let Some(id) = self.inst.open.clone()
            && self.instance_by_id(&id).is_some()
        {
            self.instance_page(ui, &id);
        } else {
            self.inst.open = None;
            self.instances_grid(ui);
        }
        self.content_install_dialog(ui.ctx());
    }

    /// A modpack file dropped anywhere on the Instances page installs it.
    fn take_dropped_modpack(&mut self, ui: &egui::Ui) {
        let dropped: Option<std::path::PathBuf> = ui.input(|i| {
            i.raw
                .dropped_files
                .iter()
                .map(|f| f.path().to_path_buf())
                .find(|p| {
                    p.extension().is_some_and(|e| {
                        e.eq_ignore_ascii_case("mrpack")
                            || (e.eq_ignore_ascii_case("zip")
                                && arctic_core::mods::modpack::is_modrinth_pack(p))
                    })
                })
        });
        // CurseForge packs and app instances are refused, not ignored.
        let refused = ui.input(|i| {
            i.raw.dropped_files.iter().any(|f| {
                let p = f.path();
                arctic_core::curseforge::is_curseforge_instance(p)
                    || (p.extension().is_some_and(|e| e.eq_ignore_ascii_case("zip"))
                        && arctic_core::curseforge::is_curseforge_pack(p))
            })
        });
        if refused {
            self.toasts.push(
                Kind::Error,
                t!("instances.could_not_install_modpack"),
                t!("instances.curseforge_not_supported"),
            );
            return;
        }
        if let Some(path) = dropped
            && self.inst.pack_installing.is_none()
        {
            self.inst.pack_installing = Some(String::new());
            self.tasks.install_modpack_file(Some(path));
            self.open_hub(hub::Section::Modpacks, ui.input(|i| i.time));
        }
    }

    /// Modpacks, up front: finding them under a small button isn't obvious.
    fn modpacks_banner(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        ui.add_space(6.0);
        crate::theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            crate::widgets::row(ui, |ui| {
                ui.vertical(|ui| {
                    ui.label(
                        RichText::new(t!("instances.modpacks"))
                            .size(16.0)
                            .strong()
                            .color(p.text),
                    );
                    ui.label(
                        RichText::new(t!("instances.install_a_whole_modpack_from_modrinth_in_one"))
                            .color(p.muted),
                    );
                });
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if widgets::button(
                        ui,
                        p,
                        Some(Icon::Layers),
                        t!("instances.browse_modpacks"),
                        true,
                    )
                    .clicked()
                    {
                        self.open_hub(hub::Section::Modpacks, ui.input(|i| i.time));
                    }
                });
            });
        });
        ui.add_space(10.0);
    }

    fn instances_grid(&mut self, ui: &mut egui::Ui) {
        self.take_dropped_modpack(ui);
        let ctx = ui.ctx().clone();
        self.trash_dialog(&ctx);
        let p = self.palette();
        crate::widgets::row(ui, |ui| {
            ui.vertical(|ui| {
                widgets::page_header(
                    ui,
                    p,
                    t!("instances.instances"),
                    t!("instances.separate_game_folders_each_with_its_own"),
                );
            });
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Min), |ui| {
                if widgets::button(ui, p, Some(Icon::Plus), t!("instances.new_instance"), true)
                    .clicked()
                {
                    self.open_create_dialog();
                }
                if widgets::button(ui, p, Some(Icon::Layers), t!("instances.modpacks"), false)
                    .clicked()
                {
                    self.open_hub(hub::Section::Modpacks, ui.input(|i| i.time));
                }
                if widgets::button(
                    ui,
                    p,
                    Some(Icon::Layers),
                    t!("instances.from_another_launcher"),
                    false,
                )
                .on_hover_text(t!("instances.bring_instances_worlds_and_hud_setups_over"))
                .clicked()
                {
                    self.open_migrate();
                }
                if widgets::button(ui, p, Some(Icon::Import), t!("instances.import"), false)
                    .on_hover_text(t!("instances.add_an_instance_hud_layout_or_crosshair"))
                    .clicked()
                {
                    self.open_share_import();
                }
                // Removed instances can come back: easy to find, not only in a folder.
                let removed = self.trash_count();
                if removed > 0
                    && widgets::button(
                        ui,
                        p,
                        Some(Icon::Trash),
                        &tf!("instances.trash", removed = removed),
                        false,
                    )
                    .on_hover_text(t!("instances.removed_instances_to_bring_back_or_delete"))
                    .clicked()
                {
                    self.open_trash();
                }
            });
        });
        self.modpacks_banner(ui);
        let mut all = vec![self.instance.clone()];
        all.extend(self.custom_instances.iter().cloned());
        ui.horizontal_wrapped(|ui| {
            ui.spacing_mut().item_spacing = vec2(14.0, 14.0);
            for instance in &all {
                if self.instance_card(ui, instance) {
                    self.open_instance(&instance.id);
                }
            }
        });
        if self.custom_instances.is_empty() {
            ui.add_space(18.0);
            ui.label(
                RichText::new(t!("instances.create_a_fabric_quilt_neoforge_or_forge"))
                    .color(p.muted),
            );
        }
    }

    /// Returns true when clicked.
    fn instance_card(&mut self, ui: &mut egui::Ui, instance: &Instance) -> bool {
        let p = self.palette();
        let selected = self.selected_instance().id == instance.id;
        let (rect, response, _) = widgets::hover_card(ui, p, CARD.into(), selected);
        let emblem_rect =
            egui::Rect::from_min_size(rect.left_top() + vec2(16.0, 22.0), vec2(58.0, 58.0));
        let emblem = widgets::emblem_at(
            ui,
            p,
            &instance.icon,
            emblem_rect,
            response.id.with("emblem"),
        );
        self.icon_picker(&emblem, &instance.id);
        let text_x = emblem_rect.right() + 14.0;
        let text_w = rect.right() - text_x - 12.0;
        widgets::text_elided(
            ui.painter(),
            egui::pos2(text_x, rect.top() + 36.0),
            &instance.name,
            FontId::proportional(16.5),
            p.text,
            text_w,
        );
        widgets::text_elided(
            ui.painter(),
            egui::pos2(text_x, rect.top() + 60.0),
            &Self::instance_subtitle(instance),
            FontId::proportional(12.0),
            p.muted,
            text_w,
        );
        if selected {
            ui.painter().text(
                egui::pos2(text_x, rect.top() + 80.0),
                Align2::LEFT_CENTER,
                t!("instances.selected_on_play"),
                FontId::proportional(11.0),
                p.accent,
            );
        }
        response.clicked() && !emblem.clicked()
    }

    pub(crate) fn open_instance(&mut self, id: &str) {
        self.inst.open = Some(id.to_owned());
        self.inst.page = if self
            .instance_by_id(id)
            .is_some_and(|i| i.loader.kind().is_some())
        {
            InstancePage::Mods
        } else {
            InstancePage::Worlds
        };
        self.inst.worlds = None;
        self.inst.worlds_trash_open = false;
        self.inst.worlds_trash_confirm = None;
        self.inst.import = None;
        self.inst.confirm_delete = false;
        self.inst.rename = None;
        self.check_mods(id, false);
    }

    /// Re-read after a local edit; coalesced if a scan is already running.
    /// Remember that mods changed, if (and only if) that instance's game is running now.
    pub(crate) fn note_mod_change(&mut self, id: &str) {
        let running = self.runs.game_running(&self.dirs, id);
        self.inst
            .restart_pending
            .note(self.dirs.instance_dir(id), running);
    }

    /// The mod folder changed on a running instance and the game has not exited since.
    pub(crate) fn needs_restart(&self, id: &str) -> bool {
        self.inst.restart_pending.shown(
            &self.dirs.instance_dir(id),
            self.runs.game_running(&self.dirs, id),
        )
    }

    pub(crate) fn refresh_mods(&mut self, id: &str) {
        self.check_mods(id, true);
    }

    /// The scan reads JARs in the background. The tracking index is available immediately.
    pub(super) fn check_mods(&mut self, id: &str, force: bool) {
        let Some(instance) = self.instance_by_id(id) else {
            return;
        };
        let key = crate::mod_tasks::ScanKey::new(instance, &self.dirs);
        let state = self.inst.mod_scans.entry(id.to_owned()).or_default();
        if let Some((request, previous)) = state.begin(key.clone(), force) {
            self.tasks.scan_mods(id.to_owned(), request, key, previous);
        }
    }

    /// Texture URI for an icon URL, fetching it on first use.
    pub(crate) fn icon_uri(&mut self, url: &str) -> Option<String> {
        match self.inst.icons.get(url) {
            Some(IconState::Ready(uri)) => Some(uri.clone()),
            Some(_) => None,
            None => {
                self.inst.icons.insert(url.to_owned(), IconState::Loading);
                self.tasks.mod_icon(url.to_owned());
                None
            }
        }
    }

    /// Background results for this module.
    pub(crate) fn on_instances_event(&mut self, event: Event, ctx: &egui::Context) {
        match event {
            Event::ModsScanned(id, request, result) => {
                if self
                    .inst
                    .mod_scans
                    .get_mut(&id)
                    .is_some_and(|state| state.complete(request, result))
                {
                    self.refresh_mods(&id);
                }
            }
            Event::LoaderGames(kind, result) => {
                let state = match result {
                    Ok(list) => Load::Ready(list.into_iter().collect()),
                    Err(e) => Load::Failed(e),
                };
                self.inst.loader_games.insert(kind, state);
                self.create_form_defaults();
            }
            Event::PackVersions(project, result) => {
                let state = match result {
                    Ok(list) => Load::Ready(list),
                    Err(e) => Load::Failed(e),
                };
                self.inst.pack_versions.insert(project, state);
            }
            Event::PackPreview(version, result) => {
                let state = match result {
                    Ok(preview) => Load::Ready(preview),
                    Err(e) => Load::Failed(e),
                };
                self.inst.pack_previews.insert(version, state);
            }
            Event::LoaderVersions(kind, game, result) => {
                let state = match result {
                    Ok(list) => Load::Ready(list),
                    Err(e) => Load::Failed(e),
                };
                self.inst.loader_versions.insert((kind, game), state);
                self.create_form_defaults();
            }
            Event::HubTags(result) => self.on_hub_tags(result),
            Event::ContentProgress(job, progress) => self.inst.content.set_progress(job, progress),
            Event::ContentItemInstalled(job, project) => {
                self.on_content_item_installed(job, &project)
            }
            Event::ContentInstalled(job, report) => self.on_content_installed(job, report),
            Event::ContentRemoved(removal) => self.on_hub_content_removed(removal),
            Event::ModSearch(request, result) => {
                if let Ok(page) = &result {
                    for hit in &page.hits {
                        crate::fonts::ensure_for(
                            ctx,
                            &format!("{}{}{}", hit.title, hit.description, hit.author),
                        );
                    }
                }
                if request == self.inst.search.request {
                    let search = &mut self.inst.search;
                    search.loading = false;
                    let offset = std::mem::take(&mut search.more_from);
                    if let Ok(page) = &result {
                        search.loaded = if page.hits.is_empty() {
                            page.total
                        } else {
                            offset + page.hits.len()
                        };
                    }
                    match (offset > 0, &mut search.results, result) {
                        // The next page: added (a project already listed isn't listed twice).
                        (true, Some(Ok(shown)), Ok(page)) => {
                            for hit in page.hits {
                                if !shown.hits.iter().any(|h| h.project_id == hit.project_id) {
                                    shown.hits.push(hit);
                                }
                            }
                            shown.total = page.total;
                        }
                        // A next page that failed leaves what's shown, with a Retry under it.
                        (true, Some(Ok(_)), Err(e)) => {
                            log::warn!("loading more results: {e}");
                            search.more_failed = Some(e);
                        }
                        (_, results, result) => *results = Some(result),
                    }
                }
            }
            Event::ModProgress(p) => self.inst.install_progress = Some(p),
            Event::ModUpdatesChecked(instance, result) => {
                let state = match result {
                    Ok(list) => mods_page::UpdateState::Ready(list),
                    Err(e) => mods_page::UpdateState::Failed(e),
                };
                self.inst.mod_updates.insert(instance, state);
            }
            Event::ModUpdatesApplied(instance, result) => {
                if let Some(mods_page::UpdateState::Applying {
                    projects,
                    mut prior,
                }) = self.inst.mod_updates.remove(&instance)
                {
                    if let Ok((_, failed)) = &result {
                        prior.retain(|update| {
                            !projects.contains(&update.project_id)
                                || failed.contains(&update.project_id)
                        });
                    }
                    self.inst
                        .mod_updates
                        .insert(instance.clone(), mods_page::UpdateState::Ready(prior));
                }
                self.inst.install_progress = None;
                match result {
                    Ok((installed, failed)) => {
                        if installed > 0 {
                            self.note_mod_change(&instance);
                        }
                        let note = if failed.is_empty() {
                            String::new()
                        } else {
                            tf!("instances.could_not_be_updated", count = failed.len())
                        };
                        if installed == 0 && !failed.is_empty() {
                            self.toasts.push(
                                Kind::Error,
                                t!("instances.could_not_update_mods"),
                                note,
                            );
                        } else {
                            self.toasts.push(
                                Kind::Success,
                                tn!("instances.updated_file", installed),
                                note,
                            );
                        }
                    }
                    Err(e) => {
                        self.toasts
                            .push(Kind::Error, t!("instances.could_not_update_mods"), e)
                    }
                }
                self.refresh_mods(&instance);
            }
            Event::RetargetChecked(instance, version, result) => {
                self.on_retarget_checked(instance, version, result)
            }
            Event::Retargeted(instance, version, result) => {
                self.on_retargeted(instance, version, result)
            }
            Event::LoaderChecked(instance, loader, result) => {
                self.on_loader_checked(instance, loader, result)
            }
            Event::LoaderSwitched(instance, loader, result) => {
                self.on_loader_switched(instance, loader, result)
            }
            Event::ModInstalled(instance_id, project_id, result) => {
                self.inst.installing.remove(&project_id);
                if self.inst.installing.is_empty() {
                    self.inst.install_progress = None;
                }
                match result {
                    Ok(installed) => {
                        if !installed.is_empty() {
                            self.note_mod_change(&instance_id);
                        }
                        let names: Vec<&str> = installed.iter().map(|m| m.title.as_str()).collect();
                        let title = match names.split_first() {
                            Some((first, [])) => tf!("instances.installed_3", first = first),
                            Some((first, rest)) => {
                                tf!(
                                    "instances.installed_dependencies",
                                    first = first,
                                    count = rest.len()
                                )
                            }
                            None => "Already installed".to_owned(),
                        };
                        self.toasts.push(Kind::Success, title, "");
                    }
                    Err(e) => {
                        self.toasts
                            .push(Kind::Error, t!("instances.could_not_install_mod"), e)
                    }
                }
                if self.inst.open.as_deref() == Some(instance_id.as_str()) {
                    self.refresh_mods(&instance_id);
                }
            }
            Event::ModGalleryImage(url, result) => {
                self.inst.hub.banners.image_result(ctx, &url, &result);
                if let Some(preview) = &mut self.inst.preview {
                    preview.gallery_result(url, result);
                }
            }
            Event::HubBanner(project, url) => self.inst.hub.banners.source_result(project, url),
            Event::ModIcon(url, result) => {
                let state = match result {
                    Ok(bytes) => {
                        let uri = icon_texture_uri(&url);
                        ctx.include_bytes(uri.clone(), bytes);
                        IconState::Ready(uri)
                    }
                    Err(_) => IconState::Failed,
                };
                self.inst.icons.insert(url, state);
            }
            _ => {}
        }
    }
}

/// Instances whose mods changed while their game ran, so the game needs a restart.
#[derive(Default)]
pub struct RestartPending(HashSet<PathBuf>);

impl RestartPending {
    /// A mod was added, removed or switched; counts only while the game is running.
    pub fn note(&mut self, instance_dir: PathBuf, game_running: bool) {
        if game_running {
            self.0.insert(instance_dir);
        }
    }

    /// A game of the instance exited; the notice ends with its last copy.
    pub fn exited(&mut self, instance_dir: &Path, still_running: bool) {
        if !still_running {
            self.0.remove(instance_dir);
        }
    }

    pub fn shown(&self, instance_dir: &Path, game_running: bool) -> bool {
        game_running && self.0.contains(instance_dir)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn restart_notice_follows_the_running_game() {
        let mut pending = RestartPending::default();
        let instance = Path::new("profiles/default/instances/a");
        let other_profile = Path::new("profiles/other/instances/a");
        pending.note(instance.into(), false);
        assert!(!pending.shown(instance, false) && !pending.shown(instance, true));
        pending.note(instance.into(), true);
        assert!(pending.shown(instance, true));
        assert!(
            !pending.shown(other_profile, true),
            "other profiles stay quiet"
        );
        pending.exited(other_profile, false);
        pending.exited(instance, true);
        assert!(pending.shown(instance, true), "another copy still runs");
        pending.exited(instance, false);
        assert!(!pending.shown(instance, true));
        pending.note(instance.into(), false);
        assert!(
            !pending.shown(instance, true),
            "changes with no game stay quiet"
        );
    }

    use arctic_core::mods::ProjectHit;

    fn hit(id: &str) -> ProjectHit {
        ProjectHit {
            project_id: id.into(),
            slug: id.into(),
            title: id.into(),
            description: String::new(),
            author: String::new(),
            downloads: 0,
            follows: 0,
            icon_url: None,
            featured_gallery: None,
            categories: vec![],
            game_versions: vec![],
        }
    }

    fn showing(shown: usize, total: usize) -> SearchState {
        SearchState {
            results: Some(Ok(SearchPage {
                hits: (0..shown).map(|i| hit(&i.to_string())).collect(),
                total,
            })),
            ..Default::default()
        }
    }

    #[test]
    fn next_page_starts_after_the_shown_results_only_when_there_are_more() {
        assert_eq!(more_to_load(&showing(20, 45)), Some(20));
        assert_eq!(more_to_load(&showing(45, 45)), None);
        assert_eq!(more_to_load(&showing(0, 0)), None);
        assert_eq!(more_to_load(&SearchState::default()), None);
        let failed = SearchState {
            results: Some(Err("rate limit".into())),
            ..Default::default()
        };
        assert_eq!(more_to_load(&failed), None);
    }

    #[test]
    fn next_page_loads_on_scroll_but_a_failed_page_waits_for_retry() {
        let mut search = showing(20, 45);
        assert_eq!(next_page(&search, 20, true, false), Some(20));
        assert_eq!(next_page(&search, 20, false, false), None);
        search.loading = true;
        assert_eq!(next_page(&search, 20, true, false), None);
        search.loading = false;
        // After a failure (a 429, say) a visible list end doesn't ask again every frame.
        search.more_failed = Some("Modrinth rate limit reached".into());
        assert_eq!(next_page(&search, 20, true, false), None);
        assert_eq!(next_page(&search, 20, false, true), Some(20));
    }
}
