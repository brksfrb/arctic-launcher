//! Arctic Launcher on Android. The app's UI is Kotlin; everything a launch needs (accounts,
//! Mojang's version files, Fabric, the Arctic Client, performance mods) is arctic-core, the
//! same code as the desktop launcher. This crate adds the Android runtime's launch file and
//! the JNI calls the app makes.

pub mod api;
pub mod launch_file;

mod jni_api;
mod logger;
mod tls;

pub use launch_file::{Runtime, launch_file};

use std::path::{Path, PathBuf};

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
    /// The Minecraft version that will start.
    pub version: String,
    /// The instance's id.
    pub instance: String,
}

/// What to prepare. Everything left out follows the Play screen, as on desktop.
#[derive(Debug, Clone, Default)]
pub struct PrepareOptions {
    /// Instance id or name; `None`: the built-in Arctic instance.
    pub instance: Option<String>,
    /// For the Arctic instance (others have their own version): a version id or `latest`;
    /// `None`: the one last picked, else the newest release.
    pub version: Option<String>,
    /// The most heap this device should give the game (MiB). A phone has no swap: a desktop
    /// sized heap gets the game killed by Android's low-memory killer.
    pub max_memory_mb: Option<u32>,
    /// Join this server straight after starting (an address as typed in the game).
    pub server: Option<String>,
}

/// The Minecraft releases this Android build can start: 1.8 to 1.12.2 (LWJGL 2, through our
/// own layer), 1.14 to 1.21.x (LWJGL 3.2.2 to 3.3.3), 26.1 to 26.2 (LWJGL 3.4.1) and 26.3
/// (LWJGL 3.4.3, whose window is SDL3 instead of GLFW: upstream SDL with our video driver,
/// android/sdl). 1.13 uses LWJGL 3.1/3.2.1, which this build has no natives of. [`prepare`]
/// also checks the game's real libraries.
pub fn version_supported(id: &str) -> bool {
    let mut parts = id.split('.').map(|p| p.parse::<u32>().ok());
    match (parts.next().flatten(), parts.next().flatten()) {
        (Some(26), Some(1..=3)) => true,
        (Some(1), Some(minor)) => (8..=12).contains(&minor) || (14..=21).contains(&minor),
        _ => false,
    }
}

/// [`version_supported`] in words, for "this version can't run here" messages.
pub const SUPPORTED_VERSIONS: &str = "1.8 to 1.12, 1.14 to 1.21 and 26.1 to 26.3";

/// The LWJGL version of an older runtime's single set of natives, right in `natives/`.
pub const NATIVES_LWJGL: &str = "3.4.1";

/// The folder of LWJGL natives (`liblwjgl*.so`) built from `version`, if this runtime has it.
/// LWJGL refuses, or crashes in, natives of another version than its Java jars, so each
/// version Minecraft uses gets its own set: `natives/lwjgl-<version>/`.
pub fn lwjgl_natives(natives: &Path, version: &str) -> Option<PathBuf> {
    let dir = natives.join(format!("lwjgl-{version}"));
    if dir.join("liblwjgl.so").is_file() {
        return Some(dir);
    }
    (version == NATIVES_LWJGL && natives.join("liblwjgl.so").is_file()).then(|| natives.into())
}

/// The LWJGL versions this runtime has natives of, oldest first.
pub fn lwjgl_versions(natives: &Path) -> Vec<String> {
    let mut found: Vec<String> = std::fs::read_dir(natives)
        .into_iter()
        .flatten()
        .flatten()
        .filter_map(|e| {
            let name = e.file_name().into_string().ok()?;
            let version = name.strip_prefix("lwjgl-")?.to_owned();
            e.path().join("liblwjgl.so").is_file().then_some(version)
        })
        .collect();
    if natives.join("liblwjgl.so").is_file() && !found.iter().any(|v| v == NATIVES_LWJGL) {
        found.push(NATIVES_LWJGL.into());
    }
    found.sort();
    found
}

/// Where a runtime keeps our LWJGL 2 layer, inside `natives/`: [`LWJGL2_JAR`] (our window,
/// context and system classes, ahead of LWJGL 2's jar on the classpath), `liblwjgl.so` (their
/// natives and those of LWJGL 2's own OpenGL and OpenAL classes) and our `libopenal.so`.
pub const LWJGL2_DIR: &str = "lwjgl-2";
pub const LWJGL2_JAR: &str = "arctic-lwjgl2.jar";

/// True for a classpath with LWJGL 2 (`…/org/lwjgl/lwjgl/lwjgl/2.9.4-nightly-20150209/…`):
/// Minecraft 1.12.2 and older.
pub fn uses_lwjgl2(classpath: &str) -> bool {
    classpath.contains("org/lwjgl/lwjgl/lwjgl/")
}

/// Our SDL3 build's file name, in the folder of the LWJGL natives it belongs to.
pub const SDL_LIBRARY: &str = "libSDL3.so";

/// True for a classpath with LWJGL's SDL bindings (`…/org/lwjgl/lwjgl-sdl/3.4.3/…`): Minecraft
/// 26.3 and newer, which have no GLFW.
pub fn uses_sdl(classpath: &str) -> bool {
    classpath.contains("org/lwjgl/lwjgl-sdl/")
}

/// The LWJGL version of the jars on a classpath (`…/org/lwjgl/lwjgl/3.4.1/lwjgl-3.4.1.jar`).
pub fn lwjgl_version(classpath: &str) -> Option<&str> {
    let rest = &classpath[classpath.find("org/lwjgl/lwjgl/")? + "org/lwjgl/lwjgl/".len()..];
    rest.split(['/', ':']).next().filter(|v| !v.is_empty())
}

/// Installs and prepares an instance (Fabric, the Arctic Client and performance mods are
/// picked by arctic-core as on desktop) and writes the launch file.
pub fn prepare(
    dirs: &DataDirs,
    options: &PrepareOptions,
    account: &Account,
    runtime: &Runtime,
    progress: &(dyn Fn(ProgressInfo) + Sync),
) -> Result<Prepared, String> {
    dirs.ensure().map_err(|e| e.to_string())?;
    let mut instance = match &options.instance {
        Some(id) => arctic_core::instances::find(dirs, id),
        None => arctic_core::instances::load_default(dirs),
    }
    .map_err(|e| e.to_string())?;
    let mut settings = Settings::load(dirs).unwrap_or_default();
    let manifest = VersionManifest::fetch(dirs).map_err(|e| e.to_string())?;
    let wanted = instance
        .version
        .clone()
        .or_else(|| options.version.clone())
        .or_else(|| settings.last_version.clone())
        .unwrap_or_else(|| "latest".into());
    // "latest": the newest release this build can start, not Mojang's newest.
    let id = if wanted == "latest" {
        manifest
            .releases()
            .map(|v| v.id.clone())
            .find(|id| version_supported(id))
            .unwrap_or_else(|| manifest.latest.release.clone())
    } else {
        wanted
    };
    let entry = manifest.find(&id).ok_or(format!("unknown version {id}"))?;
    // arctic-core takes the runtime's `bin/java` as the player's own Java; nothing runs it.
    settings.java_override = Some(runtime.java_home.join("bin").join("java"));
    instance.java_path = None;
    if let Some(cap) = options.max_memory_mb {
        settings.max_memory_mb = settings.max_memory_mb.min(cap);
        settings.min_memory_mb = settings.min_memory_mb.min(settings.max_memory_mb);
        instance.max_memory_mb = instance.max_memory_mb.map(|m| m.min(cap));
    }
    let plan = launch::prepare(
        &LaunchRequest {
            dirs,
            version: entry,
            instance: &instance,
            account,
            settings: &settings,
            bridge: None,
            copy: 0,
            quick_play: options
                .server
                .as_ref()
                .map(|address| launch::QuickPlay::Server(address.clone())),
        },
        progress,
    )
    .map_err(|e| e.to_string())?;
    let classpath = plan
        .args
        .iter()
        .position(|a| a == "-cp" || a == "-classpath")
        .and_then(|i| plan.args.get(i + 1));
    let mut runtime = runtime.clone();
    if classpath.is_some_and(|cp| uses_lwjgl2(cp)) {
        // 1.12.2 and older: LWJGL 2, whose window, input and natives are ours (android/lwjgl2).
        let dir = runtime.natives.join(LWJGL2_DIR);
        if !dir.join(LWJGL2_JAR).is_file() {
            return Err(format!(
                "Minecraft {id} uses LWJGL 2, which this Android build doesn't have.                  Minecraft {SUPPORTED_VERSIONS} work."
            ));
        }
        runtime.lwjgl = Some(dir.clone());
        runtime.lwjgl2 = Some(dir);
    } else if let Some(found) = classpath.and_then(|cp| lwjgl_version(cp)) {
        match lwjgl_natives(&runtime.natives, found) {
            Some(dir) => runtime.lwjgl = Some(dir),
            None => {
                return Err(format!(
                    "Minecraft {id} uses LWJGL {found}, and this Android build has natives of \
                     LWJGL {} only. A newer Arctic Launcher may support it.",
                    lwjgl_versions(&runtime.natives).join(", ")
                ));
            }
        }
    }
    // 26.3 and later open their window with SDL3: our build of it sits with the natives of
    // the LWJGL version that binds it.
    if classpath.is_some_and(|cp| uses_sdl(cp)) {
        let sdl = runtime
            .lwjgl
            .as_ref()
            .map(|dir| dir.join(SDL_LIBRARY))
            .filter(|lib| lib.is_file());
        if sdl.is_none() {
            return Err(format!(
                "Minecraft {id} opens its window with SDL3, which this Android build doesn't \
                 have for it. Minecraft {SUPPORTED_VERSIONS} work."
            ));
        }
        runtime.sdl = sdl;
    }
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
    let launch_file = launch_file::write(&plan.args, &runtime, &dir)?;
    Ok(Prepared {
        launch_file,
        log_file: plan.log_file.clone(),
        game_dir: plan.game_dir.clone(),
        version: id,
        instance: instance.id.clone(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn finds_the_lwjgl_version_on_a_classpath() {
        let cp = "/d/libraries/org/ow2/asm/asm/9.10.1/asm-9.10.1.jar:\
                  /d/libraries/org/lwjgl/lwjgl/3.4.1/lwjgl-3.4.1.jar:\
                  /d/libraries/org/lwjgl/lwjgl-glfw/3.4.1/lwjgl-glfw-3.4.1.jar";
        assert_eq!(lwjgl_version(cp), Some("3.4.1"));
        let old = "/d/libraries/org/lwjgl/lwjgl-glfw/3.3.3/x.jar:/d/libraries/org/lwjgl/lwjgl/3.3.3/lwjgl-3.3.3.jar";
        assert_eq!(lwjgl_version(old), Some("3.3.3"));
        assert_eq!(lwjgl_version("/d/a.jar:/d/b.jar"), None);
        let two = "/d/libraries/org/lwjgl/lwjgl/lwjgl/2.9.4-nightly-20150209/lwjgl-2.9.4-nightly-20150209.jar";
        assert!(uses_lwjgl2(two));
        assert!(!uses_lwjgl2(cp));
        assert!(!uses_lwjgl2(old));
        assert!(!uses_sdl(cp));
        assert!(uses_sdl(
            "/d/libraries/org/lwjgl/lwjgl/3.4.3/lwjgl-3.4.3.jar:/d/libraries/org/lwjgl/lwjgl-sdl/3.4.3/lwjgl-sdl-3.4.3.jar"
        ));
    }

    #[test]
    fn picks_the_natives_of_the_games_lwjgl_version() {
        let tmp = tempfile::tempdir().unwrap();
        let natives = tmp.path();
        for v in ["3.4.1", "3.4.3"] {
            let dir = natives.join(format!("lwjgl-{v}"));
            std::fs::create_dir_all(&dir).unwrap();
            std::fs::write(dir.join("liblwjgl.so"), "").unwrap();
        }
        // A folder without the library doesn't count.
        std::fs::create_dir_all(natives.join("lwjgl-3.5.0")).unwrap();
        assert_eq!(
            lwjgl_natives(natives, "3.4.3"),
            Some(natives.join("lwjgl-3.4.3"))
        );
        assert_eq!(lwjgl_natives(natives, "3.5.0"), None);
        assert_eq!(lwjgl_natives(natives, "3.3.3"), None);
        assert_eq!(lwjgl_versions(natives), ["3.4.1", "3.4.3"]);

        // An older runtime: one set, 3.4.1, right in natives/.
        let old = tempfile::tempdir().unwrap();
        std::fs::write(old.path().join("liblwjgl.so"), "").unwrap();
        assert_eq!(
            lwjgl_natives(old.path(), "3.4.1"),
            Some(old.path().to_path_buf())
        );
        assert_eq!(lwjgl_natives(old.path(), "3.4.3"), None);
        assert_eq!(lwjgl_versions(old.path()), ["3.4.1"]);
    }
}
