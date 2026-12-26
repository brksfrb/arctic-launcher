//! Keeping the mods of one plan from breaking each other.
//!
//! Modrinth's version objects don't carry `fabric.mod.json`'s `breaks`/`conflicts`, so the
//! jars are looked at (and what they say is remembered). When a chosen version declares that it
//! breaks another planned or installed mod's version, the project that declared it is moved to
//! the newest other version that fits (releases before betas, as in `pick_version`).
//! A mod whose hard `depends` range the planned version of another one doesn't meet (Iris
//! 1.12.3 needs Sodium >=0.9.3) is moved the same way, or the one it needs is.

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::Mutex;

use serde::{Deserialize, Serialize};

use super::modrinth::{self, Version};
use super::resolve::{Planned, Target, VersionSource};
use crate::crash_conflicts::{self, InstalledMod};
use crate::migrate::ranges::version_matches;

/// How many other versions of one project are looked at before giving up on it.
const MAX_CANDIDATES: usize = 12;

/// Reads what a version's jar says about itself.
pub(super) trait Inspect: Sync {
    /// `None` when it can't be told (offline, unreadable): then nothing is held back on a guess.
    fn facts(&self, version: &Version) -> Option<InstalledMod>;
    /// Remember what was learned (best effort).
    fn save(&self) {}
}

/// Does `a` say it can't run next to `b`'s version?
pub(super) fn declares(a: &InstalledMod, b: &InstalledMod) -> bool {
    let id = b.id.to_lowercase();
    a.breaks.iter().any(|(other, ranges)| {
        *other == id
            && ranges
                .iter()
                .any(|r| version_matches(r, &b.version) == Some(true))
    })
}

/// Does `a` need `b`'s mod, with a version range `b`'s version doesn't meet? Only hard
/// `depends` count (not `recommends`/`suggests`), and only when the ranges can be read.
pub(super) fn unmet(a: &InstalledMod, b: &InstalledMod) -> bool {
    let id = b.id.to_lowercase();
    a.depends.iter().any(|(dep, ranges)| {
        *dep == id
            && !ranges.is_empty()
            && ranges
                .iter()
                .all(|r| version_matches(r, &b.version) == Some(false))
    })
}

/// The Fabric Loader as a mod (`fabricloader`), to hold a version's `depends` against.
fn loader_mod(version: &str) -> InstalledMod {
    InstalledMod {
        id: "fabricloader".into(),
        version: version.into(),
        ..Default::default()
    }
}

/// Does `a` need a Fabric Loader newer (or otherwise different) than `loader`? Only a hard
/// `depends.fabricloader` range that can be read and isn't met counts. `None`: loader unknown.
fn needs_other_loader(a: &InstalledMod, loader: Option<&str>) -> bool {
    loader.is_some_and(|v| unmet(a, &loader_mod(v)))
}

/// Does `f` run on the Fabric Loader `loader`? Unknown (`None`) or unreadable counts as yes.
pub(super) fn fits_loader(f: &InstalledMod, loader: Option<&str>) -> bool {
    !needs_other_loader(f, loader)
}

/// Jars of `managed` (the files the launcher put in `mods_dir`) whose hard `depends.fabricloader`
/// the Fabric Loader `loader` doesn't meet. Local only, no network; empty when the loader is
/// unknown. A player's own jars are never listed.
pub(super) fn loader_mismatched(
    mods_dir: &Path,
    managed: &[String],
    loader: Option<&str>,
) -> Vec<InstalledMod> {
    if loader.is_none() || managed.is_empty() {
        return Vec::new();
    }
    managed
        .iter()
        .filter_map(|file| crash_conflicts::read_jar(&mods_dir.join(file)))
        .filter(|m| needs_other_loader(m, loader))
        .collect()
}

/// `a` can't run next to `b`: it declares a break against it, or needs another version of it.
pub(super) fn clashes(a: &InstalledMod, b: &InstalledMod) -> bool {
    declares(a, b) || unmet(a, b)
}

/// Jars in `mods_dir` that declare a break against another jar there. Local only, no network.
#[cfg(test)]
pub(super) fn declaring_conflicts(mods_dir: &Path) -> Vec<InstalledMod> {
    let all = crash_conflicts::scan(mods_dir);
    all.iter()
        .filter(|a| all.iter().any(|b| a.file != b.file && declares(a, b)))
        .cloned()
        .collect()
}

/// Jars in `mods_dir` that declare a break against another jar there, or that need a version of
/// another jar there that isn't what is installed. The first kind counts when one of the two is
/// of `managed` (the files the launcher put there), the second only between those: a player's
/// own jars are never judged, and nothing the launcher installs could settle two of them (a pack
/// whose mods declare a mere `conflicts` had its performance mods planned anew at every start).
/// Local only, no network.
pub(super) fn conflicting(mods_dir: &Path, managed: &[String]) -> Vec<InstalledMod> {
    let all = crash_conflicts::scan(mods_dir);
    let ours = |m: &InstalledMod| managed.contains(&m.file);
    all.iter()
        .filter(|a| {
            all.iter().any(|b| {
                a.file != b.file
                    && ((ours(a) || ours(b)) && declares(a, b) || ours(a) && ours(b) && unmet(a, b))
            })
        })
        .cloned()
        .collect()
}

/// Jars of `managed` that a jar of `managed` needs another version of (Sodium 0.9.2 for Iris
/// 1.12.3): the other side of an unmet dependency, which has to be planned again with it.
pub(super) fn unmet_needs(mods_dir: &Path, managed: &[String]) -> Vec<InstalledMod> {
    let all: Vec<InstalledMod> = crash_conflicts::scan(mods_dir)
        .into_iter()
        .filter(|m| managed.contains(&m.file))
        .collect();
    all.iter()
        .filter(|b| all.iter().any(|a| a.file != b.file && unmet(a, b)))
        .cloned()
        .collect()
}

/// A mod that no version could keep next to the one that breaks it, so it is left out.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(super) struct Dropped {
    /// The mod id of the one left out.
    pub id: String,
    /// The mod id of the one that declares the break (it stays).
    pub by: String,
    /// The Modrinth project, when it was in the plan (not just a jar in the folder).
    pub project: Option<String>,
    /// What the one that declares the break says about itself (empty when not known).
    pub by_mod: InstalledMod,
    /// Mods left in the plan that require the one left out (not removed).
    pub needed_by: Vec<String>,
}

/// Move projects in `plan` off versions that break (or are broken by) another planned version or
/// a jar in `installed` (the mods folder; jars of mods the plan replaces are ignored).
/// When no version of the one that declares the break fits (older builds and betas included),
/// the mod it breaks is left out instead (removed from `plan`, or from the folder by the caller):
/// a pair that is known to break is never kept.
#[cfg(test)]
pub(super) fn settle(
    plan: &mut Vec<Planned>,
    installed: &[InstalledMod],
    target: Target,
    source: &dyn VersionSource,
    inspect: &dyn Inspect,
) -> Vec<Dropped> {
    settle_owned(plan, installed, &[], target, source, inspect)
}

/// [`settle`], where the jars of `installed` named in `owned` (the files the launcher put
/// there) also count for needed versions, both ways: a planned version that needs another
/// version of an owned jar, or that an owned jar needs another version of, is moved. A
/// planned version no other version of which fits an owned jar is dropped from the plan
/// without a notice (what is installed stays as it is). Player jars are never judged.
pub(super) fn settle_owned(
    plan: &mut Vec<Planned>,
    installed: &[InstalledMod],
    owned: &[String],
    target: Target,
    source: &dyn VersionSource,
    inspect: &dyn Inspect,
) -> Vec<Dropped> {
    let mut dropped = Vec::new();
    if plan.is_empty() {
        return dropped;
    }
    let mut facts: Vec<Option<InstalledMod>> = std::thread::scope(|s| {
        let handles: Vec<_> = plan
            .iter()
            .map(|p| s.spawn(|| inspect.facts(&p.version)))
            .collect();
        handles
            .into_iter()
            .map(|h| h.join().ok().flatten())
            .collect()
    });
    let planned: HashSet<String> = facts
        .iter()
        .flatten()
        .map(|f| f.id.to_lowercase())
        .collect();
    let mut others: Vec<InstalledMod> = installed
        .iter()
        .filter(|m| !planned.contains(&m.id.to_lowercase()))
        .cloned()
        .collect();
    // Crash #1239: a version that needs a newer Fabric Loader than the instance has can't start
    // the game. Move it to the newest version that fits the loader (and the rest); when no
    // version does, it stays as planned (the old behavior; nothing working is taken away).
    for i in 0..plan.len() {
        let Some(fi) = facts[i].clone() else { continue };
        if !needs_other_loader(&fi, target.loader_version) {
            continue;
        }
        let planned_rest: Vec<&InstalledMod> = facts
            .iter()
            .enumerate()
            .filter(|(j, _)| *j != i)
            .filter_map(|(_, f)| f.as_ref())
            .collect();
        if let Some((version, f)) = alternative(
            &plan[i].version.project_id,
            &plan[i].version.id,
            &planned_rest,
            (&others, owned),
            target,
            source,
            inspect,
        )
        .filter(|(_, f)| !needs_other_loader(f, target.loader_version))
        {
            log::info!(
                "{}: using {} instead of {} (needs a newer Fabric Loader than {})",
                plan[i].version.project_id,
                version.version_number,
                plan[i].version.version_number,
                target.loader_version.unwrap_or_default()
            );
            plan[i].version = version;
            facts[i] = Some(f);
        } else {
            log::warn!(
                "{}: {} needs a newer Fabric Loader than {}, and no other version fits; keeping it",
                plan[i].version.project_id,
                plan[i].version.version_number,
                target.loader_version.unwrap_or_default()
            );
        }
    }
    for _ in 0..plan.len() * 2 + 4 {
        let Some(i) = victim(&facts, &others, owned) else {
            break;
        };
        let project = plan[i].version.project_id.clone();
        let planned_rest: Vec<&InstalledMod> = facts
            .iter()
            .enumerate()
            .filter(|(j, _)| *j != i)
            .filter_map(|(_, f)| f.as_ref())
            .collect();
        match alternative(
            &project,
            &plan[i].version.id,
            &planned_rest,
            (&others, owned),
            target,
            source,
            inspect,
        ) {
            Some((version, f)) => {
                log::info!(
                    "{project}: using {} instead of {} (declared incompatibilities)",
                    version.version_number,
                    plan[i].version.version_number
                );
                plan[i].version = version;
                facts[i] = Some(f);
            }
            None => {
                // The mod that is broken goes, the one that declares the break stays.
                let Some(fi) = facts[i].clone() else { break };
                // No other version of this one runs with what it needs: before leaving it
                // out, the mod it needs may have another version that does.
                let held_back = (0..facts.len())
                    .find(|&j| j != i && facts[j].as_ref().is_some_and(|f| unmet(&fi, f)));
                if let Some(j) = held_back {
                    let project = plan[j].version.project_id.clone();
                    let planned_rest: Vec<&InstalledMod> = facts
                        .iter()
                        .enumerate()
                        .filter(|(k, _)| *k != j)
                        .filter_map(|(_, f)| f.as_ref())
                        .collect();
                    if let Some((version, f)) = alternative(
                        &project,
                        &plan[j].version.id,
                        &planned_rest,
                        (&others, owned),
                        target,
                        source,
                        inspect,
                    ) {
                        log::info!(
                            "{project}: using {} instead of {} (a mod needs it)",
                            version.version_number,
                            plan[j].version.version_number
                        );
                        plan[j].version = version;
                        facts[j] = Some(f);
                        continue;
                    }
                }
                // Only a jar the launcher put there needs a version of it this entry can't
                // be (or it needs one this entry can't be): the update is not made, what is
                // installed stays.
                if !others.iter().any(|o| declares(o, &fi) || declares(&fi, o))
                    && !facts.iter().enumerate().any(|(j, f)| {
                        j != i
                            && f.as_ref()
                                .is_some_and(|f| clashes(&fi, f) || clashes(f, &fi))
                    })
                    && others
                        .iter()
                        .any(|o| owns(owned, o) && (unmet(&fi, o) || unmet(o, &fi)))
                {
                    log::info!(
                        "{}: kept as installed (another mod of the set doesn't fit its update)",
                        plan[i].version.project_id
                    );
                    plan.remove(i);
                    facts.remove(i);
                    continue;
                }
                // An installed jar declares the break against this entry: only this entry
                // goes (it stays the one that is broken; what it declares stays too).
                let blocker = others.iter().find(|o| declares(o, &fi)).cloned();
                let mut gone: Vec<usize> = if blocker.is_some() {
                    vec![i]
                } else {
                    (0..facts.len())
                        .filter(|&j| j != i)
                        .filter(|&j| facts[j].as_ref().is_some_and(|f| declares(&fi, f)))
                        .collect()
                };
                // Nothing it declares against: it needs a version of a planned mod it can't
                // have, and no version of it runs with that one. It is the one left out (the
                // mod it needs stays).
                let needed = if gone.is_empty() && !others.iter().any(|o| declares(&fi, o)) {
                    facts
                        .iter()
                        .enumerate()
                        .filter(|(j, _)| *j != i)
                        .find_map(|(_, f)| f.as_ref().filter(|f| unmet(&fi, f)).cloned())
                } else {
                    None
                };
                if needed.is_some() {
                    gone = vec![i];
                }
                let by_mod = blocker.clone().or(needed).unwrap_or_else(|| fi.clone());
                for &j in &gone {
                    if let Some(f) = &facts[j] {
                        let project = plan[j].version.project_id.clone();
                        dropped.push(Dropped {
                            id: f.id.clone(),
                            by: by_mod.id.clone(),
                            project: Some(project.clone()),
                            by_mod: by_mod.clone(),
                            needed_by: (0..facts.len())
                                .filter(|k| !gone.contains(k))
                                .filter(|&k| {
                                    plan[k].version.dependencies.iter().any(|d| {
                                        d.dependency_type == "required"
                                            && d.project_id.as_deref() == Some(project.as_str())
                                    })
                                })
                                .map(|k| {
                                    facts[k]
                                        .as_ref()
                                        .map_or(plan[k].version.project_id.clone(), |f| {
                                            f.id.clone()
                                        })
                                })
                                .collect(),
                        });
                    }
                }
                if blocker.is_none() {
                    for o in others.iter().filter(|o| declares(&fi, o)) {
                        dropped.push(Dropped {
                            id: o.id.clone(),
                            by: fi.id.clone(),
                            project: None,
                            by_mod: fi.clone(),
                            needed_by: Vec::new(),
                        });
                    }
                    others.retain(|o| !declares(&fi, o));
                }
                gone.sort_unstable_by(|a, b| b.cmp(a));
                for j in gone {
                    log::warn!(
                        "{}: no version fits with it; leaving it out",
                        plan[j].version.project_id
                    );
                    plan.remove(j);
                    facts.remove(j);
                }
            }
        }
    }
    dropped
}

/// The plan entry to move: one that declares a break against something else in the set, or one
/// broken by a jar in the folder.
fn victim(
    facts: &[Option<InstalledMod>],
    others: &[InstalledMod],
    owned: &[String],
) -> Option<usize> {
    (0..facts.len()).find(|&i| {
        let Some(fi) = &facts[i] else { return false };
        let planned = facts.iter().enumerate().filter(|(j, _)| *j != i);
        planned
            .clone()
            .any(|(_, f)| f.as_ref().is_some_and(|f| clashes(fi, f)))
            || others.iter().any(|o| {
                declares(fi, o)
                    || declares(o, fi)
                    || (owns(owned, o) && (unmet(fi, o) || unmet(o, fi)))
            })
    })
}

/// Did the launcher put this jar there?
fn owns(owned: &[String], jar: &InstalledMod) -> bool {
    owned.contains(&jar.file)
}

/// The best other version of `project` that fits with `rest`.
fn alternative(
    project: &str,
    current: &str,
    planned: &[&InstalledMod],
    (others, owned): (&[InstalledMod], &[String]),
    target: Target,
    source: &dyn VersionSource,
    inspect: &dyn Inspect,
) -> Option<(Version, InstalledMod)> {
    let versions = source.project_versions(project).ok()?;
    // The first version that fits the rest; one that also fits the Fabric Loader is preferred
    // over it (and over any newer one that doesn't).
    let mut fallback = None;
    for v in modrinth::ranked_versions(&versions, target.loaders, target.game_version)
        .into_iter()
        .filter(|v| v.id != current)
        .take(MAX_CANDIDATES)
    {
        let Some(f) = inspect.facts(v) else { continue };
        // Needed versions are only judged among the planned mods, never against a jar
        // the player has.
        let fits = planned.iter().all(|r| !clashes(&f, r) && !clashes(r, &f))
            && others.iter().all(|r| {
                !declares(&f, r)
                    && !declares(r, &f)
                    && !(owns(owned, r) && (unmet(&f, r) || unmet(r, &f)))
            });
        if !fits {
            continue;
        }
        if !needs_other_loader(&f, target.loader_version) {
            return Some((v.clone(), f));
        }
        fallback.get_or_insert((v.clone(), f));
    }
    fallback
}

// ------------------------------------------------------------- production

#[derive(Serialize, Deserialize, Clone)]
struct Cached {
    id: String,
    version: String,
    breaks: Vec<(String, Vec<String>)>,
    depends: Vec<(String, Vec<String>)>,
}

/// Reads jars from the mods folder, or downloads the candidate once; answers are kept in
/// `cache` (by Modrinth version id) so later launches don't fetch again.
pub(super) struct JarFacts {
    mods_dir: PathBuf,
    cache_path: PathBuf,
    cache: Mutex<HashMap<String, Cached>>,
}

impl JarFacts {
    pub(super) fn new(mods_dir: &Path) -> Self {
        let cache_path = mods_dir
            .parent()
            .unwrap_or(mods_dir)
            .join(".arctic")
            .join("mod-facts.json");
        let cache = std::fs::read_to_string(&cache_path)
            .ok()
            .and_then(|t| serde_json::from_str(&t).ok())
            .unwrap_or_default();
        Self {
            mods_dir: mods_dir.to_path_buf(),
            cache_path,
            cache: Mutex::new(cache),
        }
    }

    fn write_cache(&self) {
        let Ok(cache) = self.cache.lock() else { return };
        if let Some(dir) = self.cache_path.parent()
            && std::fs::create_dir_all(dir).is_ok()
            && let Ok(text) = serde_json::to_string(&*cache)
        {
            let _ = std::fs::write(&self.cache_path, text);
            // The cache this one replaced (it had no `depends`).
            let _ = std::fs::remove_file(dir.join("mod-breaks.json"));
        }
    }

    fn read(&self, version: &Version) -> Option<InstalledMod> {
        let file = version.primary_file()?;
        let local = self.mods_dir.join(&file.filename);
        if local.is_file() {
            return crash_conflicts::read_jar(&local);
        }
        let dir = tempfile::Builder::new()
            .prefix(".arctic-inspect-")
            .tempdir_in(self.cache_path.parent()?)
            .or_else(|_| tempfile::tempdir())
            .ok()?;
        let dest = dir.path().join("candidate.jar");
        let job = crate::net::DownloadJob {
            url: file.url.clone(),
            dest: dest.clone(),
            sha1: file.hashes.sha1.clone(),
            md5: None,
            size: file.size,
            lzma: None,
        };
        if let Err(e) = crate::net::download_all("Checking mods", vec![job], &|_| {}) {
            log::warn!("couldn't inspect {}: {e}", version.version_number);
            return None;
        }
        crash_conflicts::read_jar(&dest)
    }
}

impl Inspect for JarFacts {
    fn save(&self) {
        self.write_cache();
    }

    fn facts(&self, version: &Version) -> Option<InstalledMod> {
        let from = |c: Cached| InstalledMod {
            id: c.id,
            version: c.version,
            breaks: c.breaks,
            depends: c.depends,
            ..Default::default()
        };
        if let Some(c) = self.cache.lock().ok()?.get(&version.id).cloned() {
            return Some(from(c));
        }
        let jar = self.read(version)?;
        let cached = Cached {
            id: jar.id,
            version: jar.version,
            breaks: jar.breaks,
            depends: jar.depends,
        };
        self.cache
            .lock()
            .ok()?
            .insert(version.id.clone(), cached.clone());
        Some(from(cached))
    }
}

#[cfg(test)]
mod tests {
    use serde_json::json;

    use super::*;
    use crate::Result;

    struct Fake(Vec<Version>);

    impl VersionSource for Fake {
        fn project_versions(&self, project_id: &str) -> Result<Vec<Version>> {
            Ok(self
                .0
                .iter()
                .filter(|v| v.project_id == project_id)
                .cloned()
                .collect())
        }
        fn version(&self, id: &str) -> Result<Version> {
            Ok(self.0.iter().find(|v| v.id == id).cloned().unwrap())
        }
    }

    /// Facts by Modrinth version id.
    struct Jars(HashMap<String, InstalledMod>);

    impl Inspect for Jars {
        fn facts(&self, v: &Version) -> Option<InstalledMod> {
            self.0.get(&v.id).cloned()
        }
    }

    const TARGET: Target = Target {
        loaders: &["fabric"],
        game_version: "26.3",
        loader_name: "Fabric",
        loader_version: None,
    };

    fn version(id: &str, project: &str, date: &str, kind: &str) -> Version {
        serde_json::from_value(json!({
            "id": id, "project_id": project, "version_number": id,
            "version_type": kind, "date_published": date,
            "game_versions": ["26.3"], "loaders": ["fabric"],
            "files": [{"url": "https://cdn/x.jar", "filename": format!("{id}.jar"),
                       "primary": true, "size": 1, "hashes": {"sha1": "00"}}],
            "dependencies": [],
        }))
        .unwrap()
    }

    fn jar(id: &str, ver: &str, breaks: &[(&str, &str)]) -> InstalledMod {
        InstalledMod {
            id: id.into(),
            version: ver.into(),
            breaks: breaks
                .iter()
                .map(|(o, r)| ((*o).into(), vec![(*r).into()]))
                .collect(),
            ..Default::default()
        }
    }

    fn planned(v: &Version) -> Planned {
        Planned {
            version: v.clone(),
            dependency: false,
        }
    }

    /// Sodium 0.9.3 breaks iris <=1.12.0; 0.9.2 breaks iris <=1.11.2; a beta that also breaks.
    fn sodium_world(iris: &str) -> (Fake, Jars, Vec<Version>) {
        let s3 = version("s093", "sodium", "2026-11-20T00:00:00Z", "release");
        let s2 = version("s092", "sodium", "2026-11-10T00:00:00Z", "release");
        let sb = version("s094b", "sodium", "2026-11-25T00:00:00Z", "beta");
        let i = version("iris", "iris", "2026-11-15T00:00:00Z", "release");
        let jars = Jars(HashMap::from([
            (
                "s093".into(),
                jar("sodium", "0.9.3+mc26.3", &[("iris", "<=1.12.0")]),
            ),
            (
                "s092".into(),
                jar("sodium", "0.9.2+mc26.3", &[("iris", "<=1.11.2")]),
            ),
            (
                "s094b".into(),
                jar("sodium", "0.9.4-beta.2+mc26.3", &[("iris", "<=1.12.0")]),
            ),
            ("iris".into(), jar("iris", &format!("{iris}+mc26.3"), &[])),
        ]));
        (Fake(vec![s3.clone(), s2, sb, i.clone()]), jars, vec![s3, i])
    }

    fn picked(plan: &[Planned]) -> Vec<&str> {
        plan.iter().map(|p| p.version.id.as_str()).collect()
    }

    #[test]
    fn sodium_is_moved_off_the_build_that_breaks_the_planned_iris() {
        let (source, jars, start) = sodium_world("1.11.7");
        let mut plan: Vec<_> = start.iter().map(planned).collect();
        settle(&mut plan, &[], TARGET, &source, &jars);
        assert_eq!(picked(&plan), ["s092", "iris"]);
    }

    #[test]
    fn newer_iris_outside_the_range_keeps_the_newest_sodium() {
        let (source, jars, start) = sodium_world("1.12.1");
        let mut plan: Vec<_> = start.iter().map(planned).collect();
        settle(&mut plan, &[], TARGET, &source, &jars);
        assert_eq!(picked(&plan), ["s093", "iris"]);
    }

    #[test]
    fn installed_iris_swaps_a_downloaded_sodium() {
        let (source, jars, start) = sodium_world("1.11.7");
        let mut plan = vec![planned(&start[0])];
        // Sodium 0.9.3 is what is on disk; Iris is a player's jar (and Sodium's old jar is replaced).
        let installed = [
            jar("sodium", "0.9.3+mc26.3", &[("iris", "<=1.12.0")]),
            jar("iris", "1.11.7+mc26.3", &[]),
        ];
        settle(&mut plan, &installed, TARGET, &source, &jars);
        assert_eq!(picked(&plan), ["s092"]);
    }

    #[test]
    fn a_mod_that_breaks_the_installed_one_is_moved_too() {
        // The installed jar declares the break, the planned one is the victim.
        let new = version("b2", "beta", "2026-02-01T00:00:00Z", "release");
        let old = version("b1", "beta", "2026-01-01T00:00:00Z", "release");
        let jars = Jars(HashMap::from([
            ("b2".into(), jar("beta", "2.0.0", &[])),
            ("b1".into(), jar("beta", "1.0.0", &[])),
        ]));
        let installed = [jar("alpha", "1.0.0", &[("beta", ">=2.0.0")])];
        let mut plan = vec![planned(&new)];
        settle(&mut plan, &installed, TARGET, &Fake(vec![new, old]), &jars);
        assert_eq!(picked(&plan), ["b1"]);
    }

    #[test]
    fn generic_pair_and_unavoidable_break() {
        let a2 = version("a2", "a", "2026-02-01T00:00:00Z", "release");
        let a1 = version("a1", "a", "2026-01-01T00:00:00Z", "release");
        let b = version("b", "b", "2026-01-01T00:00:00Z", "release");
        let jars = Jars(HashMap::from([
            ("a2".into(), jar("a", "2.0", &[("b", "*")])),
            ("a1".into(), jar("a", "1.0", &[("b", "<1.0")])),
            ("b".into(), jar("b", "1.5", &[])),
        ]));
        let source = Fake(vec![a2.clone(), a1, b.clone()]);
        let mut plan = vec![planned(&a2), planned(&b)];
        settle(&mut plan, &[], TARGET, &source, &jars);
        assert_eq!(picked(&plan), ["a1", "b"]);

        // Every version of `a` breaks `b`: `b` is left out, `a` stays.
        let source = Fake(vec![a2.clone(), b.clone()]);
        let mut plan = vec![planned(&a2), planned(&b)];
        let dropped = settle(&mut plan, &[], TARGET, &source, &jars);
        assert_eq!(picked(&plan), ["a2"]);
        assert_eq!(dropped.len(), 1);
        assert_eq!(dropped[0].id, "b");
    }

    /// Sodium 0.9.3 (release) breaks iris <=1.12.0; Modrinth only has Iris 1.11.5-1.11.7 here.
    fn real_world(betas: &[(&str, &str)]) -> (Fake, Jars, Vec<Planned>) {
        let s3 = version("s093", "sodium", "2026-11-20T00:00:00Z", "release");
        let mut versions = vec![s3.clone()];
        let mut jars = HashMap::from([(
            "s093".to_owned(),
            jar("sodium", "0.9.3+mc26.3", &[("iris", "<=1.12.0")]),
        )]);
        for (n, (id, breaks)) in betas.iter().enumerate() {
            versions.push(version(
                id,
                "sodium",
                &format!("2026-11-2{}T00:00:00Z", n + 1),
                "beta",
            ));
            let ranges: &[(&str, &str)] = if breaks.is_empty() {
                &[]
            } else {
                &[("iris", breaks)]
            };
            jars.insert((*id).to_owned(), jar("sodium", id, ranges));
        }
        let mut plan = vec![planned(&s3)];
        for (id, v) in [("i5", "1.11.5"), ("i6", "1.11.6"), ("i7", "1.11.7")] {
            let iv = version(id, "iris", "2026-11-15T00:00:00Z", "release");
            jars.insert(id.to_owned(), jar("iris", v, &[]));
            versions.push(iv.clone());
            if id == "i7" {
                plan.push(planned(&iv));
            }
        }
        (Fake(versions), Jars(jars), plan)
    }

    #[test]
    fn sodium_093_with_only_old_iris_falls_back_to_an_older_sodium_beta() {
        // 0.9.4 betas declare the break too, an older beta does not.
        let (source, jars, mut plan) = real_world(&[("s094b2", "<=1.12.0"), ("s092b", "")]);
        let dropped = settle(&mut plan, &[], TARGET, &source, &jars);
        assert_eq!(picked(&plan), ["s092b", "i7"]);
        assert!(dropped.is_empty());
    }

    #[test]
    fn sodium_093_with_only_old_iris_drops_iris_when_every_sodium_breaks_it() {
        let (source, jars, mut plan) =
            real_world(&[("s094b1", "<=1.12.0"), ("s094b2", "<=1.12.0")]);
        let dropped = settle(&mut plan, &[], TARGET, &source, &jars);
        assert_eq!(picked(&plan), ["s093"]);
        assert_eq!(dropped.len(), 1);
        assert_eq!(
            (dropped[0].id.as_str(), dropped[0].by.as_str()),
            ("iris", "sodium")
        );
        assert_eq!(dropped[0].project.as_deref(), Some("iris"));
        assert_eq!(dropped[0].by_mod.version, "0.9.3+mc26.3");
    }

    #[test]
    fn an_installed_iris_jar_is_dropped_too_and_never_pinned() {
        let (source, jars, plan) = real_world(&[("s094b1", "<=1.12.0")]);
        let mut plan = vec![plan[0].clone()];
        let installed = [jar("iris", "1.11.7+mc26.3", &[])];
        let dropped = settle(&mut plan, &installed, TARGET, &source, &jars);
        assert_eq!(picked(&plan), ["s093"]);
        assert_eq!(dropped.len(), 1);
        assert_eq!(
            (dropped[0].id.as_str(), dropped[0].project.clone()),
            ("iris", None)
        );
    }

    #[test]
    fn an_entry_broken_by_an_installed_jar_goes_alone_not_the_mods_it_declares_against() {
        // `a` declares a break against planned `b`, and the installed `alpha` breaks `a`.
        let a = version("a", "a", "2026-01-01T00:00:00Z", "release");
        let b = version("b", "b", "2026-01-01T00:00:00Z", "release");
        let jars = Jars(HashMap::from([
            ("a".into(), jar("a", "1.0", &[("b", "*")])),
            ("b".into(), jar("b", "1.0", &[])),
        ]));
        let installed = [jar("alpha", "1.0", &[("a", "*")])];
        let mut plan = vec![planned(&a), planned(&b)];
        let dropped = settle(
            &mut plan,
            &installed,
            TARGET,
            &Fake(vec![a.clone(), b.clone()]),
            &jars,
        );
        assert_eq!(picked(&plan), ["b"]);
        assert_eq!(dropped.len(), 1);
        assert_eq!(
            (dropped[0].id.as_str(), dropped[0].by.as_str()),
            ("a", "alpha")
        );
    }

    #[test]
    fn dropping_an_entry_names_the_planned_mods_that_require_it() {
        let a = version("a", "a", "2026-01-01T00:00:00Z", "release");
        let mut c = version("c", "c", "2026-01-01T00:00:00Z", "release");
        c.dependencies = serde_json::from_value(json!([
            {"project_id": "a", "dependency_type": "required"}
        ]))
        .unwrap();
        let b = version("b", "b", "2026-01-01T00:00:00Z", "release");
        let jars = Jars(HashMap::from([
            ("a".into(), jar("a", "1.0", &[])),
            ("b".into(), jar("b", "1.0", &[("a", "*")])),
            ("c".into(), jar("c", "1.0", &[])),
        ]));
        let mut plan = vec![planned(&a), planned(&b), planned(&c)];
        let dropped = settle(&mut plan, &[], TARGET, &Fake(vec![a, b, c]), &jars);
        assert_eq!(picked(&plan), ["b", "c"]);
        assert_eq!(dropped[0].needed_by, ["c"]);
    }

    fn needs(mut m: InstalledMod, id: &str, range: &str) -> InstalledMod {
        m.depends.push((id.into(), vec![range.into()]));
        m
    }

    /// Modrinth versions of Sodium (0.9.2, and 0.9.3 when `new_sodium`) and of Iris (1.11.7, and
    /// 1.12.3 when `new_iris`, which needs Sodium >=0.9.3).
    fn iris_world(new_sodium: bool, new_iris: bool) -> (Fake, Jars) {
        let mut versions = vec![
            version("s092", "sodium", "2026-11-10T00:00:00Z", "release"),
            version("i1117", "iris", "2026-11-01T00:00:00Z", "release"),
        ];
        let mut jars = HashMap::from([
            ("s092".to_owned(), jar("sodium", "0.9.2+mc26.3", &[])),
            ("i1117".to_owned(), jar("iris", "1.11.7+mc26.3", &[])),
        ]);
        if new_sodium {
            versions.push(version("s093", "sodium", "2026-11-20T00:00:00Z", "release"));
            jars.insert("s093".into(), jar("sodium", "0.9.3+mc26.3", &[]));
        }
        if new_iris {
            versions.push(version("i1123", "iris", "2026-11-25T00:00:00Z", "release"));
            jars.insert(
                "i1123".into(),
                needs(jar("iris", "1.12.3+mc26.3", &[]), "sodium", ">=0.9.3"),
            );
        }
        (Fake(versions), Jars(jars))
    }

    fn plan_of(source: &Fake, ids: &[&str]) -> Vec<Planned> {
        ids.iter()
            .map(|id| planned(source.0.iter().find(|v| v.id == *id).unwrap()))
            .collect()
    }

    #[test]
    fn an_unmet_depends_range_is_a_clash_but_soft_and_unreadable_ones_are_not() {
        let sodium = jar("sodium", "0.9.2+mc26.3", &[]);
        let iris = needs(jar("iris", "1.12.3", &[]), "sodium", ">=0.9.3");
        assert!(unmet(&iris, &sodium) && clashes(&iris, &sodium));
        assert!(!unmet(&sodium, &iris));
        assert!(!unmet(&iris, &jar("sodium", "0.9.3+mc26.3", &[])));
        // A range that can't be read, or a mod that isn't there, holds nothing back.
        assert!(!unmet(&iris, &jar("sodium", "snapshot", &[])));
        assert!(!unmet(&iris, &jar("other", "0.1", &[])));
    }

    #[test]
    fn iris_that_needs_a_newer_sodium_does_not_go_in_alone() {
        // Only Sodium 0.9.2 exists: Iris 1.12.3 is not planned next to it, 1.11.7 is.
        let (source, jars) = iris_world(false, true);
        let mut plan = plan_of(&source, &["s092", "i1123"]);
        let dropped = settle(&mut plan, &[], TARGET, &source, &jars);
        assert_eq!(picked(&plan), ["s092", "i1117"]);
        assert!(dropped.is_empty());
    }

    #[test]
    fn iris_and_sodium_move_together_when_both_have_a_newer_build() {
        let (source, jars) = iris_world(true, true);
        let mut plan = plan_of(&source, &["s093", "i1123"]);
        settle(&mut plan, &[], TARGET, &source, &jars);
        assert_eq!(picked(&plan), ["s093", "i1123"]);
    }

    /// Crash #1221, retarget to 26.1.2: Sodium 0.9.4 breaks iris <=1.11.4 and 1.11.4 is the newest
    /// Iris there, so Sodium moves to 0.9.2 and Iris stays, whatever order the plan came in.
    #[test]
    fn sodium_moves_off_the_newest_iris_in_either_plan_order() {
        let s4 = version("s094", "sodium", "2026-12-01T00:00:00Z", "release");
        let s2 = version("s092", "sodium", "2026-11-10T00:00:00Z", "release");
        let iris = version("i1114", "iris", "2026-11-15T00:00:00Z", "release");
        let jars = Jars(HashMap::from([
            (
                "s094".into(),
                jar("sodium", "0.9.4+mc26.1.2", &[("iris", "<=1.11.4")]),
            ),
            (
                "s092".into(),
                jar("sodium", "0.9.2+mc26.1.2", &[("iris", "<=1.11.3")]),
            ),
            (
                "i1114".into(),
                needs(jar("iris", "1.11.4+mc26.1.2", &[]), "sodium", ">=0.9.0"),
            ),
        ]));
        let source = Fake(vec![s4.clone(), s2, iris.clone()]);
        for order in [[&s4, &iris], [&iris, &s4]] {
            let mut plan: Vec<_> = order.iter().map(|v| planned(v)).collect();
            let dropped = settle(&mut plan, &[], TARGET, &source, &jars);
            assert!(dropped.is_empty(), "{dropped:?}");
            let mut got = picked(&plan);
            got.sort_unstable();
            assert_eq!(got, ["i1114", "s092"]);
        }
    }

    #[test]
    fn a_broken_pair_is_repaired_with_the_older_iris_or_the_newer_sodium() {
        // Sodium 0.9.2 + Iris 1.12.3 (the crash): Iris 1.11.7 exists, it is the pair.
        let (source, jars) = iris_world(true, true);
        let mut plan = plan_of(&source, &["s092", "i1123"]);
        settle(&mut plan, &[], TARGET, &source, &jars);
        assert_eq!(picked(&plan), ["s092", "i1117"]);

        // No older Iris to fall back to: Sodium moves up instead and Iris stays.
        let (mut source, jars) = iris_world(true, true);
        source.0.retain(|v| v.id != "i1117");
        let mut plan = plan_of(&source, &["s092", "i1123"]);
        let dropped = settle(&mut plan, &[], TARGET, &source, &jars);
        assert_eq!(picked(&plan), ["s093", "i1123"]);
        assert!(dropped.is_empty());

        // Nothing fits: Iris is left out, naming Sodium, and Sodium stays.
        let (mut source, jars) = iris_world(false, true);
        source.0.retain(|v| v.id != "i1117");
        let mut plan = plan_of(&source, &["s092", "i1123"]);
        let dropped = settle(&mut plan, &[], TARGET, &source, &jars);
        assert_eq!(picked(&plan), ["s092"]);
        assert_eq!(dropped.len(), 1);
        assert_eq!(
            (dropped[0].id.as_str(), dropped[0].by.as_str()),
            ("iris", "sodium")
        );
    }

    #[test]
    fn a_jar_the_player_has_is_never_judged_for_its_depends() {
        let (source, jars) = iris_world(false, true);
        let mut plan = plan_of(&source, &["i1123"]);
        // The player's own Sodium 0.9.2 isn't in the plan: Iris stays as planned.
        let installed = [jar("sodium", "0.9.2+mc26.3", &[])];
        settle(&mut plan, &installed, TARGET, &source, &jars);
        assert_eq!(picked(&plan), ["i1123"]);
    }

    #[test]
    fn saving_the_facts_removes_the_cache_file_it_replaced() {
        let game = tempfile::tempdir().unwrap();
        let mods = game.path().join("mods");
        std::fs::create_dir_all(&mods).unwrap();
        let old = game.path().join(".arctic").join("mod-breaks.json");
        std::fs::create_dir_all(old.parent().unwrap()).unwrap();
        std::fs::write(&old, "{}").unwrap();
        JarFacts::new(&mods).save();
        assert!(!old.exists());
        assert!(old.with_file_name("mod-facts.json").is_file());
    }

    /// Crash #1221, Iris 26.3 -> 26.1.2 with Sodium, Sodium Extra and Reese's tracked: Iris 1.11.4
    /// pins Sodium 0.9.2, which a tracked Sodium used to hide, so Sodium stayed at 0.9.4 (which
    /// breaks Iris 1.11.4) and Iris was dropped. Moving mods now follow the pin.
    #[test]
    fn retarget_switches_iris_with_tracked_sodium_and_its_dependents() {
        use crate::mods::{not_moving, plan_many_with};
        let dep = |p: &str, v: Option<&str>| json!({"project_id": p, "version_id": v, "dependency_type": "required"});
        let with = |mut v: Version, deps: serde_json::Value| {
            v.dependencies = serde_json::from_value(deps).unwrap();
            v
        };
        let iris = with(
            version("i1114", "iris", "2026-11-15T00:00:00Z", "release"),
            json!([dep("sodium", Some("s092"))]),
        );
        let s4 = version("s094", "sodium", "2026-12-01T00:00:00Z", "release");
        let s2 = version("s092", "sodium", "2026-11-10T00:00:00Z", "release");
        let extra6 = with(
            version("e096", "extra", "2026-12-02T00:00:00Z", "release"),
            json!([dep("sodium", None)]),
        );
        let extra5 = with(
            version("e095", "extra", "2026-11-12T00:00:00Z", "release"),
            json!([dep("sodium", None)]),
        );
        let reese = with(
            version("r229", "reese", "2026-12-03T00:00:00Z", "release"),
            json!([dep("sodium", None)]),
        );
        let reese6 = with(
            version("r226", "reese", "2026-11-13T00:00:00Z", "release"),
            json!([dep("sodium", None)]),
        );
        let jars = Jars(HashMap::from([
            (
                "s094".into(),
                jar("sodium", "0.9.4+mc26.1.2", &[("iris", "<=1.11.4")]),
            ),
            (
                "s092".into(),
                jar("sodium", "0.9.2+mc26.1.2", &[("iris", "<=1.11.3")]),
            ),
            (
                "i1114".into(),
                needs(jar("iris", "1.11.4+mc26.1.2", &[]), "sodium", ">=0.9.0"),
            ),
            (
                "e096".into(),
                needs(
                    jar("sodium-extra", "0.9.6", &[]),
                    "sodium",
                    "0.9.4+mc26.1.2",
                ),
            ),
            (
                "e095".into(),
                needs(
                    jar("sodium-extra", "0.9.5", &[]),
                    "sodium",
                    "0.9.2+mc26.1.2",
                ),
            ),
            (
                "r229".into(),
                needs(jar("reeses", "2.2.9", &[]), "sodium", "0.9.4+mc26.1.2"),
            ),
            (
                "r226".into(),
                needs(jar("reeses", "2.2.6", &[]), "sodium", "0.9.2+mc26.1.2"),
            ),
        ]));
        let mut all = vec![iris, s4, s2, extra6, extra5, reese, reese6];
        for v in &mut all {
            v.game_versions = vec!["26.1.2".into()];
        }
        let source = Fake(all);
        let target = Target {
            game_version: "26.1.2",
            ..TARGET
        };
        let roots = ["iris", "sodium", "extra", "reese"];
        let tracked: std::collections::HashSet<String> =
            roots.iter().map(|p| (*p).to_owned()).collect();
        let dir = tempfile::tempdir().unwrap();
        let installed = not_moving(tracked, &roots);
        assert!(installed.is_empty());
        let (plan, failed, dropped) =
            plan_many_with(&roots, target, &installed, &[], dir.path(), &source, &jars);
        assert!(
            failed.is_empty() && dropped.is_empty(),
            "{failed:?} {dropped:?}"
        );
        let mut got = picked(&plan);
        got.sort_unstable();
        assert_eq!(got, ["e095", "i1114", "r226", "s092"]);
    }

    /// Fabric Language Kotlin builds: the newest needs Fabric Loader 0.19.5 (crash #1239).
    fn kotlin_world(newest_beta: bool) -> (Fake, Jars, Version) {
        let kind = if newest_beta { "beta" } else { "release" };
        let new = version("k14", "kotlin", "2026-12-01T00:00:00Z", kind);
        let old = version("k13", "kotlin", "2026-11-01T00:00:00Z", "release");
        let needs = |ver: &str, loader: &str| {
            let mut m = jar("fabric-language-kotlin", ver, &[]);
            m.depends = vec![("fabricloader".into(), vec![loader.into()])];
            m
        };
        let jars = Jars(HashMap::from([
            ("k14".into(), needs("1.14.4+kotlin.2.5.0", ">=0.19.5")),
            ("k13".into(), needs("1.13.9+kotlin.2.3.0", ">=0.18.0")),
        ]));
        (Fake(vec![new.clone(), old]), jars, new)
    }

    fn with_loader(loader: Option<&'static str>) -> Target<'static> {
        Target {
            loader_version: loader,
            ..TARGET
        }
    }

    #[test]
    fn a_version_that_needs_a_newer_fabric_loader_is_replaced_by_the_newest_that_fits() {
        let (source, jars, new) = kotlin_world(false);
        let mut plan = vec![planned(&new)];
        settle(&mut plan, &[], with_loader(Some("0.19.2")), &source, &jars);
        assert_eq!(picked(&plan), ["k13"]);
    }

    #[test]
    fn the_newest_version_stays_when_the_loader_is_new_enough_or_unknown() {
        for loader in [Some("0.19.5"), Some("0.20.0"), None] {
            let (source, jars, new) = kotlin_world(false);
            let mut plan = vec![planned(&new)];
            settle(&mut plan, &[], with_loader(loader), &source, &jars);
            assert_eq!(picked(&plan), ["k14"], "{loader:?}");
        }
    }

    #[test]
    fn when_no_version_fits_the_loader_the_plan_is_kept() {
        let (source, jars, new) = kotlin_world(false);
        let mut plan = vec![planned(&new)];
        settle(&mut plan, &[], with_loader(Some("0.10.0")), &source, &jars);
        assert_eq!(picked(&plan), ["k14"]);
    }
}
