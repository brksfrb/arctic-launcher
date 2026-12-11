//! Background work for the Arctic account: signing in, managing it, and sync.

use arctic_core::arctic_account::{
    self as account, AccountInfo, CloudInstance, Identity, SignIn, Synced, TotpSetup,
};
use arctic_core::auth::Account;
use arctic_core::cosmetics;
use arctic_core::settings::Settings;

use crate::tasks::{Event, Outcome, Tasks};

/// What came back from the account's background work.
pub enum ArcticEvent {
    /// Signing in, signing up or a password reset finished (or needs a code).
    SignedIn(Outcome<SignIn>),
    /// The account as the server has it now.
    Info(Outcome<AccountInfo>),
    /// A reset code was asked for.
    ResetSent(Outcome<()>),
    NameAdded(Outcome<Identity>),
    /// A local account (by local id) was moved into, or attached to, the Arctic account.
    Adopted(String, Outcome<Identity>),
    /// A change to the account went through (the text to show) or didn't.
    Changed(Outcome<&'static str>),
    Totp(Outcome<TotpSetup>),
    Synced(Box<Outcome<Synced>>),
    /// One of the account's instances was installed here: its name and the mods left out.
    CloudInstalled(Outcome<(String, Vec<String>)>),
    SignedOut,
}

/// A change to the signed-in account.
pub enum AccountChange {
    Password { old: String, new: String },
    Email { email: String, password: String },
    VerifyEmail(String),
    RemoveEmail { password: String },
    TotpEnable(String),
    TotpDisable { password: String, code: String },
    SharedLook { on: bool, from: Option<String> },
    SignOutOthers,
    RemoveIdentity(String),
}

impl Tasks {
    fn arctic(&self, event: ArcticEvent) {
        self.send(Event::Arctic(event));
    }

    pub fn arctic_sign_in(
        &self,
        login: String,
        password: String,
        totp: Option<String>,
        email_code: Option<String>,
    ) {
        self.run(move |t| {
            let base = cosmetics::base_url();
            let result = account::sign_in(
                t.dirs(),
                &base,
                &login,
                &password,
                totp.as_deref(),
                email_code.as_deref(),
            )
            .map_err(|e| e.to_string());
            t.arctic(ArcticEvent::SignedIn(result));
        });
    }

    pub fn arctic_register(&self, login: String, password: String, email: Option<String>) {
        self.run(move |t| {
            let base = cosmetics::base_url();
            let result = account::register(t.dirs(), &base, &login, &password, email.as_deref())
                .map(SignIn::Done)
                .map_err(|e| e.to_string());
            t.arctic(ArcticEvent::SignedIn(result));
        });
    }

    pub fn arctic_reset_start(&self, login: String) {
        self.run(move |t| {
            let result =
                account::reset_start(&cosmetics::base_url(), &login).map_err(|e| e.to_string());
            t.arctic(ArcticEvent::ResetSent(result));
        });
    }

    pub fn arctic_reset_finish(&self, login: String, code: String, password: String) {
        self.run(move |t| {
            let base = cosmetics::base_url();
            let result = account::reset_finish(t.dirs(), &base, &login, &code, &password)
                .map(SignIn::Done)
                .map_err(|e| e.to_string());
            t.arctic(ArcticEvent::SignedIn(result));
        });
    }

    pub fn arctic_refresh(&self) {
        self.run(|t| {
            let result =
                account::refresh(t.dirs(), &cosmetics::base_url()).map_err(|e| e.to_string());
            t.arctic(ArcticEvent::Info(result));
        });
    }

    pub fn arctic_sign_out(&self) {
        self.run(|t| {
            if let Err(e) = account::sign_out(t.dirs(), &cosmetics::base_url()) {
                log::warn!("Arctic account sign-out: {e}");
            }
            t.arctic(ArcticEvent::SignedOut);
        });
    }

    pub fn arctic_add_name(&self, name: String) {
        self.run(move |t| {
            let result = account::add_name(t.dirs(), &cosmetics::base_url(), &name)
                .map_err(|e| e.to_string());
            t.arctic(ArcticEvent::NameAdded(result));
        });
    }

    /// Move an old offline name into the account, or attach a Microsoft account: its own
    /// cosmetics sign-in is the proof that it is this player's.
    pub fn arctic_adopt(&self, local: Account) {
        self.run(move |t| {
            let id = local.id.clone();
            let result = (|| {
                let local = t.fresh_account(local)?;
                let base = cosmetics::base_url();
                let token = cosmetics::token_for(t.dirs(), &base, &local)?;
                account::adopt(t.dirs(), &base, &token)
            })()
            .map_err(|e| e.to_string());
            t.arctic(ArcticEvent::Adopted(id, result));
        });
    }

    pub fn arctic_change(&self, change: AccountChange) {
        self.run(move |t| {
            let dirs = t.dirs();
            let base = cosmetics::base_url();
            let result = match change {
                AccountChange::Password { old, new } => {
                    account::change_password(dirs, &base, &old, &new)
                        .map(|()| crate::t!("accounts.password_changed"))
                }
                AccountChange::Email { email, password } => {
                    account::set_email(dirs, &base, &email, &password)
                        .map(|()| crate::t!("accounts.code_sent_to_that_address"))
                }
                AccountChange::VerifyEmail(code) => account::verify_email(dirs, &base, &code)
                    .map(|()| crate::t!("accounts.recovery_address_confirmed")),
                AccountChange::RemoveEmail { password } => {
                    account::remove_email(dirs, &base, &password)
                        .map(|()| crate::t!("accounts.recovery_address_removed"))
                }
                AccountChange::TotpEnable(code) => account::totp_enable(dirs, &base, &code)
                    .map(|()| crate::t!("accounts.two_step_sign_in_is_on")),
                AccountChange::TotpDisable { password, code } => {
                    account::totp_disable(dirs, &base, &password, &code)
                        .map(|()| crate::t!("accounts.two_step_sign_in_is_off"))
                }
                AccountChange::SharedLook { on, from } => {
                    account::set_shared_look(dirs, &base, on, from.as_deref()).map(|()| {
                        if on {
                            crate::t!("accounts.one_look_for_every_name")
                        } else {
                            crate::t!("accounts.each_name_has_its_own_look")
                        }
                    })
                }
                AccountChange::SignOutOthers => account::sign_out_others(dirs, &base)
                    .map(|()| crate::t!("accounts.signed_out_everywhere_else")),
                AccountChange::RemoveIdentity(id) => account::remove_identity(dirs, &base, &id)
                    .map(|()| crate::t!("accounts.removed_from_your_account")),
            }
            .map_err(|e| e.to_string());
            t.arctic(ArcticEvent::Changed(result));
        });
    }

    pub fn arctic_totp_setup(&self) {
        self.run(|t| {
            let result =
                account::totp_setup(t.dirs(), &cosmetics::base_url()).map_err(|e| e.to_string());
            t.arctic(ArcticEvent::Totp(result));
        });
    }

    /// Sync settings and the instance list, as the Arctic account or, with none signed in, as
    /// the active Microsoft account.
    pub fn arctic_sync(&self, settings: Settings, active: Option<Account>) {
        self.run(move |t| {
            let base = cosmetics::base_url();
            let result = (|| {
                let active = match active {
                    Some(a) if a.is_microsoft() => Some(t.fresh_account(a)?),
                    other => other,
                };
                let token = account::sync_token(t.dirs(), &base, active.as_ref())
                    .ok_or_else(|| arctic_core::Error::Other("no account to sync with".into()))?;
                account::sync_all(t.dirs(), &base, &token, &settings)
            })()
            .map_err(|e| e.to_string());
            t.arctic(ArcticEvent::Synced(Box::new(result)));
        });
    }

    pub fn arctic_install_instance(&self, cloud: CloudInstance) {
        self.run(move |t| {
            let result = account::install_cloud_instance(t.dirs(), &cloud, &|_| {})
                .map(|(instance, skipped)| {
                    (
                        instance.name,
                        skipped.into_iter().map(|s| s.title).collect::<Vec<_>>(),
                    )
                })
                .map_err(|e| e.to_string());
            t.arctic(ArcticEvent::CloudInstalled(result));
        });
    }
}
