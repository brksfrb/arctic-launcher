//! Modal dialogs: add account (Microsoft browser / code, offline) and
//! remove-account confirmation.

#[cfg(feature = "offline-accounts")]
use arctic_core::auth::offline;
use eframe::egui::{
    self, Align2, CornerRadius, FontId, Id, Modal, RichText, Sense, Stroke, StrokeKind, vec2,
};

use crate::app::{AddAccount, ArcticApp};
use crate::art::icons::{self, Icon};
use crate::art::lerp_color;
use crate::theme::Palette;
use crate::toasts::Kind;
use crate::widgets;
use crate::{t, tf};
const DIALOG_WIDTH: f32 = 420.0;

enum Choice {
    Arctic,
    Browser,
    Code,
    #[cfg(feature = "offline-accounts")]
    Offline,
}

impl ArcticApp {
    pub(crate) fn add_account_dialog(&mut self, ctx: &egui::Context) {
        if matches!(self.add_account, AddAccount::Closed) {
            return;
        }
        let p = self.palette();
        let modal = Modal::new(Id::new("add_account"))
            .frame(dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(DIALOG_WIDTH);
                ui.label(
                    RichText::new(t!("play.add_account"))
                        .size(22.0)
                        .strong()
                        .color(p.text),
                );
                ui.add_space(10.0);
                match &self.add_account {
                    AddAccount::Choose => self.choose_view(ui),
                    #[cfg(feature = "offline-accounts")]
                    AddAccount::Offline { .. } => self.offline_view(ui),
                    AddAccount::Microsoft { .. } => self.microsoft_view(ui),
                    AddAccount::Arctic(step) => {
                        let step = step.clone();
                        self.arctic_view(ui, step)
                    }
                    AddAccount::Failed(e) => {
                        let e = e.clone();
                        ui.label(
                            RichText::new(t!("play.sign_in_failed"))
                                .strong()
                                .color(p.error),
                        );
                        let no_profile = arctic_core::auth::microsoft::is_no_xbox_profile(&e);
                        if no_profile {
                            ui.label(
                                RichText::new(t!("play.no_xbox_profile_explain")).color(p.muted),
                            );
                            ui.add_space(4.0);
                            ui.label(
                                RichText::new(t!("play.no_xbox_profile_steps")).color(p.muted),
                            );
                        } else {
                            ui.label(RichText::new(e).color(p.muted));
                        }
                        ui.add_space(8.0);
                        ui.horizontal(|ui| {
                            if widgets::button(ui, p, None, t!("play.try_again"), true).clicked() {
                                self.add_account = AddAccount::Choose;
                            }
                            if no_profile
                                && widgets::button(ui, p, None, t!("play.open_xbox_com"), false)
                                    .clicked()
                            {
                                let _ = open::that_detached("https://www.xbox.com/");
                            }
                        });
                    }
                    AddAccount::Closed => {}
                }
            });
        if modal.should_close()
            && !(matches!(self.add_account, AddAccount::Arctic(_)) && self.arctic.busy)
        {
            if matches!(self.add_account, AddAccount::Arctic(_)) {
                self.arctic.clear_form();
            }
            self.cancel_login();
            self.add_account = AddAccount::Closed;
        }
    }

    fn choose_view(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let ms_note = if self.msa_configured {
            None
        } else {
            Some(t!("play.microsoft_sign_in_isnt_available_in_this"))
        };
        // Signed in already: the tile adds another in-game name to the account.
        let arctic = match &self.arctic.info {
            Some(info) if cfg!(feature = "offline-accounts") => Some((
                t!("accounts.add_name"),
                tf!("accounts.signed_in_to", login = info.login),
            )),
            Some(_) => None,
            None => Some((
                t!("accounts.arctic_account"),
                t!("accounts.arctic_account_tile").to_owned(),
            )),
        };
        let arctic_desc = arctic.as_ref().map(|(_, d)| d.clone()).unwrap_or_default();
        #[cfg_attr(not(feature = "offline-accounts"), allow(unused_mut))]
        let mut options = vec![
            (
                Choice::Browser,
                Icon::External,
                "Microsoft",
                t!("play.sign_in_with_your_browser_recommended"),
                ms_note,
            ),
            (
                Choice::Code,
                Icon::Copy,
                t!("play.microsoft_with_a_code"),
                t!("play.enter_a_short_code_on_any_device"),
                ms_note,
            ),
        ];
        if let Some((title, _)) = arctic
            && !self.arctic.busy
        {
            options.push((
                Choice::Arctic,
                Icon::Star,
                title,
                arctic_desc.as_str(),
                None,
            ));
        }
        #[cfg(feature = "offline-accounts")]
        if self.arctic.info.is_none() {
            options.push((
                Choice::Offline,
                Icon::User,
                t!("accounts.play_as_a_guest"),
                t!("accounts.guest_tile"),
                None,
            ));
        }
        for (choice, icon, title, desc, disabled) in options {
            if option_tile(
                ui,
                p,
                icon,
                title,
                disabled.unwrap_or(desc),
                disabled.is_none(),
                false,
            ) {
                match choice {
                    Choice::Arctic => {
                        self.arctic.error = None;
                        self.add_account = AddAccount::Arctic(if self.arctic.info.is_some() {
                            crate::ui::ArcticStep::Name
                        } else {
                            crate::ui::ArcticStep::SignIn
                        });
                    }
                    Choice::Browser => self.start_login(true),
                    Choice::Code => self.start_login(false),
                    #[cfg(feature = "offline-accounts")]
                    Choice::Offline => {
                        self.add_account = AddAccount::Offline {
                            name: String::new(),
                        }
                    }
                }
            }
            ui.add_space(6.0);
        }
    }

    #[cfg(feature = "offline-accounts")]
    fn offline_view(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let AddAccount::Offline { name } = &mut self.add_account else {
            return;
        };
        ui.label(RichText::new(t!("play.choose_a_username")).color(p.muted));
        let response = ui.add(
            widgets::text_field(name)
                .hint_text("Steve")
                .char_limit(16)
                .desired_width(f32::INFINITY),
        );
        response.request_focus();
        let valid = offline::validate_username(name.trim()).is_ok();
        let hint = if name.is_empty() || valid {
            t!("play.1_16_letters_digits_or")
        } else {
            t!("play.only_letters_digits_and_max_16")
        };
        ui.label(
            RichText::new(hint)
                .small()
                .color(if valid || name.is_empty() {
                    p.muted
                } else {
                    p.warn
                }),
        );
        ui.add_space(10.0);
        let enter = ui.input(|i| i.key_pressed(egui::Key::Enter));
        let name = name.clone();
        crate::widgets::row(ui, |ui| {
            if crate::widgets::button(ui, p, None, t!("play.back"), false).clicked() {
                self.add_account = AddAccount::Choose;
            }
            let add = ui
                .add_enabled_ui(valid, |ui| {
                    widgets::button(ui, p, Some(Icon::Plus), t!("play.add"), true)
                })
                .inner;
            if valid
                && (add.clicked() || enter)
                && let Ok(account) = offline::guest(&name)
            {
                self.add_account = AddAccount::Closed;
                self.add_guest(account);
            }
        });
    }

    #[cfg(feature = "offline-accounts")]
    pub(crate) fn add_guest(&mut self, account: arctic_core::auth::Account) {
        if self.arctic.info.is_some() {
            return;
        }
        if self.accounts.accounts.iter().any(|existing| {
            !existing.is_microsoft() && existing.uuid == account.uuid && existing.arctic.is_some()
        }) {
            self.toasts.push(
                Kind::Info,
                tf!(
                    "accounts.is_in_your_arctic_account_now",
                    name = account.username
                ),
                "",
            );
            return;
        }
        self.toasts.push(
            Kind::Success,
            tf!("play.added", username = account.username),
            t!("accounts.guest_no_cosmetics_or_friends"),
        );
        self.accounts.upsert(account);
        self.save_accounts();
    }

    fn microsoft_view(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let AddAccount::Microsoft {
            device_code,
            browser,
            ..
        } = &self.add_account
        else {
            return;
        };
        let (code, browser) = (device_code.clone(), *browser);
        match (browser, code) {
            (true, _) => waiting(ui, p, t!("play.finish_signing_in_in_your_browser")),
            (false, None) => waiting(ui, p, t!("play.getting_a_sign_in_code")),
            (false, Some(code)) => {
                ui.label(
                    RichText::new(tf!(
                        "play.go_to_and_enter",
                        verification_uri = code.verification_uri
                    ))
                    .color(p.muted),
                );
                ui.add_space(6.0);
                ui.horizontal(|ui| {
                    ui.label(
                        RichText::new(&code.user_code)
                            .size(30.0)
                            .monospace()
                            .strong()
                            .color(p.accent),
                    );
                    if widgets::icon_button(ui, p, Icon::Copy, t!("play.copy_code")).clicked() {
                        ui.ctx().copy_text(code.user_code.clone());
                        self.toasts.push(Kind::Info, t!("play.code_copied"), "");
                    }
                });
                ui.add_space(6.0);
                if widgets::button(
                    ui,
                    p,
                    Some(Icon::External),
                    t!("play.open_sign_in_page"),
                    true,
                )
                .clicked()
                {
                    ui.ctx()
                        .open_url(egui::OpenUrl::new_tab(&code.verification_uri));
                }
                ui.add_space(4.0);
                waiting(ui, p, t!("play.waiting_for_you_to_finish"));
            }
        }
        ui.add_space(8.0);
        if crate::widgets::button(ui, p, None, t!("play.cancel"), false).clicked() {
            self.cancel_login();
        }
    }

    pub(crate) fn remove_account_dialog(&mut self, ctx: &egui::Context) {
        let Some(id) = self.remove_confirm.clone() else {
            return;
        };
        let Some(account) = self.accounts.accounts.iter().find(|a| a.id == id).cloned() else {
            self.remove_confirm = None;
            return;
        };
        if !self.arctic_can_remove(&account) {
            self.remove_confirm = None;
            return;
        }
        let p = self.palette();
        let modal = Modal::new(Id::new("remove_account"))
            .frame(dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(360.0);
                ui.label(
                    RichText::new(tf!("play.remove", username = account.username))
                        .size(20.0)
                        .strong(),
                );
                // A name inside the Arctic account is removed from the account, not just this PC.
                let note = if let Some(identity) = &account.arctic {
                    self.arctic_removal_note(identity)
                } else {
                    t!("play.you_can_add_it_again_at_any_time")
                };
                ui.label(RichText::new(note).color(p.muted));
                ui.add_space(12.0);
                crate::widgets::row(ui, |ui| {
                    if crate::widgets::button(ui, p, None, t!("play.cancel"), false).clicked() {
                        self.remove_confirm = None;
                    }
                    let ready = account.arctic.is_none() || !self.arctic_name_change_busy();
                    if ui
                        .add_enabled_ui(ready, |ui| {
                            widgets::button(ui, p, Some(Icon::Trash), t!("play.remove_2"), true)
                        })
                        .inner
                        .clicked()
                    {
                        self.remove_confirm = None;
                        if let Some(identity) = account.arctic.clone() {
                            self.arctic_remove_identity(identity);
                        } else {
                            self.accounts.remove(&id);
                            self.save_accounts();
                            self.toasts.push(
                                Kind::Info,
                                tf!("play.removed", username = account.username),
                                "",
                            );
                        }
                    }
                });
            });
        if modal.should_close() {
            self.remove_confirm = None;
        }
    }

    /// "Uninstall Arctic Launcher?": removes shortcuts, app registration, binary, and optionally data.
    pub(crate) fn uninstall_dialog(&mut self, ctx: &egui::Context) {
        let Some(mut delete_data) = self.uninstall_confirm else {
            return;
        };
        let p = self.palette();
        let mut close = false;
        let mut proceed = false;
        let data_dir = self.dirs.root().display().to_string();
        let modal = Modal::new(Id::new("uninstall_launcher"))
            .frame(dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(420.0);
                ui.label(
                    RichText::new(t!("settings.uninstall_arctic_launcher"))
                        .size(20.0)
                        .strong(),
                );
                ui.add_space(4.0);
                ui.label(
                    RichText::new(t!("settings.uninstall_description"))
                        .color(p.muted),
                );
                ui.add_space(10.0);
                ui.checkbox(&mut delete_data, t!("settings.also_delete_launcher_data"));
                ui.label(
                    RichText::new(&data_dir)
                        .small()
                        .color(p.muted),
                );
                ui.add_space(14.0);
                crate::widgets::row(ui, |ui| {
                    if crate::widgets::button(ui, p, None, t!("common.cancel"), false).clicked() {
                        close = true;
                    }
                    if widgets::button(ui, p, None, t!("settings.uninstall"), true).clicked() {
                        proceed = true;
                    }
                });
            });
        if proceed {
            match crate::uninstall::execute(self.dirs.root(), delete_data) {
                Ok(()) => {
                    self.uninstall_confirm = None;
                    ctx.send_viewport_cmd(egui::ViewportCommand::Close);
                    std::process::exit(0);
                }
                Err(e) => {
                    self.uninstall_confirm = None;
                    self.toasts.push(
                        crate::toasts::Kind::Error,
                        t!("settings.uninstall_failed"),
                        e,
                    );
                }
            }
        } else if close || modal.should_close() {
            self.uninstall_confirm = None;
        } else {
            self.uninstall_confirm = Some(delete_data);
        }
    }

    /// "Turn off performance mods?": asked before the switch goes off.
    pub(crate) fn performance_off_dialog(&mut self, ctx: &egui::Context) {
        let Some(id) = self.performance_off_confirm.clone() else {
            return;
        };
        let p = self.palette();
        let modal = Modal::new(Id::new("performance_off"))
            .frame(dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(380.0);
                ui.label(
                    RichText::new(t!("play.turn_off_performance_mods"))
                        .size(20.0)
                        .strong(),
                );
                ui.label(
                    RichText::new(t!("play.sodium_lithium_and_the_rest_are_removed_from"))
                        .color(p.muted),
                );
                ui.add_space(12.0);
                crate::widgets::row(ui, |ui| {
                    if crate::widgets::button(ui, p, None, t!("play.keep_them"), false).clicked() {
                        self.performance_off_confirm = None;
                    }
                    if widgets::button(ui, p, None, t!("play.turn_off"), true).clicked() {
                        self.update_instance(&id, |i| i.performance = false);
                        self.performance_off_confirm = None;
                    }
                });
            });
        if modal.should_close() {
            self.performance_off_confirm = None;
        }
    }

    /// "Let the game switch to <account>?": the game asked for an account it was not launched with.
    pub(crate) fn game_switch_dialog(&mut self, ctx: &egui::Context) {
        let Some((serial, name)) = self.bridge.switch_question() else {
            return;
        };
        let p = self.palette();
        let mut remember = None;
        let modal = Modal::new(Id::new("game_switch"))
            .frame(dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(380.0);
                ui.label(
                    RichText::new(tf!("play.let_the_game_play_as", name = name))
                        .size(20.0)
                        .strong(),
                );
                ui.label(
                    RichText::new(t!("play.the_running_game_asked_for_this_accounts"))
                        .color(p.muted),
                );
                ui.add_space(12.0);
                crate::widgets::row(ui, |ui| {
                    if crate::widgets::button(ui, p, None, "No", false).clicked() {
                        self.bridge.answer_switch(serial, false, false);
                    }
                    if crate::widgets::button(ui, p, None, t!("play.yes_always"), false).clicked() {
                        remember = self.bridge.answer_switch(serial, true, true);
                    }
                    if widgets::button(ui, p, None, t!("play.yes_this_time"), true).clicked() {
                        self.bridge.answer_switch(serial, true, false);
                    }
                });
            });
        if let Some(id) = remember {
            self.accounts.allow_game_switch(&id);
            self.save_accounts();
        }
        if modal.should_close() {
            self.bridge.answer_switch(serial, false, false);
        }
        // Answered while a game runs: the launcher goes back out of the way.
        if self.bridge.switch_question().is_none() && self.minimized_for_game {
            ctx.send_viewport_cmd(egui::ViewportCommand::Minimized(true));
        }
    }

    /// "Turn off the Arctic Client?": asked before it goes off in an instance.
    pub(crate) fn client_off_dialog(&mut self, ctx: &egui::Context) {
        let Some(id) = self.client_off_confirm.clone() else {
            return;
        };
        let vanilla = self
            .instance_mut(&id)
            .is_none_or(|i| i.loader.kind().is_none());
        let (title, about) = if vanilla {
            (
                t!("play.turn_off_the_arctic_client"),
                t!("play.the_game_runs_without_arctics_menus_hud"),
            )
        } else {
            (
                t!("play.turn_off_the_arctic_mod"),
                t!("play.you_wont_see_other_players_arctic_looks"),
            )
        };
        let p = self.palette();
        let modal = Modal::new(Id::new("client_off"))
            .frame(dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(380.0);
                ui.label(RichText::new(title).size(20.0).strong());
                ui.label(RichText::new(about).color(p.muted));
                ui.add_space(12.0);
                crate::widgets::row(ui, |ui| {
                    if crate::widgets::button(ui, p, None, t!("play.keep_it"), false).clicked() {
                        self.client_off_confirm = None;
                    }
                    if widgets::button(ui, p, None, t!("play.turn_off"), true).clicked() {
                        self.update_instance(&id, |i| i.arctic_mod = false);
                        self.client_off_confirm = None;
                    }
                });
            });
        if modal.should_close() {
            self.client_off_confirm = None;
        }
    }
}

pub(super) fn dialog_frame(p: &Palette) -> egui::Frame {
    egui::Frame::new()
        .fill(crate::theme::dialog_fill(p))
        .stroke(Stroke::new(1.0, p.card_stroke))
        .corner_radius(CornerRadius::same(16))
        .inner_margin(22.0)
}

/// Large clickable option; returns true when clicked.
pub(super) fn option_tile(
    ui: &mut egui::Ui,
    p: &Palette,
    icon: Icon,
    title: &str,
    desc: &str,
    enabled: bool,
    selected: bool,
) -> bool {
    let sense = if enabled {
        Sense::click()
    } else {
        Sense::hover()
    };
    let (rect, response) = ui.allocate_exact_size(vec2(ui.available_width(), 64.0), sense);
    let hover = ui
        .ctx()
        .animate_bool(response.id.with("h"), enabled && response.hovered());
    let painter = ui.painter();
    painter.rect_filled(
        rect,
        CornerRadius::same(12),
        lerp_color(p.bg, p.surface_hover, 0.4 + 0.6 * hover),
    );
    painter.rect_stroke(
        rect,
        CornerRadius::same(12),
        if selected {
            Stroke::new(2.0, p.accent)
        } else {
            Stroke::new(1.0, lerp_color(p.card_stroke, p.accent, hover))
        },
        StrokeKind::Inside,
    );
    let fg = if enabled { p.text } else { p.muted };
    let icon_rect =
        egui::Rect::from_center_size(rect.left_center() + vec2(28.0, 0.0), vec2(20.0, 20.0));
    icons::draw(
        painter,
        icon,
        icon_rect,
        if enabled { p.accent } else { p.muted },
    );
    painter.text(
        rect.left_center() + vec2(54.0, -10.0),
        Align2::LEFT_CENTER,
        title,
        FontId::proportional(15.5),
        fg,
    );
    // Long descriptions are cut to fit, never drawn past the tile.
    crate::widgets::text_elided(
        painter,
        rect.left_center() + vec2(54.0, 11.0),
        desc,
        FontId::proportional(12.5),
        p.muted,
        rect.width() - 54.0 - 14.0,
    );
    enabled
        && response
            .on_hover_cursor(egui::CursorIcon::PointingHand)
            .clicked()
}

fn waiting(ui: &mut egui::Ui, p: &Palette, text: &str) {
    ui.horizontal(|ui| {
        ui.spinner();
        ui.label(RichText::new(text).color(p.muted));
    });
}
