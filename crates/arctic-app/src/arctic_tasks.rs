//! Background work for the Arctic account: signing in, managing it, and sync.

use arctic_core::arctic_account::{
    self as account, AccountInfo, CloudInstance, Identity, Logout, SignIn, SyncOwner, Synced,
    TotpSetup,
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
    Synced(SyncOwner, Box<Outcome<Synced>>),
    IdentityRemoved(String, Outcome<()>),
    /// One of the account's instances was installed here: its name and the mods left out.
    CloudInstalled(Outcome<(String, Vec<String>)>),
    SignedOut(Outcome<()>),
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
}

impl Tasks {
    fn arctic(&self, event: ArcticEvent) {
        self.send(Event::Arctic(self.arctic_generation.clone(), event));
    }

    fn run_arctic(&self, job: impl FnOnce(&Tasks) + Send + 'static) {
        self.run(move |t| {
            if t.arctic_generation.is_current() {
                job(t);
            }
        });
    }

    pub fn arctic_sign_in(
        &self,
        login: String,
        password: String,
        totp: Option<String>,
        email_code: Option<String>,
    ) {
        self.run_arctic(move |t| {
            let base = cosmetics::base_url();
            let result = account::sign_in(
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

    pub fn arctic_register(
        &self,
        login: String,
        password: String,
        email: Option<String>,
        owner_code: String,
    ) {
        self.run_arctic(move |t| {
            let base = cosmetics::base_url();
            let result = account::register(
                &base,
                &login,
                &password,
                email.as_deref(),
                Some(&owner_code),
            )
            .map(Box::new)
            .map(SignIn::Done)
            .map_err(|e| e.to_string());
            t.arctic(ArcticEvent::SignedIn(result));
        });
    }

    pub fn arctic_reset_start(&self, login: String) {
        self.run_arctic(move |t| {
            let result =
                account::reset_start(&cosmetics::base_url(), &login).map_err(|e| e.to_string());
            t.arctic(ArcticEvent::ResetSent(result));
        });
    }

    pub fn arctic_reset_finish(&self, login: String, code: String, password: String) {
        self.run_arctic(move |t| {
            let base = cosmetics::base_url();
            let result = account::reset_finish(&base, &login, &code, &password)
                .map(Box::new)
                .map(SignIn::Done)
                .map_err(|e| e.to_string());
            t.arctic(ArcticEvent::SignedIn(result));
        });
    }

    pub fn arctic_refresh(&self) {
        self.run_arctic(|t| {
            let result = account::refresh(t.dirs(), &cosmetics::base_url(), &t.arctic_generation)
                .map_err(|e| e.to_string());
            t.arctic(ArcticEvent::Info(result));
        });
    }

    pub fn arctic_sign_out(&self, logout: Logout) {
        // Revoke even if the UI has already moved to another profile.
        self.run(move |t| {
            let result = logout.revoke(t.dirs()).map_err(|e| e.to_string());
            t.arctic(ArcticEvent::SignedOut(result));
        });
    }

    pub fn arctic_forget_tokens(&self, base: String, ids: Vec<String>) {
        self.run(move |t| cosmetics::forget_arctic_tokens(t.dirs(), &base, &ids));
    }

    pub fn arctic_remove_identity(&self, id: String) {
        self.run_arctic(move |t| {
            let result = account::remove_identity(
                t.dirs(),
                &cosmetics::base_url(),
                &t.arctic_generation,
                &id,
            )
            .map_err(|e| e.to_string());
            t.arctic(ArcticEvent::IdentityRemoved(id, result));
        });
    }

    pub fn arctic_add_name(&self, name: String) {
        self.run_arctic(move |t| {
            let result = account::add_name(t.dirs(), &cosmetics::base_url(), &name)
                .map_err(|e| e.to_string());
            t.arctic(ArcticEvent::NameAdded(result));
        });
    }

    /// Move an old offline name into the account, or attach a Microsoft account: its own
    /// cosmetics sign-in is the proof that it is this player's.
    pub fn arctic_adopt(&self, local: Account) {
        self.run_arctic(move |t| {
            let id = local.id.clone();
            let result = (|| {
                let local = t.fresh_account(local)?;
                let base = cosmetics::base_url();
                let token = cosmetics::token_for(t.dirs(), &base, &local)?;
                if !t.arctic_generation.is_current() {
                    return Err(arctic_core::Error::Other(
                        "the active session changed".into(),
                    ));
                }
                account::adopt(t.dirs(), &base, &token)
            })()
            .map_err(|e| e.to_string());
            t.arctic(ArcticEvent::Adopted(id, result));
        });
    }

    pub fn arctic_change(&self, change: AccountChange) {
        self.run_arctic(move |t| {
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
            }
            .map_err(|e| e.to_string());
            t.arctic(ArcticEvent::Changed(result));
        });
    }

    pub fn arctic_totp_setup(&self) {
        self.run_arctic(|t| {
            let result =
                account::totp_setup(t.dirs(), &cosmetics::base_url()).map_err(|e| e.to_string());
            t.arctic(ArcticEvent::Totp(result));
        });
    }

    /// Sync settings and the instance list, as the Arctic account or, with none signed in, as
    /// the active Microsoft account.
    pub fn arctic_sync(&self, owner: SyncOwner, settings: Settings, active: Option<Account>) {
        self.run_arctic(move |t| {
            let base = cosmetics::base_url();
            let result = (|| {
                let session = if let Some(session) = account::arctic_sync_session(t.dirs(), &base) {
                    session
                } else {
                    let active = active.filter(Account::is_microsoft).ok_or_else(|| {
                        arctic_core::Error::Other("no account to sync with".into())
                    })?;
                    let active = t.fresh_account(active)?;
                    account::microsoft_sync_session(t.dirs(), &base, &active)?
                };
                if session.owner != owner {
                    return Err(arctic_core::Error::Other(
                        "the active sync account changed".into(),
                    ));
                }
                account::sync_all(t.dirs(), &session, &t.arctic_generation, &settings)
            })()
            .map_err(|e| e.to_string());
            t.arctic(ArcticEvent::Synced(owner, Box::new(result)));
        });
    }

    pub fn arctic_install_instance(&self, owner: SyncOwner, cloud: CloudInstance) {
        self.run_arctic(move |t| {
            let result = account::install_cloud_instance(
                t.dirs(),
                &owner,
                &t.arctic_generation,
                &cloud,
                &|_| {},
            )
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
