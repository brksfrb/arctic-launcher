//! Mods: browsing and installing from Modrinth, and managing an instance's
//! `mods/` folder.
//!
//! Installed Modrinth mods are tracked in `<instance>/mods.json` so the UI
//! can show titles, icons and versions; jars dropped in by hand are listed
//! too (untracked). Disabled mods are renamed to `*.jar.disabled`, which is
//! what loaders ignore.

mod breaks;
pub mod builtin;
mod conflict_dependents;
pub mod datapack;
pub mod discovery;
pub mod duplicates;
mod exact;
mod files;
pub mod history;
mod identify;
mod index;
pub mod iris_auto;
pub mod java_guard;
pub mod malware;
pub mod modpack;
mod modrinth;
mod needs;
pub mod pack_groups;
pub mod pack_presets;
pub mod pack_index;
pub mod pack_info;
pub mod pack_preview;
pub mod pack_updates;
pub mod packs;
pub mod performance;
pub mod polarium;
mod resolve;
pub mod retarget;
pub mod slim_api;
mod staging;
#[cfg(test)]
mod tests;

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};

use crate::loaders::LoaderKind;
use crate::net::{DownloadJob, download_all};
use crate::{Error, Progress, ProgressInfo, Result};

pub use exact::{ExactReport, Skipped, Wanted, install_exact};
pub use identify::{Recognized, recognize};
use index::ModIndex;

/// The file names an index of ours tracks (none when it can't be read).
pub(crate) fn tracked_files(index: &Path) -> Vec<String> {
    ModIndex::load(index)
        .map(|i| i.mods.into_iter().map(|m| m.file_name).collect())
        .unwrap_or_default()
}
use modrinth::{Project, Version};
use resolve::{Planned, Target};

/// How search results are ordered.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum SortBy {
    #[default]
    Relevance,
    Downloads,
    Updated,
    Newest,
    Follows,
}

/// What kind of Modrinth project to search for.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Hash)]
pub enum ProjectType {
    #[default]
    Mod,
    Modpack,
    ResourcePack,
    Shader,
    DataPack,
    /// What Paper, Spigot and other servers load.
    Plugin,
}

impl ProjectType {
    /// The game-folder directory for instance-wide content.
    pub fn folder(self) -> Option<&'static str> {
        match self {
            ProjectType::Mod => Some("mods"),
            ProjectType::ResourcePack => Some("resourcepacks"),
            ProjectType::Shader => Some("shaderpacks"),
            ProjectType::Modpack | ProjectType::DataPack | ProjectType::Plugin => None,
        }
    }

    pub fn id(self) -> &'static str {
        match self {
            ProjectType::Mod => "mod",
            ProjectType::Modpack => "modpack",
            ProjectType::ResourcePack => "resourcepack",
            ProjectType::Shader => "shader",
            ProjectType::DataPack => "datapack",
            ProjectType::Plugin => "plugin",
        }
    }
}

#[derive(Debug, Clone, Default)]
pub struct SearchQuery {
    pub text: String,
    pub game_version: String,
    pub loader: Option<LoaderKind>,
    pub sort: SortBy,
    pub offset: usize,
    pub limit: usize,
    pub project_type: ProjectType,
    /// Categories the project must carry (all of them), as Modrinth names them.
    pub categories: Vec<String>,
    /// Loader ids (any of them). Added to `loader`'s own facet when both are set.
    pub loaders: Vec<String>,
    /// Which side the content must run on.
    pub environment: Option<Environment>,
    /// Filter packs and shaders by `game_version` too (mods and modpacks always are).
    pub strict_version: bool,
}

/// Where content runs, for the discovery filter.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Environment {
    Client,
    Server,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ProjectHit {
    pub project_id: String,
    pub slug: String,
    pub title: String,
    pub description: String,
    pub author: String,
    pub downloads: u64,
    pub follows: u64,
    pub icon_url: Option<String>,
    pub featured_gallery: Option<String>,
    pub categories: Vec<String>,
    /// Minecraft versions tagged on the project's files.
    pub game_versions: Vec<String>,
}

impl ProjectHit {
    /// Unknown version tags do not imply incompatibility.
    pub fn is_incompatible(&self, game_version: &str) -> bool {
        !game_version.trim().is_empty()
            && !self.game_versions.is_empty()
            && !self.game_versions.iter().any(|v| v == game_version)
    }
}

#[derive(Debug, Clone, Default)]
pub struct SearchPage {
    pub hits: Vec<ProjectHit>,
    pub total: usize,
}

/// Project details returned by Modrinth's project endpoint.
#[derive(Debug, Clone, Default, Deserialize)]
pub struct ProjectDetail {
    pub id: String,
    #[serde(default)]
    pub title: String,
    #[serde(default)]
    pub body: String,
    /// The short summary.
    #[serde(default)]
    pub description: String,
    #[serde(default)]
    pub downloads: u64,
    #[serde(default)]
    pub followers: u64,
    #[serde(default)]
    pub icon_url: Option<String>,
    #[serde(default)]
    pub categories: Vec<String>,
    #[serde(default)]
    pub client_side: String,
    #[serde(default)]
    pub server_side: String,
    #[serde(default)]
    pub game_versions: Vec<String>,
    #[serde(default)]
    pub loaders: Vec<String>,
    #[serde(default)]
    pub gallery: Vec<GalleryImage>,
}

impl ProjectDetail {
    /// The featured gallery thumbnail, or the first gallery thumbnail if none is featured.
    pub fn banner_url(&self) -> Option<&str> {
        self.gallery
            .iter()
            .find(|image| image.featured)
            .or_else(|| self.gallery.first())
            .map(|image| image.url.as_str())
    }
}

#[derive(Debug, Clone, Deserialize)]
pub struct GalleryImage {
    pub url: String,
    /// Original resolution; `url` can be a small API thumbnail.
    #[serde(default)]
    pub raw_url: Option<String>,
    #[serde(default)]
    pub title: Option<String>,
    #[serde(default)]
    pub description: Option<String>,
    #[serde(default)]
    pub featured: bool,
    #[serde(default)]
    pub ordering: i64,
}

/// Fetch a full project, including its gallery, away from the UI thread.
pub fn project_detail(id: &str) -> Result<ProjectDetail> {
    let mut project: ProjectDetail = modrinth::get_api(
        &format!("{}/project/{}", modrinth::API, modrinth::encode(id)),
        &format!("project {id}"),
    )?;
    project
        .gallery
        .sort_by_key(|image| (!image.featured, image.ordering));
    Ok(project)
}

/// Gallery images use a URL-keyed disk cache with a larger download limit and a total size cap.
pub fn gallery_image(url: &str, cache_dir: &Path) -> Result<Vec<u8>> {
    files::cached_image(url, cache_dir, 20 * 1024 * 1024, Some(256 * 1024 * 1024))
}

/// A Modrinth mod installed into an instance (from `mods.json`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct InstalledMod {
    pub project_id: String,
    pub version_id: String,
    pub title: String,
    pub version_number: String,
    pub file_name: String,
    pub icon_url: Option<String>,
    /// Installed only because another mod requires it.
    #[serde(default)]
    pub dependency: bool,
}

/// A jar in the mods folder, tracked (installed via Arctic) or not.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ModFile {
    /// File name without the `.disabled` suffix.
    pub file_name: String,
    pub enabled: bool,
    pub size: u64,
    pub tracked: Option<InstalledMod>,
}

/// Search Modrinth for mods.
///
/// `limit` is clamped to 1..=100 (0 means the default of 20). An empty
/// `game_version` searches all versions; packs always search all versions.
/// `loader` filters by loader (Quilt also matches Fabric mods).
pub fn search(query: &SearchQuery) -> Result<SearchPage> {
    modrinth::search(query)
}

/// Install the newest version of `project_id` compatible with the instance
/// (and its required dependencies) into `mods_dir`. Returns what was
/// installed. `index` is the instance's `mods.json`.
///
/// `project_id` may also be a slug. Dependencies whose project is already
/// installed are left alone; the requested project itself is always
/// (re)installed, replacing any other version of it. Everything is resolved
/// before anything is downloaded, so a missing dependency changes nothing.
pub fn install(
    project_id: &str,
    game_version: &str,
    loader: LoaderKind,
    mods_dir: &Path,
    index: &Path,
    progress: Progress,
) -> Result<Vec<InstalledMod>> {
    install_selected(
        project_id,
        None,
        game_version,
        loader,
        mods_dir,
        index,
        progress,
    )
}

/// Install the newest version of a server plugin that runs on one of `loaders` ("paper", "spigot"…),
/// with its required dependencies, into `plugins_dir`. An older version of it is replaced. `runs_on`
/// names the server in messages. Mod metadata checks don't apply to plugins.
pub fn install_plugin(
    project_id: &str,
    game_version: &str,
    loaders: &[&str],
    runs_on: &str,
    plugins_dir: &Path,
    index: &Path,
    progress: Progress,
) -> Result<Vec<InstalledMod>> {
    progress(ProgressInfo::stage("Resolving dependencies"));
    let target = Target {
        loaders,
        game_version,
        loader_name: runs_on,
        loader_version: None,
    };
    let current = ModIndex::load(index)?;
    let installed = installed_projects(&current, plugins_dir);
    let source = resolve::Modrinth {
        loaders,
        game_version,
    };
    let plan = resolve::resolve(project_id, target, &installed, &source)?;
    let (plugins, jobs) = prepare(&plan, plugins_dir)?;
    let plugins = with_project_info(plugins);
    download_all("Downloading plugins", jobs, progress)?;
    record(&current, &plugins, plugins_dir)?.save(index)?;
    Ok(plugins)
}

/// Install this exact mod version, retaining normal dependency resolution and replacement.
/// Incompatible roots are rejected before downloading anything.
pub fn install_version(
    version_id: &str,
    game_version: &str,
    loader: LoaderKind,
    mods_dir: &Path,
    index: &Path,
    progress: Progress,
) -> Result<Vec<InstalledMod>> {
    install_selected(
        "",
        Some(version_id),
        game_version,
        loader,
        mods_dir,
        index,
        progress,
    )
}

fn install_selected(
    project_id: &str,
    version_id: Option<&str>,
    game_version: &str,
    loader: LoaderKind,
    mods_dir: &Path,
    index: &Path,
    progress: Progress,
) -> Result<Vec<InstalledMod>> {
    progress(ProgressInfo::stage("Resolving dependencies"));
    let loaders = modrinth::compatible_loaders(loader, game_version);
    let target = Target {
        loaders: &loaders,
        game_version,
        loader_name: loader.label(),
        loader_version: None,
    };
    let current = ModIndex::load(index)?;
    let installed = needs::enabled_projects(&current, mods_dir);
    let source = resolve::Modrinth {
        loaders: &loaders,
        game_version,
    };
    let mut dropped = Vec::new();
    let mut dropped_ids: Vec<String> = Vec::new();
    let mut plan = match version_id {
        Some(id) => resolve::resolve_version(id, target, &installed, &source)?,
        None => {
            let mut plan = resolve::resolve(project_id, target, &installed, &source)?;
            dropped = settle_breaks(
                &mut plan,
                mods_dir,
                &owned_files(&current),
                target,
                &source,
                &breaks::JarFacts::new(mods_dir),
            );
            apply_dropped(&dropped, game_version, mods_dir, index, progress, true);
            dropped_ids = dropped.iter().map(|d| d.id.clone()).collect();
            plan
        }
    };
    let left = needs::prune_unmet(
        &mut plan,
        &needs::enabled_projects(&current, mods_dir),
        &dropped,
        mods_dir,
    );
    for l in &left {
        progress(ProgressInfo::stage(&l.notice()));
    }
    if let Some(l) = left.iter().find(|l| l.requested) {
        return Err(Error::Other(l.notice()));
    }
    let (mods, jobs) = prepare(&plan, mods_dir)?;
    let mods = with_project_info(mods);

    download_all("Downloading mods", jobs, progress)?;
    finish_install(&current, &mods, mods_dir, index, progress)?;
    disable_dependents_again(&dropped_ids, mods_dir, index);
    Ok(mods)
}

/// After the downloads: record the mods in the index, then move other copies
/// of the same mods (old versions, hand-added jars) to the backup folder and
/// drop them from the index too.
/// What this install added may need a mod that was left out for a conflict (crash #1239):
/// switched off the same reversible way, after the jars are in place. Local only.
fn disable_dependents_again(gone: &[String], mods_dir: &Path, index: &Path) {
    if gone.is_empty() {
        return;
    }
    let game_dir = mods_dir.parent().unwrap_or(mods_dir);
    let backup = duplicates::backup_root(index.parent().unwrap_or(mods_dir));
    for (file, need) in conflict_dependents::disable(game_dir, mods_dir, &backup, gone) {
        log::info!("{file} was turned off: it needs {need}, which was left out.");
    }
}

fn finish_install(
    current: &ModIndex,
    mods: &[InstalledMod],
    mods_dir: &Path,
    index: &Path,
    progress: Progress,
) -> Result<()> {
    record(current, mods, mods_dir)?.save(index)?;
    history::record(index, &current.mods, mods);
    let backup = duplicates::backup_root(index.parent().unwrap_or(mods_dir));
    let removed = duplicates::remove_leftovers(mods_dir, &backup, mods);
    if !removed.is_empty() {
        // The jars are already moved: a failed index write must not turn the install into an error.
        if let Err(e) = removed.forget_in(index, mods_dir) {
            log::warn!("mod index after removing duplicates: {e}");
        }
        progress(ProgressInfo::stage(&removed.notice()));
    }
    Ok(())
}

/// A project that couldn't be installed, and why.
pub type Failed = (String, crate::Error);

/// Install several projects at once: looked up side by side (Modrinth can
/// take seconds per answer), downloaded together. Returns what was
/// installed and, for each project that couldn't be, why.
pub fn install_many(
    projects: &[&str],
    game_version: &str,
    loader: LoaderKind,
    mods_dir: &Path,
    index: &Path,
    progress: Progress,
) -> Result<(Vec<InstalledMod>, Vec<Failed>)> {
    install_many_for_java(
        projects,
        game_version,
        loader,
        mods_dir,
        index,
        java_guard::default_major(game_version),
        progress,
    )
}

/// [`install_many`] for an instance whose Java major is `java_major` (`None`: unknown, so no
/// guard). An update that needs a newer Java than that is not installed: the old file stays and
/// the project is listed as failed.
pub fn install_many_for_java(
    projects: &[&str],
    game_version: &str,
    loader: LoaderKind,
    mods_dir: &Path,
    index: &Path,
    java_major: Option<u32>,
    progress: Progress,
) -> Result<(Vec<InstalledMod>, Vec<Failed>)> {
    install_many_inner(
        projects,
        game_version,
        loader,
        mods_dir,
        index,
        java_major,
        false,
        progress,
    )
}

/// [`install_many`] for a game-version switch (crash #1221): the projects being moved are not
/// "already installed" for the pinned required dependencies of the others. Iris 1.11.4 pins
/// Sodium 0.9.2; with Sodium tracked that pin was ignored, Sodium stayed at 0.9.4, which breaks
/// Iris, and Iris was left out. As for an untracked Sodium, the pin is followed and the mods that
/// need another Sodium move along.
pub(super) fn install_many_retarget(
    projects: &[&str],
    game_version: &str,
    loader: LoaderKind,
    mods_dir: &Path,
    index: &Path,
    progress: Progress,
) -> Result<(Vec<InstalledMod>, Vec<Failed>)> {
    install_many_inner(
        projects,
        game_version,
        loader,
        mods_dir,
        index,
        java_guard::default_major(game_version),
        true,
        progress,
    )
}

/// `installed` without the `moving` projects (see [`install_many_retarget`]).
fn not_moving(mut installed: HashSet<String>, moving: &[&str]) -> HashSet<String> {
    installed.retain(|p| !moving.contains(&p.as_str()));
    installed
}

#[allow(clippy::too_many_arguments)]
fn install_many_inner(
    projects: &[&str],
    game_version: &str,
    loader: LoaderKind,
    mods_dir: &Path,
    index: &Path,
    java_major: Option<u32>,
    retarget: bool,
    progress: Progress,
) -> Result<(Vec<InstalledMod>, Vec<Failed>)> {
    progress(ProgressInfo::stage("Finding mods"));
    let current = ModIndex::load(index)?;
    let mut installed = needs::enabled_projects(&current, mods_dir);
    if retarget {
        installed = not_moving(installed, projects);
    }
    let (plan, mut failed, dropped) = plan_many(
        projects,
        game_version,
        loader,
        &installed,
        &owned_files(&current),
        mods_dir,
    );
    apply_dropped(&dropped, game_version, mods_dir, index, progress, true);
    let dropped_ids: Vec<String> = dropped.iter().map(|d| d.id.clone()).collect();
    let mut plan = plan;
    let left = needs::prune_unmet(
        &mut plan,
        &needs::enabled_projects(&current, mods_dir),
        &dropped,
        mods_dir,
    );
    for l in left {
        progress(ProgressInfo::stage(&l.notice()));
        if l.requested {
            failed.push((l.project.clone(), Error::Other(l.notice())));
        }
    }
    if plan.is_empty() {
        return Ok((Vec::new(), failed));
    }
    let (mods, jobs) = prepare(&plan, mods_dir)?;
    let mods = with_project_info(mods);
    let mods = match java_major {
        None => {
            download_all("Downloading mods", jobs, progress)?;
            mods
        }
        Some(java) => {
            let backup = duplicates::backup_root(index.parent().unwrap_or(mods_dir));
            let staging = staging::Staging::open(mods_dir, &backup)?;
            let (kept, rejected) = stage_checked(
                &plan, mods, jobs, &current, &staging, mods_dir, &backup, java, progress,
            )?;
            failed.extend(rejected);
            kept
        }
    };
    if mods.is_empty() {
        return Ok((mods, failed));
    }
    finish_install(&current, &mods, mods_dir, index, progress)?;
    disable_dependents_again(&dropped_ids, mods_dir, index);
    Ok((mods, failed))
}

/// Download `jobs` into `staging` (next to the mods folder, never in it), drop the updates whose jar
/// needs more than Java `java`, and move the rest into `mods_dir`. Returns what was installed and
/// the projects left out. A failure leaves `mods_dir` as it was.
#[allow(clippy::too_many_arguments)]
fn stage_checked(
    plan: &[Planned],
    mods: Vec<InstalledMod>,
    mut jobs: Vec<DownloadJob>,
    current: &ModIndex,
    staging: &staging::Staging,
    mods_dir: &Path,
    backup: &Path,
    java: u32,
    progress: Progress,
) -> Result<(Vec<InstalledMod>, Vec<Failed>)> {
    for job in &mut jobs {
        job.dest = staging
            .path()
            .join(job.dest.file_name().unwrap_or_default());
    }
    let staged: Vec<PathBuf> = jobs.iter().map(|j| j.dest.clone()).collect();
    download_all("Downloading mods", jobs, progress)?;

    let mut rejected: Vec<(String, String)> = Vec::new();
    for (m, jar) in mods.iter().zip(&staged) {
        let Some(old) = current.by_project(&m.project_id) else {
            continue;
        };
        if let Some(need) = java_guard::required_major(jar).filter(|need| *need > java) {
            rejected.push((
                m.project_id.clone(),
                format!(
                    "{} {} needs Java {need}, but this instance runs Java {java}. Kept {}.",
                    m.title, m.version_number, old.file_name
                ),
            ));
        }
    }
    // A new file must not replace another mod's jar.
    for m in &mods {
        let taken = current
            .mods
            .iter()
            .any(|o| o.file_name == m.file_name && o.project_id != m.project_id);
        if taken && !rejected.iter().any(|(id, _)| *id == m.project_id) {
            rejected.push((
                m.project_id.clone(),
                format!(
                    "{} {} uses the file name {} of another mod, so it was left as it is.",
                    m.title, m.version_number, m.file_name
                ),
            ));
        }
    }
    // An update that requires a left-out project can't work either.
    loop {
        let more: Vec<(String, String)> = plan
            .iter()
            .zip(&mods)
            .filter(|(_, m)| !rejected.iter().any(|(id, _)| *id == m.project_id))
            .filter(|(p, m)| {
                current.by_project(&m.project_id).is_some()
                    && p.version.dependencies.iter().any(|d| {
                        d.dependency_type == "required"
                            && d.project_id
                                .as_ref()
                                .is_some_and(|id| rejected.iter().any(|(r, _)| r == id))
                    })
            })
            .map(|(_, m)| {
                (
                    m.project_id.clone(),
                    format!(
                        "{} {} needs a mod that needs a newer Java, so it was left as it is.",
                        m.title, m.version_number
                    ),
                )
            })
            .collect();
        if more.is_empty() {
            break;
        }
        rejected.extend(more);
    }

    let mut kept = Vec::new();
    let mut puts = Vec::new();
    for (m, jar) in mods.into_iter().zip(&staged) {
        if rejected.iter().any(|(id, _)| *id == m.project_id) {
            continue;
        }
        // Only the file of this project's own earlier version may be dropped; any other file
        // with that name (a hand-added jar) is kept in the backup folder.
        let replaces_own = current
            .by_project(&m.project_id)
            .is_some_and(|o| o.file_name == m.file_name);
        puts.push(staging::Put {
            from: jar.clone(),
            dest: mods_dir.join(&m.file_name),
            replaces_own,
        });
        kept.push(m);
    }
    staging::put_all(&puts, &staging.replaced(), backup).map_err(|(dest, e)| Error::io(dest, e))?;
    let failed = rejected
        .into_iter()
        .map(|(id, note)| {
            log::warn!("{note}");
            progress(ProgressInfo::stage(&note));
            (id, Error::UpdateSkipped(note))
        })
        .collect();
    Ok((kept, failed))
}

/// Would [`install_many`] change anything? Looks the projects up without
/// downloading: `Some(false)` when every one is installed and current,
/// `None` when Modrinth couldn't be asked about all of them. `present` says
/// whether a file of the index is there (it may be kept elsewhere for now).
pub fn updates_waiting(
    projects: &[&str],
    game_version: &str,
    loader: LoaderKind,
    mods_dir: &Path,
    index: &Path,
    present: &dyn Fn(&str) -> bool,
) -> Result<Option<bool>> {
    let loaders = modrinth::compatible_loaders(loader, game_version);
    let target = Target {
        loaders: &loaders,
        game_version,
        loader_name: loader.label(),
        loader_version: None,
    };
    let source = resolve::Modrinth {
        loaders: &loaders,
        game_version,
    };
    updates_waiting_with(
        projects,
        target,
        mods_dir,
        index,
        present,
        &source,
        &breaks::JarFacts::new(mods_dir),
    )
}

/// [`updates_waiting`] with the version source and the jar facts given. The planned versions
/// are settled like an install's (a newer Iris that needs a newer Sodium comes with it, or not
/// at all), so only what would really be installed counts as waiting.
fn updates_waiting_with(
    projects: &[&str],
    target: Target,
    mods_dir: &Path,
    index: &Path,
    present: &dyn Fn(&str) -> bool,
    source: &(dyn resolve::VersionSource + Sync),
    inspect: &dyn breaks::Inspect,
) -> Result<Option<bool>> {
    let current = ModIndex::load(index)?;
    let installed = installed_projects(&current, mods_dir);
    let (plan, failed, _) = plan_many_with(
        projects,
        target,
        &installed,
        &owned_files(&current),
        mods_dir,
        source,
        inspect,
    );
    if failed
        .iter()
        .any(|(_, e)| matches!(e, crate::Error::Http(_)))
    {
        return Ok(None);
    }
    // The projects asked for are always planned (each may be an update):
    // only versions not installed yet are a change.
    let have = |p: &Planned| {
        current
            .mods
            .iter()
            .any(|m| m.version_id == p.version.id && present(&m.file_name))
    };
    Ok(Some(!plan.iter().all(have)))
}

/// A newer build of a mod Arctic installed into an instance.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ModUpdate {
    pub project_id: String,
    pub title: String,
    /// The installed file.
    pub file_name: String,
    /// Its version, and the newer one.
    pub current: String,
    pub latest: String,
}

/// The mods installed through Arctic (and switched on) that have a newer build for this game
/// version and loader. Asks Modrinth about each mod side by side; mods it can't answer for are left
/// out. Switched-off mods and mods the player added by hand are not looked at.
pub fn available_updates(
    game_version: &str,
    loader: LoaderKind,
    mods_dir: &Path,
    index: &Path,
) -> Result<Vec<ModUpdate>> {
    let current = ModIndex::load(index)?;
    let projects: Vec<&str> = current
        .mods
        .iter()
        .filter(|m| mods_dir.join(&m.file_name).is_file())
        .map(|m| m.project_id.as_str())
        .collect();
    if projects.is_empty() {
        return Ok(Vec::new());
    }
    let installed = installed_projects(&current, mods_dir);
    let (plan, _failed, _) = plan_many(
        &projects,
        game_version,
        loader,
        &installed,
        &owned_files(&current),
        mods_dir,
    );
    let mut updates: Vec<ModUpdate> = plan
        .iter()
        .filter_map(|planned| {
            let have = current.mods.iter().find(|m| {
                m.project_id == planned.version.project_id && mods_dir.join(&m.file_name).is_file()
            })?;
            (have.version_id != planned.version.id).then(|| ModUpdate {
                project_id: have.project_id.clone(),
                title: have.title.clone(),
                file_name: have.file_name.clone(),
                current: have.version_number.clone(),
                latest: planned.version.version_number.clone(),
            })
        })
        .collect();
    updates.sort_by_key(|u| u.title.to_lowercase());
    Ok(updates)
}

/// The jar files the launcher put in the mods folder (the ones of the index).
fn owned_files(index: &ModIndex) -> Vec<String> {
    index.mods.iter().map(|m| m.file_name.clone()).collect()
}

/// What installing `projects` would download (looked up side by side), and
/// the projects that can't be installed, with why.
fn plan_many(
    projects: &[&str],
    game_version: &str,
    loader: LoaderKind,
    installed: &HashSet<String>,
    owned: &[String],
    mods_dir: &Path,
) -> (Vec<Planned>, Vec<Failed>, Vec<breaks::Dropped>) {
    let loaders = modrinth::compatible_loaders(loader, game_version);
    let target = Target {
        loaders: &loaders,
        game_version,
        loader_name: loader.label(),
        loader_version: None,
    };
    let source = resolve::Modrinth {
        loaders: &loaders,
        game_version,
    };
    plan_many_with(
        projects,
        target,
        installed,
        owned,
        mods_dir,
        &source,
        &breaks::JarFacts::new(mods_dir),
    )
}

/// [`plan_many`] with the version source and the jar facts given.
fn plan_many_with(
    projects: &[&str],
    target: Target,
    installed: &HashSet<String>,
    owned: &[String],
    mods_dir: &Path,
    source: &(dyn resolve::VersionSource + Sync),
    inspect: &dyn breaks::Inspect,
) -> (Vec<Planned>, Vec<Failed>, Vec<breaks::Dropped>) {
    let offline = crate::net::offline::context();
    let results: Vec<(String, Result<Vec<Planned>>)> = std::thread::scope(|s| {
        let handles: Vec<_> = projects
            .iter()
            .map(|project| {
                s.spawn(move || {
                    let _offline = offline.enter();
                    (
                        (*project).to_owned(),
                        resolve::resolve(project, target, installed, source),
                    )
                })
            })
            .collect();
        handles.into_iter().filter_map(|h| h.join().ok()).collect()
    });
    let mut failed = Vec::new();
    let mut plan: Vec<Planned> = Vec::new();
    for (project, result) in results {
        match result {
            Ok(planned) => {
                for p in planned {
                    match plan
                        .iter_mut()
                        .find(|q| q.version.project_id == p.version.project_id)
                    {
                        // Asked for directly somewhere: not just a dependency.
                        Some(existing) => existing.dependency &= p.dependency,
                        None => plan.push(p),
                    }
                }
            }
            Err(e) => failed.push((project, e)),
        }
    }
    let dropped = settle_breaks(&mut plan, mods_dir, owned, target, source, inspect);
    (plan, failed, dropped)
}

/// Move planned versions off ones that declare they break (or are broken by) another planned
/// version or a jar already in `mods_dir`; see [`breaks`]. What no version can be kept next to
/// is taken out of `plan` and returned.
fn settle_breaks(
    plan: &mut Vec<Planned>,
    mods_dir: &Path,
    owned: &[String],
    target: Target,
    source: &dyn resolve::VersionSource,
    inspect: &dyn breaks::Inspect,
) -> Vec<breaks::Dropped> {
    let installed = crate::crash_conflicts::scan(mods_dir);
    let dropped = breaks::settle_owned(plan, &installed, owned, target, source, inspect);
    inspect.save();
    dropped
}

/// Before an install: move the jars of what [`breaks::settle`] left out to the backup folder
/// (they would stop the game from starting) and, when `notify`, tell the player.
/// Only jars that really clash are moved: the left-out mod's id, and the jar declares a break
/// against (or is broken by) the one that stays or another jar in the folder.
fn apply_dropped(
    dropped: &[breaks::Dropped],
    game_version: &str,
    mods_dir: &Path,
    index: &Path,
    progress: Progress,
    notify: bool,
) {
    if dropped.is_empty() {
        return;
    }
    let scanned = crate::crash_conflicts::scan(mods_dir);
    let clashes = |m: &crate::crash_conflicts::InstalledMod, d: &breaks::Dropped| {
        m.id.eq_ignore_ascii_case(&d.id)
            && (breaks::clashes(&d.by_mod, m)
                || breaks::unmet(m, &d.by_mod)
                || scanned.iter().any(|o| {
                    o.file != m.file
                        && (breaks::declares(o, m) || breaks::declares(m, o) || breaks::unmet(m, o))
                }))
    };
    let files: Vec<String> = scanned
        .iter()
        .filter(|m| dropped.iter().any(|d| clashes(m, d)))
        .map(|m| m.file.clone())
        .collect();
    let backup = duplicates::backup_root(index.parent().unwrap_or(mods_dir));
    let removed = duplicates::remove_named(mods_dir, &backup, &files);
    if let Err(e) = removed.forget_in(index, mods_dir) {
        log::warn!("mod index after leaving out incompatible mods: {e}");
    }
    // Crash #1239: what needs a left-out mod can't start the game either: switched off (the
    // reversible way) for as long as the mod stays out.
    let game_dir = mods_dir.parent().unwrap_or(mods_dir);
    let gone: Vec<String> = dropped.iter().map(|d| d.id.clone()).collect();
    let disabled = conflict_dependents::disable(game_dir, mods_dir, &backup, &gone);
    if !notify {
        for (file, need) in &disabled {
            log::info!("{file} was turned off: it needs {need}, which was left out.");
        }
        return;
    }
    let disabled_files: Vec<&str> = disabled.iter().map(|(f, _)| f.as_str()).collect();
    for (n, d) in dropped.iter().enumerate() {
        let mut needed_by = d.needed_by.clone();
        for m in scanned
            .iter()
            .filter(|m| !files.contains(&m.file) && !disabled_files.contains(&m.file.as_str()))
        {
            let needs =
                crate::migrate::deps::fabric_ids(&mods_dir.join(&m.file), LoaderKind::Fabric).1;
            if needs.contains(&d.id.to_lowercase()) && !needed_by.contains(&m.id) {
                needed_by.push(m.id.clone());
            }
        }
        let mut notice = if d.id.eq_ignore_ascii_case("iris") {
            if d.by.is_empty() {
                format!(
                    "Shaders are unavailable on Minecraft {game_version} until Iris updates: this Iris can't run with another installed mod."
                )
            } else {
                format!(
                    "Shaders are unavailable on Minecraft {game_version} until Iris updates: this Iris can't run with {}.",
                    d.by
                )
            }
        } else if d.by.is_empty() {
            format!(
                "{} was left out: it can't run with another installed mod on Minecraft {game_version}.",
                d.id
            )
        } else {
            format!(
                "{} was left out: it can't run with {} on Minecraft {game_version}.",
                d.id, d.by
            )
        };
        if !needed_by.is_empty() {
            notice.push_str(&format!(
                " These mods need {} and may not start: {}.",
                d.id,
                needed_by.join(", ")
            ));
        }
        // Its own dependents; those of a mod that was turned off in turn go with the first.
        let mine: Vec<&str> = disabled
            .iter()
            .filter(|(_, need)| {
                need.eq_ignore_ascii_case(&d.id)
                    || (n == 0 && !dropped.iter().any(|o| o.id.eq_ignore_ascii_case(need)))
            })
            .map(|(file, _)| file.as_str())
            .collect();
        if !mine.is_empty() {
            notice.push_str(&format!(
                " Turned off the mods that need {} (they can't start without it): {}.",
                d.id,
                mine.join(", ")
            ));
        }
        log::warn!("{notice}");
        progress(ProgressInfo::stage(&notice));
    }
}

/// Jars in `mods_dir`, joined with the tracking info from `index`.
///
/// Includes disabled (`*.jar.disabled`) files; a missing folder is empty.
/// Sorted by title (file name for untracked jars), case-insensitively.
pub fn list(mods_dir: &Path, index: &Path) -> Result<Vec<ModFile>> {
    let tracked = ModIndex::load(index).unwrap_or_else(|e| {
        log::warn!("ignoring unreadable {}: {e}", index.display());
        ModIndex::default()
    });
    files::list(mods_dir, &tracked)
}

/// Enable or disable a mod (renames to/from `.jar.disabled`).
///
/// `file_name` may be given with or without the `.disabled` suffix; asking
/// for the state a mod is already in succeeds without doing anything.
pub fn set_enabled(mods_dir: &Path, file_name: &str, enabled: bool) -> Result<()> {
    files::set_enabled(mods_dir, file_name, enabled)
}

/// Delete a mod file and forget it in `index`.
///
/// Deletes both the enabled and the disabled form; a file that is already
/// gone is not an error.
pub fn remove(mods_dir: &Path, index: &Path, file_name: &str) -> Result<()> {
    files::delete(mods_dir, file_name)?;
    let base = files::base_name(file_name);
    let current = ModIndex::load(index)?;
    if current.by_file(base).is_some() {
        current.without_file(base).save(index)?;
    }
    Ok(())
}

/// Icon bytes for a project (cached under `cache_dir`).
///
/// Cached by the SHA-1 of the URL, so repeated calls never hit the network.
/// Icons over 2 MB are rejected.
pub fn icon(url: &str, cache_dir: &Path) -> Result<Vec<u8>> {
    files::icon(url, cache_dir)
}

/// Version of each enabled jar in `mods_dir`, by file name: from the jar's own metadata
/// (Fabric, Quilt, Forge, NeoForge, `mcmod.info`), else from the mod index. Jars with
/// neither are left out.
pub fn jar_versions(mods_dir: &Path, index: &Path) -> HashMap<String, String> {
    let tracked = ModIndex::load(index).unwrap_or_default();
    let mut versions = HashMap::new();
    let Ok(entries) = std::fs::read_dir(mods_dir) else {
        return versions;
    };
    for entry in entries.flatten() {
        let Ok(name) = entry.file_name().into_string() else {
            continue;
        };
        let version = duplicates::jar_version(&entry.path())
            .or_else(|| tracked.by_file(&name).map(|m| m.version_number.clone()))
            .filter(|v| !v.trim().is_empty());
        if let Some(version) = version {
            versions.insert(name, version);
        }
    }
    versions
}

/// Path of an instance's mod index.
pub fn index_path(instance_dir: &Path) -> PathBuf {
    instance_dir.join("mods.json")
}

/// Read the tracked projects without inspecting any JAR contents.
pub fn tracked_projects(mods_dir: &Path, index: &Path) -> Result<HashSet<String>> {
    Ok(installed_projects(&ModIndex::load(index)?, mods_dir))
}

// ---------------------------------------------------------------- helpers

/// Projects in the index whose file is still in the mods folder.
fn installed_projects(index: &ModIndex, mods_dir: &Path) -> HashSet<String> {
    index
        .mods
        .iter()
        .filter(|m| files::exists(mods_dir, &m.file_name))
        .map(|m| m.project_id.clone())
        .collect()
}

/// Index entries (titles still unknown) and download jobs for a plan.
fn prepare(plan: &[Planned], mods_dir: &Path) -> Result<(Vec<InstalledMod>, Vec<DownloadJob>)> {
    plan.iter()
        .map(|p| prepare_one(&p.version, p.dependency, mods_dir))
        .collect::<Result<Vec<_>>>()
        .map(|pairs| pairs.into_iter().unzip())
}

fn prepare_one(
    version: &Version,
    dependency: bool,
    mods_dir: &Path,
) -> Result<(InstalledMod, DownloadJob)> {
    let file = version
        .primary_file()
        .ok_or_else(|| Error::Other(format!("version {} has no files", version.id)))?;
    files::check_file_name(&file.filename)?;
    let entry = InstalledMod {
        project_id: version.project_id.clone(),
        version_id: version.id.clone(),
        title: version.project_id.clone(),
        version_number: version.version_number.clone(),
        file_name: file.filename.clone(),
        icon_url: None,
        dependency,
    };
    let job = DownloadJob {
        url: file.url.clone(),
        dest: mods_dir.join(&file.filename),
        sha1: file.hashes.sha1.clone(),
        size: file.size,
        lzma: None,
        md5: None,
    };
    Ok((entry, job))
}

/// Fill in titles and icons with one batch request. Cosmetic: on failure
/// the project id stays as the title.
fn with_project_info(mods: Vec<InstalledMod>) -> Vec<InstalledMod> {
    let ids: Vec<&str> = mods.iter().map(|m| m.project_id.as_str()).collect();
    match modrinth::projects(&ids) {
        Ok(projects) => apply_project_info(mods, &projects),
        Err(e) => {
            log::warn!("could not fetch mod titles: {e}");
            mods
        }
    }
}

fn apply_project_info(mods: Vec<InstalledMod>, projects: &[Project]) -> Vec<InstalledMod> {
    let by_id: HashMap<&str, &Project> = projects.iter().map(|p| (p.id.as_str(), p)).collect();
    mods.into_iter()
        .map(|m| match by_id.get(m.project_id.as_str()) {
            Some(p) if !p.title.trim().is_empty() => InstalledMod {
                title: p.title.clone(),
                icon_url: modrinth::non_empty(p.icon_url.clone()),
                ..m
            },
            _ => m,
        })
        .collect()
}

/// The index after installing `mods`. Older files of the same projects are
/// deleted, as is a stale disabled copy of the very same file.
fn record(current: &ModIndex, mods: &[InstalledMod], mods_dir: &Path) -> Result<ModIndex> {
    let mut updated = current.clone();
    for m in mods {
        if let Some(old) = current.by_project(&m.project_id) {
            if old.file_name == m.file_name {
                files::delete_disabled_copy(mods_dir, &m.file_name)?;
            } else {
                files::delete(mods_dir, &old.file_name)?;
            }
        }
        updated = updated.with(m.clone());
    }
    Ok(updated)
}
