use std::time::{Duration, Instant};

use arctic_core::arctic_account::AccountInfo;
use arctic_core::auth::Account;
use eframe::egui::{self, RichText};

use crate::app::{AddAccount, ArcticApp};
use crate::ui::ArcticStep;
use crate::{t, widgets};

const TIMEOUT: Duration = Duration::from_secs(25);

/// Identifies an in-flight request so a late reply cannot replace the result of a retry.
#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) struct Request(Instant, u64);

impl Request {
    pub(crate) fn start() -> Self {
        // The counter keeps two requests started within one clock tick distinct (Windows' clock is coarse).
        static NEXT: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
        Self(
            Instant::now(),
            NEXT.fetch_add(1, std::sync::atomic::Ordering::Relaxed),
        )
    }

    pub(crate) fn expired(self) -> bool {
        self.expired_at(Instant::now())
    }

    pub(crate) fn deadline(self) -> Instant {
        self.0 + TIMEOUT
    }

    pub(crate) fn expired_at(self, now: Instant) -> bool {
        now.saturating_duration_since(self.0) >= TIMEOUT
    }
}

/// A player identity in the current launcher profile and Arctic login.
#[derive(Clone, PartialEq, Eq, Hash)]
pub(crate) struct PlayerSession {
    pub(crate) account_id: String,
    arctic_id: Option<String>,
    revision: u64,
}

#[derive(Clone, PartialEq, Eq, Hash)]
pub(crate) enum LookOwner {
    Player(PlayerSession, u64),
    Shared(u64, u64),
}

pub(super) fn look_configuration_changed(previous: &AccountInfo, current: &AccountInfo) -> bool {
    fn identities(info: &AccountInfo) -> std::collections::BTreeSet<(&str, &str)> {
        info.identities
            .iter()
            .map(|identity| (identity.id.as_str(), identity.kind.as_str()))
            .collect()
    }
    previous.id != current.id
        || previous.shared_look != current.shared_look
        || identities(previous) != identities(current)
}

impl PlayerSession {
    pub(crate) fn new(account: &Account, revision: u64) -> Self {
        Self {
            account_id: account.id.clone(),
            arctic_id: account.arctic.clone(),
            revision,
        }
    }

    pub(crate) fn look_owner(&self, info: Option<&AccountInfo>, look_revision: u64) -> LookOwner {
        if info.is_some_and(|info| {
            info.shared_look
                && self.arctic_id.as_ref().is_some_and(|id| {
                    info.identities
                        .iter()
                        .any(|identity| &identity.id == id && identity.kind != "microsoft")
                })
        }) {
            LookOwner::Shared(self.revision, look_revision)
        } else {
            LookOwner::Player(self.clone(), look_revision)
        }
    }
}

impl crate::tasks::Tasks {
    pub(crate) fn is_current_player_session(&self, session: &PlayerSession) -> bool {
        self.arctic_generation.is_current() && session.revision == self.arctic_generation.revision()
    }

    pub(crate) fn player_session(&self, account: &Account) -> PlayerSession {
        PlayerSession::new(account, self.arctic_generation.revision())
    }

    pub(crate) fn look_owner(
        &self,
        player: &PlayerSession,
        info: Option<&AccountInfo>,
    ) -> LookOwner {
        player.look_owner(info, self.look_generation.revision())
    }

    pub(crate) fn is_current_look_owner(&self, owner: &LookOwner) -> bool {
        self.look_generation.is_current()
            && match owner {
                LookOwner::Player(player, look_revision) => {
                    self.is_current_player_session(player)
                        && *look_revision == self.look_generation.revision()
                }
                LookOwner::Shared(revision, look_revision) => {
                    self.arctic_generation.is_current()
                        && *revision == self.arctic_generation.revision()
                        && *look_revision == self.look_generation.revision()
                }
            }
    }
}

impl ArcticApp {
    pub(crate) fn active_player_session(&self) -> Option<PlayerSession> {
        self.accounts
            .active()
            .filter(|a| a.on_arctic())
            .map(|a| self.tasks.player_session(a))
    }
}

#[derive(Debug, PartialEq, Eq)]
pub(super) enum Access {
    Guest,
    Loading,
    Failed,
    Ready,
}

impl Access {
    pub(super) fn status(eligible: bool, requested: bool, failed: bool, ready: bool) -> Self {
        if !eligible {
            Self::Guest
        } else if requested && !ready {
            Self::Loading
        } else if failed {
            Self::Failed
        } else {
            Self::Ready
        }
    }
}

impl ArcticApp {
    pub(super) fn open_arctic_auth(&mut self, step: ArcticStep) {
        if !self.arctic.busy {
            self.arctic.clear_form();
            self.add_account = AddAccount::Arctic(step);
        }
    }

    /// Returns true when the player asks the calling page to retry its request.
    pub(super) fn arctic_access_notice(
        &mut self,
        ui: &mut egui::Ui,
        state: Access,
        message: &str,
    ) -> bool {
        let p = self.palette();
        match state {
            Access::Guest => {
                ui.label(RichText::new(message).color(p.muted));
                widgets::row(ui, |ui| {
                    if self.arctic.info.is_some() {
                        if ui
                            .add_enabled_ui(!self.arctic_name_change_busy(), |ui| {
                                widgets::button(ui, p, None, t!("play.switch_account"), true)
                            })
                            .inner
                            .clicked()
                        {
                            self.arctic_sign_out(true);
                        }
                    } else {
                        if widgets::button(ui, p, None, t!("accounts.sign_in"), true).clicked() {
                            self.open_arctic_auth(ArcticStep::SignIn);
                        }
                        if widgets::button(ui, p, None, t!("accounts.create_account"), false)
                            .clicked()
                        {
                            self.open_arctic_auth(ArcticStep::Create);
                        }
                    }
                });
            }
            Access::Loading => {
                ui.horizontal(|ui| {
                    ui.spinner();
                    ui.label(RichText::new(message).color(p.muted));
                });
            }
            Access::Failed => {
                let retry = ui
                    .horizontal_wrapped(|ui| {
                        ui.label(RichText::new(message).color(p.error));
                        widgets::button(ui, p, None, t!("common.retry"), false).clicked()
                    })
                    .inner;
                // The player asked: the background sign-in cool-down must not answer for the server.
                if retry && let Some(account) = self.accounts.active() {
                    arctic_core::cosmetics::retry_sign_in_now(
                        &arctic_core::cosmetics::base_url(),
                        account,
                    );
                }
                return retry;
            }
            Access::Ready => {}
        }
        false
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn guests_never_show_a_sign_in_spinner() {
        assert_eq!(Access::status(false, true, false, false), Access::Guest);
    }

    #[test]
    fn failed_requests_stop_loading_and_can_be_retried() {
        assert_eq!(Access::status(true, false, true, false), Access::Failed);
        assert_eq!(Access::status(true, true, true, false), Access::Loading);
    }

    #[test]
    fn stalled_requests_expire_at_twenty_five_seconds() {
        let start = Instant::now();
        let request = Request(start, 0);
        assert!(!request.expired_at(start + TIMEOUT - Duration::from_millis(1)));
        assert!(request.expired_at(start + TIMEOUT));
    }
}
