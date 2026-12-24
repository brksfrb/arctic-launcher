//! Worlds of an instance: list, import (other launchers, instances, .zip),
//! back up and move to trash.

use std::collections::HashSet;
use std::path::PathBuf;
use std::time::SystemTime;

use arctic_core::instances::Instance;
use arctic_core::worlds::{self, Source, World};
use eframe::egui::{self, CornerRadius, Id, Modal, RichText, Sense, vec2};

use crate::app::ArcticApp;
use crate::art::icons::{self, Icon};
use crate::motion::format_bytes;
use crate::toasts::Kind;
use crate::{t, tf, tn};
use crate::{theme, widgets};
const ICON: f32 = 44.0;

/// The "Import worlds" dialog.
pub struct ImportDialog {
    sources: Vec<Source>,
    source: usize,
    picked: HashSet<PathBuf>,
}

impl ArcticApp {
    pub(super) fn worlds_page(&mut self, ui: &mut egui::Ui, instance: &Instance) {
        let p = self.palette();
        let saves = instance.game_dir(&self.dirs).join("saves");
        let list = match &self.inst.worlds {
            Some((id, list)) if *id == instance.id => list.clone(),
            _ => {
                self.refresh_worlds(instance);
                Vec::new()
            }
        };
        if self.inst.worlds_trash_open {
            self.world_trash_view(ui, instance, &saves);
            return;
        }
        crate::widgets::row(ui, |ui| {
            ui.label(RichText::new(tf!("instances.worlds_2", count = list.len())).color(p.muted));
            if self.inst.worlds_busy {
                ui.spinner();
            }
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                if widgets::button(ui, p, Some(Icon::Plus), t!("instances.import_worlds"), true)
                    .clicked()
                {
                    self.open_import(instance);
                }
                if widgets::button(ui, p, None, t!("instances.from_a_zip"), false).clicked() {
                    self.tasks
                        .import_world_zip(instance.id.clone(), saves.clone());
                    self.inst.worlds_busy = true;
                }
                if widgets::icon_button(ui, p, Icon::Folder, t!("instances.open_saves_folder"))
                    .clicked()
                {
                    let _ = std::fs::create_dir_all(&saves);
                    let _ = open::that_detached(&saves);
                }
                let trashed = worlds::list_trash(&saves).len();
                if widgets::button(
                    ui,
                    p,
                    Some(Icon::Trash),
                    &tf!("instances.world_trash", count = trashed),
                    false,
                )
                .on_hover_text(tf!(
                    "instances.world_trash_hint",
                    days = worlds::TRASH_KEEP_DAYS
                ))
                .clicked()
                {
                    self.inst.worlds_trash = worlds::list_trash(&saves);
                    self.inst.worlds_trash_confirm = None;
                    self.inst.worlds_trash_open = true;
                }
            });
        });
        ui.add_space(8.0);
        if list.is_empty() {
            theme::card(p).show(ui, |ui| {
                ui.set_width(ui.available_width());
                ui.vertical_centered(|ui| {
                    ui.add_space(10.0);
                    ui.label(
                        RichText::new(t!("instances.no_worlds_yet"))
                            .size(17.0)
                            .strong()
                            .color(p.text),
                    );
                    ui.label(
                        RichText::new(t!("instances.play_to_create_one_or_import_worlds_from"))
                            .color(p.muted),
                    );
                    ui.add_space(10.0);
                });
            });
        } else {
            theme::card(p).show(ui, |ui| {
                ui.set_width(ui.available_width());
                for world in &list {
                    self.world_row(ui, instance, world);
                    ui.add_space(4.0);
                }
            });
        }
        self.world_drop_zone(ui, instance, &saves);
    }

    fn world_drop_zone(&mut self, ui: &egui::Ui, instance: &Instance, saves: &std::path::Path) {
        let is_world_drop = |p: &std::path::Path| {
            p.is_dir() || p.extension().is_some_and(|e| e.eq_ignore_ascii_case("zip"))
        };
        if ui.input(|i| {
            i.raw
                .hovered_files
                .iter()
                .any(|f| f.path.as_deref().is_none_or(is_world_drop))
        }) {
            let p = self.palette();
            let rect = ui.max_rect();
            ui.painter()
                .rect_filled(rect, 10.0, p.accent.gamma_multiply(0.12));
            ui.painter().text(
                rect.center(),
                egui::Align2::CENTER_CENTER,
                t!("instances.drop_to_add_these_worlds"),
                egui::FontId::proportional(18.0),
                p.text,
            );
        }
        let dropped: Vec<PathBuf> = ui.input(|i| {
            i.raw
                .dropped_files
                .iter()
                .map(|f| f.path().to_path_buf())
                .filter(|p| is_world_drop(p))
                .collect()
        });
        if !dropped.is_empty() && !self.inst.worlds_busy {
            self.tasks
                .import_world_paths(instance.id.clone(), dropped, saves.to_path_buf());
            self.inst.worlds_busy = true;
        }
    }

    fn world_row(&mut self, ui: &mut egui::Ui, instance: &Instance, world: &World) {
        let p = self.palette();
        ui.horizontal(|ui| {
            match world
                .icon
                .as_ref()
                .and_then(|icon| world_icon_uri(ui.ctx(), icon))
            {
                Some(uri) => {
                    ui.add(
                        egui::Image::new(uri)
                            .fit_to_exact_size(vec2(ICON, ICON))
                            .corner_radius(CornerRadius::same(8)),
                    );
                }
                None => {
                    let (rect, _) = ui.allocate_exact_size(vec2(ICON, ICON), Sense::hover());
                    ui.painter()
                        .rect_filled(rect, CornerRadius::same(8), p.surface_hover);
                    icons::draw(ui.painter(), Icon::Layers, rect.shrink(12.0), p.muted);
                }
            }
            let starred = self.inst.world_favorites.contains(&world.folder);
            let star = if starred {
                Icon::StarFilled
            } else {
                Icon::Star
            };
            let tip = if starred {
                t!("instances.unfavorite_world")
            } else {
                t!("instances.favorite_world")
            };
            if widgets::icon_button(ui, p, star, tip).clicked() {
                let file = self.favorites_file(instance);
                if let Err(e) = self.inst.world_favorites.toggle(&world.folder, &file) {
                    self.toasts.push(
                        Kind::Error,
                        t!("instances.could_not_save_favorite"),
                        e.to_string(),
                    );
                }
                self.refresh_worlds(instance);
            }
            ui.vertical(|ui| {
                ui.label(RichText::new(&world.name).strong().color(p.text));
                let detail = format!(
                    "{} · {} · {}",
                    world.folder,
                    ago(world.last_played),
                    format_bytes(world.size)
                );
                ui.label(RichText::new(detail).small().color(p.muted));
            });
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                let locked = self.inst.world_favorites.contains(&world.folder);
                let clicked = if locked {
                    ui.add_enabled_ui(false, |ui| {
                        widgets::icon_button(
                            ui,
                            p,
                            Icon::Trash,
                            t!("instances.favorite_world_cannot_delete"),
                        )
                    })
                    .inner
                    .on_disabled_hover_text(t!("instances.favorite_world_cannot_delete"))
                    .clicked()
                } else {
                    widgets::icon_button(ui, p, Icon::Trash, t!("instances.move_to_trash"))
                        .clicked()
                };
                if clicked && !locked {
                    let saves = instance.game_dir(&self.dirs).join("saves");
                    match worlds::trash_unless_favorite(
                        world,
                        &saves,
                        &instance.id,
                        &self.inst.world_favorites,
                    ) {
                        Ok(()) => self.toasts.push(
                            Kind::Info,
                            tf!("instances.moved_to_trash", name = world.name),
                            tf!("instances.world_trash_kept", days = worlds::TRASH_KEEP_DAYS),
                        ),
                        Err(e) => self.toasts.push(
                            Kind::Error,
                            t!("instances.could_not_move_world"),
                            e.to_string(),
                        ),
                    }
                    self.refresh_worlds(instance);
                }
                if widgets::icon_button(ui, p, Icon::Copy, t!("instances.back_up_to_a_zip"))
                    .clicked()
                {
                    let backups = self
                        .dirs
                        .instance_dir(&instance.id)
                        .join(worlds::BACKUPS_DIR);
                    self.tasks
                        .backup_world(instance.id.clone(), world.clone(), backups);
                    self.inst.worlds_busy = true;
                }
                if widgets::icon_button(ui, p, Icon::Folder, t!("instances.open_world_folder"))
                    .clicked()
                {
                    let _ = open::that_detached(&world.path);
                }
                if widgets::icon_button(ui, p, Icon::Play, t!("instances.play_this_world_1_20"))
                    .clicked()
                {
                    // Asks first; Play then selects this instance and starts the game.
                    self.world_confirm = Some(super::super::play_worlds::WorldConfirm {
                        folder: world.folder.clone(),
                        name: world.name.clone(),
                        select: Some((!instance.is_default()).then(|| instance.id.clone())),
                        shown: false,
                    });
                }
            });
        });
    }

    pub(super) fn refresh_worlds(&mut self, instance: &Instance) {
        let saves = instance.game_dir(&self.dirs).join("saves");
        let mut list = worlds::list(&saves);
        self.inst.world_favorites = worlds::Favorites::load(&self.favorites_file(instance));
        worlds::sort_favorites_first(&mut list, &self.inst.world_favorites);
        self.inst.worlds = Some((instance.id.clone(), list));
    }

    fn favorites_file(&self, instance: &Instance) -> PathBuf {
        worlds::favorites_file(&self.dirs.instance_dir(&instance.id))
    }

    /// The world trash: restore or delete for good (after asking).
    fn world_trash_view(
        &mut self,
        ui: &mut egui::Ui,
        instance: &Instance,
        saves: &std::path::Path,
    ) {
        let p = self.palette();
        let list = self.inst.worlds_trash.clone();
        let confirm = self.inst.worlds_trash_confirm.clone();
        let mut restore = None;
        let mut delete = None;
        crate::widgets::row(ui, |ui| {
            ui.label(
                RichText::new(tf!(
                    "instances.world_trash_note",
                    days = worlds::TRASH_KEEP_DAYS
                ))
                .color(p.muted),
            );
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                if widgets::button(ui, p, None, t!("instances.back_to_worlds"), false).clicked() {
                    self.inst.worlds_trash_open = false;
                    self.inst.worlds_trash_confirm = None;
                }
            });
        });
        ui.add_space(8.0);
        theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            if list.is_empty() {
                ui.label(RichText::new(t!("instances.nothing_here")).color(p.muted));
            }
            for item in &list {
                ui.horizontal(|ui| {
                    ui.vertical(|ui| {
                        ui.label(RichText::new(&item.name).strong().color(p.text));
                        let when = if item.deleted_at == 0 {
                            t!("instances.removed").to_owned()
                        } else {
                            let at = std::time::UNIX_EPOCH
                                + std::time::Duration::from_secs(item.deleted_at);
                            tf!("instances.removed_2", value = ago(Some(at)))
                        };
                        ui.label(
                            RichText::new(format!(
                                "{} · {} · {}",
                                item.folder,
                                when,
                                format_bytes(item.size)
                            ))
                            .small()
                            .color(p.muted),
                        );
                    });
                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        if confirm.as_ref() == Some(&item.dir) {
                            if widgets::button(
                                ui,
                                p,
                                Some(Icon::Trash),
                                t!("instances.yes_delete"),
                                true,
                            )
                            .clicked()
                            {
                                delete = Some(item.clone());
                            }
                            ui.label(
                                RichText::new(t!("instances.world_delete_sure")).color(p.error),
                            );
                        } else {
                            if widgets::icon_button(
                                ui,
                                p,
                                Icon::Trash,
                                t!("instances.delete_for_good"),
                            )
                            .clicked()
                            {
                                self.inst.worlds_trash_confirm = Some(item.dir.clone());
                            }
                            if widgets::button(ui, p, None, t!("instances.restore"), false)
                                .clicked()
                            {
                                restore = Some(item.clone());
                            }
                        }
                    });
                });
                ui.add_space(4.0);
            }
        });
        if let Some(item) = restore {
            match worlds::restore(&item, saves) {
                Ok(folder) => {
                    let file = self.favorites_file(instance);
                    let _ = self
                        .inst
                        .world_favorites
                        .rename(&item.folder, &folder, &file);
                    self.toasts.push(
                        Kind::Success,
                        tf!("instances.world_restored", name = item.name),
                        folder,
                    );
                }
                Err(e) => self.toasts.push(
                    Kind::Error,
                    t!("instances.could_not_restore_it"),
                    e.to_string(),
                ),
            }
            self.inst.worlds_trash = worlds::list_trash(saves);
            self.refresh_worlds(instance);
        }
        if let Some(item) = delete {
            if let Err(e) = worlds::delete_forever(&item, saves) {
                self.toasts.push(
                    Kind::Error,
                    t!("instances.could_not_delete_it"),
                    e.to_string(),
                );
            }
            self.inst.worlds_trash_confirm = None;
            self.inst.worlds_trash = worlds::list_trash(saves);
        }
    }

    fn open_import(&mut self, instance: &Instance) {
        let saves = instance.game_dir(&self.dirs).join("saves");
        let sources = worlds::sources(&self.dirs, &saves);
        if sources.is_empty() {
            self.toasts.push(
                Kind::Info,
                t!("instances.no_worlds_found_to_import"),
                t!("instances.checked_the_minecraft_launcher_prism"),
            );
            return;
        }
        self.inst.import = Some(ImportDialog {
            sources,
            source: 0,
            picked: HashSet::new(),
        });
    }

    /// The import dialog, when open. Shown from the Instances tab.
    pub(crate) fn import_worlds_dialog(&mut self, ctx: &egui::Context) {
        let Some(id) = self.inst.open.clone() else {
            return;
        };
        let Some(instance) = self.instance_by_id(&id).cloned() else {
            return;
        };
        let Some(mut dialog) = self.inst.import.take() else {
            return;
        };
        let p = self.palette();
        let mut submit = false;
        let modal = Modal::new(Id::new("import_worlds"))
            .frame(super::detail::dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(520.0);
                crate::widgets::lift_controls(ui, p);
                ui.label(
                    RichText::new(t!("instances.import_worlds"))
                        .size(22.0)
                        .strong()
                        .color(p.text),
                );
                ui.label(
                    RichText::new(t!("instances.copies_are_made_the_originals_stay_where"))
                        .color(p.muted),
                );
                ui.add_space(8.0);
                widgets::modal_combo("import_source")
                    .width(ui.available_width())
                    .selected_text(dialog.sources[dialog.source].label.clone())
                    .show_ui(ui, |ui| {
                        for (i, s) in dialog.sources.iter().enumerate() {
                            if ui.selectable_label(dialog.source == i, &s.label).clicked() {
                                dialog.source = i;
                                dialog.picked.clear();
                            }
                        }
                    });
                ui.add_space(6.0);
                let found = worlds::list(&dialog.sources[dialog.source].saves);
                egui::ScrollArea::vertical()
                    .max_height(300.0)
                    .show(ui, |ui| {
                        for w in &found {
                            let mut on = dialog.picked.contains(&w.path);
                            let label = format!(
                                "{}  ({}, {})",
                                w.name,
                                ago(w.last_played),
                                format_bytes(w.size)
                            );
                            if ui.checkbox(&mut on, label).changed() {
                                if on {
                                    dialog.picked.insert(w.path.clone());
                                } else {
                                    dialog.picked.remove(&w.path);
                                }
                            }
                        }
                    });
                ui.add_space(10.0);
                crate::widgets::row(ui, |ui| {
                    if crate::widgets::button(ui, p, None, t!("instances.cancel"), false).clicked()
                    {
                        ui.close();
                    }
                    let n = dialog.picked.len();
                    let text = match n {
                        0 => t!("instances.import").to_owned(),
                        1 => t!("instances.import_1_world").to_owned(),
                        n => tf!("instances.import_worlds_2", n_value = n),
                    };
                    let go = ui
                        .add_enabled_ui(n > 0, |ui| {
                            widgets::button(ui, p, Some(Icon::Plus), &text, true)
                        })
                        .inner;
                    submit = n > 0 && go.clicked();
                });
            });
        if submit {
            let saves = instance.game_dir(&self.dirs).join("saves");
            let picked: Vec<PathBuf> = dialog.picked.into_iter().collect();
            self.tasks.import_worlds(instance.id.clone(), picked, saves);
            self.inst.worlds_busy = true;
            return;
        }
        if !modal.should_close() {
            self.inst.import = Some(dialog);
        }
    }

    /// Background world jobs finished.
    pub(crate) fn on_worlds_done(&mut self, instance_id: String, result: Result<String, String>) {
        self.inst.worlds_busy = false;
        match result {
            Ok(message) => self.toasts.push(Kind::Success, message, ""),
            Err(e) => self
                .toasts
                .push(Kind::Error, t!("instances.world_operation_failed"), e),
        }
        if let Some(instance) = self.instance_by_id(&instance_id).cloned() {
            self.refresh_worlds(&instance);
        }
    }
}

/// Register a world's icon.png with egui (once per file version).
fn world_icon_uri(ctx: &egui::Context, path: &std::path::Path) -> Option<String> {
    use std::hash::{Hash, Hasher};
    let modified = std::fs::metadata(path).and_then(|m| m.modified()).ok();
    let mut hasher = std::collections::hash_map::DefaultHasher::new();
    path.hash(&mut hasher);
    modified.hash(&mut hasher);
    let uri = format!("bytes://world-icon/{:016x}.png", hasher.finish());
    let known = ctx.data(|d| d.get_temp::<bool>(Id::new(&uri)).is_some());
    if !known {
        let bytes = std::fs::read(path).ok()?;
        ctx.include_bytes(uri.clone(), bytes);
        ctx.data_mut(|d| d.insert_temp(Id::new(&uri), true));
    }
    Some(uri)
}

/// "3 days ago"
pub(super) fn ago(time: Option<SystemTime>) -> String {
    let Some(secs) = time.and_then(|t| t.elapsed().ok()).map(|d| d.as_secs()) else {
        return t!("instances.never_played").into();
    };
    match secs {
        0..60 => t!("instances.just_now").into(),
        60..3600 => tn!("common.minutes_ago", secs / 60),
        3600..86_400 => tn!("common.hours_ago", secs / 3600),
        86_400..2_592_000 => tn!("common.days_ago", secs / 86_400),
        _ => tn!("common.months_ago", secs / 2_592_000),
    }
}

#[cfg(test)]
mod tests {
    use std::time::Duration;

    use super::*;

    #[test]
    fn relative_times() {
        let at = |secs| Some(SystemTime::now() - Duration::from_secs(secs));
        assert_eq!(ago(at(5)), "just now");
        assert_eq!(ago(at(120)), "2 minutes ago");
        assert_eq!(ago(at(3600)), "1 hour ago");
        assert_eq!(ago(at(3 * 86_400)), "3 days ago");
        assert_eq!(ago(None), "never played");
    }
}
