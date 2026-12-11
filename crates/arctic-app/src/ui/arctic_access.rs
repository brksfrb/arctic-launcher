use std::time::{Duration, Instant};

use arctic_core::auth::Account;
use eframe::egui::{self, RichText};

use crate::app::{AddAccount, ArcticApp, Tab};
use crate::ui::ArcticStep;
use crate::{t, widgets};

const TIMEOUT: Duration = Duration::from_secs(25);

/// Identifies an in-flight request so a late reply cannot replace the result of a retry.
#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) struct Request(Instant);

impl Request {
    pub(crate) fn start() -> Self {
        Self(Instant::now())
    }

    pub(crate) fn expired(self) -> bool {
        self.expired_at(Instant::now())
    }

    pub(crate) fn deadline(self) -> Instant {
        self.0 + TIMEOUT
    }

    fn expired_at(self, now: Instant) -> bool {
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

impl crate::tasks::Tasks {
    pub(crate) fn is_current_player_session(&self, session: &PlayerSession) -> bool {
        self.arctic_generation.is_current() && session.revision == self.arctic_generation.revision()
    }

    pub(crate) fn player_session(&self, account: &Account) -> PlayerSession {
        PlayerSession {
            account_id: account.id.clone(),
            arctic_id: account.arctic.clone(),
            revision: self.arctic_generation.revision(),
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
                        if widgets::button(ui, p, None, t!("accounts.accounts"), true).clicked() {
                            self.set_tab(Tab::Accounts, ui.input(|input| input.time));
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
                return ui
                    .horizontal_wrapped(|ui| {
                        ui.label(RichText::new(message).color(p.error));
                        widgets::button(ui, p, None, t!("common.retry"), false).clicked()
                    })
                    .inner;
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
        let request = Request(start);
        assert!(!request.expired_at(start + TIMEOUT - Duration::from_millis(1)));
        assert!(request.expired_at(start + TIMEOUT));
    }
}
