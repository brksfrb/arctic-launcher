//! One instance's page: header, sub-tabs, and the Settings page.

use arctic_core::instances::{self, Instance};
use arctic_core::settings::MIN_MEMORY_MB;
use eframe::egui::{self, CornerRadius, RichText, Stroke};

use super::InstancePage;
use crate::app::{ArcticApp, Tab};
use crate::art::icons::Icon;
use crate::theme::{self, Palette};
use crate::toasts::Kind;
use crate::widgets;
use crate::{t, tf};
const MAX_MEMORY_MB: u32 = 32 * 1024;

pub(crate) fn dialog_frame(p: &Palette) -> egui::Frame {
    egui::Frame::new()
        .fill(crate::theme::dialog_fill(p))
        .stroke(Stroke::new(1.0, p.card_stroke))
        .corner_radius(CornerRadius::same(16))
        .inner_margin(22.0)
}

impl ArcticApp {
    pub(super) fn instance_page(&mut self, ui: &mut egui::Ui, id: &str) {
        let p = self.palette();
        let Some(instance) = self.instance_by_id(id).cloned() else {
            return;
        };
        if instance.loader.kind().is_some() || instance.is_default() {
            self.check_mods(id, false);
            ui.ctx()
                .request_repaint_after(crate::mod_tasks::POLL_INTERVAL);
        }
        if widgets::button(
            ui,
            p,
            Some(Icon::ChevronLeft),
            t!("instances.all_instances"),
            false,
        )
        .clicked()
        {
            self.inst.open = None;
            return;
        }
        ui.add_space(8.0);
        theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            crate::widgets::row(ui, |ui| {
                let emblem = widgets::instance_emblem(ui, p, &instance.icon, 64.0);
                self.icon_picker(&emblem, id);
                ui.add_space(6.0);
                ui.vertical(|ui| {
                    ui.add_space(8.0);
                    ui.label(
                        RichText::new(&instance.name)
                            .size(22.0)
                            .strong()
                            .color(p.text),
                    );
                    ui.label(RichText::new(Self::instance_subtitle(&instance)).color(p.muted));
                });
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    let play = widgets::button(ui, p, Some(Icon::Play), t!("instances.play"), true);
                    if play.clicked() {
                        self.settings.last_instance =
                            (!instance.is_default()).then(|| id.to_owned());
                        let now = ui.input(|i| i.time);
                        self.set_tab(Tab::Play, now);
                        self.launch_selected();
                    }
                    if widgets::icon_button(
                        ui,
                        p,
                        Icon::Share,
                        t!("instances.share_mods_hud_crosshair"),
                    )
                    .clicked()
                    {
                        self.open_share(Some(id.to_owned()));
                    }
                    if widgets::icon_button(
                        ui,
                        p,
                        Icon::Folder,
                        t!("instances.open_instance_folder"),
                    )
                    .clicked()
                    {
                        let dir = instance.game_dir(&self.dirs);
                        let _ = std::fs::create_dir_all(&dir);
                        let _ = open::that_detached(&dir);
                    }
                });
            });
        });
        ui.add_space(12.0);
        let modded = instance.loader.kind().is_some();
        // The Arctic instance keeps a Mods tab for the note and the mods set aside.
        let mods_tab = modded || instance.is_default();
        ui.horizontal(|ui| {
            if mods_tab {
                ui.selectable_value(
                    &mut self.inst.page,
                    InstancePage::Mods,
                    t!("instances.mods"),
                );
            }
            ui.selectable_value(
                &mut self.inst.page,
                InstancePage::Packs,
                t!("instances.packs_shaders"),
            );
            ui.selectable_value(
                &mut self.inst.page,
                InstancePage::Worlds,
                t!("instances.worlds"),
            );
            if instance.arctic_mod {
                ui.selectable_value(
                    &mut self.inst.page,
                    InstancePage::Replays,
                    t!("instances.replays"),
                );
            }
            ui.selectable_value(
                &mut self.inst.page,
                InstancePage::Settings,
                t!("instances.settings"),
            );
        });
        ui.add_space(10.0);
        // A mod dropped on any other tab is added too, and the Mods tab opens to show it.
        if modded
            && self.inst.page != InstancePage::Mods
            && self.add_dropped_mods(
                ui,
                &instance.id,
                &instance.game_dir(&self.dirs).join("mods"),
            )
        {
            self.inst.page = InstancePage::Mods;
        }
        if self.needs_restart(&instance.id) {
            let p = self.palette();
            ui.label(RichText::new(t!("instances.restart_to_apply_mod_changes")).color(p.warn));
            ui.add_space(8.0);
        }
        match (self.inst.page, modded) {
            (InstancePage::Mods, _) if mods_tab => self.mods_page(ui, &instance),
            (InstancePage::Worlds, _) => self.worlds_page(ui, &instance),
            (InstancePage::Replays, _) => self.replays_page(ui, &instance),
            (InstancePage::Packs, _) => self.packs_page(ui, &instance),
            _ => self.instance_settings(ui, &instance),
        }
        self.project_preview(ui.ctx(), &instance);
    }

    fn instance_settings(&mut self, ui: &mut egui::Ui, instance: &Instance) {
        let p = self.palette();
        let id = instance.id.clone();
        theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.label(
                RichText::new(t!("instances.general"))
                    .size(17.0)
                    .strong()
                    .color(p.text),
            );
            ui.add_space(6.0);
            if instance.is_default() {
                ui.label(
                    RichText::new(t!("instances.the_default_instance_plays_whichever_release"))
                        .color(p.muted),
                );
            } else {
                let mut name = self
                    .inst
                    .rename
                    .clone()
                    .unwrap_or_else(|| instance.name.clone());
                widgets::field_row(ui, |ui| {
                    ui.label(t!("instances.name"));
                    ui.add(
                        widgets::text_field(&mut name)
                            .char_limit(48)
                            .desired_width(280.0),
                    );
                    if name.trim() != instance.name
                        && !name.trim().is_empty()
                        && crate::widgets::button(ui, p, None, t!("instances.save"), false)
                            .clicked()
                    {
                        self.update_instance(&id, |i| i.name = name.trim().to_owned());
                        self.inst.rename = None;
                        return;
                    }
                    self.inst.rename = Some(name);
                });
                ui.label(RichText::new(Self::instance_subtitle(instance)).color(p.muted));
            }
        });
        self.version_card(ui, instance);
        self.loader_card(ui, instance);
        ui.add_space(12.0);
        theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.label(
                RichText::new(t!("instances.memory"))
                    .size(17.0)
                    .strong()
                    .color(p.text),
            );
            let mut custom = instance.max_memory_mb.is_some();
            let mut mb = instance
                .max_memory_mb
                .unwrap_or(self.settings.max_memory_mb);
            let mut changed = ui
                .checkbox(
                    &mut custom,
                    t!("instances.use_a_custom_amount_for_this_instance"),
                )
                .changed();
            if custom {
                changed |= ui
                    .add(
                        egui::Slider::new(&mut mb, MIN_MEMORY_MB..=MAX_MEMORY_MB)
                            .step_by(512.0)
                            .custom_formatter(|v, _| format!("{:.1} GB", v / 1024.0)),
                    )
                    .changed();
                crate::ui::settings::memory_warning(ui, p, mb);
            } else {
                ui.label(
                    RichText::new(tf!(
                        "instances.using_the_launcher_setting_gb",
                        value = format!("{:.1}", self.settings.max_memory_mb as f32 / 1024.0)
                    ))
                    .color(p.muted),
                );
            }
            if changed {
                self.update_instance(&id, |i| i.max_memory_mb = custom.then_some(mb));
            }
        });
        self.java_card(ui, instance);
        let response = ui.scope(|ui| self.game_folder_card(ui, instance));
        if self.quick_tips.instance_section == Some("instances.game_folder") {
            ui.scroll_to_rect(response.response.rect, Some(egui::Align::Min));
            self.quick_tips.instance_section = None;
        }
        self.arctic_mod_card(ui, instance);
        if instance.is_plain_vanilla() {
            // Vanilla stays vanilla: no performance mods, shaders or extras.
            let p = self.palette();
            ui.add_space(12.0);
            theme::card(p).show(ui, |ui| {
                ui.set_width(ui.available_width());
                ui.label(RichText::new(t!("instances.vanilla_try_fabric")).color(p.muted));
            });
        } else {
            self.performance_card(ui, instance);
            self.extras_card(ui, instance);
        }
        self.settings_card(ui, instance);
        ui.add_space(12.0);
        theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            if widgets::button(ui, p, None, t!("instances.create_desktop_shortcut"), false)
                .clicked()
            {
                match crate::desktop_shortcut::create_instance(instance) {
                    Ok(path) => self.toasts.push(
                        Kind::Success,
                        t!("settings.desktop_shortcut_made"),
                        path.display().to_string(),
                    ),
                    Err(error) => self.toasts.push(
                        Kind::Error,
                        t!("play.couldnt_make_the_desktop_shortcut"),
                        error,
                    ),
                }
            }
        });
        if instance.is_default() {
            return;
        }
        self.duplicate_card(ui, instance);
        ui.add_space(12.0);
        theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.label(
                RichText::new(t!("instances.remove_instance"))
                    .size(17.0)
                    .strong()
                    .color(p.text),
            );
            ui.label(
                RichText::new(t!("instances.the_folder_worlds_and_mods_included_is_moved"))
                    .color(p.muted),
            );
            ui.add_space(6.0);
            if !self.inst.confirm_delete {
                if widgets::button(ui, p, Some(Icon::Trash), t!("instances.remove"), false)
                    .clicked()
                {
                    self.inst.confirm_delete = true;
                }
                return;
            }
            crate::widgets::row(ui, |ui| {
                if crate::widgets::button(ui, p, None, t!("instances.keep_it"), false).clicked() {
                    self.inst.confirm_delete = false;
                }
                if widgets::button(ui, p, Some(Icon::Trash), t!("instances.yes_remove"), true)
                    .clicked()
                {
                    self.delete_instance(&id);
                }
            });
        });
    }

    /// "Duplicate instance": a copy to try other mods in without touching this one.
    fn duplicate_card(&mut self, ui: &mut egui::Ui, instance: &Instance) {
        let p = self.palette();
        let running = self
            .runs
            .active_for(&self.dirs, &instance.id, None)
            .is_some();
        ui.add_space(12.0);
        theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.label(
                RichText::new(t!("instances.duplicate_instance"))
                    .size(17.0)
                    .strong()
                    .color(p.text),
            );
            ui.label(
                RichText::new(t!("instances.a_copy_with_its_own_folder_the_same_mods"))
                    .color(p.muted),
            );
            ui.add_space(6.0);
            ui.checkbox(
                &mut self.inst.dup_worlds,
                t!("instances.copy_the_worlds_too_can_be_big"),
            );
            ui.add_space(4.0);
            if self.inst.duplicating {
                ui.horizontal(|ui| {
                    ui.spinner();
                    ui.label(RichText::new(t!("instances.copying")).color(p.muted));
                });
            } else if running {
                ui.label(RichText::new(t!("instances.close_the_game_first")).color(p.warn));
            } else if widgets::button(ui, p, Some(Icon::Layers), t!("instances.duplicate"), false)
                .clicked()
            {
                self.inst.duplicating = true;
                self.tasks
                    .duplicate_instance(instance.clone(), self.inst.dup_worlds);
            }
        });
    }

    /// The copy is ready (or could not be made).
    pub(crate) fn on_instance_duplicated(&mut self, result: Result<Instance, String>) {
        self.inst.duplicating = false;
        match result {
            Ok(copy) => {
                self.reload_instances();
                self.select_instance(&copy.id);
                self.toasts.push(
                    Kind::Success,
                    tf!("instances.made", name = copy.name),
                    t!("instances.press_play_when_youre_ready"),
                );
                self.open_instance(&copy.id);
            }
            Err(e) => self.toasts.push(
                Kind::Error,
                t!("instances.couldnt_duplicate_the_instance"),
                e,
            ),
        }
    }

    /// Per-instance Java executable and JVM flags.
    fn java_card(&mut self, ui: &mut egui::Ui, instance: &Instance) {
        let p = self.palette();
        let id = instance.id.clone();
        ui.add_space(12.0);
        theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.label(RichText::new("Java").size(17.0).strong().color(p.text));
            let mut custom = instance.java_path.is_some();
            if ui
                .checkbox(
                    &mut custom,
                    t!("instances.use_a_specific_java_for_this_instance"),
                )
                .changed()
            {
                let path = custom.then(|| self.settings.java_override.clone().unwrap_or_default());
                self.update_instance(&id, |i| i.java_path = path);
            }
            if let Some(path) = &instance.java_path {
                let mut text = path.display().to_string();
                let response = widgets::field_row(ui, |ui| {
                    ui.label(t!("instances.path"));
                    ui.add(
                        widgets::text_field(&mut text)
                            .hint_text("C:\\Program Files\\Java\\bin\\javaw.exe")
                            .desired_width(420.0),
                    )
                })
                .inner;
                if response.changed() {
                    self.update_instance(&id, |i| i.java_path = Some(text.trim().into()));
                }
                if !path.as_os_str().is_empty() && !path.is_file() {
                    ui.label(
                        RichText::new(t!("instances.that_file_doesnt_exist_the_managed_java_will"))
                            .color(p.warn),
                    );
                }
            } else {
                ui.label(
                    RichText::new(t!("instances.arctic_downloads_the_right_java_for_each"))
                        .color(p.muted),
                );
            }
            ui.add_space(6.0);
            let mut args = instance.jvm_args.clone();
            let changed = widgets::field_row(ui, |ui| {
                ui.label(t!("instances.extra_jvm_arguments"));
                ui.add(
                    widgets::text_field(&mut args)
                        .hint_text(t!("instances.java_args_hint"))
                        .desired_width(420.0),
                )
                .changed()
            })
            .inner;
            if changed {
                self.update_instance(&id, |i| i.jvm_args = args);
            }
        });
    }

    /// Toggle for Arctic's companion mod on Fabric, Quilt, Forge 1.8.9 and unofficially NeoForge.
    /// The Arctic and Vanilla instances show their fixed behavior instead.
    fn arctic_mod_card(&mut self, ui: &mut egui::Ui, instance: &Instance) {
        use arctic_core::arctic_mod;
        use arctic_core::loaders::LoaderKind;
        let p = self.palette();
        if !self.settings.play_with_client {
            ui.add_space(12.0);
            theme::card(p).show(ui, |ui| {
                ui.set_width(ui.available_width());
                ui.label(
                    RichText::new(t!("instances.the_arctic_client_is_off_for_every_instance"))
                        .strong()
                        .color(p.warn),
                );
                ui.label(
                    RichText::new(t!("instances.settings_arctic_client_play_with_arctic"))
                        .color(p.muted),
                );
            });
        }
        if !instance.has_arctic_switch() {
            let (about, unsupported) = if instance.is_default() {
                let supported = self
                    .settings
                    .last_version
                    .as_deref()
                    .is_none_or(arctic_mod::supports);
                (
                    t!("instances.the_arctic_instance_always_plays_with_the_client"),
                    !supported,
                )
            } else {
                (t!("instances.vanilla_stays_vanilla"), false)
            };
            ui.add_space(12.0);
            theme::card(p).show(ui, |ui| {
                ui.set_width(ui.available_width());
                ui.label(
                    RichText::new("Arctic Client")
                        .size(17.0)
                        .strong()
                        .color(p.text),
                );
                ui.label(RichText::new(about).color(p.muted));
                if unsupported {
                    ui.label(
                        RichText::new(t!("instances.not_available_for_this_minecraft_version_yet"))
                            .color(p.muted),
                    );
                }
            });
            return;
        }
        let fabric_like = matches!(
            instance.loader.kind(),
            Some(LoaderKind::Fabric | LoaderKind::Quilt)
        );
        // Forge has the Arctic mod too where there's a Forge build (1.8.9).
        let forge_like = matches!(instance.loader.kind(), Some(LoaderKind::Forge))
            && instance
                .version
                .as_deref()
                .or(self.settings.last_version.as_deref())
                .is_some_and(arctic_mod::supports_forge);
        // NeoForge: the client's unofficial NeoForge build (Fabric is recommended).
        let neoforge = matches!(instance.loader.kind(), Some(LoaderKind::NeoForge));
        if !fabric_like && !forge_like && !neoforge {
            // Forge versions without a build: say why there's no switch, instead of leaving it a mystery.
            ui.add_space(12.0);
            theme::card(p).show(ui, |ui| {
                ui.set_width(ui.available_width());
                ui.label(
                    RichText::new("Arctic Client")
                        .size(17.0)
                        .strong()
                        .color(p.text),
                );
                ui.label(
                    RichText::new(t!("instances.the_arctic_client_runs_on_vanilla_fabric_and"))
                        .color(p.muted),
                );
            });
            return;
        }
        let version = instance.version.clone();
        let supported = version.as_deref().is_some_and(|v| {
            if forge_like {
                arctic_mod::supports_forge(v)
            } else if neoforge {
                arctic_mod::supports_neoforge(v)
            } else {
                arctic_mod::supports(v)
            }
        });
        // A NeoForge build older than the one the client was checked against starts without it.
        let needs_neoforge = version
            .as_deref()
            .filter(|v| {
                neoforge
                    && supported
                    && !arctic_mod::neoforge_fits(v, instance.loader.version().unwrap_or_default())
            })
            .and_then(arctic_mod::min_neoforge);
        let (title, about, toggle) = (
            t!("instances.arctic_mod"),
            t!("instances.shows_everyones_arctic_looks_skins_and_capes"),
            t!("instances.install_the_arctic_mod"),
        );
        ui.add_space(12.0);
        theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.label(RichText::new(title).size(17.0).strong().color(p.text));
            ui.label(RichText::new(about).color(p.muted));
            let mut on = instance.arctic_mod;
            if ui.checkbox(&mut on, toggle).changed() {
                let id = instance.id.clone();
                if on {
                    self.update_instance(&id, |i| i.arctic_mod = true);
                } else {
                    self.client_off_confirm = Some(id);
                }
            }
            if neoforge {
                neoforge_notice(ui, p);
            }
            if !supported {
                ui.label(
                    RichText::new(t!("instances.not_available_for_this_minecraft_version_yet"))
                        .color(p.muted),
                );
            } else if let Some(min) = needs_neoforge {
                ui.label(
                    RichText::new(tf!("instances.needs_neoforge_or_newer", version = min))
                        .color(p.warn),
                );
            }
        });
    }

    /// Vanilla, Fabric and Quilt instances: the Performance switch (Sodium, Lithium, …).
    /// Whether this instance follows the settings shared by the profile's instances.
    fn settings_card(&mut self, ui: &mut egui::Ui, instance: &Instance) {
        let p = self.palette();
        ui.add_space(12.0);
        theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.label(
                RichText::new(t!("instances.settings"))
                    .size(17.0)
                    .strong()
                    .color(p.text),
            );
            ui.label(
                RichText::new(t!("instances.your_server_list_hud_and_arctic_client"))
                    .color(p.muted),
            );
            let mut shared = !instance.own_settings;
            if ui
                .checkbox(
                    &mut shared,
                    t!("instances.share_settings_with_my_other_instances"),
                )
                .changed()
            {
                let id = instance.id.clone();
                self.update_instance(&id, |i| i.own_settings = !shared);
            }
            ui.label(
                RichText::new(if shared {
                    t!("instances.changes_you_make_here_show_up_in_the_others")
                } else {
                    t!("instances.this_instance_keeps_its_own_settings_nothing")
                })
                .small()
                .color(p.muted),
            );
            // Instances with the Arctic Client run it on purpose; the others can run untouched.
            if !instance.arctic_client() {
                ui.add_space(6.0);
                let mut pure = instance.pure_vanilla;
                if ui
                    .checkbox(&mut pure, t!("instances.pure_vanilla"))
                    .changed()
                {
                    let id = instance.id.clone();
                    self.update_instance(&id, |i| i.pure_vanilla = pure);
                }
                ui.label(
                    RichText::new(t!("instances.pure_vanilla_help"))
                        .small()
                        .color(p.muted),
                );
            }
        });
    }

    fn performance_card(&mut self, ui: &mut egui::Ui, instance: &Instance) {
        use arctic_core::loaders::LoaderKind;
        let modded = instance.loader.kind().is_some();
        // Forge 1.8.9 has its own (smaller) set; other Forge and NeoForge instances none.
        let forge = instance.loader.kind() == Some(LoaderKind::Forge)
            && instance
                .version
                .as_deref()
                .is_some_and(arctic_core::mods::performance::forge_supported);
        if !forge
            && matches!(
                instance.loader.kind(),
                Some(LoaderKind::Forge | LoaderKind::NeoForge)
            )
        {
            return;
        }
        let p = self.palette();
        ui.add_space(12.0);
        theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.label(
                RichText::new(if forge {
                    t!("instances.adds_entity_culling_for_higher_fps")
                } else {
                    t!("instances.adds_sodium_lithium_ferritecore_2")
                })
                .color(p.muted),
            );
            if modded {
                ui.label(
                    RichText::new(t!("instances.ones_youve_added_yourself_or_mods_that_do"))
                        .small()
                        .color(p.muted),
                );
            }
            let mut on = instance.performance;
            if ui
                .checkbox(&mut on, t!("instances.boost_fps_with_performance_mods"))
                .changed()
            {
                let id = instance.id.clone();
                if on {
                    self.update_instance(&id, |i| i.performance = true);
                } else {
                    self.performance_off_confirm = Some(id);
                }
            }
            let game_dir = instance.game_dir(&self.dirs);
            let mut installed = arctic_core::mods::performance::installed(&game_dir);
            if arctic_core::mods::polarium::installed(&game_dir.join("mods")) {
                installed.push(arctic_core::mods::polarium::NAME.to_owned());
            }
            if on && !installed.is_empty() {
                ui.label(
                    RichText::new(tf!("instances.installed_2", join = installed.join(", ")))
                        .small()
                        .color(p.muted),
                );
            }
        });
    }

    /// Optional mods that are not about speed, each on its own switch (so nobody has to search for them).
    fn extras_card(&mut self, ui: &mut egui::Ui, instance: &Instance) {
        use arctic_core::loaders::LoaderKind;
        if matches!(
            instance.loader.kind(),
            Some(LoaderKind::Forge | LoaderKind::NeoForge)
        ) {
            return;
        }
        let p = self.palette();
        ui.add_space(12.0);
        theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.label(
                RichText::new(t!("instances.extras"))
                    .size(17.0)
                    .strong()
                    .color(p.text),
            );
            ui.label(
                RichText::new(t!("instances.optional_mods_that_arent_about_speed_each"))
                    .color(p.muted),
            );
            for (project, name, about) in arctic_core::mods::performance::OPTIONAL {
                let mut wanted = instance.extras.iter().any(|e| e == project);
                if ui
                    .checkbox(&mut wanted, format!("{name}: {about}"))
                    .changed()
                {
                    let id = instance.id.clone();
                    let project = (*project).to_owned();
                    self.update_instance(&id, move |i| {
                        i.extras.retain(|e| *e != project);
                        if wanted {
                            i.extras.push(project);
                        }
                    });
                }
            }
        });
    }

    /// A crash's "Fix it": switch off the mods it names, or update the instance's loader.
    pub(crate) fn apply_crash_fix(
        &mut self,
        id: crate::tasks::LaunchId,
        fix: &arctic_core::crash::Fix,
    ) {
        let found = self.runs.get(id).and_then(|run| {
            let current = run.belongs_to(&self.dirs);
            let dirs = &run.dirs;
            let instance = if current {
                self.instance_by_id(&run.instance_id).cloned()
            } else {
                instances::peek_default(dirs)
                    .filter(|i| i.id == run.instance_id)
                    .or_else(|| {
                        instances::list_custom(dirs)
                            .ok()?
                            .into_iter()
                            .find(|i| i.id == run.instance_id)
                    })
            }?;
            (instance.game_dir(dirs) == run.primary_game_dir)
                .then(|| (dirs.clone(), instance, current))
        });
        let Some((dirs, mut instance, current)) = found else {
            self.toasts.push(
                Kind::Error,
                t!("instances.couldnt_fix_it"),
                t!("instances.that_instance_is_gone"),
            );
            return;
        };
        match arctic_core::crash_fix::apply(&dirs, &mut instance, fix) {
            Ok(done) => {
                // A loader update is already saved; keep the open copy in step.
                if current && let Some(open) = self.instance_mut(&instance.id) {
                    open.loader = instance.loader;
                }
                self.toasts.push(Kind::Success, t!("instances.fixed"), done);
            }
            Err(e) => self
                .toasts
                .push(Kind::Error, t!("instances.couldnt_fix_it"), e.to_string()),
        }
    }

    /// Apply `change` to an instance and save it.
    pub(crate) fn update_instance(&mut self, id: &str, change: impl FnOnce(&mut Instance)) {
        let dirs = self.dirs.clone();
        let Some(instance) = self.instance_mut(id) else {
            return;
        };
        change(instance);
        instance.normalize();
        if let Err(e) = instance.save(&dirs) {
            self.toasts.push(
                Kind::Error,
                t!("instances.could_not_save_instance"),
                e.to_string(),
            );
        }
    }

    fn delete_instance(&mut self, id: &str) {
        match instances::remove(&self.dirs, id) {
            Ok(()) => {
                if self.settings.last_instance.as_deref() == Some(id) {
                    self.settings.last_instance = None;
                }
                self.inst.open = None;
                self.inst.confirm_delete = false;
                self.reload_instances();
                self.toasts.push(
                    Kind::Info,
                    t!("instances.instance_removed"),
                    t!("instances.moved_to_instances_trash"),
                );
            }
            Err(e) => self.toasts.push(
                Kind::Error,
                t!("instances.could_not_remove_instance"),
                e.to_string(),
            ),
        }
    }
}

/// The Arctic Client on NeoForge is unofficial: said wherever a player picks or looks at it there.
pub(super) fn neoforge_notice(ui: &mut egui::Ui, p: &Palette) {
    ui.label(
        RichText::new(t!("instances.the_arctic_client_on_neoforge_is_unofficial"))
            .small()
            .color(p.warn),
    );
}
