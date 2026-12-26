//! Iris for shader packs the player already has: a launch finds packs in `shaderpacks/` and
//! no shader loader, and adds the loader (Iris, or Oculus on Forge) so the packs work without
//! the player flipping a switch first. The same table says where shaders can run at all.

use std::path::Path;

use crate::instances::Instance;
use crate::loaders::{LoaderKind, util::compare_versions};

/// The oldest Minecraft version Iris is built for (Iris 1.4 for 1.16.5, Fabric). Older versions,
/// 1.8.9 included, have none: shader packs there can't run, whatever is installed. Checked
/// against Modrinth's builds (none are tagged for 1.8.9 or 1.12.2).
pub const OLDEST_IRIS: &str = "1.16.5";

/// Whether an Iris build exists for `game_version` (Oculus on Forge, which stops at 1.20.1:
/// there the install itself finds out). A table, not a network question, so the launcher
/// and the game's own hints agree offline too.
pub fn iris_available(game_version: &str) -> bool {
    compare_versions(game_version, OLDEST_IRIS).is_ge()
}

/// Whether `game_dir/shaderpacks` holds a shader pack: a zip, or a folder with `shaders/` in it.
pub fn has_shader_packs(game_dir: &Path) -> bool {
    let Ok(entries) = std::fs::read_dir(game_dir.join("shaderpacks")) else {
        return false;
    };
    entries.flatten().any(|e| {
        let path = e.path();
        if path.is_dir() {
            path.join("shaders").is_dir()
        } else {
            path.extension()
                .is_some_and(|x| x.eq_ignore_ascii_case("zip"))
        }
    })
}

/// A shader loader jar (Iris or Oculus) is in `mods/`, whoever put it there.
pub fn shader_loader_installed(game_dir: &Path) -> bool {
    std::fs::read_dir(game_dir.join("mods"))
        .into_iter()
        .flatten()
        .flatten()
        .any(|e| {
            let name = e.file_name().to_string_lossy().to_ascii_lowercase();
            is_shader_loader_jar(&name)
        })
}

/// A lower-cased jar file name that is Iris or Oculus: the mod name first, then a version
/// separator (`iris-fabric-1.8.jar`, `iris_1.7.jar`, `oculus-mc1.20.1-1.7.0.jar`), so
/// `osiris.jar` or `irishtweaks.jar` don't count.
fn is_shader_loader_jar(name: &str) -> bool {
    let Some(stem) = name.strip_suffix(".jar") else {
        return false;
    };
    ["iris", "oculus"].iter().any(|id| {
        stem.strip_prefix(id)
            .is_some_and(|rest| rest.is_empty() || rest.starts_with(['-', '_', '.', '+', ' ']))
    })
}

/// The mod ids of which one has to be an enabled jar in `mods/` for the shader loader to start:
/// Iris on NeoForge needs Sodium; Oculus on Forge needs Embeddium (Rubidium for old builds).
pub fn required_renderer(kind: LoaderKind) -> &'static [&'static str] {
    match kind {
        LoaderKind::NeoForge => &["sodium"],
        _ => &["embeddium", "rubidium"],
    }
}

/// After the launcher added the shader loader on Forge/NeoForge: make sure what it needs is
/// really there (crash #1241: Iris went in without Sodium and the game died at start).
/// `installed` is what the install returned. If the renderer is missing, the shader loader jars
/// it just added are moved to the instance's backup folder and the reason is returned; the
/// caller must not remember the switch as done then.
pub fn settle_after_install(
    kind: LoaderKind,
    game_dir: &Path,
    instance_dir: &Path,
    installed: &[crate::mods::InstalledMod],
) -> Result<(), String> {
    let mods_dir = game_dir.join("mods");
    let needs = required_renderer(kind);
    if super::needs::any_provided(&mods_dir, needs) {
        return Ok(());
    }
    let added: Vec<String> = installed
        .iter()
        .filter(|m| is_shader_loader_jar(&m.file_name.to_ascii_lowercase()))
        .map(|m| m.file_name.clone())
        .collect();
    let removed = super::duplicates::remove_named(
        &mods_dir,
        &super::duplicates::backup_root(instance_dir),
        &added,
    );
    if let Err(e) = removed.forget_in(&super::index_path(instance_dir), &mods_dir) {
        log::warn!("mod index after taking the shader loader out: {e}");
    }
    Err(format!("{} missing or incompatible", needs[0]))
}

/// Marker in the instance's folder: the launch already switched shaders on once for this
/// instance. A player who later turns shaders off (`arctic instances … --shaders off`) with
/// packs still in the folder isn't overruled at every start.
const AUTO_MARKER: &str = "iris-auto.done";

pub fn auto_enable_done(instance_dir: &Path) -> bool {
    instance_dir.join(AUTO_MARKER).exists()
}

pub fn mark_auto_enable_done(instance_dir: &Path) {
    if let Err(e) = std::fs::write(instance_dir.join(AUTO_MARKER), b"") {
        log::warn!("can't remember that shaders were switched on: {e}");
    }
}

/// [`wanted`] for the Fabric-like paths, where "add Iris" means "switch the instance's shaders
/// on" (the Performance sync does the rest).
pub fn wanted_by_switch(instance: &Instance, game_version: &str, game_dir: &Path) -> bool {
    !matches!(
        instance.loader.kind(),
        Some(LoaderKind::Forge | LoaderKind::NeoForge)
    ) && wanted(instance, game_version, game_dir)
}

/// Whether a launch of `instance` on `game_version` should add the shader loader for the
/// packs in `game_dir`.
///
/// Not for plain Vanilla (it stays vanilla), nor for the Arctic instance or a Vanilla one that
/// would run without Fabric ("pure vanilla": no Arctic Client for the version, Performance
/// off), nor where Iris has no build, nor when the loader is there. For Fabric-like loaders
/// the answer is "switch the instance's shaders on" (the Performance sync installs Iris with
/// the Sodium it needs); Forge and NeoForge get the loader installed straight away.
pub fn wanted(instance: &Instance, game_version: &str, game_dir: &Path) -> bool {
    if instance.is_plain_vanilla() || !iris_available(game_version) {
        return false;
    }
    match instance.loader.kind() {
        None => {
            !instance.shaders
                && crate::launch::fabric_refresh::vanilla_uses_fabric(instance, game_version)
                && has_shader_packs(game_dir)
                && !shader_loader_installed(game_dir)
        }
        Some(LoaderKind::Fabric | LoaderKind::Quilt) => {
            !instance.shaders && has_shader_packs(game_dir) && !shader_loader_installed(game_dir)
        }
        Some(LoaderKind::Forge | LoaderKind::NeoForge) => {
            has_shader_packs(game_dir) && !shader_loader_installed(game_dir)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tracked(file: &str) -> crate::mods::InstalledMod {
        crate::mods::InstalledMod {
            project_id: "iris".into(),
            version_id: "v".into(),
            title: "Iris".into(),
            version_number: "1".into(),
            file_name: file.into(),
            icon_url: None,
            dependency: false,
        }
    }

    fn mods_toml_jar(path: &Path, id: &str) {
        use std::io::Write;
        let mut zip = zip::ZipWriter::new(std::fs::File::create(path).unwrap());
        zip.start_file(
            "META-INF/neoforge.mods.toml",
            zip::write::SimpleFileOptions::default(),
        )
        .unwrap();
        write!(zip, "[[mods]]\nmodId = \"{id}\"\n").unwrap();
        zip.finish().unwrap();
    }

    /// Crash #1241: Iris in, Sodium not. The jar the launcher added goes to the backup folder and
    /// the switch isn't remembered as done.
    #[test]
    fn iris_without_sodium_is_taken_out_again_and_not_marked_done() {
        let instance = tempfile::tempdir().unwrap();
        let mods = instance.path().join("mods");
        std::fs::create_dir_all(&mods).unwrap();
        mods_toml_jar(&mods.join("iris-neoforge-1.8.14.jar"), "iris");
        mods_toml_jar(&mods.join("create.jar"), "create");
        let why = settle_after_install(
            LoaderKind::NeoForge,
            instance.path(),
            instance.path(),
            &[tracked("iris-neoforge-1.8.14.jar")],
        )
        .unwrap_err();
        assert_eq!(why, "sodium missing or incompatible");
        assert!(!mods.join("iris-neoforge-1.8.14.jar").exists());
        assert!(mods.join("create.jar").exists());
        assert!(!shader_loader_installed(instance.path()));
        assert!(!auto_enable_done(instance.path()));
        let backed_up = crate::mods::duplicates::backup_root(instance.path());
        assert!(backed_up.is_dir());
    }

    #[test]
    fn iris_with_an_enabled_sodium_stays_and_a_disabled_one_does_not_count() {
        let instance = tempfile::tempdir().unwrap();
        let mods = instance.path().join("mods");
        std::fs::create_dir_all(&mods).unwrap();
        mods_toml_jar(&mods.join("iris-neoforge-1.8.14.jar"), "iris");
        mods_toml_jar(&mods.join("sodium.jar.disabled"), "sodium");
        let installed = [tracked("iris-neoforge-1.8.14.jar")];
        assert!(
            settle_after_install(
                LoaderKind::NeoForge,
                instance.path(),
                instance.path(),
                &installed
            )
            .is_err()
        );
        mods_toml_jar(&mods.join("iris-neoforge-1.8.14.jar"), "iris");
        mods_toml_jar(&mods.join("renderer.jar"), "sodium");
        assert!(
            settle_after_install(
                LoaderKind::NeoForge,
                instance.path(),
                instance.path(),
                &installed
            )
            .is_ok()
        );
        assert!(mods.join("iris-neoforge-1.8.14.jar").exists());
    }

    fn game_with_pack(kind: &str) -> tempfile::TempDir {
        let game = tempfile::tempdir().unwrap();
        let packs = game.path().join("shaderpacks");
        std::fs::create_dir_all(&packs).unwrap();
        match kind {
            "zip" => std::fs::write(packs.join("Complementary.ZIP"), b"z").unwrap(),
            "folder" => std::fs::create_dir_all(packs.join("Pack/shaders")).unwrap(),
            "junk" => {
                std::fs::create_dir_all(packs.join("NotAPack")).unwrap();
                std::fs::write(packs.join("readme.txt"), b"t").unwrap();
            }
            _ => {}
        }
        game
    }

    fn fabric() -> Instance {
        let mut i = Instance::arctic_default();
        i.builtin = false;
        i.loader = crate::instances::Loader::Fabric {
            version: "0.20.1".into(),
        };
        i.performance = false;
        i.shaders = false;
        i
    }

    #[test]
    fn only_real_iris_and_oculus_jars_count_as_loaders() {
        for yes in [
            "iris-fabric-1.8.0+mc1.21.jar",
            "Iris_1.7.jar",
            "oculus-mc1.20.1-1.7.0.jar",
            "iris.jar",
        ] {
            assert!(is_shader_loader_jar(&yes.to_ascii_lowercase()), "{yes}");
        }
        for no in [
            "osiris.jar",
            "irishtweaks.jar",
            "irisfoo-1.jar",
            "iris-1.jar.disabled",
            "oculusx.jar",
        ] {
            assert!(!is_shader_loader_jar(no), "{no}");
        }
        let game = tempfile::tempdir().unwrap();
        let mods = game.path().join("mods");
        std::fs::create_dir_all(&mods).unwrap();
        std::fs::write(mods.join("irishtweaks.jar"), b"j").unwrap();
        assert!(!shader_loader_installed(game.path()));
        std::fs::write(mods.join("iris-fabric-1.8.0.jar"), b"j").unwrap();
        assert!(shader_loader_installed(game.path()));
    }

    #[test]
    fn shader_packs_are_zips_or_folders_with_shaders() {
        assert!(has_shader_packs(game_with_pack("zip").path()));
        assert!(has_shader_packs(game_with_pack("folder").path()));
        assert!(!has_shader_packs(game_with_pack("junk").path()));
        assert!(!has_shader_packs(game_with_pack("none").path()));
        assert!(!has_shader_packs(tempfile::tempdir().unwrap().path()));
    }

    #[test]
    fn iris_exists_from_1_16_5_and_not_on_1_8_9() {
        assert!(!iris_available("1.8.9"));
        assert!(!iris_available("1.12.2"));
        assert!(!iris_available("1.16.4"));
        assert!(iris_available("1.16.5"));
        assert!(iris_available("1.21.11"));
        assert!(iris_available("26.2"));
        assert!(iris_available("26.4"));
    }

    #[test]
    fn the_arctic_instance_gets_iris_for_its_packs() {
        let game = game_with_pack("zip");
        let arctic = Instance::arctic_default();
        assert!(wanted(&arctic, "26.2", game.path()));
        // Already on: nothing to switch.
        let mut on = arctic.clone();
        on.shaders = true;
        assert!(!wanted(&on, "26.2", game.path()));
        // No packs, or nothing to run them on.
        assert!(!wanted(&arctic, "26.2", game_with_pack("none").path()));
        assert!(!wanted(&arctic, "1.8.9", game.path()));
    }

    #[test]
    fn a_fabric_instance_gets_iris_but_not_when_there_is_no_build() {
        let game = game_with_pack("folder");
        assert!(wanted(&fabric(), "1.21.1", game.path()));
        assert!(!wanted(&fabric(), "1.8.9", game.path()));
        assert!(!wanted(&fabric(), "1.12.2", game.path()));
    }

    #[test]
    fn a_player_installed_iris_is_not_overruled_by_the_switch() {
        let game = game_with_pack("zip");
        let arctic = Instance::arctic_default();
        let fab = fabric();
        // Iris missing: the switch goes on (Arctic instance and Fabric).
        assert!(wanted(&arctic, "26.2", game.path()));
        assert!(wanted(&fab, "1.21.1", game.path()));
        let mods = game.path().join("mods");
        std::fs::create_dir_all(&mods).unwrap();
        std::fs::write(mods.join("iris-fabric-1.8.0.jar"), b"j").unwrap();
        // Player's own Iris with shaders=false: left alone.
        assert!(!wanted(&arctic, "26.2", game.path()));
        assert!(!wanted(&fab, "1.21.1", game.path()));
        assert!(!wanted_by_switch(&fab, "1.21.1", game.path()));
    }

    #[test]
    fn plain_vanilla_stays_vanilla() {
        let game = game_with_pack("zip");
        let mut vanilla = Instance::arctic_default();
        vanilla.builtin = false;
        vanilla.arctic_mod = false;
        assert!(vanilla.is_plain_vanilla());
        assert!(!wanted(&vanilla, "26.2", game.path()));
    }

    #[test]
    fn pure_vanilla_stays_without_fabric() {
        // The built-in instance on a version the Arctic Client has no build for, with
        // Performance off: it runs without Fabric, and packs don't start Fabric up.
        let game = game_with_pack("zip");
        let version = "99.9";
        assert!(!crate::arctic_mod::supports(version));
        let mut pure = Instance::arctic_default();
        pure.performance = false;
        assert!(!wanted(&pure, version, game.path()));
        // With Performance on it does run on Fabric, so Iris comes.
        pure.performance = true;
        assert!(wanted(&pure, version, game.path()));
    }

    #[test]
    fn forge_gets_oculus_unless_a_loader_is_there() {
        let game = game_with_pack("zip");
        let mut forge = fabric();
        forge.loader = crate::instances::Loader::Forge {
            version: "47.2.0".into(),
        };
        assert!(wanted(&forge, "1.20.1", game.path()));
        assert!(!wanted(&forge, "1.8.9", game.path()));
        let mods = game.path().join("mods");
        std::fs::create_dir_all(&mods).unwrap();
        std::fs::write(mods.join("oculus-mc1.20.1-1.7.0.jar"), b"j").unwrap();
        assert!(!wanted(&forge, "1.20.1", game.path()));
    }
}
