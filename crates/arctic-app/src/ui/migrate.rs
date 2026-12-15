//! "Move to Arctic": pick instances and HUD setups found in other
//! launchers and clients, see what each brings (and its size), import.

use std::collections::{HashMap, HashSet};

use arctic_core::migrate::notice::{self, WhyNot};
use arctic_core::migrate::{Category, Found, FoundClient, Launcher, Scan};
use eframe::egui::{self, Id, Modal, RichText};

use crate::app::ArcticApp;
use crate::art::icons::Icon;
use crate::migrate_tasks::{HudJob, InstanceJob, Outcome, ScanResult};
use crate::tasks::ProgressSnapshot;
use crate::toasts::Kind;
use crate::widgets;
use crate::{t, tf};
const WIDTH: f32 = 620.0;
const LIST_HEIGHT: f32 = 380.0;
const MB: f64 = 1024.0 * 1024.0;

enum Stage {
    Scanning,
    Choose,
    /// The one-time notice for another game client, before importing.
    Notice,
    Running,
    Done,
}

/// A HUD setup's choices.
struct HudChoice {
    on: HashSet<String>,
    target: String,
}

pub struct MigrateUi {
    stage: Stage,
    found: Option<ScanResult>,
    picked: HashSet<String>,
    categories: HashMap<String, HashSet<Category>>,
    huds: HashMap<String, HudChoice>,
    current: Option<(String, ProgressSnapshot)>,
    outcomes: Vec<Outcome>,
    total: usize,
    /// The optional "Why not Arctic?" pick and its few words.
    why: Option<WhyNot>,
    why_other: String,
}

impl ArcticApp {
    pub(crate) fn open_migrate(&mut self) {
        self.open_migrate_with_scan(None);
    }

    pub(super) fn open_migrate_with_scan(&mut self, discovered: Option<Scan>) {
        self.migrate = Some(MigrateUi {
            stage: Stage::Scanning,
            found: None,
            picked: HashSet::new(),
            categories: HashMap::new(),
            huds: HashMap::new(),
            current: None,
            outcomes: Vec::new(),
            total: 0,
            why: None,
            why_other: String::new(),
        });
        self.tasks.migrate_scan(discovered);
    }

    pub(crate) fn on_migrate_scanned(&mut self, from_folder: bool, result: ScanResult) {
        let target = self.selected_instance().id.clone();
        let Some(ui) = &mut self.migrate else {
            return;
        };
        let merged = match (ui.found.take(), from_folder) {
            (Some(mut old), true) => {
                old.scan.instances.extend(result.scan.instances);
                old.scan.seen.extend(result.scan.seen);
                old.scan.curseforge_blocked |= result.scan.curseforge_blocked;
                old.sizes.extend(result.sizes);
                old
            }
            _ => result,
        };
        for f in &merged.scan.instances {
            let cats = merged.sizes.get(&f.key()).map(|s| {
                Category::ALL
                    .into_iter()
                    // Screenshots are often large; opt in.
                    .filter(|c| {
                        *c != Category::Screenshots && s.counts.get(c).copied().unwrap_or(0) > 0
                    })
                    .collect()
            });
            ui.categories
                .entry(f.key())
                .or_insert_with(|| cats.unwrap_or_default());
        }
        for c in &merged.scan.clients {
            ui.huds.entry(c.key()).or_insert_with(|| HudChoice {
                on: c.guesses().into_iter().collect(),
                target: target.clone(),
            });
        }
        // Debug screenshots: `ARCTIC_DEVSHOT_MIGRATE_PICK=meteor,lunar:Default`.
        if crate::devshot::enabled()
            && let Ok(picks) = std::env::var("ARCTIC_DEVSHOT_MIGRATE_PICK")
        {
            let keys = merged
                .scan
                .instances
                .iter()
                .map(Found::key)
                .chain(merged.scan.clients.iter().map(FoundClient::key));
            for key in keys {
                if picks
                    .split(',')
                    .any(|p| key.to_lowercase().contains(&p.to_lowercase()))
                {
                    ui.picked.insert(key);
                }
            }
        }
        ui.found = Some(merged);
        ui.stage = Stage::Choose;
    }

    pub(crate) fn migrate_dialog(&mut self, ctx: &egui::Context) {
        let Some(mut ui_state) = self.migrate.take() else {
            return;
        };
        let p = self.palette();
        let mut close = false;
        let modal = Modal::new(Id::new("migrate"))
            .frame(super::instances::dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(WIDTH);
                widgets::lift_controls(ui, p);
                ui.label(
                    RichText::new(t!("settings.move_to_arctic"))
                        .size(22.0)
                        .strong()
                        .color(p.text),
                );
                ui.label(
                    RichText::new(t!("settings.copies_instances_mods_worlds_and_settings"))
                        .color(p.muted),
                );
                ui.add_space(8.0);
                close = match ui_state.stage {
                    Stage::Scanning => {
                        ui.horizontal(|ui| {
                            ui.spinner();
                            ui.label(
                                RichText::new(t!("settings.looking_for_other_launchers"))
                                    .color(p.muted),
                            );
                        });
                        false
                    }
                    Stage::Choose => self.migrate_choose(ui, &mut ui_state),
                    Stage::Notice => self.migrate_notice(ui, &mut ui_state),
                    Stage::Running => {
                        migrate_progress(ui, p, &ui_state);
                        false
                    }
                    Stage::Done => migrate_done(ui, p, &ui_state),
                };
            });
        let busy = matches!(ui_state.stage, Stage::Running | Stage::Scanning);
        if !(close || (modal.should_close() && !busy)) {
            self.migrate = Some(ui_state);
        }
    }

    /// Returns true to close.
    fn migrate_choose(&mut self, ui: &mut egui::Ui, state: &mut MigrateUi) -> bool {
        let p = self.palette();
        let Some(found) = state.found.clone() else {
            return false;
        };
        let mut targets = vec![(self.instance.id.clone(), self.instance.name.clone())];
        targets.extend(
            self.custom_instances
                .iter()
                .map(|i| (i.id.clone(), i.name.clone())),
        );
        egui::ScrollArea::vertical()
            .max_height(LIST_HEIGHT)
            .show(ui, |ui| {
                let mut launchers: Vec<Launcher> = Vec::new();
                for f in &found.scan.instances {
                    if !launchers.contains(&f.launcher) {
                        launchers.push(f.launcher);
                    }
                }
                for launcher in launchers {
                    ui.add_space(6.0);
                    ui.label(RichText::new(launcher.name()).strong().color(p.text));
                    for f in found
                        .scan
                        .instances
                        .iter()
                        .filter(|f| f.launcher == launcher)
                    {
                        instance_row(ui, p, f, found.sizes.get(&f.key()), state);
                    }
                }
                if !found.scan.clients.is_empty() {
                    ui.add_space(10.0);
                    ui.label(
                        RichText::new(t!("settings.hud_layouts_and_keys"))
                            .strong()
                            .color(p.text),
                    );
                    for c in &found.scan.clients {
                        hud_row(ui, p, c, state, &targets);
                    }
                }
                if found.scan.curseforge_blocked {
                    ui.add_space(10.0);
                    ui.label(
                        RichText::new(t!("instances.curseforge_not_supported")).color(p.muted),
                    );
                }
                if !found.scan.seen.is_empty() {
                    ui.add_space(10.0);
                    for (launcher, why) in &found.scan.seen {
                        ui.label(
                            RichText::new(format!("{}: {why}", launcher.name()))
                                .small()
                                .color(p.muted),
                        );
                    }
                }
                if found.scan.instances.is_empty() && found.scan.clients.is_empty() {
                    ui.label(
                        RichText::new(t!("settings.nothing_found_if_your_launcher_keeps"))
                            .color(p.muted),
                    );
                }
            });
        ui.add_space(10.0);
        let bytes: u64 = found
            .scan
            .instances
            .iter()
            .filter(|f| state.picked.contains(&f.key()))
            .map(|f| chosen_bytes(f, found.sizes.get(&f.key()), state))
            .sum();
        let count = state.picked.len();
        let mut close = false;
        crate::widgets::row(ui, |ui| {
            if widgets::button(
                ui,
                p,
                Some(Icon::Folder),
                t!("settings.choose_folder"),
                false,
            )
            .on_hover_text(t!("settings.a_launchers_instances_folder_portable"))
            .clicked()
            {
                self.tasks.migrate_pick_folder();
            }
            ui.label(
                RichText::new(tf!(
                    "settings.gb_to_copy",
                    value = format!("{:.1}", bytes as f64 / MB / 1024.0)
                ))
                .color(p.muted),
            );
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                let go = ui
                    .add_enabled_ui(count > 0, |ui| {
                        widgets::button(
                            ui,
                            p,
                            Some(Icon::Import),
                            &tf!("settings.bring_over", count = count),
                            true,
                        )
                    })
                    .inner;
                if go.clicked() {
                    if notice::should_show(
                        self.settings.external_client_notice_seen,
                        picked_launchers(&found, &state.picked),
                    ) {
                        state.stage = Stage::Notice;
                    } else {
                        self.start_migrate(state, &found);
                    }
                }
                if widgets::button(ui, p, None, t!("settings.cancel"), false).clicked() {
                    close = true;
                }
            });
        });
        close
    }

    /// The one-time notice. Both buttons go on; neither deletes anything. Returns true to close.
    fn migrate_notice(&mut self, ui: &mut egui::Ui, state: &mut MigrateUi) -> bool {
        let p = self.palette();
        let Some(found) = state.found.clone() else {
            return false;
        };
        ui.label(
            RichText::new(t!("instances.client_notice_title"))
                .size(18.0)
                .strong()
                .color(p.text),
        );
        ui.label(RichText::new(t!("instances.client_notice_body")).color(p.text));
        ui.add_space(10.0);
        ui.label(
            RichText::new(t!("instances.client_notice_why"))
                .strong()
                .color(p.text),
        );
        ui.label(
            RichText::new(t!("instances.client_notice_why_hint"))
                .small()
                .color(p.muted),
        );
        ui.add_space(4.0);
        ui.horizontal_wrapped(|ui| {
            ui.spacing_mut().item_spacing = egui::vec2(8.0, 8.0);
            for r in WhyNot::ALL {
                let on = state.why == Some(r);
                if ui.selectable_label(on, t!(why_label(r))).clicked() {
                    state.why = if on { None } else { Some(r) };
                }
            }
        });
        if state.why == Some(WhyNot::Other) {
            ui.add_space(6.0);
            ui.add(
                egui::TextEdit::singleline(&mut state.why_other)
                    .hint_text(t!("play.where"))
                    .char_limit(notice::OTHER_MAX)
                    .desired_width(260.0),
            );
        }
        ui.add_space(12.0);
        let (mut cont, mut try_arctic) = (false, false);
        crate::widgets::row(ui, |ui| {
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                try_arctic =
                    widgets::button(ui, p, None, t!("instances.try_arctic"), true).clicked();
                cont =
                    widgets::button(ui, p, None, t!("instances.continue_anyway"), false).clicked();
            });
        });
        if !(cont || try_arctic) {
            return false;
        }
        // Seen either way: it is never shown again.
        self.settings.external_client_notice_seen = true;
        self.persist_settings();
        if let Some(reason) = state.why {
            let clients = notice::clients_among(picked_launchers(&found, &state.picked));
            for client in clients {
                self.tasks
                    .send_why_not(notice::payload(reason, &state.why_other, client));
            }
        }
        if try_arctic {
            state.picked = without_clients(&found, &state.picked);
        }
        if state.picked.is_empty() {
            // Only clients were picked: nothing is imported, the Arctic instance is there.
            return true;
        }
        self.start_migrate(state, &found);
        false
    }

    fn start_migrate(&mut self, state: &mut MigrateUi, found: &ScanResult) {
        let instances: Vec<InstanceJob> = found
            .scan
            .instances
            .iter()
            .filter(|f| state.picked.contains(&f.key()))
            .map(|f| InstanceJob {
                found: f.clone(),
                categories: state
                    .categories
                    .get(&f.key())
                    .map(|c| c.iter().copied().collect())
                    .unwrap_or_default(),
            })
            .collect();
        let huds: Vec<HudJob> = found
            .scan
            .clients
            .iter()
            .filter(|c| state.picked.contains(&c.key()))
            .filter_map(|c| {
                let choice = state.huds.get(&c.key())?;
                Some(HudJob {
                    client: c.clone(),
                    on: choice.on.iter().cloned().collect(),
                    target: self.instance_by_id(&choice.target)?.clone(),
                })
            })
            .collect();
        state.total = instances.len() + huds.len();
        state.outcomes.clear();
        state.stage = Stage::Running;
        self.tasks.migrate_run(instances, huds);
    }

    pub(crate) fn on_migrate_progress(&mut self, label: String, progress: ProgressSnapshot) {
        if let Some(ui) = &mut self.migrate {
            ui.current = Some((label, progress));
        }
    }

    pub(crate) fn on_migrate_item(&mut self, outcome: Outcome) {
        if let Some(ui) = &mut self.migrate {
            ui.outcomes.push(outcome);
        }
    }

    pub(crate) fn on_migrate_finished(&mut self) {
        self.reload_instances();
        if let Ok(vanilla) = arctic_core::instances::load_default(&self.dirs) {
            self.instance = vanilla;
        }
        if let Some(ui) = &mut self.migrate {
            ui.stage = Stage::Done;
            ui.current = None;
            let failed = ui.outcomes.iter().filter(|o| !o.ok).count();
            let (kind, title) = if failed == 0 {
                (
                    Kind::Success,
                    t!("settings.everything_came_over").to_owned(),
                )
            } else {
                (
                    Kind::Error,
                    tf!("settings.couldnt_come_over", failed = failed),
                )
            };
            self.toasts
                .push(kind, title, t!("settings.see_the_details_in_the_window"));
        }
    }
}

fn why_label(r: WhyNot) -> &'static str {
    match r {
        WhyNot::MissingFeature => "instances.client_why_missing_feature",
        WhyNot::ServerRequires => "instances.client_why_server_requires",
        WhyNot::Performance => "instances.client_why_performance",
        WhyNot::Habit => "instances.client_why_habit",
        WhyNot::Other => "play.heard.other",
    }
}

/// The launchers (or clients) of everything picked.
fn picked_launchers(found: &ScanResult, picked: &HashSet<String>) -> Vec<Launcher> {
    let instances = found.scan.instances.iter().map(|f| (f.key(), f.launcher));
    let huds = found.scan.clients.iter().map(|c| (c.key(), c.launcher));
    instances
        .chain(huds)
        .filter(|(k, _)| picked.contains(k))
        .map(|(_, l)| l)
        .collect()
}

/// The picks without those from another game client; other launchers' stay.
fn without_clients(found: &ScanResult, picked: &HashSet<String>) -> HashSet<String> {
    let instances = found.scan.instances.iter().map(|f| (f.key(), f.launcher));
    let huds = found.scan.clients.iter().map(|c| (c.key(), c.launcher));
    let dropped: HashSet<String> = instances
        .chain(huds)
        .filter(|(_, l)| l.is_client())
        .map(|(k, _)| k)
        .collect();
    picked.difference(&dropped).cloned().collect()
}

fn instance_row(
    ui: &mut egui::Ui,
    p: &crate::theme::Palette,
    f: &Found,
    sizes: Option<&arctic_core::migrate::Sizes>,
    state: &mut MigrateUi,
) {
    let key = f.key();
    let mut on = state.picked.contains(&key);
    let loader = f
        .loader
        .as_ref()
        .map_or(t!("settings.vanilla").to_owned(), |l| {
            format!(
                "{} {}",
                l.kind.label(),
                l.version.as_deref().unwrap_or("(newest)")
            )
        });
    let what = if f.into_vanilla {
        t!("settings.into_your_vanilla_instance").to_owned()
    } else {
        format!("{} · {loader}", f.game_version)
    };
    ui.horizontal(|ui| {
        if ui
            .checkbox(&mut on, RichText::new(&f.name).color(p.text))
            .changed()
        {
            if on {
                state.picked.insert(key.clone());
            } else {
                state.picked.remove(&key);
            }
        }
        ui.label(RichText::new(what).small().color(p.muted));
    });
    if !on {
        return;
    }
    ui.indent(key.clone(), |ui| {
        let chosen = state.categories.entry(key.clone()).or_default();
        ui.horizontal_wrapped(|ui| {
            for c in Category::ALL {
                let n = sizes.and_then(|s| s.counts.get(&c)).copied().unwrap_or(0);
                if n == 0 {
                    continue;
                }
                let mb = sizes.and_then(|s| s.bytes.get(&c)).copied().unwrap_or(0) as f64 / MB;
                let mut take = chosen.contains(&c);
                if ui
                    .checkbox(&mut take, format!("{} ({n}, {mb:.0} MB)", c.label()))
                    .changed()
                {
                    if take {
                        chosen.insert(c);
                    } else {
                        chosen.remove(&c);
                    }
                }
            }
        });
        if let Some(s) = sizes {
            if !s.turned_off.is_empty() {
                ui.label(
                    RichText::new(tf!(
                        "settings.mods_dont_run_on_and_come_switched_off",
                        count = s.turned_off.len(),
                        game_version = f.game_version
                    ))
                    .small()
                    .color(p.muted),
                );
            }
            if !s.other_loader.is_empty() {
                ui.label(
                    RichText::new(tf!(
                        "settings.mods_in_this_shared_folder_are_for_another",
                        count = s.other_loader.len()
                    ))
                    .small()
                    .color(p.muted),
                );
            }
        }
        for n in &f.notes {
            ui.label(RichText::new(n).small().color(p.muted));
        }
    });
}

fn hud_row(
    ui: &mut egui::Ui,
    p: &crate::theme::Palette,
    c: &FoundClient,
    state: &mut MigrateUi,
    targets: &[(String, String)],
) {
    let key = c.key();
    let mut on = state.picked.contains(&key);
    ui.horizontal(|ui| {
        let label = format!("{} · {}", c.launcher.name(), c.profile);
        if ui
            .checkbox(&mut on, RichText::new(label).color(p.text))
            .changed()
        {
            if on {
                state.picked.insert(key.clone());
            } else {
                state.picked.remove(&key);
            }
        }
        let widgets_on = c.settings.widgets_on().unwrap_or(0);
        ui.label(
            RichText::new(tf!("settings.widgets_on", widgets_on = widgets_on))
                .small()
                .color(p.muted),
        );
    });
    if !on {
        return;
    }
    let Some(choice) = state.huds.get_mut(&key) else {
        return;
    };
    ui.indent(key.clone(), |ui| {
        let current = targets
            .iter()
            .find(|(id, _)| *id == choice.target)
            .map_or(t!("settings.vanilla"), |(_, n)| n.as_str());
        ui.horizontal(|ui| {
            ui.label(t!("settings.apply_to"));
            widgets::modal_combo(("hud_target", &key))
                .selected_text(current)
                .show_ui(ui, |ui| {
                    for (id, name) in targets {
                        ui.selectable_value(&mut choice.target, id.clone(), name);
                    }
                });
        });
        if !c.unsure.is_empty() {
            ui.label(
                RichText::new(tf!(
                    "settings.doesnt_save_whether_these_are_on_tick_the",
                    name = c.launcher.name()
                ))
                .small()
                .color(p.muted),
            );
            ui.horizontal_wrapped(|ui| {
                for u in &c.unsure {
                    let mut ticked = choice.on.contains(&u.widget);
                    if ui.checkbox(&mut ticked, &u.label).changed() {
                        if ticked {
                            choice.on.insert(u.widget.clone());
                        } else {
                            choice.on.remove(&u.widget);
                        }
                    }
                }
            });
        }
        for n in &c.notes {
            ui.label(RichText::new(n).small().color(p.muted));
        }
    });
}

fn chosen_bytes(f: &Found, sizes: Option<&arctic_core::migrate::Sizes>, state: &MigrateUi) -> u64 {
    let (Some(s), Some(chosen)) = (sizes, state.categories.get(&f.key())) else {
        return 0;
    };
    chosen
        .iter()
        .map(|c| s.bytes.get(c).copied().unwrap_or(0))
        .sum()
}

fn migrate_progress(ui: &mut egui::Ui, p: &crate::theme::Palette, state: &MigrateUi) {
    ui.label(
        RichText::new(tf!(
            "settings.of_done",
            count = state.outcomes.len(),
            total = state.total
        ))
        .color(p.text),
    );
    if let Some((label, s)) = &state.current {
        ui.label(RichText::new(label).small().color(p.muted));
        ui.horizontal(|ui| {
            ui.spinner();
            if s.bytes_total > 0 {
                let f = s.bytes_done as f32 / s.bytes_total as f32;
                ui.add(
                    egui::ProgressBar::new(f)
                        .desired_width(460.0)
                        .text(s.stage.clone()),
                );
            } else {
                ui.label(RichText::new(&s.stage).color(p.muted));
            }
        });
    }
}

/// Returns true to close.
fn migrate_done(ui: &mut egui::Ui, p: &crate::theme::Palette, state: &MigrateUi) -> bool {
    egui::ScrollArea::vertical()
        .max_height(LIST_HEIGHT)
        .show(ui, |ui| {
            for o in &state.outcomes {
                let color = if o.ok { p.text } else { p.error };
                ui.label(RichText::new(&o.title).strong().color(color));
                for l in &o.lines {
                    ui.label(RichText::new(l).small().color(p.muted));
                }
                ui.add_space(6.0);
            }
        });
    ui.add_space(8.0);
    let mut close = false;
    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
        if widgets::button(ui, p, None, t!("settings.done"), true).clicked() {
            close = true;
        }
    });
    close
}

#[cfg(test)]
mod tests {
    use std::path::PathBuf;

    use arctic_core::migrate::Scan;
    use arctic_core::settings::Settings;

    use super::*;

    fn found(launcher: Launcher, name: &str) -> Found {
        Found {
            launcher,
            name: name.into(),
            game_version: "1.21.4".into(),
            loader: None,
            game_dir: PathBuf::from("/nowhere"),
            mods_dir: None,
            shared: false,
            memory_mb: None,
            extra_jars: Vec::new(),
            disabled_mods_dir: None,
            extra_dirs: Vec::new(),
            into_vanilla: false,
            notes: Vec::new(),
        }
    }

    fn scan() -> ScanResult {
        ScanResult {
            scan: Scan {
                instances: vec![
                    found(Launcher::Prism, "Survival"),
                    found(Launcher::Official, "Default"),
                    found(Launcher::Lunar, "1.8"),
                    found(Launcher::Feather, "1.21"),
                ],
                ..Scan::default()
            },
            sizes: HashMap::new(),
        }
    }

    fn keys(found: &ScanResult, names: &[&str]) -> HashSet<String> {
        found
            .scan
            .instances
            .iter()
            .map(Found::key)
            .filter(|k| names.iter().any(|n| k.ends_with(n)))
            .collect()
    }

    #[test]
    fn the_notice_shows_once_and_only_for_clients() {
        let f = scan();
        let mut settings = Settings::default();
        assert!(!settings.external_client_notice_seen);
        let launchers = |names: &[&str]| picked_launchers(&f, &keys(&f, names));
        assert!(!notice::should_show(
            false,
            launchers(&["Survival", "Default"])
        ));
        assert!(notice::should_show(
            settings.external_client_notice_seen,
            launchers(&["Survival", "1.8"])
        ));
        settings.external_client_notice_seen = true;
        assert!(!notice::should_show(
            settings.external_client_notice_seen,
            launchers(&["1.8"])
        ));
    }

    #[test]
    fn try_arctic_drops_only_clients_and_continue_keeps_everything() {
        let f = scan();
        let picked = keys(&f, &["Survival", "Default", "1.8", "1.21"]);
        // "Continue anyway" imports the picks as they were.
        assert_eq!(picked.len(), 4);
        // "Try Arctic" leaves the launchers' instances and skips the clients'.
        let kept = without_clients(&f, &picked);
        assert_eq!(kept, keys(&f, &["Survival", "Default"]));
        // Only clients picked: nothing is left to import.
        assert!(without_clients(&f, &keys(&f, &["1.8", "1.21"])).is_empty());
        // The scan itself is untouched (nothing is deleted).
        assert_eq!(f.scan.instances.len(), 4);
    }
}
