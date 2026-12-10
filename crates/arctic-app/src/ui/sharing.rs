//! Share and Import dialogs: an instance (as a mod list), the HUD layout,
//! the crosshair, all client settings, or the whole profile, as a short
//! code, one line of text, or a .json file.

use arctic_core::instances::Instance;
use arctic_core::sharing::{self, Bundle, ClientPart, Input, InstancePack, Part, ProfilePack};
use eframe::egui::{self, Id, Modal, RichText};

use crate::app::{ArcticApp, Tab};
use crate::art::icons::Icon;
use crate::share_tasks::Imported;
use crate::tasks::ProgressSnapshot;
use crate::toasts::Kind;
use crate::widgets;
use crate::{t, tf, tn};
const WIDTH: f32 = 500.0;
const MAX_LISTED_MODS: usize = 8;
/// Tallest the paste box and the list of a profile's parts get before they scroll.
const PASTE_HEIGHT: f32 = 130.0;
const PARTS_HEIGHT: f32 = 190.0;
const MAX_LISTED_WARNINGS: usize = 5;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ShareKind {
    Instance,
    Hud,
    Crosshair,
    Client,
    Profile,
    /// Default game settings.
    Options,
}

impl ShareKind {
    const FOR_INSTANCE: [(ShareKind, &'static str); 4] = [
        (ShareKind::Instance, "social.share_kind.instance"),
        (ShareKind::Hud, "social.share_kind.hud"),
        (ShareKind::Crosshair, "social.share_kind.crosshair"),
        (ShareKind::Client, "social.share_kind.client"),
    ];

    fn part(self) -> Option<Part> {
        match self {
            ShareKind::Hud => Some(Part::Hud),
            ShareKind::Crosshair => Some(Part::Crosshair),
            ShareKind::Client => Some(Part::All),
            _ => None,
        }
    }
}

pub enum CodeState {
    Making,
    Ready(String),
    Failed(String),
}

pub struct ExportState {
    /// Instance being shared from (`None` for the profile).
    instance: Option<String>,
    kind: ShareKind,
    /// The bundle and mod files left out of it, or why it can't be made.
    built: Result<(Bundle, Vec<String>), String>,
    code: Option<CodeState>,
    note: Option<String>,
    /// The left-out mod files are being looked up on Modrinth.
    looking_up: bool,
}

enum ImportStage {
    Edit(Option<String>),
    Loading,
    Preview(Box<Bundle>),
    Working,
}

pub struct ImportState {
    input: String,
    stage: ImportStage,
    /// Instance client settings are applied to.
    target: String,
    /// What of a profile to bring in (all of it until the player unticks something).
    pick: Option<Pick>,
}

/// The parts of a profile that are ticked.
struct Pick {
    settings: bool,
    vanilla: bool,
    options: bool,
    instances: Vec<bool>,
}

impl Pick {
    fn all(pack: &ProfilePack) -> Self {
        Self {
            settings: !pack.settings.is_empty(),
            vanilla: pack.vanilla.is_some(),
            options: !pack.options.is_empty(),
            instances: vec![true; pack.instances.len()],
        }
    }

    fn any(&self) -> bool {
        self.settings || self.vanilla || self.options || self.instances.iter().any(|on| *on)
    }

    /// The profile with only the ticked parts.
    fn apply(&self, pack: &ProfilePack) -> ProfilePack {
        let mut out = pack.clone();
        if !self.settings {
            out.settings.clear();
        }
        if !self.vanilla {
            out.vanilla = None;
        }
        if !self.options {
            out.options.clear();
        }
        out.instances = pack
            .instances
            .iter()
            .zip(&self.instances)
            .filter(|(_, on)| **on)
            .map(|(i, _)| i.clone())
            .collect();
        out
    }
}

#[derive(Default)]
pub struct ShareUi {
    pub export: Option<ExportState>,
    pub import: Option<ImportState>,
    pub progress: Option<ProgressSnapshot>,
}

impl ArcticApp {
    /// Open the Share dialog for an instance (`None`: the whole profile).
    pub(crate) fn open_share(&mut self, instance: Option<String>) {
        let kind = if instance.is_some() {
            ShareKind::Instance
        } else {
            ShareKind::Profile
        };
        self.open_share_kind(instance, kind);
    }

    /// Share the default game settings.
    pub(crate) fn open_share_defaults(&mut self) {
        self.open_share_kind(None, ShareKind::Options);
    }

    fn open_share_kind(&mut self, instance: Option<String>, kind: ShareKind) {
        let built = self.build_share(instance.as_deref(), kind);
        let looking_up = self.look_up_left_out(instance.as_deref(), &built);
        self.sharing.export = Some(ExportState {
            instance,
            kind,
            built,
            code: None,
            note: None,
            looking_up,
        });
    }

    /// Mods put in by hand are left out until Modrinth is asked about them: asked in the background
    /// (true) when there are some.
    fn look_up_left_out(
        &self,
        instance: Option<&str>,
        built: &Result<(Bundle, Vec<String>), String>,
    ) -> bool {
        let Ok((Bundle::Instance(pack), left_out)) = built else {
            return false;
        };
        let (Some(found), Some(game)) = (
            instance.and_then(|id| self.instance_by_id(id)),
            pack.game_version.clone(),
        ) else {
            return false;
        };
        if left_out.is_empty() || found.loader.kind().is_none() {
            return false;
        }
        self.tasks.share_look_up_mods(found.clone(), game);
        true
    }

    pub(crate) fn on_share_mods_looked_up(
        &mut self,
        instance: &str,
        result: Result<usize, String>,
    ) {
        if let Err(e) = &result {
            log::warn!("looking up mods for sharing: {e}");
        }
        let rebuilt = self
            .sharing
            .export
            .as_ref()
            .filter(|s| s.looking_up && s.instance.as_deref() == Some(instance))
            .map(|s| (s.kind, s.instance.clone()));
        let Some((kind, id)) = rebuilt else {
            return;
        };
        let built = self.build_share(id.as_deref(), kind);
        if let Some(state) = &mut self.sharing.export {
            state.looking_up = false;
            state.built = built;
            if result.is_err() {
                state.note = Some(t!("social.couldnt_reach_modrinth_to_look_the_other").into());
            }
        }
    }

    pub(crate) fn open_share_import(&mut self) {
        self.sharing.import = Some(ImportState {
            input: String::new(),
            stage: ImportStage::Edit(None),
            target: self.selected_instance().id.clone(),
            pick: None,
        });
    }

    fn build_share(
        &self,
        instance: Option<&str>,
        kind: ShareKind,
    ) -> Result<(Bundle, Vec<String>), String> {
        let found = instance.and_then(|id| self.instance_by_id(id)).cloned();
        let result = match (kind, found) {
            (ShareKind::Options, _) => arctic_core::game_defaults::Defaults::load(&self.dirs)
                .and_then(|d| {
                    if d.is_empty() {
                        Err(arctic_core::Error::Other(
                            t!("social.no_default_game_settings_yet").into(),
                        ))
                    } else {
                        Ok((Bundle::Options(d), Vec::new()))
                    }
                }),
            (ShareKind::Profile, _) => {
                ProfilePack::export(&self.dirs).map(|(p, left)| (Bundle::Profile(p), left))
            }
            (ShareKind::Instance, Some(i)) => {
                let play = self.settings.last_version.as_deref();
                InstancePack::export(&self.dirs, &i, play, false).and_then(|e| {
                    if e.pack.game_version.is_none() {
                        return Err(arctic_core::Error::Other(
                            t!("social.pick_a_version_on_the_play_tab_first").into(),
                        ));
                    }
                    Ok((Bundle::Instance(e.pack), e.left_out))
                })
            }
            (k, Some(i)) => {
                ClientPart::read(&i.game_dir(&self.dirs), k.part().unwrap_or(Part::All))
                    .map(|c| (Bundle::Client(c), Vec::new()))
            }
            (_, None) => Err(arctic_core::Error::Other(
                t!("social.that_instance_is_gone").into(),
            )),
        };
        result.map_err(|e| e.to_string())
    }

    pub(crate) fn share_dialogs(&mut self, ctx: &egui::Context) {
        self.export_dialog(ctx);
        self.import_dialog(ctx);
    }

    fn export_dialog(&mut self, ctx: &egui::Context) {
        let Some(mut state) = self.sharing.export.take() else {
            return;
        };
        let p = self.palette();
        let mut rebuild = None;
        let mut close = false;
        let modal = Modal::new(Id::new("share_export"))
            .frame(super::instances::dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(WIDTH);
                let title = if state.instance.is_some() {
                    t!("social.share")
                } else {
                    t!("social.share_your_profile")
                };
                ui.label(RichText::new(title).size(22.0).strong().color(p.text));
                if state.instance.is_some() {
                    ui.add_space(6.0);
                    ui.horizontal_wrapped(|ui| {
                        for (kind, label) in ShareKind::FOR_INSTANCE {
                            if ui.selectable_label(state.kind == kind, t!(label)).clicked()
                                && state.kind != kind
                            {
                                rebuild = Some(kind);
                            }
                        }
                    });
                } else {
                    ui.label(
                        RichText::new(t!("social.settings_instances_as_mod_lists_and_client"))
                            .color(p.muted),
                    );
                }
                ui.add_space(10.0);
                match state.built.clone() {
                    Err(e) => {
                        ui.label(RichText::new(e).color(p.error));
                    }
                    Ok((bundle, left_out)) => {
                        ui.label(RichText::new(bundle.summary()).strong().color(p.text));
                        if state.looking_up {
                            ui.horizontal(|ui| {
                                ui.spinner();
                                ui.label(
                                    RichText::new(tf!(
                                        "social.looking_up_mod_files_on_modrinth",
                                        count = left_out.len()
                                    ))
                                    .color(p.muted),
                                );
                            });
                        } else {
                            let notes: Vec<String> = left_out
                                .iter()
                                .map(|f| {
                                    tf!("social.isnt_on_modrinth_so_its_left_out_send_it", f = f)
                                })
                                .collect();
                            warnings(ui, p, &notes);
                        }
                        ui.add_space(10.0);
                        self.export_buttons(ui, &mut state, bundle);
                    }
                }
                ui.add_space(12.0);
                crate::widgets::row(ui, |ui| {
                    ui.label(
                        RichText::new(t!("social.codes_are_kept_on_the_arctic_server_text_and"))
                            .small()
                            .color(p.muted),
                    );
                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        if widgets::button(ui, p, None, t!("social.done"), false).clicked() {
                            close = true;
                        }
                    });
                });
            });
        if let Some(kind) = rebuild {
            state.kind = kind;
            state.built = self.build_share(state.instance.as_deref(), kind);
            state.code = None;
            state.note = None;
            if !state.looking_up {
                state.looking_up = self.look_up_left_out(state.instance.as_deref(), &state.built);
            }
        }
        if !(close || modal.should_close()) {
            self.sharing.export = Some(state);
        }
    }

    fn export_buttons(&mut self, ui: &mut egui::Ui, state: &mut ExportState, bundle: Bundle) {
        let p = self.palette();
        let account = self.accounts.active().cloned();
        crate::widgets::row(ui, |ui| {
            let making = matches!(state.code, Some(CodeState::Making));
            let can_code = account.is_some() && !making;
            let code = ui
                .add_enabled_ui(can_code, |ui| {
                    widgets::button(ui, p, Some(Icon::Share), t!("social.get_a_code"), true)
                })
                .inner
                .on_disabled_hover_text(t!("social.add_an_account_first_codes_are_made_by"));
            if code.clicked()
                && let Some(account) = account
            {
                state.code = Some(CodeState::Making);
                self.tasks.share_code(bundle.clone(), account);
            }
            if widgets::button(ui, p, Some(Icon::Copy), t!("social.copy_as_text"), false).clicked()
            {
                ui.ctx().copy_text(bundle.to_text());
                state.note = Some(t!("social.copied_paste_it_anywhere_it_works_without").into());
                self.toasts
                    .push(Kind::Success, t!("social.copied_as_text"), "");
            }
            if widgets::button(ui, p, Some(Icon::Document), t!("social.save_file"), false).clicked()
            {
                let name = format!("arctic-{}.json", bundle.kind());
                self.tasks.share_save(bundle.clone(), name);
            }
        });
        let mut copied = false;
        match &state.code {
            Some(CodeState::Making) => {
                ui.horizontal(|ui| {
                    ui.spinner();
                    ui.label(RichText::new(t!("social.making_a_code")).color(p.muted));
                });
            }
            Some(CodeState::Ready(code)) => {
                ui.add_space(8.0);
                ui.horizontal(|ui| {
                    ui.label(
                        RichText::new(code)
                            .size(26.0)
                            .strong()
                            .monospace()
                            .color(p.accent),
                    );
                    if widgets::icon_button(ui, p, Icon::Copy, t!("social.copy_code")).clicked() {
                        ui.ctx().copy_text(code.clone());
                        copied = true;
                    }
                });
                ui.label(
                    RichText::new(t!("social.copied_friends_paste_it_into_import"))
                        .small()
                        .color(p.muted),
                );
            }
            Some(CodeState::Failed(e)) => {
                ui.label(RichText::new(e).color(p.error));
            }
            None => {}
        }
        if let Some(note) = &state.note {
            ui.label(RichText::new(note).small().color(p.muted));
        }
        if copied {
            self.toasts
                .push(Kind::Success, t!("social.code_copied"), "");
        }
    }

    fn import_dialog(&mut self, ctx: &egui::Context) {
        let Some(mut state) = self.sharing.import.take() else {
            return;
        };
        let p = self.palette();
        let mut close = false;
        let modal = Modal::new(Id::new("share_import"))
            .frame(super::instances::dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(WIDTH);
                ui.label(
                    RichText::new(t!("social.import"))
                        .size(22.0)
                        .strong()
                        .color(p.text),
                );
                ui.add_space(8.0);
                close = match &state.stage {
                    ImportStage::Edit(_) => self.import_edit(ui, &mut state),
                    ImportStage::Loading => {
                        ui.horizontal(|ui| {
                            ui.spinner();
                            ui.label(RichText::new(t!("social.looking_it_up")).color(p.muted));
                        });
                        false
                    }
                    ImportStage::Preview(_) => self.import_preview(ui, &mut state),
                    ImportStage::Working => {
                        self.import_progress(ui);
                        false
                    }
                };
            });
        let busy = matches!(state.stage, ImportStage::Working | ImportStage::Loading);
        if !(close || (modal.should_close() && !busy)) {
            self.sharing.import = Some(state);
        }
    }

    /// Returns true to close.
    fn import_edit(&mut self, ui: &mut egui::Ui, state: &mut ImportState) -> bool {
        let p = self.palette();
        ui.label(
            RichText::new(t!("social.paste_a_code_like_abcd_efgh_or_share_text_or")).color(p.muted),
        );
        ui.add_space(6.0);
        // A long pasted text scrolls inside the box instead of growing past the window.
        egui::ScrollArea::vertical()
            .max_height(PASTE_HEIGHT)
            .show(ui, |ui| {
                ui.add(
                    egui::TextEdit::multiline(&mut state.input)
                        .hint_text("abcd-efgh")
                        .desired_rows(3)
                        .desired_width(f32::INFINITY),
                );
            });
        if let ImportStage::Edit(Some(e)) = &state.stage {
            ui.label(RichText::new(e).color(p.error));
        }
        ui.add_space(10.0);
        let mut close = false;
        crate::widgets::row(ui, |ui| {
            if widgets::button(ui, p, Some(Icon::Folder), t!("social.open_file"), false).clicked() {
                state.stage = ImportStage::Loading;
                self.tasks.share_open_file();
            }
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                let ready = !state.input.trim().is_empty();
                let go = ui
                    .add_enabled_ui(ready, |ui| {
                        widgets::button(ui, p, None, t!("social.continue"), true)
                    })
                    .inner;
                if go.clicked() {
                    state.stage = self.read_input(&state.input);
                }
                if widgets::button(ui, p, None, t!("social.cancel"), false).clicked() {
                    close = true;
                }
            });
        });
        close
    }

    /// Pasted text: a bundle to preview, or a code to fetch.
    fn read_input(&self, input: &str) -> ImportStage {
        match sharing::read(input) {
            Ok(Input::Bundle(b)) => ImportStage::Preview(Box::new(b)),
            Ok(Input::Code(code)) => {
                self.tasks.share_fetch(code);
                ImportStage::Loading
            }
            Err(e) => ImportStage::Edit(Some(e.to_string())),
        }
    }

    /// Debug builds: `ARCTIC_DEVSHOT_SHARE=export|profile|import:<text>`
    /// opens a sharing dialog once (for screenshots).
    pub(crate) fn devshot_share(&mut self) {
        static OPENED: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);
        if !crate::devshot::enabled() || OPENED.load(std::sync::atomic::Ordering::Relaxed) {
            return;
        }
        let Ok(what) = std::env::var("ARCTIC_DEVSHOT_SHARE") else {
            return;
        };
        OPENED.store(true, std::sync::atomic::Ordering::Relaxed);
        match what.split_once(':') {
            Some(("import", text)) => {
                self.open_share_import();
                self.devshot_import_text(text);
            }
            _ if what == "profile" => self.open_share(None),
            _ if what == "migrate" => self.open_migrate(),
            _ => self.open_share(self.inst.open.clone()),
        }
    }

    /// Debug screenshots: import `text` as if pasted.
    pub(crate) fn devshot_import_text(&mut self, text: &str) {
        let stage = self.read_input(text);
        if let Some(state) = &mut self.sharing.import {
            state.input = text.to_owned();
            state.stage = stage;
        }
    }

    fn import_preview(&mut self, ui: &mut egui::Ui, state: &mut ImportState) -> bool {
        let p = self.palette();
        let ImportStage::Preview(bundle) = &state.stage else {
            return false;
        };
        let bundle = (**bundle).clone();
        ui.label(RichText::new(bundle.summary()).strong().color(p.text));
        ui.add_space(4.0);
        let mut blocked = None;
        match &bundle {
            Bundle::Instance(pack) => {
                let mut titles: Vec<&str> = pack
                    .mods
                    .iter()
                    .filter(|m| !m.dependency)
                    .map(|m| m.title.as_str())
                    .collect();
                let more = titles.len().saturating_sub(MAX_LISTED_MODS);
                titles.truncate(MAX_LISTED_MODS);
                if !titles.is_empty() {
                    let mut line = titles.join(", ");
                    if more > 0 {
                        line.push_str(&format!(" and {more} more"));
                    }
                    ui.label(RichText::new(line).color(p.muted));
                }
                ui.label(
                    RichText::new(t!("social.it_becomes_a_new_instance_the_exact_same_mod"))
                        .small()
                        .color(p.muted),
                );
            }
            Bundle::Client(_) => {
                let mut all = vec![self.instance.clone()];
                all.extend(self.custom_instances.iter().cloned());
                let current = all
                    .iter()
                    .find(|i| i.id == state.target)
                    .map_or_else(|| t!("social.vanilla").to_owned(), |i| i.name.clone());
                ui.horizontal(|ui| {
                    ui.label(t!("social.apply_to"));
                    widgets::modal_combo("share_target")
                        .selected_text(current)
                        .show_ui(ui, |ui| {
                            for i in &all {
                                ui.selectable_value(&mut state.target, i.id.clone(), &i.name);
                            }
                        });
                });
                let in_use = self
                    .instance_by_id(&state.target)
                    .is_some_and(|i| sharing::client::in_use(&i.game_dir(&self.dirs)));
                if in_use || self.runs.instance_active(&self.dirs, &state.target) {
                    blocked = Some(t!("social.close_that_game_first_it_saves_its_own"));
                }
            }
            Bundle::Options(_) => {
                ui.label(
                    RichText::new(t!("social.these_become_your_default_game_settings"))
                        .small()
                        .color(p.muted),
                );
            }
            Bundle::Profile(pack) => {
                let pick = state.pick.get_or_insert_with(|| Pick::all(pack));
                if pick.instances.len() != pack.instances.len() {
                    *pick = Pick::all(pack);
                }
                ui.label(RichText::new(t!("social.pick_what_to_bring_in")).color(p.muted));
                egui::ScrollArea::vertical()
                    .max_height(PARTS_HEIGHT)
                    .auto_shrink([true, true])
                    .show(ui, |ui| {
                        if !pack.settings.is_empty() {
                            ui.checkbox(
                                &mut pick.settings,
                                tf!("social.launcher_settings", count = pack.settings.len()),
                            );
                        }
                        if pack.vanilla.is_some() {
                            ui.checkbox(&mut pick.vanilla, t!("social.vanilla_instances_setup"));
                        }
                        if !pack.options.is_empty() {
                            ui.checkbox(
                                &mut pick.options,
                                tf!("social.default_game_settings", count = pack.options.len()),
                            );
                        }
                        for (on, instance) in pick.instances.iter_mut().zip(&pack.instances) {
                            ui.checkbox(
                                on,
                                tf!(
                                    "social.mods",
                                    name = instance.name,
                                    count = instance.mods.len()
                                ),
                            );
                        }
                    });
                ui.label(
                    RichText::new(t!("social.ticked_launcher_settings_replace_yours"))
                        .small()
                        .color(p.muted),
                );
                if !pick.any() {
                    blocked = Some(t!("social.tick_at_least_one_thing_to_import"));
                }
                if self.runs.any_game()
                    || sharing::client::in_use(&self.instance.game_dir(&self.dirs))
                {
                    blocked = Some(t!("social.close_your_games_first"));
                }
            }
        }
        if let Some(why) = blocked {
            ui.label(RichText::new(why).color(p.error));
        }
        ui.add_space(12.0);
        let mut back = false;
        crate::widgets::row(ui, |ui| {
            if widgets::button(ui, p, None, t!("social.back"), false).clicked() {
                back = true;
            }
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                let go = ui
                    .add_enabled_ui(blocked.is_none(), |ui| {
                        widgets::button(ui, p, Some(Icon::Import), t!("social.import"), true)
                    })
                    .inner;
                if go.clicked() {
                    let target: Option<Instance> = self.instance_by_id(&state.target).cloned();
                    self.sharing.progress = None;
                    let chosen = match (&bundle, &state.pick) {
                        (Bundle::Profile(pack), Some(pick)) => Bundle::Profile(pick.apply(pack)),
                        _ => bundle.clone(),
                    };
                    self.tasks.share_import(chosen, target);
                    state.stage = ImportStage::Working;
                }
            });
        });
        if back {
            state.stage = ImportStage::Edit(None);
        }
        false
    }

    fn import_progress(&self, ui: &mut egui::Ui) {
        let p = self.palette();
        ui.horizontal(|ui| {
            ui.spinner();
            match &self.sharing.progress {
                Some(s) if s.bytes_total > 0 => {
                    let f = s.bytes_done as f32 / s.bytes_total as f32;
                    ui.add(
                        egui::ProgressBar::new(f)
                            .desired_width(360.0)
                            .text(s.stage.clone()),
                    );
                }
                Some(s) => {
                    ui.label(RichText::new(&s.stage).color(p.muted));
                }
                None => {
                    ui.label(RichText::new(t!("social.importing")).color(p.muted));
                }
            }
        });
    }

    pub(crate) fn on_share_code(&mut self, result: Result<String, String>, ctx: &egui::Context) {
        let Some(state) = &mut self.sharing.export else {
            return;
        };
        state.code = Some(match result {
            Ok(code) => {
                ctx.copy_text(code.clone());
                CodeState::Ready(code)
            }
            Err(e) => CodeState::Failed(e),
        });
    }

    pub(crate) fn on_share_saved(&mut self, result: Result<Option<std::path::PathBuf>, String>) {
        match result {
            Ok(Some(path)) => {
                if let Some(state) = &mut self.sharing.export {
                    state.note = Some(tf!("social.saved_to", path = path.display()));
                }
            }
            Ok(None) => {}
            Err(e) => self
                .toasts
                .push(Kind::Error, t!("social.could_not_save"), e),
        }
    }

    pub(crate) fn on_share_loaded(&mut self, result: Result<Option<Bundle>, String>) {
        let Some(state) = &mut self.sharing.import else {
            return;
        };
        state.stage = match result {
            Ok(Some(bundle)) => ImportStage::Preview(Box::new(bundle)),
            Ok(None) => ImportStage::Edit(None),
            Err(e) => ImportStage::Edit(Some(e)),
        };
    }

    pub(crate) fn on_share_imported(&mut self, result: Result<Imported, String>, now: f64) {
        self.sharing.progress = None;
        match result {
            Ok(done) => {
                self.sharing.import = None;
                self.reload_game_defaults();
                if done.settings_changed {
                    self.reload_after_import();
                } else {
                    self.reload_instances();
                }
                self.toasts.push(Kind::Success, done.title, done.detail);
                let shown = done.warnings.len().min(MAX_LISTED_WARNINGS);
                if shown > 0 {
                    let mut text = done.warnings[..shown].join("\n");
                    if done.warnings.len() > shown {
                        text.push_str(&format!("\n…and {} more", done.warnings.len() - shown));
                    }
                    self.toasts
                        .push(Kind::Info, t!("social.some_things_were_left_out"), text);
                }
                if let Some(id) = done.open {
                    self.select_instance(&id);
                    self.set_tab(Tab::Instances, now);
                    self.open_instance(&id);
                }
            }
            Err(e) => {
                if let Some(state) = &mut self.sharing.import {
                    state.stage = ImportStage::Edit(Some(e));
                }
            }
        }
    }
}

fn warnings(ui: &mut egui::Ui, p: &crate::theme::Palette, list: &[String]) {
    for w in list.iter().take(MAX_LISTED_WARNINGS) {
        ui.label(RichText::new(w).small().color(p.error));
    }
    if list.len() > MAX_LISTED_WARNINGS {
        ui.label(
            RichText::new(tn!("social.and_more", list.len() - MAX_LISTED_WARNINGS))
                .small()
                .color(p.error),
        );
    }
}
