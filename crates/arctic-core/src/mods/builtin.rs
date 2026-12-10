//! The built-in Arctic instance takes no mods of the player's: Arctic Client and the Performance
//! mods are all it runs. Mods that were already in its folder are kept (never deleted) but put
//! aside at launch as `*.jar.disabled`, which loaders ignore.

use std::path::Path;

use super::files;
use crate::Result;
use crate::error::IoContext;
use crate::instances::Instance;

/// Why a mod can't be added, for CLI and API errors (the app shows a localized note instead).
pub const BLOCKED: &str = "The built-in Arctic instance doesn't take mods. Make a Fabric instance with Arctic Client on to use your own.";

/// Refuses anything that would add a mod to `instance` when it is the built-in Arctic instance.
pub fn ensure_allows_user_mods(instance: &Instance) -> Result<()> {
    if instance.is_default() {
        Err(crate::Error::Other(BLOCKED.to_owned()))
    } else {
        Ok(())
    }
}

fn is_ours(base: &str, ours: &[String]) -> bool {
    base == crate::arctic_mod::FILE_NAME
        || base == super::polarium::FILE_NAME
        || base == super::slim_api::STUB
        || ours.iter().any(|f| f == base)
}

/// Performance mods and the Fabric API modules put in for the slimmed API: the launcher's own
/// jars by name. A start that took the modules for the player's would put them aside, and every
/// start after it would cut the API down again.
fn launcher_jars(game_dir: &Path) -> Vec<String> {
    let mut ours = super::performance::installed_files(game_dir);
    ours.extend(super::slim_api::generated_files(&game_dir.join("mods")));
    ours
}

/// Whether the jar `file_name` (with or without `.disabled`) is the launcher's own in `game_dir`:
/// the Arctic Client, Polarium, the slimmed API's stand-in and modules or a Performance mod.
pub fn is_launcher_file(game_dir: &Path, file_name: &str) -> bool {
    is_ours(files::base_name(file_name), &launcher_jars(game_dir))
}

/// What of `files` (a scan of `game_dir`'s `mods/`) is the player's: the launcher's own jars left out.
pub fn user_mods(game_dir: &Path, files: Vec<super::ModFile>) -> Vec<super::ModFile> {
    let ours = launcher_jars(game_dir);
    files
        .into_iter()
        .filter(|f| !is_ours(&f.file_name, &ours))
        .collect()
}

/// Puts aside every jar in `game_dir`'s `mods/` that isn't the launcher's own (renamed to
/// `*.jar.disabled`, nothing deleted). Returns the file names put aside by this call.
pub fn disable_user_mods(game_dir: &Path) -> Result<Vec<String>> {
    let mods_dir = game_dir.join("mods");
    let Ok(entries) = std::fs::read_dir(&mods_dir) else {
        return Ok(Vec::new());
    };
    let ours = launcher_jars(game_dir);
    let mut put_aside = Vec::new();
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().into_owned();
        if !name.ends_with(".jar") || is_ours(&name, &ours) || !entry.path().is_file() {
            continue;
        }
        // A `.disabled` copy may already sit there: the new one gets a free name beside it.
        let mut aside = mods_dir.join(format!("{name}.disabled"));
        let mut n = 1;
        while aside.exists() {
            n += 1;
            aside = mods_dir.join(format!("{name}.{n}.disabled"));
        }
        std::fs::rename(entry.path(), &aside).at(&aside)?;
        put_aside.push(name);
    }
    put_aside.sort();
    if !put_aside.is_empty() {
        log::info!(
            "Arctic instance: {} of the player's mods put aside (kept as .disabled): {}",
            put_aside.len(),
            put_aside.join(", ")
        );
    }
    Ok(put_aside)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn jar(dir: &Path, name: &str, body: &str) {
        std::fs::create_dir_all(dir).unwrap();
        std::fs::write(dir.join(name), body).unwrap();
    }

    #[test]
    fn only_the_builtin_instance_refuses_user_mods() {
        let arctic = Instance::arctic_default();
        assert!(ensure_allows_user_mods(&arctic).is_err());
        let mut plain = arctic.clone();
        plain.builtin = false;
        assert!(ensure_allows_user_mods(&plain).is_ok());
    }

    #[test]
    fn users_mods_are_put_aside_and_kept_and_the_launchers_stay() {
        let game = tempfile::tempdir().unwrap();
        let mods = game.path().join("mods");
        jar(&mods, crate::arctic_mod::FILE_NAME, "client");
        jar(&mods, super::super::polarium::FILE_NAME, "polarium");
        jar(&mods, "sodium-fabric.jar", "perf");
        jar(&mods, "player-mod.jar", "theirs");
        jar(&mods, "other.jar", "theirs too");
        jar(&mods, "already.jar.disabled", "off");
        jar(&mods, "notes.txt", "x");
        std::fs::write(
            game.path().join("arctic-performance.json"),
            r#"{"mods":[{"project_id":"AANobbMI","version_id":"v","title":"Sodium","version_number":"1","file_name":"sodium-fabric.jar"}]}"#,
        )
        .unwrap();

        let aside = disable_user_mods(game.path()).unwrap();
        assert_eq!(aside, ["other.jar", "player-mod.jar"]);
        for kept in [
            crate::arctic_mod::FILE_NAME,
            super::super::polarium::FILE_NAME,
            "sodium-fabric.jar",
            "notes.txt",
            "already.jar.disabled",
            "player-mod.jar.disabled",
            "other.jar.disabled",
        ] {
            assert!(mods.join(kept).is_file(), "{kept}");
        }
        assert_eq!(
            std::fs::read_to_string(mods.join("player-mod.jar.disabled")).unwrap(),
            "theirs"
        );
        assert!(!mods.join("player-mod.jar").exists());
        // Nothing left to put aside the second time.
        assert!(disable_user_mods(game.path()).unwrap().is_empty());
    }

    #[test]
    fn a_disabled_copy_with_the_same_name_is_not_overwritten() {
        let game = tempfile::tempdir().unwrap();
        let mods = game.path().join("mods");
        jar(&mods, "twice.jar", "new");
        jar(&mods, "twice.jar.disabled", "old");
        assert_eq!(disable_user_mods(game.path()).unwrap(), ["twice.jar"]);
        assert_eq!(
            std::fs::read_to_string(mods.join("twice.jar.disabled")).unwrap(),
            "old"
        );
        assert_eq!(
            std::fs::read_to_string(mods.join("twice.jar.2.disabled")).unwrap(),
            "new"
        );
        assert!(!mods.join("twice.jar").exists());
    }

    #[test]
    fn the_listing_leaves_out_the_launchers_own_jars() {
        let game = tempfile::tempdir().unwrap();
        let mods = game.path().join("mods");
        jar(&mods, crate::arctic_mod::FILE_NAME, "client");
        jar(&mods, "sodium-fabric.jar", "perf");
        jar(&mods, "player-mod.jar.disabled", "theirs");
        std::fs::write(
            game.path().join("arctic-performance.json"),
            r#"{"mods":[{"project_id":"AANobbMI","version_id":"v","title":"Sodium","version_number":"1","file_name":"sodium-fabric.jar"}]}"#,
        )
        .unwrap();
        let listed = super::super::list(&mods, &game.path().join("none.json")).unwrap();
        let names: Vec<_> = user_mods(game.path(), listed)
            .into_iter()
            .map(|f| f.file_name)
            .collect();
        assert_eq!(names, ["player-mod.jar"]);
    }

    #[test]
    fn the_slimmed_fabric_api_modules_stay() {
        let game = tempfile::tempdir().unwrap();
        let mods = game.path().join("mods");
        jar(&mods, super::super::slim_api::STUB, "stub");
        jar(&mods, "fabric-api-base-2.0.5.jar", "module");
        jar(&mods, "player-mod.jar", "theirs");
        std::fs::write(
            mods.join(".arctic-slim-api.json"),
            r#"{"original":"fabric-api-0.1.jar","added":["fabric-api-base-2.0.5.jar","fabric-api-stub.jar"],"signature":"s","stub_version":4}"#,
        )
        .unwrap();
        assert_eq!(disable_user_mods(game.path()).unwrap(), ["player-mod.jar"]);
        assert!(mods.join("fabric-api-base-2.0.5.jar").is_file());
        assert!(is_launcher_file(game.path(), "fabric-api-base-2.0.5.jar"));
        // A second start finds nothing more to put aside.
        assert!(disable_user_mods(game.path()).unwrap().is_empty());
    }

    #[test]
    fn a_missing_mods_folder_is_fine() {
        let game = tempfile::tempdir().unwrap();
        assert!(disable_user_mods(game.path()).unwrap().is_empty());
    }
}
