//! Mods that need a mod Arctic left out because of a conflict (crash #1239: VulkanMod can't run
//! with Sodium, Beryl needs VulkanMod) can't start the game either. They are switched off the
//! reversible way (`.jar` to `.jar.disabled`), and switched back on once what they need is there
//! again (the player installed it, or the conflict went away).
//!
//! Only hard `depends` count (`recommends`/`suggests` never), a need another installed jar
//! provides (its own id, `provides`, bundled jars) is met, and what a disabled mod itself
//! provides is missing for the mods that need it in turn. A jar is never overwritten or deleted:
//! when its `.disabled` name is taken it goes to the backup folder instead.

use std::collections::HashSet;
use std::fs;
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};

use super::duplicates;
use crate::loaders::LoaderKind;
use crate::migrate::deps::fabric_ids;
use crate::storage::{load_json, save_json};

const DISABLED: &str = ".disabled";

/// A jar Arctic switched off because of a left-out mod it needs.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub(super) struct Disabled {
    /// The jar's plain name (without `.disabled`).
    pub file: String,
    /// The mod id it needs that is missing.
    pub needs: String,
}

/// One installed jar: its file and the ids it provides and requires (lowercase).
pub(super) struct Jar {
    pub file: String,
    pub provides: HashSet<String>,
    pub requires: HashSet<String>,
}

impl Jar {
    pub(super) fn read(mods_dir: &Path, file: &str) -> Self {
        let (provided, required) = fabric_ids(&mods_dir.join(file), LoaderKind::Fabric);
        Self {
            file: file.to_owned(),
            provides: provided.iter().map(|id| id.to_lowercase()).collect(),
            requires: required.iter().map(|id| id.to_lowercase()).collect(),
        }
    }
}

/// The jars (indexes into `jars`, and the id each needs) that need one of `gone` (mod ids left
/// out) or, transitively, what an already chosen jar provides, when no jar left provides it.
pub(super) fn dependents(jars: &[Jar], gone: &[String]) -> Vec<(usize, String)> {
    let mut missing: HashSet<String> = gone.iter().map(|id| id.to_lowercase()).collect();
    let mut out: Vec<(usize, String)> = Vec::new();
    loop {
        let provided: HashSet<&String> = jars
            .iter()
            .enumerate()
            .filter(|(i, _)| !out.iter().any(|(o, _)| o == i))
            .flat_map(|(_, j)| &j.provides)
            .collect();
        missing.retain(|id| !provided.contains(id));
        let next = jars.iter().enumerate().find_map(|(i, j)| {
            if out.iter().any(|(o, _)| *o == i) {
                return None;
            }
            let need = j
                .requires
                .iter()
                .filter(|id| !j.provides.contains(*id))
                .filter(|id| missing.contains(*id))
                .min()?;
            Some((i, need.clone()))
        });
        let Some((i, need)) = next else {
            return out;
        };
        missing.extend(jars[i].provides.iter().cloned());
        out.push((i, need));
    }
}

/// How one jar was switched off.
#[derive(Debug, PartialEq, Eq)]
enum Outcome {
    /// Renamed to `<name>.disabled`.
    Disabled,
    /// `<name>.disabled` already existed (another copy), so this jar went to the backup folder.
    Backed,
    Failed,
}

/// Switch `file` off without overwriting anything.
fn switch_off(mods_dir: &Path, backup: &Path, file: &str) -> Outcome {
    let (from, to) = (
        mods_dir.join(file),
        mods_dir.join(format!("{file}{DISABLED}")),
    );
    if to.symlink_metadata().is_ok() {
        // A disabled copy is already there: keep both (the enabled one in the backup folder).
        let removed = duplicates::remove_named(mods_dir, backup, &[file.to_owned()]);
        return if removed.files.is_empty() {
            Outcome::Failed
        } else {
            Outcome::Backed
        };
    }
    match fs::rename(&from, &to) {
        Ok(()) => Outcome::Disabled,
        Err(e) => {
            log::warn!("could not disable {file}: {e}");
            Outcome::Failed
        }
    }
}

fn record_path(game_dir: &Path) -> PathBuf {
    game_dir.join("arctic-disabled-dependents.json")
}

/// Disable every mod of `mods_dir` that needs one of the left-out mod ids `gone`. Returns the
/// jar names (with the id they need) that were switched off, for the notice. The ones that can
/// be switched back on later are remembered in `game_dir`.
pub(super) fn disable(
    game_dir: &Path,
    mods_dir: &Path,
    backup: &Path,
    gone: &[String],
) -> Vec<(String, String)> {
    if gone.is_empty() {
        return Vec::new();
    }
    let jars: Vec<Jar> = crate::crash_conflicts::scan(mods_dir)
        .iter()
        .map(|m| Jar::read(mods_dir, &m.file))
        .collect();
    let mut done = Vec::new();
    let mut remembered: Vec<Disabled> = load_json(&record_path(game_dir))
        .ok()
        .flatten()
        .unwrap_or_default();
    for (i, need) in dependents(&jars, gone) {
        let file = &jars[i].file;
        match switch_off(mods_dir, backup, file) {
            Outcome::Disabled => {
                if !remembered.iter().any(|d| d.file == *file) {
                    remembered.push(Disabled {
                        file: file.clone(),
                        needs: need.clone(),
                    });
                }
                done.push((file.clone(), need));
            }
            Outcome::Backed => done.push((file.clone(), need)),
            Outcome::Failed => {}
        }
    }
    if !done.is_empty()
        && let Err(e) = save_json(&record_path(game_dir), &remembered)
    {
        log::warn!("could not remember the disabled mods: {e}");
    }
    done
}

/// Switch back on the mods [`disable`] switched off, once what they need is provided again by an
/// enabled jar. A jar the player removed, or turned on or replaced themselves, is only forgotten.
/// Never overwrites: when the enabled name is taken the record is dropped and both files stay.
pub(super) fn reenable(game_dir: &Path, mods_dir: &Path) -> Vec<String> {
    let path = record_path(game_dir);
    let Some(records) = load_json::<Vec<Disabled>>(&path).ok().flatten() else {
        return Vec::new();
    };
    if records.is_empty() {
        return Vec::new();
    }
    let provided: HashSet<String> = crate::crash_conflicts::scan(mods_dir)
        .iter()
        .flat_map(|m| Jar::read(mods_dir, &m.file).provides)
        .collect();
    let mut back = Vec::new();
    let mut keep = Vec::new();
    for d in records {
        let (on, off) = (
            mods_dir.join(&d.file),
            mods_dir.join(format!("{}{DISABLED}", d.file)),
        );
        if !off.is_file() || on.symlink_metadata().is_ok() {
            continue;
        }
        if provided.contains(&d.needs.to_lowercase()) {
            match fs::rename(&off, &on) {
                Ok(()) => back.push(d.file),
                Err(e) => {
                    log::warn!("could not enable {} again: {e}", d.file);
                    keep.push(d);
                }
            }
        } else {
            keep.push(d);
        }
    }
    let saved = if keep.is_empty() {
        fs::remove_file(&path).or_else(|e| {
            if e.kind() == std::io::ErrorKind::NotFound {
                Ok(())
            } else {
                Err(e)
            }
        })
    } else {
        save_json(&path, &keep).map_err(|e| std::io::Error::other(e.to_string()))
    };
    if let Err(e) = saved {
        log::warn!("could not update the disabled mods record: {e}");
    }
    back
}

#[cfg(test)]
mod tests {
    use std::io::Write;

    use super::*;

    fn jar(file: &str, provides: &[&str], requires: &[&str]) -> Jar {
        Jar {
            file: file.into(),
            provides: provides.iter().map(|s| (*s).to_owned()).collect(),
            requires: requires.iter().map(|s| (*s).to_owned()).collect(),
        }
    }

    fn gone() -> Vec<String> {
        vec!["vulkanmod".to_owned()]
    }

    #[test]
    fn a_mod_that_needs_the_left_out_mod_is_picked() {
        let jars = [
            jar("sodium.jar", &["sodium"], &[]),
            jar("beryl.jar", &["beryl"], &["vulkanmod", "minecraft"]),
        ];
        assert_eq!(dependents(&jars, &gone()), [(1, "vulkanmod".to_owned())]);
    }

    #[test]
    fn needs_met_by_another_jar_are_not_picked() {
        let jars = [
            jar("other.jar", &["other", "vulkanmod"], &[]),
            jar("beryl.jar", &["beryl"], &["vulkanmod"]),
        ];
        assert!(dependents(&jars, &gone()).is_empty());
    }

    #[test]
    fn dependents_of_dependents_follow() {
        let jars = [
            jar("addon.jar", &["addon"], &["beryl"]),
            jar("beryl.jar", &["beryl"], &["vulkanmod"]),
            jar("plain.jar", &["plain"], &["fabric-api"]),
        ];
        let picked: Vec<usize> = dependents(&jars, &gone()).iter().map(|(i, _)| *i).collect();
        assert_eq!(picked, [1, 0]);
    }

    #[test]
    fn a_transitive_need_still_provided_elsewhere_stays() {
        let jars = [
            jar("beryl.jar", &["beryl"], &["vulkanmod"]),
            jar("beryl-fork.jar", &["beryl-fork", "beryl"], &[]),
            jar("addon.jar", &["addon"], &["beryl"]),
        ];
        let picked: Vec<usize> = dependents(&jars, &gone()).iter().map(|(i, _)| *i).collect();
        assert_eq!(picked, [0]);
    }

    /// A jar with a `fabric.mod.json` holding the given `depends`, `recommends` and `suggests`.
    fn write_jar(dir: &Path, file: &str, id: &str, depends: &[&str], soft: &[&str]) {
        let object = |ids: &[&str]| {
            ids.iter()
                .map(|d| format!("\"{d}\": \"*\""))
                .collect::<Vec<_>>()
                .join(",")
        };
        let json = format!(
            "{{\"schemaVersion\":1,\"id\":\"{id}\",\"version\":\"1.0\",\"depends\":{{{}}},\"recommends\":{{{}}},\"suggests\":{{{}}}}}",
            object(depends),
            object(soft),
            object(soft)
        );
        let mut zip = zip::ZipWriter::new(fs::File::create(dir.join(file)).unwrap());
        zip.start_file("fabric.mod.json", zip::write::SimpleFileOptions::default())
            .unwrap();
        zip.write_all(json.as_bytes()).unwrap();
        zip.finish().unwrap();
    }

    struct World {
        _root: tempfile::TempDir,
        game: PathBuf,
        mods: PathBuf,
        backup: PathBuf,
    }

    fn world() -> World {
        let root = tempfile::tempdir().unwrap();
        let game = root.path().join("game");
        let mods = game.join("mods");
        fs::create_dir_all(&mods).unwrap();
        World {
            backup: root.path().join("backup"),
            _root: root,
            game,
            mods,
        }
    }

    #[test]
    fn crash_1239_beryl_is_disabled_and_soft_dependents_are_not() {
        let w = world();
        write_jar(&w.mods, "sodium.jar", "sodium", &[], &[]);
        write_jar(&w.mods, "beryl.jar", "beryl", &["vulkanmod"], &[]);
        write_jar(&w.mods, "soft.jar", "soft", &[], &["vulkanmod"]);
        let done = disable(&w.game, &w.mods, &w.backup, &gone());
        assert_eq!(done, [("beryl.jar".to_owned(), "vulkanmod".to_owned())]);
        assert!(!w.mods.join("beryl.jar").exists());
        assert!(w.mods.join("beryl.jar.disabled").is_file());
        assert!(w.mods.join("soft.jar").is_file());
        assert!(w.mods.join("sodium.jar").is_file());
    }

    #[test]
    fn an_existing_disabled_copy_is_never_overwritten() {
        let w = world();
        write_jar(&w.mods, "beryl.jar", "beryl", &["vulkanmod"], &[]);
        fs::write(
            w.mods.join("beryl.jar.disabled"),
            b"the player's older copy",
        )
        .unwrap();
        let done = disable(&w.game, &w.mods, &w.backup, &gone());
        assert_eq!(done.len(), 1);
        assert_eq!(
            fs::read(w.mods.join("beryl.jar.disabled")).unwrap(),
            b"the player's older copy"
        );
        // The enabled jar was moved, not deleted.
        assert!(!w.mods.join("beryl.jar").exists());
        let kept: Vec<_> = fs::read_dir(&w.backup)
            .unwrap()
            .flatten()
            .flat_map(|batch| fs::read_dir(batch.path()).unwrap().flatten())
            .map(|e| e.file_name().to_string_lossy().into_owned())
            .collect();
        assert_eq!(kept, ["beryl.jar"]);
    }

    #[test]
    fn disabled_dependents_come_back_when_the_need_is_provided_again() {
        let w = world();
        write_jar(&w.mods, "beryl.jar", "beryl", &["vulkanmod"], &[]);
        disable(&w.game, &w.mods, &w.backup, &gone());
        // Still missing: stays off.
        assert!(reenable(&w.game, &w.mods).is_empty());
        assert!(w.mods.join("beryl.jar.disabled").is_file());
        // The player installs VulkanMod (and took Sodium out): Beryl is back on.
        write_jar(&w.mods, "vulkanmod.jar", "vulkanmod", &[], &[]);
        assert_eq!(reenable(&w.game, &w.mods), ["beryl.jar"]);
        assert!(w.mods.join("beryl.jar").is_file());
        assert!(!w.mods.join("beryl.jar.disabled").exists());
        assert!(!record_path(&w.game).exists());
    }

    #[test]
    fn reenabling_does_not_overwrite_a_jar_with_the_same_name() {
        let w = world();
        write_jar(&w.mods, "beryl.jar", "beryl", &["vulkanmod"], &[]);
        disable(&w.game, &w.mods, &w.backup, &gone());
        fs::write(w.mods.join("beryl.jar"), b"a newer jar the player added").unwrap();
        write_jar(&w.mods, "vulkanmod.jar", "vulkanmod", &[], &[]);
        assert!(reenable(&w.game, &w.mods).is_empty());
        assert_eq!(
            fs::read(w.mods.join("beryl.jar")).unwrap(),
            b"a newer jar the player added"
        );
        assert!(w.mods.join("beryl.jar.disabled").is_file());
    }
}
