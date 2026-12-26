//! The "New Server" dialog.

use std::collections::hash_map::Entry;

use arctic_core::self_host::config::{
    DEFAULT_CPU_PERCENT, DEFAULT_RAM_MB, MIN_CPU_PERCENT, MIN_RAM_MB, ram_is_risky,
};
use arctic_core::self_host::{NewServer, Software};
use eframe::egui::{self, Id, Modal, RichText};

use super::Done;
use crate::app::ArcticApp;
use crate::art::icons::Icon;
use crate::t;
use crate::theme::Palette;
use crate::widgets;

const EULA: &str = "https://aka.ms/MinecraftEULA";
const RAM_STEP_MB: f64 = 256.0;

#[derive(Clone)]
pub struct CreateForm {
    name: String,
    software: Software,
    version: Option<String>,
    ram_mb: u32,
    cpu_percent: u8,
    eula: bool,
    creating: bool,
    error: Option<String>,
}

impl CreateForm {
    pub fn failed(&mut self, error: String) {
        self.creating = false;
        self.error = Some(error);
    }
}

/// This PC's memory, which doesn't change while the launcher runs.
fn total_ram_mb() -> Option<u64> {
    static TOTAL: std::sync::OnceLock<Option<u64>> = std::sync::OnceLock::new();
    *TOTAL.get_or_init(arctic_core::system::total_memory_mb)
}

pub(super) fn small(ui: &mut egui::Ui, p: &Palette, text: &str) {
    ui.label(RichText::new(text).small().color(p.muted));
}

pub(super) fn ram_slider(ui: &mut egui::Ui, p: &Palette, ram_mb: &mut u32) {
    small(ui, p, t!("hosting.memory"));
    let most = total_ram_mb()
        .and_then(|mb| u32::try_from(mb / 256 * 256).ok())
        .unwrap_or(16 * 1024)
        .max(1024);
    ui.add(
        egui::Slider::new(ram_mb, MIN_RAM_MB..=most)
            .step_by(RAM_STEP_MB)
            .custom_formatter(|v, _| format!("{:.1} GB", v / 1024.0))
            .custom_parser(|s| {
                let number = s.trim_end_matches(|c: char| !c.is_ascii_digit());
                Some(number.replace(',', ".").parse::<f64>().ok()? * 1024.0)
            }),
    );
    if ram_is_risky(*ram_mb, total_ram_mb()) {
        ui.label(
            RichText::new(t!("hosting.memory_warning"))
                .small()
                .color(p.warn),
        );
    }
}

pub(super) fn cpu_slider(ui: &mut egui::Ui, p: &Palette, percent: &mut u8) {
    small(ui, p, t!("hosting.cpu_limit"));
    ui.add(
        egui::Slider::new(percent, MIN_CPU_PERCENT..=100)
            .step_by(5.0)
            .suffix("%"),
    )
    .on_hover_text(t!("hosting.cpu_hint"));
}

impl ArcticApp {
    pub(super) fn open_create_server(&mut self) {
        self.hosting.create = Some(CreateForm {
            name: t!("hosting.default_name").to_owned(),
            software: Software::Paper,
            version: None,
            ram_mb: DEFAULT_RAM_MB,
            cpu_percent: DEFAULT_CPU_PERCENT,
            eula: false,
            creating: false,
            error: None,
        });
        // A list that couldn't be loaded is asked for again.
        self.hosting
            .versions
            .retain(|_, list| !matches!(list, Some(Err(_))));
        self.create_server_defaults();
    }

    /// The newest version, once the list for the picked software is there.
    pub(super) fn create_server_defaults(&mut self) {
        if let Some(form) = &mut self.hosting.create
            && let Some(Some(Ok(versions))) = self.hosting.versions.get(&form.software)
            && form.version.as_ref().is_none_or(|v| !versions.contains(v))
        {
            form.version = versions.first().cloned();
        }
    }

    pub(super) fn create_server_dialog(&mut self, ctx: &egui::Context) {
        let Some(mut form) = self.hosting.create.clone() else {
            return;
        };
        if let Entry::Vacant(list) = self.hosting.versions.entry(form.software) {
            list.insert(None);
            let software = form.software;
            self.host_job(ctx, move |host| {
                let versions = host.versions(software).map_err(|e| e.to_string());
                Some(Done::Versions(software, versions))
            });
        }
        let p = self.palette();
        let software = form.software;
        let (mut submit, mut cancel) = (false, false);
        let modal = Modal::new(Id::new("create_server"))
            .frame(crate::ui::dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(460.0);
                widgets::lift_controls(ui, p);
                ui.spacing_mut().slider_width = 300.0;
                ui.label(
                    RichText::new(t!("hosting.new_server"))
                        .size(22.0)
                        .strong()
                        .color(p.text),
                );
                ui.add_space(8.0);
                small(ui, p, t!("common.name"));
                ui.add(widgets::text_field(&mut form.name).desired_width(f32::INFINITY));
                ui.add_space(8.0);
                small(ui, p, t!("hosting.software"));
                ui.horizontal_wrapped(|ui| {
                    for software in Software::ALL {
                        let selected = form.software == software;
                        if widgets::choice_button(ui, selected, software.label()).clicked() {
                            form.software = software;
                        }
                    }
                });
                small(
                    ui,
                    p,
                    match form.software {
                        Software::Paper => t!("hosting.software_paper"),
                        Software::Purpur => t!("hosting.software_purpur"),
                        Software::Fabric => t!("hosting.software_fabric"),
                        Software::Vanilla => t!("hosting.software_vanilla"),
                    },
                );
                ui.add_space(8.0);
                small(ui, p, t!("hosting.version"));
                match self.hosting.versions.get(&form.software) {
                    Some(Some(Ok(versions))) => {
                        widgets::modal_combo("server_version")
                            .width(260.0)
                            .height(280.0)
                            .selected_text(form.version.clone().unwrap_or_default())
                            .show_ui(ui, |ui| {
                                for v in versions {
                                    ui.selectable_value(&mut form.version, Some(v.clone()), v);
                                }
                            });
                    }
                    Some(Some(Err(e))) => {
                        ui.label(RichText::new(e).color(p.error));
                    }
                    _ => {
                        ui.horizontal(|ui| {
                            ui.spinner();
                            ui.label(RichText::new(t!("common.loading")).color(p.muted));
                        });
                    }
                }
                ui.add_space(8.0);
                ram_slider(ui, p, &mut form.ram_mb);
                ui.add_space(4.0);
                cpu_slider(ui, p, &mut form.cpu_percent);
                small(ui, p, t!("hosting.cpu_hint"));
                ui.add_space(10.0);
                ui.horizontal(|ui| {
                    ui.checkbox(&mut form.eula, t!("hosting.eula"));
                    ui.hyperlink_to(t!("hosting.eula_read"), EULA);
                });
                if let Some(error) = &form.error {
                    ui.label(RichText::new(error).color(p.error));
                }
                ui.add_space(12.0);
                widgets::row(ui, |ui| {
                    cancel = widgets::button(ui, p, None, t!("common.cancel"), false).clicked();
                    let ready = form.eula
                        && !form.creating
                        && form.version.is_some()
                        && !form.name.trim().is_empty();
                    ui.add_enabled_ui(ready, |ui| {
                        let label = t!("hosting.create");
                        submit = widgets::button(ui, p, Some(Icon::Plus), label, true).clicked()
                            && ready;
                    });
                });
            });
        if cancel || modal.should_close() {
            self.hosting.create = None;
            return;
        }
        if form.software != software {
            form.version = None;
        }
        if submit && let Some(version) = form.version.clone() {
            form.creating = true;
            form.error = None;
            let new = NewServer {
                name: form.name.clone(),
                software: form.software,
                mc_version: version,
                ram_mb: form.ram_mb,
                cpu_percent_cap: form.cpu_percent,
                eula_accepted: form.eula,
                port: None,
            };
            self.host_job(ctx, move |host| {
                Some(Done::Created(
                    host.create(&new).map(Box::new).map_err(|e| e.to_string()),
                ))
            });
        }
        self.hosting.create = Some(form);
        self.create_server_defaults();
    }
}
