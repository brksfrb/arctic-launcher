//! The opened server's other pages: plugins or mods, server.properties, backups, settings.

use arctic_core::mods::ProjectHit;
use arctic_core::self_host::{CpuPriority, Fields, Host, JvmPreset, ServerView, Settings, State};
use eframe::egui::{self, RichText};

use super::create::{cpu_slider, ram_slider, small};
use super::{Confirm, Done, Page};
use crate::app::ArcticApp;
use crate::art::icons::Icon;
use crate::motion::format_bytes;
use crate::tasks::Outcome;
use crate::theme::Palette;
use crate::widgets;
use crate::{t, tf};

/// How long typing must pause before Modrinth is asked (seconds).
const SEARCH_PAUSE: f64 = 0.4;

#[derive(Default)]
pub struct Search {
    text: String,
    changed_at: f64,
    /// The text `request` was sent for.
    asked: String,
    request: u64,
    found: Option<Outcome<Vec<ProjectHit>>>,
}

impl Search {
    pub fn answer(&mut self, request: u64, result: Outcome<Vec<ProjectHit>>) {
        if request == self.request {
            self.found = Some(result);
        }
    }
}

pub struct PropertiesDraft {
    pub fields: Fields,
    pub raw: String,
    /// Edited as the file itself.
    pub as_file: bool,
}

/// `2026-12-26_10-30-00…` as `2026-12-26 10:30:00`: a backup's own name, in local time.
fn backup_time(name: &str) -> String {
    match (name.get(..10), name.get(10..11), name.get(11..19)) {
        (Some(day), Some("_"), Some(time)) => format!("{day} {}", time.replace('-', ":")),
        _ => name.to_owned(),
    }
}

fn read_properties(host: &Host, id: &str) -> arctic_core::Result<(Fields, String)> {
    Ok((host.fields(id)?, host.raw_properties(id)?))
}

impl ArcticApp {
    pub(super) fn server_detail(&mut self, ui: &mut egui::Ui, server: &ServerView) {
        let p = self.palette();
        let Some(mut page) = self.hosting.open.as_ref().map(|o| o.page) else {
            return;
        };
        let state = server.stats.state;
        let mut restart = false;
        ui.horizontal_wrapped(|ui| {
            let mut tab = |ui: &mut egui::Ui, to: Page, label: &str| {
                if widgets::choice_button(ui, page == to, label).clicked() {
                    page = to;
                }
            };
            tab(ui, Page::Console, t!("hosting.console"));
            match server.addons_dir {
                Some("mods") => tab(ui, Page::Addons, t!("hosting.addons_mods")),
                Some(_) => tab(ui, Page::Addons, t!("hosting.addons_plugins")),
                None => {}
            }
            tab(ui, Page::Properties, t!("hosting.properties"));
            tab(ui, Page::Backups, t!("hosting.backups"));
            tab(ui, Page::Settings, t!("hosting.settings"));
            if state != State::Offline {
                ui.separator();
                ui.add_enabled_ui(state != State::Stopping, |ui| {
                    restart = ui.button(t!("hosting.restart")).clicked();
                });
                if ui.button(t!("hosting.kill")).clicked() {
                    self.hosting.confirm = Some((server.config.id.clone(), Confirm::Kill));
                }
            }
        });
        if let Some(open) = &mut self.hosting.open
            && open.page != page
        {
            open.page = page;
            // Read again each time: the web panel or the server may have changed them.
            open.addons = None;
            open.backups = None;
            open.properties = None;
            open.settings = None;
            open.asked = None;
        }
        if restart {
            let result = self.host().restart(&server.config.id);
            self.host_do(result);
        }
        ui.add_space(8.0);
        match page {
            Page::Console => self.console_page(ui, server),
            Page::Addons => self.addons_page(ui, server),
            Page::Properties => self.properties_page(ui, p, server),
            Page::Backups => self.backups_page(ui, server),
            Page::Settings => self.server_settings_page(ui, server),
        }
    }

    /// Start reading what a page shows, once.
    fn ask_host(
        &mut self,
        ctx: &egui::Context,
        page: Page,
        read: impl FnOnce(&Host) -> Done + Send + 'static,
    ) {
        let Some(open) = &mut self.hosting.open else {
            return;
        };
        if open.asked != Some(page) {
            open.asked = Some(page);
            self.host_job(ctx, move |host| Some(read(host)));
        }
    }

    fn addons_page(&mut self, ui: &mut egui::Ui, server: &ServerView) {
        let p = self.palette();
        let id = server.config.id.clone();
        let ctx = ui.ctx().clone();
        let busy = self.hosting.changing > 0;
        widgets::row(ui, |ui| {
            ui.add_enabled_ui(!busy, |ui| {
                if widgets::button(ui, p, Some(Icon::Plus), t!("hosting.add_jar"), true).clicked() {
                    self.pick_addons(&ctx, id.clone());
                }
            });
            if busy {
                ui.spinner();
            }
            small(ui, p, t!("hosting.settings_restart"));
        });
        ui.add_space(6.0);
        let Some(addons) = self.hosting.open.as_ref().and_then(|o| o.addons.clone()) else {
            ui.spinner();
            let id = id.clone();
            return self.ask_host(&ctx, Page::Addons, move |host| {
                let list = host.addons(&id).map_err(|e| e.to_string());
                Done::Addons(id, list)
            });
        };
        if addons.is_empty() {
            small(ui, p, t!("hosting.addons_empty"));
        }
        for addon in &addons {
            widgets::row(ui, |ui| {
                let mut on = addon.enabled;
                let switched = ui
                    .add_enabled_ui(!busy, |ui| widgets::switch(ui, p, &mut on).changed())
                    .inner;
                if switched {
                    let (id, file) = (id.clone(), addon.file_name.clone());
                    self.host_change(&ctx, move |host| {
                        host.toggle_addon(&id, &file).map(|_| String::new())
                    });
                }
                let color = if addon.enabled { p.text } else { p.muted };
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if widgets::icon_button(ui, p, Icon::Trash, t!("common.delete")).clicked() {
                        let confirm = Confirm::DeleteAddon {
                            file: addon.file_name.clone(),
                            title: addon.title.clone(),
                        };
                        self.hosting.confirm = Some((id.clone(), confirm));
                    }
                    small(ui, p, &format_bytes(addon.size));
                    ui.with_layout(egui::Layout::left_to_right(egui::Align::Center), |ui| {
                        ui.add(
                            egui::Label::new(RichText::new(&addon.title).color(color)).truncate(),
                        )
                        .on_hover_text(&addon.file_name);
                        if let Some(version) = &addon.version {
                            ui.add(
                                egui::Label::new(RichText::new(version).small().color(p.muted))
                                    .truncate(),
                            );
                        }
                    });
                });
            });
        }
        ui.add_space(10.0);
        self.modrinth_search(ui, &id, busy);
    }

    fn modrinth_search(&mut self, ui: &mut egui::Ui, id: &str, busy: bool) {
        let p = self.palette();
        let now = ui.input(|i| i.time);
        let Some(open) = &mut self.hosting.open else {
            return;
        };
        let search = &mut open.search;
        let changed = ui
            .add(
                widgets::text_field(&mut search.text)
                    .hint_text(t!("hosting.search_modrinth"))
                    .desired_width(f32::INFINITY),
            )
            .changed();
        if changed {
            search.changed_at = now;
        }
        let text = search.text.trim().to_owned();
        if text != search.asked {
            let left = SEARCH_PAUSE - (now - search.changed_at);
            if left > 0.0 {
                ui.ctx()
                    .request_repaint_after(std::time::Duration::from_secs_f64(left));
            } else {
                search.asked.clone_from(&text);
                search.request += 1;
                search.found = None;
                let (request, id) = (search.request, id.to_owned());
                if !text.is_empty() {
                    self.host_job(ui.ctx(), move |host| {
                        let page = host.search_addons(&id, &text, 0);
                        Some(Done::Found(
                            request,
                            page.map(|p| p.hits).map_err(|e| e.to_string()),
                        ))
                    });
                }
            }
            return;
        }
        if text.is_empty() {
            return;
        }
        let mut install = None;
        match &search.found {
            None => {
                ui.spinner();
            }
            Some(Err(e)) => {
                ui.label(RichText::new(e).color(p.error));
            }
            Some(Ok(hits)) if hits.is_empty() => small(ui, p, t!("hosting.no_results")),
            Some(Ok(hits)) => {
                for hit in hits {
                    widgets::row(ui, |ui| {
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            ui.add_enabled_ui(!busy, |ui| {
                                if widgets::button(ui, p, None, t!("hosting.install"), false)
                                    .clicked()
                                {
                                    install = Some(hit.project_id.clone());
                                }
                            });
                            ui.with_layout(egui::Layout::top_down(egui::Align::Min), |ui| {
                                ui.spacing_mut().item_spacing.y = 0.0;
                                let line = |text: RichText| egui::Label::new(text).truncate();
                                ui.add(line(RichText::new(&hit.title).color(p.text)));
                                ui.add(line(
                                    RichText::new(&hit.description).small().color(p.muted),
                                ));
                            });
                        });
                    });
                }
            }
        }
        if let Some(project) = install {
            let id = id.to_owned();
            self.host_change(ui.ctx(), move |host| {
                let titles = host.install_addon(&id, &project)?;
                Ok(tf!("hosting.installed", name = titles.join(", ")))
            });
        }
    }

    fn pick_addons(&mut self, ctx: &egui::Context, id: String) {
        let tasks = self.tasks.clone();
        self.host_change(ctx, move |host| {
            let picked = rfd::FileDialog::new()
                .set_title(t!("hosting.add_jar"))
                .add_filter(".jar", &["jar"])
                .pick_files();
            tasks.note_if_picker_missing(&picked);
            let mut names = Vec::new();
            for file in picked.unwrap_or_default() {
                host.add_addon_file(&id, &file)?;
                names.extend(file.file_name().map(|n| n.to_string_lossy().into_owned()));
            }
            Ok(if names.is_empty() {
                String::new()
            } else {
                tf!("hosting.installed", name = names.join(", "))
            })
        });
    }

    fn properties_page(&mut self, ui: &mut egui::Ui, p: &Palette, server: &ServerView) {
        let id = server.config.id.clone();
        let ctx = ui.ctx().clone();
        let draft = self
            .hosting
            .open
            .as_mut()
            .and_then(|o| o.properties.as_mut());
        let Some(draft) = draft else {
            ui.spinner();
            return self.ask_host(&ctx, Page::Properties, move |host| {
                let read = read_properties(host, &id).map_err(|e| e.to_string());
                Done::Properties(id, read)
            });
        };
        let mut save = false;
        small(ui, p, t!("hosting.settings_restart"));
        ui.add_space(6.0);
        if draft.as_file {
            ui.add(
                egui::TextEdit::multiline(&mut draft.raw)
                    .code_editor()
                    .desired_rows(18)
                    .desired_width(f32::INFINITY),
            );
        } else {
            property_fields(ui, p, &mut draft.fields);
        }
        ui.add_space(8.0);
        let busy = self.hosting.changing > 0;
        widgets::row(ui, |ui| {
            ui.add_enabled_ui(!busy, |ui| {
                save = widgets::button(ui, p, None, t!("common.save"), true).clicked();
            });
            let other = if draft.as_file {
                t!("hosting.properties_simple")
            } else {
                t!("hosting.properties_raw")
            };
            if widgets::button(ui, p, None, other, false).clicked() {
                draft.as_file = !draft.as_file;
            }
        });
        if save {
            let (fields, raw, as_file) = (draft.fields.clone(), draft.raw.clone(), draft.as_file);
            self.hosting.changing += 1;
            self.host_job(&ctx, move |host| {
                let saved = if as_file {
                    host.set_raw_properties(&id, &raw)
                } else {
                    host.set_fields(&id, &fields)
                };
                let now = saved.and_then(|()| read_properties(host, &id));
                Some(Done::PropertiesSaved(id, now.map_err(|e| e.to_string())))
            });
        }
    }

    fn backups_page(&mut self, ui: &mut egui::Ui, server: &ServerView) {
        let p = self.palette();
        let id = server.config.id.clone();
        let ctx = ui.ctx().clone();
        let busy = self.hosting.changing > 0;
        widgets::row(ui, |ui| {
            ui.add_enabled_ui(!busy, |ui| {
                if widgets::button(ui, p, None, t!("hosting.backup_now"), true).clicked() {
                    let id = id.clone();
                    self.host_change(&ctx, move |host| {
                        host.backup(&id)
                            .map(|_| t!("hosting.backup_done").to_owned())
                    });
                }
            });
            if busy {
                ui.spinner();
            }
        });
        ui.add_space(6.0);
        let Some(backups) = self.hosting.open.as_ref().and_then(|o| o.backups.clone()) else {
            ui.spinner();
            return self.ask_host(&ctx, Page::Backups, move |host| {
                let list = host.backups(&id).map_err(|e| e.to_string());
                Done::Backups(id, list)
            });
        };
        if backups.is_empty() {
            small(ui, p, t!("hosting.backups_empty"));
        }
        for backup in backups {
            let time = backup_time(&backup.name);
            widgets::row(ui, |ui| {
                ui.label(RichText::new(&time).color(p.text));
                small(ui, p, &format_bytes(backup.size));
                if backup.auto {
                    small(ui, p, t!("hosting.backup_auto"));
                }
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if widgets::icon_button(ui, p, Icon::Trash, t!("common.delete")).clicked() {
                        let confirm = Confirm::DeleteBackup {
                            name: backup.name.clone(),
                            time: time.clone(),
                        };
                        self.hosting.confirm = Some((id.clone(), confirm));
                    }
                    let ready = !busy && server.stats.state == State::Offline;
                    ui.add_enabled_ui(ready, |ui| {
                        if widgets::button(ui, p, None, t!("hosting.restore"), false).clicked() {
                            let confirm = Confirm::Restore {
                                name: backup.name.clone(),
                                time: time.clone(),
                            };
                            self.hosting.confirm = Some((id.clone(), confirm));
                        }
                    });
                });
            });
        }
    }

    fn server_settings_page(&mut self, ui: &mut egui::Ui, server: &ServerView) {
        let p = self.palette();
        let id = server.config.id.clone();
        let Some(open) = &mut self.hosting.open else {
            return;
        };
        let draft = open.settings.get_or_insert_with(|| server.config.clone());
        small(ui, p, t!("hosting.settings_restart"));
        ui.add_space(6.0);
        small(ui, p, t!("common.name"));
        ui.add(widgets::text_field(&mut draft.name).desired_width(300.0));
        ui.add_space(6.0);
        ui.spacing_mut().slider_width = 300.0;
        ram_slider(ui, p, &mut draft.ram_mb);
        ui.add_space(4.0);
        cpu_slider(ui, p, &mut draft.cpu_percent_cap);
        ui.add_space(6.0);
        small(ui, p, t!("hosting.priority"));
        ui.horizontal_wrapped(|ui| {
            for priority in CpuPriority::ALL {
                let label = match priority {
                    CpuPriority::Low => t!("hosting.priority_low"),
                    CpuPriority::BelowNormal => t!("hosting.priority_below_normal"),
                    CpuPriority::Normal => t!("hosting.priority_normal"),
                };
                if widgets::choice_button(ui, draft.cpu_priority == priority, label).clicked() {
                    draft.cpu_priority = priority;
                }
            }
        });
        ui.add_space(6.0);
        small(ui, p, t!("hosting.jvm"));
        ui.horizontal_wrapped(|ui| {
            for preset in JvmPreset::ALL {
                let label = match preset {
                    JvmPreset::Aikar => t!("hosting.jvm_aikar"),
                    JvmPreset::Zgc => t!("hosting.jvm_zgc"),
                    JvmPreset::Basic => t!("hosting.jvm_basic"),
                };
                if widgets::choice_button(ui, draft.jvm_preset == preset, label).clicked() {
                    draft.jvm_preset = preset;
                }
            }
        });
        ui.add_space(6.0);
        ui.checkbox(&mut draft.auto_backup, t!("hosting.auto_backup"));
        ui.add_space(10.0);
        let changed = Settings {
            name: Some(draft.name.clone()),
            ram_mb: Some(draft.ram_mb),
            cpu_percent_cap: Some(draft.cpu_percent_cap),
            cpu_priority: Some(draft.cpu_priority),
            jvm_preset: Some(draft.jvm_preset),
            auto_backup: Some(draft.auto_backup),
            ..Settings::default()
        };
        let ctx = ui.ctx().clone();
        widgets::row(ui, |ui| {
            if widgets::button(ui, p, None, t!("common.save"), true).clicked() {
                let id = id.clone();
                self.host_change(&ctx, move |host| {
                    host.update(&id, &changed)?;
                    Ok(t!("hosting.saved").to_owned())
                });
            }
            if widgets::button(ui, p, Some(Icon::Folder), t!("common.open_folder"), false).clicked()
                && let Ok(folder) = self.host().folder(&id)
            {
                let _ = open::that_detached(folder);
            }
            ui.add_enabled_ui(server.stats.state == State::Offline, |ui| {
                if widgets::button(ui, p, Some(Icon::Trash), t!("hosting.delete_server"), false)
                    .clicked()
                {
                    self.hosting.confirm = Some((id.clone(), Confirm::DeleteServer));
                }
            });
        });
    }
}

fn property_fields(ui: &mut egui::Ui, p: &Palette, fields: &mut Fields) {
    let name = |ui: &mut egui::Ui, text: &str| {
        ui.label(RichText::new(text).color(p.muted));
    };
    let pick = |ui: &mut egui::Ui, id: &str, now: &mut String, all: &[(&str, &'static str)]| {
        let label = all.iter().find(|(v, _)| v == now).map_or("", |(_, l)| l);
        egui::ComboBox::from_id_salt(id)
            .width(180.0)
            .selected_text(label)
            .show_ui(ui, |ui| {
                for (value, label) in all {
                    ui.selectable_value(now, (*value).to_owned(), *label);
                }
            });
    };
    egui::Grid::new("server_properties")
        .num_columns(2)
        .spacing([24.0, 8.0])
        .show(ui, |ui| {
            name(ui, t!("hosting.prop_motd"));
            ui.add(widgets::text_field(&mut fields.motd).desired_width(340.0));
            ui.end_row();
            name(ui, t!("hosting.prop_gamemode"));
            pick(
                ui,
                "server_gamemode",
                &mut fields.gamemode,
                &[
                    ("survival", t!("hosting.gamemode_survival")),
                    ("creative", t!("hosting.gamemode_creative")),
                    ("adventure", t!("hosting.gamemode_adventure")),
                    ("spectator", t!("hosting.gamemode_spectator")),
                ],
            );
            ui.end_row();
            name(ui, t!("hosting.prop_difficulty"));
            pick(
                ui,
                "server_difficulty",
                &mut fields.difficulty,
                &[
                    ("peaceful", t!("hosting.difficulty_peaceful")),
                    ("easy", t!("hosting.difficulty_easy")),
                    ("normal", t!("hosting.difficulty_normal")),
                    ("hard", t!("hosting.difficulty_hard")),
                ],
            );
            ui.end_row();
            name(ui, t!("hosting.prop_max_players"));
            ui.add(egui::DragValue::new(&mut fields.max_players).range(1..=10_000));
            ui.end_row();
            name(ui, t!("hosting.prop_server_port"));
            ui.add(egui::DragValue::new(&mut fields.server_port).range(1024..=u16::MAX));
            ui.end_row();
            name(ui, t!("hosting.prop_view_distance"));
            ui.add(egui::Slider::new(&mut fields.view_distance, 2..=32));
            ui.end_row();
            name(ui, t!("hosting.prop_simulation_distance"));
            ui.add(egui::Slider::new(&mut fields.simulation_distance, 2..=32));
            ui.end_row();
            name(ui, t!("hosting.prop_level_seed"));
            ui.add(widgets::text_field(&mut fields.level_seed).desired_width(340.0));
            ui.end_row();
            for (text, on) in [
                (t!("hosting.prop_online_mode"), &mut fields.online_mode),
                (t!("hosting.prop_pvp"), &mut fields.pvp),
                (t!("hosting.prop_white_list"), &mut fields.white_list),
            ] {
                name(ui, text);
                widgets::switch(ui, p, on);
                ui.end_row();
            }
        });
}

#[cfg(test)]
mod tests {
    use super::backup_time;

    #[test]
    fn a_backup_is_named_by_its_time() {
        assert_eq!(
            backup_time("2026-12-26_10-30-05-auto_2.zip"),
            "2026-12-26 10:30:05"
        );
        assert_eq!(backup_time("mine.zip"), "mine.zip");
        assert_eq!(backup_time("❄❄❄❄❄❄❄❄.zip"), "❄❄❄❄❄❄❄❄.zip");
    }
}
