//! Loading everything that belongs to one profile, and switching profiles.

use std::collections::HashMap;

use arctic_core::auth::AccountStore;
use arctic_core::auth::avatar::{self, Face};
use arctic_core::instances::{self, Instance};
use arctic_core::proxy::ProxySettings;
use arctic_core::settings::Settings;
use arctic_core::storage::DataDirs;

use crate::app::{AddAccount, ArcticApp};
use crate::tasks::Tasks;
use crate::toasts::{Kind, Toasts};
use crate::{t, tf};
/// A profile's data, loaded from its folder.
pub struct ProfileData {
    pub settings: Settings,
    pub accounts: AccountStore,
    pub instance: Instance,
    pub custom_instances: Vec<Instance>,
    pub faces: HashMap<String, Face>,
    pub proxy: ProxySettings,
}

impl ProfileData {
    /// Load (creating folders as needed). Problems become toasts and fall
    /// back to defaults, so a broken file never blocks the launcher.
    pub fn load(dirs: &DataDirs, tasks: &Tasks, toasts: &mut Toasts) -> Self {
        let mut note = |what: &str, e: arctic_core::Error| {
            log::error!("{what}: {e}");
            toasts.push(Kind::Error, what, e.to_string());
        };
        if let Err(e) = dirs.ensure() {
            note(t!("tasks.could_not_create_data_folders"), e);
        }
        arctic_core::net::set_dns_memory(dirs.root().join("dns-last-known.json"));
        // Before anything goes online: the proxy applies to all of it.
        let proxy = ProxySettings::load(dirs);
        if let Err(e) = arctic_core::net::set_proxy(proxy.enabled.then_some(&proxy)) {
            note(t!("tasks.the_proxy_settings_cant_be_used_so_the"), e);
        }
        // Before the settings are read: moving a pure-vanilla default over keeps it the selected
        // instance, which is written to the settings.
        match instances::ensure_default(dirs) {
            Ok((_, Some(done))) => log::info!("instances: Arctic instance set up: {done:?}"),
            Ok((_, None)) => {}
            Err(e) => log::warn!("instances: couldn't set up the Arctic instance: {e}"),
        }
        let settings = Settings::load(dirs).unwrap_or_else(|e| {
            note(t!("tasks.settings_were_unreadable_using_defaults"), e);
            Settings::default()
        });
        let accounts = AccountStore::load(dirs).unwrap_or_else(|e| {
            note(t!("tasks.accounts_file_was_unreadable"), e);
            AccountStore::default()
        });
        let instance = instances::load_default(dirs).unwrap_or_else(|e| {
            note(t!("tasks.could_not_load_the_vanilla_instance"), e);
            instances::fallback_default(dirs)
        });
        let custom_instances = instances::list_custom(dirs).unwrap_or_default();
        let faces = load_faces(dirs, &accounts, tasks);
        Self {
            settings,
            accounts,
            instance,
            custom_instances,
            faces,
            proxy,
        }
    }
}

/// Cached avatars for instant display; refresh stale Microsoft ones.
fn load_faces(dirs: &DataDirs, accounts: &AccountStore, tasks: &Tasks) -> HashMap<String, Face> {
    let mut faces = HashMap::new();
    for account in &accounts.accounts {
        // Offline accounts have the face of the skin they wear (kept when it was last seen).
        if let Some(face) = avatar::cached_face(dirs, &account.uuid) {
            faces.insert(account.uuid.clone(), face);
        }
        if account.is_microsoft() && avatar::needs_refresh(dirs, &account.uuid) {
            tasks.fetch_face(account.uuid.clone());
        }
    }
    faces
}

impl ArcticApp {
    /// Why switching profiles is not possible right now, if it isn't.
    pub(crate) fn profile_switch_blocked(&self) -> Option<&'static str> {
        if self.runs.any_active() {
            Some(t!("tasks.close_minecraft_before_switching_profiles"))
        } else if !matches!(self.add_account, AddAccount::Closed) {
            Some(t!("tasks.finish_adding_the_account_first"))
        } else if self.arctic.busy || self.arctic.installing.is_some() {
            Some(t!("accounts.one_moment"))
        } else {
            None
        }
    }

    /// Save the current profile's state and load another one.
    pub(crate) fn switch_profile(&mut self, id: &str) {
        if let Some(reason) = self.profile_switch_blocked() {
            self.toasts.push(Kind::Info, reason, "");
            return;
        }
        if id == self.profiles.active {
            return;
        }
        self.persist_settings();
        if !self.profiles.set_active(id) {
            return;
        }
        self.friends.cancel_discord_login();
        if let Err(e) = self.profiles.save(&self.root) {
            self.toasts.push(
                Kind::Error,
                t!("tasks.could_not_save_profiles"),
                e.to_string(),
            );
        }
        self.dirs = self.profiles.scoped(&self.root);
        self.tasks = self.tasks.with_dirs(self.dirs.clone());
        let data = ProfileData::load(&self.dirs, &self.tasks, &mut self.toasts);
        self.apply_profile_data(data);
        self.maybe_start_onboarding(false);
        let name = self.profiles.active().name.clone();
        self.toasts
            .push(Kind::Success, tf!("tasks.switched_to", name = name), "");
    }
}
