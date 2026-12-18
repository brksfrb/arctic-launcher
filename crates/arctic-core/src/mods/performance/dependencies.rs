//! Reconcile the Performance set against the dependencies the loader will see.

use std::collections::{BTreeMap, HashSet};
use std::fs;
use std::path::Path;

use super::{ModIndex, clear_pending, index_path, record_pending};
use crate::error::IoContext;
use crate::loaders::LoaderKind;
use crate::migrate::{deps, detect};
use crate::mods::{self, resolve::Planned};
use crate::{Error, Progress, Result};

pub(super) const FABRIC_API: &str = "P7dR8mSH";

fn project_for(id: &str) -> &str {
    match id {
        "fabric" | "fabric-api" => FABRIC_API,
        "cloth-config2" => "cloth-config",
        _ => id,
    }
}

/// Requirements from enabled, indexed jars that no enabled jar provides.
/// Use file names for ownership even when a nested jar declared the dependency.
fn missing(mods_dir: &Path, index: &ModIndex, loader: LoaderKind) -> BTreeMap<String, Vec<String>> {
    let (managed, others): (Vec<_>, Vec<_>) = deps::jars(mods_dir).partition(|path| {
        path.file_name()
            .and_then(|f| f.to_str())
            .is_some_and(|file| index.by_file(file).is_some())
    });
    let mut provided = HashSet::new();
    let mut required = BTreeMap::new();
    for path in managed {
        let (ids, needs) = deps::fabric_ids(&path, loader);
        provided.extend(ids);
        if let Some(file) = path.file_name().and_then(|f| f.to_str())
            && !needs.is_empty()
        {
            required.insert(file.to_owned(), needs);
        }
    }
    // Player jars matter only for requirements the managed set does not
    // already cover. In a large pack, stop as soon as we've found them.
    let mut unmet: HashSet<_> = required
        .values()
        .flatten()
        .filter(|id| !provided.contains(*id))
        .collect();
    for path in others {
        if unmet.is_empty() {
            return BTreeMap::new();
        }
        for id in deps::fabric_ids(&path, loader).0 {
            unmet.remove(&id);
        }
    }
    required
        .iter()
        .filter_map(|(file, needs)| {
            let mut absent: Vec<_> = needs
                .iter()
                .filter(|id| unmet.contains(id))
                .cloned()
                .collect();
            absent.sort_unstable();
            (!absent.is_empty()).then(|| (file.clone(), absent))
        })
        .collect()
}

/// `Ok(true)`: nothing was missing (nothing was fetched or taken out).
pub(super) fn check(
    game_dir: &Path,
    game_version: &str,
    loader: LoaderKind,
    progress: Progress,
) -> Result<bool> {
    let index_file = index_path(game_dir);
    let mods_dir = game_dir.join("mods");
    reconcile(&mods_dir, &index_file, game_version, loader, |id| {
        install_missing(id, game_version, loader, game_dir, progress)
    })
}

fn reconcile(
    mods_dir: &Path,
    index_file: &Path,
    game_version: &str,
    loader: LoaderKind,
    mut fetch: impl FnMut(&str) -> Result<()>,
) -> Result<bool> {
    let mut index = ModIndex::load(index_file)?;
    if index.mods.is_empty() || missing(mods_dir, &index, loader).is_empty() {
        return Ok(true);
    }

    // Check the full API before fetching or changing anything. The launch path
    // applies the slim API again after the Performance set has been checked.
    mods::slim_api::undo(mods_dir)?;
    let mut attempted = HashSet::new();
    loop {
        let absent = missing(mods_dir, &index, loader);
        if absent.is_empty() {
            return Ok(false);
        }

        let mut installed = false;
        for id in absent.values().flatten() {
            if attempted.insert(id.clone()) {
                match fetch(id) {
                    Ok(()) => {
                        installed = true;
                        break;
                    }
                    Err(e) => {
                        log::warn!("performance mods: couldn't add {id} for {game_version}: {e}")
                    }
                }
            }
        }
        if installed {
            index = ModIndex::load(index_file)?;
            continue;
        }

        // Check again after removing these jars: other managed mods may have
        // depended on one of them. Player jars are never changed here.
        for (file, ids) in absent {
            log::warn!(
                "{file} skipped for {game_version}: missing {}",
                ids.join(", ")
            );
            mods::files::delete(mods_dir, &file)?;
            index = index.without_file(&file);
        }
        index.save(index_file)?;
    }
}

fn install_missing(
    id: &str,
    game_version: &str,
    loader: LoaderKind,
    game_dir: &Path,
    progress: Progress,
) -> Result<()> {
    let project = project_for(id);
    let mods_dir = game_dir.join("mods");
    let current = ModIndex::load(&index_path(game_dir))?;
    let existing = mods::installed_projects(&current, &mods_dir);
    let (mut plan, mut failed, dropped) = mods::plan_many(
        &[project],
        game_version,
        LoaderKind::Fabric,
        &existing,
        &mods::owned_files(&current),
        &mods_dir,
    );
    mods::apply_dropped(
        &dropped,
        game_version,
        &mods_dir,
        &index_path(game_dir),
        progress,
        true,
    );
    if let Some((_, error)) = failed.pop() {
        return Err(error);
    }
    // An enabled copy that could not satisfy the requirement, or a disabled
    // copy, should not be replaced by a dependency repair.
    if plan
        .iter()
        .any(|p| existing.contains(&p.version.project_id))
    {
        return Err(Error::Other(format!("{project} is already installed")));
    }
    for p in &mut plan {
        p.dependency = true;
    }
    let present: HashSet<_> = deps::jars(&mods_dir)
        .flat_map(|p| deps::fabric_ids(&p, loader).0)
        .collect();
    install_plan(&plan, &current, game_dir, progress, |staging| {
        let providers: Vec<_> = deps::jars(staging).collect();
        if !providers
            .iter()
            .any(|path| deps::fabric_ids(path, loader).0.contains(id))
        {
            return Err(Error::Other(format!(
                "project {project} does not provide {id}"
            )));
        }
        // Resolving a mod id as a slug can find another build of an existing
        // mod, including one the player installed by hand.
        for jar in providers {
            if let Some((mod_id, _)) = detect::mod_identity(&jar)
                && present.contains(&mod_id)
            {
                return Err(Error::Other(format!("{mod_id} is already provided")));
            }
        }
        Ok(())
    })?;
    Ok(())
}

/// Download a batch outside the loader's view and validate it before
/// publishing any files. A failed CDN request can otherwise leave unindexed
/// jars in the live mods directory.
pub(super) fn install_plan(
    plan: &[Planned],
    current: &ModIndex,
    game_dir: &Path,
    progress: Progress,
    validate: impl FnOnce(&Path) -> Result<()>,
) -> Result<Vec<mods::InstalledMod>> {
    install_plan_with(
        plan,
        current,
        game_dir,
        validate,
        |jobs| crate::net::download_all("Downloading mods", jobs, progress),
        mods::with_project_info,
    )
}

/// What already holds a planned file name in the mods folder.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Occupant {
    /// Nothing, or this project's own indexed copy: installed as always.
    Ours,
    /// Ours under another project, and the very file Modrinth serves (same
    /// SHA-1): moved over to this project as it is, nothing downloaded.
    SameFile,
    /// Ours under another project, another file: downloaded, then moved over
    /// only when the download is the same mod (same mod id).
    Unknown,
}

/// `None`: the name is taken by a jar that isn't ours (dropped in by the
/// player, installed through the instance's own mod list, or a leftover), or
/// only by a switched-off copy. Such a jar is left exactly as it is: owning it
/// would let a version switch or turning Performance off delete it. A jar of
/// that name is usually the mod itself, so the loader still finds it.
fn occupant(
    mods_dir: &Path,
    entry: &mods::InstalledMod,
    sha1: Option<&str>,
    current: &ModIndex,
) -> Option<Occupant> {
    if !mods::files::exists(mods_dir, &entry.file_name) {
        return Some(Occupant::Ours);
    }
    let owner = current.by_file(&entry.file_name)?;
    if owner.project_id == entry.project_id {
        return Some(Occupant::Ours);
    }
    let on_disk = mods_dir.join(&entry.file_name);
    if !on_disk.is_file() {
        return None;
    }
    let same = sha1.is_some_and(|want| {
        crate::net::sha1_file(&on_disk).is_ok_and(|have| have.eq_ignore_ascii_case(want))
    });
    Some(if same {
        Occupant::SameFile
    } else {
        Occupant::Unknown
    })
}

/// [`install_plan`] with the downloads and the title lookup given.
///
/// A planned file name that is already taken does not stop the batch (crash
/// #1074: a leftover Fzzy Config jar kept Fabric Language Kotlin out). Only
/// that entry is affected: a jar that isn't ours is left as it is and not
/// downloaded again, one of ours under another project is moved over when it
/// is the same file or the same mod, and anything else keeps its place. The
/// rest of the batch (and the dependency check after it) goes on.
pub(super) fn install_plan_with(
    plan: &[Planned],
    current: &ModIndex,
    game_dir: &Path,
    validate: impl FnOnce(&Path) -> Result<()>,
    download: impl FnOnce(Vec<crate::net::DownloadJob>) -> Result<()>,
    project_info: impl FnOnce(Vec<mods::InstalledMod>) -> Vec<mods::InstalledMod>,
) -> Result<Vec<mods::InstalledMod>> {
    if plan.is_empty() {
        return Ok(Vec::new());
    }
    let mods_dir = game_dir.join("mods");
    fs::create_dir_all(&mods_dir).at(&mods_dir)?;
    let staging = tempfile::Builder::new()
        .prefix(".arctic-performance-")
        .tempdir_in(&mods_dir)
        .at(&mods_dir)?;
    let (entries, jobs) = mods::prepare(plan, &mods_dir)?;
    let mut kept: Vec<(mods::InstalledMod, Occupant)> = Vec::new();
    let mut downloads = Vec::new();
    for (entry, mut job) in entries.into_iter().zip(jobs) {
        // One file per name, compared as Windows does.
        if let Some((first, _)) = kept
            .iter_mut()
            .find(|(k, _)| k.file_name.eq_ignore_ascii_case(&entry.file_name))
        {
            if first.project_id == entry.project_id {
                first.dependency &= entry.dependency;
            } else {
                log::warn!(
                    "performance mods: {} of {} has the same file name as {}; left out",
                    entry.file_name,
                    entry.project_id,
                    first.project_id
                );
            }
            continue;
        }
        let Some(occupant) = occupant(&mods_dir, &entry, job.sha1.as_deref(), current) else {
            log::warn!(
                "performance mods: {} is already in the mods folder and isn't ours; left as it is",
                entry.file_name
            );
            continue;
        };
        let fetch = match occupant {
            Occupant::Ours => !job.is_satisfied(),
            Occupant::SameFile => false,
            Occupant::Unknown => true,
        };
        if fetch {
            job.dest = staging.path().join(&entry.file_name);
            downloads.push(job);
        }
        kept.push((entry, occupant));
    }
    download(downloads)?;
    // One of ours under another project is replaced only by the same mod.
    kept.retain(|(entry, occupant)| {
        if *occupant != Occupant::Unknown {
            return true;
        }
        let staged = staging.path().join(&entry.file_name);
        let theirs = detect::mod_identity(&mods_dir.join(&entry.file_name)).map(|(id, _)| id);
        let same = theirs.is_some() && theirs == detect::mod_identity(&staged).map(|(id, _)| id);
        if !same {
            log::warn!(
                "performance mods: {} is another of our mods' file; {} left out",
                entry.file_name,
                entry.project_id
            );
            let _ = fs::remove_file(&staged);
        }
        same
    });
    if kept.is_empty() {
        return Ok(Vec::new());
    }
    // A file moved over to another project no longer counts as its old
    // project's: recording that project's new build must not delete it.
    let mut base = current.clone();
    for (entry, occupant) in &kept {
        if *occupant != Occupant::Ours {
            log::info!(
                "performance mods: {} now counts as {}'s",
                entry.file_name,
                entry.project_id
            );
            base = base.without_file(&entry.file_name);
        }
    }
    let entries = project_info(kept.into_iter().map(|(entry, _)| entry).collect());
    validate(staging.path())?;

    record_pending(game_dir, &entries, current)?;
    let result = (|| {
        for entry in &entries {
            let from = staging.path().join(&entry.file_name);
            if from.is_file() {
                let to = mods_dir.join(&entry.file_name);
                fs::rename(&from, &to).at(&to)?;
            }
        }
        mods::record(&base, &entries, &mods_dir)?.save(&index_path(game_dir))
    })();
    clear_pending(game_dir)?;
    result?;
    Ok(entries)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::mods::InstalledMod;
    use serde_json::{Value, json};
    use std::io::Write;

    fn jar(path: &Path, metadata: Value) {
        let mut zip = zip::ZipWriter::new(fs::File::create(path).unwrap());
        zip.start_file("fabric.mod.json", zip::write::SimpleFileOptions::default())
            .unwrap();
        zip.write_all(metadata.to_string().as_bytes()).unwrap();
        zip.finish().unwrap();
    }

    fn entry(project: &str, file: &str, dependency: bool) -> InstalledMod {
        InstalledMod {
            project_id: project.into(),
            version_id: "v".into(),
            title: project.into(),
            version_number: "1".into(),
            file_name: file.into(),
            icon_url: None,
            dependency,
        }
    }

    #[test]
    fn repairs_entityculling_without_a_modrinth_dependency() {
        let game = tempfile::tempdir().unwrap();
        let mods = game.path().join("mods");
        fs::create_dir(&mods).unwrap();
        let index = index_path(game.path());
        let current = ModIndex::default().with(entry("NNAgCjsB", "culling.jar", false));
        current.save(&index).unwrap();
        jar(
            &mods.join("culling.jar"),
            json!({"id": "entityculling", "version": "1.5.2", "depends": {
                "minecraft": "1.19", "fabricloader": "*", "fabric": "*"
            }, "recommends": {"optional_lib": "*"}}),
        );
        // The player's disabled API doesn't provide anything to the loader.
        jar(&mods.join("old-api.jar.disabled"), json!({"id": "fabric"}));

        reconcile(&mods, &index, "1.19", LoaderKind::Fabric, |id| {
            assert_eq!(id, "fabric");
            assert_eq!(project_for(id), FABRIC_API);
            let file = "fabric-api-0.58.0.jar";
            jar(
                &mods.join(file),
                json!({"id": "fabric", "version": "0.58.0"}),
            );
            current.with(entry(FABRIC_API, file, true)).save(&index)
        })
        .unwrap();
        assert!(mods.join("culling.jar").is_file());
        assert!(mods.join("old-api.jar.disabled").is_file());
        assert!(
            ModIndex::load(&index)
                .unwrap()
                .by_project(FABRIC_API)
                .unwrap()
                .dependency
        );
        reconcile(&mods, &index, "1.19", LoaderKind::Fabric, |_| {
            panic!("the cached set already has Fabric API")
        })
        .unwrap();
    }

    #[test]
    fn skips_unrepairable_managed_jars_and_their_dependents() {
        let game = tempfile::tempdir().unwrap();
        let mods = game.path().join("mods");
        fs::create_dir(&mods).unwrap();
        let index = index_path(game.path());
        ModIndex::default()
            .with(entry("NNAgCjsB", "culling.jar", false))
            .with(entry("extra", "extra.jar", false))
            .save(&index)
            .unwrap();
        jar(
            &mods.join("culling.jar"),
            json!({"id": "entityculling", "depends": {"fabric": "*"}}),
        );
        jar(
            &mods.join("extra.jar"),
            json!({"id": "extra", "depends": {"entityculling": "*"}}),
        );
        jar(
            &mods.join("player.jar"),
            json!({"id": "player", "depends": {"fabric": "*"}}),
        );
        let mut attempted = Vec::new();
        reconcile(&mods, &index, "1.19", LoaderKind::Quilt, |id| {
            attempted.push(id.to_owned());
            Err(Error::Http("offline".into()))
        })
        .unwrap();
        assert_eq!(attempted, ["fabric", "entityculling"]);
        assert!(!mods.join("culling.jar").exists());
        assert!(!mods.join("extra.jar").exists());
        assert!(mods.join("player.jar").is_file());
        assert!(ModIndex::load(&index).unwrap().mods.is_empty());
    }
}

/// An in-memory Modrinth for tests: releases with their jar bytes, served
/// without the network.
#[cfg(test)]
pub(super) mod shelf {
    use super::*;
    use crate::mods::modrinth::Version;
    use serde_json::{Value, json};
    use std::sync::Mutex;

    pub fn jar(id: &str, version: &str, depends: Value) -> Vec<u8> {
        use std::io::{Cursor, Write};
        let mut zip = zip::ZipWriter::new(Cursor::new(Vec::new()));
        zip.start_file("fabric.mod.json", zip::write::SimpleFileOptions::default())
            .unwrap();
        let meta = json!({"schemaVersion": 1, "id": id, "version": version, "depends": depends});
        zip.write_all(meta.to_string().as_bytes()).unwrap();
        zip.finish().unwrap().into_inner()
    }

    pub struct Release {
        pub project: &'static str,
        pub id: &'static str,
        pub game: &'static str,
        pub file: &'static str,
        /// Required Modrinth projects.
        pub needs: Vec<&'static str>,
        pub bytes: Vec<u8>,
    }

    #[derive(Default)]
    pub struct Shelf {
        pub releases: Vec<Release>,
        /// File names fetched so far.
        pub fetched: Mutex<Vec<String>>,
    }

    impl Shelf {
        pub fn add(
            mut self,
            project: &'static str,
            id: &'static str,
            game: &'static str,
            file: &'static str,
            needs: &[&'static str],
            bytes: Vec<u8>,
        ) -> Self {
            self.releases.push(Release {
                project,
                id,
                game,
                file,
                needs: needs.to_vec(),
                bytes,
            });
            self
        }

        fn release(&self, id: &str) -> &Release {
            self.releases.iter().find(|r| r.id == id).unwrap()
        }

        pub fn version(&self, id: &str) -> Version {
            use sha1::Digest;
            let r = self.release(id);
            let deps: Vec<_> = r
                .needs
                .iter()
                .map(|p| json!({"project_id": p, "dependency_type": "required"}))
                .collect();
            serde_json::from_value(json!({
                "id": r.id, "project_id": r.project, "version_number": r.id,
                "version_type": "release", "date_published": "2026-01-01T00:00:00Z",
                "game_versions": [r.game], "loaders": ["fabric"],
                "files": [{"url": format!("https://cdn/{}", r.id), "filename": r.file,
                           "primary": true, "size": r.bytes.len(),
                           "hashes": {"sha1": hex::encode(sha1::Sha1::digest(&r.bytes))}}],
                "dependencies": deps,
            }))
            .unwrap()
        }

        pub fn planned(&self, id: &str, dependency: bool) -> Planned {
            Planned {
                version: self.version(id),
                dependency,
            }
        }

        /// The download step: writes each release's bytes where it was asked for.
        pub fn download(&self, jobs: Vec<crate::net::DownloadJob>) -> Result<()> {
            for job in jobs {
                let id = job.url.trim_start_matches("https://cdn/");
                let r = self.release(id);
                fs::write(&job.dest, &r.bytes).unwrap();
                self.fetched.lock().unwrap().push(r.file.to_owned());
            }
            Ok(())
        }

        pub fn fetched(&self) -> Vec<String> {
            self.fetched.lock().unwrap().clone()
        }

        /// [`install_plan_with`] over this shelf, nothing checked.
        pub fn install(
            &self,
            plan: &[Planned],
            current: &ModIndex,
            game_dir: &Path,
        ) -> Result<Vec<mods::InstalledMod>> {
            install_plan_with(
                plan,
                current,
                game_dir,
                |_| Ok(()),
                |jobs| self.download(jobs),
                |m| m,
            )
        }
    }

    impl crate::mods::resolve::VersionSource for Shelf {
        fn project_versions(&self, project: &str) -> Result<Vec<Version>> {
            Ok(self
                .releases
                .iter()
                .filter(|r| r.project == project)
                .map(|r| self.version(r.id))
                .collect())
        }

        fn version(&self, id: &str) -> Result<Version> {
            Ok(Shelf::version(self, id))
        }
    }

    impl crate::mods::breaks::Inspect for Shelf {
        fn facts(&self, _: &Version) -> Option<crate::crash_conflicts::InstalledMod> {
            None
        }
    }
}

/// Crash #1074: a planned file name that is already taken.
#[cfg(test)]
mod taken_names {
    use super::shelf::{Shelf, jar};
    use super::*;
    use serde_json::json;

    const FZZY: &str = "fzzy_config-0.7.7+fix3+26.3.jar";
    const KOTLIN: &str = "fabric-language-kotlin-1.13.11.jar";

    fn shelf() -> Shelf {
        Shelf::default()
            .add(
                "fzzy",
                "fzzy-263",
                "26.3",
                FZZY,
                &["flk"],
                jar(
                    "fzzy_config",
                    "0.7.7+fix3+26.3",
                    json!({"fabric-language-kotlin": ">=1.13.11"}),
                ),
            )
            .add(
                "flk",
                "flk-263",
                "26.3",
                KOTLIN,
                &[],
                jar("fabric-language-kotlin", "1.13.11", json!({})),
            )
    }

    fn game() -> (tempfile::TempDir, std::path::PathBuf) {
        let dir = tempfile::tempdir().unwrap();
        let game = dir.path().join("minecraft");
        fs::create_dir_all(game.join("mods")).unwrap();
        (dir, game)
    }

    fn index(game: &Path) -> ModIndex {
        ModIndex::load(&index_path(game)).unwrap()
    }

    fn ours(project: &str, file: &str) -> mods::InstalledMod {
        mods::InstalledMod {
            project_id: project.into(),
            version_id: "v".into(),
            title: project.into(),
            version_number: "1".into(),
            file_name: file.into(),
            icon_url: None,
            dependency: true,
        }
    }

    fn fzzy_and_kotlin(shelf: &Shelf) -> [Planned; 2] {
        [
            shelf.planned("fzzy-263", true),
            shelf.planned("flk-263", true),
        ]
    }

    fn no_staging_left(game: &Path) {
        let left: Vec<_> = fs::read_dir(game.join("mods"))
            .unwrap()
            .map(|e| e.unwrap().file_name().to_string_lossy().into_owned())
            .filter(|n| n.starts_with(".arctic-performance-"))
            .collect();
        assert!(left.is_empty(), "{left:?}");
        assert!(!game.join(".arctic/performance-pending.json").exists());
    }

    /// The reported case: Fzzy Config's jar is there but not in the index. It is left as it is
    /// (it may be the player's) and Kotlin, which it needs, still installs.
    #[test]
    fn a_jar_that_isnt_ours_is_left_as_it_is_and_the_rest_installs() {
        let shelf = shelf();
        let same = shelf.releases[0].bytes.clone();
        let other_mod = jar("something_else", "1", json!({}));
        let other_build = jar("fzzy_config", "0.7.6", json!({}));
        for theirs in [same, other_mod, other_build] {
            let (_dir, game) = game();
            let mods = game.join("mods");
            fs::write(mods.join(FZZY), &theirs).unwrap();
            let installed = shelf
                .install(&fzzy_and_kotlin(&shelf), &ModIndex::default(), &game)
                .unwrap();
            assert_eq!(installed.len(), 1);
            assert_eq!(installed[0].file_name, KOTLIN);
            assert_eq!(fs::read(mods.join(FZZY)).unwrap(), theirs, "untouched");
            let index = index(&game);
            assert!(index.by_file(FZZY).is_none(), "not taken over");
            assert_eq!(index.by_file(KOTLIN).unwrap().project_id, "flk");
            assert!(mods.join(KOTLIN).is_file());
            no_staging_left(&game);
        }
        assert_eq!(
            shelf.fetched(),
            [KOTLIN, KOTLIN, KOTLIN],
            "Fzzy is never fetched"
        );
    }

    #[test]
    fn our_same_jar_under_another_project_is_moved_over_without_a_download() {
        let (_dir, game) = game();
        let shelf = shelf();
        let mods = game.join("mods");
        let bytes = shelf.releases[0].bytes.clone();
        fs::write(mods.join(FZZY), &bytes).unwrap();
        let current = ModIndex::default().with(ours("old-fzzy", FZZY));
        current.save(&index_path(&game)).unwrap();
        shelf
            .install(&fzzy_and_kotlin(&shelf), &current, &game)
            .unwrap();
        assert_eq!(shelf.fetched(), [KOTLIN]);
        assert_eq!(fs::read(mods.join(FZZY)).unwrap(), bytes);
        let index = index(&game);
        assert_eq!(index.mods.len(), 2);
        assert_eq!(index.by_file(FZZY).unwrap().project_id, "fzzy");
        assert!(index.by_project("old-fzzy").is_none());
        no_staging_left(&game);
    }

    #[test]
    fn our_other_build_of_the_same_mod_under_another_project_is_replaced() {
        let (_dir, game) = game();
        let shelf = shelf();
        let mods = game.join("mods");
        fs::write(mods.join(FZZY), jar("fzzy_config", "0.7.6", json!({}))).unwrap();
        let current = ModIndex::default().with(ours("old-fzzy", FZZY));
        current.save(&index_path(&game)).unwrap();
        shelf
            .install(&fzzy_and_kotlin(&shelf), &current, &game)
            .unwrap();
        assert_eq!(shelf.fetched(), [FZZY, KOTLIN]);
        assert_eq!(fs::read(mods.join(FZZY)).unwrap(), shelf.releases[0].bytes);
        let index = index(&game);
        assert_eq!(index.mods.len(), 2);
        assert_eq!(index.by_file(FZZY).unwrap().project_id, "fzzy");
        assert!(index.by_project("old-fzzy").is_none());
        no_staging_left(&game);
    }

    #[test]
    fn another_of_our_mods_under_the_name_keeps_it_and_the_rest_still_installs() {
        let (_dir, game) = game();
        let shelf = shelf();
        let mods = game.join("mods");
        let theirs = jar("something_else", "1", json!({}));
        fs::write(mods.join(FZZY), &theirs).unwrap();
        let current = ModIndex::default().with(ours("else", FZZY));
        current.save(&index_path(&game)).unwrap();
        let installed = shelf
            .install(&fzzy_and_kotlin(&shelf), &current, &game)
            .unwrap();
        assert_eq!(installed.len(), 1);
        assert_eq!(installed[0].file_name, KOTLIN);
        assert_eq!(fs::read(mods.join(FZZY)).unwrap(), theirs, "not replaced");
        let index = index(&game);
        assert_eq!(index.by_file(FZZY).unwrap().project_id, "else");
        assert_eq!(index.by_file(KOTLIN).unwrap().project_id, "flk");
        no_staging_left(&game);

        // Nothing left to install: no error, nothing changed.
        let only = [shelf.planned("fzzy-263", true)];
        assert!(shelf.install(&only, &index, &game).unwrap().is_empty());
        assert_eq!(fs::read(mods.join(FZZY)).unwrap(), theirs);
        no_staging_left(&game);
    }

    /// The project that had the name before gets a build with another name in the same batch:
    /// recording it must not delete the file just moved over.
    #[test]
    fn a_moved_file_survives_its_old_projects_update() {
        let (_dir, game) = game();
        let shelf = shelf().add(
            "old-fzzy",
            "old-fzzy-2",
            "26.3",
            "old-fzzy-2.jar",
            &[],
            jar("old_fzzy", "2", json!({})),
        );
        let mods = game.join("mods");
        fs::write(mods.join(FZZY), &shelf.releases[0].bytes).unwrap();
        let current = ModIndex::default().with(ours("old-fzzy", FZZY));
        current.save(&index_path(&game)).unwrap();
        let plan = [
            shelf.planned("fzzy-263", true),
            shelf.planned("old-fzzy-2", true),
        ];
        shelf.install(&plan, &current, &game).unwrap();
        assert!(mods.join(FZZY).is_file());
        assert!(mods.join("old-fzzy-2.jar").is_file());
        let index = index(&game);
        assert_eq!(index.mods.len(), 2);
        assert_eq!(index.by_file(FZZY).unwrap().project_id, "fzzy");
        assert_eq!(
            index.by_project("old-fzzy").unwrap().file_name,
            "old-fzzy-2.jar"
        );
    }

    #[test]
    fn a_switched_off_copy_is_left_alone() {
        let (_dir, game) = game();
        let shelf = shelf();
        let mods = game.join("mods");
        fs::write(mods.join(format!("{KOTLIN}.disabled")), b"off").unwrap();
        // Even when it was ours under another project.
        let current = ModIndex::default().with(ours("old-kotlin", KOTLIN));
        let installed = shelf
            .install(&fzzy_and_kotlin(&shelf), &current, &game)
            .unwrap();
        assert_eq!(installed.len(), 1);
        assert_eq!(installed[0].file_name, FZZY);
        assert!(!mods.join(KOTLIN).exists());
        assert_eq!(
            fs::read(mods.join(format!("{KOTLIN}.disabled"))).unwrap(),
            b"off"
        );
        assert_eq!(
            index(&game).by_file(KOTLIN).unwrap().project_id,
            "old-kotlin"
        );
        no_staging_left(&game);
    }

    #[test]
    fn names_repeated_in_one_plan_are_installed_once() {
        let (_dir, game) = game();
        let shelf = shelf().add(
            "impostor",
            "impostor-263",
            "26.3",
            "FABRIC-LANGUAGE-KOTLIN-1.13.11.jar",
            &[],
            jar("impostor", "1", json!({})),
        );
        let plan = [
            shelf.planned("flk-263", true),
            shelf.planned("fzzy-263", true),
            // Asked for directly too: not only a dependency.
            shelf.planned("flk-263", false),
            // Another project's file with the same name (as Windows compares them).
            shelf.planned("impostor-263", false),
        ];
        let installed = shelf.install(&plan, &ModIndex::default(), &game).unwrap();
        assert_eq!(installed.len(), 2);
        assert_eq!(shelf.fetched(), [KOTLIN, FZZY]);
        let index = index(&game);
        assert_eq!(index.mods.len(), 2);
        assert!(!index.by_project("flk").unwrap().dependency);
        assert!(index.by_project("impostor").is_none());
        assert_eq!(
            fs::read(game.join("mods").join(KOTLIN)).unwrap(),
            shelf.releases[1].bytes
        );
        no_staging_left(&game);
    }
}
