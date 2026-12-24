//! First-run setup: how the launcher looks and behaves, account, how the game
//! looks, and where they heard of Arctic. Every default someone might wonder
//! about is a choice here (memory and the install folder are in Settings).
//! Shown once per profile, on top of the normal window so theme changes
//! preview live behind it.

use std::sync::mpsc;

use arctic_core::migrate::{self, Scan};
use arctic_core::settings::{ClientStyle, GameStartAction, ThemeMode};
use arctic_core::system;
use eframe::egui::{
    self, Align2, Color32, CornerRadius, FontId, Id, Modal, Pos2, Rect, RichText, Sense, Stroke,
    StrokeKind, vec2,
};

use super::dialogs::option_tile;
use crate::app::{AddAccount, ArcticApp, Tab};
use crate::art::icons::Icon;
use crate::art::{brand_mark, lerp_color};
use crate::motion::eased;
use crate::theme::{self, Palette};
use crate::toasts::Kind;
use crate::widgets;
use crate::{t, tf};
const WIDTH: f32 = 500.0;
/// Height of every step's area, so the card and its Back/Next buttons stay put between steps.
/// Shorter when the window can't fit it (a large interface size or a small window), so the
/// buttons stay on screen; the step scrolls then.
const STEP_HEIGHT: f32 = 520.0;
/// The card's padding.
const CARD_MARGIN: f32 = 28.0;
/// Room kept between the card and the window's top and bottom edges.
const SCREEN_GAP: f32 = 12.0;
/// The card's height apart from the step area (progress bar, gaps, Back/Next), until measured.
const CARD_CHROME_GUESS: f32 = 180.0;
/// Gap between the style tiles and between the font cards.
const TILE_GAP: f32 = 12.0;
const FONT_CARD_HEIGHT: f32 = 64.0;
/// Seconds a step takes to slide in.
const STEP_TRANSITION: f32 = 0.22;
const STEP_SLIDE: f32 = 18.0;
/// Checkbox width, so hints line up with the label.
const HINT_INDENT: f32 = 24.0;
const THEMES: [(ThemeMode, &str); 4] = [
    (ThemeMode::Default, "play.theme.aurora"),
    (ThemeMode::Glass, "play.theme.glass"),
    (ThemeMode::Dark, "play.theme.dark"),
    (ThemeMode::Light, "play.theme.light"),
];

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Step {
    Welcome,
    Look,
    Behavior,
    Account,
    Import,
    Client,
    Heard,
}

impl Step {
    const ALL: [Step; 7] = [
        Step::Welcome,
        Step::Look,
        Step::Behavior,
        Step::Account,
        Step::Import,
        Step::Client,
        Step::Heard,
    ];

    fn visible(offer_import: bool, heard_asked: bool) -> impl Iterator<Item = Step> + Clone {
        Self::ALL.into_iter().filter(move |step| match step {
            Step::Import => offer_import,
            Step::Heard => !heard_asked,
            _ => true,
        })
    }
}

struct ImportOffer {
    scan: Scan,
    names: Vec<&'static str>,
}

impl ImportOffer {
    fn from_scan(scan: Scan) -> Option<Self> {
        // A launcher in `seen` alone has nothing the player can bring over.
        let mut names = Vec::new();
        for launcher in scan
            .instances
            .iter()
            .map(|f| f.launcher)
            .chain(scan.clients.iter().map(|c| c.launcher))
        {
            if !names.contains(&launcher.name()) {
                names.push(launcher.name());
            }
        }
        (!names.is_empty()).then_some(Self { scan, names })
    }
}

/// What the setup's last question offers: (id sent to the server, label key or name).
const HEARD: [(&str, &str); 12] = [
    ("youtube", "YouTube"), // i18n-ignore
    ("tiktok", "TikTok"),   // i18n-ignore
    ("discord", "Discord"), // i18n-ignore
    ("reddit", "Reddit"),   // i18n-ignore
    ("friend", "play.heard.a_friend"),
    ("modrinth", "Modrinth"), // i18n-ignore
    ("search", "play.heard.search"),
    ("github", "GitHub"),   // i18n-ignore
    ("chatgpt", "ChatGPT"), // i18n-ignore
    ("gemini", "Gemini"),   // i18n-ignore
    ("claude", "Claude"),   // i18n-ignore
    ("other", "play.heard.other"),
];
/// Longest "other" text (the server keeps this much).
const HEARD_OTHER_MAX: usize = 60;

pub struct Onboarding {
    /// The answer picked for "how did you hear about us?" (an index into `HEARD`), if any.
    heard: Option<usize>,
    heard_other: String,
    /// Put a launcher shortcut on the desktop when setup ends (on by default; the Start menu one
    /// is made automatically on Windows).
    desktop_shortcut: bool,
    pending_scan: Option<mpsc::Receiver<ImportOffer>>,
    import_offer: Option<ImportOffer>,
    import_after_setup: bool,
    step: Step,
    changed_at: f64,
    /// Free bytes on the drive with Arctic's files, when under `system::LOW_DISK_BYTES` and the
    /// folder can be moved: the first step says so and offers another folder.
    low_disk: Option<u64>,
}

impl Onboarding {
    fn poll_import(&mut self) {
        // Once past Account, a late result mustn't insert a step behind the player.
        if matches!(self.step, Step::Client | Step::Heard) {
            self.pending_scan = None;
        } else if let Some(pending) = &self.pending_scan {
            match pending.try_recv() {
                Ok(offer) => {
                    self.import_offer = Some(offer);
                    self.pending_scan = None;
                }
                Err(mpsc::TryRecvError::Disconnected) => self.pending_scan = None,
                Err(mpsc::TryRecvError::Empty) => {}
            }
        }
    }
}

impl ArcticApp {
    /// Start setup for a profile that hasn't been through it.
    pub(crate) fn maybe_start_onboarding(&mut self, skip: bool) {
        self.onboarding = None;
        if self.settings.onboarded {
            return;
        }
        // Profiles from before onboarding existed are already set up.
        if skip || !self.accounts.accounts.is_empty() {
            self.settings.onboarded = true;
            self.settings.tray_asked = true;
            return;
        }
        self.settings.max_memory_mb = system::recommended_memory_mb(system::total_memory_mb());
        self.start_onboarding();
    }

    /// Show setup from the start (first run, or "Run setup again" in
    /// Settings, which keeps the current choices as the starting point).
    pub(crate) fn start_onboarding(&mut self) {
        // Debug builds: `ARCTIC_DEVSHOT_ONBOARDING=<n>` opens step n (for screenshots).
        let step = std::env::var("ARCTIC_DEVSHOT_ONBOARDING")
            .ok()
            .filter(|_| crate::devshot::enabled())
            .and_then(|n| n.parse::<usize>().ok())
            .and_then(|n| Step::visible(false, self.settings.heard_asked).nth(n))
            .unwrap_or(Step::Welcome);
        // Debug builds: `ARCTIC_DEVSHOT_LOW_DISK=<GB>` pretends the drive has that much free.
        let fake_free = std::env::var("ARCTIC_DEVSHOT_LOW_DISK")
            .ok()
            .filter(|_| crate::devshot::enabled())
            .and_then(|gb| gb.parse::<u64>().ok())
            .map(|gb| gb * 1024 * 1024 * 1024);
        let low_disk = if self.root_source().movable() {
            fake_free
                .or_else(|| system::free_disk_bytes(self.dirs.root()))
                .filter(|b| *b < system::LOW_DISK_BYTES)
        } else {
            None
        };
        let (send, pending_scan) = mpsc::channel();
        self.tasks.run(move |tasks| {
            if let Some(offer) = ImportOffer::from_scan(migrate::scan())
                && send.send(offer).is_ok()
            {
                tasks.wake();
            }
        });
        self.onboarding = Some(Onboarding {
            pending_scan: Some(pending_scan),
            import_offer: None,
            import_after_setup: false,
            heard: None,
            heard_other: String::new(),
            desktop_shortcut: true,
            step,
            changed_at: 0.0,
            low_disk,
        });
    }

    pub(crate) fn onboarding_dialog(&mut self, ctx: &egui::Context) {
        let Some(o) = &mut self.onboarding else {
            return;
        };
        let step = o.step;
        o.poll_import();
        let mut steps = Step::visible(o.import_offer.is_some(), self.settings.heard_asked);
        let index = steps.clone().position(|s| s == step).unwrap_or(0);
        let count = steps.clone().count();
        let now = ctx.input(|i| i.time);
        let t = eased(now, o.changed_at, STEP_TRANSITION);
        let p = self.palette();
        if t < 1.0 {
            ctx.request_repaint();
        }
        let mut go: Option<isize> = None;
        let mut finish = false;
        let mut import = false;
        let mut more_options = false;
        // The card's height apart from the step area, measured last frame (it doesn't depend on
        // the step area's height).
        let chrome_id = Id::new("onboarding_chrome");
        let chrome = ctx
            .data(|d| d.get_temp::<f32>(chrome_id))
            .unwrap_or(CARD_CHROME_GUESS);
        let fits = ctx.content_rect().height() - 2.0 * SCREEN_GAP - chrome;
        let step_height = STEP_HEIGHT.min(fits).max(80.0).floor();
        // Clicking outside or Escape doesn't dismiss setup; "Skip setup" does.
        Modal::new(Id::new("onboarding"))
            .frame(super::dialogs::dialog_frame(p).inner_margin(CARD_MARGIN))
            .show(ctx, |ui| {
                ui.set_width(WIDTH);
                let top = ui.cursor().top();
                progress_dots(ui, p, index, count);
                ui.add_space(14.0);
                // Every step gets the same area (scrolling if a language or a large interface
                // size needs more), so the card never resizes and the buttons never move.
                let (area, _) =
                    ui.allocate_exact_size(vec2(ui.available_width(), step_height), Sense::hover());
                let mut step_ui = ui.new_child(
                    egui::UiBuilder::new()
                        .max_rect(area)
                        .layout(egui::Layout::top_down(egui::Align::Min)),
                );
                // A little room at the sides for outlines drawn outside a tile.
                let clip = area.expand2(vec2(4.0, 0.0)).intersect(ui.clip_rect());
                step_ui.set_clip_rect(clip);
                egui::ScrollArea::vertical()
                    .id_salt(("onboarding_step", index))
                    .max_height(step_height)
                    .auto_shrink([false, false])
                    .show(&mut step_ui, |ui| {
                        ui.set_min_height(step_height);
                        widgets::lift_controls(ui, p);
                        ui.multiply_opacity(t);
                        ui.add_space((1.0 - t) * STEP_SLIDE);
                        match step {
                            Step::Welcome => self.welcome_step(ui, now),
                            Step::Look => self.look_step(ui),
                            Step::Behavior => self.behavior_step(ui),
                            Step::Account => self.account_step(ui),
                            Step::Import => self.import_step(ui),
                            Step::Client => more_options = self.client_step(ui),
                            Step::Heard => more_options = self.heard_step(ui),
                        }
                    });
                ui.add_space(18.0);
                crate::widgets::row(ui, |ui| {
                    if step == Step::Welcome {
                        if ui.link(t!("play.skip_setup")).clicked() {
                            finish = true;
                        }
                    } else if crate::widgets::button(ui, p, None, t!("play.back"), false).clicked()
                    {
                        go = Some(-1);
                    }
                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        let last = index + 1 == count;
                        let (label, icon) = match step {
                            Step::Welcome => (t!("play.get_started"), Icon::Play),
                            Step::Import => (t!("settings.import"), Icon::Import),
                            _ if last => (t!("play.start_playing"), Icon::Check),
                            Step::Account if self.accounts.active().is_none() => {
                                (t!("play.skip_for_now"), Icon::Play)
                            }
                            _ => (t!("play.next"), Icon::Play),
                        };
                        if widgets::button(ui, p, Some(icon), label, true).clicked() {
                            import = step == Step::Import;
                            if last {
                                finish = true;
                            } else {
                                go = Some(1);
                            }
                        }
                        if step == Step::Import
                            && widgets::button(ui, p, None, t!("common.skip"), false).clicked()
                        {
                            go = Some(1);
                        }
                    });
                });
                let frame = 2.0 * (CARD_MARGIN + 1.0);
                let measured = ui.min_rect().bottom() - top - step_height + frame;
                if (measured - chrome).abs() > 0.5 {
                    ui.ctx().data_mut(|d| d.insert_temp(chrome_id, measured));
                    ui.ctx().request_repaint();
                }
            });
        if more_options {
            self.finish_onboarding(now);
            self.set_tab(Tab::Settings, now);
        } else if finish {
            self.finish_onboarding(now);
        } else if let Some(delta) = go
            && let Some(o) = &mut self.onboarding
        {
            if step == Step::Import {
                o.import_after_setup = import;
            }
            let next = index.saturating_add_signed(delta);
            if let Some(s) = steps.nth(next) {
                o.step = s;
                o.changed_at = now;
            }
        }
    }

    fn welcome_step(&mut self, ui: &mut egui::Ui, now: f64) {
        let p = self.palette();
        ui.vertical_centered(|ui| {
            ui.add_space(18.0);
            let (rect, _) = ui.allocate_exact_size(vec2(120.0, 120.0), Sense::hover());
            let glow =
                Color32::from_rgba_unmultiplied(p.accent.r(), p.accent.g(), p.accent.b(), 28);
            ui.painter().circle_filled(rect.center(), 58.0, glow);
            brand_mark(
                ui.ctx(),
                ui.painter(),
                rect.center(),
                50.0,
                (now * 0.15) as f32,
            );
            ui.ctx().request_repaint();
            ui.add_space(14.0);
            ui.label(
                RichText::new(t!("play.welcome_to_arctic"))
                    .size(28.0)
                    .strong()
                    .color(p.text),
            );
            ui.add_space(4.0);
            ui.label(
                RichText::new(t!("play.a_fast_lightweight_minecraft_launcher_lets")).color(p.muted),
            );
        });
        // A nearly full drive: say so before anything downloads, and offer another folder.
        let Some(free) = self.onboarding.as_ref().and_then(|o| o.low_disk) else {
            return;
        };
        ui.add_space(24.0);
        ui.vertical_centered(|ui| {
            ui.label(
                RichText::new(tf!(
                    "play.only_gb_free_on_this_drive",
                    value = format!("{:.1}", free as f64 / (1024.0 * 1024.0 * 1024.0))
                ))
                .color(p.warn),
            );
            ui.add_space(2.0);
            if ui.link(t!("play.pick_another_folder")).clicked() {
                self.tasks.storage_pick(self.dirs.root().to_path_buf());
            }
        });
    }

    fn look_step(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        heading(
            ui,
            p,
            t!("play.pick_a_look"),
            t!("play.you_can_change_this_any_time_in_settings"),
        );
        ui.add_space(12.0);
        ui.horizontal(|ui| {
            ui.spacing_mut().item_spacing.x = 12.0;
            for (mode, name) in THEMES {
                if theme_tile(ui, p, mode, t!(name), self.settings.theme == mode) {
                    self.settings.theme = mode;
                }
            }
        });
        ui.add_space(12.0);
        // A little tighter than in Settings so the row fits the card.
        ui.scope(|ui| {
            ui.spacing_mut().item_spacing.x = 4.0;
            ui.spacing_mut().button_padding.x = 5.0;
            crate::zoom::size_row(ui, &mut self.settings.interface_size);
        });
        ui.add_space(4.0);
        ui.checkbox(
            &mut self.settings.animations,
            t!("play.animated_background"),
        )
        .on_hover_text(t!("play.aurora_snowfall_and_shooting_stars_pauses"));
        ui.checkbox(
            &mut self.settings.intro,
            t!("play.intro_animation_on_start"),
        );
    }

    fn behavior_step(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        heading(
            ui,
            p,
            t!("play.how_arctic_behaves"),
            t!("play.you_can_change_these_any_time_in_settings"),
        );
        ui.add_space(12.0);
        ui.label(RichText::new(t!("play.when_the_game_starts")).color(p.text));
        ui.add_space(4.0);
        let choices = [
            (
                GameStartAction::KeepOpen,
                Icon::Play,
                t!("play.keep_the_launcher_open"),
                t!("play.handy_for_logs_and_switching_instances"),
            ),
            (
                GameStartAction::Minimize,
                Icon::Layers,
                t!("play.minimize_it"),
                t!("play.out_of_the_way_while_you_play_it_comes_back"),
            ),
        ];
        for (action, icon, title, desc) in choices {
            if option_tile(
                ui,
                p,
                icon,
                title,
                desc,
                true,
                self.settings.on_game_start == action,
            ) {
                self.settings.on_game_start = action;
            }
            ui.add_space(6.0);
        }
        ui.add_space(6.0);
        // The tray is easy to miss, so it gets a choice with a plain explanation (not just a checkbox).
        if cfg!(any(windows, target_os = "linux")) {
            ui.add_space(6.0);
            ui.label(RichText::new(t!("play.when_you_close_the_window")).color(p.text));
            ui.add_space(4.0);
            let tray_choices = [
                (
                    true,
                    Icon::Layers,
                    t!("play.keep_arctic_in_the_system_tray"),
                    t!("play.it_hides_next_to_the_clock_look_behind_the"),
                ),
                (
                    false,
                    Icon::Close,
                    t!("play.quit_the_launcher"),
                    t!("play.closing_the_window_closes_arctic_completely"),
                ),
            ];
            for (tray, icon, title, desc) in tray_choices {
                if option_tile(ui, p, icon, title, desc, true, self.settings.tray == tray) {
                    self.settings.tray = tray;
                }
                ui.add_space(6.0);
            }
            ui.add_space(6.0);
        }
        ui.checkbox(
            &mut self.settings.start_maximized,
            t!("play.start_the_launcher_maximized"),
        );
        if let Some(o) = &mut self.onboarding {
            ui.checkbox(
                &mut o.desktop_shortcut,
                t!("play.add_a_shortcut_on_the_desktop"),
            );
        }
    }

    fn account_step(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        heading(
            ui,
            p,
            t!("play.add_your_account"),
            t!("accounts.onboarding_pick"),
        );
        ui.add_space(12.0);
        if let Some(account) = self.accounts.active() {
            let name = account.username.clone();
            ui.horizontal(|ui| {
                crate::art::icons::draw(
                    ui.painter(),
                    Icon::Check,
                    Rect::from_min_size(ui.cursor().min, vec2(20.0, 20.0)),
                    p.accent,
                );
                ui.add_space(26.0);
                ui.label(
                    RichText::new(tf!("play.signed_in_as", name = name))
                        .size(16.0)
                        .color(p.text),
                );
            });
            ui.add_space(8.0);
            if ui.link(t!("play.add_another_account")).clicked() {
                self.add_account = AddAccount::Choose;
            }
            return;
        }
        if option_tile(
            ui,
            p,
            Icon::Star,
            t!("accounts.arctic_account"),
            t!("accounts.arctic_account_tile"),
            true,
            false,
        ) {
            self.arctic.error = None;
            self.add_account = AddAccount::Arctic(crate::ui::ArcticStep::Create);
        }
        ui.add_space(6.0);
        let note = if self.msa_configured {
            t!("play.opens_your_browser_or_gives_you_a_code_to")
        } else {
            t!("play.microsoft_sign_in_isnt_available_in_this_2")
        };
        if option_tile(
            ui,
            p,
            Icon::External,
            "Microsoft",
            note,
            self.msa_configured,
            false,
        ) {
            self.start_login(true);
        }
        if self.msa_configured {
            ui.add_space(4.0);
            ui.label(
                RichText::new(t!("play.sign_in_with_the_microsoft_account_that_owns"))
                    .small()
                    .color(p.muted),
            );
        }
        #[cfg(feature = "offline-accounts")]
        {
            ui.add_space(6.0);
            if option_tile(
                ui,
                p,
                Icon::User,
                t!("accounts.play_as_a_guest"),
                t!("accounts.guest_tile"),
                true,
                false,
            ) {
                self.add_account = AddAccount::Offline {
                    name: String::new(),
                };
            }
        }
        ui.add_space(8.0);
        ui.label(
            RichText::new(t!("accounts.sign_ins_stay_here"))
                .small()
                .color(p.muted),
        );
    }

    fn import_step(&self, ui: &mut egui::Ui) {
        let p = self.palette();
        heading(
            ui,
            p,
            t!("play.bring_my_stuff_over"),
            t!("play.import_after_setup"),
        );
        ui.add_space(12.0);
        if let Some(offer) = self
            .onboarding
            .as_ref()
            .and_then(|o| o.import_offer.as_ref())
        {
            for name in &offer.names {
                ui.label(RichText::new(*name).strong().color(p.text));
            }
        }
    }

    /// Returns true when "More options" was clicked (only shown when this is the last step).
    fn client_step(&mut self, ui: &mut egui::Ui) -> bool {
        let p = self.palette();
        heading(
            ui,
            p,
            t!("play.how_the_game_looks"),
            t!("play.the_arctic_client_restyles_minecrafts_menus"),
        );
        ui.add_space(12.0);
        // The Arctic instance always has the client; this is the launcher-wide switch
        // (Settings → Arctic Client has the same one).
        let mut client = self.settings.play_with_client;
        if ui
            .checkbox(&mut client, t!("play.play_with_the_arctic_client"))
            .changed()
        {
            self.settings.play_with_client = client;
        }
        ui.add_space(10.0);
        // Rows sized from the room the step has, so they never widen the card.
        let row_width = ui.available_width();
        ui.add_enabled_ui(client, |ui| {
            let tile_width = ((row_width - TILE_GAP * (ClientStyle::ALL.len() as f32 - 1.0))
                / ClientStyle::ALL.len() as f32)
                .floor();
            super::client_style::picker(ui, p, &mut self.settings, tile_width);
            ui.add_space(TILE_GAP);
            ui.horizontal(|ui| {
                ui.spacing_mut().item_spacing.x = TILE_GAP;
                let width = ((row_width - TILE_GAP) / 2.0).floor();
                let fancy = self.settings.client_fancy;
                let mut pick = None;
                if font_card(ui, p, t!("play.pixel"), false, !fancy, width) {
                    pick = Some(false);
                }
                if font_card(ui, p, t!("skins.fancy"), true, fancy, width) {
                    pick = Some(true);
                }
                if let Some(on) = pick
                    && on != self.settings.client_fancy
                {
                    self.settings.client_fancy = on;
                    self.settings.client_style_set = arctic_core::auth::now_secs();
                }
            });
        });
        ui.add_space(12.0);
        let mut performance = self.instance.performance;
        if ui
            .checkbox(&mut performance, t!("play.boost_fps_with_performance_mods"))
            .changed()
        {
            let id = self.instance.id.clone();
            self.update_instance(&id, |i| i.performance = performance);
        }
        hint(ui, p, t!("play.adds_sodium_lithium_and_friends_to_vanilla"));
        // Setup run again skips the question step, so this one ends it.
        let mut more_options = false;
        if self.settings.heard_asked {
            ui.add_space(16.0);
            more_options = self.finish_options(ui);
        }
        // Last, in the space left at the bottom, so turning the client off moves nothing.
        if !client {
            ui.add_space(10.0);
            ui.label(
                RichText::new(t!("play.pure_vanilla_no_cosmetics_or_capes_no_2"))
                    .small()
                    .color(p.warn),
            );
        }
        more_options
    }

    /// Returns true when "More options" was clicked (finish setup and open Settings).
    fn heard_step(&mut self, ui: &mut egui::Ui) -> bool {
        let p = self.palette();
        heading(
            ui,
            p,
            t!("play.how_did_you_hear_about_arctic"),
            t!("play.optional_only_your_answer_is_sent_no_name"),
        );
        ui.add_space(12.0);
        let Some(o) = &mut self.onboarding else {
            return false;
        };
        ui.horizontal_wrapped(|ui| {
            ui.spacing_mut().item_spacing = vec2(8.0, 8.0);
            for (i, (_, label)) in HEARD.iter().enumerate() {
                let on = o.heard == Some(i);
                if crate::widgets::choice_button(ui, on, t!(label)).clicked() {
                    o.heard = if on { None } else { Some(i) };
                }
            }
        });
        if o.heard.is_some_and(|i| HEARD[i].0 == "other") {
            ui.add_space(10.0);
            ui.add(
                egui::TextEdit::singleline(&mut o.heard_other)
                    .hint_text(t!("play.where"))
                    .char_limit(HEARD_OTHER_MAX)
                    .desired_width(260.0),
            );
        }
        ui.add_space(12.0);
        ui.label(
            RichText::new(t!("play.not_sure_or_would_rather_not_say_just_press"))
                .small()
                .color(p.muted),
        );
        ui.add_space(16.0);
        self.finish_options(ui)
    }

    /// The last step's extras: Discord status, the Discord invite and "More options" (returns
    /// true when that was clicked).
    fn finish_options(&mut self, ui: &mut egui::Ui) -> bool {
        let p = self.palette();
        ui.checkbox(
            &mut self.settings.discord_presence,
            t!("play.show_what_youre_playing_on_discord"),
        );
        let presence_on = self.settings.discord_presence;
        ui.add_enabled_ui(presence_on, |ui| {
            ui.indent("discord_show_server_setup", |ui| {
                ui.checkbox(
                    &mut self.settings.discord_show_server,
                    t!("play.show_server_in_discord_status"),
                )
                .on_hover_text(t!(crate::discord::SHOW_SERVER_TIP))
                .on_disabled_hover_text(t!("play.turn_on_discord_status_first"));
            });
        });
        ui.add_space(10.0);
        ui.horizontal_wrapped(|ui| {
            ui.label(
                RichText::new(t!("play.need_help_or_want_to_hear_about_updates"))
                    .small()
                    .color(p.muted),
            );
            ui.hyperlink_to(
                RichText::new(t!("play.join_our_discord")).small(),
                crate::ui::about::DISCORD,
            );
        });
        ui.add_space(6.0);
        ui.link(RichText::new(t!("play.more_options")).small())
            .clicked()
    }

    fn finish_onboarding(&mut self, now: f64) {
        let onboarding = self.onboarding.take();
        // Skipping setup from the first screen makes no shortcut.
        let desktop_shortcut = onboarding
            .as_ref()
            .is_some_and(|o| o.desktop_shortcut && o.step != Step::Welcome);
        // The question was on screen if setup got to its last step.
        if let Some(o) = &onboarding
            && o.step == Step::Heard
        {
            self.settings.heard_asked = true;
            if let Some(i) = o.heard {
                self.tasks
                    .send_heard(HEARD[i].0, o.heard_other.trim().to_owned());
            }
        }
        self.settings.onboarded = true;
        self.settings.tray_asked = true;
        self.persist_settings();
        if desktop_shortcut && let Err(e) = crate::desktop_shortcut::create() {
            self.toasts
                .push(Kind::Error, t!("play.couldnt_make_the_desktop_shortcut"), e);
        }
        // Setup starts them on the Arctic instance.
        self.settings.last_instance = None;
        self.set_tab(Tab::Play, now);
        if let Some(o) = onboarding
            && o.import_after_setup
            && let Some(offer) = o.import_offer
        {
            self.open_migrate_with_scan(Some(offer.scan));
        }
    }
}

/// A muted line under a switch, lined up with its label.
fn hint(ui: &mut egui::Ui, p: &Palette, text: &str) {
    ui.horizontal(|ui| {
        ui.add_space(HINT_INDENT);
        ui.add(egui::Label::new(RichText::new(text).small().color(p.muted)).wrap());
    });
}

fn heading(ui: &mut egui::Ui, p: &Palette, title: &str, subtitle: &str) {
    ui.label(RichText::new(title).size(24.0).strong().color(p.text));
    if !subtitle.is_empty() {
        ui.label(RichText::new(subtitle).color(p.muted));
    }
}

fn progress_dots(ui: &mut egui::Ui, p: &Palette, current: usize, n: usize) {
    let (rect, _) = ui.allocate_exact_size(vec2(ui.available_width(), 8.0), Sense::hover());
    let gap = 6.0;
    let w = (rect.width() - gap * (n - 1) as f32) / n as f32;
    for i in 0..n {
        let x = rect.left() + i as f32 * (w + gap);
        let bar = Rect::from_min_size(Pos2::new(x, rect.top() + 2.0), vec2(w, 4.0));
        let color = if i <= current {
            p.accent
        } else {
            p.surface_hover
        };
        ui.painter().rect_filled(bar, CornerRadius::same(2), color);
    }
}

/// Miniature of a theme's sky and mountains. Returns true when clicked.
fn theme_tile(ui: &mut egui::Ui, p: &Palette, mode: ThemeMode, name: &str, selected: bool) -> bool {
    let size = vec2(
        (WIDTH - 12.0 * (THEMES.len() as f32 - 1.0)) / THEMES.len() as f32,
        118.0,
    );
    let (rect, response) = ui.allocate_exact_size(size, Sense::click());
    let hover = ui
        .ctx()
        .animate_bool(response.id.with("h"), response.hovered());
    let target = theme::palette(mode);
    let scene = &target.scene;
    let sky = Rect::from_min_max(rect.min, Pos2::new(rect.right(), rect.bottom() - 28.0));
    let painter = ui.painter().with_clip_rect(rect);
    let mut mesh = egui::Mesh::default();
    let top = scene.sky[0];
    let bottom = scene.sky[2];
    mesh.colored_vertex(sky.left_top(), top);
    mesh.colored_vertex(sky.right_top(), top);
    mesh.colored_vertex(sky.right_bottom(), bottom);
    mesh.colored_vertex(sky.left_bottom(), bottom);
    mesh.add_triangle(0, 1, 2);
    mesh.add_triangle(0, 2, 3);
    painter.add(egui::Shape::mesh(mesh));
    let base = sky.bottom();
    for (i, (ridge, _)) in scene.mountains.iter().enumerate() {
        let w = sky.width();
        let peak = sky.left() + w * (0.25 + 0.3 * i as f32);
        let h = sky.height() * (0.55 - 0.12 * i as f32);
        painter.add(egui::Shape::convex_polygon(
            vec![
                Pos2::new(peak - w * 0.42, base),
                Pos2::new(peak, base - h),
                Pos2::new(peak + w * 0.42, base),
            ],
            *ridge,
            Stroke::NONE,
        ));
    }
    let label = Rect::from_min_max(Pos2::new(rect.left(), sky.bottom()), rect.max);
    painter.rect_filled(
        label,
        CornerRadius::ZERO,
        lerp_color(p.surface, p.surface_hover, hover),
    );
    painter.text(
        label.center(),
        Align2::CENTER_CENTER,
        name,
        FontId::proportional(14.0),
        p.text,
    );
    let stroke = if selected {
        Stroke::new(2.0, p.accent)
    } else {
        Stroke::new(1.0, lerp_color(p.card_stroke, p.accent, hover))
    };
    painter.rect_stroke(rect, CornerRadius::ZERO, stroke, StrokeKind::Inside);
    response
        .on_hover_cursor(egui::CursorIcon::PointingHand)
        .clicked()
}

/// One of the two font choices: its name and a sample line, in Minecraft's pixel lettering or the
/// smooth Fancy font. Fixed size; hover and selection only change colors. Returns true when clicked.
fn font_card(
    ui: &mut egui::Ui,
    p: &Palette,
    name: &str,
    smooth: bool,
    selected: bool,
    width: f32,
) -> bool {
    let (rect, response) = ui.allocate_exact_size(vec2(width, FONT_CARD_HEIGHT), Sense::click());
    let hover = ui
        .ctx()
        .animate_bool(response.id.with("h"), response.hovered());
    let sel = ui.ctx().animate_bool(response.id.with("s"), selected);
    let painter = ui.painter();
    painter.rect_filled(
        rect,
        CornerRadius::same(10),
        lerp_color(p.surface, p.surface_hover, hover),
    );
    painter.rect_stroke(
        rect,
        CornerRadius::same(10),
        Stroke::new(
            1.0 + 1.5 * sel,
            lerp_color(p.card_stroke, p.accent, sel.max(hover * 0.5)),
        ),
        StrokeKind::Inside,
    );
    let text_color = ui.visuals().text_color();
    painter.text(
        Pos2::new(rect.left() + 12.0, rect.top() + 14.0),
        Align2::LEFT_CENTER,
        name,
        FontId::proportional(12.5),
        p.muted,
    );
    if selected {
        let check = Rect::from_center_size(
            Pos2::new(rect.right() - 14.0, rect.top() + 14.0),
            vec2(12.0, 12.0),
        );
        crate::art::icons::draw(painter, Icon::Check, check, p.accent);
    }
    let sample_center = Pos2::new(rect.center().x, rect.bottom() - 22.0);
    if smooth {
        painter.text(
            sample_center,
            Align2::CENTER_CENTER,
            FONT_SAMPLE,
            FontId::proportional(19.0),
            text_color,
        );
    } else {
        pixel_text(painter, sample_center, FONT_SAMPLE, 2.5, text_color);
    }
    let response = response.on_hover_cursor(egui::CursorIcon::PointingHand);
    let response = if smooth {
        response.on_hover_text(t!("skins.smooth_font_and_rounded_smooth_shapes"))
    } else {
        response
    };
    response.clicked()
}

/// The line both font cards show (the brand name reads the same in every language).
const FONT_SAMPLE: &str = "Arctic Client"; // i18n-ignore

/// Blocky 7-row glyphs for the letters in `FONT_SAMPLE` (`#` is a lit pixel).
fn pixel_glyph(c: char) -> &'static [&'static str; 7] {
    match c {
        'A' => &[
            ".###.", "#...#", "#...#", "#####", "#...#", "#...#", "#...#",
        ],
        'C' => &[
            ".###.", "#...#", "#....", "#....", "#....", "#...#", ".###.",
        ],
        'c' => &[
            ".....", ".....", ".###.", "#...#", "#....", "#...#", ".###.",
        ],
        'e' => &[
            ".....", ".....", ".###.", "#...#", "#####", "#....", ".####",
        ],
        'i' => &["#", ".", "#", "#", "#", "#", "#"],
        'l' => &["#.", "#.", "#.", "#.", "#.", "#.", ".#"],
        'n' => &[
            ".....", ".....", "####.", "#...#", "#...#", "#...#", "#...#",
        ],
        'r' => &[
            ".....", ".....", "#.##.", "##..#", "#....", "#....", "#....",
        ],
        't' => &[".#..", ".#..", "####", ".#..", ".#..", ".#..", "..##"],
        _ => &["...", "...", "...", "...", "...", "...", "..."],
    }
}

/// `text` in square pixels of `px` points, centred on `center`, with the game's drop shadow.
fn pixel_text(painter: &egui::Painter, center: Pos2, text: &str, px: f32, color: Color32) {
    let columns: usize = text.chars().map(|c| pixel_glyph(c)[0].len() + 1).sum();
    let width = (columns.saturating_sub(1)) as f32 * px;
    let origin = Pos2::new(
        (center.x - width / 2.0).round(),
        (center.y - 3.5 * px).round(),
    );
    let shadow = Color32::from_black_alpha(90);
    for (offset, fill) in [(px, shadow), (0.0, color)] {
        let mut x = origin.x + offset;
        for c in text.chars() {
            let glyph = pixel_glyph(c);
            for (row, bits) in glyph.iter().enumerate() {
                for (col, bit) in bits.chars().enumerate() {
                    if bit == '#' {
                        let min =
                            Pos2::new(x + col as f32 * px, origin.y + offset + row as f32 * px);
                        painter.rect_filled(
                            Rect::from_min_size(min, vec2(px, px)),
                            CornerRadius::ZERO,
                            fill,
                        );
                    }
                }
            }
            x += (glyph[0].len() + 1) as f32 * px;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use arctic_core::migrate::{FoundClient, Launcher};
    use arctic_core::sharing::{ClientPart, Part};

    #[test]
    fn offer_requires_importable_data_and_lists_each_client_once() {
        let mut scan = Scan::default();
        scan.seen.push((Launcher::Official, String::new()));
        assert!(ImportOffer::from_scan(scan.clone()).is_none());

        let client = FoundClient {
            launcher: Launcher::Lunar,
            profile: String::new(),
            settings: ClientPart {
                part: Part::Hud,
                values: Default::default(),
            },
            unsure: Vec::new(),
            notes: Vec::new(),
        };
        scan.clients = vec![client.clone(), client];
        let offer = ImportOffer::from_scan(scan).unwrap();
        assert_eq!(offer.names, [Launcher::Lunar.name()]);
    }

    #[test]
    fn import_is_optional_between_account_and_client() {
        use Step::*;
        assert!(Step::visible(false, false).eq([Welcome, Look, Behavior, Account, Client, Heard]));
        assert!(Step::visible(true, false).eq(Step::ALL));
        assert!(Step::visible(true, true).eq([Welcome, Look, Behavior, Account, Import, Client]));
    }

    #[test]
    fn late_scan_cannot_add_a_step_on_the_way_back() {
        let (send, pending) = mpsc::channel();
        let mut setup = Onboarding {
            pending_scan: Some(pending),
            import_offer: None,
            import_after_setup: false,
            step: Step::Account,
            heard: None,
            heard_other: String::new(),
            desktop_shortcut: true,
            changed_at: 0.0,
            low_disk: None,
        };
        setup.poll_import();
        assert!(setup.import_offer.is_none());
        setup.step = Step::Client;
        setup.poll_import();
        assert!(
            send.send(ImportOffer {
                scan: Scan::default(),
                names: vec![Launcher::Prism.name()],
            })
            .is_err()
        );
        setup.step = Step::Account;
        setup.poll_import();
        assert!(setup.import_offer.is_none());
    }
}
