//! "Look for updates" and "Update all" for the resource packs and shader packs in an instance.
//!
//! Every zipped pack is matched to Modrinth by its SHA-1 (`POST /version_files`, so packs from
//! other launchers or downloaded by hand count too), then asked for its project's newest file for
//! this game version (`POST /version_files/update`). Folders and files Modrinth doesn't know are
//! never touched: they are just counted as "not on Modrinth".
//!
//! An update that changes the file name keeps the pack where it was: the switched-on resource
//! pack list (and the "incompatible" list) of `options.txt`, Iris's selected shader pack, the
//! pack's group and Iris's per-pack settings file all follow the new name.

use std::collections::HashMap;
use std::path::Path;

use super::modrinth::{self, Version};
use super::pack_groups::PackGroups;
use super::packs::{self, PackKind};
use super::{files, identify, pack_index};
use crate::net::sha1_file;
use crate::{Error, Progress, Result};

/// Hashes per lookup request.
const BATCH: usize = 50;

/// A newer file for a pack in the instance.
#[derive(Debug, Clone)]
pub struct PackUpdate {
    /// The installed file.
    pub file_name: String,
    pub project_id: String,
    /// The project's name (the file name when Modrinth wouldn't say).
    pub title: String,
    /// The installed version, and the newer one.
    pub current: String,
    pub latest: String,
    /// The newer file's name (the same as `file_name` when the author reuses it).
    pub new_file_name: String,
    /// The installed file's SHA-1, checked again before it's replaced.
    sha1: String,
    version: Version,
}

/// What "Look for updates" found in a pack folder.
#[derive(Debug, Clone, Default)]
pub struct UpdateCheck {
    pub updates: Vec<PackUpdate>,
    /// Packs Modrinth knows that have nothing newer.
    pub up_to_date: usize,
    /// Folders and files Modrinth doesn't know: left alone.
    pub not_on_modrinth: usize,
}

/// What "Update all" did.
#[derive(Debug, Clone, Default)]
pub struct UpdateReport {
    /// The installed files that were replaced.
    pub updated: Vec<String>,
    /// Files that couldn't be updated, and why.
    pub failed: Vec<(String, String)>,
}

/// A zipped pack and its SHA-1.
struct Hashed {
    file_name: String,
    sha1: String,
}

/// Look for newer files for the packs of `kind` in `game_dir`. Blocking: run it on a worker.
pub fn check(kind: PackKind, game_dir: &Path, game: &str) -> Result<UpdateCheck> {
    let dir = game_dir.join(kind.folder());
    let mut hashed = Vec::new();
    let mut other = 0;
    for entry in std::fs::read_dir(&dir).into_iter().flatten().flatten() {
        let name = entry.file_name().to_string_lossy().into_owned();
        let is_zip = name.to_ascii_lowercase().ends_with(".zip");
        let Ok(meta) = entry.metadata() else { continue };
        if meta.is_file() && is_zip {
            match sha1_file(&entry.path()) {
                Ok(sha1) => hashed.push(Hashed {
                    file_name: name,
                    sha1,
                }),
                Err(e) => {
                    log::info!("pack update check: can't read {name}: {e}");
                    other += 1;
                }
            }
        } else if meta.is_dir() {
            other += 1;
        }
    }
    hashed.sort_by(|a, b| a.file_name.cmp(&b.file_name));
    if hashed.is_empty() {
        return Ok(UpdateCheck {
            not_on_modrinth: other,
            ..UpdateCheck::default()
        });
    }
    let mut hashes: Vec<String> = hashed.iter().map(|h| h.sha1.clone()).collect();
    hashes.sort();
    hashes.dedup();
    let mut current = HashMap::new();
    for chunk in hashes.chunks(BATCH) {
        current.extend(identify::lookup_retrying(chunk)?);
    }
    let known: Vec<String> = hashes
        .into_iter()
        .filter(|h| current.contains_key(h))
        .collect();
    let games: Vec<&str> = Some(game).filter(|g| !g.is_empty()).into_iter().collect();
    let mut latest = HashMap::new();
    for chunk in known.chunks(BATCH) {
        latest.extend(identify::latest_for_retrying(
            chunk,
            kind.loaders(),
            &games,
        )?);
    }
    let mut ids: Vec<&str> = latest.values().map(|v| v.project_id.as_str()).collect();
    ids.sort_unstable();
    ids.dedup();
    let mut titles = HashMap::new();
    for chunk in ids.chunks(BATCH) {
        // Names are a nicety: an update is still listed (by file name) without them.
        match modrinth::projects(chunk) {
            Ok(projects) => titles.extend(projects.into_iter().map(|p| (p.id, p.title))),
            Err(e) => log::info!("pack update check: project names: {e}"),
        }
    }
    let mut check = match_updates(kind, game, &hashed, &current, &latest, &titles);
    check.not_on_modrinth += other;
    Ok(check)
}

/// Decide which packs have an update, from what Modrinth answered. `current` and `latest` are
/// keyed by SHA-1 of the installed file.
fn match_updates(
    kind: PackKind,
    game: &str,
    hashed: &[Hashed],
    current: &HashMap<String, Version>,
    latest: &HashMap<String, Version>,
    titles: &HashMap<String, String>,
) -> UpdateCheck {
    let mut out = UpdateCheck::default();
    for pack in hashed {
        let Some(have) = current.get(&pack.sha1) else {
            out.not_on_modrinth += 1;
            continue;
        };
        let newer = latest
            .get(&pack.sha1)
            .and_then(|latest| newer_version(kind, game, have, latest));
        let Some(newer) = newer else {
            out.up_to_date += 1;
            continue;
        };
        let new_file_name = newer
            .primary_file()
            .map(|f| f.filename.clone())
            .unwrap_or_default();
        out.updates.push(PackUpdate {
            file_name: pack.file_name.clone(),
            project_id: have.project_id.clone(),
            title: titles
                .get(&have.project_id)
                .filter(|t| !t.trim().is_empty())
                .cloned()
                .unwrap_or_else(|| pack.file_name.clone()),
            current: version_label(have),
            latest: version_label(newer),
            new_file_name,
            sha1: pack.sha1.clone(),
            version: newer.clone(),
        });
    }
    out.updates
        .sort_by_key(|u| (u.title.to_lowercase(), u.file_name.clone()));
    out
}

fn version_label(v: &Version) -> String {
    [&v.version_number, &v.name, &v.id]
        .into_iter()
        .find(|s| !s.trim().is_empty())
        .cloned()
        .unwrap_or_default()
}

/// `latest` when it really is an update of `have` that suits this instance: the same project,
/// a downloadable zip for this pack type and game version, not older, and not from a less
/// stable channel than the one the player is on.
fn newer_version<'a>(
    kind: PackKind,
    game: &str,
    have: &Version,
    latest: &'a Version,
) -> Option<&'a Version> {
    if latest.id == have.id || latest.project_id != have.project_id {
        return None;
    }
    let file = latest.primary_file()?;
    files::check_pack_name(&file.filename).ok()?;
    if !latest
        .loaders
        .iter()
        .any(|l| kind.loaders().contains(&l.as_str()))
    {
        return None;
    }
    if !game.is_empty() && !latest.game_versions.iter().any(|g| g == game) {
        return None;
    }
    if modrinth::channel_rank(&latest.version_type) > modrinth::channel_rank(&have.version_type) {
        return None;
    }
    if latest.date_published < have.date_published {
        return None;
    }
    Some(latest)
}

/// Download the given updates and swap them in. Needs Minecraft closed (it rewrites its own
/// settings when it quits). One pack failing doesn't stop the others.
pub fn apply(
    kind: PackKind,
    game_dir: &Path,
    game: &str,
    updates: &[PackUpdate],
    progress: Progress,
) -> Result<UpdateReport> {
    let _reservation = packs::reserve_for_edit(game_dir)?;
    let mut report = UpdateReport::default();
    for update in updates {
        match apply_one(kind, game_dir, game, update, progress) {
            Ok(()) => report.updated.push(update.file_name.clone()),
            Err(e) => report
                .failed
                .push((update.file_name.clone(), e.to_string())),
        }
    }
    Ok(report)
}

fn apply_one(
    kind: PackKind,
    game_dir: &Path,
    game: &str,
    update: &PackUpdate,
    progress: Progress,
) -> Result<()> {
    let dir = game_dir.join(kind.folder());
    let old = dir.join(&update.file_name);
    let (from, to) = (update.file_name.as_str(), update.new_file_name.as_str());
    if !old.is_file() {
        return Err(Error::Other(format!("{from} is no longer there")));
    }
    if sha1_file(&old)? != update.sha1 {
        return Err(Error::Other(format!(
            "{from} changed since the check; look for updates again"
        )));
    }
    let renamed = from != to;
    if renamed && dir.join(to).exists() {
        return Err(Error::Other(format!(
            "a file called {to} is already in the folder"
        )));
    }
    packs::download_version(kind, &update.version, false, game_dir, progress)?;
    if !renamed {
        return Ok(());
    }
    let moved = (|| -> Result<()> {
        packs::rename_active(kind, game_dir, game, from, to)?;
        let mut groups = PackGroups::load(game_dir);
        if groups.rename(kind, from, to) {
            groups.save(game_dir)?;
        }
        Ok(())
    })();
    if let Err(e) = moved {
        // Keep the old pack as it was rather than leaving two.
        let _ = std::fs::remove_file(dir.join(to));
        let _ = pack_index::forget(&dir, to);
        return Err(e);
    }
    if kind == PackKind::Shader {
        // Iris keeps a pack's chosen options in a file named after it.
        let (old_options, new_options) = (
            dir.join(format!("{from}.txt")),
            dir.join(format!("{to}.txt")),
        );
        if old_options.is_file() && !new_options.exists() {
            let _ = std::fs::rename(&old_options, &new_options);
        }
    }
    std::fs::remove_file(&old).map_err(|e| Error::io(&old, e))?;
    pack_index::forget(&dir, from)?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use std::fs;

    use serde_json::json;

    use super::*;

    fn version(id: &str, project: &str, file: &str, kind: &str, date: &str) -> Version {
        serde_json::from_value(json!({
            "id": id, "project_id": project, "name": id, "version_number": id,
            "version_type": kind, "date_published": date,
            "game_versions": ["1.21.1"], "loaders": ["minecraft", "iris"],
            "files": [{"url": "https://cdn.example/x.zip", "filename": file, "primary": true,
                       "hashes": {"sha1": "ab"}}],
        }))
        .unwrap()
    }

    fn pack(name: &str, sha1: &str) -> Hashed {
        Hashed {
            file_name: name.into(),
            sha1: sha1.into(),
        }
    }

    fn run(
        kind: PackKind,
        game: &str,
        hashed: &[Hashed],
        current: &[(&str, Version)],
        latest: &[(&str, Version)],
    ) -> UpdateCheck {
        let map = |items: &[(&str, Version)]| {
            items
                .iter()
                .map(|(h, v)| ((*h).to_owned(), v.clone()))
                .collect::<HashMap<_, _>>()
        };
        let titles = HashMap::from([("P".to_owned(), "Fancy Pack".to_owned())]);
        match_updates(kind, game, hashed, &map(current), &map(latest), &titles)
    }

    #[test]
    fn newer_file_is_an_update_and_keeps_both_names() {
        let old = version("v1", "P", "Fancy-1.zip", "release", "2024-01-01T00:00:00Z");
        let new = version("v2", "P", "Fancy-2.zip", "release", "2024-06-01T00:00:00Z");
        let check = run(
            PackKind::Resource,
            "1.21.1",
            &[pack("Fancy-1.zip", "h1")],
            &[("h1", old)],
            &[("h1", new)],
        );
        assert_eq!(check.updates.len(), 1);
        let u = &check.updates[0];
        assert_eq!(
            (u.file_name.as_str(), u.new_file_name.as_str()),
            ("Fancy-1.zip", "Fancy-2.zip")
        );
        assert_eq!((u.current.as_str(), u.latest.as_str()), ("v1", "v2"));
        assert_eq!(u.title, "Fancy Pack");
    }

    #[test]
    fn same_version_unknown_files_and_folders_are_not_updates() {
        let v1 = version("v1", "P", "a.zip", "release", "2024-01-01T00:00:00Z");
        let check = run(
            PackKind::Shader,
            "1.21.1",
            &[pack("a.zip", "h1"), pack("hand-made.zip", "h2")],
            &[("h1", v1.clone())],
            &[("h1", v1)],
        );
        assert!(check.updates.is_empty());
        assert_eq!((check.up_to_date, check.not_on_modrinth), (1, 1));
    }

    #[test]
    fn rejects_unsuitable_latest_versions() {
        let have = version("v1", "P", "a.zip", "release", "2024-03-01T00:00:00Z");
        let kind = PackKind::Resource;
        let ok = |latest: &Version, game: &str| newer_version(kind, game, &have, latest).is_some();
        let good = version("v2", "P", "b.zip", "release", "2024-04-01T00:00:00Z");
        assert!(ok(&good, "1.21.1"));
        // Another game version, an older file, a less stable channel, another project.
        assert!(!ok(&good, "1.20.1"));
        assert!(!ok(
            &version("v0", "P", "b.zip", "release", "2024-01-01T00:00:00Z"),
            "1.21.1"
        ));
        assert!(!ok(
            &version("v2", "P", "b.zip", "beta", "2024-04-01T00:00:00Z"),
            "1.21.1"
        ));
        assert!(!ok(
            &version("v2", "Q", "b.zip", "release", "2024-04-01T00:00:00Z"),
            "1.21.1"
        ));
        // Not a zip, or the wrong kind of pack.
        assert!(!ok(
            &version("v2", "P", "b.jar", "release", "2024-04-01T00:00:00Z"),
            "1.21.1"
        ));
        let mut mod_file = good.clone();
        mod_file.loaders = vec!["fabric".into()];
        assert!(!ok(&mod_file, "1.21.1"));
        // No game version known: any file for the pack type will do.
        assert!(ok(&good, ""));
        // A beta user is offered newer betas.
        let beta = version("b1", "P", "a.zip", "beta", "2024-03-01T00:00:00Z");
        let newer_beta = version("b2", "P", "c.zip", "beta", "2024-05-01T00:00:00Z");
        assert!(newer_version(kind, "1.21.1", &beta, &newer_beta).is_some());
    }

    #[test]
    fn shader_update_uses_shader_loaders() {
        let have = version("v1", "P", "s.zip", "release", "2024-01-01T00:00:00Z");
        let mut new = version("v2", "P", "s2.zip", "release", "2024-02-01T00:00:00Z");
        new.loaders = vec!["minecraft".into()];
        assert!(newer_version(PackKind::Shader, "1.21.1", &have, &new).is_none());
        new.loaders = vec!["optifine".into()];
        assert!(newer_version(PackKind::Shader, "1.21.1", &have, &new).is_some());
    }

    const OPTIONS: &str = "version:3955\nresourcePacks:[\"vanilla\",\"file/Fancy-1.zip\",\"file/Other.zip\"]\nincompatibleResourcePacks:[\"file/Fancy-1.zip\"]\nlang:en_us\n";

    #[test]
    fn rename_keeps_a_resource_pack_on_at_its_position() {
        let text = packs::renamed_in_options(OPTIONS, "Fancy-1.zip", "Fancy-2.zip", false).unwrap();
        assert!(
            text.contains("resourcePacks:[\"vanilla\",\"file/Fancy-2.zip\",\"file/Other.zip\"]")
        );
        assert!(text.contains("incompatibleResourcePacks:[\"file/Fancy-2.zip\"]"));
        assert!(text.contains("version:3955") && text.contains("lang:en_us"));
        assert!(!text.contains("Fancy-1"));
    }

    #[test]
    fn rename_leaves_switched_off_packs_off() {
        assert!(packs::renamed_in_options(OPTIONS, "Unlisted.zip", "New.zip", false).is_none());
        assert!(packs::renamed_in_options("lang:en_us\n", "a.zip", "b.zip", false).is_none());
    }

    #[test]
    fn rename_in_old_versions_uses_bare_names() {
        let legacy = "resourcePacks:[\"Fancy-1.zip\",\"Other.zip\"]\n";
        let text = packs::renamed_in_options(legacy, "Fancy-1.zip", "Fancy-2.zip", true).unwrap();
        assert!(text.contains("resourcePacks:[\"Fancy-2.zip\",\"Other.zip\"]"));
    }

    #[test]
    fn rename_follows_the_selected_shader_and_keeps_its_switch() {
        let props = "enableShaders=false\nshaderPack=Pack\\=1.zip\nmaxShadowRenderDistance=12\n";
        let text = packs::renamed_in_iris(props, "Pack=1.zip", "Pack=2.zip").unwrap();
        assert!(text.contains("shaderPack=Pack\\=2.zip"));
        assert!(text.contains("enableShaders=false"));
        assert!(text.contains("maxShadowRenderDistance=12"));
        // Another pack was selected: untouched.
        assert!(packs::renamed_in_iris(props, "Other.zip", "New.zip").is_none());
    }

    #[test]
    fn rename_active_edits_the_game_files() {
        let game = tempfile::tempdir().unwrap();
        fs::write(game.path().join("options.txt"), OPTIONS).unwrap();
        packs::rename_active(
            PackKind::Resource,
            game.path(),
            "1.21.1",
            "Fancy-1.zip",
            "Fancy-2.zip",
        )
        .unwrap();
        let options = fs::read_to_string(game.path().join("options.txt")).unwrap();
        assert!(options.contains("file/Fancy-2.zip") && !options.contains("Fancy-1"));
        fs::create_dir(game.path().join("config")).unwrap();
        fs::write(
            game.path().join("config/iris.properties"),
            "enableShaders=true\nshaderPack=S1.zip\n",
        )
        .unwrap();
        packs::rename_active(PackKind::Shader, game.path(), "1.21.1", "S1.zip", "S2.zip").unwrap();
        let props = fs::read_to_string(game.path().join("config/iris.properties")).unwrap();
        assert!(props.contains("shaderPack=S2.zip") && props.contains("enableShaders=true"));
        // No settings files at all is fine too.
        let empty = tempfile::tempdir().unwrap();
        packs::rename_active(PackKind::Resource, empty.path(), "1.21.1", "a.zip", "b.zip").unwrap();
        packs::rename_active(PackKind::Shader, empty.path(), "1.21.1", "a.zip", "b.zip").unwrap();
    }

    #[test]
    fn group_and_index_follow_the_new_name() {
        let mut groups = PackGroups::default();
        groups.set(PackKind::Resource, "Fancy-1.zip", Some("PvP"));
        assert!(groups.rename(PackKind::Resource, "Fancy-1.zip", "Fancy-2.zip"));
        assert_eq!(
            groups.group_of(PackKind::Resource, "Fancy-2.zip"),
            Some("PvP")
        );
        assert_eq!(groups.group_of(PackKind::Resource, "Fancy-1.zip"), None);
        assert!(!groups.rename(PackKind::Resource, "none.zip", "x.zip"));

        let dir = tempfile::tempdir().unwrap();
        let entry = |n: &str| pack_index::PackFile {
            project_id: "P".into(),
            file_name: n.into(),
            sha1: None,
        };
        pack_index::record(dir.path(), [entry("a.zip"), entry("b.zip")]).unwrap();
        pack_index::forget(dir.path(), "a.zip").unwrap();
        let left = pack_index::tracked(dir.path());
        assert_eq!(left, vec![entry("b.zip")]);
    }
}
