//! Friends: your Arctic profile (accounts linked into one person, and what
//! friends may see), friend requests, invites and the friend list with
//! who's online and where, a Join button and invites.

use std::collections::{HashMap, HashSet};
use std::time::{Duration, Instant};

use arctic_core::friends::{Friend, InviteTo, Overview, Profile, Settings};
use arctic_core::launch::QuickPlay;
use eframe::egui::{self, Color32, RichText, vec2};

use crate::app::ArcticApp;
use crate::art::icons::Icon;
use crate::friend_tasks::{FriendAction, FriendsView};
use crate::tasks::Outcome;
use crate::theme;
use crate::toasts::{Kind, ToastAction};
use crate::ui::arctic_access::{Access, Request};
use crate::widgets;
use crate::{t, tf};
/// Seconds between refreshes while the page is open, and otherwise (for
/// invites and "the launcher is open").
const REFRESH_OPEN: f64 = 20.0;
const REFRESH_AWAY: f64 = 90.0;
const REFRESH_BACKOFF: [f64; 4] = [5.0, 15.0, 30.0, REFRESH_AWAY];
const DOT: f32 = 5.0;
const INVITE_FEEDBACK: Duration = Duration::from_secs(10);

#[cfg(test)]
mod refresh_backoff_tests {
    use super::*;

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
}

#[derive(Default)]
pub struct FriendsUi {
    view: Option<Outcome<FriendsView>>,
    /// Account the view is for.
    account: Option<(String, Option<String>)>,
    generation: Option<arctic_core::arctic_account::Generation>,
    add_name: String,
    busy: bool,
    loading: Option<Request>,
    refreshed_at: Option<f64>,
    refresh_failures: usize,
    retry_at: Option<f64>,
    /// Invites already announced with a toast.
    seen_invites: HashSet<String>,
    invites: InviteFlow,
    settings_open: bool,
    name_edit: String,
    /// Where the player's own game went (for "Invite to my server").
    pub(crate) my_server: Option<String>,
    /// A recovery code just made (shown until the page is left).
    #[cfg(feature = "offline-accounts")]
    recovery_code: Option<String>,
    restore_code: String,
}

/// Per-friend progress, scoped to the current account and invite destination.
#[derive(Debug, Clone, PartialEq, Eq)]
enum InviteProgress {
    Starting,
    Sending(InviteTo),
    Sent(InviteTo, Instant),
}

#[derive(Default)]
struct InviteFlow(HashMap<String, InviteProgress>);

#[derive(Debug, PartialEq, Eq)]
enum InviteStep {
    StartSharing,
    Send(InviteTo),
}

impl InviteFlow {
    fn begin(&mut self, friend: &Friend, target: Option<InviteTo>) -> Option<InviteStep> {
        if !friend.online || !friend.takes_invites || self.0.contains_key(&friend.id) {
            return None;
        }
        let (progress, step) = match target {
            Some(to) => (InviteProgress::Sending(to.clone()), InviteStep::Send(to)),
            None => (InviteProgress::Starting, InviteStep::StartSharing),
        };
        self.0.insert(friend.id.clone(), progress);
        Some(step)
    }

    /// A code becoming ready releases each queued invite once. A stopped or failed
    /// share drops the queue so retrying cannot send an old invite later.
    fn advance(
        &mut self,
        target: Option<InviteTo>,
        starting: bool,
    ) -> (Vec<(String, InviteTo)>, bool) {
        let mut send = Vec::new();
        let mut failed = false;
        self.0.retain(|id, progress| match progress {
            InviteProgress::Starting => {
                if let Some(to @ InviteTo::Together(_)) = &target {
                    send.push((id.clone(), to.clone()));
                    *progress = InviteProgress::Sending(to.clone());
                    true
                } else {
                    failed |= !starting;
                    starting
                }
            }
            InviteProgress::Sending(_) => true,
            InviteProgress::Sent(to, sent) => {
                target.as_ref() == Some(to) && sent.elapsed() < INVITE_FEEDBACK
            }
        });
        (send, failed)
    }

    fn complete(
        &mut self,
        friend: &str,
        to: &InviteTo,
        result: &Outcome<String>,
    ) -> Option<&'static str> {
        if self.0.get(friend) == Some(&InviteProgress::Sending(to.clone())) {
            if result.is_ok() {
                self.0.insert(
                    friend.to_owned(),
                    InviteProgress::Sent(to.clone(), Instant::now()),
                );
            } else {
                self.0.remove(friend);
                return Some(t!("social.invite_send_failed"));
            }
        }
        None
    }

    fn button(&self, friend: &Friend) -> Option<(&'static str, bool, Option<String>)> {
        if !friend.online {
            return None;
        }
        let progress = self.0.get(&friend.id);
        let label = match progress {
            Some(InviteProgress::Starting) => t!("social.starting"),
            Some(InviteProgress::Sending(_)) => t!("social.sending_invite"),
            Some(InviteProgress::Sent(_, _)) => t!("social.invited"),
            None => t!("social.invite"),
        };
        let hint =
            (!friend.takes_invites).then(|| tf!("social.invites_turned_off", name = friend.name));
        Some((label, friend.takes_invites && progress.is_none(), hint))
    }
}

impl FriendsUi {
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
            f.invites = InviteFlow::default();
        }
        self.advance_friend_invites();
        let f = &mut self.friends;
        if f.loading.is_some_and(Request::expired) {
            f.finish_refresh(now, Err(t!("accounts.request_timed_out").to_owned()));
        }
        if f.refresh_due(now, page_open) {
            self.refresh_friends(now, account);
        }
    }

    fn refresh_friends(&mut self, now: f64, account: arctic_core::auth::Account) {
        let request = Request::start();
        self.friends.loading = Some(request);
        self.friends.refreshed_at = Some(now);
        self.tasks.friends_refresh(account, Some(request));
    }

    fn friend_act(&mut self, action: FriendAction) {
        if let FriendAction::Dismiss(id) = &action
            && let Some(Ok((_, overview))) = &mut self.friends.view
        {
            overview.invites.retain(|invite| &invite.id != id);
        }
        if let Some(account) = self.accounts.active().cloned() {
            self.friends.busy = true;
            self.tasks.friends_action(account, action);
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
        self.chat_panel(ui);
        self.chat_viewer(&ui.ctx().clone());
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
                let can_add = !self.friends.add_name.trim().is_empty() && !self.friends.busy;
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
                if (add || (enter && can_add)) && !self.friends.busy {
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
                if self.friends.busy || self.friends.loading.is_some() {
                    ui.spinner();
                }
            });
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
                ui.add_space(8.0);
                ui.label(RichText::new(t!("social.discord")).small().color(p.muted));
                match &profile.discord {
                    Some(name) => {
                        crate::widgets::row(ui, |ui| {
                            ui.label(
                                RichText::new(tf!("social.linked_to", name = name)).color(p.text),
                            );
                            if widgets::button(ui, p, None, t!("social.unlink"), false)
                                .on_hover_text(t!(
                                    "social.this_profile_can_no_longer_be_restored_with"
                                ))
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
                        if widgets::button(
                            ui,
                            p,
                            Some(Icon::Plus),
                            t!("social.link_discord"),
                            false,
                        )
                        .clicked()
                        {
                            self.friend_act(FriendAction::DiscordLink);
                        }
                    }
                }
                ui.add_space(8.0);
                ui.label(
                    RichText::new(t!("social.accounts_on_this_profile"))
                        .small()
                        .color(p.muted),
                );
                let linked: HashSet<&str> =
                    profile.accounts.iter().map(|a| a.uuid.as_str()).collect();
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
                // Offline accounts live on this PC: a recovery code moves
                // them (and this profile) to another one.
                #[cfg(feature = "offline-accounts")]
                let offline = profile
                    .accounts
                    .iter()
                    .any(|a| a.uuid.as_bytes().get(12) != Some(&b'4'));
                #[cfg(feature = "offline-accounts")]
                if offline {
                    ui.add_space(8.0);
                    self.recovery_section(ui, profile);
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
            let ready = !self.friends.restore_code.trim().is_empty() && !self.friends.busy;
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
            .add_enabled_ui(!self.friends.busy, |ui| {
                widgets::button(ui, p, None, t!("social.restore_with_discord"), false)
            })
            .inner
            .clicked()
        {
            self.friend_act(FriendAction::DiscordRecover);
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
                into: into.clone(),
                other: added.id.clone(),
            }),
        );
    }

    pub(crate) fn link_accounts(&mut self, into: &str, other: &str) {
        let find = |id: &str| self.accounts.accounts.iter().find(|a| a.id == id).cloned();
        if let (Some(into), Some(other)) = (find(into), find(other)) {
            self.friends.busy = true;
            self.tasks.friends_action(into, FriendAction::Link(other));
        }
    }

    #[cfg(feature = "offline-accounts")]
    pub(crate) fn on_recovery_code(&mut self, result: Outcome<String>) {
        self.friends.busy = false;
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
                        self.join_friend_invite(
                            &invite.kind,
                            &invite.target,
                            Some(&invite.from.name),
                        );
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
                let chat = if f.unread > 0 {
                    tf!("social.chat", unread = f.unread)
                } else {
                    t!("social.chat_2").to_owned()
                };
                if widgets::button(ui, p, None, &chat, f.unread > 0).clicked() {
                    self.open_chat(f.id.clone(), f.name.clone());
                }
                if let Some((label, enabled, hint)) = self.friends.invites.button(f) {
                    let tip = hint.unwrap_or_else(|| match &invite_to {
                        Some(InviteTo::Server(s)) => tf!("social.invite_to", s = s),
                        _ => t!("social.invite_to_your_shared_world").to_owned(),
                    });
                    if ui
                        .add_enabled_ui(enabled, |ui| widgets::button(ui, p, None, label, false))
                        .inner
                        .on_disabled_hover_text(&tip)
                        .on_hover_text(&tip)
                        .clicked()
                    {
                        self.invite_friend(f);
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

    fn invite_friend(&mut self, friend: &Friend) {
        let target = self.invite_target();
        match self.friends.invites.begin(friend, target) {
            Some(InviteStep::Send(to)) => self.send_friend_invite(friend.id.clone(), to),
            Some(InviteStep::StartSharing) => {
                if self.together.session != super::together::Session::Starting {
                    self.start_hosting();
                }
                self.advance_friend_invites();
            }
            None => {}
        }
    }

    fn send_friend_invite(&self, friend: String, to: InviteTo) {
        if let Some(account) = self.accounts.active().cloned() {
            self.tasks
                .friends_action(account, FriendAction::Invite(friend, to));
        }
    }

    fn advance_friend_invites(&mut self) {
        let target = self.invite_target();
        let starting = self.together.session == super::together::Session::Starting;
        let (send, failed) = self.friends.invites.advance(target, starting);
        for (friend, to) in send {
            self.send_friend_invite(friend, to);
        }
        if failed {
            self.together.invite_sharing_failed();
            self.toasts.push(
                Kind::Error,
                t!("social.invite_not_sent"),
                t!("social.sharing_failed"),
            );
        }
    }

    pub(crate) fn on_friend_invited(
        &mut self,
        account: String,
        friend: String,
        to: InviteTo,
        result: Outcome<String>,
    ) {
        if self.accounts.active().map(|a| &a.id) != Some(&account) {
            return;
        }
        if let Some(error) = self.friends.invites.complete(&friend, &to, &result) {
            self.toasts
                .push(Kind::Error, t!("social.invite_not_sent"), error);
        }
    }

    pub(crate) fn join_friend_invite(&mut self, kind: &str, target: &str, friend: Option<&str>) {
        match kind {
            "together" => {
                self.together.code_input = target.to_owned();
                self.together.join_friend = friend.map(str::to_owned);
                self.start_joining();
            }
            "server" => self.launch_into(QuickPlay::Server(target.to_owned())),
            _ => {}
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

    pub(crate) fn on_friends(
        &mut self,
        request: Option<Request>,
        result: Outcome<FriendsView>,
        now: f64,
    ) {
        if self.friends.loading != request || request.is_some_and(Request::expired) {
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
                    tf!("social.invite_destination", what = what),
                    Some(ToastAction::OpenFriends),
                );
            }
        }
        self.friends.finish_refresh(now, result);
    }

    pub(crate) fn on_friend_done(&mut self, result: Outcome<String>) {
        self.friends.busy = false;
        match result {
            Ok(msg) if msg.is_empty() => {}
            Ok(msg) => self.toasts.push(Kind::Success, msg, ""),
            Err(e) => self.toasts.push(Kind::Error, t!("social.friends"), e),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn friend(online: bool, takes_invites: bool) -> Friend {
        Friend {
            id: "friend".into(),
            name: "Alex".into(),
            accounts: vec![],
            online,
            in_game: false,
            server: None,
            takes_invites,
            verified: false,
            unread: 0,
        }
    }

    #[test]
    fn invite_button_online_privacy_and_offline() {
        let mut flow = InviteFlow::default();
        assert_eq!(
            flow.button(&friend(true, true)),
            Some((t!("social.invite"), true, None))
        );
        assert_eq!(
            flow.button(&friend(true, false)),
            Some((
                t!("social.invite"),
                false,
                Some(tf!("social.invites_turned_off", name = "Alex"))
            ))
        );
        assert!(flow.button(&friend(false, true)).is_none());
        assert!(flow.begin(&friend(false, true), None).is_none());
        assert!(flow.begin(&friend(true, false), None).is_none());
    }

    #[test]
    fn already_sharing_or_on_server_sends_without_starting() {
        for target in [
            InviteTo::Together("code".into()),
            InviteTo::Server("example.org".into()),
        ] {
            let mut flow = InviteFlow::default();
            let f = friend(true, true);
            assert_eq!(
                flow.begin(&f, Some(target.clone())),
                Some(InviteStep::Send(target.clone()))
            );
            assert_eq!(flow.button(&f).unwrap().0, t!("social.sending_invite"));
            assert!(!flow.button(&f).unwrap().1);
            assert!(flow.begin(&f, Some(target.clone())).is_none());
            flow.complete(&f.id, &target, &Ok(String::new()));
            assert_eq!(flow.button(&f).unwrap().0, t!("social.invited"));
            assert!(!flow.button(&f).unwrap().1);
            flow.advance(None, false);
            assert!(flow.button(&f).unwrap().1);
        }
    }

    #[test]
    fn sent_feedback_expires_so_a_friend_can_be_invited_again() {
        let mut flow = InviteFlow::default();
        let f = friend(true, true);
        let to = InviteTo::Server("example.org".into());
        flow.0.insert(
            f.id.clone(),
            InviteProgress::Sent(to.clone(), Instant::now() - INVITE_FEEDBACK),
        );
        flow.advance(Some(to.clone()), false);
        assert_eq!(flow.begin(&f, Some(to.clone())), Some(InviteStep::Send(to)));
    }

    #[test]
    fn one_click_starts_then_sends_once_when_code_is_ready() {
        let mut flow = InviteFlow::default();
        let f = friend(true, true);
        assert_eq!(flow.begin(&f, None), Some(InviteStep::StartSharing));
        assert_eq!(flow.button(&f).unwrap().0, t!("social.starting"));
        assert!(!flow.button(&f).unwrap().1);
        assert!(flow.begin(&f, None).is_none());
        assert_eq!(flow.advance(None, true), (vec![], false));
        assert_eq!(
            flow.advance(Some(InviteTo::Server("new.example.org".into())), true),
            (vec![], false)
        );
        let to = InviteTo::Together("ready-code".into());
        assert_eq!(
            flow.advance(Some(to.clone()), false),
            (vec![(f.id.clone(), to.clone())], false)
        );
        assert_eq!(flow.advance(Some(to.clone()), false), (vec![], false));
        flow.complete(&f.id, &to, &Ok(String::new()));
        assert_eq!(flow.button(&f).unwrap().0, t!("social.invited"));
    }

    #[test]
    fn failed_start_and_failed_send_allow_retry_without_late_invites() {
        let mut flow = InviteFlow::default();
        let f = friend(true, true);
        flow.begin(&f, None);
        assert_eq!(flow.advance(None, false), (vec![], true));
        let to = InviteTo::Together("late-code".into());
        assert_eq!(flow.advance(Some(to.clone()), false), (vec![], false));
        assert!(flow.button(&f).unwrap().1);
        flow.begin(&f, Some(to.clone()));
        flow.complete(
            &f.id,
            &InviteTo::Together("old-code".into()),
            &Ok(String::new()),
        );
        assert_eq!(flow.button(&f).unwrap().0, t!("social.sending_invite"));
        let error = flow.complete(&f.id, &to, &Err("http 403: invites_disabled".into()));
        assert_eq!(error, Some(t!("social.invite_send_failed")));
        assert!(!error.unwrap().contains("403"));
        assert!(flow.button(&f).unwrap().1);
    }
}
