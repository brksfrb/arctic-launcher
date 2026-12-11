//! Accounts: offline and Microsoft, plus the multi-account store.
//!
//! Tokens live only in `accounts.json` inside the local data dir, encrypted
//! for this Windows user (see [`crate::secret`]), and stay encrypted in
//! memory until the moment they're used.

pub mod avatar;
pub mod microsoft;
/// Offline (username-only) accounts: only in builds with the `offline-accounts` feature.
#[cfg(any(feature = "offline-accounts", test))]
pub mod offline;

use std::time::{SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};

use crate::secret::Secret;
use crate::storage::{DataDirs, load_json, save_json};
use crate::{Error, Result};

/// Refresh Minecraft tokens this long before they actually expire.
const REFRESH_MARGIN_SECS: u64 = 5 * 60;

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Account {
    /// Local, stable id (independent of the Minecraft UUID).
    pub id: String,
    /// In-game name.
    pub username: String,
    /// Minecraft profile UUID, without dashes.
    pub uuid: String,
    pub kind: AccountKind,
    /// An in-game name inside the player's Arctic account: its id on the Arctic server. Cosmetics
    /// and friends sign in through the account (see [`crate::arctic_account`]), not a key on this PC.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub arctic: Option<String>,
    /// An offline guest when it is not linked to an Arctic account.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub guest: bool,
    /// The Arctic account itself made this entry (it wasn't on this PC before signing in): signing
    /// out removes it. An entry that was here first only loses its `arctic` tie.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub created_by_arctic: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum AccountKind {
    #[cfg(any(feature = "offline-accounts", test))]
    Offline,
    Microsoft(MicrosoftSession),
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct MicrosoftSession {
    /// Microsoft (MSA) refresh token, used to mint new Minecraft tokens.
    pub refresh_token: Secret,
    /// Minecraft services access token passed to the game.
    pub access_token: Secret,
    /// Unix seconds when `access_token` expires.
    pub expires_at: u64,
    pub xuid: Option<String>,
    /// Microsoft refused the refresh token for good: only a new sign-in helps.
    /// The dead token is cleared, so it is never sent again.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub relogin: bool,
}

/// Everything the launch pipeline needs to know about the player.
#[derive(Debug, Clone)]
pub struct LaunchIdentity {
    pub username: String,
    pub uuid: String,
    pub access_token: String,
    /// `msa` or `legacy`.
    pub user_type: &'static str,
    pub xuid: String,
}

impl Account {
    pub fn is_microsoft(&self) -> bool {
        matches!(self.kind, AccountKind::Microsoft(_))
    }

    /// Whether this account has an identity on the Arctic server (cosmetics, friends): every
    /// account but a guest.
    pub fn on_arctic(&self) -> bool {
        self.arctic.is_some() || !self.guest
    }

    pub fn kind_label(&self) -> &'static str {
        match self.kind {
            #[cfg(any(feature = "offline-accounts", test))]
            AccountKind::Offline => "Offline",
            AccountKind::Microsoft(_) => "Microsoft",
        }
    }

    /// True when a Microsoft token is expired or about to expire (and can still be refreshed).
    pub fn needs_refresh(&self, now: u64) -> bool {
        self.minecraft_refresh_at().is_some_and(|at| now >= at)
    }

    /// Unix seconds when this Minecraft session enters the refresh window.
    pub fn minecraft_refresh_at(&self) -> Option<u64> {
        match &self.kind {
            #[cfg(any(feature = "offline-accounts", test))]
            AccountKind::Offline => None,
            AccountKind::Microsoft(s) => {
                (!s.relogin).then(|| s.expires_at.saturating_sub(REFRESH_MARGIN_SECS))
            }
        }
    }

    /// True when the Microsoft login is dead and the player has to sign in again.
    pub fn needs_relogin(&self) -> bool {
        match &self.kind {
            #[cfg(any(feature = "offline-accounts", test))]
            AccountKind::Offline => false,
            AccountKind::Microsoft(s) => s.relogin,
        }
    }

    /// Mark the Microsoft login as dead and drop its refresh token.
    pub fn retire(&mut self) {
        #[allow(irrefutable_let_patterns)]
        if let AccountKind::Microsoft(s) = &mut self.kind {
            s.relogin = true;
            s.refresh_token = Secret::default();
        }
    }

    pub fn identity(&self) -> LaunchIdentity {
        match &self.kind {
            // Offline sessions have no token; the game accepts any placeholder.
            #[cfg(any(feature = "offline-accounts", test))]
            AccountKind::Offline => LaunchIdentity {
                username: self.username.clone(),
                uuid: self.uuid.clone(),
                access_token: "0".into(),
                user_type: "legacy",
                xuid: "0".into(),
            },
            AccountKind::Microsoft(s) => LaunchIdentity {
                username: self.username.clone(),
                uuid: self.uuid.clone(),
                access_token: s.access_token.reveal().to_string(),
                user_type: "msa",
                xuid: s.xuid.clone().unwrap_or_else(|| "0".into()),
            },
        }
    }
}

/// Persisted list of accounts plus the active selection.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct AccountStore {
    /// Entries this build can't read (offline accounts in a build without
    /// them) are skipped rather than failing the whole list.
    #[serde(deserialize_with = "readable_accounts")]
    pub accounts: Vec<Account>,
    pub active: Option<String>,
    /// Accounts the player let a running game switch to for good ("Yes, always"), by local id.
    pub game_switch_ok: Vec<String>,
    /// Guest entries excluded from automatic Arctic claims.
    #[serde(rename = "arctic_removed", skip_serializing_if = "Vec::is_empty")]
    pub arctic_guest_only: Vec<String>,
}

fn readable_accounts<'de, D: serde::Deserializer<'de>>(
    d: D,
) -> std::result::Result<Vec<Account>, D::Error> {
    let raw: Vec<serde_json::Value> = Deserialize::deserialize(d)?;
    Ok(raw
        .into_iter()
        .filter_map(|v| serde_json::from_value(v).ok())
        .collect())
}

impl AccountStore {
    pub fn load(dirs: &DataDirs) -> Result<Self> {
        let path = dirs.accounts_file();
        let store: Self = load_json(&path)?.unwrap_or_default();
        // Files from before encryption: save them encrypted right away.
        let plain = std::fs::read_to_string(&path)
            .is_ok_and(|text| crate::secret::has_plain(&text, &["refresh_token", "access_token"]));
        if plain {
            store.save(dirs)?;
        }
        Ok(store)
    }

    pub fn save(&self, dirs: &DataDirs) -> Result<()> {
        save_json(&dirs.accounts_file(), self)
    }

    pub fn active(&self) -> Option<&Account> {
        let id = self.active.as_deref()?;
        self.accounts.iter().find(|a| a.id == id)
    }

    /// Add an account (or replace the same identity, e.g. after re-login) and make it active.
    pub fn upsert(&mut self, account: Account) {
        let same = |a: &Account| {
            if a.is_microsoft() != account.is_microsoft() {
                return false;
            }
            match (&a.arctic, &account.arctic) {
                _ if a.is_microsoft() => a.uuid == account.uuid,
                (Some(a), Some(b)) => a == b,
                (None, None) => a.uuid == account.uuid,
                _ => false,
            }
        };
        let existing_id = self.accounts.iter().find(|a| same(a)).map(|a| a.id.clone());
        let account = match existing_id {
            Some(id) => Account { id, ..account },
            None => account,
        };
        self.active = Some(account.id.clone());
        match self.accounts.iter_mut().find(|a| a.id == account.id) {
            Some(slot) => *slot = account,
            None => self.accounts.push(account),
        }
    }

    /// Replace a refreshed session only if its account still has the login we refreshed.
    pub fn replace_refreshed(&mut self, previous: &Account, fresh: Account) -> bool {
        let Some(slot) = self
            .accounts
            .iter_mut()
            .find(|account| account.id == previous.id)
        else {
            return false;
        };
        if slot != previous {
            return false;
        }
        *slot = fresh;
        true
    }

    /// Let a running game switch to this account without asking again.
    pub fn allow_game_switch(&mut self, id: &str) {
        if self.accounts.iter().any(|a| a.id == id) && !self.game_switch_ok.iter().any(|i| i == id)
        {
            self.game_switch_ok.push(id.to_owned());
        }
    }

    pub fn remove(&mut self, id: &str) {
        self.accounts.retain(|a| a.id != id);
        self.game_switch_ok.retain(|i| i != id);
        self.arctic_guest_only.retain(|local| local != id);
        if self.active.as_deref() == Some(id) {
            self.active = self.accounts.first().map(|a| a.id.clone());
        }
    }

    /// Keep a name on this PC after its removal from the account. It can still play as a
    /// guest, and automatic claims must leave it alone until the player adds it again.
    pub fn keep_removed_arctic_name(&mut self, identity: &str) -> bool {
        let Some(index) = self
            .accounts
            .iter()
            .position(|a| !a.is_microsoft() && a.arctic.as_deref() == Some(identity))
        else {
            return false;
        };
        let local = &self.accounts[index];
        if let Some(guest) = self
            .accounts
            .iter()
            .find(|a| !a.is_microsoft() && a.arctic.is_none() && a.uuid == local.uuid)
        {
            let guest_id = guest.id.clone();
            let id = local.id.clone();
            let was_active = self.active.as_deref() == Some(&id);
            self.remove(&id);
            if was_active {
                self.active = Some(guest_id);
            }
            return true;
        }
        let local = &mut self.accounts[index];
        local.arctic = None;
        local.guest = true;
        local.created_by_arctic = false;
        if !self.arctic_guest_only.contains(&local.id) {
            self.arctic_guest_only.push(local.id.clone());
        }
        true
    }

    /// Let go of Arctic names whose id `keep` refuses (signed out, or the name left the account).
    /// An entry the account made is removed; one that was on this PC before only loses its tie and
    /// stays as a local guest. A removed active account falls back to the first left.
    /// Returns whether anything changed.
    pub fn release_arctic(&mut self, keep: impl Fn(&str) -> bool) -> bool {
        let mut changed = false;
        let mut gone = Vec::new();
        for a in &mut self.accounts {
            let Some(id) = a.arctic.as_deref() else {
                continue;
            };
            if keep(id) {
                continue;
            }
            changed = true;
            if a.created_by_arctic {
                gone.push(a.id.clone());
            } else {
                if !a.is_microsoft() {
                    a.guest = true;
                }
                a.arctic = None;
            }
        }
        for id in gone {
            self.remove(&id);
        }
        changed
    }

    /// Find an account by local id, Minecraft UUID (with or without dashes)
    /// or username (case-insensitive).
    pub fn find(&self, query: &str) -> Option<&Account> {
        let q = query.trim();
        let uuid = q.replace('-', "").to_lowercase();
        self.accounts
            .iter()
            .find(|a| a.id == q || a.uuid.eq_ignore_ascii_case(&uuid))
            .or_else(|| {
                self.accounts
                    .iter()
                    .find(|a| a.username.eq_ignore_ascii_case(q))
            })
    }

    /// Retire the rejected session only if it is still the account's current login.
    pub fn retire(&mut self, previous: &Account) -> bool {
        if !previous.is_microsoft() || previous.needs_relogin() {
            return false;
        }
        let mut retired = previous.clone();
        retired.retire();
        self.replace_refreshed(previous, retired)
    }

    pub fn set_active(&mut self, id: &str) -> bool {
        let exists = self.accounts.iter().any(|a| a.id == id);
        if exists {
            self.active = Some(id.to_owned());
        }
        exists
    }
}

/// Return `account` with a valid Minecraft token, refreshing a Microsoft
/// session when it is (about to be) expired. The bool says whether it
/// changed (and should be saved).
pub fn ensure_fresh(dirs: &DataDirs, account: &Account) -> Result<(Account, bool)> {
    let result = refresh_session(dirs, account, false);
    if matches!(&result, Err(Error::ReauthRequired)) && !account.needs_relogin() {
        let mut store = AccountStore::load(dirs)?;
        if store.retire(account) {
            store.save(dirs)?;
        }
    }
    result
}

/// Ensure freshness, or mint a new Microsoft token after a server rejected the session.
pub fn refresh_session(dirs: &DataDirs, account: &Account, force: bool) -> Result<(Account, bool)> {
    refresh_session_with(
        account,
        force,
        |account| {
            let cfg = microsoft::MsaConfig::load(dirs)?;
            microsoft::refresh(&cfg, account)
        },
        || crate::net::offline::detect_recent(dirs),
    )
}

fn refresh_session_with(
    account: &Account,
    force: bool,
    refresh: impl FnOnce(&Account) -> Result<Account>,
    confirm_offline: impl FnOnce() -> bool,
) -> Result<(Account, bool)> {
    if account.needs_relogin() {
        return Err(Error::ReauthRequired);
    }
    if force && !account.is_microsoft() {
        return Err(crate::Error::OfflineSessionRefresh);
    }
    if force || account.needs_refresh(now_secs()) {
        // The normal path always goes first. The saved session stands in only when the refresh
        // failed to reach the network at all AND every connectivity probe agrees there is none.
        return match refresh(account) {
            Ok(fresh) => Ok((fresh, true)),
            Err(e) if !force && e.is_connect_failure() && confirm_offline() => {
                log::info!("login refresh skipped, no connection: {e}");
                Ok((cached_session(account, now_secs()), false))
            }
            Err(e) => Err(e),
        };
    }
    Ok((account.clone(), false))
}

/// What a launch without internet uses: the signed-in account's saved name and UUID. A token
/// that has run out is replaced by a placeholder (singleplayer works, servers refuse the join).
/// The result is for this launch only: it is never saved over the real session.
fn cached_session(account: &Account, now: u64) -> Account {
    let mut account = account.clone();
    if let AccountKind::Microsoft(session) = &mut account.kind
        && session.expires_at <= now
    {
        session.access_token = Secret::new(OFFLINE_PLACEHOLDER_TOKEN);
    }
    account
}

/// The access token of a launch whose saved one has expired and cannot be renewed.
pub const OFFLINE_PLACEHOLDER_TOKEN: &str = "0";

pub fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

pub(crate) fn new_local_id() -> String {
    uuid::Uuid::new_v4().simple().to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ms(uuid: &str, expires_at: u64) -> Account {
        Account {
            id: new_local_id(),
            username: "Steve".into(),
            uuid: uuid.into(),
            kind: AccountKind::Microsoft(MicrosoftSession {
                refresh_token: Secret::new("r"),
                access_token: Secret::new("a"),
                expires_at,
                xuid: None,
                relogin: false,
            }),
            arctic: None,
            guest: false,
            created_by_arctic: false,
        }
    }

    #[test]
    fn upsert_replaces_same_profile_and_activates() {
        let mut store = AccountStore::default();
        let first = ms("u1", 10);
        let first_id = first.id.clone();
        store.upsert(first);
        store.upsert(ms("u1", 20));
        assert_eq!(store.accounts.len(), 1);
        assert_eq!(store.active.as_deref(), Some(first_id.as_str()));
        assert!(matches!(&store.accounts[0].kind, AccountKind::Microsoft(s) if s.expires_at == 20));
    }

    #[test]
    fn signing_out_keeps_names_that_were_here_first() {
        let mut store = AccountStore::default();
        let mut mine = offline::create("Steve").unwrap();
        mine.arctic = Some("id-steve".into()); // tied after it already existed
        let made = offline::in_account("id-alex", "Alex").unwrap();
        let (mine_id, made_id) = (mine.id.clone(), made.id.clone());
        store.upsert(made);
        store.upsert(mine);
        assert!(store.set_active(&made_id));
        assert!(store.release_arctic(|_| false));
        assert_eq!(store.accounts.len(), 1);
        assert_eq!(store.accounts[0].id, mine_id);
        assert!(store.accounts[0].arctic.is_none());
        assert_eq!(store.active.as_deref(), Some(mine_id.as_str()));
        assert!(!store.release_arctic(|_| false));
    }

    #[test]
    fn released_names_only_those_the_account_no_longer_has() {
        let mut store = AccountStore::default();
        store.upsert(offline::in_account("a", "Alex").unwrap());
        store.upsert(offline::in_account("b", "Bob").unwrap());
        assert!(store.release_arctic(|id| id == "a"));
        assert_eq!(store.accounts.len(), 1);
        assert_eq!(store.accounts[0].username, "Alex");
    }

    #[test]
    fn old_files_load_without_the_flag() {
        let a: Account = serde_json::from_str(
            r#"{"id":"x","username":"Steve","uuid":"u","kind":{"type":"offline"},"arctic":"i"}"#,
        )
        .unwrap();
        assert!(!a.created_by_arctic);
    }

    #[test]
    fn game_switch_approval_is_kept_per_account_and_dropped_with_it() {
        let mut store = AccountStore::default();
        let account = ms("u1", 10);
        let id = account.id.clone();
        store.upsert(account);
        store.allow_game_switch(&id);
        store.allow_game_switch(&id);
        store.allow_game_switch("nobody");
        assert_eq!(store.game_switch_ok, vec![id.clone()]);
        store.remove(&id);
        assert!(store.game_switch_ok.is_empty());
    }

    #[test]
    fn offline_and_microsoft_with_same_uuid_coexist() {
        let mut store = AccountStore::default();
        store.upsert(ms("u1", 10));
        store.upsert(offline::create("Steve").unwrap());
        assert_eq!(store.accounts.len(), 2);
    }

    #[test]
    fn remove_active_falls_back_to_first() {
        let mut store = AccountStore::default();
        let a = ms("a", 0);
        let a_id = a.id.clone();
        store.upsert(a);
        let b = ms("b", 0);
        let b_id = b.id.clone();
        store.upsert(b);
        assert!(store.set_active(&b_id));
        store.remove(&b_id);
        assert_eq!(store.active.as_deref(), Some(a_id.as_str()));
        store.remove(&a_id);
        assert!(store.active().is_none());
        assert!(!store.set_active("missing"));
    }

    #[test]
    fn find_by_name_uuid_or_id() {
        let mut store = AccountStore::default();
        let steve = offline::create("Steve").unwrap();
        let dashed = format!(
            "{}-{}-{}-{}-{}",
            &steve.uuid[..8],
            &steve.uuid[8..12],
            &steve.uuid[12..16],
            &steve.uuid[16..20],
            &steve.uuid[20..]
        );
        store.upsert(steve.clone());
        assert_eq!(store.find("steve").map(|a| &a.id), Some(&steve.id));
        assert_eq!(store.find(&dashed).map(|a| &a.id), Some(&steve.id));
        assert_eq!(store.find(&steve.id).map(|a| &a.id), Some(&steve.id));
        assert!(store.find("alex").is_none());
    }

    #[test]
    fn refresh_window() {
        let acc = ms("u", 1_000);
        assert!(acc.needs_refresh(1_000 - 60));
        assert!(!acc.needs_refresh(0));
        assert!(!offline::create("Alex").unwrap().needs_refresh(u64::MAX / 2));
    }

    #[test]
    fn the_refresh_is_tried_first_and_the_placeholder_needs_a_real_network_failure() {
        let expired = ms("uuid", 100);
        let net_down = || {
            Err(crate::Error::Http(
                "io: failed to lookup address information".into(),
            ))
        };
        // The refresh really failed on the network and every probe agrees: saved profile, placeholder.
        let (used, changed) =
            refresh_session_with(&expired, false, |_| net_down(), || true).unwrap();
        assert!(!changed);
        assert_eq!(
            (used.username.as_str(), used.uuid.as_str()),
            ("Steve", "uuid")
        );
        let AccountKind::Microsoft(s) = &used.kind else {
            panic!("microsoft")
        };
        assert_eq!(s.access_token.reveal().as_str(), OFFLINE_PLACEHOLDER_TOKEN);
        // A probe that finds a connection: the failure is reported, no placeholder.
        assert!(refresh_session_with(&expired, false, |_| net_down(), || false).is_err());
        // A timeout (slow link) or a server answer is not a network failure.
        let slow = refresh_session_with(
            &expired,
            false,
            |_| Err(crate::Error::Http("timeout: global".into())),
            || panic!("not asked"),
        );
        assert!(slow.is_err());
        let rejected = refresh_session_with(
            &expired,
            false,
            |_| Err(Error::ReauthRequired),
            || panic!("not asked"),
        );
        assert!(matches!(rejected, Err(Error::ReauthRequired)));
        // Online, the refresh is used as normal and the saved token is replaced.
        let (fresh, changed) = refresh_session_with(
            &expired,
            false,
            |_| Ok(ms("uuid", now_secs() + 7200)),
            || panic!("not asked"),
        )
        .unwrap();
        assert!(changed && !fresh.needs_refresh(now_secs()));
        // A token that is still good is kept as it is.
        let valid = ms("uuid", u64::MAX / 2);
        assert_eq!(cached_session(&valid, now_secs()), valid);
        // Forcing a refresh (a server refused the session) never falls back.
        let forced = refresh_session_with(&valid, true, |_| net_down(), || true);
        assert!(forced.is_err());
    }

    #[test]
    fn force_refresh_requests_a_new_token_before_the_refresh_window() {
        let account = ms("u", now_secs() + 3600);
        let (_, changed) =
            refresh_session_with(&account, false, |_| panic!("already fresh"), || false).unwrap();
        assert!(!changed);
        let (fresh, changed) = refresh_session_with(
            &account,
            true,
            |account| {
                assert_eq!(account.uuid, "u");
                Ok(ms("u", now_secs() + 7200))
            },
            || false,
        )
        .unwrap();
        assert!(changed && fresh.minecraft_refresh_at() > account.minecraft_refresh_at());
        let offline = offline::create("Alex").unwrap();
        assert!(matches!(
            refresh_session_with(&offline, true, |_| panic!("offline account"), || false),
            Err(crate::Error::OfflineSessionRefresh)
        ));
    }

    #[test]
    fn saving_a_refresh_preserves_selection_and_newer_logins() {
        let mut store = AccountStore::default();
        let previous = ms("u", 1000);
        store.upsert(previous.clone());
        let offline = offline::create("Alex").unwrap();
        store.upsert(offline.clone());

        let mut fresh = ms("u", 2000);
        fresh.id.clone_from(&previous.id);
        assert!(store.replace_refreshed(&previous, fresh.clone()));
        assert_eq!(store.active.as_deref(), Some(offline.id.as_str()));
        assert!(!store.replace_refreshed(&previous, fresh.clone()));
        store.remove(&fresh.id);
        assert!(!store.replace_refreshed(&fresh, fresh.clone()));
    }

    #[test]
    fn retired_login_is_not_refreshed_and_survives_a_save() {
        let mut account = ms("u", 1_000);
        assert!(!account.needs_relogin());
        account.retire();
        assert!(account.needs_relogin());
        assert!(!account.needs_refresh(u64::MAX / 2));
        for force in [false, true] {
            assert!(matches!(
                refresh_session_with(&account, force, |_| panic!("retired login"), || false),
                Err(Error::ReauthRequired)
            ));
        }
        let AccountKind::Microsoft(s) = &account.kind else {
            unreachable!()
        };
        assert!(s.refresh_token.is_empty());
        let json = serde_json::to_string(&account).unwrap();
        let back: Account = serde_json::from_str(&json).unwrap();
        assert!(back.needs_relogin() && !back.needs_refresh(u64::MAX / 2));
        // Files from before the flag still load.
        let healthy = serde_json::to_string(&ms("u", 1_000)).unwrap();
        assert!(!healthy.contains("relogin"));
        assert!(
            !serde_json::from_str::<Account>(&healthy)
                .unwrap()
                .needs_relogin()
        );
    }

    #[test]
    fn signing_in_again_replaces_the_retired_login() {
        let mut store = AccountStore::default();
        let old = ms("u1", 10);
        let id = old.id.clone();
        store.upsert(old.clone());
        assert!(store.retire(&old));
        assert!(!store.retire(&old));
        assert!(store.accounts[0].needs_relogin());
        store.upsert(ms("u1", 99_999_999_999));
        assert!(!store.retire(&old));
        assert_eq!(store.accounts.len(), 1);
        assert_eq!(store.accounts[0].id, id);
        assert!(!store.accounts[0].needs_relogin());
        assert!(!store.accounts[0].needs_refresh(now_secs()));
    }

    #[test]
    fn identity_user_types() {
        assert_eq!(
            offline::create("Alex").unwrap().identity().user_type,
            "legacy"
        );
        assert_eq!(ms("u", 0).identity().user_type, "msa");
    }
}
