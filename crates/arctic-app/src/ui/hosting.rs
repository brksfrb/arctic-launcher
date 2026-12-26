//! The Servers page: Minecraft servers that run on this PC (`arctic_core::self_host`).

mod console;
mod create;
mod pages;

use std::sync::mpsc::{Receiver, Sender, channel};

use arctic_core::mods::ProjectHit;
use arctic_core::self_host::panel::Panel;
use arctic_core::self_host::tunnel::TunnelState;
use arctic_core::self_host::{
    Activity, Addon, Backup, Fields, Host, ServerView, Software, State, any_active,
};
use arctic_core::versions::VersionManifest;
use eframe::egui::{self, CursorIcon, RichText, Sense, vec2};

use crate::app::{ArcticApp, ManifestState};
use crate::art::icons::{self, Icon};
use crate::tasks::Outcome;
use crate::theme::{self, Palette};
use crate::toasts::Kind;
use crate::widgets;
use crate::{t, tf};

/// How often the page looks at running servers again.
const REFRESH: std::time::Duration = std::time::Duration::from_millis(500);

/// What is shown of the opened server.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
enum Page {
    #[default]
    Console,
    Addons,
    Properties,
    Backups,
    Settings,
}

/// What a background job came back with. A server's id tells late answers for another one apart.
enum Done {
    Versions(Software, Outcome<Vec<String>>),
    Created(Outcome<Box<ServerView>>),
    /// Something was changed: a message (empty: none) or a problem; lists are read again.
    Changed(Outcome<String>),
    Addons(String, Outcome<Vec<Addon>>),
    Found(u64, Outcome<Vec<ProjectHit>>),
    Properties(String, Outcome<(Fields, String)>),
    /// `server.properties` was written: what it says now.
    PropertiesSaved(String, Outcome<(Fields, String)>),
    Backups(String, Outcome<Vec<Backup>>),
}

/// Asked before it happens.
#[derive(Clone)]
enum Confirm {
    Kill,
    DeleteServer,
    DeleteAddon { file: String, title: String },
    Restore { name: String, time: String },
    DeleteBackup { name: String, time: String },
}

/// Everything read for the opened server, dropped when another one is opened.
#[derive(Default)]
struct Open {
    id: String,
    page: Page,
    console: console::ConsoleView,
    addons: Option<Vec<Addon>>,
    search: pages::Search,
    properties: Option<pages::PropertiesDraft>,
    backups: Option<Vec<Backup>>,
    settings: Option<arctic_core::self_host::ServerConfig>,
    /// A list was asked for and has not arrived.
    asked: Option<Page>,
}

pub struct HostingUi {
    host: Option<Host>,
    panel: Option<Panel>,
    tx: Sender<Done>,
    rx: Receiver<Done>,
    /// Jobs that change something and are still running.
    changing: usize,
    create: Option<create::CreateForm>,
    versions: std::collections::HashMap<Software, Option<Outcome<Vec<String>>>>,
    open: Option<Open>,
    confirm: Option<(String, Confirm)>,
}

impl Default for HostingUi {
    fn default() -> Self {
        let (tx, rx) = channel();
        Self {
            host: None,
            panel: None,
            tx,
            rx,
            changing: 0,
            create: None,
            versions: Default::default(),
            open: None,
            confirm: None,
        }
    }
}

impl HostingUi {
    /// Stop the servers and wait until they have saved.
    pub fn shutdown(&self) {
        if let Some(host) = &self.host {
            host.shutdown();
        }
    }
}

/// The panel's texts: the ones made for it and the shared words, in the current language.
fn panel_strings() -> serde_json::Value {
    let mut all: serde_json::Map<String, serde_json::Value> =
        ["hosting.", "common.", "core.", "nav.servers"]
            .into_iter()
            .flat_map(crate::i18n::area)
            .map(|(key, text)| (key.to_owned(), text.into()))
            .collect();
    all.insert("lang".into(), crate::i18n::current_code().into());
    all.into()
}

fn state_label(state: State) -> &'static str {
    match state {
        State::Offline => t!("hosting.state_offline"),
        State::Starting => t!("hosting.state_starting"),
        State::Running => t!("hosting.state_running"),
        State::Stopping => t!("hosting.state_stopping"),
    }
}

fn state_color(p: &Palette, state: State) -> egui::Color32 {
    match state {
        State::Offline => p.muted,
        State::Running if p.dark => egui::Color32::from_rgb(0x4a, 0xde, 0x80),
        State::Running => egui::Color32::from_rgb(0x15, 0x80, 0x3d),
        State::Starting | State::Stopping => p.warn,
    }
}

fn clock(seconds: u64) -> String {
    let (h, m, s) = (seconds / 3600, seconds / 60 % 60, seconds % 60);
    format!("{h:02}:{m:02}:{s:02}")
}

/// What is going on, e.g. `Downloading server jar (12.3 / 45.0 MB, 8.1 MB/s)`.
fn activity_text(activity: &Activity) -> String {
    let stage = crate::i18n::core_text(&activity.stage);
    let mb = |bytes: u64| bytes as f64 / (1024.0 * 1024.0);
    if activity.bytes_total > 0 {
        let speed = match activity.bytes_per_second {
            0 => String::new(),
            n => format!(", {:.1} MB/s", mb(n)),
        };
        let (done, total) = (mb(activity.bytes_done), mb(activity.bytes_total));
        format!("{stage} ({done:.1} / {total:.1} MB{speed})")
    } else {
        match activity.percent {
            Some(n) => format!("{stage} · {n}%"),
            None => format!("{stage}…"),
        }
    }
}

impl ArcticApp {
    fn host(&mut self) -> Host {
        self.hosting
            .host
            .get_or_insert_with(|| Host::new(self.root.clone()))
            .clone()
    }

    /// Run `work` on a thread of its own and hand its answer to the page.
    fn host_job(
        &mut self,
        ctx: &egui::Context,
        work: impl FnOnce(&Host) -> Option<Done> + Send + 'static,
    ) {
        let (host, tx, ctx) = (self.host(), self.hosting.tx.clone(), ctx.clone());
        std::thread::spawn(move || {
            if let Some(done) = work(&host) {
                let _ = tx.send(done);
                ctx.request_repaint();
            }
        });
    }

    /// A job that changes the opened server's files. `work` returns what to tell the player.
    fn host_change(
        &mut self,
        ctx: &egui::Context,
        work: impl FnOnce(&Host) -> arctic_core::Result<String> + Send + 'static,
    ) {
        self.hosting.changing += 1;
        self.host_job(ctx, move |host| {
            Some(Done::Changed(work(host).map_err(|e| e.to_string())))
        });
    }

    /// Something quick: only a problem is worth telling.
    fn host_do(&mut self, result: arctic_core::Result<()>) {
        if let Err(e) = result {
            self.toasts
                .push(Kind::Error, t!("common.error"), e.to_string());
        }
    }

    fn take_host_answers(&mut self) {
        while let Ok(done) = self.hosting.rx.try_recv() {
            let open = &mut self.hosting.open;
            let fits = |open: &mut Option<Open>, id: &str| {
                open.as_mut().filter(|o| o.id == id).map(|o| {
                    o.asked = None;
                    id.to_owned()
                })
            };
            let error = match done {
                Done::Versions(software, result) => {
                    self.hosting.versions.insert(software, Some(result));
                    self.create_server_defaults();
                    None
                }
                Done::Created(Ok(server)) => {
                    self.hosting.create = None;
                    self.toasts.push(
                        Kind::Success,
                        tf!("hosting.created", name = server.config.name),
                        "",
                    );
                    self.open_server(&server.config.id);
                    None
                }
                Done::Created(Err(e)) => {
                    match &mut self.hosting.create {
                        Some(form) => form.failed(e),
                        None => self.toasts.push(Kind::Error, t!("common.error"), e),
                    }
                    None
                }
                Done::Changed(result) => {
                    self.hosting.changing = self.hosting.changing.saturating_sub(1);
                    if let Some(open) = open {
                        open.addons = None;
                        open.backups = None;
                        open.asked = None;
                    }
                    match result {
                        Ok(message) if message.is_empty() => {}
                        Ok(message) => self.toasts.push(Kind::Success, message, ""),
                        Err(e) => self.toasts.push(Kind::Error, t!("common.error"), e),
                    }
                    None
                }
                Done::Addons(id, result) => fits(open, &id).and_then(|_| match result {
                    Ok(list) => {
                        open.as_mut()?.addons = Some(list);
                        None
                    }
                    Err(e) => {
                        open.as_mut()?.addons = Some(Vec::new());
                        Some(e)
                    }
                }),
                Done::Backups(id, result) => fits(open, &id).and_then(|_| match result {
                    Ok(list) => {
                        open.as_mut()?.backups = Some(list);
                        None
                    }
                    Err(e) => {
                        open.as_mut()?.backups = Some(Vec::new());
                        Some(e)
                    }
                }),
                Done::Properties(id, result) => fits(open, &id).and_then(|_| match result {
                    Ok((fields, raw)) => {
                        let open = open.as_mut()?;
                        let as_file = open.properties.as_ref().is_some_and(|d| d.as_file);
                        open.properties = Some(pages::PropertiesDraft {
                            fields,
                            raw,
                            as_file,
                        });
                        None
                    }
                    Err(e) => {
                        open.as_mut()?.page = Page::Console;
                        Some(e)
                    }
                }),
                Done::PropertiesSaved(id, result) => {
                    self.hosting.changing = self.hosting.changing.saturating_sub(1);
                    result
                        .map(|(fields, raw)| {
                            // Both views show what was saved. After a problem the typed text stays.
                            if let Some(open) = open.as_mut().filter(|o| o.id == id)
                                && let Some(draft) = &mut open.properties
                            {
                                draft.fields = fields;
                                draft.raw = raw;
                            }
                            self.toasts.push(Kind::Success, t!("hosting.saved"), "");
                        })
                        .err()
                }
                Done::Found(request, result) => {
                    if let Some(open) = open {
                        open.search.answer(request, result);
                    }
                    None
                }
            };
            if let Some(e) = error {
                self.toasts.push(Kind::Error, t!("common.error"), e);
            }
        }
    }

    fn open_server(&mut self, id: &str) {
        self.hosting.open = Some(Open {
            id: id.to_owned(),
            ..Open::default()
        });
    }

    pub(crate) fn hosting_tab(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        self.take_host_answers();
        let first_look = self.hosting.host.is_none();
        let servers = self.host().list();
        if let ([only], true) = (servers.as_slice(), first_look) {
            self.open_server(&only.config.id);
        }
        let mut create = false;
        widgets::page_header_with_action(ui, p, t!("nav.servers"), t!("hosting.subtitle"), |ui| {
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                let label = t!("hosting.new_server");
                create = !servers.is_empty()
                    && widgets::button(ui, p, Some(Icon::Plus), label, true).clicked();
            });
        });
        if servers.is_empty() {
            create |= empty(ui, p);
        }
        for server in &servers {
            self.server_card(ui, server);
            ui.add_space(12.0);
        }
        if !servers.is_empty() {
            ui.horizontal_wrapped(|ui| {
                ui.label(
                    RichText::new(t!("hosting.stops_with_launcher"))
                        .small()
                        .color(p.muted),
                );
                ui.hyperlink_to(
                    RichText::new(format!("{} →", t!("hosting.flash"))).small(),
                    "https://flashhosting.net",
                );
            });
        }
        if create {
            self.open_create_server();
        }
        if any_active() || servers.iter().any(|s| s.activity.is_some()) {
            ui.ctx().request_repaint_after(REFRESH);
        }
        let ctx = ui.ctx().clone();
        self.create_server_dialog(&ctx);
        self.host_confirm_dialog(&ctx, &servers);
    }

    fn server_card(&mut self, ui: &mut egui::Ui, server: &ServerView) {
        let p = self.palette();
        let id = server.config.id.as_str();
        let opened = self.hosting.open.as_ref().is_some_and(|o| o.id == id);
        theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            widgets::row(ui, |ui| {
                self.server_title(ui, server, opened);
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    self.server_buttons(ui, server);
                });
            });
            self.server_numbers(ui, server);
            if let Some(activity) = &server.activity {
                ui.add_space(4.0);
                widgets::row(ui, |ui| {
                    ui.spinner();
                    ui.label(RichText::new(activity_text(activity)).color(p.accent));
                });
                if let Some(percent) = activity.percent {
                    ui.add(
                        egui::ProgressBar::new(f32::from(percent) / 100.0)
                            .desired_height(5.0)
                            .fill(p.accent),
                    );
                }
            }
            if let Some(error) = &server.error {
                ui.add_space(4.0);
                ui.add(egui::Label::new(RichText::new(error).color(p.error)).wrap());
            }
            if opened {
                ui.add_space(8.0);
                ui.separator();
                ui.add_space(4.0);
                self.server_detail(ui, server);
            }
        });
    }

    /// Dot, name and what runs. A click opens and closes the card.
    fn server_title(&mut self, ui: &mut egui::Ui, server: &ServerView, opened: bool) {
        let p = self.palette();
        let config = &server.config;
        let response = ui
            .scope(|ui| {
                let (dot, _) = ui.allocate_exact_size(vec2(12.0, 12.0), Sense::hover());
                ui.painter()
                    .circle_filled(dot.center(), 5.0, state_color(p, server.stats.state));
                // Room for the buttons on the right; a long name ends in "…".
                let width = (ui.available_width() - 400.0).clamp(80.0, 320.0);
                let mut name = egui::text::LayoutJob::simple_singleline(
                    config.name.clone(),
                    egui::FontId::proportional(17.0),
                    p.text,
                );
                name.wrap = egui::text::TextWrapping::truncate_at_width(width);
                let name = ui.painter().layout_job(name);
                ui.add(egui::Label::new(name).selectable(false));
                ui.add(
                    egui::Label::new(
                        RichText::new(format!("{} {}", config.software.label(), config.mc_version))
                            .small()
                            .color(p.muted),
                    )
                    .selectable(false),
                );
                let (rect, _) = ui.allocate_exact_size(vec2(12.0, 12.0), Sense::hover());
                let icon = if opened {
                    Icon::ChevronDown
                } else {
                    Icon::ChevronLeft
                };
                icons::draw(ui.painter(), icon, rect, p.muted);
            })
            .response;
        let click = ui
            .interact(
                response.rect,
                egui::Id::new(("server_title", config.id.as_str())),
                Sense::click(),
            )
            .on_hover_cursor(CursorIcon::PointingHand);
        if click.clicked() {
            if opened {
                self.hosting.open = None;
            } else {
                self.open_server(&config.id);
            }
        }
    }

    /// Right to left.
    fn server_buttons(&mut self, ui: &mut egui::Ui, server: &ServerView) {
        let p = self.palette();
        let id = server.config.id.as_str();
        let state = server.stats.state;
        if widgets::button(ui, p, Some(Icon::External), t!("hosting.web_panel"), false).clicked() {
            self.open_web_panel(ui.ctx(), id);
        }
        ui.add_enabled_ui(state == State::Running, |ui| {
            if widgets::button(ui, p, None, t!("hosting.join"), false).clicked() {
                self.join_local(ui.ctx(), server);
            }
        });
        if state == State::Offline {
            if widgets::button(ui, p, Some(Icon::Play), t!("hosting.start"), true).clicked() {
                if !self.hosting.open.as_ref().is_some_and(|o| o.id == id) {
                    self.open_server(id);
                }
                let result = self.host().start(id);
                self.host_do(result);
            }
        } else {
            ui.add_enabled_ui(state != State::Stopping, |ui| {
                if widgets::button(ui, p, Some(Icon::Stop), t!("hosting.stop"), false).clicked() {
                    let result = self.host().stop(id);
                    self.host_do(result);
                }
            });
        }
    }

    fn server_numbers(&mut self, ui: &mut egui::Ui, server: &ServerView) {
        let p = self.palette();
        let stats = &server.stats;
        ui.horizontal_wrapped(|ui| {
            let small = |ui: &mut egui::Ui, text: String| {
                ui.label(RichText::new(text).small().color(p.muted));
            };
            ui.label(
                RichText::new(state_label(stats.state))
                    .small()
                    .color(state_color(p, stats.state)),
            );
            if stats.state != State::Offline {
                small(
                    ui,
                    format!("{} {:.0}%", t!("hosting.cpu"), stats.cpu_percent),
                );
                small(
                    ui,
                    format!(
                        "{} {} / {} MB",
                        t!("hosting.memory"),
                        stats.ram_mb,
                        server.config.ram_mb
                    ),
                );
                small(
                    ui,
                    format!("{} {}", t!("hosting.uptime"), clock(stats.uptime_seconds)),
                );
            }
        });
        self.server_addresses(ui, server);
    }

    /// Where to join: this PC, the same network, and the public name once its relay works.
    fn server_addresses(&mut self, ui: &mut egui::Ui, server: &ServerView) {
        let p = self.palette();
        let small = |ui: &mut egui::Ui, text: &str| {
            ui.label(RichText::new(text).small().color(p.muted));
        };
        let public = server.tunnel == TunnelState::Connected;
        let addresses = [
            (
                t!("hosting.address_local"),
                Some(server.local_address.as_str()),
            ),
            (t!("hosting.address_lan"), server.lan_address.as_deref()),
            (
                t!("hosting.public_address"),
                public.then_some(server.config.subdomain.as_str()),
            ),
        ];
        ui.horizontal_wrapped(|ui| {
            for (label, address) in addresses {
                let Some(address) = address else { continue };
                small(ui, label);
                let copy = ui
                    .add(
                        egui::Label::new(RichText::new(address).small().color(p.accent))
                            .selectable(false)
                            .sense(Sense::click()),
                    )
                    .on_hover_text(t!("hosting.copy_address"))
                    .on_hover_cursor(CursorIcon::PointingHand);
                if copy.clicked() {
                    ui.ctx().copy_text(address.to_owned());
                    self.toasts
                        .push(Kind::Success, t!("hosting.address_copied"), address);
                }
                ui.add_space(8.0);
            }
        });
        if !public {
            // Shown so it is known, but not offered for copying: it leads nowhere yet.
            ui.horizontal_wrapped(|ui| {
                small(ui, t!("hosting.public_address_soon"));
                small(ui, &server.config.subdomain);
                if let TunnelState::Error(e) = &server.tunnel {
                    ui.label(RichText::new(e).small().color(p.warn));
                }
            });
        }
    }

    /// The panel's server starts the first time it is wanted.
    fn open_web_panel(&mut self, ctx: &egui::Context, id: &str) {
        if self.hosting.panel.is_none() {
            match Panel::start(self.host(), Box::new(panel_strings)) {
                Ok(panel) => self.hosting.panel = Some(panel),
                Err(e) => return self.host_do(Err(e)),
            }
        }
        if let Some(panel) = &self.hosting.panel {
            // Not logged and not shown: the address holds the panel's token.
            ctx.open_url(egui::OpenUrl::new_tab(panel.url(Some(id))));
        }
    }

    /// Join with an instance of the server's version: the selected one, another, or Arctic's own,
    /// which plays any version. Without one the address is copied.
    fn join_local(&mut self, ctx: &egui::Context, server: &ServerView) {
        let version = &server.config.mc_version;
        let address = format!("127.0.0.1:{}", server.active_port);
        if self.runs.any_active() {
            self.join_server(&address);
            return;
        }
        let known = |m: &VersionManifest| m.find(version).is_some();
        let selected = self.selected_instance();
        let follows = selected.is_default() || selected.version.is_none();
        let fits = if follows {
            self.settings.last_version.as_ref() == Some(version)
        } else {
            selected.version.as_ref() == Some(version)
        };
        if !fits {
            let other = self
                .custom_instances
                .iter()
                .find(|i| i.version.as_ref() == Some(version))
                .map(|i| i.id.clone());
            if let Some(id) = other {
                self.select_instance(&id);
            } else if matches!(&self.manifest, ManifestState::Ready(m) if known(m)) {
                let id = self.instance.id.clone();
                self.select_instance(&id);
                self.settings.last_version = Some(version.clone());
            } else {
                ctx.copy_text(address.clone());
                self.toasts.push(
                    Kind::Info,
                    tf!("hosting.join_no_instance", version = version),
                    tf!("hosting.join_no_instance_text", address = address),
                );
                return;
            }
        }
        self.join_server(&address);
    }

    fn host_confirm_dialog(&mut self, ctx: &egui::Context, servers: &[ServerView]) {
        let Some((id, confirm)) = self.hosting.confirm.clone() else {
            return;
        };
        let Some(server) = servers.iter().find(|s| s.config.id == id) else {
            self.hosting.confirm = None;
            return;
        };
        let name = &server.config.name;
        let p = self.palette();
        let (title, text, yes) = match &confirm {
            Confirm::Kill => (
                t!("hosting.kill").to_owned(),
                t!("hosting.kill_hint").to_owned(),
                t!("hosting.kill"),
            ),
            Confirm::DeleteServer => (
                tf!("hosting.delete_confirm", name = name),
                t!("hosting.delete_server_text").to_owned(),
                t!("common.delete"),
            ),
            Confirm::DeleteAddon { title, .. } => (
                tf!("hosting.delete_confirm", name = title),
                String::new(),
                t!("common.delete"),
            ),
            Confirm::Restore { time, .. } => (
                t!("hosting.restore").to_owned(),
                tf!("hosting.restore_confirm", time = time),
                t!("hosting.restore"),
            ),
            Confirm::DeleteBackup { time, .. } => (
                tf!("hosting.delete_confirm", name = time),
                String::new(),
                t!("common.delete"),
            ),
        };
        let (mut accepted, mut cancelled) = (false, false);
        let modal = egui::Modal::new(egui::Id::new("host_confirm"))
            .frame(super::dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(380.0);
                ui.label(RichText::new(title).size(20.0).strong().color(p.text));
                if !text.is_empty() {
                    ui.label(RichText::new(text).color(p.muted));
                }
                ui.add_space(12.0);
                widgets::row(ui, |ui| {
                    cancelled = widgets::button(ui, p, None, t!("common.cancel"), false).clicked();
                    accepted = widgets::button(ui, p, None, yes, true).clicked();
                });
            });
        if accepted || cancelled || modal.should_close() {
            self.hosting.confirm = None;
        }
        if !accepted {
            return;
        }
        match confirm {
            Confirm::Kill => {
                let result = self.host().kill(&id);
                self.host_do(result);
            }
            Confirm::DeleteServer => {
                self.host_change(ctx, move |host| host.delete(&id).map(|()| String::new()))
            }
            Confirm::DeleteAddon { file, .. } => self.host_change(ctx, move |host| {
                host.delete_addon(&id, &file).map(|()| String::new())
            }),
            Confirm::Restore { name, .. } => self.host_change(ctx, move |host| {
                host.restore_backup(&id, &name)
                    .map(|()| t!("hosting.restored").to_owned())
            }),
            Confirm::DeleteBackup { name, .. } => self.host_change(ctx, move |host| {
                host.delete_backup(&id, &name).map(|()| String::new())
            }),
        }
    }
}

/// Nothing yet: what this is, and the way to start. True when that was clicked.
fn empty(ui: &mut egui::Ui, p: &Palette) -> bool {
    let mut clicked = false;
    theme::card(p).show(ui, |ui| {
        ui.set_width(ui.available_width());
        ui.vertical_centered(|ui| {
            ui.add_space(26.0);
            let (rect, _) = ui.allocate_exact_size(vec2(44.0, 44.0), Sense::hover());
            icons::draw(ui.painter(), Icon::Server, rect, p.accent);
            ui.add_space(8.0);
            ui.label(
                RichText::new(t!("hosting.empty_title"))
                    .size(19.0)
                    .strong()
                    .color(p.text),
            );
            ui.label(RichText::new(t!("hosting.empty_text")).color(p.muted));
            ui.add_space(12.0);
            clicked =
                widgets::button(ui, p, Some(Icon::Plus), t!("hosting.new_server"), true).clicked();
            ui.add_space(26.0);
        });
    });
    clicked
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn uptime_keeps_counting_past_a_day() {
        assert_eq!(clock(0), "00:00:00");
        assert_eq!(clock(3_725), "01:02:05");
        assert_eq!(clock(90_000), "25:00:00");
    }

    #[test]
    fn a_download_shows_how_far_and_how_fast_it_is() {
        let mut activity = Activity {
            stage: "Downloading server jar".into(),
            percent: Some(50),
            bytes_done: 10 << 20,
            bytes_total: 20 << 20,
            bytes_per_second: 0,
        };
        assert!(activity_text(&activity).ends_with(" (10.0 / 20.0 MB)"));
        activity.bytes_per_second = 5 << 19;
        assert!(activity_text(&activity).ends_with(" (10.0 / 20.0 MB, 2.5 MB/s)"));
        activity.bytes_total = 0;
        assert!(activity_text(&activity).ends_with(" · 50%"));
    }

    /// Every text the web panel asks for by a fixed key is there (it shows the key otherwise).
    #[test]
    fn the_panel_has_all_its_texts() {
        let strings = panel_strings();
        let page = include_str!("../../../arctic-core/src/self_host/panel.html");
        let mut seen = 0;
        for (at, call) in page.match_indices("t(\"") {
            // The end of another name: `get("…")`.
            if page[..at].ends_with(|c: char| c.is_alphanumeric() || c == '.') {
                continue;
            }
            let key = page[at + call.len()..].split('"').next().unwrap();
            // The start of a key that is put together: `t("state_" + …)`.
            if key.ends_with('_') {
                continue;
            }
            let known = strings.get(format!("hosting.{key}")).or(strings.get(key));
            assert!(known.is_some(), "{key}");
            seen += 1;
        }
        assert!(seen > 50, "{seen}");
        // Picked at run time.
        for key in [
            "address_local",
            "address_lan",
            "public_address",
            "public_address_soon",
        ] {
            assert!(page.contains(&format!("\"{key}\"")), "{key}");
            assert!(strings.get(format!("hosting.{key}")).is_some(), "{key}");
        }
        for software in Software::ALL {
            let key = format!("hosting.software_{}", software.id());
            assert!(strings.get(key).is_some());
        }
    }
}
