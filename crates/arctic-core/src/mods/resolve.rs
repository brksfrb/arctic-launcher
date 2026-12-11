//! Required-dependency resolution, independent of the network.
//!
//! The resolver talks to a [`VersionSource`]; production uses Modrinth,
//! tests use an in-memory table.

use std::cell::RefCell;
use std::collections::{HashMap, HashSet, VecDeque};

use super::modrinth::{self, Version};
use crate::{Error, Result};

/// Where versions come from.
pub(super) trait VersionSource {
    /// Versions of `project_id` (may be pre-filtered by the source).
    fn project_versions(&self, project_id: &str) -> Result<Vec<Version>>;
    /// One specific version.
    fn version(&self, version_id: &str) -> Result<Version>;
}

/// The live Modrinth API, filtered to one loader and game version.
pub(super) struct Modrinth<'a> {
    pub loaders: &'a [&'a str],
    pub game_version: &'a str,
}

impl VersionSource for Modrinth<'_> {
    fn project_versions(&self, project_id: &str) -> Result<Vec<Version>> {
        modrinth::project_versions(project_id, self.loaders, self.game_version)
    }

    fn version(&self, version_id: &str) -> Result<Version> {
        modrinth::version(version_id)
    }
}

/// Modrinth lookups shared by one confirmed install, including all of its
/// selected roots and their required dependencies.
#[derive(Default)]
pub struct BatchResolver {
    versions: RefCell<HashMap<String, Version>>,
    projects: RefCell<HashMap<ProjectVersions, Vec<Version>>>,
}

#[derive(PartialEq, Eq, Hash)]
struct ProjectVersions {
    project: String,
    loaders: Vec<String>,
    game: String,
}

impl BatchResolver {
    pub fn new(version_ids: &[&str]) -> Self {
        let mut versions = HashMap::new();
        for chunk in version_ids.chunks(40) {
            // Fall back to an individual lookup when the API omits a version or
            // a bulk fetch fails. Keep the ordinary per-item error reporting.
            if let Ok(found) = modrinth::versions(chunk) {
                versions.extend(
                    found
                        .into_iter()
                        .map(|version| (version.id.clone(), version)),
                );
            }
        }
        Self {
            versions: RefCell::new(versions),
            ..Self::default()
        }
    }

    pub(super) fn version(&self, id: &str) -> Result<Version> {
        self.cached_version(id, || modrinth::version(id))
    }

    fn cached_version(&self, id: &str, fetch: impl FnOnce() -> Result<Version>) -> Result<Version> {
        if let Some(version) = self.versions.borrow().get(id) {
            return Ok(version.clone());
        }
        let version = fetch()?;
        self.versions
            .borrow_mut()
            .insert(id.to_owned(), version.clone());
        Ok(version)
    }
}

pub(super) struct CachedSource<'a> {
    pub batch: &'a BatchResolver,
    pub target: Target<'a>,
    pub source: &'a dyn VersionSource,
}

impl VersionSource for CachedSource<'_> {
    fn project_versions(&self, project: &str) -> Result<Vec<Version>> {
        let key = ProjectVersions {
            project: project.to_owned(),
            loaders: self
                .target
                .loaders
                .iter()
                .map(|loader| (*loader).to_owned())
                .collect(),
            game: self.target.game_version.to_owned(),
        };
        if let Some(versions) = self.batch.projects.borrow().get(&key) {
            return Ok(versions.clone());
        }
        let versions = self.source.project_versions(project)?;
        self.batch
            .projects
            .borrow_mut()
            .insert(key, versions.clone());
        Ok(versions)
    }

    fn version(&self, id: &str) -> Result<Version> {
        self.batch.cached_version(id, || self.source.version(id))
    }
}

/// What the instance runs.
#[derive(Debug, Clone, Copy)]
pub(super) struct Target<'a> {
    pub loaders: &'a [&'a str],
    pub game_version: &'a str,
    pub loader_name: &'a str,
}

/// A version chosen for installation.
#[derive(Debug, Clone)]
pub(super) struct Planned {
    pub version: Version,
    /// Pulled in as someone else's required dependency.
    pub dependency: bool,
}

/// A required dependency still to be looked up.
enum Pending {
    Project(String),
    Version { id: String, project: Option<String> },
}

/// Resolve `root` plus, transitively, every required dependency whose
/// project is not in `installed`. The root is always part of the plan (it
/// may be an update). Each project appears at most once, which also breaks
/// dependency cycles. Nothing is downloaded here.
pub(super) fn resolve(
    root: &str,
    target: Target,
    installed: &HashSet<String>,
    source: &dyn VersionSource,
) -> Result<Vec<Planned>> {
    let root_version = newest(root, target, source)?;
    resolve_root(root, root_version, target, installed, source)
}

/// Resolve an explicitly selected root without substituting a newer release.
pub(super) fn resolve_version(
    id: &str,
    target: Target,
    installed: &HashSet<String>,
    source: &dyn VersionSource,
) -> Result<Vec<Planned>> {
    let version = source.version(id)?;
    if !version.is_compatible(target.loaders, target.game_version)
        || version.primary_file().is_none()
    {
        return Err(Error::IncompatibleContentVersion);
    }
    resolve_root(
        &version.project_id.clone(),
        version,
        target,
        installed,
        source,
    )
}

pub(super) fn resolve_root(
    root: &str,
    root_version: Version,
    target: Target,
    installed: &HashSet<String>,
    source: &dyn VersionSource,
) -> Result<Vec<Planned>> {
    let mut seen: HashSet<String> =
        HashSet::from([root.to_string(), root_version.project_id.clone()]);
    let mut queue: VecDeque<Pending> = VecDeque::new();
    enqueue_deps(&root_version, &mut queue);
    let mut plan = vec![Planned {
        version: root_version,
        dependency: false,
    }];

    while let Some(pending) = queue.pop_front() {
        let Some(version) = lookup(pending, target, installed, &seen, source)? else {
            continue;
        };
        if installed.contains(&version.project_id) || !seen.insert(version.project_id.clone()) {
            continue;
        }
        enqueue_deps(&version, &mut queue);
        plan.push(Planned {
            version,
            dependency: true,
        });
    }
    Ok(plan)
}

/// Fetch the version a pending dependency points at, or `None` when its
/// project is already handled.
fn lookup(
    pending: Pending,
    target: Target,
    installed: &HashSet<String>,
    seen: &HashSet<String>,
    source: &dyn VersionSource,
) -> Result<Option<Version>> {
    let skip = |project: &str| installed.contains(project) || seen.contains(project);
    match pending {
        Pending::Project(project) if skip(&project) => Ok(None),
        Pending::Project(project) => newest(&project, target, source).map(Some),
        Pending::Version {
            project: Some(p), ..
        } if skip(&p) => Ok(None),
        Pending::Version { id, .. } => {
            let pinned = source.version(&id)?;
            if skip(&pinned.project_id) {
                return Ok(None);
            }
            // Pins are sometimes stale; fall back to the newest version that
            // actually runs on this instance.
            if pinned.is_compatible(target.loaders, target.game_version)
                && pinned.primary_file().is_some()
            {
                Ok(Some(pinned))
            } else {
                newest(&pinned.project_id, target, source).map(Some)
            }
        }
    }
}

fn enqueue_deps(version: &Version, queue: &mut VecDeque<Pending>) {
    for dep in version
        .dependencies
        .iter()
        .filter(|d| d.dependency_type == "required")
    {
        match (&dep.version_id, &dep.project_id) {
            (Some(id), project) => queue.push_back(Pending::Version {
                id: id.clone(),
                project: project.clone(),
            }),
            (None, Some(project)) => queue.push_back(Pending::Project(project.clone())),
            (None, None) => log::warn!(
                "{} {} has a required dependency outside Modrinth; skipping",
                version.project_id,
                version.version_number
            ),
        }
    }
}

/// Newest compatible version of a project, or a readable error.
fn newest(project_id: &str, target: Target, source: &dyn VersionSource) -> Result<Version> {
    let versions = source.project_versions(project_id)?;
    modrinth::pick_version(&versions, target.loaders, target.game_version)
        .cloned()
        .ok_or_else(|| {
            Error::Other(format!(
                "{project_id}{NO_VERSION}{} {}",
                target.loader_name, target.game_version
            ))
        })
}

const NO_VERSION: &str = " has no version for ";

/// Whether `e` is Modrinth's answer that a project has no build for the game version and
/// loader asked for (and not that it could not be asked, or not be understood).
pub(crate) fn is_no_version(e: &Error) -> bool {
    matches!(e, Error::Other(text) if text.contains(NO_VERSION))
}

#[cfg(test)]
mod tests {
    use std::collections::HashMap;

    use serde_json::json;

    use super::*;

    /// In-memory Modrinth: project id -> versions.
    struct Fake {
        projects: HashMap<String, Vec<Version>>,
    }

    impl Fake {
        fn new(versions: Vec<serde_json::Value>) -> Self {
            let mut projects: HashMap<String, Vec<Version>> = HashMap::new();
            for v in versions {
                let v: Version = serde_json::from_value(v).unwrap();
                projects.entry(v.project_id.clone()).or_default().push(v);
            }
            Self { projects }
        }
    }

    impl VersionSource for Fake {
        fn project_versions(&self, project_id: &str) -> Result<Vec<Version>> {
            Ok(self.projects.get(project_id).cloned().unwrap_or_default())
        }
        fn version(&self, version_id: &str) -> Result<Version> {
            self.projects
                .values()
                .flatten()
                .find(|v| v.id == version_id)
                .cloned()
                .ok_or_else(|| Error::Other(format!("no {version_id}")))
        }
    }

    fn ver(id: &str, project: &str, game: &str, deps: serde_json::Value) -> serde_json::Value {
        json!({
            "id": id, "project_id": project, "version_number": "1.0",
            "version_type": "release", "date_published": "2024-01-01T00:00:00Z",
            "game_versions": [game], "loaders": ["fabric"],
            "files": [{"url": format!("https://cdn/{id}.jar"), "filename": format!("{id}.jar"),
                       "primary": true, "size": 1, "hashes": {"sha1": "00"}}],
            "dependencies": deps,
        })
    }

    fn req_project(p: &str) -> serde_json::Value {
        json!({"project_id": p, "version_id": null, "dependency_type": "required"})
    }

    const TARGET: Target = Target {
        loaders: &["fabric"],
        game_version: "1.21.4",
        loader_name: "Fabric",
    };

    fn ids(plan: &[Planned]) -> Vec<(&str, bool)> {
        plan.iter()
            .map(|p| (p.version.id.as_str(), p.dependency))
            .collect()
    }

    #[test]
    fn batch_reuses_a_dependency_lookup_across_roots() {
        struct Counted {
            fake: Fake,
            lookups: std::cell::Cell<usize>,
        }

        impl VersionSource for Counted {
            fn project_versions(&self, project: &str) -> Result<Vec<Version>> {
                self.lookups.set(self.lookups.get() + 1);
                self.fake.project_versions(project)
            }

            fn version(&self, id: &str) -> Result<Version> {
                self.fake.version(id)
            }
        }

        let source = Counted {
            fake: Fake::new(vec![
                ver("a1", "A", "1.21.4", json!([req_project("D")])),
                ver("b1", "B", "1.21.4", json!([req_project("D")])),
                ver("d1", "D", "1.21.4", json!([])),
            ]),
            lookups: std::cell::Cell::new(0),
        };
        let batch = BatchResolver::default();
        let cached = CachedSource {
            batch: &batch,
            target: TARGET,
            source: &source,
        };
        for root in ["a1", "b1"] {
            let plan = resolve_version(root, TARGET, &HashSet::new(), &cached).unwrap();
            assert_eq!(ids(&plan), [(root, false), ("d1", true)]);
        }
        assert_eq!(source.lookups.get(), 1);
    }

    #[test]
    fn selected_root_stays_pinned_and_resolves_required_dependencies() {
        let fake = Fake::new(vec![
            ver("new", "A", "1.21.4", json!([])),
            ver("old", "A", "1.21.4", json!([req_project("B")])),
            ver("b1", "B", "1.21.4", json!([])),
        ]);
        let installed = HashSet::from(["A".to_owned()]);
        let plan = resolve_version("old", TARGET, &installed, &fake).unwrap();
        assert_eq!(ids(&plan), [("old", false), ("b1", true)]);
    }

    #[test]
    fn selected_root_rejects_mismatches_and_missing_files_without_fallback() {
        for (case, mut bad) in [
            ver("bad", "A", "1.20.1", json!([])),
            ver("bad", "A", "1.21.4", json!([])),
            ver("bad", "A", "1.21.4", json!([])),
        ]
        .into_iter()
        .enumerate()
        {
            match case {
                1 => bad["loaders"] = json!(["forge"]),
                2 => bad["files"] = json!([]),
                _ => {}
            }
            let fake = Fake::new(vec![bad, ver("good", "A", "1.21.4", json!([]))]);
            assert!(resolve_version("bad", TARGET, &HashSet::new(), &fake).is_err());
        }
    }

    #[test]
    fn resolves_required_deps_transitively_and_skips_optional() {
        let fake = Fake::new(vec![
            ver(
                "a1",
                "A",
                "1.21.4",
                json!([req_project("B"),
                {"project_id": "C", "dependency_type": "optional"}]),
            ),
            ver("b1", "B", "1.21.4", json!([req_project("D")])),
            ver("c1", "C", "1.21.4", json!([])),
            ver("d1", "D", "1.21.4", json!([])),
        ]);
        let plan = resolve("A", TARGET, &HashSet::new(), &fake).unwrap();
        assert_eq!(ids(&plan), [("a1", false), ("b1", true), ("d1", true)]);
    }

    #[test]
    fn cycles_and_already_installed_projects_are_skipped() {
        let fake = Fake::new(vec![
            ver(
                "a1",
                "A",
                "1.21.4",
                json!([req_project("B"), req_project("C")]),
            ),
            ver("b1", "B", "1.21.4", json!([req_project("A")])),
            ver("c1", "C", "1.21.4", json!([])),
        ]);
        let installed = HashSet::from(["C".to_string()]);
        let plan = resolve("A", TARGET, &installed, &fake).unwrap();
        assert_eq!(ids(&plan), [("a1", false), ("b1", true)]);
    }

    #[test]
    fn pinned_version_used_when_compatible_else_newest() {
        let fake = Fake::new(vec![
            ver(
                "a1",
                "A",
                "1.21.4",
                json!([
                {"version_id": "b-old", "project_id": "B", "dependency_type": "required"},
                {"version_id": "c-pin", "dependency_type": "required"}]),
            ),
            ver("b-old", "B", "1.20.1", json!([])),
            ver("b-new", "B", "1.21.4", json!([])),
            ver("c-pin", "C", "1.21.4", json!([])),
        ]);
        let plan = resolve("A", TARGET, &HashSet::new(), &fake).unwrap();
        assert_eq!(
            ids(&plan),
            [("a1", false), ("b-new", true), ("c-pin", true)]
        );
    }

    #[test]
    fn missing_compatible_version_is_a_readable_error() {
        let fake = Fake::new(vec![ver("a1", "A", "1.20.1", json!([]))]);
        let err = resolve("A", TARGET, &HashSet::new(), &fake).unwrap_err();
        assert_eq!(err.to_string(), "A has no version for Fabric 1.21.4");
    }
}
