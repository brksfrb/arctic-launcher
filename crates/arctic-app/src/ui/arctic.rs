//! The Arctic account: signing in or up (in the "Add account" dialog), the account card on the
//! Accounts tab (recovery address, two-step sign-in, names, sync), and keeping settings and the
//! instance list in sync.

use std::cell::OnceCell;
use std::time::{Duration, Instant};

use arctic_core::arctic_account::{
    self as account, AccountInfo, CloudInstance, SignIn, SyncOwner, TotpSetup,
};
use arctic_core::auth::Account;
#[cfg(feature = "offline-accounts")]
use arctic_core::auth::AccountStore;
use arctic_core::settings::Settings;
use arctic_core::storage::DataDirs;
use eframe::egui::{self, RichText};
use percent_encoding::{AsciiSet, NON_ALPHANUMERIC, utf8_percent_encode};
use qrcode::{Color, QrCode};

use crate::app::{AddAccount, ArcticApp};
use crate::arctic_tasks::{AccountChange, ArcticEvent, SharedLookRequest};
use crate::art::icons::Icon;
use crate::theme;
use crate::toasts::Kind;
use crate::ui::arctic_access::{Access, Request};
use crate::widgets;
use crate::{t, tf};

/// Sync again this often while nothing changes.
const SYNC_EVERY: f64 = 600.0;
const RESEND_COOLDOWN: Duration = Duration::from_secs(30);
const SYNC_RETRY_AFTER_TIMEOUT: f64 = 5.0;
/// A changed setting is uploaded once it has been left alone this long.
const SYNC_AFTER_CHANGE: f64 = 4.0;
/// How often the account itself is looked at again (names added on another PC, sessions).
const REFRESH_EVERY: f64 = 900.0;
const REFRESH_RETRY: f64 = 15.0;

fn totp_uri(login: Option<&str>, secret: &str) -> String {
    const COMPONENT: &AsciiSet = &NON_ALPHANUMERIC
        .remove(b'-')
        .remove(b'.')
        .remove(b'_')
        .remove(b'~');
    let login = login
        .filter(|login| !login.is_empty())
        .unwrap_or(arctic_core::APP_NAME);
    let login = utf8_percent_encode(login, COMPONENT);
    let secret = utf8_percent_encode(secret, COMPONENT);
    format!("otpauth://totp/Arctic:{login}?secret={secret}&issuer=Arctic")
}

struct TotpEnrollment {
    setup: TotpSetup,
    qr: OnceCell<Option<egui::TextureHandle>>,
}

impl TotpEnrollment {
    fn new(setup: TotpSetup) -> Self {
        Self {
            setup,
            qr: OnceCell::new(),
        }
    }

    fn qr(&self, ctx: &egui::Context, login: Option<&str>) -> Option<&egui::TextureHandle> {
        self.qr
            .get_or_init(|| {
                const QUIET_ZONE: usize = 4;
                let code = QrCode::new(totp_uri(login, &self.setup.secret)).ok()?;
                let side = code.width() + 2 * QUIET_ZONE;
                let mut image = egui::ColorImage::filled([side, side], egui::Color32::WHITE);
                for y in 0..code.width() {
                    for x in 0..code.width() {
                        if code[(x, y)] == Color::Dark {
                            image[(x + QUIET_ZONE, y + QUIET_ZONE)] = egui::Color32::BLACK;
                        }
                    }
                }
                Some(ctx.load_texture("totp-qr", image, egui::TextureOptions::NEAREST))
            })
            .as_ref()
    }
}

#[cfg(test)]
#[test]
fn totp_uri_encodes_the_login_and_uses_the_arctic_issuer() {
    assert_eq!(
        totp_uri(Some("player_1 /é?#%:"), "JBSWY3DPEHPK3PXP"),
        "otpauth://totp/Arctic:player_1%20%2F%C3%A9%3F%23%25%3A?secret=JBSWY3DPEHPK3PXP&issuer=Arctic"
    );
    for login in [None, Some("")] {
        assert_eq!(
            totp_uri(login, "JBSWY3DPEHPK3PXP"),
            "otpauth://totp/Arctic:Arctic%20Launcher?secret=JBSWY3DPEHPK3PXP&issuer=Arctic"
        );
    }
}

#[cfg(feature = "offline-accounts")]
#[derive(Clone, Copy)]
enum NameClaimFailure {
    OlderServer,
    Unavailable,
    Scoped,
    Limit,
    Retry { failures: usize, at: f64 },
}

#[cfg(feature = "offline-accounts")]
impl NameClaimFailure {
    fn record(previous: Option<&Self>, error: arctic_core::Error, now: f64) -> Self {
        const BACKOFF: [f64; 5] = [5.0, 15.0, 30.0, 60.0, 300.0];
        match error {
            arctic_core::Error::ArcticNameOwned => Self::OlderServer,
            arctic_core::Error::ArcticNameLimit => Self::Limit,
            arctic_core::Error::Http(_)
            | arctic_core::Error::ArcticRequestTimedOut
            | arctic_core::Error::ArcticRequestTransient(_) => {
                let step = match previous {
                    Some(Self::Retry { failures, .. }) => (*failures).min(BACKOFF.len() - 1),
                    _ => 0,
                };
                Self::Retry {
                    failures: step + 1,
                    at: now + BACKOFF[step],
                }
            }
            _ => Self::Unavailable,
        }
    }
}

#[cfg(feature = "offline-accounts")]
fn next_name_claim<'a>(
    store: &'a AccountStore,
    failed: &std::collections::HashMap<String, NameClaimFailure>,
    now: f64,
) -> Option<&'a Account> {
    store.accounts.iter().find(|local| {
        !local.is_microsoft()
            && local.arctic.is_none()
            && !store.arctic_guest_only.contains(&local.id)
            && failed.get(&local.id).is_none_or(
                |failure| matches!(failure, NameClaimFailure::Retry { at, .. } if now >= *at),
            )
    })
}

#[cfg(feature = "offline-accounts")]
fn add_name_error(error: &arctic_core::Error) -> &'static str {
    match error {
        arctic_core::Error::ArcticNameOwned => t!("accounts.older_server_shared_name"),
        arctic_core::Error::ArcticNameLimit => t!("accounts.name_limit"),
        arctic_core::Error::ArcticRequestTimedOut => t!("accounts.request_timed_out"),
        _ => t!("accounts.could_not_add_name_retry"),
    }
}

#[cfg(feature = "offline-accounts")]
fn reconcile_names(
    store: &mut AccountStore,
    info: &AccountInfo,
    failed: &mut std::collections::HashMap<String, NameClaimFailure>,
) -> bool {
    use arctic_core::auth::offline;
    let mut changed = false;
    let active = store.active.clone();
    // Older launchers could attach a guest to a same-spelled account-scoped name.
    // Restore those guests before importing the account's names.
    for local in &mut store.accounts {
        if !local.is_microsoft()
            && !local.created_by_arctic
            && let Some(id) = &local.arctic
            && info
                .identities
                .iter()
                .any(|identity| &identity.id == id && identity.kind == "name")
        {
            local.arctic = None;
            local.guest = true;
            changed = true;
        }
    }
    for identity in info.identities.iter().filter(|i| i.kind != "microsoft") {
        let Ok(new) = offline::in_account(&identity.id, &identity.name) else {
            continue;
        };
        if let Some(known) = store
            .accounts
            .iter_mut()
            .find(|a| a.arctic.as_deref() == Some(&identity.id))
        {
            if !known.created_by_arctic && !known.guest {
                known.guest = true;
                changed = true;
            }
            if known.username != identity.name {
                known.username = new.username;
                known.uuid = new.uuid;
                changed = true;
            }
            failed.remove(&known.id);
            continue;
        }
        if identity.kind == "legacy"
            && identity.id == new.uuid
            && let Some(local) = store.accounts.iter_mut().find(|a| {
                !a.is_microsoft()
                    && a.uuid == identity.id
                    && a.arctic.is_none()
                    && !store.arctic_guest_only.contains(&a.id)
            })
        {
            local.arctic = Some(identity.id.clone());
            local.guest = true;
            failed.remove(&local.id);
            changed = true;
            continue;
        }
        store.upsert(new);
        changed = true;
    }
    // A name removed from the account on another PC goes here too.
    let removed: Vec<_> = store
        .accounts
        .iter()
        .filter_map(|local| local.arctic.as_ref())
        .filter(|id| !info.identities.iter().any(|identity| &identity.id == *id))
        .cloned()
        .collect();
    for id in removed {
        changed |= store.keep_removed_arctic_name(&id);
    }
    if let Some(active) = active {
        store.set_active(&active);
    }
    changed
}

/// Where the "Add account" dialog is in the Arctic account flow.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ArcticStep {
    SignIn,
    Create,
    /// Two-step sign-in: the authenticator app's code.
    Totp,
    /// A code went to the recovery address (partly hidden).
    EmailCode(String),
    /// Forgot password: which account.
    ResetAsk,
    /// Forgot password: the code and the new password.
    ResetCode,
    /// Signed in: an in-game name for the account.
    Name,
}

/// A small form open on the account card.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub enum Manage {
    #[default]
    None,
    Email,
    EmailCode,
    RemoveEmail,
    Password,
    TotpOn,
    TotpOff,
}

#[derive(Default, PartialEq, Eq)]
enum SharedLookChange {
    #[default]
    Idle,
    Changing,
    Confirming,
}

impl SharedLookChange {
    fn finish_change(&mut self, success: bool) {
        *self = if success {
            Self::Idle
        } else {
            Self::Confirming
        };
    }

    fn finish_refresh(&mut self, success: bool) {
        if *self == Self::Confirming && success {
            *self = Self::Idle;
        }
    }
}

#[cfg(test)]
#[test]
fn only_the_current_open_sign_in_attempt_can_accept_a_session() {
    let request = Request::start();
    let mut arctic = ArcticUi {
        auth_request: Some(request),
        ..Default::default()
    };
    let now = Instant::now();
    assert!(arctic.accepts_sign_in(request, true, now));
    assert!(!arctic.accepts_sign_in(request, false, now));
    assert!(!arctic.accepts_sign_in(request, true, request.deadline()));
    assert!(!arctic.accepts_sign_in(Request::start(), true, now));
    arctic.info = Some(AccountInfo::default());
    assert!(!arctic.accepts_sign_in(request, true, now));
    arctic.info = None;
    arctic.clear_form();
    assert!(!arctic.accepts_sign_in(request, true, now));
}

#[cfg(test)]
#[test]
fn a_failed_shared_look_change_blocks_editing_until_the_mode_is_refreshed() {
    let mut arctic = ArcticUi {
        shared_look_change: SharedLookChange::Changing,
        ..Default::default()
    };
    arctic.shared_look_change.finish_refresh(true);
    assert!(arctic.look_mode_pending());
    arctic.shared_look_change.finish_change(false);
    assert!(arctic.look_mode_pending());
    arctic.shared_look_change.finish_refresh(false);
    assert!(arctic.look_mode_pending());
    arctic.shared_look_change.finish_refresh(true);
    assert!(!arctic.look_mode_pending());
}

#[cfg(test)]
#[test]
fn shared_look_retry_keeps_the_request_from_before_switching_names() {
    let mut arctic = ArcticUi::default();
    let info = AccountInfo::default();
    let original = arctic.shared_look_request(true, Some("first"), &info);
    arctic.finish_shared_look_change(original.clone(), false);
    arctic.shared_look_change.finish_refresh(true);

    let after_switch = arctic.shared_look_request(true, Some("second"), &info);
    assert_eq!(original, after_switch);
    assert_eq!(arctic.shared_look_retry(info.shared_look), Some(&original));
    assert_eq!(arctic.shared_look_retry(true), None);

    arctic.finish_shared_look_change(original, true);
    assert_eq!(arctic.shared_look_retry(info.shared_look), None);
    assert_eq!(
        arctic
            .shared_look_request(true, Some("second"), &info)
            .from
            .as_deref(),
        Some("second")
    );
}

#[derive(Default)]
pub struct ArcticUi {
    /// The signed-in account, as last seen.
    pub info: Option<AccountInfo>,
    pub busy: bool,
    shared_look_change: SharedLookChange,
    shared_look_retry: Option<SharedLookRequest>,
    pub error: Option<String>,
    auth_request: Option<Request>,
    resend_request: Option<Request>,
    email_resend_at: Option<Instant>,
    reset_resend_at: Option<Instant>,
    pub login: String,
    pub password: String,
    pub password2: String,
    pub email: String,
    pub code: String,
    pub name: String,
    pub manage: Manage,
    totp: Option<TotpEnrollment>,
    #[cfg(debug_assertions)]
    devshot: bool,
    /// Instances in the account that aren't on this PC.
    pub elsewhere: Vec<CloudInstance>,
    /// The one being installed (its id in the account).
    pub installing: Option<String>,
    signing_out: bool,
    switch_account: bool,
    sync_owner: Option<SyncOwner>,
    sync_request: Option<Request>,
    synced_at: Option<f64>,
    sync_retry_at: Option<f64>,
    pub sync_error: Option<String>,
    /// The last sync that worked, for "Synced".
    pub sync_ok: bool,
    refresh_at: Option<f64>,
    refreshing: bool,
    #[cfg(feature = "offline-accounts")]
    claim_refresh_failed: bool,
    claiming: Option<String>,
    #[cfg(feature = "offline-accounts")]
    claim_failed: std::collections::HashMap<String, NameClaimFailure>,
    seen_settings: Option<Settings>,
    changed_at: Option<f64>,
}

impl ArcticUi {
    pub(super) fn look_mode_pending(&self) -> bool {
        self.shared_look_change != SharedLookChange::Idle
    }

    fn finish_shared_look_change(&mut self, request: SharedLookRequest, success: bool) {
        self.shared_look_change.finish_change(success);
        self.shared_look_retry = (!success).then_some(request);
    }

    fn shared_look_request(
        &self,
        on: bool,
        active: Option<&str>,
        info: &AccountInfo,
    ) -> SharedLookRequest {
        if let Some(retry) = self.shared_look_retry(!on) {
            return retry.clone();
        }
        SharedLookRequest {
            on,
            from: active.map(str::to_owned).or_else(|| {
                info.identities
                    .iter()
                    .find(|i| i.kind != "microsoft")
                    .map(|i| i.id.clone())
            }),
        }
    }

    fn shared_look_retry(&self, current: bool) -> Option<&SharedLookRequest> {
        self.shared_look_retry
            .as_ref()
            .filter(|retry| retry.on != current)
    }

    pub fn load(dirs: &DataDirs, active: Option<&Account>) -> Self {
        let base = arctic_core::cosmetics::base_url();
        let info = account::signed_in(dirs, &base);
        let sync_owner = account::sync_owner(&base, info.as_ref(), active);
        Self {
            info,
            elsewhere: sync_owner
                .as_ref()
                .map(|owner| owner.cloud_instances(dirs))
                .unwrap_or_default(),
            sync_owner,
            ..Self::default()
        }
    }

    pub(crate) fn clear_form(&mut self) {
        self.password.clear();
        self.password2.clear();
        self.code.clear();
        self.error = None;
        self.busy = false;
        self.auth_request = None;
    }

    fn accepts_sign_in(&self, request: Request, dialog_open: bool, now: Instant) -> bool {
        self.auth_request == Some(request)
            && !request.expired_at(now)
            && dialog_open
            && self.info.is_none()
    }

    fn resend_ready(&self, ui: &egui::Ui, resend_at: Option<Instant>) -> bool {
        let cooldown = resend_at.map_or(Duration::ZERO, |at| {
            at.saturating_duration_since(Instant::now())
        });
        if !cooldown.is_zero() {
            ui.ctx().request_repaint_after(cooldown);
        }
        self.resend_request.is_none() && cooldown.is_zero()
    }

    fn resend_link(&self, ui: &mut egui::Ui, resend_at: Option<Instant>) -> bool {
        ui.add_enabled(
            !self.busy && self.resend_ready(ui, resend_at),
            egui::Link::new(t!("accounts.resend_code")),
        )
        .clicked()
    }

    pub(crate) fn claim_note(&self, id: &str) -> Option<&'static str> {
        #[cfg(not(feature = "offline-accounts"))]
        let _ = id;
        #[cfg(feature = "offline-accounts")]
        match self.claim_failed.get(id) {
            Some(NameClaimFailure::OlderServer) => {
                return Some(t!("accounts.older_server_shared_name"));
            }
            Some(NameClaimFailure::Unavailable) => {
                return Some(t!("accounts.could_not_add_name_retry"));
            }
            Some(NameClaimFailure::Limit) => return Some(t!("accounts.name_limit")),
            Some(NameClaimFailure::Scoped | NameClaimFailure::Retry { .. }) | None => {}
        }
        None
    }

    fn sync_due(&self, now: f64) -> bool {
        if let Some(retry) = self.sync_retry_at {
            return now >= retry;
        }
        let changed = match (self.changed_at, self.synced_at) {
            (Some(changed), Some(synced)) => changed > synced && now - changed >= SYNC_AFTER_CHANGE,
            _ => false,
        };
        self.synced_at.is_none_or(|at| now - at >= SYNC_EVERY) || changed
    }

    fn sync_timed_out(&mut self, now: f64) {
        self.sync_ok = false;
        self.sync_error = Some(t!("accounts.request_timed_out").to_owned());
        self.sync_retry_at = Some(now + SYNC_RETRY_AFTER_TIMEOUT);
    }

    #[cfg(feature = "offline-accounts")]
    fn requeue_name_limits(&mut self, info: &AccountInfo) {
        // Account refreshes can reorder the same identities.
        if self.info.as_ref().is_some_and(|previous| {
            previous.identities.len() != info.identities.len()
                || info
                    .identities
                    .iter()
                    .any(|i| !previous.identities.contains(i))
        }) {
            self.claim_failed
                .retain(|_, failure| !matches!(failure, NameClaimFailure::Limit));
        }
    }

    #[cfg(feature = "offline-accounts")]
    fn claim_session_refreshed(&mut self, success: bool) {
        let failed = std::mem::replace(&mut self.claim_refresh_failed, !success);
        if !failed || !success {
            return;
        }
        for failure in self.claim_failed.values_mut() {
            if let NameClaimFailure::Retry { at, .. } = failure {
                *at = 0.0;
            }
        }
    }
}

fn field(
    ui: &mut egui::Ui,
    text: &mut String,
    hint: &str,
    password: bool,
    limit: usize,
) -> egui::Response {
    ui.add(
        widgets::text_field(text)
            .hint_text(hint)
            .password(password)
            .char_limit(limit)
            .desired_width(f32::INFINITY),
    )
}

/// Like [`field`], but outlines the field in `invalid` (the error color) when set.
/// The stroke is painted inside the field's rect, so layout does not change.
fn field_checked(
    ui: &mut egui::Ui,
    text: &mut String,
    hint: &str,
    password: bool,
    limit: usize,
    invalid: Option<egui::Color32>,
) -> egui::Response {
    let response = field(ui, text, hint, password, limit);
    if let Some(color) = invalid {
        let radius = ui.visuals().widgets.inactive.corner_radius;
        ui.painter().rect_stroke(
            response.rect,
            radius,
            egui::Stroke::new(1.5, color),
            egui::StrokeKind::Inside,
        );
    }
    response
}

/// A new password the user has started typing that `password_ok` rejects.
fn password_too_short(password: &str) -> bool {
    !password.is_empty() && !password_ok(password)
}

/// A username the user has started typing that `login_ok` rejects.
fn login_invalid(login: &str) -> bool {
    !login.is_empty() && !login_ok(login)
}

/// A confirmation the user has started typing that differs from the password.
fn confirm_differs(password: &str, confirm: &str) -> bool {
    !confirm.is_empty() && password != confirm
}

fn login_ok(login: &str) -> bool {
    let login = login.trim();
    (3..=24).contains(&login.len())
        && login
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | '.' | '-'))
        && login
            .chars()
            .next()
            .is_some_and(|c| c.is_ascii_alphanumeric())
}

fn password_ok(password: &str) -> bool {
    (8..=128).contains(&password.len())
}

impl ArcticApp {
    #[cfg(debug_assertions)]
    pub(crate) fn devshot_accounts(&mut self) -> bool {
        if !crate::devshot::enabled() {
            return false;
        }
        match std::env::var("ARCTIC_DEVSHOT_PAGE").as_deref() {
            #[cfg(feature = "offline-accounts")]
            Ok("accounts-notes") => {
                use arctic_core::auth::offline;

                self.accounts = AccountStore::default();
                for (name, failure) in [
                    ("PlayerLimit", NameClaimFailure::Limit),
                    ("PlayerRetry", NameClaimFailure::Unavailable),
                    ("LegacySlot", NameClaimFailure::OlderServer),
                ] {
                    let account = offline::guest(name).expect("valid sample account name");
                    self.arctic.claim_failed.insert(account.id.clone(), failure);
                    self.accounts.upsert(account);
                }
                self.accounts
                    .upsert(offline::create("PlayerLocal").expect("valid sample account name"));
                self.accounts.active = self.accounts.accounts.first().map(|a| a.id.clone());
            }
            Ok("totp-setup") => {
                self.arctic.info = Some(AccountInfo {
                    login: "player".to_owned(),
                    ..Default::default()
                });
                self.arctic.manage = Manage::TotpOn;
                self.arctic.totp = Some(TotpEnrollment::new(TotpSetup {
                    secret: "JBSWY3DPEHPK3PXP".to_owned(),
                    uri: String::new(),
                }));
            }
            _ => return false,
        }
        self.arctic.devshot = true;
        self.set_tab(crate::app::Tab::Accounts, 0.0);
        true
    }

    fn arctic_sync_owner(&self) -> Option<SyncOwner> {
        account::sync_owner(
            &arctic_core::cosmetics::base_url(),
            self.arctic.info.as_ref(),
            self.accounts.active(),
        )
    }

    pub(crate) fn arctic_update_sync_owner(&mut self) {
        let owner = self.arctic_sync_owner();
        if self.arctic.sync_owner != owner {
            self.tasks.sync_generation.advance();
            self.arctic.elsewhere = owner
                .as_ref()
                .map(|owner| owner.cloud_instances(&self.dirs))
                .unwrap_or_default();
            self.arctic.sync_owner = owner;
            self.arctic.sync_request = None;
            self.arctic.installing = None;
            self.arctic.sync_ok = false;
            self.arctic.sync_error = None;
            self.arctic.synced_at = None;
            self.arctic.sync_retry_at = None;
        }
    }

    /// Reconcile invalidation from any authenticated request, including a player's token request.
    fn arctic_check_session(&mut self) {
        if self.arctic.signing_out || self.arctic.info.is_none() {
            return;
        }
        let Some(saved) = account::cleared_session(&self.dirs) else {
            return;
        };
        let ids = self
            .arctic
            .info
            .iter()
            .flat_map(|i| &i.identities)
            .filter(|identity| identity.kind != "microsoft")
            .map(|identity| identity.id.clone())
            .collect();
        self.tasks
            .arctic_forget_tokens(arctic_core::cosmetics::base_url(), ids);
        self.tasks.arctic_generation.advance();
        self.tasks.sync_generation.advance();
        let names_saved = self.arctic_forget_names();
        self.arctic_signed_out();
        if let Err(e) = &saved {
            self.toasts.push(
                Kind::Error,
                t!("tasks.could_not_save_accounts"),
                e.to_string(),
            );
        }
        if saved.is_ok() && names_saved {
            self.arctic_sign_out_toast();
        }
    }

    /// Keep the account fresh and settings and instances in sync, whatever tab is open.
    pub(crate) fn arctic_tick(&mut self, now: f64, ctx: &egui::Context) {
        #[cfg(debug_assertions)]
        if self.arctic.devshot {
            return;
        }
        self.arctic_check_session();
        self.arctic_update_sync_owner();
        if self.arctic.auth_request.is_some_and(Request::expired) {
            self.tasks.arctic_generation.advance();
            self.arctic.auth_request = None;
            self.arctic.resend_request = None;
            self.arctic.busy = false;
            self.arctic.error = Some(t!("accounts.sign_in_timed_out").to_owned());
        }
        if self.arctic.sync_request.is_some_and(Request::expired) {
            self.arctic.sync_request = None;
            self.arctic.sync_timed_out(now);
            ctx.request_repaint();
        }
        if self.arctic.signing_out {
            return;
        }
        if !self.arctic.busy && self.arctic.info.is_some() && self.arctic.claiming.is_none() {
            if self.arctic.refresh_at.is_none_or(|at| now >= at) {
                self.arctic.refresh_at = Some(now + REFRESH_EVERY);
                self.arctic_refresh();
            }
            #[cfg(feature = "offline-accounts")]
            if !self.arctic.refreshing {
                if let Some(local) = next_name_claim(&self.accounts, &self.arctic.claim_failed, now)
                {
                    self.arctic.claiming = Some(local.id.clone());
                    self.tasks.arctic_claim_name(local.clone());
                } else if let Some(retry) = self
                    .arctic
                    .claim_failed
                    .values()
                    .filter_map(|failure| match failure {
                        NameClaimFailure::Retry { at, .. } if *at > now => Some(*at),
                        _ => None,
                    })
                    .min_by(f64::total_cmp)
                {
                    ctx.request_repaint_after(std::time::Duration::from_secs_f64(retry - now));
                }
            }
            if self.arctic.shared_look_change == SharedLookChange::Confirming
                && !self.arctic.refreshing
                && let Some(retry) = self.arctic.refresh_at
            {
                ctx.request_repaint_after(std::time::Duration::from_secs_f64(retry - now));
            }
        }
        let a = &mut self.arctic;
        if a.sync_owner.is_none() {
            return;
        }
        if a.seen_settings.as_ref() != Some(&self.settings) {
            a.seen_settings = Some(self.settings.clone());
            a.changed_at = Some(now);
        }
        if a.sync_due(now) && a.sync_request.is_none() {
            self.arctic_sync_now(now);
        }
        if let Some(request) = self.arctic.sync_request {
            ctx.request_repaint_after(
                request
                    .deadline()
                    .saturating_duration_since(std::time::Instant::now()),
            );
        } else if let Some(retry) = self.arctic.sync_retry_at {
            ctx.request_repaint_after(std::time::Duration::from_secs_f64((retry - now).max(0.0)));
        }
    }

    fn arctic_refresh(&mut self) {
        if self.arctic.claiming.is_none()
            && !self.arctic.refreshing
            && self.arctic.shared_look_change != SharedLookChange::Changing
        {
            self.arctic.refreshing = true;
            self.tasks.arctic_refresh();
        }
    }

    fn arctic_sync_now(&mut self, now: f64) {
        self.arctic_update_sync_owner();
        let Some(owner) = self.arctic.sync_owner.clone() else {
            return;
        };
        let request = Request::start();
        self.arctic.sync_request = Some(request);
        self.arctic.synced_at = Some(now);
        self.arctic.sync_retry_at = None;
        self.tasks.arctic_sync(
            owner,
            request,
            self.settings.clone(),
            self.accounts.active().cloned(),
        );
    }

    pub(crate) fn on_arctic(
        &mut self,
        generation: account::Generation,
        event: ArcticEvent,
        ctx: &egui::Context,
    ) {
        self.arctic_check_session();
        if !generation.is_current() {
            return;
        }
        match event {
            ArcticEvent::SignedIn(request, reply) => {
                if !self.arctic.accepts_sign_in(
                    request,
                    matches!(self.add_account, AddAccount::Arctic(_)),
                    Instant::now(),
                ) {
                    return;
                }
                self.arctic.auth_request = None;
                self.arctic.busy = false;
                match reply.accept(&self.dirs) {
                    Ok((SignIn::Done(signed_in), remembered)) => {
                        let verify_email =
                            matches!(self.add_account, AddAccount::Arctic(ArcticStep::Create))
                                && signed_in.info.email_pending.is_some();
                        self.tasks.arctic_generation.advance();
                        self.arctic.resend_request = None;
                        self.arctic_signed_in(signed_in.info);
                        if verify_email {
                            self.arctic.manage = Manage::EmailCode;
                        }
                        if !remembered {
                            self.toasts
                                .push(Kind::Info, t!("accounts.session_not_remembered"), "");
                        }
                    }
                    Ok((SignIn::NeedTotp, _)) => {
                        self.arctic.code.clear();
                        self.arctic.error = None;
                        self.add_account = AddAccount::Arctic(ArcticStep::Totp);
                    }
                    Ok((SignIn::NeedEmailCode(to), _)) => {
                        self.arctic.code.clear();
                        self.arctic.error = None;
                        self.add_account = AddAccount::Arctic(ArcticStep::EmailCode(to));
                    }
                    Err(e) => self.arctic.error = Some(e),
                }
            }
            ArcticEvent::Info(result) => {
                self.arctic.refreshing = false;
                self.arctic
                    .shared_look_change
                    .finish_refresh(result.is_ok());
                #[cfg(feature = "offline-accounts")]
                self.arctic.claim_session_refreshed(result.is_ok());
                if let Ok(info) = result {
                    self.arctic_update_info(info);
                    return;
                }
                let retry_at = ctx.input(|i| i.time) + REFRESH_RETRY;
                if self.arctic.shared_look_change == SharedLookChange::Confirming {
                    self.arctic.refresh_at = Some(retry_at);
                }
                log::info!("Arctic account refresh failed");
            }
            ArcticEvent::ResetSent(request, result) => {
                let resend = self.arctic.resend_request == Some(request);
                if resend {
                    self.arctic.resend_request = None;
                } else if self.arctic.auth_request != Some(request)
                    || request.expired()
                    || !matches!(self.add_account, AddAccount::Arctic(ArcticStep::ResetAsk))
                {
                    return;
                } else {
                    self.arctic.auth_request = None;
                    self.arctic.busy = false;
                }
                match result {
                    Ok(()) => {
                        if !resend {
                            self.arctic.error = None;
                            self.arctic.code.clear();
                            self.add_account = AddAccount::Arctic(ArcticStep::ResetCode);
                        }
                        self.toasts
                            .push(Kind::Info, t!("accounts.reset_code_requested"), "");
                    }
                    Err(e) if resend => {
                        self.toasts
                            .push(Kind::Error, t!("accounts.that_did_not_work"), e)
                    }
                    Err(e) => self.arctic.error = Some(e),
                }
            }
            ArcticEvent::CodeResent(request, result) => {
                if self.arctic.resend_request != Some(request) {
                    return;
                }
                self.arctic.resend_request = None;
                match result {
                    Ok(()) => self
                        .toasts
                        .push(Kind::Success, t!("accounts.code_sent"), ""),
                    Err(e) => self
                        .toasts
                        .push(Kind::Error, t!("accounts.that_did_not_work"), e),
                }
            }
            #[cfg(feature = "offline-accounts")]
            ArcticEvent::NameAdded(result) => {
                self.arctic.busy = false;
                match result {
                    Ok(identity) => {
                        let playable =
                            arctic_core::auth::offline::validate_username(&identity.name).is_ok();
                        let name = identity.name.clone();
                        let id = identity.id.clone();
                        self.arctic_remember_identity(identity);
                        self.arctic.name.clear();
                        self.add_account = AddAccount::Closed;
                        if playable {
                            let local_id = self.accounts.accounts.iter().find_map(|local| {
                                (local.arctic.as_deref() == Some(&id)).then(|| local.id.clone())
                            });
                            if let Some(local_id) = local_id
                                && self.accounts.set_active(&local_id)
                            {
                                self.save_accounts();
                            }
                            self.toasts
                                .push(Kind::Success, tf!("play.added", username = name), "");
                        } else {
                            self.toasts.push(
                                Kind::Error,
                                t!("accounts.could_not_add_name_retry"),
                                "",
                            );
                        }
                        self.arctic_refresh();
                    }
                    Err(e) => self.arctic.error = Some(add_name_error(&e).to_owned()),
                }
            }
            #[cfg(feature = "offline-accounts")]
            ArcticEvent::NameClaimed(local, result) => {
                self.arctic.claiming = None;
                match result {
                    Ok(identity) => {
                        let scoped = identity.kind == "name";
                        let id = identity.id.clone();
                        if scoped {
                            self.arctic
                                .claim_failed
                                .insert(local.clone(), NameClaimFailure::Scoped);
                        } else {
                            self.arctic.claim_failed.remove(&local);
                        }
                        self.arctic_remember_identity(identity);
                        if scoped && self.accounts.active.as_deref() == Some(&local) {
                            let local_id = self.accounts.accounts.iter().find_map(|account| {
                                (account.arctic.as_deref() == Some(&id)).then(|| account.id.clone())
                            });
                            if let Some(local_id) = local_id
                                && self.accounts.set_active(&local_id)
                            {
                                self.save_accounts();
                            }
                        }
                    }
                    Err(error) => {
                        let failure = NameClaimFailure::record(
                            self.arctic.claim_failed.get(&local),
                            error,
                            ctx.input(|i| i.time),
                        );
                        let refresh = matches!(failure, NameClaimFailure::OlderServer);
                        self.arctic.claim_failed.insert(local, failure);
                        if refresh {
                            self.arctic_refresh();
                        }
                    }
                }
            }
            ArcticEvent::Changed(result, shared_look) => {
                self.arctic.busy = false;
                let on = shared_look.as_ref().map(|request| request.on);
                if let Some(request) = shared_look {
                    self.arctic
                        .finish_shared_look_change(request, result.is_ok());
                }
                match result {
                    Ok(text) => {
                        if let Some(on) = on
                            && let Some(mut info) = self.arctic.info.clone()
                        {
                            info.shared_look = on;
                            self.arctic_update_info(info);
                        }
                        // A mailed code is typed in next; everything else is done.
                        self.arctic.manage = if self.arctic.manage == Manage::Email {
                            Manage::EmailCode
                        } else {
                            Manage::None
                        };
                        self.arctic.totp = None;
                        self.arctic.clear_form();
                        self.toasts.push(Kind::Success, text, "");
                        self.arctic_refresh();
                    }
                    Err(e) => {
                        if on.is_some() {
                            self.arctic_refresh();
                        }
                        if self.arctic.manage == Manage::None {
                            self.toasts
                                .push(Kind::Error, t!("accounts.that_did_not_work"), e);
                        } else {
                            self.arctic.error = Some(e);
                        }
                    }
                }
            }
            ArcticEvent::Totp(result) => {
                self.arctic.busy = false;
                match result {
                    Ok(setup) => {
                        self.arctic.totp = Some(TotpEnrollment::new(setup));
                        self.arctic.error = None;
                    }
                    Err(e) => self.arctic.error = Some(e),
                }
            }
            ArcticEvent::Synced(owner, request, result) => {
                if self.arctic.sync_request != Some(request)
                    || request.expired()
                    || self.arctic_sync_owner().as_ref() != Some(&owner)
                {
                    return;
                }
                self.arctic.sync_request = None;
                let mut errors = Vec::new();
                let mut timed_out = false;
                let mut record_error = |error: arctic_core::Error| {
                    if matches!(error, arctic_core::Error::ArcticRequestTimedOut) {
                        timed_out = true;
                    } else {
                        errors.push(error.to_string());
                    }
                };
                match *result {
                    Ok(synced) => {
                        match synced.settings {
                            Ok(Some(download)) => {
                                let before = self.settings.clone();
                                let applies_seed = download.applies_seed();
                                let applied = download.apply(
                                    &self.dirs,
                                    &generation.before(request.deadline()),
                                    &mut self.settings,
                                );
                                if applied.is_ok() || self.settings != before {
                                    self.saved_settings = self.settings.clone();
                                    crate::i18n::set_language(&self.settings.language);
                                    self.arctic.seen_settings = Some(self.settings.clone());
                                    ctx.request_repaint();
                                }
                                if applied.is_ok() && applies_seed {
                                    self.arctic.sync_retry_at =
                                        Some(ctx.input(|i| i.time) + SYNC_AFTER_CHANGE);
                                }
                                if let Err(e) = applied {
                                    record_error(e);
                                }
                            }
                            Ok(None) => {}
                            Err(e) => record_error(e),
                        }
                        match synced.elsewhere {
                            Ok(elsewhere) => self.arctic.elsewhere = elsewhere,
                            Err(e) => record_error(e),
                        }
                    }
                    Err(e) => record_error(e),
                }
                if timed_out {
                    self.arctic.sync_timed_out(ctx.input(|i| i.time));
                    errors.push(t!("accounts.request_timed_out").to_owned());
                }
                self.arctic.sync_ok = errors.is_empty();
                self.arctic.sync_error = (!errors.is_empty()).then(|| errors.join("\n"));
                if self.arctic.sync_error.is_some() {
                    log::info!("Arctic sync failed");
                }
            }
            ArcticEvent::IdentityRemoved(id, result) => {
                self.arctic.busy = false;
                match result {
                    Ok(()) => {
                        if let Some(mut info) = self.arctic.info.clone() {
                            info.identities.retain(|identity| identity.id != id);
                            self.arctic_update_info(info);
                        }
                        self.toasts.push(
                            Kind::Success,
                            t!("accounts.removed_from_your_account"),
                            "",
                        );
                        self.arctic_refresh();
                    }
                    Err(arctic_core::Error::ArcticRemovalRefused) => {
                        self.toasts.push(
                            Kind::Error,
                            t!("accounts.legacy_removal_unavailable"),
                            "",
                        );
                    }
                    Err(e) => self.toasts.push(
                        Kind::Error,
                        t!("accounts.that_did_not_work"),
                        e.to_string(),
                    ),
                }
            }
            ArcticEvent::CloudInstalled(result) => {
                self.arctic.installing = None;
                match result {
                    Ok((name, skipped)) => {
                        self.reload_instances();
                        if let Some(owner) = &self.arctic.sync_owner {
                            self.arctic.elsewhere = owner.cloud_instances(&self.dirs);
                        }
                        let detail = if skipped.is_empty() {
                            String::new()
                        } else {
                            tf!("accounts.left_out", mods = skipped.join(", "))
                        };
                        self.toasts.push(
                            Kind::Success,
                            tf!("accounts.installed_from_your_account", name = name),
                            detail,
                        );
                    }
                    Err(e) => self
                        .toasts
                        .push(Kind::Error, t!("accounts.could_not_install_it"), e),
                }
            }
            ArcticEvent::SignedOut { saved, result } => {
                let switch_account = self.arctic.switch_account;
                self.arctic_signed_out();
                if switch_account {
                    self.open_arctic_auth(ArcticStep::SignIn);
                }
                match result {
                    Ok(()) if saved => self.arctic_sign_out_toast(),
                    Ok(()) => {}
                    Err(e) => {
                        self.toasts
                            .push(Kind::Error, t!("accounts.could_not_revoke_session"), e);
                    }
                }
            }
        }
    }

    fn arctic_signed_out(&mut self) {
        self.arctic = ArcticUi::default();
        self.remove_confirm = None;
        if matches!(self.add_account, AddAccount::Arctic(_)) {
            self.add_account = AddAccount::Closed;
        }
    }

    fn arctic_sign_out_toast(&mut self) {
        self.toasts.push(
            Kind::Info,
            t!("accounts.signed_out_of_your_arctic_account"),
            "",
        );
    }

    pub(crate) fn arctic_can_remove(&self, account: &Account) -> bool {
        account.arctic.as_ref().is_none_or(|id| {
            self.arctic.info.as_ref().is_some_and(|info| {
                info.identities
                    .iter()
                    .any(|identity| &identity.id == id && identity.kind != "microsoft")
            })
        })
    }

    pub(crate) fn arctic_removal_note(&self, id: &str) -> &'static str {
        if self.arctic.info.as_ref().is_some_and(|info| {
            info.identities
                .iter()
                .any(|entry| entry.id == id && entry.kind == "legacy")
        }) {
            t!("accounts.legacy_removal_unavailable")
        } else {
            t!("accounts.removing_a_name_explained")
        }
    }

    pub(crate) fn arctic_remove_identity(&mut self, id: String) {
        if !self.arctic_name_change_busy() {
            self.arctic.busy = true;
            self.tasks.arctic_remove_identity(id);
        }
    }

    pub(crate) fn arctic_name_change_busy(&self) -> bool {
        self.arctic.busy
            || self.arctic.refreshing
            || self.arctic.claiming.is_some()
            || self.arctic.installing.is_some()
    }

    fn arctic_signed_in(&mut self, info: AccountInfo) {
        self.arctic.clear_form();
        self.toasts.push(
            Kind::Success,
            tf!("accounts.signed_in_to", login = info.login),
            "",
        );
        self.arctic_update_info(info);
        self.arctic.sync_request = None;
        self.arctic_update_sync_owner();
        // Sync right away: this may be a new PC waiting for its settings.
        self.arctic.synced_at = None;
        self.arctic.refresh_at = None;
        self.add_account = AddAccount::Closed;
    }

    fn arctic_update_info(&mut self, info: AccountInfo) {
        if self
            .arctic
            .shared_look_retry
            .as_ref()
            .is_some_and(|retry| retry.on == info.shared_look)
        {
            self.arctic.shared_look_retry = None;
        }
        if self.arctic.info.as_ref().is_none_or(|previous| {
            super::arctic_access::look_configuration_changed(previous, &info)
        }) {
            self.invalidate_account_looks();
        }
        #[cfg(feature = "offline-accounts")]
        self.arctic.requeue_name_limits(&info);
        self.arctic.info = Some(info.clone());
        self.arctic_take_names(&info);
    }

    #[cfg(feature = "offline-accounts")]
    fn arctic_remember_identity(&mut self, identity: account::Identity) {
        if let Some(mut info) = self.arctic.info.clone() {
            info.identities.retain(|known| known.id != identity.id);
            info.identities.push(identity);
            self.arctic_update_info(info);
        }
    }

    #[cfg(feature = "offline-accounts")]
    pub(crate) fn arctic_take_names(&mut self, info: &AccountInfo) {
        if reconcile_names(&mut self.accounts, info, &mut self.arctic.claim_failed) {
            self.save_accounts();
        }
    }

    #[cfg(not(feature = "offline-accounts"))]
    pub(crate) fn arctic_take_names(&mut self, _info: &AccountInfo) {}

    /// Signed out: the account's names can't sign in from here any more. Those it made leave this PC
    /// (they come back with the next sign-in); names that were here first stay as plain offline ones.
    fn arctic_forget_names(&mut self) -> bool {
        !self.accounts.release_arctic(|_| false) || self.save_accounts()
    }

    fn arctic_resend_code(&mut self, reset_login: Option<String>) {
        let request = Request::start();
        self.arctic.resend_request = Some(request);
        let resend_at = Some(Instant::now() + RESEND_COOLDOWN);
        self.arctic.error = None;
        if let Some(login) = reset_login {
            self.arctic.reset_resend_at = resend_at;
            self.tasks.arctic_reset_start(request, login);
        } else {
            self.arctic.email_resend_at = resend_at;
            self.tasks.arctic_resend_email(request);
        }
    }

    /// The Arctic account pages of the "Add account" dialog.
    pub(crate) fn arctic_view(&mut self, ui: &mut egui::Ui, step: ArcticStep) {
        let p = self.palette();
        let enter = ui.input(|i| i.key_pressed(egui::Key::Enter));
        let busy = if step == ArcticStep::Name {
            self.arctic_name_change_busy()
        } else {
            self.arctic.busy
                || (step == ArcticStep::ResetCode && self.arctic.resend_request.is_some())
        };
        let waiting_for_sign_in = !busy
            && !matches!(step, ArcticStep::Name | ArcticStep::ResetAsk)
            && self.tasks.arctic_sign_in_pending();
        let mut go = false;
        let mut back = false;
        let mut resend = false;
        let mut switch_to: Option<ArcticStep> = None;
        let (title, action) = match &step {
            ArcticStep::SignIn => (
                t!("accounts.sign_in_to_your_arctic_account"),
                t!("accounts.sign_in"),
            ),
            ArcticStep::Create => (
                t!("accounts.create_an_arctic_account"),
                t!("accounts.create_account"),
            ),
            ArcticStep::Totp => (
                t!("accounts.enter_the_code_from_your_authenticator_app"),
                t!("accounts.sign_in"),
            ),
            ArcticStep::EmailCode(_) => (t!("accounts.check_your_e_mail"), t!("accounts.sign_in")),
            ArcticStep::ResetAsk => (
                t!("accounts.forgot_your_password"),
                t!("accounts.send_code"),
            ),
            ArcticStep::ResetCode => (
                t!("accounts.set_a_new_password"),
                t!("accounts.set_password"),
            ),
            ArcticStep::Name => (t!("accounts.choose_your_in_game_name"), t!("play.add")),
        };
        ui.label(RichText::new(title).strong().color(p.text));
        ui.add_space(6.0);
        let a = &mut self.arctic;
        let ready = match &step {
            ArcticStep::SignIn => {
                field(ui, &mut a.login, t!("accounts.username"), false, 24);
                ui.add_space(6.0);
                field(ui, &mut a.password, t!("accounts.password"), true, 128);
                ui.add_space(4.0);
                ui.horizontal(|ui| {
                    if ui.link(t!("accounts.create_an_account_instead")).clicked() {
                        switch_to = Some(ArcticStep::Create);
                    }
                    ui.label(RichText::new("·").color(p.muted));
                    if ui.link(t!("accounts.forgot_password")).clicked() {
                        switch_to = Some(ArcticStep::ResetAsk);
                    }
                });
                !a.login.trim().is_empty() && !a.password.is_empty()
            }
            ArcticStep::Create => {
                let login_bad = login_invalid(&a.login).then_some(p.error);
                field_checked(
                    ui,
                    &mut a.login,
                    t!("accounts.username"),
                    false,
                    24,
                    login_bad,
                );
                ui.label(RichText::new(t!("accounts.username_rules")).small().color(
                    if login_invalid(&a.login) {
                        p.error
                    } else {
                        p.muted
                    },
                ));
                ui.add_space(6.0);
                let pw_bad = password_too_short(&a.password).then_some(p.error);
                field_checked(
                    ui,
                    &mut a.password,
                    t!("accounts.password_at_least_8"),
                    true,
                    128,
                    pw_bad,
                );
                if password_too_short(&a.password) {
                    ui.label(
                        RichText::new(t!("accounts.password_too_short"))
                            .small()
                            .color(p.error),
                    );
                }
                ui.add_space(6.0);
                let differs = confirm_differs(&a.password, &a.password2);
                let differs_color = differs.then_some(p.error);
                field_checked(
                    ui,
                    &mut a.password2,
                    t!("accounts.password_again"),
                    true,
                    128,
                    differs_color,
                );
                if differs {
                    ui.label(
                        RichText::new(t!("accounts.passwords_differ"))
                            .small()
                            .color(p.error),
                    );
                }
                ui.add_space(6.0);
                field(
                    ui,
                    &mut a.email,
                    t!("accounts.recovery_e_mail_optional"),
                    false,
                    254,
                );
                ui.label(
                    RichText::new(t!("accounts.recovery_e_mail_explained"))
                        .small()
                        .color(p.muted),
                );
                ui.add_space(4.0);
                if ui.link(t!("accounts.i_already_have_an_account")).clicked() {
                    switch_to = Some(ArcticStep::SignIn);
                }
                login_ok(&a.login) && password_ok(&a.password) && a.password == a.password2
            }
            ArcticStep::Totp => {
                field(ui, &mut a.code, "123456", false, 8).request_focus();
                a.code.trim().len() >= 6
            }
            ArcticStep::EmailCode(to) => {
                ui.label(
                    RichText::new(tf!("accounts.we_sent_a_code_to", email = to)).color(p.muted),
                );
                ui.add_space(6.0);
                field(ui, &mut a.code, "123456", false, 8).request_focus();
                a.code.trim().len() >= 6
            }
            ArcticStep::ResetAsk => {
                ui.label(RichText::new(t!("accounts.reset_explained")).color(p.muted));
                ui.add_space(6.0);
                ui.add_enabled_ui(!busy, |ui| {
                    field(ui, &mut a.login, t!("accounts.username"), false, 24);
                });
                !a.login.trim().is_empty() && a.resend_ready(ui, a.reset_resend_at)
            }
            ArcticStep::ResetCode => {
                ui.label(RichText::new(t!("accounts.reset_code_explained")).color(p.muted));
                resend = a.resend_link(ui, a.reset_resend_at);
                ui.add_space(6.0);
                field(ui, &mut a.code, t!("accounts.code"), false, 8);
                ui.add_space(6.0);
                let pw_bad = password_too_short(&a.password).then_some(p.error);
                field_checked(
                    ui,
                    &mut a.password,
                    t!("accounts.new_password_at_least_8"),
                    true,
                    128,
                    pw_bad,
                );
                if password_too_short(&a.password) {
                    ui.label(
                        RichText::new(t!("accounts.password_too_short"))
                            .small()
                            .color(p.error),
                    );
                }
                a.code.trim().len() >= 6 && password_ok(&a.password)
            }
            ArcticStep::Name => {
                ui.label(RichText::new(t!("accounts.name_explained")).color(p.muted));
                ui.add_space(6.0);
                field(ui, &mut a.name, "Steve", false, 16).request_focus();
                let name = a.name.trim();
                !name.is_empty()
                    && name.len() <= 16
                    && name.chars().all(|c| c.is_ascii_alphanumeric() || c == '_')
            }
        };
        if waiting_for_sign_in {
            ui.add_space(6.0);
            ui.label(RichText::new(t!("accounts.waiting_for_previous_sign_in")).color(p.muted));
        } else if let Some(error) = &a.error {
            ui.add_space(6.0);
            ui.label(RichText::new(error).color(p.error));
        }
        ui.add_space(10.0);
        widgets::row(ui, |ui| {
            let back_label = if step == ArcticStep::Name {
                t!("accounts.later")
            } else {
                t!("play.back")
            };
            if widgets::button(ui, p, None, back_label, false).clicked() {
                back = true;
            }
            let can_submit = ready && !busy && !waiting_for_sign_in;
            let clicked = ui
                .add_enabled_ui(can_submit, |ui| {
                    let label = if a.error.is_some() {
                        t!("common.retry")
                    } else {
                        action
                    };
                    widgets::button(ui, p, None, label, true)
                })
                .inner
                .clicked();
            go = can_submit && (clicked || enter);
            if busy {
                ui.spinner();
            }
        });
        if let Some(next) = switch_to
            && !busy
        {
            self.arctic.clear_form();
            self.add_account = AddAccount::Arctic(next);
            return;
        }
        if back && !busy {
            self.arctic.clear_form();
            self.add_account = match step {
                ArcticStep::Totp | ArcticStep::EmailCode(_) | ArcticStep::ResetAsk => {
                    AddAccount::Arctic(ArcticStep::SignIn)
                }
                ArcticStep::ResetCode => AddAccount::Arctic(ArcticStep::ResetAsk),
                ArcticStep::Name => AddAccount::Closed,
                ArcticStep::SignIn | ArcticStep::Create => AddAccount::Choose,
            };
            return;
        }
        if resend {
            self.arctic_resend_code(Some(self.arctic.login.clone()));
            return;
        }
        if !go {
            return;
        }
        if step == ArcticStep::Name {
            #[cfg(feature = "offline-accounts")]
            if self.arctic.info.is_some() {
                self.arctic.busy = true;
                self.arctic.error = None;
                self.tasks
                    .arctic_add_name(self.arctic.name.trim().to_owned());
            }
            return;
        }
        let a = &mut self.arctic;
        let request = Request::start();
        let code = Some(a.code.trim().to_owned());
        let started = match step {
            ArcticStep::SignIn => {
                self.tasks
                    .arctic_sign_in(request, a.login.clone(), a.password.clone(), None, None)
            }
            ArcticStep::Totp => {
                self.tasks
                    .arctic_sign_in(request, a.login.clone(), a.password.clone(), code, None)
            }
            ArcticStep::EmailCode(_) => {
                self.tasks
                    .arctic_sign_in(request, a.login.clone(), a.password.clone(), None, code)
            }
            ArcticStep::Create => {
                let email = Some(a.email.trim().to_owned()).filter(|e| !e.is_empty());
                let has_email = email.is_some();
                let started =
                    self.tasks
                        .arctic_register(request, a.login.clone(), a.password.clone(), email);
                if started && has_email {
                    a.email_resend_at = Some(Instant::now() + RESEND_COOLDOWN);
                }
                started
            }
            ArcticStep::ResetAsk => {
                a.reset_resend_at = Some(Instant::now() + RESEND_COOLDOWN);
                self.tasks.arctic_reset_start(request, a.login.clone());
                true
            }
            ArcticStep::ResetCode => self.tasks.arctic_reset_finish(
                request,
                a.login.clone(),
                a.code.trim().to_owned(),
                a.password.clone(),
            ),
            ArcticStep::Name => unreachable!(),
        };
        if started {
            a.busy = true;
            a.auth_request = Some(request);
            a.error = None;
            ui.ctx().request_repaint_after(
                request.deadline().saturating_duration_since(Instant::now()),
            );
        }
    }

    /// The account card at the top of the Accounts tab.
    pub(crate) fn arctic_card(&mut self, ui: &mut egui::Ui) {
        let p = self.palette();
        let Some(info) = self.arctic.info.clone() else {
            theme::card(p).show(ui, |ui| {
                ui.set_width(ui.available_width());
                ui.label(
                    RichText::new(t!("accounts.arctic_account"))
                        .size(17.0)
                        .strong()
                        .color(p.text),
                );
                let pitch = if self.accounts.active().is_some_and(|a| a.is_microsoft()) {
                    t!("accounts.arctic_account_pitch_microsoft")
                } else {
                    t!("accounts.arctic_account_pitch")
                };
                self.arctic_access_notice(ui, Access::Guest, pitch);
            });
            return;
        };
        let mut change: Option<AccountChange> = None;
        let mut install: Option<CloudInstance> = None;
        let mut sign_out = false;
        let mut sync_now = false;
        let mut open: Option<Manage> = None;
        let busy = self.arctic.busy;
        theme::card(p).show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.horizontal(|ui| {
                ui.label(
                    RichText::new(tf!("accounts.arctic_account_of", login = info.login))
                        .size(17.0)
                        .strong()
                        .color(p.text),
                );
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if self.arctic.signing_out {
                        ui.spinner();
                    }
                    if ui
                        .add_enabled_ui(!self.arctic_name_change_busy(), |ui| {
                            widgets::button(ui, p, None, t!("accounts.sign_out"), false)
                        })
                        .inner
                        .clicked()
                    {
                        sign_out = true;
                    }
                    if ui
                        .add_enabled_ui(!self.arctic.signing_out, |ui| {
                            widgets::button(
                                ui,
                                p,
                                Some(Icon::Refresh),
                                t!("accounts.sync_now"),
                                false,
                            )
                        })
                        .inner
                        .clicked()
                    {
                        sync_now = true;
                    }
                    let status = if self.arctic.sync_request.is_some() {
                        t!("accounts.syncing")
                    } else if self.arctic.sync_ok {
                        t!("accounts.synced")
                    } else {
                        ""
                    };
                    ui.label(RichText::new(status).small().color(p.muted));
                });
            });
            if self.arctic.sync_request.is_none() && self.arctic.sync_error.is_some() {
                sync_now |=
                    self.arctic_access_notice(ui, Access::Failed, t!("accounts.sync_failed"));
            }
            ui.label(
                RichText::new(t!("accounts.settings_and_instances_follow_you"))
                    .small()
                    .color(p.muted),
            );
            ui.add_space(10.0);

            // Recovery address.
            ui.horizontal_wrapped(|ui| {
                let text = match (&info.email, &info.email_pending) {
                    (Some(email), _) => tf!("accounts.recovery_address_is", email = email),
                    (None, Some(pending)) => {
                        tf!("accounts.waiting_for_the_code_sent_to", email = pending)
                    }
                    (None, None) => t!("accounts.no_recovery_address").to_owned(),
                };
                ui.label(RichText::new(text).color(p.text));
                if !info.email_codes {
                    ui.label(
                        RichText::new(t!("accounts.e_mail_codes_not_available_yet"))
                            .small()
                            .color(p.muted),
                    );
                } else {
                    if info.email_pending.is_some() && ui.link(t!("accounts.enter_code")).clicked()
                    {
                        open = Some(Manage::EmailCode);
                    }
                    let label = if info.email.is_some() || info.email_pending.is_some() {
                        t!("accounts.change")
                    } else {
                        t!("accounts.add")
                    };
                    if ui.link(label).clicked() {
                        open = Some(Manage::Email);
                    }
                    if info.email.is_some() && ui.link(t!("accounts.remove")).clicked() {
                        open = Some(Manage::RemoveEmail);
                    }
                }
            });
            // Two-step sign-in.
            ui.horizontal(|ui| {
                let text = if info.two_factor {
                    t!("accounts.two_step_sign_in_is_on")
                } else {
                    t!("accounts.two_step_sign_in_is_off")
                };
                ui.label(RichText::new(text).color(p.text));
                let label = if info.two_factor {
                    t!("accounts.turn_off")
                } else {
                    t!("accounts.turn_on")
                };
                if ui.link(label).clicked() {
                    open = Some(if info.two_factor {
                        Manage::TotpOff
                    } else {
                        Manage::TotpOn
                    });
                }
            });
            ui.horizontal(|ui| {
                if ui.link(t!("accounts.change_password")).clicked() {
                    open = Some(Manage::Password);
                }
                if info.sessions > 1 {
                    ui.label(RichText::new("·").color(p.muted));
                    if ui
                        .link(tf!(
                            "accounts.sign_out_other_devices",
                            n = info.sessions - 1
                        ))
                        .clicked()
                    {
                        change = Some(AccountChange::SignOutOthers);
                    }
                }
            });
            ui.add_space(8.0);
            // One look for every name.
            ui.horizontal(|ui| {
                let ready = !self.arctic_name_change_busy() && !self.arctic.look_mode_pending();
                let mut on = info.shared_look;
                let changed = widgets::switch(ui, p, &mut on).changed();
                let mut retry_clicked = false;
                if self.arctic.shared_look_retry(info.shared_look).is_some() {
                    retry_clicked = ui
                        .add_enabled(ready, egui::Link::new(t!("common.retry")))
                        .clicked();
                    if ui
                        .add_enabled(
                            self.arctic.shared_look_change != SharedLookChange::Changing,
                            egui::Link::new(t!("accounts.cancel")),
                        )
                        .clicked()
                    {
                        self.arctic.shared_look_retry = None;
                    }
                }
                if ready && (changed || retry_clicked) {
                    let active = self.accounts.active().and_then(|a| a.arctic.as_deref());
                    let on = if retry_clicked { !info.shared_look } else { on };
                    change = Some(AccountChange::SharedLook(
                        self.arctic.shared_look_request(on, active, &info),
                    ));
                }
                ui.vertical(|ui| {
                    ui.label(RichText::new(t!("accounts.one_look_for_every_name")).color(p.text));
                    ui.label(
                        RichText::new(t!("accounts.one_look_explained"))
                            .small()
                            .color(p.muted),
                    );
                });
            });

            if !self.arctic.elsewhere.is_empty() {
                ui.add_space(10.0);
                ui.label(
                    RichText::new(t!("accounts.instances_from_your_other_devices"))
                        .strong()
                        .color(p.text),
                );
                for cloud in &self.arctic.elsewhere {
                    ui.horizontal(|ui| {
                        let version = cloud.version.as_deref().unwrap_or_default();
                        ui.label(
                            RichText::new(format!(
                                "{} · {} {version}",
                                cloud.name,
                                cloud.loader.label()
                            ))
                            .color(p.text),
                        );
                        if self.arctic.installing.as_deref() == Some(&cloud.id) {
                            ui.spinner();
                        } else if ui
                            .add_enabled(
                                !self.arctic.signing_out && self.arctic.installing.is_none(),
                                egui::Link::new(t!("accounts.install_here")),
                            )
                            .clicked()
                        {
                            install = Some(cloud.clone());
                        }
                    });
                }
            }
        });
        if let Some(manage) = open
            && !busy
        {
            self.arctic.clear_form();
            self.arctic.email.clear();
            self.arctic.totp = None;
            if manage == Manage::TotpOn {
                self.arctic.busy = true;
                self.tasks.arctic_totp_setup();
            }
            self.arctic.manage = manage;
        }
        if let Some(change) = change
            && !busy
        {
            if matches!(change, AccountChange::SharedLook(_)) {
                self.arctic.shared_look_change = SharedLookChange::Changing;
                self.invalidate_account_looks();
            }
            self.arctic.busy = true;
            self.tasks.arctic_change(change);
        }
        if let Some(cloud) = install
            && let Some(owner) = &self.arctic.sync_owner
        {
            self.arctic.installing = Some(cloud.id.clone());
            self.tasks.arctic_install_instance(owner.clone(), cloud);
        }
        if sync_now && self.arctic.sync_request.is_none() {
            let now = ui.input(|i| i.time);
            self.arctic_sync_now(now);
        }
        if sign_out {
            self.arctic_sign_out(false);
        }
    }

    pub(super) fn arctic_sign_out(&mut self, switch_account: bool) {
        if self.arctic_name_change_busy() {
            return;
        }
        self.tasks.arctic_generation.advance();
        self.tasks.sync_generation.advance();
        self.arctic.busy = true;
        self.arctic.signing_out = true;
        self.arctic.switch_account = switch_account;
        self.arctic.sync_request = None;
        let (logout, saved) =
            account::begin_sign_out(&self.dirs, &arctic_core::cosmetics::base_url());
        if let Err(e) = &saved {
            self.toasts.push(
                Kind::Error,
                t!("tasks.could_not_save_accounts"),
                e.to_string(),
            );
        }
        let names_saved = self.arctic_forget_names();
        self.tasks
            .arctic_sign_out(logout, saved.is_ok() && names_saved);
    }

    /// The small forms opened from the account card.
    pub(crate) fn arctic_manage_dialog(&mut self, ctx: &egui::Context) {
        if self.arctic.manage == Manage::None {
            return;
        }
        let p = self.palette();
        let manage = self.arctic.manage.clone();
        let mut submit: Option<AccountChange> = None;
        let mut close = false;
        let mut resend = false;
        let modal = egui::Modal::new(egui::Id::new("arctic_manage"))
            .frame(super::dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(400.0);
                let enter = ui.input(|i| i.key_pressed(egui::Key::Enter));
                let a = &mut self.arctic;
                let (title, action) = match manage {
                    Manage::Email => (t!("accounts.recovery_e_mail"), t!("accounts.send_code")),
                    Manage::EmailCode => (t!("accounts.check_your_e_mail"), t!("accounts.confirm")),
                    Manage::RemoveEmail => (
                        t!("accounts.remove_recovery_address"),
                        t!("accounts.remove"),
                    ),
                    Manage::Password => {
                        (t!("accounts.change_password"), t!("accounts.set_password"))
                    }
                    Manage::TotpOn => (t!("accounts.two_step_sign_in"), t!("accounts.turn_on")),
                    Manage::TotpOff => (t!("accounts.two_step_sign_in"), t!("accounts.turn_off")),
                    Manage::None => ("", ""),
                };
                ui.label(RichText::new(title).size(20.0).strong().color(p.text));
                ui.add_space(8.0);
                let ready = match manage {
                    Manage::Email => {
                        ui.label(
                            RichText::new(t!("accounts.recovery_e_mail_explained")).color(p.muted),
                        );
                        ui.add_space(6.0);
                        field(ui, &mut a.email, "you@example.com", false, 254);
                        ui.add_space(6.0);
                        field(ui, &mut a.password, t!("accounts.your_password"), true, 128);
                        a.email.contains('@') && !a.password.is_empty()
                    }
                    Manage::EmailCode => {
                        ui.label(
                            RichText::new(t!("accounts.enter_the_code_we_mailed")).color(p.muted),
                        );
                        resend = a.resend_link(ui, a.email_resend_at);
                        ui.add_space(6.0);
                        field(ui, &mut a.code, "123456", false, 8);
                        a.code.trim().len() >= 6
                    }
                    Manage::RemoveEmail => {
                        ui.label(
                            RichText::new(t!("accounts.remove_address_explained")).color(p.muted),
                        );
                        ui.add_space(6.0);
                        field(ui, &mut a.password, t!("accounts.your_password"), true, 128);
                        !a.password.is_empty()
                    }
                    Manage::Password => {
                        field(
                            ui,
                            &mut a.password,
                            t!("accounts.current_password"),
                            true,
                            128,
                        );
                        ui.add_space(6.0);
                        let pw2_bad = password_too_short(&a.password2).then_some(p.error);
                        field_checked(
                            ui,
                            &mut a.password2,
                            t!("accounts.new_password_at_least_8"),
                            true,
                            128,
                            pw2_bad,
                        );
                        if password_too_short(&a.password2) {
                            ui.label(
                                RichText::new(t!("accounts.password_too_short"))
                                    .small()
                                    .color(p.error),
                            );
                        }
                        ui.label(
                            RichText::new(t!("accounts.other_devices_sign_in_again"))
                                .small()
                                .color(p.muted),
                        );
                        !a.password.is_empty() && password_ok(&a.password2)
                    }
                    Manage::TotpOn => match &a.totp {
                        None => {
                            ui.horizontal(|ui| {
                                ui.spinner();
                                ui.label(RichText::new(t!("accounts.one_moment")).color(p.muted));
                            });
                            false
                        }
                        Some(enrollment) => {
                            ui.label(RichText::new(t!("accounts.totp_explained")).color(p.muted));
                            ui.add_space(6.0);
                            let login = a.info.as_ref().map(|info| info.login.as_str());
                            if let Some(qr) = enrollment.qr(ui.ctx(), login) {
                                let pixels_per_point = ui.ctx().pixels_per_point();
                                let modules = qr.size()[0] as f32;
                                let scale = (168.0 * pixels_per_point / modules).round().max(1.0);
                                let side = modules * scale / pixels_per_point;
                                ui.image((qr.id(), egui::Vec2::splat(side)));
                                ui.add_space(6.0);
                            }
                            let secret = &enrollment.setup.secret;
                            widgets::row(ui, |ui| {
                                ui.label(RichText::new(secret).monospace().color(p.text));
                                if widgets::button(
                                    ui,
                                    p,
                                    Some(Icon::Copy),
                                    t!("accounts.copy"),
                                    false,
                                )
                                .clicked()
                                {
                                    ui.ctx().copy_text(secret.clone());
                                }
                            });
                            ui.add_space(6.0);
                            field(ui, &mut a.code, t!("accounts.code_from_the_app"), false, 8);
                            a.code.trim().len() >= 6
                        }
                    },
                    Manage::TotpOff => {
                        field(ui, &mut a.password, t!("accounts.your_password"), true, 128);
                        ui.add_space(6.0);
                        field(ui, &mut a.code, t!("accounts.code_from_the_app"), false, 8);
                        !a.password.is_empty() && a.code.trim().len() >= 6
                    }
                    Manage::None => false,
                };
                if let Some(error) = &a.error {
                    ui.add_space(6.0);
                    ui.label(RichText::new(error).color(p.error));
                }
                ui.add_space(10.0);
                let busy = a.busy || (manage == Manage::EmailCode && a.resend_request.is_some());
                let mut go = false;
                widgets::row(ui, |ui| {
                    if widgets::button(ui, p, None, t!("accounts.cancel"), false).clicked() {
                        close = true;
                    }
                    let clicked = ui
                        .add_enabled_ui(ready && !busy, |ui| {
                            widgets::button(ui, p, None, action, true)
                        })
                        .inner
                        .clicked();
                    go = ready && !busy && (clicked || enter);
                    if busy && a.totp.is_some() || busy && manage != Manage::TotpOn {
                        ui.spinner();
                    }
                });
                if go {
                    let code = a.code.trim().to_owned();
                    submit = Some(match manage {
                        Manage::Email => AccountChange::Email {
                            email: a.email.trim().to_owned(),
                            password: a.password.clone(),
                        },
                        Manage::EmailCode => AccountChange::VerifyEmail(code),
                        Manage::RemoveEmail => AccountChange::RemoveEmail {
                            password: a.password.clone(),
                        },
                        Manage::Password => AccountChange::Password {
                            old: a.password.clone(),
                            new: a.password2.clone(),
                        },
                        Manage::TotpOn => AccountChange::TotpEnable(code),
                        Manage::TotpOff | Manage::None => AccountChange::TotpDisable {
                            password: a.password.clone(),
                            code,
                        },
                    });
                }
            });
        if resend {
            self.arctic_resend_code(None);
        } else if let Some(change) = submit {
            if matches!(change, AccountChange::Email { .. }) {
                self.arctic.email_resend_at = Some(Instant::now() + RESEND_COOLDOWN);
            }
            self.arctic.busy = true;
            self.arctic.error = None;
            self.tasks.arctic_change(change);
        }
        if close || modal.should_close() {
            self.arctic.manage = Manage::None;
            self.arctic.totp = None;
            self.arctic.clear_form();
        }
    }
}

#[cfg(all(test, feature = "offline-accounts"))]
mod name_tests {
    use super::*;
    use arctic_core::arctic_account::Identity;
    use arctic_core::auth::offline;

    #[test]
    fn an_owned_name_stays_a_guest_and_is_not_queued_again() {
        let mut store = AccountStore::default();
        store.upsert(offline::guest("AlreadyHeld").unwrap()); // i18n-ignore
        let failed = std::collections::HashMap::from([(
            next_name_claim(&store, &Default::default(), 0.0)
                .unwrap()
                .id
                .clone(),
            NameClaimFailure::Unavailable,
        )]);

        assert!(matches!(
            failed.values().next(),
            Some(NameClaimFailure::Unavailable)
        ));
        assert!(next_name_claim(&store, &failed, 0.0).is_none());
        assert!(!store.active().unwrap().on_arctic());
    }

    #[test]
    fn transient_failures_keep_retrying_at_the_backoff_cap() {
        let mut store = AccountStore::default();
        let local = offline::guest("RetryPilot").unwrap(); // i18n-ignore
        store.upsert(local.clone());
        let mut failed = std::collections::HashMap::new();

        let mut now = 0.0;
        for (attempt, delay) in [5.0, 15.0, 30.0, 60.0, 300.0, 300.0, 300.0]
            .into_iter()
            .enumerate()
        {
            let error = match attempt % 3 {
                0 => arctic_core::Error::Http(String::new()),
                1 => arctic_core::Error::ArcticRequestTimedOut,
                _ => arctic_core::Error::ArcticRequestTransient(String::new()),
            };
            assert_eq!(next_name_claim(&store, &failed, now), Some(&local));
            let failure = NameClaimFailure::record(failed.get(&local.id), error, now);
            failed.insert(local.id.clone(), failure);
            assert!(next_name_claim(&store, &failed, now + delay - 0.01).is_none());
            now += delay;
        }
        assert_eq!(next_name_claim(&store, &failed, now), Some(&local));
    }

    #[test]
    fn permanent_claim_refusals_show_an_error_without_retrying() {
        use arctic_core::Error;

        let mut store = AccountStore::default();
        let local = offline::guest("LocalPilot").unwrap(); // i18n-ignore
        store.upsert(local.clone());
        let mut ui = ArcticUi::default();
        for error in [
            Error::Auth("wrong key".into()),
            Error::Other("name is held by another key".into()),
            Error::Other("forbidden".into()),
            Error::Other("invalid name".into()),
        ] {
            ui.claim_failed
                .insert(local.id.clone(), NameClaimFailure::record(None, error, 0.0));
            assert!(next_name_claim(&store, &ui.claim_failed, 10_000.0).is_none());
            assert_eq!(
                ui.claim_note(&local.id),
                Some(t!("accounts.could_not_add_name_retry"))
            );
        }
    }

    #[test]
    fn recovering_the_session_makes_waiting_claims_due_without_resetting_conflicts() {
        let mut ui = ArcticUi {
            claim_failed: [
                (
                    "waiting".into(),
                    NameClaimFailure::Retry {
                        failures: 4,
                        at: 300.0,
                    },
                ),
                ("owned".into(), NameClaimFailure::Unavailable),
                ("limit".into(), NameClaimFailure::Limit),
            ]
            .into(),
            ..Default::default()
        };
        ui.claim_session_refreshed(true);
        assert!(matches!(
            ui.claim_failed["waiting"],
            NameClaimFailure::Retry { at: 300.0, .. }
        ));
        ui.claim_session_refreshed(false);
        ui.claim_session_refreshed(true);
        assert!(matches!(
            ui.claim_failed["waiting"],
            NameClaimFailure::Retry {
                failures: 4,
                at: 0.0
            }
        ));
        assert!(matches!(
            ui.claim_failed["owned"],
            NameClaimFailure::Unavailable
        ));
        assert!(matches!(ui.claim_failed["limit"], NameClaimFailure::Limit));
    }

    #[test]
    fn identity_changes_requeue_limits_once_per_change() {
        let mut store = AccountStore::default();
        let local = offline::guest("ExtraPilot").unwrap(); // i18n-ignore
        store.upsert(local.clone());
        let failure = NameClaimFailure::record(None, arctic_core::Error::ArcticNameLimit, 0.0);
        assert!(matches!(failure, NameClaimFailure::Limit));
        let identity = |id: &str| Identity {
            id: id.into(),
            name: id.into(),
            kind: "name".into(),
        };
        let original = AccountInfo {
            identities: vec![identity("first"), identity("second")],
            ..Default::default()
        };
        for (identities, changed) in [
            (vec![identity("first"), identity("second")], false),
            (vec![identity("second"), identity("first")], false),
            (vec![identity("first")], true),
            (vec![identity("first"), identity("third")], true),
            (
                vec![identity("first"), identity("second"), identity("third")],
                true,
            ),
        ] {
            let mut ui = ArcticUi {
                info: Some(original.clone()),
                ..Default::default()
            };
            ui.claim_failed.insert(local.id.clone(), failure);
            assert!(next_name_claim(&store, &ui.claim_failed, 10_000.0).is_none());
            let fresh = AccountInfo {
                identities,
                ..original.clone()
            };
            ui.requeue_name_limits(&fresh);
            assert_eq!(
                next_name_claim(&store, &ui.claim_failed, 10_000.0).is_some(),
                changed
            );

            ui.info = Some(fresh.clone());
            ui.claim_failed.insert(local.id.clone(), failure);
            ui.requeue_name_limits(&fresh);
            assert!(next_name_claim(&store, &ui.claim_failed, 20_000.0).is_none());
        }
    }

    #[test]
    fn a_preexisting_guest_keeps_its_local_identity_on_sign_out() {
        let mut store = AccountStore::default();
        let mut failed = Default::default();
        assert!(next_name_claim(&store, &failed, 0.0).is_none());

        let local = offline::guest("NewPilot").unwrap(); // i18n-ignore
        store.upsert(local.clone());
        assert_eq!(next_name_claim(&store, &failed, 0.0), Some(&local));
        let info = AccountInfo {
            identities: vec![Identity {
                id: local.uuid.clone(),
                name: local.username.clone(),
                kind: "legacy".into(),
            }],
            ..Default::default()
        };
        assert!(reconcile_names(&mut store, &info, &mut failed));
        assert!(store.active().unwrap().on_arctic());
        assert!(next_name_claim(&store, &failed, 0.0).is_none());

        assert!(store.release_arctic(|_| false));
        assert_eq!(store.active(), Some(&local));
    }

    #[test]
    fn a_same_spelled_scoped_name_leaves_the_other_accounts_legacy_name_guest_only() {
        let mut store = AccountStore::default();
        let local = offline::guest("AlreadyHeld").unwrap(); // i18n-ignore
        store.upsert(local.clone());
        let scoped = "11223344556687778899aabbccddeeff";
        let info = AccountInfo {
            identities: vec![Identity {
                id: scoped.into(),
                name: local.username.clone(),
                kind: "name".into(),
            }],
            ..Default::default()
        };
        let mut ui = ArcticUi::default();

        assert!(reconcile_names(&mut store, &info, &mut ui.claim_failed));
        assert_eq!(store.active(), Some(&local));
        assert_eq!(next_name_claim(&store, &ui.claim_failed, 0.0), Some(&local));
        let account_name = store
            .accounts
            .iter()
            .find(|a| a.arctic.as_deref() == Some(scoped))
            .unwrap();
        assert!(account_name.created_by_arctic);
        assert_eq!(account_name.identity().username, local.username);
        assert_eq!(account_name.identity().uuid, local.uuid);
        let account_name_id = account_name.id.clone();

        ui.claim_failed
            .insert(local.id.clone(), NameClaimFailure::Scoped);
        assert!(!reconcile_names(&mut store, &info, &mut ui.claim_failed));
        assert!(next_name_claim(&store, &ui.claim_failed, 0.0).is_none());
        assert!(ui.claim_note(&local.id).is_none());
        assert_eq!(store.active(), Some(&local));
        assert!(store.set_active(&account_name_id));
        assert!(store.keep_removed_arctic_name(scoped));
        assert_eq!(store.active(), Some(&local));
        assert_eq!(store.accounts, vec![local]);
    }

    #[test]
    fn a_refresh_recovers_an_adoption_whose_reply_was_lost() {
        let mut store = AccountStore::default();
        let local = offline::guest("LostReply").unwrap(); // i18n-ignore
        store.upsert(local.clone());
        let info = AccountInfo {
            identities: vec![Identity {
                id: local.uuid.clone(),
                name: local.username.clone(),
                kind: "legacy".into(),
            }],
            ..Default::default()
        };
        for failure in [
            NameClaimFailure::record(None, arctic_core::Error::ArcticNameOwned, 0.0),
            NameClaimFailure::Unavailable,
        ] {
            let mut store = store.clone();
            let mut ui = ArcticUi::default();
            ui.claim_failed.insert(local.id.clone(), failure);
            assert!(next_name_claim(&store, &ui.claim_failed, 0.0).is_none());
            assert!(reconcile_names(&mut store, &info, &mut ui.claim_failed));
            assert!(ui.claim_note(&local.id).is_none());
            assert_eq!(
                store.active().unwrap().arctic.as_deref(),
                Some(local.uuid.as_str())
            );
        }
    }

    #[test]
    fn a_removed_name_remains_guest_only_across_reloads() {
        let mut store = AccountStore::default();
        let identity = "11223344556687778899aabbccddeeff";
        store.upsert(offline::in_account(identity, "Pilot").unwrap()); // i18n-ignore

        assert!(store.keep_removed_arctic_name(identity));
        let store: AccountStore =
            serde_json::from_slice(&serde_json::to_vec(&store).unwrap()).unwrap();
        let local = store.active().unwrap();
        assert!(local.guest && !local.on_arctic());
        assert!(next_name_claim(&store, &Default::default(), 0.0).is_none());
    }

    #[test]
    fn removing_a_scoped_name_leaves_the_existing_guest_excluded_after_a_limit_retry() {
        let guest = offline::guest("Pilot").unwrap(); // i18n-ignore
        let scoped = Identity {
            id: "11223344556687778899aabbccddeeff".into(),
            name: guest.username.clone(),
            kind: "name".into(),
        };
        let previous = AccountInfo {
            identities: vec![scoped.clone()],
            ..Default::default()
        };
        let mut store = AccountStore::default();
        store.upsert(guest.clone());
        let mut ui = ArcticUi {
            info: Some(previous.clone()),
            ..Default::default()
        };
        assert!(reconcile_names(&mut store, &previous, &mut ui.claim_failed));
        ui.claim_failed
            .insert(guest.id.clone(), NameClaimFailure::Limit);

        let fresh = AccountInfo::default();
        ui.requeue_name_limits(&fresh);
        assert!(reconcile_names(&mut store, &fresh, &mut ui.claim_failed));
        assert!(ui.claim_failed.is_empty());
        let mut store: AccountStore =
            serde_json::from_slice(&serde_json::to_vec(&store).unwrap()).unwrap();
        assert_eq!(store.active(), Some(&guest));
        assert!(!guest.on_arctic());
        assert!(next_name_claim(&store, &ui.claim_failed, 0.0).is_none());

        // Explicit Add name brings in a scoped identity while preserving the original guest.
        let added = AccountInfo {
            identities: vec![Identity {
                id: "11223344556687778899aabbccdde000".into(),
                ..scoped
            }],
            ..Default::default()
        };
        assert!(reconcile_names(&mut store, &added, &mut ui.claim_failed));
        assert!(
            store
                .accounts
                .iter()
                .any(|entry| entry.created_by_arctic && entry.on_arctic())
        );
        assert!(next_name_claim(&store, &ui.claim_failed, 0.0).is_none());
    }

    #[test]
    fn add_name_translates_typed_failures() {
        use arctic_core::Error;
        assert_eq!(
            add_name_error(&Error::ArcticNameOwned),
            t!("accounts.older_server_shared_name")
        );
        assert_eq!(
            add_name_error(&Error::ArcticNameLimit),
            t!("accounts.name_limit")
        );
        assert_eq!(
            add_name_error(&Error::ArcticRequestTransient(String::new())),
            t!("accounts.could_not_add_name_retry")
        );
    }
}

#[cfg(test)]
#[test]
fn a_sync_timeout_schedules_an_early_retry_even_without_setting_changes() {
    let mut arctic = ArcticUi {
        synced_at: Some(0.0),
        ..Default::default()
    };
    assert!(!arctic.sync_due(25.0));
    arctic.sync_timed_out(25.0);
    assert!(!arctic.sync_due(29.99));
    assert!(arctic.sync_due(30.0));
}

#[cfg(test)]
mod validation_tests {
    use super::*;

    #[test]
    fn empty_fields_stay_neutral() {
        assert!(!password_too_short(""));
        assert!(!login_invalid(""));
        assert!(!confirm_differs("abc", ""));
        assert!(!confirm_differs("", ""));
    }

    #[test]
    fn password_length_boundaries_match_password_ok() {
        for n in [1, 7, 8, 9, 127, 128, 129] {
            let pw = "a".repeat(n);
            assert_eq!(password_too_short(&pw), !password_ok(&pw), "len {n}");
        }
        assert!(password_too_short("1234567"));
        assert!(!password_too_short("12345678"));
        assert!(!password_too_short(&"a".repeat(128)));
        assert!(password_too_short(&"a".repeat(129)));
    }

    #[test]
    fn password_length_is_bytes() {
        // 4 chars, 8 bytes: accepted by password_ok, so no warning.
        assert!(!password_too_short("üüüü"));
        // 2 chars, 6 bytes: still too short; 3 chars, 9 bytes: accepted.
        assert!(password_too_short("日本"));
        assert!(!password_too_short("日本語"));
    }

    #[test]
    fn username_and_confirm() {
        assert!(login_invalid("ab"));
        assert!(login_invalid("bad name"));
        assert!(!login_invalid("brksfrb"));
        assert!(confirm_differs("password1", "password"));
        assert!(!confirm_differs("password1", "password1"));
    }
}
