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

use std::collections::{HashMap, HashSet};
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
    let active: HashSet<String> = packs::active_names(kind, game_dir, game)
        .into_iter()
        .collect();
    let mut check = match_updates(kind, game, &hashed, &active, &current, &latest, &titles);
    check.not_on_modrinth += other;
    Ok(check)
}

/// Decide which packs have an update, from what Modrinth answered. `current` and `latest` are
/// keyed by SHA-1 of the installed file.
fn match_updates(
    kind: PackKind,
    game: &str,
    hashed: &[Hashed],
    active: &HashSet<String>,
    current: &HashMap<String, Version>,
    latest: &HashMap<String, Version>,
    titles: &HashMap<String, String>,
) -> UpdateCheck {
    let mut out = UpdateCheck::default();
    // Copies of one file (same SHA-1) and files that would update to the same new name are
    // offered once: the extra copies would only fail when the first one is already updated.
    // The one offered is the pack in use (`active`), else the shortest name, then the
    // alphabetically first, whatever order `hashed` is in. The others stay as they are.
    let mut seen_sha1 = HashSet::new();
    let mut seen_new = HashSet::new();
    let mut ordered: Vec<&Hashed> = hashed.iter().collect();
    ordered.sort_by(|a, b| {
        let key = |h: &Hashed| (!active.contains(&h.file_name), h.file_name.len());
        key(a)
            .cmp(&key(b))
            .then_with(|| a.file_name.cmp(&b.file_name))
    });
    for pack in ordered {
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
        if !seen_sha1.insert(pack.sha1.clone())
            || (new_file_name != pack.file_name && !seen_new.insert(new_file_name.clone()))
        {
            log::info!(
                "pack update check: {} is a duplicate, skipped",
                pack.file_name
            );
            out.up_to_date += 1;
            continue;
        }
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
    if !renamed {
        // Same name: the new file replaces the old one in place once it is downloaded and
        // verified, and nothing else refers to a different name.
        return packs::download_replacing(&update.version, kind, game_dir, progress);
    }
    packs::download_version(kind, &update.version, false, game_dir, progress)?;
    swap_in(kind, game_dir, game, update)
}

/// The new file `update.new_file_name` is in the folder: point the game's settings, the pack's
/// group and Iris's per-pack settings at it and remove the old file. If any step fails,
/// everything is put back and the new file is removed, so the pack stays exactly as it was.
fn swap_in(kind: PackKind, game_dir: &Path, game: &str, update: &PackUpdate) -> Result<()> {
    let dir = game_dir.join(kind.folder());
    let (from, to) = (update.file_name.as_str(), update.new_file_name.as_str());
    let old = dir.join(from);
    let config = packs::active_config_path(kind, game_dir);
    let config_before = match std::fs::read(&config) {
        Ok(bytes) => Some(bytes),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => None,
        Err(e) => {
            discard_new(&dir, to);
            return Err(Error::io(&config, e));
        }
    };
    let groups_before = PackGroups::load(game_dir);
    let (old_options, new_options) = (
        dir.join(format!("{from}.txt")),
        dir.join(format!("{to}.txt")),
    );
    let (mut config_done, mut options_done, mut groups_done) = (false, false, false);
    let result = (|| -> Result<()> {
        config_done = true;
        packs::rename_active(kind, game_dir, game, from, to)?;
        if kind == PackKind::Shader && old_options.is_file() && !new_options.exists() {
            // Iris keeps a pack's chosen options in a file named after it.
            std::fs::rename(&old_options, &new_options).map_err(|e| Error::io(&old_options, e))?;
            options_done = true;
        }
        let mut groups = groups_before.clone();
        if groups.rename(kind, from, to) {
            groups_done = true;
            groups.save(game_dir)?;
        }
        std::fs::remove_file(&old).map_err(|e| Error::io(&old, e))
    })();
    if let Err(e) = result {
        if groups_done && let Err(e) = groups_before.save(game_dir) {
            log::warn!("pack update: can't restore the pack groups: {e}");
        }
        if options_done && let Err(e) = std::fs::rename(&new_options, &old_options) {
            log::warn!("pack update: can't restore {from}.txt: {e}");
        }
        let mut config_restored = true;
        if config_done {
            let restored = match &config_before {
                Some(bytes) => crate::storage::write_atomic(&config, bytes),
                None => Ok(()),
            };
            if let Err(e) = restored {
                config_restored = false;
                log::warn!("pack update: can't restore {}: {e}", config.display());
            }
        }
        // If the settings still point at the new name, the new file has to stay.
        if config_restored {
            discard_new(&dir, to);
        }
        return Err(e);
    }
    // The old file is gone for good; a stale index entry is harmless.
    if let Err(e) = pack_index::forget(&dir, from) {
        log::info!("pack update: can't drop {from} from the pack index: {e}");
    }
    Ok(())
}

/// Throw away a downloaded file that wasn't taken into use.
fn discard_new(dir: &Path, name: &str) {
    let _ = std::fs::remove_file(dir.join(name));
    let _ = pack_index::forget(dir, name);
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
        let active = HashSet::new();
        match_updates(
            kind,
            game,
            hashed,
            &active,
            &map(current),
            &map(latest),
            &titles,
        )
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

    fn update(from: &str, to: &str) -> PackUpdate {
        PackUpdate {
            file_name: from.into(),
            project_id: "P".into(),
            title: "Fancy".into(),
            current: "v1".into(),
            latest: "v2".into(),
            new_file_name: to.into(),
            sha1: String::new(),
            version: version("v2", "P", to, "release", "2024-06-01T00:00:00Z"),
        }
    }

    /// A game folder with both pack files, `options.txt` and a group on the old name.
    fn game_with_packs() -> tempfile::TempDir {
        let game = tempfile::tempdir().unwrap();
        let packs = game.path().join("resourcepacks");
        fs::create_dir(&packs).unwrap();
        fs::write(packs.join("Fancy-1.zip"), b"old").unwrap();
        fs::write(packs.join("Fancy-2.zip"), b"new").unwrap();
        fs::write(game.path().join("options.txt"), OPTIONS).unwrap();
        let mut groups = PackGroups::default();
        groups.set(PackKind::Resource, "Fancy-1.zip", Some("PvP"));
        groups.save(game.path()).unwrap();
        game
    }

    #[test]
    fn swap_in_moves_everything_to_the_new_name() {
        let game = game_with_packs();
        swap_in(
            PackKind::Resource,
            game.path(),
            "1.21.1",
            &update("Fancy-1.zip", "Fancy-2.zip"),
        )
        .unwrap();
        let packs = game.path().join("resourcepacks");
        assert!(!packs.join("Fancy-1.zip").exists() && packs.join("Fancy-2.zip").is_file());
        let options = fs::read_to_string(game.path().join("options.txt")).unwrap();
        assert!(options.contains("file/Fancy-2.zip") && !options.contains("Fancy-1"));
        let groups = PackGroups::load(game.path());
        assert_eq!(
            groups.group_of(PackKind::Resource, "Fancy-2.zip"),
            Some("PvP")
        );
    }

    #[test]
    fn failing_to_remove_the_old_file_rolls_everything_back() {
        let game = game_with_packs();
        let packs = game.path().join("resourcepacks");
        // A non-empty folder can't be removed as a file.
        fs::remove_file(packs.join("Fancy-1.zip")).unwrap();
        fs::create_dir(packs.join("Fancy-1.zip")).unwrap();
        fs::write(packs.join("Fancy-1.zip/pack.mcmeta"), b"{}").unwrap();
        let err = swap_in(
            PackKind::Resource,
            game.path(),
            "1.21.1",
            &update("Fancy-1.zip", "Fancy-2.zip"),
        );
        assert!(err.is_err());
        assert_eq!(
            fs::read_to_string(game.path().join("options.txt")).unwrap(),
            OPTIONS
        );
        assert!(packs.join("Fancy-1.zip").is_dir() && !packs.join("Fancy-2.zip").exists());
        let groups = PackGroups::load(game.path());
        assert_eq!(
            groups.group_of(PackKind::Resource, "Fancy-1.zip"),
            Some("PvP")
        );
        assert_eq!(groups.group_of(PackKind::Resource, "Fancy-2.zip"), None);
    }

    #[test]
    fn failing_to_save_the_groups_restores_the_settings() {
        let game = game_with_packs();
        // The groups file's folder can't be written to; options.txt lives elsewhere.
        let config = game.path().join("config");
        let mut perms = fs::metadata(&config).unwrap().permissions();
        #[allow(clippy::permissions_set_readonly_false)]
        perms.set_readonly(true);
        fs::set_permissions(&config, perms.clone()).unwrap();
        if fs::write(config.join("probe"), b"").is_ok() {
            // Running as a user that ignores permissions (root): can't make the save fail.
            return;
        }
        let result = swap_in(
            PackKind::Resource,
            game.path(),
            "1.21.1",
            &update("Fancy-1.zip", "Fancy-2.zip"),
        );
        #[allow(clippy::permissions_set_readonly_false)]
        perms.set_readonly(false);
        fs::set_permissions(&config, perms).unwrap();
        assert!(result.is_err());
        assert_eq!(
            fs::read_to_string(game.path().join("options.txt")).unwrap(),
            OPTIONS
        );
        let packs = game.path().join("resourcepacks");
        assert!(packs.join("Fancy-1.zip").is_file() && !packs.join("Fancy-2.zip").exists());
    }

    #[test]
    fn unreadable_iris_properties_is_an_error_not_a_skip() {
        let game = tempfile::tempdir().unwrap();
        fs::create_dir_all(game.path().join("config/iris.properties")).unwrap();
        let r = packs::rename_active(PackKind::Shader, game.path(), "1.21.1", "a.zip", "b.zip");
        assert!(r.is_err());
    }

    #[test]
    fn copies_and_name_clashes_are_offered_once() {
        let old = version("v1", "P", "Fancy-1.zip", "release", "2024-01-01T00:00:00Z");
        let new = version("v2", "P", "Fancy-2.zip", "release", "2024-06-01T00:00:00Z");
        let check = run(
            PackKind::Resource,
            "1.21.1",
            &[
                pack("Fancy-1.zip", "h1"),
                pack("Fancy-1 (copy).zip", "h1"),
                pack("Other.zip", "h2"),
            ],
            &[("h1", old.clone()), ("h2", old)],
            &[("h1", new.clone()), ("h2", new)],
        );
        assert_eq!(check.updates.len(), 1);
        // Shortest name wins when none of them is in use.
        assert_eq!(check.updates[0].file_name, "Other.zip");
        assert_eq!(check.up_to_date, 2, "both skipped duplicates are counted");
    }

    /// `check()` hands `match_updates` the packs sorted by file name, where a space sorts
    /// before the dot of "Fancy-1.zip".
    fn copy_case(active: &[&str]) -> UpdateCheck {
        let old = version("v1", "P", "Fancy-1.zip", "release", "2024-01-01T00:00:00Z");
        let new = version("v2", "P", "Fancy-2.zip", "release", "2024-06-01T00:00:00Z");
        let mut hashed = vec![pack("Fancy-1.zip", "h1"), pack("Fancy-1 (copy).zip", "h1")];
        hashed.sort_by(|a, b| a.file_name.cmp(&b.file_name));
        assert_eq!(hashed[0].file_name, "Fancy-1 (copy).zip");
        let map = |v: Version| HashMap::from([("h1".to_owned(), v)]);
        let active = active.iter().map(|s| (*s).to_owned()).collect();
        match_updates(
            PackKind::Resource,
            "1.21.1",
            &hashed,
            &active,
            &map(old),
            &map(new),
            &HashMap::new(),
        )
    }

    #[test]
    fn the_original_is_offered_over_its_sorted_first_copy() {
        let check = copy_case(&[]);
        assert_eq!(check.updates.len(), 1);
        assert_eq!(check.updates[0].file_name, "Fancy-1.zip");
        assert_eq!(check.up_to_date, 1, "the skipped copy is counted");
    }

    #[test]
    fn the_enabled_copy_is_offered_over_the_original() {
        let check = copy_case(&["Fancy-1 (copy).zip"]);
        assert_eq!(check.updates.len(), 1);
        assert_eq!(check.updates[0].file_name, "Fancy-1 (copy).zip");
    }
}
