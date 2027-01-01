//! Friends: your Arctic profile (accounts linked into one person, and what
//! friends may see), friend requests, invites and the friend list with
//! who's online and where, a Join button and invites.

use std::collections::HashSet;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};

use arctic_core::friends::{Friend, InviteTo, Overview, Profile, Settings};
use arctic_core::launch::QuickPlay;
use eframe::egui::{self, Color32, RichText, vec2};

use crate::app::ArcticApp;
use crate::art::icons::Icon;
use crate::friend_tasks::{DiscordAction, DiscordLoginEvent, FriendAction, FriendsView};
use crate::tasks::Outcome;
use crate::theme;
use crate::toasts::{Kind, ToastAction, Toasts};
use crate::ui::arctic_access::{Access, PlayerSession, Request};
use crate::widgets;
use crate::{t, tf};
/// Seconds between refreshes while the page is open, and otherwise (for
/// invites and "the launcher is open").
const REFRESH_OPEN: f64 = 20.0;
const REFRESH_AWAY: f64 = 90.0;
const REFRESH_BACKOFF: [f64; 4] = [5.0, 15.0, 30.0, REFRESH_AWAY];
const DOT: f32 = 5.0;

fn show_friend_result(toasts: &mut Toasts, result: Outcome<String>) {
    match result {
        Ok(msg) if msg.is_empty() => {}
        Ok(msg) => toasts.push(Kind::Success, msg, ""),
        Err(e) => toasts.push(Kind::Error, t!("social.friends"), e),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn discord_login_shows_the_link_before_and_after_the_browser_result() {
        let url = "https://example.com/discord?state=example%2Bvalue&mode=link";
        let palette = theme::palette(arctic_core::settings::ThemeMode::Default);
        for (browser_open_failed, login_result) in [
            (false, Ok(String::from("Linked"))),
            (true, Err(String::from("Login failed"))),
        ] {
            let ctx = egui::Context::default();
            let mut friends = FriendsUi::default();
            let mut toasts = Toasts::default();
            let attempt = friends.start_discord_login("account");
            assert!(friends.busy());

            friends.on_discord_login(
                &ctx,
                &mut toasts,
                &attempt,
                DiscordLoginEvent::LinkReady(url.into()),
            );
            assert!(friends.busy());

            for (time, shows_browser_error) in [
                (0.0, None),
                (0.5, Some(false)),
                (1.0, None),
                (1.5, Some(browser_open_failed)),
            ] {
                let input = egui::RawInput {
                    time: Some(time),
                    ..Default::default()
                };
                let output = ctx.run_ui(input, |ui| {
                    friends.show_discord_login(ui, palette);
                    toasts.show(ui.ctx(), palette);
                });
                if let Some(shows_browser_error) = shows_browser_error {
                    let shows = |label| {
                        output.shapes.iter().any(|shape| {
                            matches!(&shape.shape, egui::Shape::Text(text) if text.galley.text() == label)
                        })
                    };
                    assert!(shows(url));
                    assert!(shows(t!("social.copy")));
                    assert!(shows(t!("social.cancel")));
                    assert_eq!(
                        shows(t!("social.could_not_open_your_browser")),
                        shows_browser_error,
                    );
                }
                output.drop_without_applying_deltas();
                if time == 0.5 {
                    friends.on_discord_login(
                        &ctx,
                        &mut toasts,
                        &attempt,
                        DiscordLoginEvent::BrowserOpenResult {
                            failed: browser_open_failed,
                        },
                    );
                    assert_eq!(
                        ctx.output_mut(|output| output.commands.iter().any(|command| {
                            matches!(command, egui::OutputCommand::CopyText(text) if text == url)
                        })),
                        browser_open_failed,
                    );
                }
            }

            friends.on_discord_login(
                &ctx,
                &mut toasts,
                &attempt,
                DiscordLoginEvent::Finished(login_result),
            );
            assert!(!friends.busy());
        }
    }

    #[test]
    fn cancelling_discord_login_clears_busy_and_ignores_its_late_result() {
        let ctx = egui::Context::default();
        let mut friends = FriendsUi::default();
        let mut toasts = Toasts::default();
        let first = friends.start_discord_login("account");
        let url = "https://example.com/discord";
        friends.on_discord_login(
            &ctx,
            &mut toasts,
            &first,
            DiscordLoginEvent::LinkReady(url.into()),
        );
        friends.cancel_discord_login();
        assert!(first.load(Ordering::Relaxed));
        assert!(!friends.busy());

        let retry = friends.start_discord_login("account");
        friends.on_discord_login(
            &ctx,
            &mut toasts,
            &first,
            DiscordLoginEvent::LinkReady(url.into()),
        );
        assert!(friends.discord_login.as_ref().unwrap().url.is_none());
        friends.on_discord_login(
            &ctx,
            &mut toasts,
            &first,
            DiscordLoginEvent::Finished(Ok(String::new())),
        );
        assert!(friends.busy());
        friends.on_discord_login(
            &ctx,
            &mut toasts,
            &retry,
            DiscordLoginEvent::LinkReady(url.into()),
        );
        assert!(friends.busy());
        assert_eq!(
            friends.discord_login.as_ref().unwrap().url.as_deref(),
            Some(url)
        );
    }

    #[test]
    fn discord_login_cancels_when_the_active_account_changes_or_disappears() {
        let mut friends = FriendsUi::default();
        for switched_to in [Some("other"), None] {
            let attempt = friends.start_discord_login("account");
            friends.cancel_discord_login_if_account_changed(Some("account"));
            assert!(friends.busy());
            assert!(!attempt.load(Ordering::Relaxed));

            friends.cancel_discord_login_if_account_changed(switched_to);
            assert!(!friends.busy());
            assert!(attempt.load(Ordering::Relaxed));
        }
    }

    #[test]
    fn a_failed_refresh_retries_in_the_background() {
        let mut friends = FriendsUi {
            refreshed_at: Some(0.0),
            ..Default::default()
        };
        friends.finish_refresh(1.0, Err(String::new()));
        assert!(!friends.refresh_due(5.9, false));
        assert!(friends.refresh_due(6.0, false));
        friends.loading = Some(Request::start());
        assert!(!friends.refresh_due(6.0, false));
        friends.finish_refresh(7.0, Err(String::new()));
        assert!(!friends.refresh_due(21.9, false));
        assert!(friends.refresh_due(22.0, false));
    }

    #[test]
    fn a_post_action_refresh_supersedes_a_pending_periodic_refresh() {
        let mut friends = FriendsUi::default();
        let periodic = friends.start_refresh(1.0);
        let after_action = friends.start_refresh(2.0);
        assert!(!friends.is_current_refresh(periodic));
        assert!(friends.is_current_refresh(after_action));

        friends.finish_refresh(3.0, Err(String::new()));
        assert!(!friends.is_current_refresh(periodic));
    }
}

struct DiscordLogin {
    account_id: String,
    cancel: Arc<AtomicBool>,
    url: Option<String>,
}

#[derive(Default)]
pub struct FriendsUi {
    view: Option<Outcome<FriendsView>>,
    /// Account the view is for.
    account: Option<(String, Option<String>)>,
    generation: Option<arctic_core::arctic_account::Generation>,
    add_name: String,
    action_busy: bool,
    discord_login: Option<DiscordLogin>,
    loading: Option<Request>,
    refreshed_at: Option<f64>,
    refresh_failures: usize,
    retry_at: Option<f64>,
    /// Invites already announced with a toast.
    seen_invites: HashSet<String>,
    settings_open: bool,
    name_edit: String,
    hidden_server_draft: String,
    /// Where the player's own game went (for "Invite to my server").
    pub(crate) my_server: Option<String>,
    /// A recovery code just made (shown until the page is left).
    #[cfg(feature = "offline-accounts")]
    recovery_code: Option<String>,
    restore_code: String,
}

impl FriendsUi {
    fn busy(&self) -> bool {
        self.action_busy || self.discord_login.is_some()
    }

    fn start_discord_login(&mut self, account_id: &str) -> Arc<AtomicBool> {
        let attempt = Arc::new(AtomicBool::new(false));
        self.discord_login = Some(DiscordLogin {
            account_id: account_id.to_owned(),
            cancel: attempt.clone(),
            url: None,
        });
        attempt
    }

    pub(crate) fn cancel_discord_login(&mut self) {
        if let Some(login) = self.discord_login.take() {
            login.cancel.store(true, Ordering::Relaxed);
        }
    }

    pub(crate) fn cancel_discord_login_if_account_changed(&mut self, account_id: Option<&str>) {
        if self
            .discord_login
            .as_ref()
            .is_some_and(|login| Some(login.account_id.as_str()) != account_id)
        {
            self.cancel_discord_login();
        }
    }

    pub(crate) fn on_discord_login(
        &mut self,
        ctx: &egui::Context,
        toasts: &mut Toasts,
        attempt: &Arc<AtomicBool>,
        event: DiscordLoginEvent,
    ) {
        let Some(login) = self
            .discord_login
            .as_mut()
            .filter(|login| Arc::ptr_eq(&login.cancel, attempt))
        else {
            return;
        };
        match event {
            DiscordLoginEvent::LinkReady(url) => login.url = Some(url),
            DiscordLoginEvent::BrowserOpenResult { failed } => {
                if failed {
                    let Some(url) = &login.url else {
                        return;
                    };
                    ctx.copy_text(url.clone());
                    toasts.push(
                        Kind::Error,
                        t!("social.could_not_open_your_browser"),
                        t!("social.discord_login_link_copied"),
                    );
                } else {
                    toasts.push(
                        Kind::Success,
                        t!("tasks.finish_the_discord_login_in_your_browser"),
                        "",
                    );
                }
            }
            DiscordLoginEvent::Finished(result) => {
                self.discord_login = None;
                show_friend_result(toasts, result);
            }
        }
    }

    fn show_discord_login(&mut self, ui: &mut egui::Ui, p: &theme::Palette) {
        let Some(login) = &self.discord_login else {
            return;
        };
        let cancel = widgets::row(ui, |ui| {
            ui.spinner();
            ui.label(t!("social.discord"));
            widgets::button(ui, p, None, t!("social.cancel"), false).clicked()
        });
        if cancel.inner {
            self.cancel_discord_login();
            return;
        }
        if let Some(url) = &login.url {
            ui.add(egui::Label::new(RichText::new(url).small().color(p.muted)).wrap());
            if widgets::button(ui, p, Some(Icon::Copy), t!("social.copy"), false).clicked() {
                ui.ctx().copy_text(url.clone());
            }
        }
    }

    fn start_refresh(&mut self, now: f64) -> Request {
        let request = Request::start();
        self.loading = Some(request);
        self.refreshed_at = Some(now);
        request
    }

    fn is_current_refresh(&self, request: Request) -> bool {
        self.loading == Some(request) && !request.expired()
    }

    fn finish_refresh(&mut self, now: f64, result: Outcome<FriendsView>) {
        self.loading = None;
        if result.is_err() {
            self.retry_at = Some(now + REFRESH_BACKOFF[self.refresh_failures]);
            self.refresh_failures = (self.refresh_failures + 1).min(REFRESH_BACKOFF.len() - 1);
        } else {
            self.retry_at = None;
            self.refresh_failures = 0;
        }
        self.view = Some(result);
    }

    fn refresh_due(&self, now: f64, page_open: bool) -> bool {
        let every = if page_open {
            REFRESH_OPEN
        } else {
            REFRESH_AWAY
        };
        self.loading.is_none()
            && self.retry_at.map_or_else(
                || self.refreshed_at.is_none_or(|at| now - at >= every),
                |at| now >= at,
            )
    }
}

impl ArcticApp {
    /// Keep friends fresh, even on other tabs (invites, launcher presence).
    pub(crate) fn friends_tick(&mut self, now: f64, page_open: bool) {
        // A guest has no friends profile: nothing is asked of the server.
        let Some(account) = self.accounts.active().filter(|a| a.on_arctic()).cloned() else {
            return;
        };
        let f = &mut self.friends;
        let key = (account.id.clone(), account.arctic.clone());
        if f.account.as_ref() != Some(&key)
            || f.generation
                .as_ref()
                .is_none_or(|generation| !generation.is_current())
        {
            f.account = Some(key);
            f.generation = Some(self.tasks.arctic_generation.clone());
            f.view = None;
            f.loading = None;
            f.refreshed_at = None;
            f.retry_at = None;
            f.refresh_failures = 0;
            f.seen_invites.clear();
        }
        if f.loading.is_some_and(Request::expired) {
            f.finish_refresh(now, Err(t!("accounts.request_timed_out").to_owned()));
        }
        if f.refresh_due(now, page_open) {
            self.refresh_friends(now, account);
        }
    }

    fn refresh_friends(&mut self, now: f64, account: arctic_core::auth::Account) {
        let request = self.friends.start_refresh(now);
        self.tasks.friends_refresh(account, request);
    }

    pub(crate) fn on_friends_refresh(&mut self, player: PlayerSession, now: f64) {
        if let Some(account) = self.accounts.active().filter(|a| a.on_arctic())
            && self.tasks.player_session(account) == player
            && self.tasks.is_current_player_session(&player)
        {
            self.refresh_friends(now, account.clone());
        }
    }

    fn friend_act(&mut self, action: FriendAction) {
        if let Some(account) = self.accounts.active().cloned() {
            self.friends.action_busy = true;
            self.tasks.friends_action(account, action);
        }
    }

    fn start_discord_login(&mut self, action: DiscordAction) {
        if !self.friends.busy()
            && let Some(account) = self.accounts.active().cloned()
        {
            let attempt = self.friends.start_discord_login(&account.id);
            self.tasks.discord_login(account, action, attempt);
        }
    }

    pub(crate) fn friends_card(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let Some(account) = self.accounts.active().filter(|a| a.on_arctic()).cloned() else {
            theme::card(p).show(ui, |ui| {
                ui.set_width(ui.available_width());
                self.arctic_access_notice(ui, Access::Guest, t!("accounts.guests_have_no_friends"));
            });
            return;
        };
        // First on the page, on its own: it used to sit in the header of the list, where some
        // people never saw it.
        self.add_friend_card(ui);
        ui.add_space(12.0);
        theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            self.friends.show_discord_login(ui, p);
            let state = Access::status(
                true,
                self.friends.loading.is_some(),
                matches!(&self.friends.view, Some(Err(_))),
                matches!(&self.friends.view, Some(Ok(_))),
            );
            let view = match &self.friends.view {
                None if state == Access::Loading => {
                    self.arctic_access_notice(ui, state, t!("social.loading_friends"));
                    return;
                }
                None => return,
                Some(Err(e)) => {
                    let e = e.clone();
                    let message = tf!("social.friends_couldnt_be_loaded", e = e);
                    if ui
                        .add_enabled_ui(self.friends.loading.is_none(), |ui| {
                            self.arctic_access_notice(ui, Access::Failed, &message)
                        })
                        .inner
                    {
                        self.refresh_friends(ui.input(|input| input.time), account.clone());
                    }
                    if !account.is_microsoft() && e.contains("used by another") {
                        ui.label(
                            RichText::new(t!(
                                "social.an_offline_name_is_tied_to_a_secret_key_kept"
                            ))
                            .small()
                            .color(p.muted),
                        );
                        self.restore_form(ui);
                    }
                    return;
                }
                Some(Ok(v)) => v.clone(),
            };
            let (profile, overview) = view;
            self.friends_header(ui, &profile);
            if self.friends.settings_open {
                ui.add_space(8.0);
                self.profile_settings(ui, &profile);
            }
            ui.add_space(10.0);
            self.friend_requests(ui, &overview);
            if overview.friends.is_empty() {
                ui.label(
                    RichText::new(t!("social.no_friends_yet_add_someone_by_their_friend"))
                        .small()
                        .color(p.muted),
                );
            }
            for friend in &overview.friends {
                self.friend_row(ui, friend);
            }
        });
    }

    /// "Add a friend": its own card at the top of the page, with your own code to give out.
    fn add_friend_card(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let code = match &self.friends.view {
            Some(Ok((profile, _))) if !profile.code.is_empty() => Some(profile.code.clone()),
            _ => None,
        };
        theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.label(
                RichText::new(t!("social.add_a_friend"))
                    .size(18.0)
                    .strong()
                    .color(p.text),
            );
            ui.label(
                RichText::new(t!("social.type_their_friend_code_or_their_microsoft"))
                    .color(p.muted),
            );
            ui.add_space(8.0);
            crate::widgets::row(ui, |ui| {
                let can_add = !self.friends.add_name.trim().is_empty() && !self.friends.busy();
                let field = ui.add(
                    widgets::text_field(&mut self.friends.add_name)
                        .hint_text(t!("social.friend_code_or_microsoft_name"))
                        .char_limit(16)
                        .desired_width(260.0),
                );
                let add = ui
                    .add_enabled_ui(can_add, |ui| {
                        widgets::button(ui, p, Some(Icon::Plus), t!("social.add_friend"), true)
                    })
                    .inner
                    .clicked();
                let enter = field.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
                if (add || (enter && can_add)) && !self.friends.busy() {
                    let name = std::mem::take(&mut self.friends.add_name).trim().to_owned();
                    self.friend_act(FriendAction::Request(name));
                }
                if let Some(code) = &code {
                    ui.add_space(12.0);
                    ui.label(RichText::new(t!("social.your_code")).color(p.muted));
                    ui.label(RichText::new(code).monospace().color(p.accent));
                    if widgets::icon_button(ui, p, Icon::Copy, t!("social.copy_your_friend_code"))
                        .clicked()
                    {
                        ui.ctx().copy_text(code.clone());
                        self.toasts
                            .push(Kind::Success, t!("social.friend_code_copied"), "");
                    }
                }
            });
        });
    }

    fn friends_header(&mut self, ui: &mut egui::Ui, profile: &Profile) {
        let p = self.palette();
        crate::widgets::row(ui, |ui| {
            ui.label(
                RichText::new(t!("social.friends"))
                    .size(18.0)
                    .strong()
                    .color(p.text),
            );
            ui.label(RichText::new(tf!("social.as_name", name = profile.name)).color(p.muted));
            if !profile.code.is_empty() {
                ui.label(
                    RichText::new(tf!("social.code_value", code = profile.code))
                        .monospace()
                        .color(p.accent),
                )
                .on_hover_text(t!("social.your_friend_code_give_it_to_people_so_they"));
                if widgets::icon_button(ui, p, Icon::Copy, t!("social.copy_your_friend_code"))
                    .clicked()
                {
                    ui.ctx().copy_text(profile.code.clone());
                    self.toasts
                        .push(Kind::Success, t!("social.friend_code_copied"), "");
                }
            }
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                // A labelled button: a small gear alone hid the privacy settings from most people.
                if widgets::button(ui, p, Some(Icon::Gear), t!("social.privacy_profile"), false)
                    .on_hover_text(t!("social.choose_what_friends_see_online_status_the"))
                    .clicked()
                {
                    self.friends.settings_open = !self.friends.settings_open;
                    self.friends.name_edit = profile.name.clone();
                }
                if self.friends.action_busy || self.friends.loading.is_some() {
                    ui.spinner();
                }
            });
        });
    }

    /// Discord linking, linked Minecraft accounts, and offline profile recovery — shown in the Accounts tab.
    pub(crate) fn profile_links_card(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let Some(account) = self.accounts.active().filter(|a| a.on_arctic()).cloned() else {
            return;
        };
        let profile = match &self.friends.view {
            Some(Ok((profile, _))) => Some(profile.clone()),
            _ => None,
        };
        theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.label(
                RichText::new(t!("accounts.discord_and_linked_accounts"))
                    .size(16.0)
                    .strong()
                    .color(p.text),
            );
            ui.add_space(4.0);
            self.friends.show_discord_login(ui, p);
            let Some(profile) = profile else {
                if self.friends.discord_login.is_none() {
                    if let Some(Err(e)) = &self.friends.view {
                        let message = tf!("social.friends_couldnt_be_loaded", e = e.clone());
                        if ui
                            .add_enabled_ui(self.friends.loading.is_none(), |ui| {
                                self.arctic_access_notice(ui, Access::Failed, &message)
                            })
                            .inner
                        {
                            self.refresh_friends(ui.input(|input| input.time), account.clone());
                        }
                    } else {
                        self.arctic_access_notice(
                            ui,
                            Access::Loading,
                            t!("social.loading_friends"),
                        );
                    }
                }
                return;
            };
            ui.label(RichText::new(t!("social.discord")).small().color(p.muted));
            match &profile.discord {
                Some(name) => {
                    crate::widgets::row(ui, |ui| {
                        ui.label(RichText::new(tf!("social.linked_to", name = name)).color(p.text));
                        if widgets::button(ui, p, None, t!("social.unlink"), false)
                            .on_hover_text(t!("social.this_profile_can_no_longer_be_restored_with"))
                            .clicked()
                        {
                            self.friend_act(FriendAction::DiscordUnlink);
                        }
                    });
                }
                None => {
                    ui.label(
                        RichText::new(t!("social.link_your_discord_to_get_this_profile_back"))
                            .small()
                            .color(p.muted),
                    );
                    if ui
                        .add_enabled_ui(!self.friends.busy(), |ui| {
                            widgets::button(
                                ui,
                                p,
                                Some(Icon::Plus),
                                t!("social.link_discord"),
                                false,
                            )
                        })
                        .inner
                        .clicked()
                    {
                        self.start_discord_login(DiscordAction::Link);
                    }
                }
            }
            ui.add_space(8.0);
            ui.label(
                RichText::new(t!("social.accounts_on_this_profile"))
                    .small()
                    .color(p.muted),
            );
            let linked: HashSet<&str> = profile.accounts.iter().map(|a| a.uuid.as_str()).collect();
            let mut unlink = None;
            for a in &profile.accounts {
                ui.horizontal(|ui| {
                    ui.label(RichText::new(&a.name).color(p.text));
                    if profile.accounts.len() > 1
                        && widgets::icon_button(
                            ui,
                            p,
                            Icon::Close,
                            t!("social.unlink_it_keeps_no_friends"),
                        )
                        .clicked()
                    {
                        unlink = Some(a.uuid.clone());
                    }
                });
            }
            let others: Vec<arctic_core::auth::Account> = self
                .accounts
                .accounts
                .iter()
                .filter(|a| !linked.contains(a.uuid.as_str()))
                .cloned()
                .collect();
            let mut link = None;
            for a in others {
                crate::widgets::row(ui, |ui| {
                    ui.label(RichText::new(&a.username).color(p.muted));
                    if widgets::button(
                        ui,
                        p,
                        Some(Icon::Plus),
                        t!("social.link_to_this_profile"),
                        false,
                    )
                    .on_hover_text(t!("social.its_friends_move_here_too"))
                    .clicked()
                    {
                        link = Some(a.clone());
                    }
                });
            }
            if let Some(uuid) = unlink {
                self.friend_act(FriendAction::Unlink(uuid));
            }
            if let Some(a) = link {
                self.friend_act(FriendAction::Link(a));
            }
            #[cfg(feature = "offline-accounts")]
            let offline = profile
                .accounts
                .iter()
                .any(|a| a.uuid.as_bytes().get(12) != Some(&b'4'));
            #[cfg(feature = "offline-accounts")]
            if offline {
                ui.add_space(8.0);
                self.recovery_section(ui, &profile);
            }
        });
    }

    fn profile_settings(&mut self, ui: &mut egui::Ui, profile: &Profile) {
        let p = self.palette();
        egui::Frame::new()
            .fill(p.surface)
            .corner_radius(10)
            .inner_margin(12.0)
            .show(ui, |ui| {
                ui.set_width(ui.available_width());
                crate::widgets::row(ui, |ui| {
                    ui.label(RichText::new(t!("social.shown_to_friends_as")).color(p.muted));
                    ui.add(
                        widgets::text_field(&mut self.friends.name_edit)
                            .char_limit(24)
                            .desired_width(180.0),
                    );
                    let changed = self.friends.name_edit.trim() != profile.name
                        && !self.friends.name_edit.trim().is_empty();
                    if changed && widgets::button(ui, p, None, t!("social.save"), true).clicked() {
                        let name = self.friends.name_edit.trim().to_owned();
                        self.friend_act(FriendAction::Update(Some(name), profile.settings.clone()));
                    }
                });
                ui.add_space(6.0);
                let mut s: Settings = profile.settings.clone();
                let mut changed = false;
                changed |= ui
                    .checkbox(
                        &mut s.share_online,
                        t!("social.friends_can_see_when_im_online"),
                    )
                    .changed();
                changed |= ui
                    .add_enabled(
                        s.share_online,
                        egui::Checkbox::new(
                            &mut s.share_server,
                            t!("social.and_which_server_im_playing_on"),
                        ),
                    )
                    .changed();
                changed |= ui
                    .checkbox(&mut s.allow_invites, t!("social.friends_can_invite_me"))
                    .changed();
                changed |= ui
                    .checkbox(
                        &mut s.show_accounts,
                        t!("social.show_friends_all_my_linked_accounts"),
                    )
                    .on_hover_text(t!("social.off_friends_see_only_your_profile_name_so"))
                    .changed();
                if changed {
                    self.friend_act(FriendAction::Update(None, s));
                }
                ui.add_space(10.0);
                ui.label(RichText::new("Hidden servers").strong().color(p.text));
                ui.label(
                    RichText::new(
                        "Never show these servers to friends or in Discord status (e.g. play.example.net).",
                    )
                    .small()
                    .color(p.muted),
                );
                ui.add_space(4.0);
                let mut add_now = false;
                ui.horizontal(|ui| {
                    let input = ui.add(
                        egui::TextEdit::singleline(&mut self.friends.hidden_server_draft)
                            .desired_width(220.0)
                            .hint_text("play.example.net"),
                    );
                    if input.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter)) {
                        add_now = true;
                    }
                    if widgets::button(ui, p, Some(Icon::Plus), "Hide", false).clicked() {
                        add_now = true;
                    }
                });
                if add_now {
                    let draft = std::mem::take(&mut self.friends.hidden_server_draft);
                    if self.settings.add_hidden_server(&draft) {
                        self.persist_settings();
                    }
                }
                if !self.settings.hidden_servers.is_empty() {
                    ui.add_space(4.0);
                    let mut remove_host: Option<String> = None;
                    ui.horizontal_wrapped(|ui| {
                        for host in &self.settings.hidden_servers {
                            egui::Frame::NONE
                                .fill(p.surface)
                                .corner_radius(egui::CornerRadius::same(6))
                                .inner_margin(egui::Margin::symmetric(8, 3))
                                .show(ui, |ui| {
                                    ui.horizontal(|ui| {
                                        ui.spacing_mut().item_spacing.x = 6.0;
                                        ui.label(RichText::new(host).small().color(p.text));
                                        if ui
                                            .add(
                                                egui::Button::new(
                                                    RichText::new("×").small().color(p.muted),
                                                )
                                                .frame(false),
                                            )
                                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                                            .clicked()
                                        {
                                            remove_host = Some(host.clone());
                                        }
                                    });
                                });
                        }
                    });
                    if let Some(host) = remove_host
                        && self.settings.remove_hidden_server(&host)
                    {
                        self.persist_settings();
                    }
                }
                ui.add_space(8.0);
                if widgets::button(
                    ui,
                    p,
                    Some(Icon::User),
                    t!("social.manage_profile_and_discord"),
                    false,
                )
                .clicked()
                {
                    self.tab = crate::app::Tab::Accounts;
                }
            });
    }

    #[cfg(feature = "offline-accounts")]
    fn recovery_section(&mut self, ui: &mut egui::Ui, profile: &Profile) {
        let p = self.palette();
        ui.label(
            RichText::new(t!("social.recovery_code"))
                .small()
                .color(p.muted),
        );
        match self.friends.recovery_code.clone() {
            Some(code) => {
                ui.horizontal(|ui| {
                    ui.label(RichText::new(&code).monospace().size(16.0).color(p.accent));
                    if widgets::icon_button(ui, p, Icon::Copy, t!("social.copy")).clicked() {
                        ui.ctx().copy_text(code.clone());
                    }
                });
                ui.label(
                    RichText::new(t!("social.save_it_somewhere_safe_its_shown_only_this"))
                        .small()
                        .color(p.warn),
                );
            }
            None => {
                ui.label(
                    RichText::new(if profile.has_recovery {
                        t!("social.a_recovery_code_exists_if_this_pc_ever_loses")
                    } else {
                        t!("social.offline_accounts_belong_to_this_pc_arctic")
                    })
                    .small()
                    .color(p.muted),
                );
                let label = if profile.has_recovery {
                    t!("social.make_a_new_code")
                } else {
                    t!("social.make_a_recovery_code")
                };
                if widgets::button(ui, p, None, label, false).clicked() {
                    self.friend_act(FriendAction::NewRecovery);
                }
            }
        }
    }

    /// On a new PC: bring an offline profile over with its recovery code.
    fn restore_form(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        ui.add_space(6.0);
        ui.label(RichText::new(t!("social.used_this_name_on_another_pc_enter_the")).color(p.muted));
        crate::widgets::row(ui, |ui| {
            ui.add(
                widgets::text_field(&mut self.friends.restore_code)
                    .hint_text("xxxx-xxxx-xxxx-xxxx")
                    .desired_width(200.0),
            );
            let ready = !self.friends.restore_code.trim().is_empty() && !self.friends.busy();
            if ui
                .add_enabled_ui(ready, |ui| {
                    widgets::button(ui, p, None, t!("social.restore"), true)
                })
                .inner
                .clicked()
            {
                let code = std::mem::take(&mut self.friends.restore_code);
                self.friend_act(FriendAction::Recover(code));
            }
        });
        ui.add_space(4.0);
        ui.label(RichText::new(t!("social.or_if_you_linked_your_discord")).color(p.muted));
        if ui
            .add_enabled_ui(!self.friends.busy(), |ui| {
                widgets::button(ui, p, None, t!("social.restore_with_discord"), false)
            })
            .inner
            .clicked()
        {
            self.start_discord_login(DiscordAction::Recover);
        }
    }

    /// A new account was added: offer to link it to the current profile.
    pub(crate) fn offer_profile_link(&mut self, added: &arctic_core::auth::Account) {
        let Some(Ok((profile, _))) = &self.friends.view else {
            return;
        };
        let Some((into, _)) = self.friends.account.clone() else {
            return;
        };
        if into == added.id || profile.accounts.iter().any(|a| a.uuid == added.uuid) {
            return;
        }
        self.toasts.push_with_action(
            Kind::Info,
            tf!(
                "social.link_to_your_friends_profile",
                username = added.username
            ),
            tf!(
                "social.friends_follow_you_on_too_skip_to_keep_it",
                username = added.username
            ),
            Some(ToastAction::LinkAccount {
                into,
                other: added.id.clone(),
            }),
        );
    }

    pub(crate) fn link_accounts(&mut self, into: &str, other: &str) {
        let find = |id: &str| self.accounts.accounts.iter().find(|a| a.id == id).cloned();
        if let (Some(into), Some(other)) = (find(into), find(other)) {
            self.friends.action_busy = true;
            self.tasks.friends_action(into, FriendAction::Link(other));
        }
    }

    #[cfg(feature = "offline-accounts")]
    pub(crate) fn on_recovery_code(&mut self, result: Outcome<String>) {
        self.friends.action_busy = false;
        match result {
            Ok(code) => self.friends.recovery_code = Some(code),
            Err(e) => self
                .toasts
                .push(Kind::Error, t!("social.couldnt_make_a_recovery_code"), e),
        }
    }

    fn friend_requests(&mut self, ui: &mut egui::Ui, o: &Overview) {
        let p = self.palette();
        let mut act = None;
        for invite in &o.invites {
            crate::widgets::row(ui, |ui| {
                let what = match invite.kind.as_str() {
                    "together" => t!("social.their_world").to_owned(),
                    _ => invite.target.clone(),
                };
                ui.label(
                    RichText::new(tf!(
                        "social.invited_you_to",
                        name = invite.from.name,
                        what = what
                    ))
                    .color(p.accent),
                );
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if widgets::icon_button(ui, p, Icon::Close, t!("social.dismiss")).clicked() {
                        act = Some(FriendAction::Dismiss(invite.id.clone()));
                    }
                    if widgets::button(ui, p, Some(Icon::Play), t!("social.join"), true).clicked() {
                        act = Some(FriendAction::Dismiss(invite.id.clone()));
                        match invite.kind.as_str() {
                            "together" => {
                                self.together.code_input = invite.target.clone();
                                self.start_joining();
                            }
                            _ => self.launch_into(QuickPlay::Server(invite.target.clone())),
                        }
                    }
                });
            });
        }
        for person in &o.incoming {
            crate::widgets::row(ui, |ui| {
                ui.label(
                    RichText::new(tf!("social.wants_to_be_friends", name = person.name))
                        .color(p.text),
                );
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if widgets::icon_button(ui, p, Icon::Close, t!("social.decline")).clicked() {
                        act = Some(FriendAction::Remove(person.id.clone()));
                    }
                    if widgets::button(ui, p, Some(Icon::Check), "Accept", true).clicked() {
                        act = Some(FriendAction::Accept(person.id.clone()));
                    }
                });
            });
        }
        for person in &o.outgoing {
            ui.horizontal(|ui| {
                ui.label(
                    RichText::new(tf!("social.asked", name = person.name))
                        .small()
                        .color(p.muted),
                );
                if widgets::icon_button(ui, p, Icon::Close, t!("social.cancel_request")).clicked() {
                    act = Some(FriendAction::Remove(person.id.clone()));
                }
            });
        }
        if !(o.invites.is_empty() && o.incoming.is_empty() && o.outgoing.is_empty()) {
            ui.separator();
        }
        if let Some(a) = act {
            self.friend_act(a);
        }
    }

    fn friend_row(&mut self, ui: &mut egui::Ui, f: &Friend) {
        let p = self.palette();
        let invite_to = self.invite_target();
        let mut act = None;
        crate::widgets::row(ui, |ui| {
            let color = if f.in_game {
                Color32::from_rgb(0x86, 0xEF, 0xAC)
            } else if f.online {
                p.accent
            } else {
                p.muted.gamma_multiply(0.5)
            };
            let (rect, _) =
                ui.allocate_exact_size(vec2(DOT * 2.0, DOT * 2.0), egui::Sense::hover());
            ui.painter().circle_filled(rect.center(), DOT, color);
            ui.label(RichText::new(&f.name).strong().color(p.text));
            if f.verified {
                let (rect, resp) = ui.allocate_exact_size(vec2(12.0, 12.0), egui::Sense::hover());
                crate::art::icons::draw(ui.painter(), Icon::Check, rect, p.accent);
                resp.on_hover_text(t!("social.has_a_microsoft_account"));
            }
            let status = match (&f.server, f.in_game, f.online) {
                (Some(s), _, _) => tf!("social.playing_on", s = s),
                (None, true, _) => t!("social.in_game").into(),
                (None, false, true) => "online".into(),
                _ => "offline".into(),
            };
            ui.label(RichText::new(status).small().color(p.muted));
            if !f.accounts.is_empty() {
                let names: Vec<&str> = f.accounts.iter().map(|a| a.name.as_str()).collect();
                ui.label(
                    RichText::new(format!("({})", names.join(", ")))
                        .small()
                        .color(p.muted),
                );
            }
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                if widgets::icon_button(ui, p, Icon::Trash, t!("social.remove_friend")).clicked() {
                    act = Some(FriendAction::Remove(f.id.clone()));
                }
                let unread = self.unread_for_friend(f);
                let chat = if unread > 0 {
                    tf!("social.chat", unread = unread)
                } else {
                    t!("social.chat_2").to_owned()
                };
                if widgets::button(ui, p, None, &chat, unread > 0).clicked() {
                    let now = ui.input(|i| i.time);
                    self.open_chat_tab(f.id.clone(), f.name.clone(), now);
                }
                if f.takes_invites
                    && let Some(to) = invite_to.clone()
                {
                    let tip = match &to {
                        InviteTo::Server(s) => tf!("social.invite_to", s = s),
                        InviteTo::Together(_) => {
                            t!("social.invite_to_your_shared_world").to_owned()
                        }
                    };
                    if widgets::button(ui, p, None, t!("social.invite"), false)
                        .on_hover_text(tip)
                        .clicked()
                    {
                        act = Some(FriendAction::Invite(f.id.clone(), to));
                    }
                }
                if f.online
                    && f.takes_invites
                    && widgets::button(ui, p, None, t!("social.duel"), false)
                        .on_hover_text(tf!(
                            "social.start_the_game_in_a_duel_arena_and_invite",
                            name = f.name
                        ))
                        .clicked()
                {
                    self.launch_into(QuickPlay::Duel {
                        kit: "sword".into(),
                        friend: Some((f.id.clone(), f.name.clone())),
                    });
                }
                if let Some(server) = &f.server
                    && widgets::button(ui, p, Some(Icon::Play), t!("social.join"), true)
                        .on_hover_text(tf!("social.start_and_join", server = server))
                        .clicked()
                {
                    self.launch_into(QuickPlay::Server(server.clone()));
                }
            });
        });
        if let Some(a) = act {
            self.friend_act(a);
        }
    }

    /// Where friends can be invited: the world you're sharing, or the
    /// server your running game joined.
    fn invite_target(&self) -> Option<InviteTo> {
        if let Some(code) = self.together.hosting_code() {
            return Some(InviteTo::Together(code));
        }
        let playing = self.runs.any_game();
        self.friends
            .my_server
            .clone()
            .filter(|_| playing)
            .map(InviteTo::Server)
    }

    pub(crate) fn clear_friend_unread(&mut self, friend_id: &str) {
        if let Some(Ok((_, overview))) = &mut self.friends.view
            && let Some(friend) = overview.friends.iter_mut().find(|f| f.id == friend_id)
        {
            friend.unread = 0;
        }
    }

    pub(crate) fn friends_overview(&self) -> Option<&Overview> {
        if self
            .friends
            .generation
            .as_ref()
            .is_none_or(|generation| !generation.is_current())
            || !self.accounts.active().is_some_and(|active| {
                self.friends.account.as_ref().is_some_and(|(id, arctic)| {
                    active.id == *id && active.arctic == *arctic && active.on_arctic()
                })
            })
        {
            return None;
        }
        match &self.friends.view {
            Some(Ok((_, o))) => Some(o),
            _ => None,
        }
    }

    pub(crate) fn on_friends(&mut self, request: Request, result: Outcome<FriendsView>, now: f64) {
        if !self.friends.is_current_refresh(request) {
            return;
        }
        if let Ok((profile, _)) = &result {
            // The next game start tells the Arctic Client whether to say
            // which server it's on.
            let share = profile.settings.share_online && profile.settings.share_server;
            if self.settings.share_server_with_friends != share {
                self.settings.share_server_with_friends = share;
                self.persist_settings();
            }
        }
        if result.is_ok() {
            self.on_friends_synced_chat();
        }
        if let Ok((_, overview)) = &result {
            let fresh: Vec<_> = overview
                .invites
                .iter()
                .filter(|i| !self.friends.seen_invites.contains(&i.id))
                .cloned()
                .collect();
            for invite in fresh {
                self.friends.seen_invites.insert(invite.id.clone());
                let what = match invite.kind.as_str() {
                    "together" => t!("social.their_world").to_owned(),
                    _ => invite.target.clone(),
                };
                self.toasts.push_with_action(
                    Kind::Info,
                    tf!("social.invited_you", name = invite.from.name),
                    format!("to {what}"),
                    Some(ToastAction::OpenFriends),
                );
            }
        }
        self.friends.finish_refresh(now, result);
    }

    pub(crate) fn on_friend_done(&mut self, result: Outcome<String>) {
        self.friends.action_busy = false;
        show_friend_result(&mut self.toasts, result);
    }
}
