//! Arctic Launcher on Android. The app's UI is Kotlin; everything a launch needs (accounts,
//! Mojang's version files, Fabric, the Arctic Client, performance mods) is arctic-core, the
//! same code as the desktop launcher. This crate adds the Android runtime's launch file and
//! the JNI calls the app makes.

pub mod launch_file;

mod jni_api;
mod tls;

pub use launch_file::{Runtime, launch_file};

use std::path::PathBuf;

use arctic_core::ProgressInfo;
use arctic_core::auth::Account;
use arctic_core::launch::{self, LaunchRequest};
use arctic_core::settings::Settings;
use arctic_core::storage::DataDirs;
use arctic_core::versions::VersionManifest;

/// A prepared game: what the `:game` process needs.
#[derive(Debug, Clone)]
pub struct Prepared {
    pub launch_file: PathBuf,
    pub log_file: PathBuf,
    pub game_dir: PathBuf,
}

/// Installs and prepares `version` on the built-in Arctic instance (Fabric, the Arctic Client
/// and performance mods, picked by arctic-core as on desktop) and writes the launch file.
pub fn prepare(
    dirs: &DataDirs,
    version: &str,
    account: &Account,
    runtime: &Runtime,
    progress: &(dyn Fn(ProgressInfo) + Sync),
) -> Result<Prepared, String> {
    dirs.ensure().map_err(|e| e.to_string())?;
    let manifest = VersionManifest::fetch(dirs).map_err(|e| e.to_string())?;
    let id = if version == "latest" {
        manifest.latest.release.clone()
    } else {
        version.to_owned()
    };
    let entry = manifest.find(&id).ok_or(format!("unknown version {id}"))?;
    let instance = arctic_core::instances::load_default(dirs).map_err(|e| e.to_string())?;
    let mut settings = Settings::load(dirs).unwrap_or_default();
    // arctic-core takes the runtime's `bin/java` as the player's own Java; nothing runs it.
    settings.java_override = Some(runtime.java_home.join("bin").join("java"));
    let plan = launch::prepare(
        &LaunchRequest {
            dirs,
            version: entry,
            instance: &instance,
            account,
            settings: &settings,
            bridge: None,
            copy: 0,
            quick_play: None,
        },
        progress,
    )
    .map_err(|e| e.to_string())?;
    let dir = plan
        .log_file
        .parent()
        .map(PathBuf::from)
        .unwrap_or_else(|| plan.game_dir.clone());
    std::fs::create_dir_all(&runtime.tmp_dir).map_err(|e| e.to_string())?;
    // The game runs with this as its working directory (see the launch file's `--cwd`).
    for sub in ["config", "logs"] {
        let d = plan.game_dir.join(sub);
        std::fs::create_dir_all(&d).map_err(|e| format!("{}: {e}", d.display()))?;
    }
    let launch_file = launch_file::write(&plan.args, runtime, &dir)?;
    Ok(Prepared {
        launch_file,
        log_file: plan.log_file.clone(),
        game_dir: plan.game_dir.clone(),
    })
}
