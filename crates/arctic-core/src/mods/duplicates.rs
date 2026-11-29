//! Two jars of one mod in `mods/` make Fabric refuse to start ("duplicate
//! mod id"). After an install the leftovers of the installed mods are removed;
//! before a launch any remaining duplicate is settled or reported.

use std::cmp::Ordering;
use std::collections::{BTreeMap, HashMap, HashSet};
use std::fs;
use std::path::Path;

use super::{InstalledMod, files, identify};
use crate::{Error, Result};

/// One `*.jar` / `*.jar.disabled` file of the mods folder.
struct Jar {
    /// File name without `.disabled`.
    base: String,
    enabled: bool,
    /// Mod id and version from the jar's own description, when it has one.
    identity: Option<(String, String)>,
}

impl Jar {
    fn on_disk(&self) -> String {
        if self.enabled {
            self.base.clone()
        } else {
            format!("{}.disabled", self.base)
        }
    }
}

fn scan(mods_dir: &Path, enabled_only: bool) -> Vec<Jar> {
    let Ok(entries) = fs::read_dir(mods_dir) else {
        return Vec::new();
    };
    let mut jars: Vec<Jar> = entries
        .flatten()
        .filter_map(|entry| {
            let name = entry.file_name().into_string().ok()?;
            let base = files::base_name(&name).to_owned();
            let enabled = base.len() == name.len();
            if (enabled_only && !enabled)
                || files::check_file_name(&base).is_err()
                || !entry.metadata().ok()?.is_file()
            {
                return None;
            }
            let identity = crate::migrate::detect::mod_identity(&entry.path());
            Some(Jar {
                base,
                enabled,
                identity,
            })
        })
        .collect();
    jars.sort_by(|a, b| (&a.base, !a.enabled).cmp(&(&b.base, !b.enabled)));
    jars
}

/// Maps file hashes to the Modrinth project they belong to.
type ProjectLookup<'a> = &'a dyn Fn(&[String]) -> Result<HashMap<String, String>>;

/// After `installed` was put in `mods_dir`: delete every other jar (enabled or
/// disabled) of the same mods. A jar counts as the same mod when it carries
/// the same mod id; a jar with no readable id only when Modrinth says (by
/// hash) that it belongs to the same project. Everything else is left alone.
/// Returns the removed file names.
pub(super) fn remove_leftovers(mods_dir: &Path, installed: &[InstalledMod]) -> Vec<String> {
    remove_leftovers_with(mods_dir, installed, &|hashes| {
        Ok(identify::lookup_retrying(hashes)?
            .into_iter()
            .map(|(hash, version)| (hash, version.project_id))
            .collect())
    })
}

fn remove_leftovers_with(
    mods_dir: &Path,
    installed: &[InstalledMod],
    lookup: ProjectLookup,
) -> Vec<String> {
    let jars = scan(mods_dir, false);
    let keep: HashSet<&str> = installed.iter().map(|m| m.file_name.as_str()).collect();
    // Mod id → project of the jars just installed.
    let ids: HashMap<&str, &str> = installed
        .iter()
        .filter_map(|m| {
            let jar = jars.iter().find(|j| j.base == m.file_name)?;
            Some((jar.identity.as_ref()?.0.as_str(), m.project_id.as_str()))
        })
        .collect();
    let mut doomed: Vec<&Jar> = jars
        .iter()
        .filter(|j| !keep.contains(j.base.as_str()))
        .filter(|j| {
            j.identity
                .as_ref()
                .is_some_and(|(id, _)| ids.contains_key(id.as_str()))
        })
        .collect();
    // Jars that describe no mod: ask Modrinth, but only they are looked up.
    let unknown: Vec<(&Jar, String)> = jars
        .iter()
        .filter(|j| j.identity.is_none() && !keep.contains(j.base.as_str()))
        .filter_map(|j| {
            let sha = identify::sha1_of(&mods_dir.join(j.on_disk())).ok()?;
            Some((j, sha))
        })
        .collect();
    if !unknown.is_empty() {
        let hashes: Vec<String> = unknown.iter().map(|(_, h)| h.clone()).collect();
        match lookup(&hashes) {
            Ok(found) => {
                let projects: HashSet<&str> =
                    installed.iter().map(|m| m.project_id.as_str()).collect();
                doomed.extend(unknown.iter().filter_map(|(jar, hash)| {
                    let project = found.get(hash)?;
                    projects.contains(project.as_str()).then_some(*jar)
                }));
            }
            Err(e) => log::warn!("duplicate mod check: could not look up unreadable jars: {e}"),
        }
    }
    let mut removed = Vec::new();
    for jar in doomed {
        match files::delete(mods_dir, &jar.base) {
            Ok(()) => {
                log::info!(
                    "removed {} (another copy of the same mod was installed)",
                    jar.on_disk()
                );
                removed.push(jar.on_disk());
            }
            Err(e) => log::warn!("could not remove duplicate {}: {e}", jar.on_disk()),
        }
    }
    removed
}

/// Before a launch: look for enabled jars with one mod id. Of two or more
/// that are clearly different versions the newest stays and the others are
/// deleted (logged); identical copies keep one. Anything else is an error that
/// names the files, since which one to keep is the player's call.
pub fn resolve_before_launch(mods_dir: &Path) -> Result<()> {
    let jars = scan(mods_dir, true);
    let mut by_id: BTreeMap<&str, Vec<(&Jar, &str)>> = BTreeMap::new();
    for jar in &jars {
        if let Some((id, version)) = &jar.identity {
            by_id.entry(id).or_default().push((jar, version));
        }
    }
    let mut blocked = Vec::new();
    for (id, copies) in by_id.into_iter().filter(|(_, c)| c.len() > 1) {
        match settle(mods_dir, &copies) {
            Some(losers) => {
                for jar in losers {
                    match files::delete(mods_dir, &jar.base) {
                        Ok(()) => log::warn!(
                            "duplicate mod {id}: removed {}, kept the newer copy",
                            jar.base
                        ),
                        Err(e) => {
                            log::warn!("duplicate mod {id}: could not remove {}: {e}", jar.base);
                            blocked.push((
                                id,
                                copies
                                    .iter()
                                    .map(|(j, _)| j.base.clone())
                                    .collect::<Vec<_>>(),
                            ));
                            break;
                        }
                    }
                }
            }
            None => {
                let names: Vec<String> = copies.iter().map(|(j, _)| j.base.clone()).collect();
                log::warn!("duplicate mod {id}: {} - launch blocked", names.join(", "));
                blocked.push((id, names));
            }
        }
    }
    if blocked.is_empty() {
        return Ok(());
    }
    let lines: Vec<String> = blocked
        .iter()
        .map(|(id, names)| format!("{} (mod id \"{id}\")", names.join(" and ")))
        .collect();
    Err(Error::Other(format!(
        "The game would not start: the mods folder has more than one copy of the same mod, and Arctic can't tell which to keep. Delete or disable all but one of: {}.",
        lines.join("; ")
    )))
}

/// The copies to delete, or `None` when it isn't clear which one to keep.
fn settle<'a>(mods_dir: &Path, copies: &[(&'a Jar, &str)]) -> Option<Vec<&'a Jar>> {
    let mut best = 0;
    for i in 1..copies.len() {
        match crate::crash_conflicts::compare(copies[i].1, copies[best].1)? {
            Ordering::Greater => best = i,
            Ordering::Less => {}
            Ordering::Equal => {
                // Same version: only byte-identical files are interchangeable.
                if !same_bytes(mods_dir, copies[i].0, copies[best].0) {
                    return None;
                }
            }
        }
    }
    // The winner must be at least as new as every other, and strictly newer
    // than any that isn't an identical copy.
    for (i, (jar, version)) in copies.iter().enumerate() {
        if i != best
            && crate::crash_conflicts::compare(version, copies[best].1)? == Ordering::Equal
            && !same_bytes(mods_dir, jar, copies[best].0)
        {
            return None;
        }
    }
    Some(
        copies
            .iter()
            .enumerate()
            .filter(|(i, _)| *i != best)
            .map(|(_, (jar, _))| *jar)
            .collect(),
    )
}

fn same_bytes(mods_dir: &Path, a: &Jar, b: &Jar) -> bool {
    match (
        identify::sha1_of(&mods_dir.join(&a.base)),
        identify::sha1_of(&mods_dir.join(&b.base)),
    ) {
        (Ok(x), Ok(y)) => x == y,
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    fn jar(dir: &Path, file: &str, id: &str, version: &str) {
        let mut zip = zip::ZipWriter::new(fs::File::create(dir.join(file)).unwrap());
        zip.start_file("fabric.mod.json", zip::write::SimpleFileOptions::default())
            .unwrap();
        let json = format!(r#"{{"schemaVersion":1,"id":"{id}","version":"{version}"}}"#);
        zip.write_all(json.as_bytes()).unwrap();
        zip.finish().unwrap();
    }

    fn installed(project: &str, file: &str) -> InstalledMod {
        InstalledMod {
            project_id: project.into(),
            version_id: format!("{project}-v"),
            title: project.into(),
            version_number: "1".into(),
            file_name: file.into(),
            icon_url: None,
            dependency: false,
        }
    }

    fn no_lookup(_: &[String]) -> Result<HashMap<String, String>> {
        panic!("no unreadable jars here");
    }

    fn names(dir: &Path) -> Vec<String> {
        let mut v: Vec<String> = fs::read_dir(dir)
            .unwrap()
            .map(|e| e.unwrap().file_name().into_string().unwrap())
            .collect();
        v.sort();
        v
    }

    #[test]
    fn install_removes_the_index_listed_old_jar_hand_added_jar_and_disabled_copy() {
        let dir = tempfile::tempdir().unwrap();
        let d = dir.path();
        jar(d, "sodium-1.jar", "sodium", "1.0.0"); // the old, tracked jar
        jar(d, "sodium (1).jar", "sodium", "0.9.0"); // added by hand
        jar(d, "sodium-old.jar.disabled", "sodium", "0.5.0"); // switched off
        jar(d, "sodium-2.jar", "sodium", "2.0.0"); // just installed
        jar(d, "lithium-1.jar", "lithium", "1.0.0");
        let removed =
            remove_leftovers_with(d, &[installed("p-sodium", "sodium-2.jar")], &no_lookup);
        assert_eq!(removed.len(), 3);
        assert_eq!(names(d), ["lithium-1.jar", "sodium-2.jar"]);
    }

    #[test]
    fn install_leaves_other_mods_and_batch_mates_alone() {
        let dir = tempfile::tempdir().unwrap();
        let d = dir.path();
        jar(d, "a-2.jar", "a", "2");
        jar(d, "b-2.jar", "b", "2");
        jar(d, "c.jar", "c", "1");
        jar(d, "d.jar.disabled", "d", "1");
        let batch = [installed("pa", "a-2.jar"), installed("pb", "b-2.jar")];
        assert!(remove_leftovers_with(d, &batch, &no_lookup).is_empty());
        assert_eq!(names(d), ["a-2.jar", "b-2.jar", "c.jar", "d.jar.disabled"]);
    }

    #[test]
    fn unreadable_jars_go_only_when_modrinth_says_same_project() {
        let dir = tempfile::tempdir().unwrap();
        let d = dir.path();
        jar(d, "a-2.jar", "a", "2");
        fs::write(d.join("a-old.jar"), b"not a zip, same project").unwrap();
        fs::write(d.join("other.jar"), b"not a zip, other project").unwrap();
        fs::write(d.join("mystery.jar"), b"not a zip, unknown").unwrap();
        let old = identify::sha1_of(&d.join("a-old.jar")).unwrap();
        let other = identify::sha1_of(&d.join("other.jar")).unwrap();
        let lookup = move |_: &[String]| {
            Ok(HashMap::from([
                (old.clone(), "pa".to_owned()),
                (other.clone(), "zzz".to_owned()),
            ]))
        };
        remove_leftovers_with(d, &[installed("pa", "a-2.jar")], &lookup);
        assert_eq!(names(d), ["a-2.jar", "mystery.jar", "other.jar"]);
        // A failed lookup deletes nothing.
        fs::write(d.join("a-old.jar"), b"not a zip, same project").unwrap();
        remove_leftovers_with(d, &[installed("pa", "a-2.jar")], &|_| {
            Err(Error::Other("offline".into()))
        });
        assert!(d.join("a-old.jar").is_file());
    }

    #[test]
    fn launch_keeps_the_clearly_newer_copy() {
        let dir = tempfile::tempdir().unwrap();
        let d = dir.path();
        jar(d, "fabric-api-0.100.jar", "fabric-api", "0.100.0+1.21");
        jar(d, "fabric-api-0.141.jar", "fabric-api", "0.141.3+1.21");
        jar(d, "fabric-api-0.50.jar", "fabric-api", "0.50.0");
        jar(d, "other.jar", "other", "0.1");
        resolve_before_launch(d).unwrap();
        assert_eq!(names(d), ["fabric-api-0.141.jar", "other.jar"]);
    }

    #[test]
    fn launch_ignores_disabled_copies_and_different_mods() {
        let dir = tempfile::tempdir().unwrap();
        let d = dir.path();
        jar(d, "a.jar", "a", "1");
        jar(d, "a-old.jar.disabled", "a", "0.5");
        jar(d, "b.jar", "b", "1");
        resolve_before_launch(d).unwrap();
        assert_eq!(names(d), ["a-old.jar.disabled", "a.jar", "b.jar"]);
    }

    #[test]
    fn launch_blocks_on_same_version_or_unreadable_versions_and_names_the_files() {
        let dir = tempfile::tempdir().unwrap();
        let d = dir.path();
        jar(d, "x.jar", "x", "1.0.0");
        jar(d, "x (1).jar", "x", "1.0.0+other-build"); // equal, different bytes
        jar(d, "y-a.jar", "y", "nightly");
        jar(d, "y-b.jar", "y", "1.0");
        jar(d, "z.jar", "z", "1");
        let err = resolve_before_launch(d).unwrap_err().to_string();
        for file in ["x.jar", "x (1).jar", "y-a.jar", "y-b.jar"] {
            assert!(err.contains(file), "{err}");
        }
        assert!(!err.contains("z.jar"), "{err}");
        assert_eq!(names(d).len(), 5, "nothing deleted when unclear");
    }

    #[test]
    fn launch_collapses_byte_identical_copies() {
        let dir = tempfile::tempdir().unwrap();
        let d = dir.path();
        jar(d, "m.jar", "m", "1.0.0");
        fs::copy(d.join("m.jar"), d.join("m (1).jar")).unwrap();
        resolve_before_launch(d).unwrap();
        assert_eq!(names(d).len(), 1);
    }
}
