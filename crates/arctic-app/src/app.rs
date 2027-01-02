//! Application state and event handling. Layout lives in `ui/`.

use std::collections::{HashMap, HashSet, VecDeque};
use std::path::PathBuf;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, Receiver};
use std::time::Duration;

/// How often a hidden window wakes the logic pass to keep clock-driven work going.
const HIDDEN_TICK: Duration = Duration::from_secs(1);

/// How often worlds older than 14 days are purged from the world trash (also once at start).
const WORLD_PURGE_EVERY: Duration = Duration::from_secs(3600);

use arctic_core::auth::avatar::{self, Face};
use arctic_core::auth::microsoft::{DeviceCode, MsaConfig};
use arctic_core::auth::{Account, AccountStore};
use arctic_core::instances::Instance;
use arctic_core::launch::logparse::{Level, LogLine};
use arctic_core::profiles::ProfileStore;
use arctic_core::settings::{Settings, ThemeMode};
use arctic_core::storage::DataDirs;
use arctic_core::update::{UpdateChannel, UpdateInfo};
use arctic_core::versions::{self, VersionManifest};
use eframe::egui;

use crate::art::splash::Splash;
use crate::session::ProfileData;
use crate::startup::{LaunchRequest, StartupOptions};
use crate::tasks::{Event, LaunchId, LoginAttempt, Tasks};
use crate::theme::{self, Palette};
use crate::toasts::{Kind, ToastAction, Toasts};
use crate::ui::{InstancesUi, ProfileDialog};
use crate::{t, tf};
/// Animated backgrounds redraw about 20 times a second (smooth drift without saturating Wayland/GL).
const BACKDROP_FRAME: Duration = Duration::from_millis(50);

#[derive(Default)]
pub(crate) struct BackdropClock {
    pub(crate) seconds: f64,
    last_active: Option<f64>,
}

impl BackdropClock {
    pub(crate) fn tick(&mut self, now: f64, active: bool) {
        if let Some(previous) = self.last_active.replace(now)
            && active
        {
            self.seconds += now - previous;
        }
        if !active {
            self.last_active = None;
        }
    }

    pub(crate) fn request_frame(&self, ctx: &egui::Context) {
        if self.last_active.is_some() {
            ctx.request_repaint_after(BACKDROP_FRAME);
        }
    }
}

fn backdrop_active(
    animations: bool,
    focused: bool,
    hidden: bool,
    minimized: Option<bool>,
    occluded: Option<bool>,
) -> bool {
    animations && focused && !hidden && minimized != Some(true) && occluded != Some(true)
}

/// The update check at start waits this long, so opening the launcher isn't slowed by it.
/// How many tabs the back button remembers.
const TAB_HISTORY: usize = 20;
const START_UPDATE_CHECK_DELAY: Duration = Duration::from_secs(4);

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Tab {
    Play,
    Accounts,
    Instances,
    /// Minecraft servers that run on this PC.
    Servers,
    Discover,
    Bedrock,
    Skins,
    Together,
    Chat,
    Screenshots,
    Stats,
    Logs,
    Settings,
    About,
}

impl Tab {
    /// In the order the sidebar lists them, in sections (see `SECTION_STARTS` in the sidebar): playing, you and
    /// your friends, what the games made, then the launcher itself.
    pub const ALL: [Tab; 14] = [
        Tab::Play,
        Tab::Instances,
        Tab::Servers,
        Tab::Discover,
        Tab::Bedrock,
        Tab::Accounts,
        Tab::Skins,
        Tab::Together,
        Tab::Chat,
        Tab::Screenshots,
        Tab::Logs,
        Tab::Stats,
        Tab::Settings,
        Tab::About,
    ];
}

/// Which log the Logs tab shows: a game run's, or the launcher's.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LogSource {
    Game(LaunchId),
    Launcher,
}

/// "Send logs to staff" in the Logs tab: asked first, then on its way.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LogSend {
    Idle,
    Asking,
    Sending,
}

pub enum ManifestState {
    Loading,
    Ready(VersionManifest),
    Failed(String),
}

/// The "Add account" dialog.
pub enum AddAccount {
    Closed,
    Choose,
    #[cfg(feature = "offline-accounts")]
    Offline {
        name: String,
    },
    Microsoft {
        attempt: LoginAttempt,
        cancel: Arc<AtomicBool>,
        device_code: Option<DeviceCode>,
        browser: bool,
    },
    /// Signing in to, creating, or naming in the Arctic account.
    Arctic(crate::ui::ArcticStep),
    Failed(String),
}

pub enum UpdateState {
    Idle,
    Checking,
    UpToDate,
    Available {
        info: UpdateInfo,
        dismissed: bool,
    },
    Installing {
        info: UpdateInfo,
        done: u64,
        total: u64,
    },
    /// Installed but still running the old binary until restart.
    Installed {
        required: bool,
    },
    /// `retry` is set when an install failed, so a required update keeps
    /// blocking Play and the banner can offer to try again.
    Failed {
        error: String,
        retry: Option<UpdateInfo>,
    },
}

pub struct ArcticApp {
    #[cfg(windows)]
    pub(crate) build_signature: crate::build_signature::BuildSignature,
    /// Launcher-wide layout (shared downloads, caches).
    pub(crate) root: DataDirs,
    pub(crate) profiles: ProfileStore,
    /// Layout scoped to the active profile.
    pub(crate) dirs: DataDirs,
    pub(crate) tasks: Tasks,
    events: Receiver<Event>,
    pub(crate) tab: Tab,
    pub(crate) tab_changed_at: f64,
    /// Tabs left behind, for the mouse's back button.
    tab_history: Vec<Tab>,
    pub(crate) settings: Settings,
    pub(crate) saved_settings: Settings,
    /// Saved proxy settings (the Network section edits a draft of them).
    pub(crate) proxy: arctic_core::proxy::ProxySettings,
    pub(crate) network: crate::ui::NetworkUi,
    /// Answers the running game's account switcher.
    pub(crate) bridge: crate::bridge_host::BridgeHost,
    /// The running sign-in was started from the game (it's told how it went).
    pub(crate) login_from_game: bool,
    pub(crate) voice: crate::voice::VoiceHub,
    pub(crate) voice_ui: crate::ui::VoiceSettingsUi,
    pub(crate) accounts: AccountStore,
    pub(crate) faces: HashMap<String, Face>,
    pub(crate) instance: Instance,
    pub(crate) custom_instances: Vec<Instance>,
    pub(crate) manifest: ManifestState,
    pub(crate) installed: HashSet<String>,
    pub(crate) add_account: AddAccount,
    /// The Arctic account: sign-in forms, the account card and sync.
    pub(crate) arctic: crate::ui::ArcticUi,
    pub(crate) remove_confirm: Option<String>,
    /// Instance whose performance mods are about to be turned off (asks first).
    pub(crate) performance_off_confirm: Option<String>,
    /// Uninstall confirmation dialog (`Some(delete_data)` when open).
    pub(crate) uninstall_confirm: Option<bool>,
    /// Instance whose Arctic Client (or Arctic mod) is about to be turned off (asks first).
    pub(crate) client_off_confirm: Option<String>,
    pub(crate) reports: crate::ui::suggest::Reports,
    pub(crate) suggestion_sending: std::collections::HashSet<std::path::PathBuf>,
    /// The suggest-a-feature form, while it's open.
    pub(crate) suggest: Option<crate::ui::suggest::SuggestForm>,
    pub(crate) profile_dialog: ProfileDialog,
    /// Instances tab state (pages, mod browser, create dialog).
    pub(crate) inst: InstancesUi,
    pub(crate) update: UpdateState,
    /// Whether the active account may pick the internal update channel: the account id asked
    /// about, and the answer (`None` while asking or when the server couldn't be reached).
    pub(crate) internal_channel: Option<(String, Option<bool>)>,
    /// The required-update overlay's countdown (while one is pending).
    pub(crate) required_prompt: Option<crate::ui::RequiredPrompt>,
    /// "What's new" after an update, once its notes arrived.
    pub(crate) whats_new: Option<crate::ui::WhatsNew>,
    pub(crate) toasts: Toasts,
    pub(crate) msa_configured: bool,
    pub(crate) version_filter: String,
    pub(crate) version_view: arctic_core::settings::VersionView,
    /// Games started from here (several can run at once).
    pub(crate) runs: crate::runs::Runs,
    pub(crate) launcher_log: Vec<LogLine>,
    pub(crate) launcher_log_seen: u64,
    pub(crate) launcher_archive: Option<(PathBuf, Vec<LogLine>)>,
    /// Filtered line indices for the Logs tab, and what they were built for.
    pub(crate) log_cache: Option<(crate::ui::LogViewKey, Vec<usize>)>,
    pub(crate) log_source: LogSource,
    pub(crate) log_min_level: Level,
    pub(crate) log_search: String,
    /// "Send logs to staff": asked first (true), then on its way.
    pub(crate) log_send: LogSend,
    pub(crate) log_follow: bool,
    pub(crate) minimized_for_game: bool,
    /// (start time, button center) of the Play-press snowflake burst.
    pub(crate) play_burst: Option<(f64, egui::Pos2)>,
    splash: Splash,
    applied_theme: Option<ThemeMode>,
    theme_fade: Option<crate::theme_fade::ThemeFade>,
    pub(crate) backdrop_clock: BackdropClock,
    window_focused: bool,
    /// Your own Minecraft behind the launcher (see `Settings::backdrop`).
    pub(crate) world_backdrop: crate::art::world::WorldBackdrop,
    /// The Play tab's recent worlds.
    pub(crate) recent_worlds: crate::ui::play_worlds::RecentWorlds,
    discord: crate::discord::Discord,
    pub(crate) onboarding: Option<crate::ui::Onboarding>,
    pub(crate) together: crate::ui::TogetherUi,
    pub(crate) sharing: crate::ui::ShareUi,
    pub(crate) shots: crate::ui::ScreenshotsUi,
    pub(crate) panos: crate::ui::PanoramasUi,
    pub(crate) servers: crate::ui::ServersUi,
    pub(crate) hosting: crate::ui::HostingUi,
    pub(crate) bedrock: crate::ui::BedrockUi,
    pub(crate) discover: crate::ui::DiscoverUi,
    pub(crate) friends: crate::ui::FriendsUi,
    pub(crate) chat: crate::ui::ChatUi,
    pub(crate) game_defaults: crate::ui::DefaultsUi,
    pub(crate) migrate: Option<crate::ui::MigrateUi>,
    pub(crate) storage: crate::ui::StorageUi,
    pub(crate) quick_tips: crate::ui::QuickTips,
    pub(crate) skins: crate::ui::SkinsUi,
    pub(crate) devshot: crate::devshot::DevShot,
    /// Command lines from later starts (see `single_instance`).
    forwarded: std::sync::mpsc::Receiver<Vec<String>>,
    tray: Option<crate::tray::Tray>,
    window_known: bool,
    /// Since when the window has been hidden in the tray (Windows hands the tray over after a while).
    #[cfg_attr(not(windows), allow(dead_code))]
    hidden_since: Option<std::time::Instant>,
    /// How long each instance has been played (see `arctic_core::playtime`).
    pub(crate) playtime: arctic_core::playtime::Stats,
    /// When the launcher's open time was last added to the stats.
    open_flushed: std::time::Instant,
    /// The first-close question about the tray is showing.
    pub(crate) close_prompt: bool,
    /// "Launch Minecraft to join this server?" is up for this address.
    pub(crate) join_confirm: Option<String>,
    pub(crate) mod_malware_warnings: VecDeque<crate::tasks::ModMalwareWarning>,
    /// That dialog's "Don't show again" box.
    pub(crate) join_confirm_never: bool,
    /// "Play this world?" is up (a world never starts from one click).
    pub(crate) world_confirm: Option<crate::ui::play_worlds::WorldConfirm>,
    /// The graphics driver draws in software (no GPU): animations and the glass blur stay off.
    pub(crate) software_gl: bool,
    gl_checked: bool,
    /// Maximize on the first frame (creating the window maximized is
    /// unreliable on Windows: wrong restore size, flicker).
    maximize_pending: bool,
    /// Launch requested on the command line, run once versions are loaded.
    pending_launch: Option<LaunchRequest>,
    login_attempts: LoginAttempt,
    /// When the world trash was last purged of worlds older than 14 days.
    pub(crate) world_purge_at: std::time::Instant,
}

impl ArcticApp {
    pub fn new(
        cc: &eframe::CreationContext<'_>,
        root: DataDirs,
        profiles: ProfileStore,
        startup: StartupOptions,
        forwarded: std::sync::mpsc::Receiver<Vec<String>>,
    ) -> Self {
        // Before the first frame is shown: drop the hidden native caption (Windows).
        crate::titlebar::install_frameless(cc, root.root());
        egui_extras::install_image_loaders(&cc.egui_ctx);
        crate::fonts::install_ui(&cc.egui_ctx);
        // Ctrl +/- would scale the whole UI; the layout isn't made for that.
        cc.egui_ctx.options_mut(|o| o.zoom_with_keyboard = false);
        let (tx, rx) = mpsc::channel();
        let dirs = profiles.scoped(&root);
        let tasks = Tasks::new(tx, cc.egui_ctx.clone(), dirs.clone());
        let bridge = crate::bridge_host::BridgeHost::start(&tasks);
        let tasks = tasks.with_bridge(bridge.info.clone());
        let mut toasts = Toasts::default();
        let data = ProfileData::load(&dirs, &tasks, &mut toasts);
        crate::i18n::set_language(&data.settings.language);
        crate::i18n::ensure_fonts(&cc.egui_ctx);
        let voice = crate::voice::VoiceHub::new(dirs.clone(), data.settings.voice.clone());
        let installed = versions::installed_versions(&dirs);
        let version_view = data.settings.version_view.for_session(
            !data.settings.favorite_versions.is_empty(),
            !installed.is_empty(),
        );
        bridge.set_voice(voice.clone());
        tasks.load_manifest();
        if data.settings.check_mods_for_malware {
            arctic_core::mods::malware::refresh_blocklist(&dirs);
        }
        // Use the instances already loaded for this profile. The cached manifest
        // supplies the default only if Play has no saved selection yet.
        let prefetch_dirs = dirs.clone();
        let instances: Vec<_> = std::iter::once(&data.instance)
            .chain(&data.custom_instances)
            .cloned()
            .collect();
        let selected_game = data.settings.last_version.clone();
        std::thread::spawn(move || {
            let game = selected_game.or_else(|| {
                VersionManifest::cached(&prefetch_dirs).map(|manifest| manifest.latest.release)
            });
            arctic_core::launch::prefetch_fabric_loaders(
                &prefetch_dirs,
                &instances,
                game.as_deref(),
            );
        });
        // A game that crashed or was killed leaves its unfinished replay recording
        // behind: clear them (nothing the launcher started is running yet).
        let sweep_dirs = dirs.clone();
        std::thread::spawn(move || {
            let freed = arctic_core::replays::clear_all_temp(&sweep_dirs);
            if freed > 0 {
                log::info!("cleared {freed} bytes of unfinished replay recordings");
            }
        });
        let update =
            if data.settings.check_updates_on_start && !arctic_core::update::managed_by_flatpak() {
                // Once the window is up, so the check doesn't slow down opening the launcher.
                tasks.check_update_after(
                    data.settings.update_channel,
                    data.accounts.active().cloned(),
                    START_UPDATE_CHECK_DELAY,
                );
                UpdateState::Checking
            } else {
                UpdateState::Idle
            };
        let intro = data.settings.intro && !startup.no_intro && !startup.uninstall;
        let mut app = Self {
            #[cfg(windows)]
            build_signature: crate::build_signature::BuildSignature::start(&root, &cc.egui_ctx),
            splash: Splash::new(intro),
            applied_theme: None,
            theme_fade: None,
            backdrop_clock: BackdropClock::default(),
            window_focused: false,
            world_backdrop: Default::default(),
            recent_worlds: Default::default(),
            discord: crate::discord::Discord::new(),
            onboarding: None,
            together: crate::ui::TogetherUi::default(),
            sharing: crate::ui::ShareUi::default(),
            shots: crate::ui::ScreenshotsUi::default(),
            panos: crate::ui::PanoramasUi::default(),
            servers: crate::ui::ServersUi::default(),
            hosting: crate::ui::HostingUi::default(),
            bedrock: crate::ui::BedrockUi::default(),
            discover: crate::ui::DiscoverUi::default(),
            friends: crate::ui::FriendsUi::default(),
            chat: crate::ui::ChatUi::default(),
            game_defaults: crate::ui::DefaultsUi::default(),
            migrate: None,
            storage: crate::ui::StorageUi::default(),
            quick_tips: crate::ui::QuickTips::default(),
            skins: crate::ui::SkinsUi::default(),
            devshot: crate::devshot::DevShot::from_env(),
            forwarded,
            tray: None,
            window_known: false,
            hidden_since: None,
            playtime: arctic_core::playtime::Stats::load(&dirs),
            open_flushed: std::time::Instant::now(),
            close_prompt: false,
            join_confirm: None,
            mod_malware_warnings: VecDeque::new(),
            join_confirm_never: false,
            world_confirm: None,
            software_gl: false,
            gl_checked: false,
            maximize_pending: data.settings.start_maximized,
            pending_launch: startup.launch_request(),
            msa_configured: MsaConfig::load(&dirs).is_ok(),
            installed,
            custom_instances: Vec::new(),
            saved_settings: data.settings.clone(),
            settings: data.settings.clone(),
            proxy: Default::default(),
            network: Default::default(),
            bridge,
            login_from_game: false,
            voice,
            voice_ui: crate::ui::VoiceSettingsUi::default(),
            root,
            profiles,
            dirs,
            tasks,
            events: rx,
            tab: startup.tab.unwrap_or(Tab::Play),
            tab_changed_at: 0.0,
            tab_history: Vec::new(),
            accounts: AccountStore::default(),
            faces: HashMap::new(),
            instance: Instance::arctic_default(),
            manifest: ManifestState::Loading,
            add_account: AddAccount::Closed,
            arctic: Default::default(),
            remove_confirm: None,
            performance_off_confirm: None,
            uninstall_confirm: startup.uninstall.then_some(false),
            client_off_confirm: None,
            reports: Default::default(),
            suggestion_sending: Default::default(),
            suggest: None,
            profile_dialog: ProfileDialog::Closed,
            inst: InstancesUi::default(),
            update,
            internal_channel: None,
            required_prompt: None,
            whats_new: None,
            toasts,
            version_filter: String::new(),
            version_view,
            runs: crate::runs::Runs::default(),
            launcher_log: Vec::new(),
            launcher_log_seen: 0,
            launcher_archive: None,
            log_cache: None,
            log_source: LogSource::Launcher,
            log_min_level: Level::Debug,
            log_search: String::new(),
            log_send: LogSend::Idle,
            log_follow: true,
            minimized_for_game: false,
            play_burst: None,
            login_attempts: 0,
            world_purge_at: std::time::Instant::now(),
        };
        app.apply_profile_data(data);
        app.purge_world_trash();
        let skip_onboarding = app.pending_launch.is_some();
        #[cfg(debug_assertions)]
        let skip_onboarding = app.devshot_accounts() || skip_onboarding;
        app.maybe_start_onboarding(skip_onboarding);
        if let Some(query) = &startup.account {
            match app.accounts.find(query).map(|a| a.id.clone()) {
                Some(id) => {
                    app.accounts.set_active(&id);
                }
                None => app.toasts.push(
                    Kind::Error,
                    tf!("tasks.no_account_named", query = query),
                    "",
                ),
            }
        }
        app.note_new_version();
        app.devshot_update_prompts();
        crate::auto_update::spawn(app.dirs.clone(), app.tasks.clone());
        // Window control is wired up here so it works on machines without a tray as well.
        crate::window::adopt_context(&cc.egui_ctx);
        // The window stays hidden until a first frame exists; the watchdog makes sure one does.
        crate::window::start_show_watchdog(&cc.egui_ctx);
        app
    }

    /// Once after an update: what's new (a popup, unless turned off; else a short note).
    fn note_new_version(&mut self) {
        let current = arctic_core::APP_VERSION;
        let previous =
            std::mem::replace(&mut self.settings.launcher_version_seen, current.to_owned());
        if previous == current {
            return;
        }
        self.persist_settings();
        if previous.is_empty() {
            return;
        }
        if self.settings.show_release_notes {
            // The popup opens when the notes arrive; the note is the fallback.
            self.tasks
                .load_release_notes(self.settings.update_channel, previous);
        } else {
            self.updated_toast();
        }
    }

    fn updated_toast(&mut self) {
        let current = arctic_core::APP_VERSION;
        if arctic_core::update::is_internal_build() {
            // No GitHub release page to point at.
            self.toasts.push(
                Kind::Success,
                tf!("tasks.updated_to_arctic_launcher", current = current),
                String::new(),
            );
            return;
        }
        self.toasts.push_with_action(
            Kind::Success,
            tf!("tasks.updated_to_arctic_launcher", current = current),
            t!("tasks.see_whats_new_in_this_version"),
            Some(ToastAction::WhatsNew(format!(
                "https://github.com/{}/releases/tag/v{current}",
                arctic_core::update::GITHUB_REPO
            ))),
        );
    }

    fn on_release_notes(&mut self, result: Result<arctic_core::update::ReleaseNotes, String>) {
        match result {
            Ok(notes) if !notes.is_empty() => {
                self.whats_new = Some(crate::ui::WhatsNew {
                    version: arctic_core::APP_VERSION.to_owned(),
                    notes,
                });
            }
            Ok(_) => self.updated_toast(),
            Err(e) => {
                log::warn!("couldn't load the release notes: {e}");
                self.updated_toast();
            }
        }
    }

    /// Replace all profile-scoped state (used at start and on switch).
    /// Settings and instances were changed on disk (a profile import).
    pub(crate) fn reload_after_import(&mut self) {
        if let Ok(settings) = Settings::load(&self.dirs) {
            self.saved_settings = settings.clone();
            self.settings = settings;
            crate::i18n::set_language(&self.settings.language);
        }
        if let Ok(vanilla) = arctic_core::instances::load_default(&self.dirs) {
            self.instance = vanilla;
        }
        self.reload_instances();
    }

    pub(crate) fn apply_profile_data(&mut self, data: ProfileData) {
        self.saved_settings = data.settings.clone();
        self.settings = data.settings;
        crate::i18n::set_language(&self.settings.language);
        self.accounts = data.accounts;
        let mut guests_changed = false;
        for local in &mut self.accounts.accounts {
            if !local.is_microsoft() && local.arctic.is_none() && !local.guest {
                local.guest = true;
                guests_changed = true;
            }
        }
        self.arctic = crate::ui::ArcticUi::load(&self.dirs, self.accounts.active());
        self.remove_confirm = None;
        if let Some(info) = self.arctic.info.clone() {
            self.arctic_take_names(&info);
        } else if self.accounts.release_arctic(|_| false) {
            self.save_accounts();
        }
        if guests_changed {
            self.save_accounts();
        }
        self.instance = data.instance;
        self.custom_instances = data.custom_instances;
        self.faces = data.faces;
        self.network = crate::ui::NetworkUi {
            draft: data.proxy.clone(),
            ..Default::default()
        };
        self.proxy = data.proxy;
        self.bridge.update(&self.accounts, &self.tasks);
        self.runs.clear();
        self.log_cache = None;
        self.load_suggestion_reports();
        // Instance pages and mod listings belong to the old profile.
        self.inst = InstancesUi::default();
        // Theme is per profile: force a re-apply on the next frame.
        self.applied_theme = None;
        self.theme_fade = None;
    }

    /// Save settings now if they changed.
    pub(crate) fn persist_settings(&mut self) {
        if self.settings != self.saved_settings {
            match self.settings.save(&self.dirs) {
                Ok(()) => self.saved_settings = self.settings.clone(),
                Err(e) => self.toasts.push(
                    Kind::Error,
                    t!("tasks.could_not_save_settings"),
                    e.to_string(),
                ),
            }
        }
    }

    pub(crate) fn palette(&self) -> &'static Palette {
        match &self.theme_fade {
            Some(fade) => fade.palette(self.settings.theme),
            None => theme::palette(self.settings.theme),
        }
    }

    /// Apply theme changes, cross-fading from the previous theme.
    fn update_theme(&mut self, ctx: &egui::Context, frame: &eframe::Frame) {
        let now = ctx.input(|i| i.time);
        let mut changed = false;
        if self.applied_theme != Some(self.settings.theme) {
            // The first apply (startup, profile switch) is instant.
            self.theme_fade = self
                .applied_theme
                .map(|from| crate::theme_fade::ThemeFade::new(from, now));
            self.applied_theme = Some(self.settings.theme);
            changed = true;
        }
        if let Some(fade) = &mut self.theme_fade {
            if !fade.update(now) {
                self.theme_fade = None;
            }
            ctx.request_repaint();
            changed = true;
        }
        if changed {
            theme::apply(ctx, self.palette());
            crate::titlebar::apply(frame, self.palette());
        }
        let maximized = ctx.input(|i| i.viewport().maximized.unwrap_or(false));
        crate::titlebar::sync_maximized(frame, maximized);
        crate::titlebar::tick_frameless_guard();
    }

    pub(crate) fn set_tab(&mut self, tab: Tab, now: f64) {
        if self.tab != tab {
            if self.tab == Tab::Discover {
                self.inst.preview = None;
                self.inst.pack_preview = None;
            }
            if self.tab_history.len() >= TAB_HISTORY {
                self.tab_history.remove(0);
            }
            self.tab_history.push(self.tab);
            self.tab = tab;
            self.tab_changed_at = now;
        }
    }

    /// Go to `tab` and drop Discover from the back history, so Back doesn't return to a
    /// Discover page whose job (a modpack install) is done.
    pub(crate) fn set_tab_forget_discover(&mut self, tab: Tab, now: f64) {
        self.set_tab(tab, now);
        self.tab_history.retain(|t| *t != Tab::Discover);
    }

    /// Mouse Back or Alt+Left: close the preview, modpack or instance page, else the previous tab.
    fn go_back(&mut self, ctx: &egui::Context) {
        let (back, now) = ctx.input(|i| {
            (
                i.pointer.button_pressed(egui::PointerButton::Extra1)
                    || (i.modifiers.alt && i.key_pressed(egui::Key::ArrowLeft)),
                i.time,
            )
        });
        if !back {
            return;
        }
        if matches!(self.tab, Tab::Instances | Tab::Discover)
            && self.inst.go_back(self.tab == Tab::Discover)
        {
            return;
        }
        if let Some(tab) = self.tab_history.pop() {
            if self.tab == Tab::Discover {
                self.inst.preview = None;
                self.inst.pack_preview = None;
            }
            self.tab = tab;
            self.tab_changed_at = now;
        }
    }

    pub(crate) fn face(&self, account: &Account) -> Face {
        self.faces
            .get(&account.uuid)
            .cloned()
            .unwrap_or_else(avatar::default_face)
    }

    pub(crate) fn save_accounts(&mut self) -> bool {
        self.friends
            .cancel_discord_login_if_account_changed(self.accounts.active.as_deref());
        self.arctic_update_sync_owner();
        self.bridge.update(&self.accounts, &self.tasks);
        if let Err(e) = self.accounts.save(&self.dirs) {
            self.toasts.push(
                Kind::Error,
                t!("tasks.could_not_save_accounts"),
                e.to_string(),
            );
            return false;
        }
        true
    }

    pub(crate) fn add_signed_in(&mut self, account: Account) {
        if account.is_microsoft() {
            self.tasks.fetch_face(account.uuid.clone());
        }
        self.toasts.push(
            Kind::Success,
            tf!("tasks.signed_in_as", username = account.username),
            "",
        );
        self.offer_profile_link(&account);
        self.accounts.upsert(account);
        self.save_accounts();
    }

    /// A required update blocks Play from the moment it is found until the
    /// new version is actually running, including after a failed install.
    pub(crate) fn update_required(&self) -> bool {
        match &self.update {
            UpdateState::Available { info, .. }
            | UpdateState::Installing { info, .. }
            | UpdateState::Failed {
                retry: Some(info), ..
            } => info.required,
            UpdateState::Installed { required } => *required,
            _ => false,
        }
    }

    pub(crate) fn start_update(&mut self, info: UpdateInfo) {
        self.tasks.install_update(info.clone());
        self.update = UpdateState::Installing {
            done: 0,
            total: info.asset_size,
            info,
        };
    }

    pub(crate) fn start_login(&mut self, browser: bool) {
        self.cancel_login();
        self.login_attempts += 1;
        let attempt = self.login_attempts;
        let cancel = Arc::new(AtomicBool::new(false));
        if browser {
            self.tasks.login_browser(attempt, cancel.clone());
        } else {
            self.tasks.login_device_code(attempt, cancel.clone());
        }
        self.add_account = AddAccount::Microsoft {
            attempt,
            cancel,
            device_code: None,
            browser,
        };
    }

    pub(crate) fn cancel_login(&mut self) {
        if let AddAccount::Microsoft { cancel, .. } = &self.add_account {
            cancel.store(true, Ordering::Relaxed);
            self.add_account = AddAccount::Choose;
        }
    }

    fn is_current_login(&self, attempt: LoginAttempt) -> bool {
        matches!(self.add_account, AddAccount::Microsoft { attempt: a, .. } if a == attempt)
    }

    /// Start preparing + launching the selected version for the active account.
    pub(crate) fn launch_selected(&mut self) {
        self.launch_selected_as(None);
    }

    /// The Join button of a server. A running game is brought to the front and told to connect (the
    /// Arctic Client listens for that); without a running game, the player is asked (once, if they
    /// like) before Minecraft starts. Returns false while that question is up.
    pub(crate) fn join_server(&mut self, address: &str) -> bool {
        use crate::toasts::Kind;
        let running = self
            .runs
            .active()
            .map(|r| (r.id, r.game().map(|g| g.pid())))
            .next();
        match running {
            Some((_, None)) => {
                self.toasts.push(
                    Kind::Info,
                    t!("tasks.minecraft_is_still_starting"),
                    t!("tasks.try_join_again_when_its_window_is_up"),
                );
            }
            Some((run, Some(pid))) => {
                crate::focus::game_window(pid);
                if self.bridge.send_join(run, address) {
                    self.friends.my_server = Some(address.to_owned());
                    self.toasts.push(
                        Kind::Info,
                        t!("tasks.joining_in_the_running_game"),
                        address.to_owned(),
                    );
                } else {
                    // No Arctic Client in that game: nothing can tell it to switch servers.
                    let copied = arboard::Clipboard::new()
                        .and_then(|mut c| c.set_text(address.to_owned()))
                        .is_ok();
                    self.toasts.push(
                        Kind::Info,
                        t!("tasks.cant_switch_servers_in_this_game"),
                        if copied {
                            tf!(
                                "tasks.it_has_no_arctic_client_is_copied_add_it_in",
                                address = address
                            )
                        } else {
                            tf!(
                                "tasks.it_has_no_arctic_client_add_in_the_games",
                                address = address
                            )
                        },
                    );
                }
            }
            None if self.settings.confirm_join_launch => {
                self.join_confirm = Some(address.to_owned());
                self.join_confirm_never = false;
                return false;
            }
            None => self.launch_into(arctic_core::launch::QuickPlay::Server(address.to_owned())),
        }
        true
    }

    /// "Do you want to launch Minecraft to join this server?"
    pub(crate) fn join_confirm_dialog(&mut self, ctx: &egui::Context) {
        let Some(address) = self.join_confirm.clone() else {
            return;
        };
        let p = self.palette();
        let (mut yes, mut cancel) = (false, false);
        let modal = egui::Modal::new(egui::Id::new("join_confirm"))
            .frame(crate::ui::dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(380.0);
                crate::widgets::lift_controls(ui, p);
                ui.label(
                    egui::RichText::new(t!("tasks.do_you_want_to_launch_minecraft_to_join_this"))
                        .size(18.0)
                        .strong()
                        .color(p.text),
                );
                ui.add_space(4.0);
                ui.label(egui::RichText::new(&address).color(p.muted));
                ui.add_space(8.0);
                ui.checkbox(&mut self.join_confirm_never, t!("tasks.dont_show_again"))
                    .on_hover_text(t!("tasks.you_can_turn_this_question_back_on_in"));
                ui.add_space(10.0);
                crate::widgets::row(ui, |ui| {
                    if crate::widgets::button(ui, p, None, t!("tasks.cancel"), false).clicked() {
                        cancel = true;
                    }
                    if crate::widgets::button(ui, p, None, t!("tasks.yes"), true).clicked() {
                        yes = true;
                    }
                });
            });
        if yes {
            self.join_confirm = None;
            self.discover.open = false;
            if self.join_confirm_never {
                self.settings.confirm_join_launch = false;
                self.persist_settings();
            }
            self.launch_into(arctic_core::launch::QuickPlay::Server(address));
        } else if cancel || modal.should_close() {
            self.join_confirm = None;
        }
    }

    /// Start the selected instance straight into a server or world.
    pub(crate) fn launch_into(&mut self, target: arctic_core::launch::QuickPlay) {
        if let arctic_core::launch::QuickPlay::Server(address) = &target {
            self.friends.my_server = Some(address.clone());
        }
        if let arctic_core::launch::QuickPlay::Duel { friend, .. } = &target {
            let who = friend.as_ref().map_or("a friend", |f| f.1.as_str());
            self.toasts.push(
                crate::toasts::Kind::Info,
                t!("tasks.starting_a_duel"),
                tf!("tasks.the_game_makes_an_arena_and_invites", who = who),
            );
        }
        self.launch_selected_as(Some(target));
    }

    fn launch_selected_as(&mut self, quick_play: Option<arctic_core::launch::QuickPlay>) {
        // Mods that would stop the game while loading: offer the fixes first.
        let instance = self.selected_instance().clone();
        if self.held_by_clashes(&instance, &quick_play) {
            return;
        }
        self.launch_unchecked(quick_play);
    }

    /// Start the selected instance as is (its mods were checked, or the player chose to).
    pub(crate) fn launch_unchecked(&mut self, quick_play: Option<arctic_core::launch::QuickPlay>) {
        let ManifestState::Ready(manifest) = &self.manifest else {
            return;
        };
        // Arctic follows the Play-tab version; custom instances pin theirs (one without, a
        // pure-vanilla default kept from before Arctic with no version picked yet, follows it too).
        let instance = self.selected_instance().clone();
        let version_id = if instance.is_default() || instance.version.is_none() {
            self.settings.last_version.clone()
        } else {
            instance.version.clone()
        };
        let Some(version) = version_id
            .as_deref()
            .and_then(|id| manifest.find(id))
            .cloned()
        else {
            self.toasts.push(
                Kind::Error,
                t!("tasks.unknown_minecraft_version"),
                tf!(
                    "tasks.needs_a_version_that_isnt_in_mojangs_list",
                    name = instance.name
                ),
            );
            return;
        };
        let Some(account) = self.accounts.active().cloned() else {
            return;
        };
        if self.runs.instance_active(&instance.id) {
            self.toasts.push(
                Kind::Info,
                tf!("tasks.is_already_running", name = instance.name),
                t!("tasks.last_copy_keeps_settings"),
            );
        }
        let copy = self.runs.next_copy(&instance.id);
        self.warn_if_proxy_misses_servers(&instance, &version.id);
        // A new launch isn't on the previous game's server yet.
        self.voice.forget_place();
        self.discord.game_started(
            tf!("tasks.minecraft", id = version.id),
            instance.kind_label().to_owned(),
        );
        let id = self.runs.start(
            &instance.id,
            &version.id,
            format!("{} · {}", instance.name, version.id),
            instance.game_dir(&self.dirs),
        );
        if let Some(run) = self.runs.get_mut(id) {
            run.instance_dir = Some(self.dirs.instance_dir(&instance.id));
        }
        self.run_note(
            id,
            format!(
                "──── Launching {} ({}) as {} ────",
                instance.name, version.id, account.username
            ),
        );
        self.log_source = LogSource::Game(id);
        let bridge = self.bridge.register_launch(id);
        let start = crate::tasks::StartAt {
            copy,
            quick_play,
            bridge,
        };
        self.bridge.allow(&account.id);
        self.tasks
            .launch(id, version, instance, account, self.settings.clone(), start);
    }

    /// Theme, zoom and back navigation, the first part of drawing once fonts are in.
    fn apply_look(&mut self, ctx: &egui::Context, native: &mut eframe::Frame) {
        self.update_theme(ctx, native);
        crate::zoom::apply(ctx, self.settings.interface_size);
        self.go_back(ctx);
    }

    /// The visible UI, then the per-frame bookkeeping that follows it.
    fn draw_shell(&mut self, ui: &mut egui::Ui, ctx: &egui::Context) {
        self.shell(ui);
        self.splash.show(ctx, self.palette());
        self.autosave_settings(ctx);
    }

    /// The non-drawing half of a pass, in the order the launcher needs it.
    fn background_pass(&mut self, ctx: &egui::Context, native: &mut eframe::Frame) {
        arctic_core::cosmetics::set_reduce_cape_motion(self.settings.reduce_cape_motion);
        while let Ok(incoming) = self.events.try_recv() {
            self.handle_event(incoming, ctx);
        }
        if std::mem::take(&mut self.maximize_pending) {
            ctx.send_viewport_cmd(egui::ViewportCommand::Maximized(true));
        }
        self.tick_minecraft_skin_sync(ctx);
        self.window_and_tray(ctx, native);
        if self.world_purge_at.elapsed() >= WORLD_PURGE_EVERY {
            self.purge_world_trash();
        }
        ctx.request_repaint_after(WORLD_PURGE_EVERY.saturating_sub(self.world_purge_at.elapsed()));
        self.probe_internal_channel();
        crate::auto_update::sync(
            self.settings.auto_install_updates,
            self.settings.restart_hidden_for_updates,
            self.settings.update_channel,
            // A local server would stop with the restart, under the people playing on it.
            self.runs.any_active() || arctic_core::self_host::any_active(),
        );
        let playing = self.runs.any_active();
        if !playing {
            self.voice.forget_place();
        }
        let together = self.together_status();
        let visible_server = self
            .voice
            .reported_server()
            .filter(|server| !self.settings.is_server_hidden(server));
        self.discord.sync(
            self.settings.discord_presence,
            playing,
            together,
            self.settings.discord_show_server,
            visible_server,
        );
        // Server changes arrive on the bridge while this window is in the
        // background. A slow tick is enough to notice them; Discord is only
        // told when the text changes.
        if playing && self.settings.discord_presence && self.settings.discord_show_server {
            ctx.request_repaint_after(Duration::from_secs(1));
        }
        if let Some(muted) = self.voice.take_muted() {
            self.settings.voice.muted = muted;
            self.persist_settings();
        }
        self.voice
            .update(&self.dirs, &self.settings.voice, self.accounts.active());
        self.voice.tick();
        self.together_bridge();
        self.panorama_bridge(ctx.input(|i| i.time));
        self.forget_idle_images();
    }

    /// While hidden nothing paints and nothing asks for another pass, so ask for one ourselves.
    fn tick_while_hidden(&self, ctx: &egui::Context) {
        let hidden = crate::window::hidden();
        if hidden {
            ctx.request_repaint_after(HIDDEN_TICK);
        }
    }

    /// Tray icon, close-to-tray and starts forwarded from other processes.
    fn window_and_tray(&mut self, ctx: &egui::Context, frame: &eframe::Frame) {
        // How long the launcher window is open, added to the stats once a minute.
        let open = self.open_flushed.elapsed();
        if open >= std::time::Duration::from_secs(60) {
            let secs = if crate::window::hidden() {
                0
            } else {
                open.as_secs().min(300)
            };
            if let Err(e) = arctic_core::playtime::add_launcher_time(&self.dirs, secs) {
                log::warn!("launcher open time: {e}");
            }
            self.open_flushed = std::time::Instant::now();
            self.playtime = arctic_core::playtime::Stats::load(&self.dirs);
        }
        if !self.window_known {
            self.window_known = true;
            crate::window::remember(frame);
            log::info!(
                "window ready{}",
                if crate::window::hidden() {
                    " (hidden)"
                } else {
                    ""
                }
            );
            let wake_ctx = ctx.clone();
            crate::single_instance::on_wake(move || {
                crate::window::show();
                wake_ctx.request_repaint();
            });
        }
        crate::window::keep_hidden(ctx);
        if self.settings.tray && self.tray.is_none() && crate::window::is_known() {
            self.tray = crate::tray::Tray::new(ctx);
        }
        let tray_on = self.settings.tray && self.tray.is_some();
        let close_requested = ctx.input(|i| i.viewport().close_requested());
        if close_requested {
            self.friends.cancel_discord_login();
        }
        if tray_on && !crate::tray::quitting() && close_requested {
            ctx.send_viewport_cmd(egui::ViewportCommand::CancelClose);
            if !self.settings.tray_asked && !self.close_prompt {
                // The first time: ask what closing should do, with the window still up.
                self.close_prompt = true;
            } else {
                // Closing again while the question is up (or any later time) just closes.
                self.close_prompt = false;
                self.settings.tray_asked = true;
                self.persist_settings();
                self.inst.close_transient_overlays();
                crate::window::hide();
                self.trim_now(ctx);
            }
        }
        if crate::trim::tick(ctx, self.runs.any_game(), self.tab as usize) {
            self.trim_now(ctx);
        }
        #[cfg(windows)]
        self.hand_tray_over(ctx, tray_on);
        let now = ctx.input(|i| i.time);
        let actions: Vec<_> = self
            .tray
            .as_ref()
            .map(|t| t.actions.try_iter().collect())
            .unwrap_or_default();
        for action in actions {
            match action {
                crate::tray::Action::Play => {
                    self.set_tab(Tab::Play, now);
                    if !self.runs.instance_active(&self.selected_instance().id) {
                        self.launch_selected();
                    }
                }
            }
        }
        while let Ok(args) = self.forwarded.try_recv() {
            let opts = StartupOptions::parse(args);
            if let Some(tab) = opts.tab {
                self.set_tab(tab, now);
            }
            if let Some(query) = &opts.account
                && let Some(id) = self.accounts.find(query).map(|a| a.id.clone())
            {
                self.accounts.set_active(&id);
                self.friends
                    .cancel_discord_login_if_account_changed(self.accounts.active.as_deref());
                self.arctic_update_sync_owner();
            }
            if let Some(request) = opts.launch_request() {
                self.pending_launch = Some(request);
                self.run_pending_launch(now);
            }
        }
    }

    /// The first time the window is closed: keep Arctic in the tray, or quit?
    pub(crate) fn close_prompt_dialog(&mut self, ctx: &egui::Context) {
        if !self.close_prompt {
            return;
        }
        let p = self.palette();
        let mut keep = false;
        let mut quit = false;
        // A modal: the window behind it is dimmed and can't be clicked while the question is up.
        egui::Modal::new(egui::Id::new("close_prompt"))
            .frame(crate::ui::dialog_frame(p))
            .show(ctx, |ui| {
                ui.set_width(380.0);
                ui.label(
                    egui::RichText::new(t!("tasks.keep_arctic_running_in_the_tray"))
                        .size(18.0)
                        .strong()
                        .color(p.text),
                );
                ui.add_space(4.0);
                ui.label(
                    egui::RichText::new(t!("tasks.it_hides_next_to_the_clock_look_behind_the"))
                        .color(p.muted),
                );
                ui.add_space(10.0);
                ui.horizontal(|ui| {
                    if crate::widgets::button(ui, p, None, t!("tasks.keep_in_tray"), true).clicked()
                    {
                        keep = true;
                    }
                    if crate::widgets::button(ui, p, None, t!("tasks.quit_arctic"), false).clicked()
                    {
                        quit = true;
                    }
                });
            });
        if keep {
            self.close_prompt = false;
            self.settings.tray = true;
            self.settings.tray_asked = true;
            self.persist_settings();
            self.inst.close_transient_overlays();
            crate::window::hide();
            self.trim_now(ctx);
        } else if quit {
            self.close_prompt = false;
            self.settings.tray = false;
            self.settings.tray_asked = true;
            self.persist_settings();
            crate::tray::set_quitting();
            ctx.send_viewport_cmd(egui::ViewportCommand::Close);
        }
    }

    /// Hidden in the tray for a while with nothing running: a small process keeps the icon from
    /// here on (see `tray_host`), and this one closes, giving back the window's memory.
    #[cfg(windows)]
    fn hand_tray_over(&mut self, ctx: &egui::Context, tray_on: bool) {
        if !tray_on || !crate::window::hidden() || crate::tray::quitting() {
            self.hidden_since = None;
            return;
        }
        let since = *self
            .hidden_since
            .get_or_insert_with(std::time::Instant::now);
        let left = crate::tray_host::HAND_OVER_AFTER.saturating_sub(since.elapsed());
        if !left.is_zero() {
            ctx.request_repaint_after(left);
            return;
        }
        if self.runs.any_active() || arctic_core::self_host::any_active() {
            // A game, a launch or a local server is going: look again later.
            self.hidden_since = Some(std::time::Instant::now());
            return;
        }
        self.persist_settings();
        if crate::tray_host::start() {
            log::info!("the tray icon is kept by a small process now");
            crate::tray::set_quitting();
            crate::window::close();
        } else {
            self.hidden_since = Some(std::time::Instant::now());
        }
    }

    /// Apply a cold or forwarded launch request once the manifest has finished loading.
    fn run_pending_launch(&mut self, now: f64) {
        if matches!(self.manifest, ManifestState::Loading) {
            return;
        }
        let Some(request) = self.pending_launch.take() else {
            return;
        };
        match request {
            LaunchRequest::Instance(id) => {
                let Some(instance) = self.instance_by_id(&id) else {
                    self.toasts
                        .push(Kind::Error, t!("instances.shortcut_instance_not_found"), id);
                    return;
                };
                self.settings.last_instance = (!instance.is_default()).then_some(id);
                self.set_tab(Tab::Play, now);
            }
            LaunchRequest::Version(query) => {
                self.launch_requested_version(query);
                return;
            }
        }
        if let ManifestState::Failed(e) = &self.manifest {
            self.toasts
                .push(Kind::Error, tf!("play.could_not_load_versions", e = e), "");
        } else if self.update_required() {
            self.toasts.push(
                Kind::Info,
                t!("play.a_required_launcher_update_must_be_installed"),
                "",
            );
        } else if self.accounts.active().is_none() {
            // No account to play with: open the sign-in step instead of failing silently.
            self.set_tab(Tab::Accounts, now);
            self.toasts
                .push(Kind::Info, t!("tasks.choose_an_account_to_play"), "");
        } else {
            self.launch_selected();
        }
    }

    fn launch_requested_version(&mut self, query: String) {
        let ManifestState::Ready(manifest) = &self.manifest else {
            return;
        };
        let id = match query.as_str() {
            "latest" | "latest-release" => Some(manifest.latest.release.clone()),
            "latest-snapshot" => Some(manifest.latest.snapshot.clone()),
            other => manifest.find(other).map(|v| v.id.clone()),
        };
        match id {
            Some(id) if self.accounts.active().is_some() && !self.update_required() => {
                self.settings.last_version = Some(id);
                self.launch_selected();
            }
            Some(id) => {
                self.settings.last_version = Some(id);
                self.toasts
                    .push(Kind::Info, t!("tasks.choose_an_account_to_play"), "");
            }
            None => self
                .toasts
                .push(Kind::Error, tf!("tasks.unknown_version", query = query), ""),
        }
    }

    fn handle_event(&mut self, event: Event, ctx: &egui::Context) {
        let now = ctx.input(|i| i.time);
        match event {
            Event::Manifest(Ok(m)) => {
                if self.settings.last_version.is_none() {
                    self.settings.last_version = Some(m.latest.release.clone());
                }
                self.manifest = ManifestState::Ready(m);
                self.run_pending_launch(now);
            }
            Event::Manifest(Err(e)) => {
                self.manifest = ManifestState::Failed(e);
                if matches!(self.pending_launch, Some(LaunchRequest::Instance(_))) {
                    self.run_pending_launch(now);
                }
            }
            Event::LaunchProgress(id, snapshot) => self.on_launch_progress(id, snapshot, now),
            Event::ModMalwareWarning(warning) => {
                crate::window::show();
                self.mod_malware_warnings.push_back(warning);
            }
            Event::LaunchCancelled(id) => {
                self.runs.cancel(id);
                self.bridge.forget_launch(id);
                if matches!(self.log_source, LogSource::Game(run) if run == id) {
                    self.log_source = self
                        .runs
                        .latest()
                        .map_or(LogSource::Launcher, |run| LogSource::Game(run.id));
                }
            }
            Event::UpdateProgress(p) => {
                if let UpdateState::Installing { done, total, .. } = &mut self.update {
                    (*done, *total) = (p.bytes_done, p.bytes_total);
                }
            }
            Event::AccountRefreshed {
                profile,
                previous,
                fresh,
            } => {
                if self.dirs.profile_root() == profile
                    && self.accounts.replace_refreshed(&previous, fresh)
                {
                    self.save_accounts();
                }
            }
            Event::Launched(id, result) => {
                let result = result.map(|(game, log_file, version, java)| {
                    self.installed.insert(version);
                    if let Some(run) = self.runs.get_mut(id) {
                        run.java = Some(java);
                        run.log_file = Some(log_file);
                        run.game_dir = game.game_dir().to_path_buf();
                        if let Some(warning) = run.memory_warning() {
                            run.push_log([arctic_core::launch::logparse::LogLine {
                                level: arctic_core::launch::logparse::Level::Warn,
                                text: format!("──── Arctic: {warning} ────"),
                            }]);
                            let title = run.title.clone();
                            self.toasts.push(
                                Kind::Info,
                                tf!("tasks.not_much_memory", title = title),
                                warning,
                            );
                        }
                    }
                    game
                });
                self.on_launched(id, result, ctx);
            }
            Event::Game(id, event) => self.on_game_event(id, event, ctx),
            Event::DeviceCode(attempt, code) => {
                if let AddAccount::Microsoft {
                    attempt: current,
                    device_code,
                    ..
                } = &mut self.add_account
                    && *current == attempt
                {
                    *device_code = Some(code);
                }
            }
            // Results from cancelled or superseded attempts are ignored.
            Event::LoginFinished(attempt, _) if !self.is_current_login(attempt) => {}
            Event::LoginFinished(_, Ok(account)) => {
                self.add_account = AddAccount::Closed;
                if std::mem::take(&mut self.login_from_game) {
                    self.bridge
                        .set_login_status("done", Some(&account.username), None);
                }
                self.add_signed_in(account);
                self.bridge.update(&self.accounts, &self.tasks);
            }
            Event::LoginFinished(_, Err(e)) => {
                if std::mem::take(&mut self.login_from_game) {
                    self.bridge
                        .set_login_status("failed", None, Some(e.as_str()));
                }
                self.add_account = AddAccount::Failed(e);
            }
            Event::Face(uuid, face) => {
                self.faces.insert(uuid, face);
            }
            e @ (Event::LoaderGames(..)
            | Event::PackVersions(..)
            | Event::PackPreview(..)
            | Event::LoaderVersions(..)
            | Event::ModSearch(..)
            | Event::HubTags(..)
            | Event::ModsScanned(..)
            | Event::ModProgress(..)
            | Event::ModInstalled(..)
            | Event::ContentProgress(..)
            | Event::ContentInstalled(..)
            | Event::ModUpdatesChecked(..)
            | Event::ModUpdatesApplied(..)
            | Event::RetargetChecked(..)
            | Event::Retargeted(..)
            | Event::LoaderChecked(..)
            | Event::LoaderSwitched(..)
            | Event::HubBanner(..)
            | Event::ModIcon(..)
            | Event::ModGalleryImage(..)) => self.on_instances_event(e, ctx),
            Event::Share(id, event) => self.on_share_event(id, event),
            Event::WorldsDone(id, result) => self.on_worlds_done(id, result),
            Event::OfflineLaunch => self.toasts.push(
                crate::toasts::Kind::Info,
                t!("tasks.offline"),
                t!("tasks.offline_launch_hint"),
            ),
            Event::PickerMissing => self.toasts.push(
                crate::toasts::Kind::Error,
                t!("tasks.no_file_picker_on_this_system"),
                t!("tasks.install_zenity_or_xdg_desktop_portal_or_drop"),
            ),
            Event::ModpackInstalled(result) => self.on_modpack_installed(result),
            Event::InstanceDuplicated(result) => self.on_instance_duplicated(result),
            Event::ShadersSwitchedOn(id) => {
                // Already saved by the launch; the page shows it from now on.
                if let Some(instance) = self.instance_mut(&id) {
                    instance.shaders = true;
                }
                self.toasts.push(
                    crate::toasts::Kind::Info,
                    t!("tasks.iris_added_for_your_shader_packs"),
                    "",
                );
            }
            Event::MigrateScanned(folder, result) => {
                self.on_migrate_scanned(folder.is_some(), result)
            }
            Event::MigrateProgress(label, p) => self.on_migrate_progress(label, p),
            Event::MigrateItemDone(outcome) => self.on_migrate_item(outcome),
            Event::MigrateFinished => self.on_migrate_finished(),
            Event::Storage(e) => self.on_storage_event(e, ctx),
            Event::PackSearch(request, result) => self.on_pack_search(request, result),
            Event::PackInstalled(instance, project, result) => {
                self.on_pack_installed(instance, project, result)
            }
            Event::PackInfo(done) => self.on_pack_info(ctx, done),
            Event::PackUpdatesChecked(instance, kind, result) => {
                self.on_pack_updates_checked(instance, kind, result)
            }
            Event::PackUpdatesApplied(instance, kind, result) => {
                self.on_pack_updates_applied(instance, kind, result)
            }
            Event::ServerList(request, list) => self.on_server_list(ctx, request, list),
            Event::DirectPing(address, status) => self.on_direct_ping(address, status),
            Event::ServerStatus(request, address, status) => {
                self.on_server_status(ctx, request, address, status)
            }
            Event::Arctic(generation, event) => {
                // Dropping a stale sign-in reply revokes the session it carries.
                if generation.is_current() {
                    self.on_arctic(generation, event, ctx);
                }
            }
            Event::Friends {
                generation,
                account_id,
                arctic_id,
                request,
                result,
            } => {
                if generation.is_current()
                    && self.accounts.active().is_some_and(|active| {
                        active.id == account_id && active.arctic == arctic_id && active.on_arctic()
                    })
                {
                    self.on_friends(request, result, now);
                }
            }
            Event::FriendsRefresh(player) => self.on_friends_refresh(player, now),
            Event::FriendDone(result) => self.on_friend_done(result),
            Event::DiscordLogin(attempt, event) => {
                self.friends
                    .on_discord_login(ctx, &mut self.toasts, &attempt, event);
            }
            #[cfg(feature = "offline-accounts")]
            Event::RecoveryCode(result) => self.on_recovery_code(result),
            Event::ChatHistory(friend, request, result) => {
                self.on_chat_history(friend, request, result)
            }
            Event::ChatSent(owner, friend, request, result) => {
                self.on_chat_sent(owner, friend, request, result);
            }
            Event::ChatImage(id, result) => self.on_chat_image(ctx, id, result),
            Event::ChatNew(account, after, result) => self.on_chat_new(account, after, result),
            Event::PublicServerIcon(address, png) => self.on_public_server_icon(ctx, address, png),
            Event::PublicServers(list) => self.on_public_servers(list),
            Event::ServerSubmitted(owner, request, result) => {
                self.on_server_submitted(owner, request, result);
            }
            Event::Bedrock(e) => self.on_bedrock_event(e),
            Event::Screenshots(list) => self.on_screenshot_list(list),
            Event::ScreenshotThumb(path, result) => self.on_screenshot_thumb(ctx, path, result),
            Event::ScreenshotCopied(result) => self.on_screenshot_copied(result),
            Event::BackdropPicked(picked) => {
                if let Some(path) = picked {
                    self.settings.custom_backdrop = Some(path);
                    self.settings.backdrop = arctic_core::settings::Backdrop::Custom;
                    self.settings.panorama_backdrop_on = false;
                    self.persist_settings();
                }
            }
            Event::WearSkinFromGame(id) => self.wear_skin_from_game(id),
            Event::AddSkinFromGame(name, png, slim) => self.add_skin_from_game(&name, &png, slim),
            Event::AddAccountFromGame => {
                // Straight to Microsoft's sign-in in the browser; the game
                // follows along over the bridge, the launcher stays hidden.
                if !matches!(self.add_account, AddAccount::Microsoft { .. }) {
                    self.start_login(true);
                }
                self.login_from_game = true;
                self.bridge.set_login_status("waiting", None, None);
            }
            #[cfg(feature = "offline-accounts")]
            Event::AddOfflineFromGame(name) => {
                // Outside an Arctic account a new offline name is a guest.
                if let Ok(account) = arctic_core::auth::offline::guest(&name) {
                    self.add_guest(account);
                }
            }
            Event::RemoveAccountFromGame(id) => {
                if let Some(account) = self.accounts.accounts.iter().find(|a| a.id == id)
                    && account.arctic.is_none()
                {
                    self.toasts.push(
                        Kind::Info,
                        tf!("play.removed", username = account.username),
                        "",
                    );
                    self.accounts.remove(&id);
                    self.save_accounts();
                }
            }
            Event::ShareCode(result) => self.on_share_code(result, ctx),
            Event::ShareSaved(result) => self.on_share_saved(result),
            Event::ShareLoaded(result) => self.on_share_loaded(result),
            Event::ShareProgress(p) => self.sharing.progress = Some(p),
            Event::ShareImported(result) => self.on_share_imported(result, now),
            Event::ShareModsLookedUp(id, result) => self.on_share_mods_looked_up(&id, result),
            e @ (Event::SkinAccount(..)
            | Event::MinecraftSkinSynced(..)
            | Event::PlayerSkin(..)
            | Event::SkinFile(..)
            | Event::SkinPngSaved(..)
            | Event::ArcticLook(..)
            | Event::ArcticLookSaved(..)
            | Event::ArcticCatalog(..)
            | Event::CapeFile(..)
            | Event::CapeGif(..)
            | Event::OptifineCape(..)
            | Event::Gallery(..)
            | Event::GalleryTaken(..)
            | Event::GalleryDone(..)
            | Event::GalleryShared(..)
            | Event::GalleryReview(..)
            | Event::CapeGallery(..)
            | Event::CapeGalleryTextures(..)
            | Event::CapeGalleryTaken(..)
            | Event::CapeGalleryReported(..)
            | Event::CapeGalleryShared(..)
            | Event::CapeGalleryReview(..)
            | Event::CapePngSaved(..)
            | Event::CapeMakerFile(..)
            | Event::CapeMakerBuilt(..)) => self.on_skins_event(e),
            Event::CrashReportSent(result) => match result {
                Ok(()) => self.toasts.push(
                    Kind::Success,
                    t!("tasks.crash_report_sent"),
                    t!("tasks.thanks_that_helps_fix_it"),
                ),
                Err(e) => self
                    .toasts
                    .push(Kind::Error, t!("tasks.couldnt_send_the_report"), e),
            },
            Event::SuggestionSent(profile, result) => self.on_suggestion_sent(&profile, result),
            Event::SuggestionReplies(request, updates, failed) => {
                self.on_suggestion_replies(request, updates, failed);
            }
            Event::LogSent(result) => self.on_log_sent(result, ctx),
            Event::UpdateChecked(result) => self.on_update_checked(result),
            Event::InternalChannel(id, allowed) => self.on_internal_channel(id, allowed),
            Event::ProxyTested(proxy, result) => self.on_proxy_tested(proxy, result),
            Event::UpdateInstalled(result) => self.on_update_installed(result),
            // The update thread installed one while the launcher was open.
            Event::UpdateApplied(required) => self.update = UpdateState::Installed { required },
            Event::ReleaseNotes(result) => self.on_release_notes(result),
        }
    }

    /// Ask once per launch, and again when the active account changes, whether it may use the
    /// internal update channel (the settings offer it only then).
    fn probe_internal_channel(&mut self) {
        if arctic_core::update::managed_by_flatpak() {
            return;
        }
        let Some(account) = self.accounts.active() else {
            return;
        };
        if self
            .internal_channel
            .as_ref()
            .is_some_and(|(id, _)| id == &account.id)
        {
            return;
        }
        self.internal_channel = Some((account.id.clone(), None));
        self.tasks.probe_internal_channel(account.clone());
    }

    fn on_internal_channel(&mut self, id: String, allowed: Option<bool>) {
        let Some((asked, answer)) = &mut self.internal_channel else {
            return;
        };
        if *asked != id {
            return;
        }
        *answer = allowed;
        // Lost the tester role (or another account): quietly back on stable.
        if allowed == Some(false) && self.settings.update_channel == UpdateChannel::Internal {
            log::info!("internal updates aren't available to this account; channel set to stable");
            self.settings.update_channel = UpdateChannel::Stable;
            self.persist_settings();
        }
    }

    /// The settings offer the internal channel.
    pub(crate) fn internal_channel_offered(&self) -> bool {
        self.settings.update_channel == UpdateChannel::Internal
            || matches!(self.internal_channel, Some((_, Some(true))))
    }

    fn on_update_checked(&mut self, result: Result<Option<UpdateInfo>, String>) {
        if let Ok(Some(info)) = &result
            && (self.settings.auto_install_updates || info.required)
        {
            // Installs quietly unless a required update needs its overlay.
            self.start_update(info.clone());
            return;
        }
        self.update = match result {
            Ok(Some(info)) => UpdateState::Available {
                info,
                dismissed: false,
            },
            Ok(None) => UpdateState::UpToDate,
            Err(error) => {
                log::warn!("update check failed: {error}");
                UpdateState::Failed { error, retry: None }
            }
        };
    }

    fn on_update_installed(&mut self, result: Result<(), String>) {
        let UpdateState::Installing { info, .. } = &self.update else {
            return;
        };
        if result.is_ok() {
            crate::auto_update::mark_installed();
            if (self.settings.auto_install_updates || info.required)
                && crate::auto_update::restart_if_unnoticed(info.required)
            {
                return;
            }
        }
        self.update = match result {
            Ok(()) => UpdateState::Installed {
                required: info.required,
            },
            Err(error) => {
                log::warn!("update install failed: {error}");
                UpdateState::Failed {
                    error,
                    retry: Some(info.clone()),
                }
            }
        };
    }

    /// Persist settings once the user stops dragging a control.
    fn autosave_settings(&mut self, ctx: &egui::Context) {
        let dragging = ctx.input(|i| i.pointer.any_down());
        if !dragging {
            self.persist_settings();
        }
    }

    /// Whether the animated backdrop runs: chosen, and the GPU can afford it.
    pub(crate) fn animated(&self) -> bool {
        self.settings.animations && !self.software_gl
    }

    /// Once, on the first frame: ask the graphics driver what draws. Software rendering (llvmpipe on
    /// a Chromebook's Linux, Windows' basic renderer, a VM) turns the animated backdrop and the
    /// glass blur into a whole-PC slowdown, so both stay off there.
    fn check_renderer(&mut self, frame: &eframe::Frame) {
        if self.gl_checked {
            return;
        }
        let Some(gl) = frame.gl() else {
            return;
        };
        use eframe::glow::HasContext;
        // SAFETY: a plain string query on the context eframe is drawing with.
        let name = unsafe { gl.get_parameter_string(eframe::glow::RENDERER) };
        self.gl_checked = true;
        self.software_gl = is_software_renderer(&name)
            && !(crate::devshot::enabled() && std::env::var_os("ARCTIC_DEVSHOT_ANIM").is_some());
        log::info!(
            "graphics: {name}{}",
            if self.software_gl {
                t!("tasks.software_animations_and_glass_blur_off")
            } else {
                ""
            }
        );
    }
}

impl eframe::App for ArcticApp {
    fn ui(&mut self, ui: &mut egui::Ui, native: &mut eframe::Frame) {
        crate::window::count_frame();
        self.check_renderer(native);
        let ctx = egui::Context::clone(ui.ctx());
        // The language's script font, once it's needed (a profile switch can change the language).
        crate::i18n::ensure_fonts(&ctx);
        self.apply_look(&ctx, native);
        #[cfg(windows)]
        self.build_signature.poll();
        self.draw_shell(ui, &ctx);
        if std::env::var("ARCTIC_DEVSHOT_PAGE").as_deref() == Ok("modpacks")
            && crate::devshot::enabled()
            && self.tab != Tab::Discover
        {
            self.set_tab(Tab::Discover, 0.0);
        }
        if crate::devshot::enabled() {
            let tab = match std::env::var("ARCTIC_DEVSHOT_PAGE").as_deref() {
                Ok("app-settings") => Some(Tab::Settings),
                Ok("about") => Some(Tab::About),
                Ok("skins" | "gallery" | "cape-gallery" | "capes-gallery") => Some(Tab::Skins),
                _ => None,
            };
            if let Some(tab) = tab.filter(|t| *t != self.tab) {
                self.set_tab(tab, 0.0);
            }
        }
        if let Some(tab) = self
            .devshot
            .open_tab
            .take()
            .and_then(|i| Tab::ALL.get(i).copied())
        {
            self.set_tab(tab, 0.0);
        }
        if let Some(section) = self
            .devshot
            .open_hub
            .take()
            .and_then(|i| crate::ui::Section::ALL.get(i).copied())
        {
            self.open_hub(section, 0.0);
        }
        if let Some(id) = self.devshot.open_instance.take() {
            self.set_tab(Tab::Instances, 0.0);
            self.open_instance(&id);
            match std::env::var("ARCTIC_DEVSHOT_PAGE").as_deref() {
                Ok("settings") => self.inst.page = crate::ui::InstancePage::Settings,
                Ok("replays") => self.inst.page = crate::ui::InstancePage::Replays,
                _ => {}
            }
        }
        if matches!(self.manifest, ManifestState::Ready(_)) {
            if let Some(address) = self.devshot.join.take() {
                self.launch_into(arctic_core::launch::QuickPlay::Server(address));
            } else if let Some(how) = self.devshot.launch.take() {
                if how == "duel" {
                    self.launch_into(arctic_core::launch::QuickPlay::Duel {
                        kit: "sword".into(),
                        friend: None,
                    });
                } else {
                    self.launch_selected();
                }
            }
        }
        self.devshot_share();
        self.devshot.update(&ctx);
    }

    /// Runs even when eframe skips the egui pass (window hidden, minimized, occluded, or no
    /// Wayland frame callbacks), so everything that is not drawing belongs here.
    fn logic(&mut self, ctx: &egui::Context, native: &mut eframe::Frame) {
        let (now, focused, minimized, occluded) = ctx.input(|i| {
            let viewport = i.viewport();
            (
                i.time,
                viewport.focused.unwrap_or(i.raw.focused),
                viewport.minimized,
                viewport.occluded,
            )
        });
        if focused && !self.window_focused {
            crate::window::restore_on_focus();
        }
        self.window_focused = focused;
        self.background_pass(ctx, native);
        self.tick_while_hidden(ctx);
        // Wayland does not report minimization or occlusion, so focus loss also pauses it.
        let active = backdrop_active(true, focused, crate::window::hidden(), minimized, occluded);
        self.backdrop_clock.tick(now, active && self.animated());
        self.panos
            .tick_preview(now, active && self.tab == Tab::Screenshots);
    }

    fn on_exit(&mut self, _gl: Option<&eframe::glow::Context>) {
        self.cancel_login();
        self.friends.cancel_discord_login();
        if self.settings.exit_games_with_launcher {
            for run in &mut self.runs.list {
                run.force_close();
                if let Some(game) = run.game() {
                    game.terminate();
                }
            }
        }
        if self.settings != self.saved_settings {
            let _ = self.settings.save(&self.dirs);
        }
        if arctic_core::self_host::any_active() {
            // They save and stop, which can take a while: not behind a frozen window.
            crate::single_instance::leave();
            crate::window::hide();
            self.hosting.shutdown();
        }
    }
}

/// A GL renderer name that is the CPU pretending to be a GPU.
pub(crate) fn is_software_renderer(name: &str) -> bool {
    let name = name.to_ascii_lowercase();
    [
        "llvmpipe",
        "softpipe",
        "swrast",
        "software rasterizer", // i18n-ignore
        "swiftshader",
        "gdi generic", // i18n-ignore
        "microsoft basic render",
        "mesa offscreen", // i18n-ignore
    ]
    .iter()
    .any(|soft| name.contains(soft))
}

#[cfg(test)]
mod software_renderer_tests {
    use super::is_software_renderer;

    #[test]
    fn software_drivers_are_told_from_gpus() {
        assert!(is_software_renderer("llvmpipe (LLVM 17.0.6, 256 bits)"));
        assert!(is_software_renderer("Software Rasterizer"));
        assert!(is_software_renderer("GDI Generic"));
        assert!(is_software_renderer("Google SwiftShader"));
        assert!(!is_software_renderer(
            "NVIDIA GeForce RTX 3080 Ti/PCIe/SSE2"
        ));
        assert!(!is_software_renderer(
            "Mesa Intel(R) Iris(R) Xe Graphics (TGL GT2)"
        ));
        assert!(!is_software_renderer("AMD Radeon RX 6800 XT"));
    }
}

#[cfg(test)]
mod backdrop_motion_tests {
    use super::{BackdropClock, backdrop_active};

    #[test]
    fn background_pauses_for_each_inactive_state() {
        assert!(backdrop_active(true, true, false, Some(false), Some(false)));
        assert!(backdrop_active(true, true, false, None, None));
        assert!(!backdrop_active(false, true, false, None, None));
        assert!(!backdrop_active(true, false, false, None, None));
        assert!(!backdrop_active(true, true, true, None, None));
        assert!(!backdrop_active(true, true, false, Some(true), None));
        assert!(!backdrop_active(true, true, false, None, Some(true)));
    }

    #[test]
    fn background_clock_resumes_without_counting_paused_time() {
        let mut clock = BackdropClock::default();
        for (now, active) in [(1.0, true), (2.0, true), (3.0, false), (100.0, false)] {
            clock.tick(now, active);
        }
        assert_eq!(clock.seconds, 1.0);
        clock.tick(101.0, true);
        assert_eq!(clock.seconds, 1.0);
        clock.tick(102.0, true);
        assert_eq!(clock.seconds, 2.0);
    }
}
