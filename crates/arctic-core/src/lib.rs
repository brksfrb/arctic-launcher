//! Arctic Launcher core library.
//!
//! Everything that is not UI lives here so it can be unit-tested and reused
//! (e.g. by a future CLI or Linux build). The egui app in `arctic-app` only
//! drives these APIs from background threads.

pub mod arctic_account;
pub mod arctic_mod;
pub mod auth;
pub mod bedrock;
pub mod bridge;
pub mod cosmetic_models;
pub mod cosmetics;
pub mod crash;
mod crash_class_version;
pub mod crash_conflicts;
pub mod crash_fix;
pub mod crash_suspect;
pub mod curseforge;
pub mod device;
pub mod error;
pub mod ffmpeg;
pub mod friends;
pub mod game_defaults;
mod game_defaults_keys;
mod game_defaults_options;
pub mod gpu_preference;
pub mod instances;
pub mod java;
pub mod jvm_stall;
pub mod launch;
pub mod loaders;
pub mod migrate;
pub mod mods;
mod native_crash;
pub mod net;
pub mod offline_keys;
pub mod panoramas;
pub mod playtime;
pub mod profiles;
pub mod proxy;
pub mod replays;
pub mod screenshots;
pub mod secret;
pub mod self_host;
pub mod servers;
pub mod settings;
pub mod shared;
pub mod sharing;
pub mod skins;
pub mod stability;
pub mod storage;
pub mod system;
pub mod update;
pub mod versions;
pub mod voice;
pub mod waypoints;
pub mod worlds;

pub use error::{Error, Result};

/// Human-readable product name.
pub const APP_NAME: &str = "Arctic Launcher";
/// Crate version, used for update checks and `${launcher_version}`. Internal test builds
/// (tools/publish-internal.sh) set `ARCTIC_INTERNAL_VERSION` at build time (`X.Y.Z-int.N`);
/// every other build, releases included, uses the version in Cargo.toml.
pub const APP_VERSION: &str = match option_env!("ARCTIC_INTERNAL_VERSION") {
    Some(version) => version,
    None => env!("CARGO_PKG_VERSION"),
};
/// Brand passed to the game as `${launcher_name}`.
pub const LAUNCHER_BRAND: &str = "arctic-launcher";

/// Snapshot of a long-running operation for progress UIs. `total == 0`
/// means "indeterminate".
#[derive(Debug, Clone, Copy, Default)]
pub struct ProgressInfo<'a> {
    pub stage: &'a str,
    /// Files (or steps) completed / total.
    pub done: u64,
    pub total: u64,
    /// Bytes downloaded / expected (0 when unknown).
    pub bytes_done: u64,
    pub bytes_total: u64,
}

impl<'a> ProgressInfo<'a> {
    /// A step without measurable progress (e.g. "Refreshing login").
    pub fn stage(stage: &'a str) -> Self {
        Self {
            stage,
            ..Self::default()
        }
    }
}

/// Progress callback shared by long-running operations. Called from worker
/// threads, at most ~20 times per second per operation.
pub type Progress<'a> = &'a (dyn Fn(ProgressInfo<'_>) + Sync);
