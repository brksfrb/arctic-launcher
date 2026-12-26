//! A mod is never installed without what it requires (crash #1241: Iris without Sodium).
//!
//! After the plan is made and [`super::breaks`] has left out what can't run together, every
//! planned mod's required dependency has to be in the plan or really in `mods/` as an enabled
//! jar. A mod that is missing one is left out too, and so is whatever needs it in turn.

use std::collections::HashSet;
use std::io::Read;
use std::path::Path;

use super::breaks::Dropped;
use super::files;
use super::index::ModIndex;
use super::resolve::Planned;

/// A planned mod that was left out because a required dependency can't be had.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(super) struct Left {
    /// The Modrinth project that was left out.
    pub project: String,
    /// Whether it was asked for directly (not just pulled in as a dependency).
    pub requested: bool,
    /// What it needs (a mod id when known, else the project).
    pub needs: String,
}

impl Left {
    pub(super) fn notice(&self) -> String {
        format!(
            "{} was not installed: it needs {}, which can't be installed here.",
            self.project, self.needs
        )
    }
}

/// Projects tracked in `index` whose jar is really in the folder and enabled. A
/// `.jar.disabled` file is not the mod being present: the game doesn't load it.
pub(super) fn enabled_projects(index: &ModIndex, mods_dir: &Path) -> HashSet<String> {
    index
        .mods
        .iter()
        .filter(|m| files::enabled_exists(mods_dir, &m.file_name))
        .map(|m| m.project_id.clone())
        .collect()
}

/// Take out of `plan` every mod with a required dependency that is neither planned nor
/// present (`present`: projects of the index with an enabled jar, see [`enabled_projects`]),
/// and then what needed those, until nothing is left that misses one. A dependency that
/// [`super::breaks`] left out still counts as present when an enabled jar in `mods_dir`
/// carries that mod (a player's own jar, `provides`, or jar-in-jar).
pub(super) fn prune_unmet(
    plan: &mut Vec<Planned>,
    present: &HashSet<String>,
    dropped: &[Dropped],
    mods_dir: &Path,
) -> Vec<Left> {
    let mut left = Vec::new();
    loop {
        let planned: HashSet<&str> = plan.iter().map(|p| p.version.project_id.as_str()).collect();
        let missing = |project: &str| -> Option<String> {
            if planned.contains(project) || present.contains(project) {
                return None;
            }
            let id = dropped
                .iter()
                .find(|d| d.project.as_deref() == Some(project))
                .map(|d| d.id.clone());
            match id {
                Some(id) if provided(mods_dir, &id) => None,
                Some(id) => Some(id),
                None => Some(project.to_owned()),
            }
        };
        let Some((i, needs)) = plan.iter().enumerate().find_map(|(i, p)| {
            p.version
                .dependencies
                .iter()
                .filter(|d| d.dependency_type == "required")
                .filter_map(|d| d.project_id.as_deref())
                .find_map(&missing)
                .map(|needs| (i, needs))
        }) else {
            return left;
        };
        let p = plan.remove(i);
        log::warn!(
            "{}: left out, it needs {needs} which can't be installed",
            p.version.project_id
        );
        left.push(Left {
            project: p.version.project_id,
            requested: !p.dependency,
            needs,
        });
    }
}

/// Is `id` carried by an enabled jar in `mods_dir`: as its own mod id, in its `provides`, or as
/// a jar-in-jar inside another one?
pub(super) fn provided(mods_dir: &Path, id: &str) -> bool {
    let id = id.to_lowercase();
    let Ok(entries) = std::fs::read_dir(mods_dir) else {
        return false;
    };
    entries.flatten().any(|e| {
        let name = e.file_name().to_string_lossy().to_lowercase();
        name.ends_with(".jar") && jar_carries(&e.path(), &id)
    })
}

/// [`provided`] for any of `ids`.
pub fn any_provided(mods_dir: &Path, ids: &[&str]) -> bool {
    ids.iter().any(|id| provided(mods_dir, id))
}

fn jar_carries(jar: &Path, id: &str) -> bool {
    let Ok(file) = std::fs::File::open(jar) else {
        return false;
    };
    let Ok(mut zip) = zip::ZipArchive::new(file) else {
        return false;
    };
    let mut read = |name: &str| {
        let mut text = String::new();
        zip.by_name(name).ok()?.read_to_string(&mut text).ok()?;
        Some(text)
    };
    if let Some(text) = read("fabric.mod.json") {
        let json: serde_json::Value =
            serde_json::from_str(&text.replace(['\n', '\r', '\t'], " ")).unwrap_or_default();
        let named = |v: Option<&serde_json::Value>| {
            v.and_then(|v| v.as_str())
                .is_some_and(|s| s.eq_ignore_ascii_case(id))
        };
        if named(json.get("id")) {
            return true;
        }
        let provides = json.get("provides").and_then(|p| p.as_array());
        if provides.is_some_and(|a| a.iter().any(|v| named(Some(v)))) {
            return true;
        }
    }
    if let Some(toml) = read("META-INF/neoforge.mods.toml").or_else(|| read("META-INF/mods.toml"))
        && toml_mod_ids(&toml)
            .iter()
            .any(|m| m.eq_ignore_ascii_case(id))
    {
        return true;
    }
    if let Some(meta) = read("META-INF/jarjar/metadata.json") {
        let json: serde_json::Value = serde_json::from_str(&meta).unwrap_or_default();
        let jars = json.get("jars").and_then(|j| j.as_array());
        let found = jars.into_iter().flatten().any(|j| {
            j.pointer("/identifier/artifact")
                .and_then(|a| a.as_str())
                .is_some_and(|a| a.eq_ignore_ascii_case(id))
        });
        if found {
            return true;
        }
    }
    false
}

/// Every `modId = "..."` and `provides = [...]` entry of a `mods.toml`.
fn toml_mod_ids(text: &str) -> Vec<String> {
    let mut ids = Vec::new();
    let mut in_mods = false;
    for line in text.lines() {
        let line = line.trim();
        if line.starts_with('[') {
            in_mods = line == "[[mods]]";
            continue;
        }
        if let Some(rest) = line.strip_prefix("provides") {
            let rest = rest.trim_start().trim_start_matches('=');
            ids.extend(quoted(rest));
        } else if in_mods && let Some(rest) = line.strip_prefix("modId") {
            ids.extend(quoted(rest.trim_start().trim_start_matches('=')));
        }
    }
    ids
}

fn quoted(text: &str) -> Vec<String> {
    text.split('"')
        .skip(1)
        .step_by(2)
        .map(str::to_owned)
        .collect()
}

#[cfg(test)]
mod tests {
    use std::io::Write;

    use serde_json::json;

    use super::*;
    use crate::mods::index::ModIndex;
    use crate::mods::resolve::{Target, VersionSource};
    use crate::mods::{InstalledMod, modrinth::Version};
    use crate::{Error, Result};

    fn version(id: &str, project: &str, needs: &[&str]) -> Version {
        let deps: Vec<_> = needs
            .iter()
            .map(|p| json!({"project_id": p, "version_id": null, "dependency_type": "required"}))
            .collect();
        serde_json::from_value(json!({
            "id": id, "project_id": project, "version_number": "1",
            "version_type": "release", "date_published": "2026-01-01T00:00:00Z",
            "game_versions": ["1.21.1"], "loaders": ["neoforge"],
            "files": [{"url": format!("https://cdn/{id}.jar"), "filename": format!("{id}.jar"),
                       "primary": true, "size": 1, "hashes": {"sha1": "00"}}],
            "dependencies": deps,
        }))
        .unwrap()
    }

    fn planned(v: Version, dependency: bool) -> Planned {
        Planned {
            version: v,
            dependency,
        }
    }

    fn tracked(project: &str, file: &str) -> InstalledMod {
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

    fn jar_with(dir: &Path, name: &str, files: &[(&str, &str)]) {
        let mut zip = zip::ZipWriter::new(std::fs::File::create(dir.join(name)).unwrap());
        for (entry, text) in files {
            zip.start_file(*entry, zip::write::SimpleFileOptions::default())
                .unwrap();
            zip.write_all(text.as_bytes()).unwrap();
        }
        zip.finish().unwrap();
    }

    fn mod_toml(id: &str) -> String {
        format!("modLoader = \"javafml\"\n[[mods]]\nmodId = \"{id}\"\nversion = \"1\"\n")
    }

    fn dropped(project: &str, id: &str) -> Dropped {
        Dropped {
            id: id.into(),
            by: "other".into(),
            project: Some(project.into()),
            by_mod: Default::default(),
            needed_by: Vec::new(),
        }
    }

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
            self.0
                .iter()
                .find(|v| v.id == id)
                .cloned()
                .ok_or_else(|| Error::Other(format!("no {id}")))
        }
    }

    /// Crash #1241: Sodium was tracked, but only as `sodium.jar.disabled` (switched off by an
    /// earlier crash fix). It counted as installed, so Iris was planned alone.
    #[test]
    fn a_disabled_jar_is_not_an_installed_project() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::write(dir.path().join("sodium.jar.disabled"), b"x").unwrap();
        std::fs::write(dir.path().join("lithium.jar"), b"x").unwrap();
        let index = ModIndex {
            mods: vec![
                tracked("sodium", "sodium.jar"),
                tracked("lithium", "lithium.jar"),
            ],
        };
        assert_eq!(
            enabled_projects(&index, dir.path()),
            HashSet::from(["lithium".to_owned()])
        );
        // The old rule (either form) would have said both.
        assert!(files::exists(dir.path(), "sodium.jar"));
    }

    #[test]
    fn iris_is_planned_with_sodium_when_the_tracked_sodium_is_disabled() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::write(dir.path().join("sodium.jar.disabled"), b"x").unwrap();
        let index = ModIndex {
            mods: vec![tracked("sodium", "sodium.jar")],
        };
        let source = Fake(vec![
            version("i1", "iris", &["sodium"]),
            version("s1", "sodium", &[]),
        ]);
        let target = Target {
            loaders: &["neoforge"],
            game_version: "1.21.1",
            loader_name: "NeoForge",
            loader_version: None,
        };
        let plan = crate::mods::resolve::resolve(
            "iris",
            target,
            &enabled_projects(&index, dir.path()),
            &source,
        )
        .unwrap();
        let ids: Vec<_> = plan.iter().map(|p| p.version.id.as_str()).collect();
        assert_eq!(ids, ["i1", "s1"]);
    }

    #[test]
    fn a_mod_without_its_required_dependency_is_left_out() {
        let dir = tempfile::tempdir().unwrap();
        let mut plan = vec![planned(version("i1", "iris", &["sodium"]), false)];
        let left = prune_unmet(
            &mut plan,
            &HashSet::new(),
            &[dropped("sodium", "sodium")],
            dir.path(),
        );
        assert!(plan.is_empty());
        assert_eq!(left.len(), 1);
        assert!(left[0].requested);
        assert_eq!(left[0].needs, "sodium");
        assert!(!left[0].notice().contains('\u{2014}'));
    }

    #[test]
    fn leaving_one_out_takes_what_needs_it_with_it() {
        let dir = tempfile::tempdir().unwrap();
        let mut plan = vec![
            planned(version("a1", "a", &["b"]), false),
            planned(version("b1", "b", &["c"]), true),
            planned(version("d1", "d", &[]), false),
        ];
        // `c` is not planned, not present, and was left out by the break check.
        let left = prune_unmet(&mut plan, &HashSet::new(), &[dropped("c", "c")], dir.path());
        let ids: Vec<_> = plan.iter().map(|p| p.version.id.as_str()).collect();
        assert_eq!(ids, ["d1"]);
        let gone: Vec<_> = left.iter().map(|l| l.project.as_str()).collect();
        assert_eq!(gone, ["b", "a"]);
    }

    #[test]
    fn planned_present_and_optional_dependencies_keep_the_mod() {
        let dir = tempfile::tempdir().unwrap();
        let optional: Version = serde_json::from_value(json!({
            "id": "o1", "project_id": "o", "version_number": "1", "version_type": "release",
            "date_published": "2026-01-01T00:00:00Z", "game_versions": ["1.21.1"],
            "loaders": ["neoforge"], "files": [],
            "dependencies": [{"project_id": "x", "version_id": null, "dependency_type": "optional"}],
        }))
        .unwrap();
        let mut plan = vec![
            planned(version("i1", "iris", &["sodium", "lib"]), false),
            planned(version("s1", "sodium", &[]), true),
            planned(optional, false),
        ];
        let present = HashSet::from(["lib".to_owned()]);
        assert!(prune_unmet(&mut plan, &present, &[], dir.path()).is_empty());
        assert_eq!(plan.len(), 3);
    }

    #[test]
    fn a_left_out_dependency_still_counts_when_another_jar_carries_it() {
        let dir = tempfile::tempdir().unwrap();
        // A player's own jar with the mod id inside (the file name says nothing).
        jar_with(
            dir.path(),
            "my-render-thing.jar",
            &[("META-INF/neoforge.mods.toml", &mod_toml("sodium"))],
        );
        let mut plan = vec![planned(version("i1", "iris", &["sodium"]), false)];
        let left = prune_unmet(
            &mut plan,
            &HashSet::new(),
            &[dropped("sodium", "sodium")],
            dir.path(),
        );
        assert!(left.is_empty());
        assert_eq!(plan.len(), 1);
    }

    #[test]
    fn provides_and_jar_in_jar_count_and_a_disabled_jar_does_not() {
        let dir = tempfile::tempdir().unwrap();
        jar_with(
            dir.path(),
            "a.jar",
            &[(
                "META-INF/neoforge.mods.toml",
                "[[mods]]\nmodId = \"host\"\nprovides = [\"indium\", \"other\"]\n",
            )],
        );
        jar_with(
            dir.path(),
            "b.jar",
            &[(
                "META-INF/jarjar/metadata.json",
                r#"{"jars":[{"identifier":{"group":"x","artifact":"sodium"}}]}"#,
            )],
        );
        jar_with(
            dir.path(),
            "c.jar.disabled",
            &[("META-INF/neoforge.mods.toml", &mod_toml("lib"))],
        );
        assert!(provided(dir.path(), "indium"));
        assert!(provided(dir.path(), "Sodium"));
        assert!(!provided(dir.path(), "lib"));
        assert!(!any_provided(dir.path(), &["embeddium", "rubidium"]));
        assert!(any_provided(dir.path(), &["embeddium", "indium"]));
    }

    #[test]
    fn fabric_json_ids_and_provides_count() {
        let dir = tempfile::tempdir().unwrap();
        jar_with(
            dir.path(),
            "f.jar",
            &[("fabric.mod.json", r#"{"id":"host","provides":["indium"]}"#)],
        );
        assert!(provided(dir.path(), "host") && provided(dir.path(), "indium"));
    }
}
