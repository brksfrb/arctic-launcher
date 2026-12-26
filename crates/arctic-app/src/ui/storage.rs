//! Choosing folders: Settings → Storage (where the launcher keeps everything) and an instance's
//! game folder (its worlds, mods and packs).

use std::path::{Path, PathBuf};

use arctic_core::instances::{FolderChange, Instance};
use arctic_core::storage::RootSource;
use arctic_core::storage::location::{self, GameFolder, MoveOutcome, Target};
use eframe::egui::{self, Id, Modal, RichText};

use super::dialogs::dialog_frame;
use crate::app::ArcticApp;
use crate::art::icons::Icon;
use crate::motion::format_bytes;
use crate::storage_tasks::{Checked, StorageEvent};
use crate::theme::Palette;
use crate::toasts::Kind;
use crate::widgets;
use crate::{t, tf};
const DIALOG_WIDTH: f32 = 460.0;
/// Instances listed in a dialog before "and N more".
const LISTED: usize = 5;

#[derive(Default)]
pub struct StorageUi {
    /// Where the data folder is and why (read once).
    source: Option<RootSource>,
    dialog: Option<Dialog>,
    folder: Option<FolderDialog>,
}

enum Dialog {
    Check(Checked),
    Moving {
        to: PathBuf,
        done: u64,
        total: u64,
    },
    /// The move to `to` failed with `error`; nothing was lost and it can be continued.
    Failed {
        to: PathBuf,
        error: String,
        /// Bytes the move copies (counted once, before it started).
        size: u64,
    },
    /// Copying or changing the location failed outside a move (using existing files).
    Problem(String),
}

/// Switching an instance's game folder.
struct FolderDialog {
    id: String,
    /// `None`: back inside the instance's own folder.
    folder: Option<PathBuf>,
    empty: bool,
    busy: bool,
}

fn path_text(p: &Palette, path: &Path) -> RichText {
    RichText::new(path.display().to_string())
        .monospace()
        .color(p.text)
}

fn note(ui: &mut egui::Ui, p: &Palette, text: impl Into<String>) {
    ui.label(RichText::new(text.into()).small().color(p.muted));
}

impl ArcticApp {
    pub(crate) fn root_source(&mut self) -> RootSource {
        let dirs_root = self.dirs.root().to_path_buf();
        // Screenshots run on a throwaway folder (ARCTIC_DATA_DIR): show it as the usual one,
        // and with `dialog` also the move dialog for a folder next to it.
        if crate::devshot::enabled()
            && let Ok(mode) = std::env::var("ARCTIC_DEVSHOT_STORAGE")
        {
            if mode == "dialog" && self.storage.dialog.is_none() && self.storage.source.is_none() {
                self.tasks
                    .storage_check(dirs_root.clone(), dirs_root.with_file_name("Arctic on D"));
            }
            return self
                .storage
                .source
                .get_or_insert(RootSource::Default(dirs_root))
                .clone();
        }
        self.storage
            .source
            .get_or_insert_with(|| {
                arctic_core::storage::root_source().unwrap_or(RootSource::Default(dirs_root))
            })
            .clone()
    }

    /// Settings → Storage.
    pub(crate) fn storage_section(&mut self, ui: &mut egui::Ui, p: &Palette) {
        let source = self.root_source();
        note(
            ui,
            p,
            t!("settings.game_files_java_instances_worlds_mods_packs"),
        );
        ui.label(path_text(p, self.dirs.root()));
        ui.add_space(4.0);
        widgets::row(ui, |ui| {
            if widgets::button(ui, p, Some(Icon::Folder), t!("settings.open_folder"), false)
                .clicked()
                && let Err(e) = open::that_detached(self.dirs.root())
            {
                self.toasts.push(
                    Kind::Error,
                    t!("settings.could_not_open_folder"),
                    e.to_string(),
                );
            }
            let movable = source.movable();
            let change = ui.add_enabled_ui(movable, |ui| {
                widgets::button(
                    ui,
                    p,
                    Some(Icon::Import),
                    t!("settings.change_folder"),
                    false,
                )
            });
            if change.inner.clicked() {
                self.tasks.storage_pick(self.dirs.root().to_path_buf());
            }
        });
        match &source {
            RootSource::Env(_) => {
                note(ui, p, t!("settings.set_by_the_arctic_data_dir_environment"))
            }
            RootSource::Portable(_) => note(
                ui,
                p,
                t!("settings.portable_mode_portable_txt_is_next_to_the"),
            ),
            RootSource::ChosenMissing { chosen, .. } => {
                ui.label(
                    RichText::new(tf!(
                        "settings.isnt_available_an_unplugged_drive_arctic",
                        chosen = chosen.display()
                    ))
                    .small()
                    .color(p.error),
                );
            }
            RootSource::Chosen(_) | RootSource::Default(_) => note(
                ui,
                p,
                t!("settings.another_drive_or_a_bigger_disk_change_the"),
            ),
        }
    }

    pub(crate) fn on_storage_event(&mut self, event: StorageEvent, ctx: &egui::Context) {
        match event {
            StorageEvent::Checked(checked) => self.storage.dialog = Some(Dialog::Check(checked)),
            StorageEvent::Progress(done, total) => {
                if let Some(Dialog::Moving {
                    done: d, total: t, ..
                }) = &mut self.storage.dialog
                {
                    (*d, *t) = (done, total);
                }
            }
            StorageEvent::Moved(Ok(())) => {
                let to = match self.storage.dialog.take() {
                    Some(Dialog::Moving { to, .. }) => to,
                    _ => PathBuf::new(),
                };
                self.restart_after_move(ctx, &to);
            }
            StorageEvent::Moved(Err(error)) => {
                let (to, size) = match &self.storage.dialog {
                    Some(Dialog::Moving { to, total, .. }) => (to.clone(), *total),
                    _ => (PathBuf::new(), 0),
                };
                self.storage.dialog = Some(Dialog::Failed { to, error, size });
            }
            StorageEvent::InstancePicked(id, folder, empty) => {
                self.storage.folder = Some(FolderDialog {
                    id,
                    folder: Some(folder),
                    empty,
                    busy: false,
                });
            }
            StorageEvent::InstanceMoved(id, result) => {
                self.storage.folder = None;
                match result {
                    Ok(updated) => {
                        self.update_instance(&id, |i| *i = updated);
                        self.toasts
                            .push(Kind::Success, t!("settings.game_folder_changed"), "");
                    }
                    Err(e) => self.toasts.push(
                        Kind::Error,
                        t!("settings.couldnt_change_the_game_folder"),
                        e,
                    ),
                }
            }
        }
    }

    /// The Storage dialogs (a folder to look at, the move, what went wrong).
    pub(crate) fn storage_dialog(&mut self, ctx: &egui::Context) {
        if let Some(outcome) = crate::storage_tasks::take_move_outcome(ctx) {
            self.move_outcome_toast(outcome);
        }
        self.instance_folder_dialog(ctx);
        let Some(dialog) = self.storage.dialog.take() else {
            return;
        };
        let p = self.palette();
        let moving = matches!(dialog, Dialog::Moving { .. });
        let from = self.dirs.root().to_path_buf();
        // A local server writes to the data folder like a game does.
        let game_running = self.runs.any_active() || arctic_core::self_host::any_active();
        let default = location::default_root().ok();
        let mut next: Option<Option<Dialog>> = None;
        let modal = Modal::new(Id::new("storage_dialog"))
            .frame(dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(DIALOG_WIDTH);
                match &dialog {
                    Dialog::Check(c) => next = self.check_view(ui, p, c, &from, game_running),
                    Dialog::Moving { to, done, total } => {
                        title(ui, p, t!("settings.moving_arctics_files"));
                        ui.label(path_text(p, to));
                        ui.add_space(8.0);
                        let fraction = if *total == 0 {
                            0.0
                        } else {
                            (*done as f32 / *total as f32).min(1.0)
                        };
                        ui.add(egui::ProgressBar::new(fraction).text(format!(
                            "{} of {}",
                            format_bytes(*done),
                            format_bytes(*total)
                        )));
                        note(ui, p, t!("settings.arctic_restarts_when_its_done"));
                        note(ui, p, t!("settings.the_old_files_are_removed_only_after"));
                    }
                    Dialog::Failed { to, error, size } => {
                        title(ui, p, t!("settings.the_files_couldnt_be_moved"));
                        ui.label(path_text(p, to));
                        ui.label(RichText::new(error).color(p.error));
                        note(
                            ui,
                            p,
                            tf!(
                                "settings.nothing_was_lost_the_old_folder_is_unchanged",
                                from = from.display(),
                                to = to.display()
                            ),
                        );
                        ui.add_space(8.0);
                        widgets::row(ui, |ui| {
                            let again = !game_running && default.is_some();
                            let go = ui.add_enabled_ui(again, |ui| {
                                widgets::button(ui, p, None, t!("settings.continue_the_move"), true)
                            });
                            if go.inner.clicked()
                                && let Some(default) = default.clone()
                            {
                                self.tasks.storage_move(default, from.clone(), to.clone());
                                next = Some(Some(Dialog::Moving {
                                    to: to.clone(),
                                    done: 0,
                                    total: *size,
                                }));
                            }
                            if widgets::button(ui, p, None, "OK", false).clicked() {
                                next = Some(None);
                            }
                        });
                    }
                    Dialog::Problem(e) => {
                        title(ui, p, t!("settings.the_files_couldnt_be_moved"));
                        ui.label(RichText::new(e).color(p.error));
                        ui.add_space(8.0);
                        if widgets::button(ui, p, None, "OK", true).clicked() {
                            next = Some(None);
                        }
                    }
                }
            });
        if modal.should_close() && !moving {
            next = Some(None);
        }
        self.storage.dialog = match next {
            Some(next) => next,
            None => Some(dialog),
        };
    }

    /// A picked folder: what happens if it's used. Returns the dialog's next state, if it changes.
    fn check_view(
        &mut self,
        ui: &mut egui::Ui,
        p: &Palette,
        c: &Checked,
        from: &Path,
        game_running: bool,
    ) -> Option<Option<Dialog>> {
        let mut next = None;
        let default = location::default_root().ok();
        if let Some(problem) = &c.problem {
            title(ui, p, t!("settings.cant_use_this_folder"));
            ui.label(path_text(p, &c.to));
            ui.label(RichText::new(problem).color(p.error));
        } else {
            match c.target {
                Target::Empty | Target::Resumable => {
                    if c.target == Target::Resumable {
                        title(ui, p, t!("settings.continue_the_move"));
                        ui.label(path_text(p, &c.to));
                        note(
                            ui,
                            p,
                            tf!(
                                "settings.an_earlier_move_to_this_folder_didnt_finish",
                                from = from.display()
                            ),
                        );
                    } else {
                        title(ui, p, t!("settings.move_arctics_files_here"));
                        ui.label(path_text(p, &c.to));
                        note(
                            ui,
                            p,
                            tf!(
                                "settings.move_from_arctic_restarts_when_its_done_then",
                                format_bytes = format_bytes(c.size),
                                from = from.display()
                            ),
                        );
                    }
                    note(ui, p, t!("settings.the_old_files_are_removed_only_after"));
                    outside_list(ui, p, &c.outside);
                    if game_running {
                        ui.label(
                            RichText::new(t!("settings.close_minecraft_first")).color(p.error),
                        );
                    }
                }
                Target::ArcticData => {
                    title(ui, p, t!("settings.this_folder_already_has_arctics_files"));
                    ui.label(path_text(p, &c.to));
                    note(
                        ui,
                        p,
                        tf!(
                            "settings.use_them_as_they_are_your_current_files_stay",
                            from = from.display()
                        ),
                    );
                }
                // `storage_check` turns this into a problem, which is shown above.
                Target::Other => {}
            }
        }
        portal_path_warning(ui, p, &c.to);
        ui.add_space(10.0);
        widgets::row(ui, |ui| {
            match (c.problem.is_some(), c.target) {
                (false, target @ (Target::Empty | Target::Resumable)) => {
                    let label = if target == Target::Resumable {
                        t!("settings.continue_the_move")
                    } else {
                        t!("settings.move_files")
                    };
                    let go = ui.add_enabled_ui(!game_running && default.is_some(), |ui| {
                        widgets::button(ui, p, None, label, true)
                    });
                    if go.inner.clicked()
                        && let Some(default) = default.clone()
                    {
                        self.tasks
                            .storage_move(default, from.to_path_buf(), c.to.clone());
                        next = Some(Some(Dialog::Moving {
                            to: c.to.clone(),
                            done: 0,
                            total: c.size,
                        }));
                    }
                }
                (false, Target::ArcticData) => {
                    if widgets::button(ui, p, None, t!("settings.use_these_files"), true).clicked()
                        && let Some(default) = &default
                    {
                        match location::adopt(default, &c.to) {
                            Ok(()) => {
                                next = Some(None);
                                self.restart_after_move(ui.ctx(), &c.to);
                            }
                            Err(e) => next = Some(Some(Dialog::Problem(e.to_string()))),
                        }
                    }
                }
                (false, Target::Other) | (true, _) => {}
            }
            if widgets::button(ui, p, None, t!("settings.pick_another"), false).clicked() {
                self.tasks.storage_pick(from.to_path_buf());
                next = Some(None);
            }
            if widgets::button(ui, p, None, t!("settings.cancel"), false).clicked() {
                next = Some(None);
            }
        });
        next
    }

    /// Restart onto the new folder; when that fails the files are moved all the same.
    fn restart_after_move(&mut self, ctx: &egui::Context, to: &Path) {
        if let Err(e) = arctic_core::update::restart() {
            self.toasts.push(
                Kind::Error,
                t!("settings.arctic_couldnt_restart"),
                tf!(
                    "settings.your_files_are_already_in_close_and_reopen",
                    to = to.display(),
                    e = e
                ),
            );
            return;
        }
        crate::tray::set_quitting();
        ctx.send_viewport_cmd(egui::ViewportCommand::Close);
    }

    /// The first start after a move: what was checked and what happened to the old folder.
    fn move_outcome_toast(&mut self, outcome: MoveOutcome) {
        let to = self.dirs.root().display().to_string();
        match outcome {
            MoveOutcome::Removed {
                files,
                bytes,
                outside,
                backed_up,
                ..
            } => {
                let mut body = tf!(
                    "settings.checked_files_the_old_folder_was_removed",
                    n = files,
                    size = format_bytes(bytes)
                );
                if backed_up > 0 {
                    body.push('\n');
                    body.push_str(&tf!(
                        "settings.n_newer_settings_files_saved_in_old_state_backup",
                        n = backed_up,
                        to = to
                    ));
                }
                if !outside.is_empty() {
                    body.push('\n');
                    body.push_str(t!(
                        "settings.these_instances_keep_their_game_files_elsewhere"
                    ));
                    for folder in outside.iter().take(LISTED) {
                        body.push_str(&format!("\n{}: {}", folder.instance, folder.path.display()));
                    }
                    if outside.len() > LISTED {
                        body.push('\n');
                        body.push_str(&tf!("settings.and_n_more", n = outside.len() - LISTED));
                    }
                }
                self.toasts
                    .push(Kind::Success, tf!("settings.moved_to", to = to), body);
            }
            MoveOutcome::Kept { old, reason } => self.toasts.push(
                Kind::Info,
                tf!("settings.moved_to_old_folder_kept", to = to),
                tf!(
                    "settings.kept_because_your_files_are_safe_in_both",
                    old = old.display(),
                    reason = reason
                ),
            ),
        }
    }

    /// Instance settings: where this instance keeps its game.
    pub(crate) fn game_folder_card(&mut self, ui: &mut egui::Ui, instance: &Instance) {
        let p = self.palette();
        let id = instance.id.clone();
        let folder = instance.game_dir(&self.dirs);
        let running = self.runs.instance_active(&id);
        ui.add_space(12.0);
        crate::theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.label(
                RichText::new(t!("settings.game_folder"))
                    .size(17.0)
                    .strong()
                    .color(p.text),
            );
            note(
                ui,
                p,
                t!("settings.this_instances_worlds_mods_resource_packs"),
            );
            ui.label(path_text(p, &folder));
            ui.add_space(4.0);
            widgets::row(ui, |ui| {
                if widgets::button(ui, p, Some(Icon::Folder), t!("settings.open"), false).clicked()
                {
                    let _ = std::fs::create_dir_all(&folder);
                    if let Err(e) = open::that_detached(&folder) {
                        self.toasts.push(
                            Kind::Error,
                            t!("settings.could_not_open_folder"),
                            e.to_string(),
                        );
                    }
                }
                let change = ui.add_enabled_ui(!running, |ui| {
                    widgets::button(ui, p, Some(Icon::Import), t!("settings.change"), false)
                });
                if change.inner.clicked() {
                    self.tasks.instance_folder_pick(id.clone());
                }
                if instance.game_folder.is_some() {
                    let back = ui.add_enabled_ui(!running, |ui| {
                        widgets::button(
                            ui,
                            p,
                            None,
                            t!("settings.use_the_instances_own_folder"),
                            false,
                        )
                    });
                    if back.inner.clicked() {
                        let own = instance.default_game_dir(&self.dirs);
                        self.storage.folder = Some(FolderDialog {
                            id: id.clone(),
                            folder: None,
                            empty: arctic_core::instances::folder_is_empty(&own),
                            busy: false,
                        });
                    }
                }
            });
            if running {
                note(
                    ui,
                    p,
                    t!("settings.close_this_instance_to_change_its_folder"),
                );
            } else {
                note(
                    ui,
                    p,
                    t!("settings.pick_a_folder_on_any_drive_or_an_existing"),
                );
            }
        });
    }

    fn instance_folder_dialog(&mut self, ctx: &egui::Context) {
        let Some(dialog) = &self.storage.folder else {
            return;
        };
        let Some(instance) = self.instance_by_id(&dialog.id).cloned() else {
            self.storage.folder = None;
            return;
        };
        let p = self.palette();
        let current = instance.game_dir(&self.dirs);
        let target = dialog
            .folder
            .clone()
            .unwrap_or_else(|| instance.default_game_dir(&self.dirs));
        let (empty, busy, back) = (dialog.empty, dialog.busy, dialog.folder.is_none());
        let mut choice: Option<Option<FolderChange>> = None;
        let modal = Modal::new(Id::new("instance_folder"))
            .frame(dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(DIALOG_WIDTH);
                if busy {
                    title(ui, p, t!("settings.moving_the_instances_files"));
                    ui.label(path_text(p, &target));
                    ui.add(egui::ProgressBar::new(0.0).animate(true));
                    return;
                }
                title(
                    ui,
                    p,
                    if back {
                        t!("settings.use_the_instances_own_folder_2")
                    } else {
                        t!("settings.use_this_game_folder")
                    },
                );
                ui.label(path_text(p, &target));
                portal_path_warning(ui, p, &target);
                if empty {
                    note(
                        ui,
                        p,
                        tf!(
                            "settings.move_this_instances_worlds_mods_and_settings",
                            current = current.display()
                        ),
                    );
                } else {
                    note(
                        ui,
                        p,
                        tf!(
                            "settings.it_already_has_files_use_it_as_it_is_an",
                            current = current.display()
                        ),
                    );
                }
                ui.add_space(10.0);
                widgets::row(ui, |ui| {
                    if empty
                        && widgets::button(ui, p, None, t!("settings.move_files_there"), true)
                            .clicked()
                    {
                        choice = Some(Some(FolderChange::MoveFiles));
                    }
                    if widgets::button(ui, p, None, t!("settings.use_it_as_it_is"), !empty)
                        .clicked()
                    {
                        choice = Some(Some(FolderChange::UseAsIs));
                    }
                    if widgets::button(ui, p, None, t!("settings.cancel"), false).clicked() {
                        choice = Some(None);
                    }
                });
            });
        if modal.should_close() && !busy {
            choice = Some(None);
        }
        match choice {
            Some(Some(change)) => {
                let folder = self.storage.folder.as_mut().and_then(|d| {
                    d.busy = true;
                    d.folder.clone()
                });
                self.tasks.instance_folder_set(instance, folder, change);
            }
            Some(None) => self.storage.folder = None,
            None => {}
        }
    }
}

/// Instances whose game files are outside the data folder (a move leaves them where they are).
fn outside_list(ui: &mut egui::Ui, p: &Palette, outside: &[GameFolder]) {
    if outside.is_empty() {
        return;
    }
    ui.add_space(4.0);
    note(
        ui,
        p,
        t!("settings.these_instances_keep_their_game_files_elsewhere"),
    );
    for folder in outside.iter().take(LISTED) {
        ui.label(RichText::new(&folder.instance).small().color(p.text));
        ui.label(path_text(p, &folder.path).small());
    }
    if outside.len() > LISTED {
        note(
            ui,
            p,
            tf!("settings.and_n_more", n = outside.len() - LISTED),
        );
    }
}

fn portal_path_warning(ui: &mut egui::Ui, p: &Palette, folder: &Path) {
    if location::is_document_portal_path(folder) {
        ui.label(RichText::new(t!("settings.temporary_portal_folder")).color(p.warn));
    }
}

fn title(ui: &mut egui::Ui, p: &Palette, text: &str) {
    ui.label(RichText::new(text).size(20.0).strong().color(p.text));
    ui.add_space(6.0);
}
