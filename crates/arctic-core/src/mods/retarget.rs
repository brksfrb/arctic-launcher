//! Moving an instance's mods to another Minecraft version (or loader): which of them exist there,
//! and then switching them over.
//!
//! [`check`] asks Modrinth about every mod (files added by hand are first recognized by their
//! hash) and nothing changes on disk except the index learning those files. [`apply`] installs
//! each mod's newest version for the new target (with any new required dependencies), turns off
//! (never deletes) the mods that have none yet, so the game still starts, and leaves files
//! Modrinth doesn't know as they are.

use std::collections::HashSet;
use std::path::Path;

use super::index::ModIndex;
use super::{Failed, InstalledMod, files, identify, modrinth};
use crate::loaders::LoaderKind;
use crate::{Progress, ProgressInfo, Result};

/// One mod and what it becomes on the new version.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ModCheck {
    /// The file in the mods folder (without `.disabled`).
    pub file_name: String,
    pub title: String,
    /// Modrinth project; None for a file Modrinth doesn't know.
    pub project_id: Option<String>,
    /// The version installed now.
    pub current: Option<String>,
    /// The version it gets on the new target; None when there is none (yet).
    pub available: Option<String>,
    /// Pulled in for another mod rather than chosen.
    pub dependency: bool,
    pub enabled: bool,
}

impl ModCheck {
    /// Modrinth knows this mod but it has no version for the new target.
    pub fn missing(&self) -> bool {
        self.project_id.is_some() && self.available.is_none()
    }
}

/// What every mod in `mods_dir` becomes on `game_version` with `loader`.
pub fn check(
    mods_dir: &Path,
    index: &Path,
    game_version: &str,
    loader: LoaderKind,
    progress: Progress,
) -> Result<Vec<ModCheck>> {
    progress(ProgressInfo::stage("Recognizing mods"));
    // Files from elsewhere become tracked if Modrinth knows them (any version).
    identify::recognize(mods_dir, index, game_version, loader)?;
    let tracked = ModIndex::load(index)?;
    let listed = files::list(mods_dir, &tracked)?;
    progress(ProgressInfo::stage("Looking for new versions"));
    let loaders = modrinth::compatible_loaders(loader, game_version);
    let offline = crate::net::offline::context();
    let found: Vec<Result<Option<String>>> = std::thread::scope(|s| {
        let handles: Vec<_> = listed
            .iter()
            .map(|file| {
                let loaders = &loaders;
                s.spawn(move || {
                    let _offline = offline.enter();
                    match &file.tracked {
                        Some(m) => newest(&m.project_id, loaders, game_version),
                        None => Ok(None),
                    }
                })
            })
            .collect();
        handles
            .into_iter()
            .map(|h| {
                h.join()
                    .unwrap_or_else(|_| Err(crate::Error::Other("lookup panicked".into())))
            })
            .collect()
    });
    let mut checks = Vec::with_capacity(listed.len());
    for (file, available) in listed.into_iter().zip(found) {
        let available = available?;
        checks.push(match file.tracked {
            Some(m) => ModCheck {
                file_name: file.file_name,
                title: m.title,
                project_id: Some(m.project_id),
                current: Some(m.version_number),
                available,
                dependency: m.dependency,
                enabled: file.enabled,
            },
            None => ModCheck {
                title: file.file_name.clone(),
                file_name: file.file_name,
                project_id: None,
                current: None,
                available: None,
                dependency: false,
                enabled: file.enabled,
            },
        });
    }
    // Chosen mods first, missing ones on top, then by name.
    checks.sort_by(|a, b| {
        (a.dependency, !a.missing(), a.title.to_lowercase()).cmp(&(
            b.dependency,
            !b.missing(),
            b.title.to_lowercase(),
        ))
    });
    Ok(checks)
}

/// The newest version number of `project_id` for the target, None when it has none.
fn newest(project_id: &str, loaders: &[&str], game_version: &str) -> Result<Option<String>> {
    let versions = modrinth::project_versions(project_id, loaders, game_version)?;
    Ok(modrinth::pick_version(&versions, loaders, game_version).map(|v| v.version_number.clone()))
}

/// What [`apply`] did.
#[derive(Debug, Default)]
pub struct Applied {
    pub installed: Vec<InstalledMod>,
    /// Mods turned off: no version for the new target.
    pub disabled: Vec<String>,
    pub failed: Vec<Failed>,
}

/// Switch the mods in `checks` (from [`check`] for the same target) over to it.
pub fn apply(
    mods_dir: &Path,
    index: &Path,
    checks: &[ModCheck],
    game_version: &str,
    loader: LoaderKind,
    progress: Progress,
) -> Result<Applied> {
    let mut applied = Applied::default();
    let projects: Vec<&str> = checks
        .iter()
        .filter(|c| c.available.is_some())
        .filter_map(|c| c.project_id.as_deref())
        .collect();
    let dependencies: HashSet<String> = checks
        .iter()
        .filter(|c| c.dependency)
        .filter_map(|c| c.project_id.clone())
        .collect();
    if !projects.is_empty() {
        let (installed, failed) = super::install_many_retarget(
            &projects,
            game_version,
            loader,
            mods_dir,
            index,
            progress,
        )?;
        applied.installed = installed;
        applied.failed = failed;
        // Installed side by side they all count as chosen: keep what were dependencies so.
        let mut updated = ModIndex::load(index)?;
        for m in updated.mods.clone() {
            if dependencies.contains(&m.project_id) && !m.dependency {
                updated = updated.with(InstalledMod {
                    dependency: true,
                    ..m
                });
            }
        }
        updated.save(index)?;
    }
    // Mods with no version there, or whose download failed, would stop the game from starting.
    let failed: HashSet<&str> = applied.failed.iter().map(|(p, _)| p.as_str()).collect();
    for c in checks.iter().filter(|c| c.enabled) {
        let failed = c.project_id.as_deref().is_some_and(|p| failed.contains(p));
        if c.missing() || failed {
            super::set_enabled(mods_dir, &c.file_name, false)?;
            applied.disabled.push(c.title.clone());
        }
    }
    // Whatever is still on must say it runs on the target: a mod that was tracked but left out of
    // the install (settled away, rejected, or never recognized) is still the old build.
    applied
        .disabled
        .extend(disable_incompatible(mods_dir, game_version, loader)?);
    Ok(applied)
}

/// Turn off (never delete) every enabled Fabric/Quilt jar in `mods_dir` whose `fabric.mod.json`
/// says it can't run on `game_version` (`depends.minecraft`; crash #1221: Iris built for 26.3 left
/// on in a 26.1.2 instance). A jar with no range, a `*`, a range that can't be read, no
/// `fabric.mod.json`, or an Arctic-managed file is left alone. Returns the mods' display names.
pub fn disable_incompatible(
    mods_dir: &Path,
    game_version: &str,
    loader: LoaderKind,
) -> Result<Vec<String>> {
    if !matches!(loader, LoaderKind::Fabric | LoaderKind::Quilt) {
        return Ok(Vec::new());
    }
    let entries = match std::fs::read_dir(mods_dir) {
        Ok(entries) => entries,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(Vec::new()),
        Err(e) => return Err(crate::Error::io(mods_dir, e)),
    };
    let mut names: Vec<String> = entries
        .flatten()
        .filter(|e| e.file_type().is_ok_and(|t| t.is_file()))
        .filter_map(|e| e.file_name().into_string().ok())
        .filter(|n| {
            n.ends_with(".jar")
                && !matches!(
                    n.as_str(),
                    crate::arctic_mod::FILE_NAME | super::polarium::FILE_NAME
                )
                && files::check_file_name(n).is_ok()
        })
        .collect();
    names.sort();
    let mut disabled = Vec::new();
    for name in names {
        let jar = mods_dir.join(&name);
        let fits = match crate::migrate::ranges::game_fits(&jar, game_version, loader) {
            Some(fits) => fits,
            // No Minecraft range at all (Iris's own jar has none): an explicit `+mc26.3` in the
            // mod's version or the file name says it. A range that is there but can't be read
            // says nothing, and the jar stays on.
            None => {
                let meta = fabric_json(&jar);
                let ranged = meta
                    .as_ref()
                    .is_none_or(|m| m.pointer("/depends/minecraft").is_some());
                ranged || !names_another_game(&jar, &name, game_version)
            }
        };
        if fits {
            continue;
        }
        let title = fabric_display_name(&jar).unwrap_or_else(|| name.clone());
        files::set_enabled(mods_dir, &name, false)?;
        disabled.push(title);
    }
    Ok(disabled)
}

/// Does the jar say, with an explicit `mc` marker in its `fabric.mod.json` version or its file
/// name, that it is built for another Minecraft release than `game`? Only called when the jar has
/// no readable `depends.minecraft`, which decides when it exists.
fn names_another_game(jar: &Path, file_name: &str, game: &str) -> bool {
    use crate::crash_conflicts::{marked_minecraft_version_of, minecraft_release_differs};
    let version = fabric_version(jar).and_then(|v| marked_minecraft_version_of(&v));
    let marker =
        version.or_else(|| marked_minecraft_version_of(file_name.trim_end_matches(".jar")));
    marker.is_some_and(|m| minecraft_release_differs(&m, game))
}

/// A jar's parsed `fabric.mod.json`.
fn fabric_json(jar: &Path) -> Option<serde_json::Value> {
    use std::io::Read;
    let mut zip = zip::ZipArchive::new(std::fs::File::open(jar).ok()?).ok()?;
    let mut text = String::new();
    zip.by_name("fabric.mod.json")
        .ok()?
        .take(4 << 20)
        .read_to_string(&mut text)
        .ok()?;
    serde_json::from_str(&text.replace(['\n', '\r', '\t'], " ")).ok()
}

/// The `version` of a jar's `fabric.mod.json`.
fn fabric_version(jar: &Path) -> Option<String> {
    fabric_json(jar)?
        .get("version")?
        .as_str()
        .map(str::to_owned)
}

/// The `name` of a jar's `fabric.mod.json`, else its `id`.
fn fabric_display_name(jar: &Path) -> Option<String> {
    use std::io::Read;
    let mut zip = zip::ZipArchive::new(std::fs::File::open(jar).ok()?).ok()?;
    let mut text = String::new();
    zip.by_name("fabric.mod.json")
        .ok()?
        .take(4 << 20)
        .read_to_string(&mut text)
        .ok()?;
    let json: serde_json::Value =
        serde_json::from_str(&text.replace(['\n', '\r', '\t'], " ")).ok()?;
    ["name", "id"]
        .iter()
        .find_map(|k| json.get(k)?.as_str().filter(|s| !s.is_empty()))
        .map(str::to_owned)
}

#[cfg(test)]
mod tests {
    use std::io::{Cursor, Write};

    use super::*;

    fn jar(dir: &Path, name: &str, meta: Option<serde_json::Value>) {
        let mut zip = zip::ZipWriter::new(Cursor::new(Vec::new()));
        if let Some(meta) = meta {
            zip.start_file("fabric.mod.json", zip::write::SimpleFileOptions::default())
                .unwrap();
            zip.write_all(meta.to_string().as_bytes()).unwrap();
        } else {
            zip.start_file(
                "META-INF/mods.toml",
                zip::write::SimpleFileOptions::default(),
            )
            .unwrap();
            zip.write_all(b"[[dependencies.x]]\nmodId=\"minecraft\"\nversionRange=\"[1.20,1.21)\"")
                .unwrap();
        }
        std::fs::write(dir.join(name), zip.finish().unwrap().into_inner()).unwrap();
    }

    fn fabric(id: &str, minecraft: Option<serde_json::Value>) -> serde_json::Value {
        let mut m = serde_json::json!({"schemaVersion": 1, "id": id, "name": id.to_uppercase(), "version": "1"});
        if let Some(range) = minecraft {
            m["depends"] = serde_json::json!({ "minecraft": range });
        }
        m
    }

    fn disabled_on(game: &str, range: serde_json::Value) -> bool {
        let dir = tempfile::tempdir().unwrap();
        jar(dir.path(), "m.jar", Some(fabric("m", Some(range))));
        let out = disable_incompatible(dir.path(), game, LoaderKind::Fabric).unwrap();
        let off = dir.path().join("m.jar.disabled").is_file();
        assert_eq!(off, !out.is_empty());
        assert_eq!(off, !dir.path().join("m.jar").exists());
        off
    }

    /// Crash #1221: Iris 1.12.3 for 26.3 stayed on in a 26.1.2 instance because nothing in the
    /// index pointed at it, so `apply` never looked at it.
    #[test]
    fn an_untracked_jar_built_for_another_game_is_turned_off_by_apply() {
        let dir = tempfile::tempdir().unwrap();
        let mods = dir.path().join("mods");
        std::fs::create_dir(&mods).unwrap();
        let name = "iris-fabric-1.12.3+mc26.3.jar";
        let mut meta = fabric("iris", Some(serde_json::json!(">=26.3")));
        meta["name"] = "Iris".into();
        jar(&mods, name, Some(meta));
        jar(
            &mods,
            "fine.jar",
            Some(fabric("fine", Some("26.1.x".into()))),
        );
        let index = dir.path().join("mods.json");
        let applied = apply(&mods, &index, &[], "26.1.2", LoaderKind::Fabric, &|_| {}).unwrap();
        assert_eq!(applied.disabled, ["Iris"]);
        assert!(mods.join(format!("{name}.disabled")).is_file());
        assert!(mods.join("fine.jar").is_file());
    }

    fn real_iris(dir: &Path, name: &str, version: &str) {
        let mut meta = fabric("iris", None);
        meta["name"] = "Iris".into();
        meta["version"] = version.into();
        meta["depends"] = serde_json::json!({"fabricloader": ">=0.19.0", "sodium": [">=0.9.3-"]});
        jar(dir, name, Some(meta));
    }

    /// Crash #1221: the real Iris jar has no `minecraft` dependency, only `+mc26.3` in its version.
    #[test]
    fn a_jar_without_a_minecraft_range_is_judged_by_its_explicit_mc_marker() {
        let dir = tempfile::tempdir().unwrap();
        real_iris(dir.path(), "iris-fabric-1.12.3+mc26.3.jar", "1.12.3+mc26.3");
        let out = disable_incompatible(dir.path(), "26.1.2", LoaderKind::Fabric).unwrap();
        assert_eq!(out, ["Iris"]);
        assert!(
            dir.path()
                .join("iris-fabric-1.12.3+mc26.3.jar.disabled")
                .is_file()
        );

        // The marker names the target (or a patch of it): kept.
        for (game, version) in [
            ("26.3", "1.12.3+mc26.3"),
            ("26.1.2", "1.11.4+mc26.1"),
            ("26.1", "1.11.4+mc26.1.2"),
        ] {
            let dir = tempfile::tempdir().unwrap();
            real_iris(dir.path(), "iris.jar", version);
            let out = disable_incompatible(dir.path(), game, LoaderKind::Fabric).unwrap();
            assert!(out.is_empty(), "{game} vs {version}");
            assert!(dir.path().join("iris.jar").is_file());
        }
    }

    #[test]
    fn the_file_name_marker_is_a_fallback_and_a_bare_plus_says_nothing() {
        let dir = tempfile::tempdir().unwrap();
        // No marker in the version: the file name's.
        real_iris(dir.path(), "iris-1.12.3+mc26.3.jar", "1.12.3");
        // Bare "+26.3", build suffixes, nothing at all: untouched.
        real_iris(dir.path(), "a.jar", "1.12.3+26.3-fabric");
        real_iris(dir.path(), "b.jar", "1.0+build.5");
        real_iris(dir.path(), "c.jar", "1.0+fabric");
        real_iris(dir.path(), "d.jar", "1.0");
        let out = disable_incompatible(dir.path(), "26.1.2", LoaderKind::Fabric).unwrap();
        assert_eq!(out.len(), 1);
        for f in ["a.jar", "b.jar", "c.jar", "d.jar"] {
            assert!(dir.path().join(f).is_file(), "{f}");
        }
        assert!(dir.path().join("iris-1.12.3+mc26.3.jar.disabled").is_file());
    }

    #[test]
    fn a_readable_minecraft_range_beats_the_file_name() {
        let dir = tempfile::tempdir().unwrap();
        let mut meta = fabric("m", Some(">=26.1 <26.2".into()));
        meta["version"] = "1.0+mc26.3".into();
        jar(dir.path(), "m-1.0+mc26.3.jar", Some(meta));
        let out = disable_incompatible(dir.path(), "26.1.2", LoaderKind::Fabric).unwrap();
        assert!(out.is_empty());
    }

    #[test]
    fn ranges_that_exclude_the_target_disable_the_jar() {
        use serde_json::json;
        for (game, range) in [
            ("26.1.2", json!(">=26.3")),
            ("26.1.2", json!("26.3")),
            ("26.1.2", json!("26.3.x")),
            ("26.1.2", json!("~26.3")),
            ("26.1.2", json!("^26.3")),
            ("26.1.2", json!(">26.1.2")),
            ("26.3", json!("<=26.1.2")),
            ("26.3", json!("<26.2")),
            ("26.1.2", json!(["26.3", "26.4"])),
            ("26.1.2", json!(">=26.3 <26.4")),
            ("26.1.2", json!(">=v26.3")),
            ("1.21.1", json!(">=1.21.11")),
            ("1.21.11", json!("1.21.1")),
            ("1.21.1", json!("~1.21.4")),
            ("1.21.1", json!("1.21.2-pre1")),
            ("1.21.1", json!("1.20.x")),
        ] {
            assert!(disabled_on(game, range.clone()), "{game} vs {range}");
        }
    }

    #[test]
    fn ranges_that_include_the_target_keep_the_jar() {
        use serde_json::json;
        for (game, range) in [
            ("26.1.2", json!("*")),
            ("26.1.2", json!(">=26.1")),
            ("26.1.2", json!("26.1.x")),
            ("26.1.2", json!("26.x")),
            ("26.1.2", json!("26.1.X")),
            ("26.1.2", json!("~26.1")),
            ("26.1.2", json!("^26.1")),
            ("26.1.2", json!("=26.1.2")),
            ("26.1.2", json!("v26.1.2")),
            ("26.1.2", json!(["26.3", ">=26.1 <26.2"])),
            ("26.1.2", json!(">=26.1-rc-1")),
            ("26.3", json!(">=26.3")),
            ("1.21.11", json!("1.21.x")),
            ("1.21.11", json!(">=1.21.9-pre1")),
            ("1.21.11", json!("~1.21")),
            ("1.21.1", json!(">=1.21 <1.21.2")),
            // Unreadable ranges say nothing.
            ("26.1.2", json!("banana")),
            ("26.1.2", json!(">=")),
            ("26.1.2", json!(["26.3", "banana"])),
            ("26.1.2", json!(42)),
            ("26.1.2", json!(null)),
        ] {
            assert!(!disabled_on(game, range.clone()), "{game} vs {range}");
        }
    }

    #[test]
    fn a_range_that_is_present_but_unreadable_beats_the_mc_marker() {
        let dir = tempfile::tempdir().unwrap();
        let mut meta = fabric("iris", Some(serde_json::json!("banana")));
        meta["version"] = "1.12.3+mc26.3".into();
        jar(dir.path(), "iris-1.12.3+mc26.3.jar", Some(meta));
        let out = disable_incompatible(dir.path(), "26.1.2", LoaderKind::Fabric).unwrap();
        assert!(out.is_empty(), "{out:?}");
        assert!(dir.path().join("iris-1.12.3+mc26.3.jar").is_file());
    }

    #[test]
    fn jars_without_a_range_or_not_fabric_or_off_already_are_left_alone() {
        let dir = tempfile::tempdir().unwrap();
        let mods = dir.path();
        jar(mods, "norange.jar", Some(fabric("norange", None)));
        jar(mods, "forge.jar", None);
        jar(
            mods,
            "off.jar.disabled",
            Some(fabric("off", Some(">=26.3".into()))),
        );
        jar(
            mods,
            "arctic-mod.jar",
            Some(fabric("arctic", Some(">=26.3".into()))),
        );
        std::fs::write(mods.join("junk.jar"), b"not a zip").unwrap();
        std::fs::write(mods.join("notes.txt"), b"x").unwrap();
        let out = disable_incompatible(mods, "26.1.2", LoaderKind::Fabric).unwrap();
        assert!(out.is_empty(), "{out:?}");
        for f in [
            "norange.jar",
            "forge.jar",
            "off.jar.disabled",
            "arctic-mod.jar",
            "junk.jar",
        ] {
            assert!(mods.join(f).exists(), "{f}");
        }
        assert!(!mods.join("off.jar").exists());
    }

    #[test]
    fn forge_instances_and_missing_folders_are_untouched() {
        let dir = tempfile::tempdir().unwrap();
        jar(
            dir.path(),
            "m.jar",
            Some(fabric("m", Some(">=26.3".into()))),
        );
        assert!(
            disable_incompatible(dir.path(), "26.1.2", LoaderKind::Forge)
                .unwrap()
                .is_empty()
        );
        assert!(dir.path().join("m.jar").is_file());
        assert!(
            disable_incompatible(&dir.path().join("nope"), "26.1.2", LoaderKind::Fabric)
                .unwrap()
                .is_empty()
        );
    }
}
