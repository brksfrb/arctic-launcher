//! User settings persisted to `settings.json`. Contains no secrets.

use std::collections::BTreeSet;
use std::path::{Path, PathBuf};

use arctic_panorama::cube::normalize_dir;
use serde::{Deserialize, Serialize};

use crate::Result;
use crate::storage::{DataDirs, load_json, save_json};
use crate::update::UpdateChannel;

pub const MIN_MEMORY_MB: u32 = 512;
pub const DEFAULT_MAX_MEMORY_MB: u32 = 4096;
pub const DEFAULT_WIDTH: u32 = 854;
pub const DEFAULT_HEIGHT: u32 = 480;
const MIN_WIDTH: u32 = 320;
const MIN_HEIGHT: u32 = 240;

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct Settings {
    /// `-Xmx` in MiB.
    pub max_memory_mb: u32,
    /// `-Xms` in MiB.
    pub min_memory_mb: u32,
    pub window_width: u32,
    pub window_height: u32,
    pub fullscreen: bool,
    /// Maximize the game window once it opens.
    pub game_maximized: bool,
    /// Prepare and start the game without using everything the PC has: a few downloads at a
    /// time and the game starting at low priority, for computers that freeze under load.
    pub gentle_launch: bool,
    /// Keep the classes a start loads ready-made for the next one (Java's AOT class cache,
    /// Java 25 and newer, so 26.1 and up). On by default; see `launch::aot_cache`.
    pub class_cache: bool,
    /// On by default: a launcher waiting in the tray restarts into an installed update by itself.
    /// Off: use the update on the next launch, or with "Restart now" in Settings.
    pub restart_hidden_for_updates: bool,
    /// Whether the one-time quiet-update default migration has been applied.
    #[serde(default)]
    pub quiet_updates_migrated: bool,
    /// Whether the one-time bundled panorama default migration has been applied.
    #[serde(default)]
    pub panorama_backdrop_migrated: bool,
    #[serde(default)]
    pub default_panorama_migrated: bool,
    /// Extra JVM flags, whitespace separated.
    pub extra_jvm_args: String,
    /// Use this `java(w).exe` instead of a managed runtime.
    pub java_override: Option<PathBuf>,
    /// Version last selected on the Play tab (Vanilla instance).
    pub last_version: Option<String>,
    /// Instance last selected on the Play tab (`None` = Vanilla).
    pub last_instance: Option<String>,
    /// Tab last chosen in the Play tab's version picker (All, Installed, Favorites).
    pub version_view: VersionView,
    /// Offer snapshots in version pickers.
    pub show_snapshots: bool,
    /// Offer old alpha/beta versions in version pickers.
    pub show_old_versions: bool,
    pub update_channel: UpdateChannel,
    pub check_updates_on_start: bool,
    /// New versions download and install by themselves; the launcher switches to them when it
    /// restarts, or right away while it waits hidden in the tray with no game running.
    pub auto_install_updates: bool,
    /// The launcher version that last ran (to say "Updated to …" once after an update).
    pub launcher_version_seen: String,
    /// After an update, show what's new and what's fixed in a popup.
    pub show_release_notes: bool,
    /// Already showed the one-time prompt explaining Arctic Account benefits to offline players.
    #[serde(default)]
    pub arctic_account_prompted: bool,
    /// The third-party client loaded into Bedrock when it is started from the launcher (`latite`,
    /// `flarial`), or none.
    pub bedrock_client: Option<String>,
    /// Animated backdrop (aurora, snow, shooting stars).
    pub animations: bool,
    /// Animated capes stand still on their first frame in the launcher (a
    /// viewer's choice; it doesn't change what anyone else sees).
    pub reduce_cape_motion: bool,
    /// The 3D player preview (Skins, Cosmetics) never turns by itself; only dragging turns it.
    pub lock_preview_rotation: bool,
    /// Ids of animated capes whose wearer turned "Animate" off: the still
    /// image is published instead. Capes not listed animate.
    pub capes_still: Vec<String>,
    /// Also publish equipped Arctic skins to the active Microsoft account.
    pub sync_minecraft_skin: bool,
    /// Whether the first automatic Minecraft skin change has been explained.
    pub minecraft_skin_sync_explained: bool,
    /// Short snowflake intro when the launcher opens.
    pub intro: bool,
    /// Open the launcher window maximized.
    pub start_maximized: bool,
    pub theme: ThemeMode,
    /// What's behind the launcher.
    pub backdrop: Backdrop,
    /// The image used when the backdrop is [`Backdrop::Custom`].
    pub custom_backdrop: Option<PathBuf>,
    /// A captured panorama folder behind the launcher, spinning like the title screen, while
    /// [`Settings::panorama_backdrop_on`] (see [`Settings::panorama_background`]).
    pub panorama_backdrop: Option<PathBuf>,
    /// The panorama is the background. Stored with `backdrop: "custom"` rather than a backdrop of its own,
    /// so an older launcher reading these settings sees a value it knows.
    pub panorama_backdrop_on: bool,
    /// A captured panorama folder the Arctic Client shows behind its title screen (`None`: its usual
    /// background). Sent to the game when it starts; see [`Settings::title_panorama_set`].
    pub title_panorama: Option<PathBuf>,
    /// When [`Settings::title_panorama`] was last changed here (Unix seconds; 0: never). The game takes the
    /// launcher's choice once per change, so a choice made in game afterwards stays.
    pub title_panorama_set: u64,
    pub on_game_start: GameStartAction,
    /// What happens to a crash report when the game crashes.
    pub crash_reports: CrashReports,
    /// How to reach the player about a crash they reported (a Discord name or an e-mail): optional, sent with
    /// the report.
    pub crash_contact: String,
    /// Show what you're playing on Discord.
    pub discord_presence: bool,
    /// Also show the server address on Discord. Off unless chosen: an IP,
    /// localhost, or a private network is still written as "Private server".
    /// Ignored while [`Settings::discord_presence`] is off.
    pub discord_show_server: bool,
    /// First-run setup finished (or skipped) for this profile.
    pub onboarded: bool,
    /// Keep running in the system tray when the window is closed.
    pub tray: bool,
    /// The first-close question about the tray was asked (or the choice was made in setup).
    pub tray_asked: bool,
    /// The setup's "how did you hear about us?" question was shown (it is asked once).
    pub heard_asked: bool,
    /// The "Arctic Client already includes most of this" notice was shown when another client
    /// was brought in (it is shown once).
    pub external_client_notice_seen: bool,
    /// Versions starred in the version picker.
    pub favorite_versions: Vec<String>,
    /// Menu style of the Arctic Client in game.
    pub client_style: ClientStyle,
    /// When `client_style` was picked (Unix seconds; 0 = never). The game
    /// adopts a newer pick, but keeps a style changed in game until then.
    pub client_style_set: u64,
    /// Fancy mode of the Arctic Client: smooth font and rounded shapes.
    /// Picked together with `client_style` (same timestamp).
    pub client_fancy: bool,
    /// Friends may see which server you're on (last known from the Arctic
    /// server; until then, the game doesn't say).
    pub share_server_with_friends: bool,
    /// Server hosts/domains never shown to Friends or in Discord Rich Presence.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub hidden_servers: Vec<String>,
    /// Ask before starting Minecraft just to join a server (the dialog's "Don't show again" turns it off).
    pub confirm_join_launch: bool,
    pub check_mods_for_malware: bool,
    /// Quitting the launcher also closes games it started (off: they keep running).
    pub exit_games_with_launcher: bool,
    /// Mentions of Arctic's supporter (About, playing together).
    pub show_sponsor: bool,
    /// A "Quick tip" card in the sidebar: one feature at a time.
    pub quick_tips: bool,
    /// Games start with the Arctic Client (the mod). Off: no instance gets it, whatever its own switch says.
    pub play_with_client: bool,
    /// How big the launcher's interface is, in percent on top of the system's display scaling;
    /// 0 is Auto (a little smaller on crowded screens, see arctic-app's zoom.rs).
    pub interface_size: u16,
    /// Laptops with two graphics cards: run the game on the high-performance
    /// one (Windows' per-program choice; one the player made is kept).
    pub high_performance_gpu: bool,
    /// Proximity voice chat.
    pub voice: VoiceSettings,
    /// The interface's language: a code like "tr", or "system" for the computer's.
    pub language: String,
    /// What this profile's instances share (server list, client and game settings).
    pub shared: crate::shared::SharedSettings,
    /// Setting keys explicitly changed by the user (preserved across future default changes).
    #[serde(default, skip_serializing_if = "BTreeSet::is_empty")]
    pub explicit: BTreeSet<String>,
}

/// Proximity voice chat: off until turned on.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct VoiceSettings {
    pub enabled: bool,
    /// Push-to-talk (the key is set in game); otherwise voice activation.
    pub push_to_talk: bool,
    /// Voice activation threshold, dBFS.
    pub threshold_db: f32,
    /// Device names; `None` = the system default.
    pub input: Option<String>,
    pub output: Option<String>,
    /// Everyone's volume and your microphone's (1 = unchanged).
    pub volume: f32,
    pub mic_gain: f32,
    /// Only hear (and be heard by) friends.
    pub friends_only: bool,
    /// Players (UUIDs) you muted.
    pub muted: Vec<String>,
    /// Also talk with Simple Voice Chat players on servers that run it.
    pub simple_voice_chat: bool,
}

impl Default for VoiceSettings {
    fn default() -> Self {
        Self {
            enabled: false,
            push_to_talk: false,
            threshold_db: -45.0,
            input: None,
            output: None,
            volume: 1.0,
            mic_gain: 1.0,
            friends_only: false,
            muted: Vec::new(),
            simple_voice_chat: false,
        }
    }
}

/// How the Arctic Client styles Minecraft's menus.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum ClientStyle {
    /// Deep night blue with ice accents.
    #[default]
    Arctic,
    /// Violet sky with northern-light greens.
    Aurora,
    /// Plain black and white, no colors.
    Classic,
    /// Minecraft's own menus (the Arctic HUD still works).
    Vanilla,
}

impl ClientStyle {
    pub const ALL: [ClientStyle; 4] = [Self::Arctic, Self::Aurora, Self::Classic, Self::Vanilla];

    /// The id the Arctic mod knows the style by.
    pub fn id(self) -> &'static str {
        match self {
            Self::Arctic => "arctic",
            Self::Aurora => "aurora",
            Self::Classic => "classic",
            Self::Vanilla => "vanilla",
        }
    }

    pub fn name(self) -> &'static str {
        match self {
            Self::Arctic => "Arctic",
            Self::Aurora => "Aurora",
            Self::Classic => "Classic",
            Self::Vanilla => "Vanilla",
        }
    }
}

/// What the launcher window does once the game window is up.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum GameStartAction {
    #[default]
    KeepOpen,
    /// Minimize while playing, restore when the game closes.
    Minimize,
}

/// Whether crash reports are sent to Arctic: never on its own unless chosen.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum CrashReports {
    /// Offer to send each one.
    #[default]
    Ask,
    Always,
    Never,
}

/// The launcher's background.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Backdrop {
    Aurora,
    /// The painted arctic night (aurora, mountains, snow).
    // "world" was saved by a test build that made the picture the default.
    #[serde(alias = "world")]
    Scenery,
    /// A still frame of the painted arctic night.
    Static,
    /// The active theme's background color.
    Solid,
    /// Your own Minecraft: the newest screenshot from the instance, or the
    /// title screen panorama of its version, dimmed.
    Picture,
    /// An image the player chose ([`Settings::custom_backdrop`]), dimmed like the screenshot; or a
    /// captured panorama ([`Settings::panorama_background`]).
    Custom,
    /// The bundled title screen panorama.
    #[default]
    #[serde(other)]
    Panorama,
}

/// Launcher color theme.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum ThemeMode {
    /// Aurora night.
    #[default]
    Default,
    Dark,
    Light,
    /// The aurora night through frosted glass cards.
    Glass,
}

/// Which versions the Play tab's version picker lists.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum VersionView {
    #[default]
    All,
    Installed,
    Favorites,
}

impl VersionView {
    /// The tab to open this session. A saved Installed or Favorites tab that is empty opens on
    /// All instead; the saved choice itself is left alone.
    pub fn for_session(self, has_favorites: bool, has_installed: bool) -> Self {
        match self {
            Self::Favorites if !has_favorites => Self::All,
            Self::Installed if !has_installed => Self::All,
            tab => tab,
        }
    }
}

impl Default for Settings {
    fn default() -> Self {
        Self {
            max_memory_mb: DEFAULT_MAX_MEMORY_MB,
            min_memory_mb: MIN_MEMORY_MB,
            window_width: DEFAULT_WIDTH,
            window_height: DEFAULT_HEIGHT,
            fullscreen: false,
            game_maximized: false,
            gentle_launch: false,
            class_cache: true,
            restart_hidden_for_updates: true,
            quiet_updates_migrated: true,
            panorama_backdrop_migrated: true,
            default_panorama_migrated: true,
            extra_jvm_args: String::new(),
            java_override: None,
            last_version: None,
            last_instance: None,
            version_view: VersionView::All,
            show_snapshots: false,
            show_old_versions: false,
            update_channel: UpdateChannel::Stable,
            check_updates_on_start: true,
            auto_install_updates: true,
            launcher_version_seen: String::new(),
            show_release_notes: true,
            arctic_account_prompted: false,
            bedrock_client: None,
            animations: true,
            reduce_cape_motion: false,
            lock_preview_rotation: false,
            capes_still: Vec::new(),
            sync_minecraft_skin: true,
            minecraft_skin_sync_explained: false,
            intro: true,
            start_maximized: false,
            theme: ThemeMode::Default,
            backdrop: Backdrop::default(),
            custom_backdrop: None,
            panorama_backdrop: None,
            panorama_backdrop_on: false,
            title_panorama: None,
            title_panorama_set: 0,
            on_game_start: GameStartAction::KeepOpen,
            crash_reports: CrashReports::Ask,
            crash_contact: String::new(),
            discord_presence: true,
            discord_show_server: false,
            onboarded: false,
            tray: true,
            tray_asked: false,
            heard_asked: false,
            external_client_notice_seen: false,
            favorite_versions: Vec::new(),
            client_style: ClientStyle::Arctic,
            client_style_set: 0,
            client_fancy: false,
            share_server_with_friends: false,
            hidden_servers: Vec::new(),
            confirm_join_launch: true,
            check_mods_for_malware: true,
            exit_games_with_launcher: false,
            show_sponsor: true,
            quick_tips: true,
            play_with_client: true,
            interface_size: 0,
            high_performance_gpu: true,
            voice: VoiceSettings::default(),
            language: "system".to_owned(),
            shared: crate::shared::SharedSettings::default(),
            explicit: BTreeSet::new(),
        }
    }
}

impl Settings {
    pub fn load(dirs: &DataDirs) -> Result<Self> {
        Self::load_with_save(&dirs.settings_file(), |settings| {
            settings.save_migrated(dirs)
        })
    }

    pub fn migrate_profiles(dirs: &DataDirs) {
        let profiles = dirs.profiles_dir();
        let entries = match std::fs::read_dir(&profiles) {
            Ok(entries) => entries,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => return,
            Err(error) => {
                log::warn!("couldn't list profiles in {}: {error}", profiles.display());
                return;
            }
        };
        for entry in entries {
            let result = entry.and_then(|entry| Ok((entry.path(), entry.file_type()?)));
            match result {
                Ok((path, kind)) if kind.is_dir() => {
                    let settings = path.join("settings.json");
                    if settings.is_file()
                        && let Err(error) =
                            Self::load_with_save(&settings, |s| save_json(&settings, s))
                    {
                        log::warn!("couldn't load {}: {error}", settings.display());
                    }
                }
                Err(error) => log::warn!("couldn't inspect profile: {error}"),
                _ => {}
            }
        }
    }

    fn load_with_save(path: &Path, save: impl FnOnce(&Self) -> Result<()>) -> Result<Self> {
        let original = load_json::<Self>(path)?.unwrap_or_default();
        let mut settings = original.clone().sanitized();
        let migrate_quiet_updates = !settings.quiet_updates_migrated;
        let migrate_panorama = !settings.panorama_backdrop_migrated;
        if migrate_quiet_updates {
            settings.restart_hidden_for_updates = true;
            settings.quiet_updates_migrated = true;
        }
        if migrate_panorama {
            if settings.backdrop == Backdrop::Scenery {
                settings.backdrop = Backdrop::Panorama;
            }
            settings.panorama_backdrop_migrated = true;
        }
        if !settings.default_panorama_migrated {
            if settings.backdrop == Backdrop::Scenery || settings.is_captured_backdrop() {
                settings.backdrop = Backdrop::Panorama;
            }
            settings.panorama_backdrop = None;
            settings.panorama_backdrop_on = false;
            settings.default_panorama_migrated = true;
        }
        if settings != original
            && let Err(error) = save(&settings)
        {
            // Keep the loaded preferences usable and retry persistence on the next load/save.
            settings.quiet_updates_migrated = !migrate_quiet_updates;
            settings.panorama_backdrop_migrated = !migrate_panorama;
            settings.default_panorama_migrated = original.default_panorama_migrated;
            log::warn!("couldn't persist settings migrations: {error}");
        }
        Ok(settings)
    }

    /// The captured panorama behind the launcher, if that is the background.
    pub fn panorama_background(&self) -> Option<&Path> {
        self.is_captured_backdrop()
            .then_some(self.panorama_backdrop.as_deref())
            .flatten()
    }

    fn is_captured_backdrop(&self) -> bool {
        self.backdrop == Backdrop::Custom && self.panorama_backdrop_on
    }

    pub fn uses_panorama_background(&self) -> bool {
        matches!(self.backdrop, Backdrop::Panorama | Backdrop::Aurora)
            || self.is_captured_backdrop()
    }

    /// Make the captured panorama in `dir` the background.
    pub fn use_panorama_background(&mut self, dir: PathBuf) {
        self.backdrop = Backdrop::Custom;
        self.panorama_backdrop = Some(normalize_dir(&dir));
        self.default_panorama_migrated = true;
        self.panorama_backdrop_on = true;
    }

    /// Mark a setting key as explicitly changed by the user.
    /// Normalize a server address for blacklist comparison (lowercase, strip whitespace, `:port`, trailing `.`).
    pub fn normalize_server_host(raw: &str) -> String {
        let trimmed = raw.trim().to_ascii_lowercase();
        let host = if let Some(rest) = trimmed.strip_prefix('[') {
            rest.split_once(']').map_or(trimmed.as_str(), |(h, _)| h)
        } else {
            trimmed.split_once(':').map_or(trimmed.as_str(), |(h, _)| h)
        };
        host.trim_end_matches('.').to_owned()
    }

    /// True if `server` matches any host or parent domain in `hidden_servers`.
    pub fn is_server_hidden(&self, server: &str) -> bool {
        let host = Self::normalize_server_host(server);
        if host.is_empty() {
            return false;
        }
        self.hidden_servers.iter().any(|entry| {
            let pat = Self::normalize_server_host(entry);
            !pat.is_empty()
                && (host == pat
                    || (host.len() > pat.len()
                        && host.ends_with(&pat)
                        && host.as_bytes()[host.len() - pat.len() - 1] == b'.'))
        })
    }

    /// Add a server host/domain to `hidden_servers`; returns true if added.
    pub fn add_hidden_server(&mut self, raw: &str) -> bool {
        let norm = Self::normalize_server_host(raw);
        if norm.is_empty() || self.hidden_servers.iter().any(|e| Self::normalize_server_host(e) == norm) {
            return false;
        }
        self.hidden_servers.push(norm);
        true
    }

    /// Remove a server host/domain from `hidden_servers`; returns true if removed.
    pub fn remove_hidden_server(&mut self, raw: &str) -> bool {
        let norm = Self::normalize_server_host(raw);
        let before = self.hidden_servers.len();
        self.hidden_servers.retain(|e| Self::normalize_server_host(e) != norm);
        self.hidden_servers.len() != before
    }

    pub fn mark_explicit(&mut self, key: &str) {
        if !key.is_empty() {
            self.explicit.insert(key.to_owned());
        }
    }

    /// True when the user explicitly changed this setting key.
    pub fn is_explicit(&self, key: &str) -> bool {
        self.explicit.contains(key)
    }

    /// Record any top-level keys that differ from `previous` into `self.explicit`.
    pub fn record_changes_from(&mut self, previous: &serde_json::Map<String, serde_json::Value>) {
        if let Some(prev_explicit) = previous.get("explicit").and_then(|v| v.as_array()) {
            for item in prev_explicit {
                if let Some(k) = item.as_str() {
                    self.explicit.insert(k.to_owned());
                }
            }
        }
        if let Ok(serde_json::Value::Object(now)) = serde_json::to_value(&*self) {
            for (k, v) in now {
                if k == "explicit" || k.ends_with("_migrated") {
                    continue;
                }
                if let Some(prev) = previous.get(&k)
                    && prev != &v
                {
                    self.explicit.insert(k);
                }
            }
        }
    }

    pub fn save(&self, dirs: &DataDirs) -> Result<()> {
        self.save_inner(dirs, true)
    }

    fn save_migrated(&self, dirs: &DataDirs) -> Result<()> {
        self.save_inner(dirs, false)
    }

    fn save_inner(&self, dirs: &DataDirs, track_explicit: bool) -> Result<()> {
        let mut settings = self.clone().sanitized();
        // A successful save commits the migration while preserving any later user choice.
        settings.quiet_updates_migrated = true;
        settings.panorama_backdrop_migrated = true;
        settings.default_panorama_migrated = true;
        let path = dirs.settings_file();
        if track_explicit
            && let Ok(raw) = std::fs::read_to_string(&path)
            && let Ok(serde_json::Value::Object(prev)) = serde_json::from_str(&raw)
        {
            settings.record_changes_from(&prev);
        }
        save_json(&path, &settings)
    }

    /// Clamp values into ranges the JVM / game will accept.
    pub fn sanitized(self) -> Self {
        let max_memory_mb = self.max_memory_mb.max(MIN_MEMORY_MB);
        Self {
            max_memory_mb,
            min_memory_mb: self.min_memory_mb.clamp(MIN_MEMORY_MB, max_memory_mb),
            window_width: self.window_width.max(MIN_WIDTH),
            window_height: self.window_height.max(MIN_HEIGHT),
            panorama_backdrop: self.panorama_backdrop.as_deref().map(normalize_dir),
            title_panorama: self.title_panorama.as_deref().map(normalize_dir),
            ..self
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn quiet_updates_migrate_once_and_preserve_later_choices() {
        let dir = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(dir.path());
        save_json(
            &dirs.settings_file(),
            &serde_json::json!({"restart_hidden_for_updates": false}),
        )
        .unwrap();
        let mut settings = Settings::load(&dirs).unwrap();
        assert!(settings.restart_hidden_for_updates);
        assert!(settings.quiet_updates_migrated);
        // The migration is persisted even before any UI settings changes.
        let persisted: Settings = load_json(&dirs.settings_file()).unwrap().unwrap();
        assert!(persisted.quiet_updates_migrated);
        settings.restart_hidden_for_updates = false;
        settings.save(&dirs).unwrap();
        assert!(!Settings::load(&dirs).unwrap().restart_hidden_for_updates);
    }

    #[test]
    fn update_channel_loads_from_old_and_unknown_settings() {
        for (json, channel) in [
            (
                serde_json::json!({"max_memory_mb": 4096}),
                UpdateChannel::Stable,
            ),
            (
                serde_json::json!({"update_channel": "beta"}),
                UpdateChannel::Beta,
            ),
            (
                serde_json::json!({"update_channel": "internal"}),
                UpdateChannel::Internal,
            ),
            (
                serde_json::json!({"update_channel": "nightly", "max_memory_mb": 8192}),
                UpdateChannel::Stable,
            ),
        ] {
            let dir = tempfile::tempdir().unwrap();
            let dirs = DataDirs::new(dir.path());
            save_json(&dirs.settings_file(), &json).unwrap();
            let settings = Settings::load(&dirs).unwrap();
            assert_eq!(settings.update_channel, channel, "{json}");
        }
        let dir = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(dir.path());
        save_json(
            &dirs.settings_file(),
            &serde_json::json!({"update_channel": "nightly", "max_memory_mb": 8192}),
        )
        .unwrap();
        assert_eq!(Settings::load(&dirs).unwrap().max_memory_mb, 8192);
    }

    #[test]
    fn migration_save_failure_preserves_settings_and_retries() {
        let dir = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(dir.path());
        let original = serde_json::json!({
            "restart_hidden_for_updates": false,
            "max_memory_mb": 8192,
            "theme": "light",
            "backdrop": "scenery",
            "favorite_versions": ["1.21.1"],
            "auto_install_updates": false
        });
        save_json(&dirs.settings_file(), &original).unwrap();
        let expected: Settings = serde_json::from_value(original.clone()).unwrap();
        let settings = Settings::load_with_save(&dirs.settings_file(), |migrated| {
            assert!(migrated.quiet_updates_migrated);
            assert!(migrated.panorama_backdrop_migrated);
            Err(crate::Error::io(
                dirs.settings_file(),
                std::io::Error::from(std::io::ErrorKind::StorageFull),
            ))
        })
        .unwrap();
        assert_eq!(
            settings,
            Settings {
                restart_hidden_for_updates: true,
                backdrop: Backdrop::Panorama,
                ..expected
            }
        );
        let persisted: serde_json::Value = load_json(&dirs.settings_file()).unwrap().unwrap();
        assert_eq!(persisted, original);

        let retried = Settings::load(&dirs).unwrap();
        assert!(retried.quiet_updates_migrated);
        assert!(retried.panorama_backdrop_migrated);
        assert_eq!(retried.backdrop, Backdrop::Panorama);
        assert_eq!(retried.max_memory_mb, settings.max_memory_mb);
        let persisted: Settings = load_json(&dirs.settings_file()).unwrap().unwrap();
        assert_eq!(persisted, retried);
    }

    #[test]
    fn successful_save_after_migration_failure_preserves_opt_out() {
        let dir = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(dir.path());
        save_json(
            &dirs.settings_file(),
            &serde_json::json!({"restart_hidden_for_updates": false}),
        )
        .unwrap();
        let mut settings = Settings::load_with_save(&dirs.settings_file(), |_| {
            Err(crate::Error::io(
                dirs.settings_file(),
                std::io::Error::from(std::io::ErrorKind::StorageFull),
            ))
        })
        .unwrap();
        assert!(settings.restart_hidden_for_updates);
        assert!(!settings.quiet_updates_migrated);

        settings.restart_hidden_for_updates = false;
        settings.save(&dirs).unwrap();

        let persisted: Settings = load_json(&dirs.settings_file()).unwrap().unwrap();
        assert!(persisted.quiet_updates_migrated);
        assert!(!persisted.restart_hidden_for_updates);
        let reloaded = Settings::load(&dirs).unwrap();
        assert!(reloaded.quiet_updates_migrated);
        assert!(!reloaded.restart_hidden_for_updates);
    }

    #[test]
    fn new_settings_restart_hidden_by_default() {
        assert!(Settings::default().restart_hidden_for_updates);
        let dir = tempfile::tempdir().unwrap();
        assert!(
            Settings::load(&DataDirs::new(dir.path()))
                .unwrap()
                .restart_hidden_for_updates
        );
    }

    #[test]
    fn playing_with_the_client_is_on_unless_turned_off() {
        assert!(Settings::default().play_with_client);
        let old: Settings = serde_json::from_str("{}").unwrap();
        assert!(
            old.play_with_client,
            "settings saved before the switch existed keep the client"
        );
        let off: Settings = serde_json::from_str(r#"{"play_with_client": false}"#).unwrap();
        assert!(!off.play_with_client);
    }

    #[test]
    fn sanitize_clamps_memory_and_resolution() {
        let s = Settings {
            max_memory_mb: 100,
            min_memory_mb: 9000,
            window_width: 1,
            window_height: 1,
            ..Settings::default()
        }
        .sanitized();
        assert_eq!(s.max_memory_mb, MIN_MEMORY_MB);
        assert_eq!(s.min_memory_mb, MIN_MEMORY_MB);
        assert_eq!((s.window_width, s.window_height), (MIN_WIDTH, MIN_HEIGHT));
    }

    #[test]
    fn panorama_background_is_stored_as_a_backdrop_older_launchers_know() {
        let mut s = Settings {
            custom_backdrop: Some(PathBuf::from("/pics/mine.png")),
            ..Settings::default()
        };
        assert_eq!(s.panorama_background(), None);
        s.use_panorama_background(PathBuf::from("/game/screenshots/panoramas/a"));
        assert_eq!(
            s.panorama_background(),
            Some(Path::new("/game/screenshots/panoramas/a"))
        );
        let json = serde_json::to_value(&s).unwrap();
        // "custom" is a backdrop every launcher version reads; the panorama fields are extra.
        assert_eq!(json["backdrop"], "custom");
        assert_eq!(json["custom_backdrop"], "/pics/mine.png");
        let back: Settings = serde_json::from_value(json).unwrap();
        assert_eq!(back.panorama_background(), s.panorama_background());
        // Another backdrop picked: the panorama is remembered but not shown.
        s.backdrop = Backdrop::Scenery;
        assert_eq!(s.panorama_background(), None);
        assert!(s.panorama_backdrop.is_some());
    }

    #[test]
    fn aurora_backdrop_round_trips() {
        assert_eq!(serde_json::to_value(Backdrop::Aurora).unwrap(), "aurora");
        assert_eq!(
            serde_json::from_str::<Backdrop>(r#""aurora""#).unwrap(),
            Backdrop::Aurora
        );
    }

    #[test]
    fn default_panorama_migrates_each_profile_once() {
        let tmp = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(tmp.path());
        for (id, saved, capture_on) in [
            ("default", "panorama", false),
            ("inactive", "scenery", false),
            ("capture", "custom", true),
            ("stale", "retired", true),
            ("picture", "picture", false),
            ("still", "static", false),
            ("solid", "solid", false),
            ("custom", "custom", false),
            ("aurora", "aurora", false),
        ] {
            let profile = dirs.with_profile(id);
            save_json(
                &profile.settings_file(),
                &serde_json::json!({
                    "backdrop": saved,
                    "panorama_backdrop_migrated": true,
                    "panorama_backdrop": "old/capture",
                    "panorama_backdrop_on": capture_on,
                    "custom_backdrop": "picture.png"
                }),
            )
            .unwrap();
        }
        let empty = dirs.with_profile("empty");
        std::fs::create_dir_all(empty.profile_root()).unwrap();
        Settings::migrate_profiles(&dirs);
        assert!(!empty.settings_file().exists());
        for (id, expected) in [
            ("default", Backdrop::Panorama),
            ("inactive", Backdrop::Panorama),
            ("capture", Backdrop::Panorama),
            ("stale", Backdrop::Panorama),
            ("picture", Backdrop::Picture),
            ("still", Backdrop::Static),
            ("solid", Backdrop::Solid),
            ("custom", Backdrop::Custom),
            ("aurora", Backdrop::Aurora),
        ] {
            let profile = dirs.with_profile(id);
            let settings: Settings = load_json(&profile.settings_file()).unwrap().unwrap();
            assert!(settings.default_panorama_migrated, "{id}");
            assert_eq!(settings.backdrop, expected, "{id}");
            assert!(!settings.panorama_backdrop_on, "{id}");
            assert_eq!(settings.panorama_backdrop, None, "{id}");
            assert_eq!(settings.custom_backdrop, Some("picture.png".into()), "{id}");
        }

        let capture = dirs.with_profile("capture");
        let mut settings = Settings::load(&capture).unwrap();
        let path = PathBuf::from(r"new/capturesolder");
        settings.use_panorama_background(path.clone());
        settings.save(&capture).unwrap();
        let before = std::fs::read(capture.settings_file()).unwrap();
        Settings::migrate_profiles(&dirs);
        assert_eq!(std::fs::read(capture.settings_file()).unwrap(), before);
        assert_eq!(
            Settings::load(&capture).unwrap().panorama_background(),
            Some(normalize_dir(&path).as_path())
        );
    }

    #[test]
    fn bundled_panorama_migrates_old_backdrops_once() {
        assert!(Settings::default().uses_panorama_background());
        let missing: Settings = serde_json::from_str("{}").unwrap();
        assert!(missing.uses_panorama_background());
        for (saved, expected) in [
            ("scenery", Backdrop::Panorama),
            ("world", Backdrop::Panorama),
            ("picture", Backdrop::Picture),
            ("custom", Backdrop::Custom),
            ("solid", Backdrop::Solid),
            ("static", Backdrop::Static),
        ] {
            let tmp = tempfile::tempdir().unwrap();
            let dirs = DataDirs::new(tmp.path());
            save_json(
                &dirs.settings_file(),
                &serde_json::json!({
                    "backdrop": saved,
                    "quiet_updates_migrated": true,
                    "restart_hidden_for_updates": false
                }),
            )
            .unwrap();

            let mut settings = Settings::load(&dirs).unwrap();
            assert_eq!(settings.backdrop, expected);
            assert!(!settings.restart_hidden_for_updates);
            let persisted: Settings = load_json(&dirs.settings_file()).unwrap().unwrap();
            assert!(persisted.panorama_backdrop_migrated);
            assert_eq!(persisted.backdrop, expected);

            settings.backdrop = Backdrop::Scenery;
            settings.save(&dirs).unwrap();
            assert_eq!(Settings::load(&dirs).unwrap().backdrop, Backdrop::Scenery);
        }
    }

    #[test]
    fn theme_serializes_lowercase() {
        let s: Settings = serde_json::from_str(r#"{"theme": "light"}"#).unwrap();
        assert_eq!(s.theme, ThemeMode::Light);
        assert_eq!(Settings::default().theme, ThemeMode::Default);
    }

    #[test]
    fn missing_fields_use_defaults() {
        let s: Settings = serde_json::from_str(r#"{"max_memory_mb": 6144}"#).unwrap();
        assert_eq!(s.max_memory_mb, 6144);
        assert_eq!(s.window_width, DEFAULT_WIDTH);
        assert!(
            !s.discord_show_server,
            "showing the server on Discord stays off until chosen"
        );
    }

    #[test]
    fn preview_rotation_lock_defaults_off_and_persists() {
        assert!(!Settings::default().lock_preview_rotation);
        let old: Settings = serde_json::from_str(r#"{"max_memory_mb": 6144}"#).unwrap();
        assert!(!old.lock_preview_rotation);
        let dir = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(dir.path());
        let s = Settings {
            lock_preview_rotation: true,
            ..Settings::default()
        };
        s.save(&dirs).unwrap();
        assert!(Settings::load(&dirs).unwrap().lock_preview_rotation);
    }

    #[test]
    fn save_then_load() {
        let dir = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(dir.path());
        let s = Settings {
            fullscreen: true,
            ..Settings::default()
        };
        s.save(&dirs).unwrap();
        assert_eq!(Settings::load(&dirs).unwrap(), s);
    }

    #[test]
    fn version_view_missing_field_loads_as_all() {
        let old: Settings = serde_json::from_str(r#"{"max_memory_mb": 6144}"#).unwrap();
        assert_eq!(old.version_view, VersionView::All);
        assert_eq!(Settings::default().version_view, VersionView::All);
        let dir = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(dir.path());
        save_json(&dirs.settings_file(), &serde_json::json!({"theme": "dark"})).unwrap();
        assert_eq!(
            Settings::load(&dirs).unwrap().version_view,
            VersionView::All
        );
    }

    #[test]
    fn version_view_favorites_and_installed_save_then_load() {
        let dir = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(dir.path());
        for view in [VersionView::Favorites, VersionView::Installed] {
            let s = Settings {
                version_view: view,
                ..Settings::default()
            };
            s.save(&dirs).unwrap();
            assert_eq!(Settings::load(&dirs).unwrap().version_view, view);
        }
        let persisted: serde_json::Value = load_json(&dirs.settings_file()).unwrap().unwrap();
        assert_eq!(persisted["version_view"], "installed");
    }

    #[test]
    fn version_view_empty_saved_tab_opens_as_all_for_session() {
        assert_eq!(
            VersionView::Favorites.for_session(false, true),
            VersionView::All
        );
        assert_eq!(
            VersionView::Installed.for_session(true, false),
            VersionView::All
        );
        assert_eq!(
            VersionView::Favorites.for_session(true, false),
            VersionView::Favorites
        );
        assert_eq!(
            VersionView::Installed.for_session(false, true),
            VersionView::Installed
        );
        assert_eq!(VersionView::All.for_session(false, false), VersionView::All);
    }

    #[test]
    fn empty_tab_fallback_does_not_overwrite_saved_choice() {
        let dir = tempfile::tempdir().unwrap();
        let dirs = DataDirs::new(dir.path());
        let saved = Settings {
            version_view: VersionView::Favorites,
            ..Settings::default()
        };
        saved.save(&dirs).unwrap();
        // Startup with no favorites: the session shows All, but the saved settings stay put.
        let loaded = Settings::load(&dirs).unwrap();
        assert_eq!(
            loaded.version_view.for_session(false, true),
            VersionView::All
        );
        loaded.save(&dirs).unwrap();
        assert_eq!(
            Settings::load(&dirs).unwrap().version_view,
            VersionView::Favorites
        );
    }

    #[test]
    fn hidden_servers_matches_exact_port_and_subdomains() {
        let mut s = Settings::default();
        assert!(s.add_hidden_server("TempleSMP.FlashHosting.net:25565"));
        assert!(!s.add_hidden_server("templesmp.flashhosting.net"));
        assert!(s.is_server_hidden("templesmp.flashhosting.net"));
        assert!(s.is_server_hidden("TEMPLESMP.FLASHHOSTING.NET:25565"));
        assert!(!s.is_server_hidden("other.flashhosting.net"));

        assert!(s.add_hidden_server("private.gg"));
        assert!(s.is_server_hidden("smp.private.gg:25565"));
        assert!(!s.is_server_hidden("notprivate.gg"));

        assert!(s.remove_hidden_server("templesmp.flashhosting.net"));
        assert!(!s.is_server_hidden("templesmp.flashhosting.net"));
    }
}
