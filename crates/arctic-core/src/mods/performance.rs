//! The Performance switch: well-known optimization mods (Sodium, Lithium,
//! …) added to Vanilla instances, which run on Fabric underneath, and to
//! Fabric and Quilt instances (leaving out any the player already has, or
//! has something in place of). They're downloaded from Modrinth for the
//! exact version rather than bundled, and tracked in their own index so user
//! mods are never touched.

mod dependencies;
mod retired;
pub(super) mod settled;

use std::fs::{self, File, OpenOptions};
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};

use super::index::ModIndex;
use crate::Progress;
use crate::Result;
use crate::error::IoContext;
use crate::loaders::LoaderKind;
use crate::storage::{load_json, save_json};

const ENTITY_CULLING: &str = "NNAgCjsB";
const SLIPSTREAM: &str = "XDGYMuZ6";
const CULL_FEWER_LEAVES: &str = "alhWWxax";
const SODIUM_RELIEF: &str = "hoTWysuQ";
const ASYNC_LOGGER: &str = "zvNzKfGF";

/// (Modrinth project id, name). Each is skipped if it has no build yet
/// for the version; required dependencies come along automatically.
pub const MODS: &[(&str, &str)] = &[
    ("nmDcB62a", "ModernFix"),
    ("AANobbMI", "Sodium"),
    ("gvQqBUqZ", "Lithium"),
    ("uXXizFIs", "FerriteCore"),
    ("5ZwdcRci", "ImmediatelyFast"),
    (ENTITY_CULLING, "EntityCulling"),
    ("RSeLon5O", "Particle Core"),
    ("g96Z4WVZ", "BadOptimizations"),
    (CULL_FEWER_LEAVES, "Cull Fewer Leaves"),
    (SODIUM_RELIEF, "Sodium Relief"),
    (ASYNC_LOGGER, "Async Logger"),
    (SLIPSTREAM, "Slipstream"),
];

/// Extras the player can add to any Fabric/Quilt/Vanilla instance (Modrinth project id, name, what it
/// does): not part of the Performance set, each its own switch on the instance.
pub const OPTIONAL: &[(&str, &str, &str)] = &[(
    "kYuIpRLv",
    "Wavey Capes",
    "Capes that wave and flutter when you move.",
)];

/// The mod ids (as their jars declare them) each one goes by, then mods that
/// do the same job in its place: with any of them already in a modded
/// instance, it's left out.
fn provided_by(project: &str) -> (&'static [&'static str], &'static [&'static str]) {
    match project {
        "nmDcB62a" => (&["modernfix"], &[]),
        "AANobbMI" => (
            &["sodium"],
            &["optifabric", "canvas", "embeddium", "rubidium"],
        ),
        "gvQqBUqZ" => (&["lithium"], &["canary", "radium"]),
        "uXXizFIs" => (&["ferritecore"], &[]),
        "5ZwdcRci" => (&["immediatelyfast"], &[]),
        ENTITY_CULLING => (&["entityculling"], &[]),
        "RSeLon5O" => (&["particle_core"], &[]),
        "g96Z4WVZ" => (&["badoptimizations"], &[]),
        CULL_FEWER_LEAVES => (
            &["cull-fewer-leaves", "cullfewerleaves"],
            &["cullleaves", "moreculling"],
        ),
        SODIUM_RELIEF => (&["sodium-relief", "sodium_relief"], &[]),
        ASYNC_LOGGER => (&["asynclogger", "async-logger", "async_logger"], &[]),
        SLIPSTREAM => (&["slipstream"], &[]),
        dependencies::FABRIC_API => (&["fabric", "fabric-api", "quilted_fabric_api"], &[]),
        super::packs::IRIS => (&["iris"], &["optifabric", "oculus"]),
        "kYuIpRLv" => (&["waveycapes"], &[]),
        _ => (&[], &[]),
    }
}

pub(crate) fn performance_mod_name(id: &str) -> Option<&'static str> {
    MODS.iter()
        .find(|(project, _)| provided_by(project).0.contains(&id))
        .map(|(_, name)| *name)
}

pub(crate) fn is_performance_mod(id: &str) -> bool {
    performance_mod_name(id).is_some() || matches!(id, "fzzy_config" | "transition" | "trender")
}

fn supported_mods(game_version: &str) -> Vec<(&'static str, &'static str)> {
    // Modrinth's only EntityCulling build for 1.16 (Qek7k92S) is tagged 1.16.x.
    // Its jar accepts any 'fabric', but calls ClientTickEvents. The only Fabric API tagged
    // for 1.16 (RtAjPwHu) lacks that class even in the full jar. 1.16.1 has it.
    MODS.iter()
        .copied()
        .filter(|(project, _)| *project != ENTITY_CULLING || game_version != "1.16")
        .filter(|(project, _)| *project != SLIPSTREAM || cfg!(target_os = "macos"))
        .collect()
}

/// Ids of the mods in the folder the player put there (not this switch's).
fn players_mod_ids(mods_dir: &Path, ours: &[String]) -> std::collections::HashSet<String> {
    let Ok(entries) = std::fs::read_dir(mods_dir) else {
        return Default::default();
    };
    entries
        .flatten()
        .filter_map(|e| {
            let name = e.file_name().to_string_lossy().into_owned();
            (name.ends_with(".jar") && !ours.contains(&name)).then(|| e.path())
        })
        .filter_map(|path| crate::migrate::detect::mod_identity(&path).map(|(id, _)| id))
        .collect()
}

/// Leave out of `wanted` what the player already has; take out of the
/// folder ours they've since added themselves. Returns whether anything of
/// ours was taken out.
fn leave_players_mods(game_dir: &Path, wanted: &mut Vec<(&str, &str)>) -> Result<bool> {
    let index = index_path(game_dir);
    let mods_dir = game_dir.join("mods");
    let ours = ModIndex::load(&index)?;
    let our_files: Vec<String> = ours.mods.iter().map(|m| m.file_name.clone()).collect();
    let theirs = players_mod_ids(&mods_dir, &our_files);
    if theirs.is_empty() {
        return Ok(false);
    }
    let has = |project: &str| {
        let (ids, replacements) = provided_by(project);
        ids.iter()
            .chain(replacements)
            .any(|id| theirs.contains(*id))
    };
    wanted.retain(|(project, name)| {
        let keep = !has(project);
        if !keep {
            log::info!("{name}: the instance already has it (or a mod in its place); not added");
        }
        keep
    });
    let mut index_now = ours.clone();
    let mut removed = false;
    for m in &ours.mods {
        if has(&m.project_id) {
            super::files::delete(&mods_dir, &m.file_name)?;
            index_now = index_now.without_file(&m.file_name);
            removed = true;
        }
    }
    if removed {
        index_now.save(&index)?;
    }
    Ok(removed)
}

/// Forge 1.8.9, where Sodium and friends don't exist: the FPS mods that do (Modrinth project, name, and
/// words of a jar's file name that mean the player already has it). Entity Culling stops drawing what
/// can't be seen. (Patcher was here until the launcher stopped installing it: see `retired`.)
pub const FORGE_189: &[(&str, &str, &[&str])] = &[(
    ENTITY_CULLING,
    "EntityCulling",
    &["entityculling", "entity_culling", "entity-culling"],
)];

/// The only Forge game version with these mods (and with the Arctic Client for Forge).
pub fn forge_supported(game_version: &str) -> bool {
    game_version == "1.8.9"
}

fn forge_index_path(game_dir: &Path) -> PathBuf {
    game_dir.join("arctic-performance-forge.json")
}

/// Does a jar named like this (lowercase) already do the job of one of `words`?
fn named_like(file_name: &str, words: &[&str]) -> bool {
    let name = file_name.to_ascii_lowercase();
    name.ends_with(".jar") && words.iter().any(|w| name.contains(w))
}

/// The Forge 1.8.9 FPS mods, installed when `enabled` and taken out when not; the player's own copies
/// are left as they are (and left alone). Installed once and kept: no update check at every start.
pub fn sync_forge(
    game_dir: &Path,
    game_version: &str,
    enabled: bool,
    progress: Progress,
) -> Result<()> {
    let mods_dir = game_dir.join("mods");
    let index = forge_index_path(game_dir);
    retired::remove_installed_patcher(game_dir);
    let ours = ModIndex::load(&index)?;
    if !enabled || !forge_supported(game_version) {
        if ours.mods.is_empty() {
            return Ok(());
        }
        for m in &ours.mods {
            super::files::delete(&mods_dir, &m.file_name)?;
        }
        return std::fs::remove_file(&index).map_err(|e| crate::Error::io(&index, e));
    }
    let our_files: Vec<&str> = ours.mods.iter().map(|m| m.file_name.as_str()).collect();
    let theirs: Vec<String> = std::fs::read_dir(&mods_dir)
        .into_iter()
        .flatten()
        .flatten()
        .map(|e| e.file_name().to_string_lossy().into_owned())
        .filter(|name| !our_files.contains(&name.as_str()))
        .collect();
    let mut wanted: Vec<&str> = Vec::new();
    for (project, name, words) in FORGE_189 {
        if ours
            .by_project(project)
            .is_some_and(|m| super::files::exists(&mods_dir, &m.file_name))
        {
            continue;
        }
        if theirs.iter().any(|file| named_like(file, words)) {
            log::info!("{name}: the instance already has it; not added");
            continue;
        }
        wanted.push(*project);
    }
    if !wanted.is_empty() {
        match super::install_many(
            &wanted,
            game_version,
            LoaderKind::Forge,
            &mods_dir,
            &index,
            progress,
        ) {
            Ok((_, failed)) => {
                for (id, e) in failed {
                    log::info!("{id} skipped for {game_version}: {e}");
                }
            }
            Err(e) => log::warn!("Forge performance mod installation failed: {e}"),
        }
    }
    Ok(())
}

/// Iris missing from a set that should have it is looked for again after this long.
const IRIS_RETRY_SECS: u64 = 6 * 60 * 60;

/// Look for new builds (and mods that were missing) at most this often.
const RECHECK_SECS: u64 = 7 * 24 * 60 * 60;

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
struct State {
    game_version: String,
    /// Iris was included (shaders on).
    #[serde(default)]
    shaders: bool,
    /// The extras included (their project ids, sorted, joined by "+").
    #[serde(default)]
    extras: String,
    /// Unix seconds of the last successful check.
    checked: u64,
    /// A background check found newer builds: the next start installs them.
    #[serde(default)]
    update_waiting: bool,
    /// Modrinth had no build of any of these for the version (project ids joined by "+"), so
    /// nothing is installed: kept across a switch to another version and back, so that coming
    /// back doesn't ask for each of them again before the weekly look.
    #[serde(default)]
    none_for: String,
}

fn index_path(game_dir: &Path) -> PathBuf {
    game_dir.join("arctic-performance.json")
}

fn state_path(game_dir: &Path) -> PathBuf {
    game_dir.join("arctic-performance-state.json")
}

/// A recheck can run during a version switch. Serialize its state write with
/// sync, keeping its network request outside the lock.
fn lock(game_dir: &Path) -> Result<File> {
    let dir = game_dir.join(".arctic");
    fs::create_dir_all(&dir).at(&dir)?;
    let path = dir.join("performance.lock");
    let file = OpenOptions::new()
        .create(true)
        .truncate(false)
        .write(true)
        .open(&path)
        .at(&path)?;
    file.lock().at(&path)?;
    Ok(file)
}

/// Where another game version's set waits while this one is in use, so
/// switching back can reuse the files already on disk.
fn stash_dir(game_dir: &Path, game_version: &str, shaders: bool, extras: &str) -> PathBuf {
    let mut key = if shaders {
        format!("{game_version}-shaders")
    } else {
        game_version.to_owned()
    };
    if !extras.is_empty() {
        key = format!("{key}-{extras}");
    }
    game_dir.join(".arctic").join("performance").join(key)
}

/// Move the current set (files, index, state) out of the way, into its stash.
fn stash(game_dir: &Path, state: &State) -> Result<()> {
    let index = index_path(game_dir);
    if state.game_version.is_empty() || (!index.exists() && state.none_for.is_empty()) {
        return Ok(());
    }
    let to = stash_dir(game_dir, &state.game_version, state.shaders, &state.extras);
    if !index.exists() {
        // The folder is named after what the state file says: nothing is removed unless that
        // is one plain name inside the stash folder (a state file can come with a pack).
        let stashes = game_dir.join(".arctic").join("performance");
        let plain = to.parent() == Some(stashes.as_path())
            && to
                .file_name()
                .and_then(|name| name.to_str())
                .is_some_and(plain_name);
        if !plain {
            return Ok(());
        }
        // Nothing was installed: only that Modrinth was asked. A set left here from before
        // (too old to be used again, or incomplete) must not pass for this one's.
        if to.exists() {
            fs::remove_dir_all(&to).at(&to)?;
        }
        fs::create_dir_all(&to).at(&to)?;
        return save_json(&to.join("arctic-performance-state.json"), state);
    }
    // Keep files already moved if an earlier attempt was interrupted.
    fs::create_dir_all(&to).at(&to)?;
    let mods_dir = game_dir.join("mods");
    for m in ModIndex::load(&index)?.mods {
        super::files::check_file_name(&m.file_name)?;
        for name in [m.file_name.clone(), format!("{}.disabled", m.file_name)] {
            let from = mods_dir.join(&name);
            if from.is_file() {
                fs::rename(&from, to.join(&name)).at(&from)?;
            }
        }
    }
    save_json(&to.join("arctic-performance-state.json"), state)?;
    fs::rename(&index, to.join("arctic-performance.json")).at(&index)
}

/// One folder name and nothing that leads elsewhere.
fn plain_name(name: &str) -> bool {
    !name.is_empty()
        && !name.starts_with('.')
        && !name.contains("..")
        && !name
            .chars()
            .any(|c| matches!(c, '/' | '\\' | ':' | '\0') || c.is_control())
}

/// Bring back a stashed set for this version if it's complete and recent;
/// true when it's in place. `none_for`: the projects wanted now, for the stash of a version
/// none of them had a build for ([`State::none_for`]); `None` where that isn't kept.
fn unstash(
    game_dir: &Path,
    game_version: &str,
    shaders: bool,
    extras: &str,
    none_for: Option<&str>,
) -> Result<bool> {
    let from = stash_dir(game_dir, game_version, shaders, extras);
    let index = from.join("arctic-performance.json");
    let Some(state) = load_json::<State>(&from.join("arctic-performance-state.json"))? else {
        return Ok(false);
    };
    if crate::auth::now_secs().saturating_sub(state.checked) >= RECHECK_SECS {
        return Ok(false);
    }
    if !index.exists() {
        if state.none_for.is_empty() || none_for != Some(state.none_for.as_str()) {
            return Ok(false);
        }
        save_json(&state_path(game_dir), &state)?;
        let _ = fs::remove_dir_all(&from);
        return Ok(true);
    }
    if !all_present(&index, &from)? {
        return Ok(false);
    }
    let mods_dir = game_dir.join("mods");
    fs::create_dir_all(&mods_dir).at(&mods_dir)?;
    let tracked = ModIndex::load(&index)?;
    // Keep the complete cache until every file is restored. Publish ownership
    // first so a retry can clear any files already restored.
    tracked.save(&index_path(game_dir))?;
    for m in tracked.mods {
        super::files::check_file_name(&m.file_name)?;
        let mut name = m.file_name;
        if !from.join(&name).is_file() {
            name.push_str(".disabled");
        }
        let file = from.join(&name);
        let part = mods_dir.join(format!("{name}.part"));
        fs::copy(&file, &part).at(&file)?;
        // The same file as before it was put away, time included: what was worked out from
        // it then (which Fabric API modules it uses) still holds.
        if let Ok(modified) = fs::metadata(&file).and_then(|meta| meta.modified()) {
            let _ = File::options()
                .write(true)
                .open(&part)
                .and_then(|copy| copy.set_modified(modified));
        }
        fs::rename(&part, mods_dir.join(&name)).at(&part)?;
    }
    save_json(&state_path(game_dir), &state)?;
    let _ = fs::remove_dir_all(&from);
    Ok(true)
}

/// Install (or update) the performance mods for `game_version` (and Iris
/// when `shaders` is on), or remove them when neither is wanted. Offline,
/// mods already installed for this version are kept.
/// An explicit Fabric/Quilt loader also means the instance may have player
/// mods. Leave out anything the player already provides.
pub fn sync(
    game_dir: &Path,
    game_version: &str,
    enabled: bool,
    shaders: bool,
    extras: &[String],
    loader: Option<LoaderKind>,
    progress: Progress,
) -> Result<()> {
    sync_with_install(
        SyncTarget {
            game_dir,
            game_version,
            loader,
            loader_version: None,
            launcher_owned_vanilla: false,
            progress,
        },
        enabled,
        shaders,
        extras,
        install_wanted,
    )
    .map(|_| ())
}

/// What a sync found, as far as the next start with the same folder and settings goes.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Synced {
    /// Everything wanted was already there and in order, found without asking Modrinth: the
    /// next start would find the same.
    InOrder,
    /// Modrinth was asked, answered everything, and had nothing to add: the same answer can be
    /// expected for as long as answers are kept.
    NothingToAdd,
    /// Something was changed, is due, or could not be found out: the next start runs again.
    Open,
}

impl Synced {
    fn in_order(yes: bool) -> Self {
        if yes { Self::InOrder } else { Self::Open }
    }
}

/// [`sync`] for a start.
pub(crate) fn sync_for_launch(
    game_dir: &Path,
    game_version: &str,
    instance: &crate::instances::Instance,
    progress: Progress,
) -> Result<Synced> {
    let loader = instance.loader.kind();
    sync_with_install(
        SyncTarget {
            game_dir,
            game_version,
            loader,
            loader_version: instance
                .loader
                .version()
                .filter(|_| loader == Some(LoaderKind::Fabric)),
            launcher_owned_vanilla: loader.is_none() && instance.game_folder.is_none(),
            progress,
        },
        instance.performance,
        instance.shaders,
        &instance.extras,
        install_wanted,
    )
}

/// Everything the Performance switch does to a Fabric or Quilt game folder before a start: its
/// mods from Modrinth, Polarium, and for Vanilla instances the Fabric API cut down to what those
/// use. Best effort (no Sodium is better than no game: an unreachable Modrinth CDN, a locked or
/// truncated index), except for what would stop Fabric from starting.
///
/// All of it reads every jar in the folder more than once. A start that found nothing to change
/// is remembered with everything it depended on (see [`settled`]), and the next start with the
/// same folder, settings, game version and launcher skips it.
pub(crate) fn prepare_for_launch(
    game_dir: &Path,
    game_version: &str,
    instance: &crate::instances::Instance,
    launcher_owned_vanilla: bool,
    progress: Progress,
) -> Result<()> {
    let started = std::time::Instant::now();
    let settled = settled::Settled::new(game_dir, game_version, instance, launcher_owned_vanilla);
    let before = settled.inputs();
    if settled.holds(before.as_ref()) {
        log::debug!("performance mods: nothing changed since the last start");
        return Ok(());
    }
    let found = match sync_for_launch(game_dir, game_version, instance, progress) {
        Ok(found) => found,
        Err(e) => {
            log::warn!("performance mods: {e}");
            Synced::Open
        }
    };
    let mut complete = found != Synced::Open;
    let synced = started.elapsed();
    let mods_dir = game_dir.join("mods");
    if instance.shaders && !super::iris_auto::shader_loader_installed(game_dir) {
        log::warn!(
            "shaders are on but no Iris is installed for Minecraft {game_version} (no build, a conflicting Sodium, or Modrinth out of reach); it is looked for again at a later start"
        );
    }
    if let Err(e) = super::polarium::sync(&mods_dir, game_version, instance.performance) {
        log::warn!("polarium: {e}");
        complete = false;
    }
    // A copy that could not be put aside this time is tried again at the next start.
    complete &= !super::polarium::unusable_left(&mods_dir, game_version);
    let polarium = started.elapsed();
    // Vanilla instances (nothing in the folder but the launcher's own mods): load only
    // the Fabric API modules those use, which starts the game noticeably faster.
    if instance.loader.kind().is_none() {
        // A cut-down that failed is tried again at the next start.
        complete &= finish_vanilla(
            game_dir,
            game_version,
            launcher_owned_vanilla,
            instance.performance,
        )?;
    }
    let total = started.elapsed();
    if total >= SLOW_PREPARE {
        log::info!(
            "performance mods took {} ms: Modrinth set and its dependencies {}, Polarium {}, Fabric API {}",
            total.as_millis(),
            synced.as_millis(),
            (polarium - synced).as_millis(),
            (total - polarium).as_millis()
        );
    }
    if complete {
        let answer_for = (found == Synced::NothingToAdd).then(|| {
            // As in the sync: a missing Iris is looked for again after hours.
            if instance.shaders && !super::iris_auto::shader_loader_installed(game_dir) {
                IRIS_RETRY_SECS
            } else {
                RECHECK_SECS
            }
        });
        settled.remember(before, answer_for);
    }
    Ok(())
}

/// From here the parts of [`prepare_for_launch`] are worth a line in the log.
const SLOW_PREPARE: std::time::Duration = std::time::Duration::from_millis(100);

struct SyncTarget<'a> {
    game_dir: &'a Path,
    game_version: &'a str,
    loader: Option<LoaderKind>,
    /// The instance's Fabric Loader version, when it is a Fabric instance.
    loader_version: Option<&'a str>,
    launcher_owned_vanilla: bool,
    progress: Progress<'a>,
}

fn sync_with_install(
    target: SyncTarget<'_>,
    enabled: bool,
    shaders: bool,
    extras: &[String],
    install: impl FnOnce(
        &SyncTarget<'_>,
        &[&str],
    ) -> Result<(Vec<super::InstalledMod>, Vec<super::Failed>)>,
) -> Result<Synced> {
    sync_with_steps(
        target,
        enabled,
        shaders,
        extras,
        install,
        replace_for_loader,
    )
}

/// [`sync_with_install`] with the loader replacement step given too (it may ask Modrinth).
fn sync_with_steps(
    target: SyncTarget<'_>,
    enabled: bool,
    shaders: bool,
    extras: &[String],
    install: impl FnOnce(
        &SyncTarget<'_>,
        &[&str],
    ) -> Result<(Vec<super::InstalledMod>, Vec<super::Failed>)>,
    replace: impl FnOnce(&SyncTarget<'_>) -> bool,
) -> Result<Synced> {
    let _lock = lock(target.game_dir)?;
    let (game_dir, game_version) = (target.game_dir, target.game_version);
    let fabric = target.loader == Some(LoaderKind::Fabric);
    let replace_target = SyncTarget { ..target };
    let result = sync_locked(target, enabled, shaders, extras, install);
    // Whatever the sync did or skipped (an early return included): jars that need a newer
    // Fabric Loader than the instance has are replaced, then what needs a left-out mod is
    // switched off, so nothing installed during this start (dependencies too) is missed.
    // Neither fails the start.
    let mut changed = false;
    if fabric {
        changed |= replace(&replace_target);
    }
    changed |= settle_conflict_dependents(game_dir, game_version);
    result.map(|found| if changed { Synced::Open } else { found })
}

/// The jars the launcher manages that need a newer Fabric Loader than the instance has are
/// replaced by the newest version of their project that fits it. Only when such a jar is found
/// in the folder (read locally) is Modrinth asked at all. `true`: something was replaced.
fn replace_for_loader(target: &SyncTarget<'_>) -> bool {
    let SyncTarget {
        game_dir,
        game_version,
        loader_version,
        progress,
        ..
    } = *target;
    let Some(loader_version) = loader_version else {
        return false;
    };
    let mods_dir = game_dir.join("mods");
    let current = match ModIndex::load(&index_path(game_dir)) {
        Ok(c) => c,
        Err(e) => {
            log::debug!("performance mods: loader check skipped: {e}");
            return false;
        }
    };
    let files = super::owned_files(&current);
    if super::breaks::loader_mismatched(&mods_dir, &files, Some(loader_version)).is_empty() {
        return false;
    }
    let loaders = super::modrinth::compatible_loaders(LoaderKind::Fabric, game_version);
    let source = super::resolve::Modrinth {
        loaders: &loaders,
        game_version,
    };
    let inspect = super::breaks::JarFacts::new(&mods_dir);
    let target = SyncTarget {
        game_dir,
        game_version,
        loader: Some(LoaderKind::Fabric),
        loader_version: Some(loader_version),
        launcher_owned_vanilla: false,
        progress,
    };
    replace_for_loader_with(&target, &source, &inspect, |plan, current| {
        dependencies::install_plan(plan, current, game_dir, progress, |_| Ok(()))
    })
}

/// [`replace_for_loader`] with the version source, the jar facts and the install step given.
fn replace_for_loader_with(
    target: &SyncTarget<'_>,
    source: &(dyn super::resolve::VersionSource + Sync),
    inspect: &dyn super::breaks::Inspect,
    install: impl FnOnce(&[super::resolve::Planned], &ModIndex) -> Result<Vec<super::InstalledMod>>,
) -> bool {
    let SyncTarget {
        game_dir,
        game_version,
        loader_version,
        ..
    } = *target;
    let mods_dir = game_dir.join("mods");
    let Ok(current) = ModIndex::load(&index_path(game_dir)) else {
        return false;
    };
    let owned = super::owned_files(&current);
    let stale = super::breaks::loader_mismatched(&mods_dir, &owned, loader_version);
    if stale.is_empty() {
        return false;
    }
    let loaders = super::modrinth::compatible_loaders(LoaderKind::Fabric, game_version);
    let plan_target = super::resolve::Target {
        loaders: &loaders,
        game_version,
        loader_name: LoaderKind::Fabric.label(),
        loader_version,
    };
    let installed = super::installed_projects(&current, &mods_dir);
    let mut plan: Vec<super::resolve::Planned> = Vec::new();
    // (the file replaced, its index entry) of each project that moves.
    let mut replaced: Vec<(String, super::InstalledMod)> = Vec::new();
    for jar in &stale {
        let Some(entry) = current.by_file(&jar.file) else {
            continue;
        };
        if replaced
            .iter()
            .any(|(_, e)| e.project_id == entry.project_id)
        {
            continue;
        }
        // Planned alone, with every other project counting as installed, so one that doesn't
        // fit leaves the rest as they are.
        let mut existing = installed.clone();
        existing.remove(&entry.project_id);
        let (found, failed, _) = super::plan_many_with(
            &[entry.project_id.as_str()],
            plan_target,
            &existing,
            &owned,
            &mods_dir,
            source,
            inspect,
        );
        let fits = |p: &super::resolve::Planned| {
            inspect
                .facts(&p.version)
                .is_some_and(|f| super::breaks::fits_loader(&f, loader_version))
        };
        let root = found
            .iter()
            .find(|p| p.version.project_id == entry.project_id);
        let usable = failed.is_empty()
            && root.is_some_and(|p| p.version.id != entry.version_id)
            && found.iter().all(fits);
        if !usable {
            log::warn!(
                "{} needs a newer Fabric Loader than {}, and no version that fits could be found; keeping {}",
                entry.project_id,
                loader_version.unwrap_or_default(),
                jar.file
            );
            continue;
        }
        for mut p in found {
            if p.version.project_id == entry.project_id {
                // It stays what it was: a root, or a dependency of something.
                p.dependency = entry.dependency;
            }
            if !plan
                .iter()
                .any(|q| q.version.project_id == p.version.project_id)
            {
                plan.push(p);
            }
        }
        replaced.push((jar.file.clone(), entry.clone()));
    }
    if plan.is_empty() {
        return false;
    }
    // The old jars stay recoverable: copied to the backup folder before they are replaced.
    let backup = super::duplicates::backup_root(game_dir);
    for (file, _) in &replaced {
        if let Err(e) = backup_copy(&mods_dir, &backup, file) {
            log::warn!("{file} not replaced: could not back it up: {e}");
            return false;
        }
    }
    if let Err(e) = super::slim_api::undo(&mods_dir) {
        log::warn!("loader check: {e}");
        return false;
    }
    match install(&plan, &current) {
        Ok(done) => {
            for m in &done {
                log::info!(
                    "{} replaced by {}: the old one needs a newer Fabric Loader than {}",
                    m.project_id,
                    m.file_name,
                    loader_version.unwrap_or_default()
                );
            }
            !done.is_empty()
        }
        Err(e) => {
            log::warn!("loader check: replacement failed, nothing changed: {e}");
            false
        }
    }
}

/// Copy `file` of `mods_dir` into a fresh batch folder of `backup`.
fn backup_copy(mods_dir: &Path, backup: &Path, file: &str) -> std::io::Result<()> {
    let stamp = chrono::Local::now().format("%Y%m%d-%H%M%S").to_string();
    let mut batch = backup.join(&stamp);
    for n in 1.. {
        if !batch.exists() {
            break;
        }
        batch = backup.join(format!("{stamp}-{n}"));
    }
    fs::create_dir_all(&batch)?;
    fs::copy(mods_dir.join(file), batch.join(file)).map(|_| ())
}

/// Local pass before the game starts: mods turned off for a left-out mod come back when what
/// they need is installed again, and every installed mod that needs a mod left out for a
/// conflict (the records that still hold) is turned off, whenever it got there. Idempotent;
/// nothing happens when no record applies. `true`: something was switched.
fn settle_conflict_dependents(game_dir: &Path, game_version: &str) -> bool {
    let mods_dir = game_dir.join("mods");
    let gone: Vec<String> = left_out_applicable(game_dir, game_version)
        .into_iter()
        .map(|r| r.id)
        .collect();
    let backup = super::duplicates::backup_root(game_dir);
    let back = super::conflict_dependents::reenable(game_dir, &mods_dir);
    for file in &back {
        log::info!("{file} was turned on again: what it needs is installed.");
    }
    let off = super::conflict_dependents::disable(game_dir, &mods_dir, &backup, &gone);
    for (file, need) in &off {
        log::info!("{file} was turned off: it needs {need}, which was left out.");
    }
    !back.is_empty() || !off.is_empty()
}

fn sync_locked(
    target: SyncTarget<'_>,
    enabled: bool,
    shaders: bool,
    extras: &[String],
    install: impl FnOnce(
        &SyncTarget<'_>,
        &[&str],
    ) -> Result<(Vec<super::InstalledMod>, Vec<super::Failed>)>,
) -> Result<Synced> {
    let SyncTarget {
        game_dir,
        game_version,
        loader,
        loader_version: _,
        launcher_owned_vanilla,
        progress,
    } = target;
    clear_pending(game_dir)?;
    let state: State = load_json(&state_path(game_dir))?.unwrap_or_default();
    let mods_dir = game_dir.join("mods");
    let mut wanted = if enabled {
        supported_mods(game_version)
    } else {
        Vec::new()
    };
    if shaders {
        wanted.push((super::packs::IRIS, "Iris"));
    }
    // The chosen extras that exist, in a fixed order (so the same choice is the same key).
    let chosen: Vec<&(&str, &str, &str)> = OPTIONAL
        .iter()
        .filter(|(id, _, _)| extras.iter().any(|e| e == id))
        .collect();
    wanted.extend(chosen.iter().map(|(id, name, _)| (*id, *name)));
    let extras_key = chosen
        .iter()
        .map(|(id, _, _)| *id)
        .collect::<Vec<_>>()
        .join("+");
    if wanted.is_empty() {
        return remove_all(game_dir).map(|()| Synced::InOrder);
    }
    let modded = loader.is_some();
    let loader = loader.unwrap_or(LoaderKind::Fabric);
    // In an instance with the player's own mods what is asked for depends on those too.
    let none_key = (!modded).then(|| {
        let ids: Vec<&str> = wanted.iter().map(|(id, _)| *id).collect();
        ids.join("+")
    });
    let check = || {
        // The old set has already been stashed. Park any incompatible leftovers
        // before deciding which active jars need or provide dependencies.
        if launcher_owned_vanilla {
            park_incompatible_vanilla(game_dir, game_version)?;
        }
        dependencies::check(game_dir, game_version, loader, progress)
    };
    let same_set = state.game_version == game_version
        && state.shaders == shaders
        && state.extras == extras_key;
    let index = index_path(game_dir);
    let restored = if same_set {
        false
    } else {
        // Another version's set: keep it for later, and bring back this one's if we have it.
        super::slim_api::undo(&mods_dir)?;
        stash(game_dir, &state)?;
        remove_all(game_dir)?;
        unstash(
            game_dir,
            game_version,
            shaders,
            &extras_key,
            none_key.as_deref(),
        )?
    };
    // Tekst 2.4+ pulls in Polydium + OneConfig + PolyCompose (heavy Jetpack Compose UI
    // that clashes with Polarium and hurts low-end FPS). Clean out any copies Arctic's
    // performance set previously installed (never touches player-installed jars).
    const RETIRED_FABRIC_PROJECTS: &[&str] = &[
        "FpA7WWnj", // Tekst
        "hbSfT032", // Polydium
        "AibBIVmj", // OneConfig
        "eHe8QhtD", // PolyCompose
    ];
    {
        let mut current = ModIndex::load(&index)?;
        let to_remove: Vec<String> = current
            .mods
            .iter()
            .filter(|m| RETIRED_FABRIC_PROJECTS.contains(&m.project_id.as_str()))
            .map(|m| m.file_name.clone())
            .collect();
        if !to_remove.is_empty() {
            super::slim_api::undo(&mods_dir)?;
            for file_name in to_remove {
                log::info!("removing retired performance mod: {file_name}");
                super::files::delete(&mods_dir, &file_name)?;
                current = current.without_file(&file_name);
            }
            current.save(&index)?;
        }
    }
    if game_version == "1.16" {
        if let Some(m) = ModIndex::load(&index)?.by_project(ENTITY_CULLING) {
            super::slim_api::undo(&mods_dir)?;
            super::remove(&mods_dir, &index, &m.file_name)?;
        }
        if enabled {
            log::info!(
                "EntityCulling skipped for Minecraft 1.16: compatible Fabric API lacks lifecycle events v1"
            );
        }
    }
    if modded && (same_set || restored) {
        if same_set {
            super::slim_api::undo(&mods_dir)?;
        }
        leave_players_mods(game_dir, &mut wanted)?;
    }
    if restored || wanted.is_empty() {
        return Ok(Synced::in_order(check()? && !restored));
    }
    // A set on disk that declares its own break (Sodium 0.9.3 next to Iris 1.11.7) is not
    // settled, however fresh the check: it goes through the install, which swaps it.
    let clean = managed_conflicts(game_dir).is_empty();
    // Iris is wanted but isn't in the set (no build yet, or Modrinth was out of reach): shaders
    // are something the player asked for, so look again after hours, not after the weekly look.
    let iris_missing = wanted.iter().any(|(id, _)| *id == super::packs::IRIS)
        && ModIndex::load(&index)?
            .by_project(super::packs::IRIS)
            .is_none();
    let retry_iris =
        iris_missing && crate::auth::now_secs().saturating_sub(state.checked) >= IRIS_RETRY_SECS;
    if same_set && !state.update_waiting && clean && !retry_iris && all_present(&index, &mods_dir)?
    {
        let due = crate::auth::now_secs().saturating_sub(state.checked) >= RECHECK_SECS;
        if due {
            // Due for a look at Modrinth: the game starts with what is here meanwhile,
            // and only a real update is installed (at the next start).
            let ids: Vec<String> = wanted.iter().map(|(id, _)| (*id).to_owned()).collect();
            recheck_later(game_dir.to_path_buf(), ids, game_version.to_owned(), state);
        }
        return Ok(Synced::in_order(check()? && !due));
    }
    // New or changed mods are about to be written: Fabric API goes back to the whole one first.
    super::slim_api::undo(&mods_dir)?;
    if modded {
        leave_players_mods(game_dir, &mut wanted)?;
        if wanted.is_empty() {
            // The player has all of it: nothing here depends on Modrinth.
            return Ok(Synced::in_order(check()?));
        }
    }
    let ids: Vec<&str> = wanted.iter().map(|(id, _)| *id).collect();
    let install = install(&target, &ids);
    let checked = check();
    let (installed, failed) = install?;
    let complete = checked?;
    let mut reached = !installed.is_empty();
    let mut only_no_build = true;
    for (id, e) in failed {
        let name = wanted
            .iter()
            .find(|(i, _)| *i == id)
            .map_or(id.as_str(), |(_, n)| n);
        match e {
            crate::Error::Http(e) => {
                only_no_build = false;
                log::info!("{name}: can't reach Modrinth: {e}");
            }
            e => {
                only_no_build &= super::resolve::is_no_version(&e);
                // Usually "no version for this Minecraft yet".
                reached = true;
                log::info!("{name} skipped for {game_version}: {e}");
            }
        }
    }
    if reached {
        // Modrinth said of every project that it has no build: worth keeping across a version
        // switch (an answer that could not be had or read is asked for again).
        let nothing = only_no_build && !index.exists();
        save_json(
            &state_path(game_dir),
            &State {
                game_version: game_version.to_owned(),
                shaders,
                extras: extras_key,
                checked: crate::auth::now_secs(),
                update_waiting: false,
                none_for: none_key.filter(|_| nothing).unwrap_or_default(),
            },
        )?;
    }
    Ok(if complete && installed.is_empty() && only_no_build {
        Synced::NothingToAdd
    } else {
        Synced::Open
    })
}

/// Jars of the set that can't run next to another jar there: one declares a break, or one of the
/// launcher's own jars needs a version of another of them that isn't there (Iris 1.12.3 with
/// Sodium 0.9.2). Local only.
fn managed_conflicts(game_dir: &Path) -> Vec<crate::crash_conflicts::InstalledMod> {
    let managed = installed_files(game_dir);
    super::breaks::conflicting(&game_dir.join("mods"), &managed)
}

fn install_wanted(
    target: &SyncTarget<'_>,
    ids: &[&str],
) -> Result<(Vec<super::InstalledMod>, Vec<super::Failed>)> {
    let loaders = super::modrinth::compatible_loaders(LoaderKind::Fabric, target.game_version);
    let source = super::resolve::Modrinth {
        loaders: &loaders,
        game_version: target.game_version,
    };
    let inspect = super::breaks::JarFacts::new(&target.game_dir.join("mods"));
    install_wanted_with(target, ids, &source, &inspect, |plan, current| {
        dependencies::install_plan(plan, current, target.game_dir, target.progress, |_| Ok(()))
    })
}

/// [`install_wanted`] with the version source, the jar facts and the install step given.
fn install_wanted_with(
    target: &SyncTarget<'_>,
    ids: &[&str],
    source: &(dyn super::resolve::VersionSource + Sync),
    inspect: &dyn super::breaks::Inspect,
    install: impl FnOnce(&[super::resolve::Planned], &ModIndex) -> Result<Vec<super::InstalledMod>>,
) -> Result<(Vec<super::InstalledMod>, Vec<super::Failed>)> {
    let SyncTarget {
        game_dir,
        game_version,
        loader,
        loader_version,
        progress,
        ..
    } = *target;
    let mods_dir = game_dir.join("mods");
    // Mods turned off for a mod that was left out come back once what they need is there again.
    for file in super::conflict_dependents::reenable(game_dir, &mods_dir) {
        log::info!("{file} was turned on again: what it needs is installed.");
    }
    let current = ModIndex::load(&index_path(game_dir))?;
    let mut existing = super::installed_projects(&current, &mods_dir);
    // A jar that declares a break against another one is planned again, so a compatible
    // version replaces it.
    for m in managed_conflicts(game_dir) {
        if let Some(entry) = current.by_file(&m.file) {
            existing.remove(&entry.project_id);
        }
    }
    // What such a jar needs another version of is planned again with it, as a pair: moving
    // only the one that needs it would pick the same version next to the old one again.
    let owned = super::owned_files(&current);
    for m in super::breaks::unmet_needs(&mods_dir, &owned) {
        if let Some(entry) = current.by_file(&m.file) {
            existing.remove(&entry.project_id);
        }
    }
    if loader.is_some() {
        let our_files: Vec<String> = current.mods.iter().map(|m| m.file_name.clone()).collect();
        let player_ids = players_mod_ids(&mods_dir, &our_files);
        for project in MODS
            .iter()
            .map(|(id, _)| *id)
            .chain([dependencies::FABRIC_API])
        {
            if provided_by(project)
                .0
                .iter()
                .any(|id| player_ids.contains(*id))
            {
                existing.insert(project.to_owned());
            }
        }
    }
    // What was left out for the same reason last time is not planned (or told about) again.
    let known = left_out_applicable(game_dir, game_version);
    let ids: Vec<&str> = ids
        .iter()
        .copied()
        .filter(|project| !left_out_skips(&known, project))
        .collect();
    if ids.is_empty() {
        return Ok((Vec::new(), Vec::new()));
    }
    progress(crate::ProgressInfo::stage("Finding mods"));
    let loaders = super::modrinth::compatible_loaders(LoaderKind::Fabric, game_version);
    let plan_target = super::resolve::Target {
        loaders: &loaders,
        game_version,
        loader_name: LoaderKind::Fabric.label(),
        loader_version: loader_version.filter(|_| loader == Some(LoaderKind::Fabric)),
    };
    let (plan, failed, dropped) = super::plan_many_with(
        &ids,
        plan_target,
        &existing,
        &owned,
        &mods_dir,
        source,
        inspect,
    );
    let (fresh, repeated) = note_left_out(game_dir, game_version, &known, dropped);
    for (dropped, notify) in [(&fresh, true), (&repeated, false)] {
        super::apply_dropped(
            dropped,
            game_version,
            &mods_dir,
            &index_path(game_dir),
            progress,
            notify,
        );
    }
    let installed = if plan.is_empty() {
        Vec::new()
    } else {
        install(&plan, &current)?
    };
    Ok((installed, failed))
}

/// A mod left out because another one breaks it, remembered so the next starts don't ask
/// Modrinth for it again and tell the player again.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
struct LeftOut {
    /// Mod id of the one left out.
    id: String,
    /// Mod id and version of the one that breaks it.
    by: String,
    by_version: String,
    game_version: String,
    /// Unix seconds: after the weekly look interval Modrinth is asked again.
    at: u64,
}

fn left_out_path(game_dir: &Path) -> PathBuf {
    game_dir.join("arctic-performance-left-out.json")
}

/// The records whose cause still holds: same game version, the same build of the mod that
/// breaks it is still there, and the mod left out is not (a fitting one the player added
/// ends the record).
fn left_out_applicable(game_dir: &Path, game_version: &str) -> Vec<LeftOut> {
    let records: Vec<LeftOut> = load_json(&left_out_path(game_dir))
        .ok()
        .flatten()
        .unwrap_or_default();
    if records.is_empty() {
        return records;
    }
    let jars = crate::crash_conflicts::scan(&game_dir.join("mods"));
    records
        .into_iter()
        .filter(|r| {
            r.game_version == game_version
                && jars
                    .iter()
                    .any(|j| j.id.eq_ignore_ascii_case(&r.by) && j.version == r.by_version)
                && !jars.iter().any(|j| j.id.eq_ignore_ascii_case(&r.id))
        })
        .collect()
}

/// Is `project` one a record still keeps out (and not due for another look yet)?
fn left_out_skips(known: &[LeftOut], project: &str) -> bool {
    let now = crate::auth::now_secs();
    known.iter().any(|r| {
        now.saturating_sub(r.at) < RECHECK_SECS
            && provided_by(project)
                .0
                .iter()
                .any(|id| id.eq_ignore_ascii_case(&r.id))
    })
}

/// Remember what was left out; returns it split into what the player hasn't been told about
/// and what they have (the same mod, for the same cause).
fn note_left_out(
    game_dir: &Path,
    game_version: &str,
    known: &[LeftOut],
    dropped: Vec<super::breaks::Dropped>,
) -> (Vec<super::breaks::Dropped>, Vec<super::breaks::Dropped>) {
    let now = crate::auth::now_secs();
    let record = |d: &super::breaks::Dropped| LeftOut {
        id: d.id.clone(),
        by: d.by.clone(),
        by_version: d.by_mod.version.clone(),
        game_version: game_version.to_owned(),
        at: now,
    };
    let (repeated, fresh): (Vec<_>, Vec<_>) = dropped.into_iter().partition(|d| {
        let r = record(d);
        known
            .iter()
            .any(|k| LeftOut { at: 0, ..k.clone() } == LeftOut { at: 0, ..r.clone() })
    });
    let mut all: Vec<LeftOut> = fresh.iter().chain(&repeated).map(record).collect();
    let kept: Vec<LeftOut> = known
        .iter()
        .filter(|k| !all.iter().any(|a| a.id == k.id))
        .cloned()
        .collect();
    all.extend(kept);
    let path = left_out_path(game_dir);
    let result = if all.is_empty() {
        match fs::remove_file(&path) {
            Err(e) if e.kind() != std::io::ErrorKind::NotFound => Err(e.to_string()),
            _ => Ok(()),
        }
    } else {
        save_json(&path, &all).map_err(|e| e.to_string())
    };
    if let Err(e) = result {
        log::debug!("performance mods: couldn't note what was left out: {e}");
    }
    (fresh, repeated)
}

fn pending_path(game_dir: &Path) -> PathBuf {
    game_dir.join(".arctic").join("performance-pending.json")
}

/// Some downloads can succeed before another fails. Remember new jars until
/// the install publishes its index, so interrupted installs leave no orphans.
fn record_pending(game_dir: &Path, mods: &[super::InstalledMod], current: &ModIndex) -> Result<()> {
    let mods_dir = game_dir.join("mods");
    let files: Vec<_> = mods
        .iter()
        .map(|m| &m.file_name)
        .filter(|name| current.by_file(name).is_none() && !super::files::exists(&mods_dir, name))
        .collect();
    save_json(&pending_path(game_dir), &files)
}

fn clear_pending(game_dir: &Path) -> Result<()> {
    let path = pending_path(game_dir);
    let Some(files) = load_json::<Vec<String>>(&path)? else {
        return Ok(());
    };
    let current = ModIndex::load(&index_path(game_dir))?;
    for name in files {
        if current.by_file(&name).is_none() {
            super::files::delete(&game_dir.join("mods"), &name)?;
        }
    }
    fs::remove_file(&path).at(&path)
}

fn all_present(index: &Path, mods_dir: &Path) -> Result<bool> {
    let tracked = ModIndex::load(index)?;
    let present = present_in(mods_dir);
    Ok(tracked.mods.iter().all(|m| present(&m.file_name)))
}

/// Is a file of the index there? Fabric API counts while it is cut down.
fn present_in(mods_dir: &Path) -> impl Fn(&str) -> bool {
    let stashed = super::slim_api::stashed(mods_dir);
    let mods_dir = mods_dir.to_path_buf();
    move |name| super::files::exists(&mods_dir, name) || stashed.as_deref() == Some(name)
}

/// Ask Modrinth for newer builds in the background (it can take seconds).
/// Nothing new: the set counts as checked. Something new: the check stays
/// due, so the next start installs it.
fn recheck_later(game_dir: PathBuf, ids: Vec<String>, game_version: String, state: State) {
    std::thread::spawn(move || {
        let mods_dir = game_dir.join("mods");
        let ids: Vec<&str> = ids.iter().map(String::as_str).collect();
        let waiting = super::updates_waiting(
            &ids,
            &game_version,
            LoaderKind::Fabric,
            &mods_dir,
            &index_path(&game_dir),
            &present_in(&mods_dir),
        );
        match waiting {
            Ok(Some(waiting)) => {
                if let Err(e) = note_recheck(&game_dir, state, waiting) {
                    log::warn!("performance mods: couldn't note the check: {e}");
                }
            }
            Ok(None) => {
                log::info!("performance mods: Modrinth not reachable, checking again later")
            }
            Err(e) => log::warn!("performance mods: couldn't check for updates: {e}"),
        }
    });
}

fn note_recheck(game_dir: &Path, mut checked: State, waiting: bool) -> Result<()> {
    let _lock = lock(game_dir)?;
    let path = state_path(game_dir);
    if load_json::<State>(&path)?.as_ref() != Some(&checked) {
        return Ok(());
    }
    checked.update_waiting = waiting;
    if waiting {
        log::info!("performance mods: updates found, installed at the next start");
    } else {
        checked.checked = crate::auth::now_secs();
    }
    save_json(&path, &checked)
}

/// Delete every mod the Performance switch installed.
fn remove_all(game_dir: &Path) -> Result<()> {
    let index = index_path(game_dir);
    super::slim_api::undo(&game_dir.join("mods"))?;
    let mods_dir = game_dir.join("mods");
    if index.exists() {
        for m in ModIndex::load(&index)?.mods {
            super::files::delete(&mods_dir, &m.file_name)?;
        }
        fs::remove_file(&index).at(&index)?;
    }
    let state = state_path(game_dir);
    if state.exists() {
        std::fs::remove_file(&state).map_err(|e| crate::Error::io(&state, e))?;
    }
    Ok(())
}

/// Names of the performance mods currently installed in `game_dir`.
pub fn installed(game_dir: &Path) -> Vec<String> {
    ModIndex::load(&index_path(game_dir))
        .map(|i| {
            i.mods
                .into_iter()
                .filter(|m| !m.dependency)
                .map(|m| m.title)
                .collect()
        })
        .unwrap_or_default()
}

/// File names of the performance mods in `game_dir` (they're managed by
/// the switch, not by the player).
pub fn installed_files(game_dir: &Path) -> Vec<String> {
    ModIndex::load(&index_path(game_dir))
        .map(|i| i.mods.into_iter().map(|m| m.file_name).collect())
        .unwrap_or_default()
}

/// Handle older, unrecorded API slimming before sync tries to move the set.
pub(crate) fn recover_vanilla_api(game_dir: &Path) -> Result<()> {
    let _lock = lock(game_dir)?;
    super::slim_api::recover_orphans(&game_dir.join("mods"))
}

pub(crate) fn finish_vanilla(
    game_dir: &Path,
    game_version: &str,
    launcher_owned: bool,
    slim_api: bool,
) -> Result<bool> {
    let _lock = lock(game_dir)?;
    if launcher_owned {
        park_incompatible_vanilla(game_dir, game_version)?;
    }
    let mods_dir = game_dir.join("mods");
    // `Ok(false)`: the Fabric API could not be cut down this time (the whole one is in place).
    let mut done = true;
    if slim_api && let Err(e) = super::slim_api::apply(&mods_dir) {
        log::warn!("couldn't cut Fabric API down: {e}");
        super::slim_api::undo(&mods_dir)?;
        done = false;
    }
    Ok(done)
}

/// The state and index can disagree after a crash or a launch from an older
/// Arctic build. Check the manifests before Fabric sees the active jars.
fn park_incompatible_vanilla(game_dir: &Path, game_version: &str) -> Result<()> {
    let mods_dir = game_dir.join("mods");
    let mut stale = incompatible_jars(game_dir, game_version)?;
    if stale.is_empty() {
        return Ok(());
    }
    if super::slim_api::stashed_jar(&mods_dir).is_some() {
        super::slim_api::undo(&mods_dir)?;
        stale = incompatible_jars(game_dir, game_version)?;
    }
    if stale.is_empty() {
        return Ok(());
    }
    let index = index_path(game_dir);
    let mut tracked = ModIndex::load(&index).unwrap_or_default();
    let old_count = tracked.mods.len();
    let mut jars: Vec<_> = stale
        .iter()
        .map(|jar| (jar.clone(), "incompatible Minecraft version"))
        .collect();
    // A stale set can include libraries with no Minecraft predicate of their own.
    // If every root is gone, its tracked dependencies have nothing left to serve.
    let roots = || {
        tracked
            .mods
            .iter()
            .filter(|m| !m.dependency)
            .map(|m| mods_dir.join(&m.file_name))
    };
    if roots().any(|root| stale.contains(&root))
        && !roots().any(|root| root.is_file() && !stale.contains(&root))
    {
        for dep in tracked.mods.iter().filter(|m| m.dependency) {
            super::files::check_file_name(&dep.file_name)?;
            let jar = mods_dir.join(&dep.file_name);
            if jar.is_file() && !stale.contains(&jar) {
                jars.push((jar, "dependency of the stale Performance set"));
            }
        }
    }
    let aside = game_dir
        .join(".arctic/performance-incompatible")
        .join(uuid::Uuid::new_v4().to_string());
    fs::create_dir_all(&aside).at(&aside)?;
    for (jar, reason) in jars {
        let Some(name) = jar.file_name() else {
            continue;
        };
        fs::rename(&jar, aside.join(name)).at(&jar)?;
        tracked.mods.retain(|m| m.file_name.as_str() != name);
        log::warn!(
            "performance mods: moved {} aside before launching Minecraft {game_version} ({reason})",
            name.to_string_lossy()
        );
    }
    if tracked.mods.len() < old_count
        && let Err(e) = tracked.save(&index)
    {
        log::warn!(
            "performance mods: couldn't update the index after moving stale jars aside: {e}"
        );
    }
    Ok(())
}

fn incompatible_jars(game_dir: &Path, game_version: &str) -> Result<Vec<PathBuf>> {
    let mods_dir = game_dir.join("mods");
    let files = match fs::read_dir(&mods_dir) {
        Ok(files) => files,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(Vec::new()),
        Err(e) => return Err(crate::Error::io(&mods_dir, e)),
    };
    let indexed = installed_files(game_dir);
    let generated = super::slim_api::generated_files(&mods_dir);
    let parked = super::slim_api::stashed_jar(&mods_dir);
    let mut jars = Vec::new();
    for jar in files
        .map(|e| e.map(|e| e.path()).at(&mods_dir))
        .chain(parked.into_iter().map(Ok))
    {
        let jar = jar?;
        let Some(name) = jar.file_name().and_then(|name| name.to_str()) else {
            continue;
        };
        if super::files::check_file_name(name).is_err()
            || crate::migrate::ranges::game_fits(&jar, game_version, LoaderKind::Fabric)
                != Some(false)
        {
            continue;
        }
        let managed = indexed.iter().chain(&generated).any(|file| file == name)
            || matches!(
                name,
                crate::arctic_mod::FILE_NAME | super::polarium::FILE_NAME
            )
            || crate::migrate::detect::mod_identity(&jar).is_some_and(|(id, _)| {
                is_performance_mod(&id)
                    || matches!(
                        id.as_str(),
                        "iris"
                            | "waveycapes"
                            | "fabric-api"
                            | "fabric"
                            | "fabric-language-kotlin"
                            | "fabric-renderer-api-v1"
                    )
            });
        if managed {
            jars.push(jar);
        }
    }
    Ok(jars)
}

#[cfg(test)]
mod tests {
    #[test]
    fn forge_jars_are_told_by_their_names() {
        let words: &[&str] = &["entityculling", "entity-culling"];
        assert!(super::named_like("EntityCulling-Forge-1.8.9.jar", words));
        assert!(super::named_like("entity-culling-1.6.jar", words));
        assert!(!super::named_like("OptiFine_1.8.9_HD_U_M5.jar", words));
        assert!(!super::named_like("entityculling-notes.txt", words));
        assert!(
            !FORGE_189.iter().any(|(_, name, _)| *name == "Patcher"),
            "Patcher is no longer installed"
        );
        assert!(super::forge_supported("1.8.9"));
        assert!(!super::forge_supported("1.12.2"));
    }

    use super::*;
    use crate::mods::InstalledMod;

    fn tracked(file: &str) -> InstalledMod {
        InstalledMod {
            project_id: "p".into(),
            version_id: "v".into(),
            title: "Sodium".into(),
            version_number: "1".into(),
            file_name: file.into(),
            icon_url: None,
            dependency: false,
        }
    }

    #[test]
    fn turning_off_removes_only_its_own_mods() {
        let dir = tempfile::tempdir().unwrap();
        let mods = dir.path().join("mods");
        std::fs::create_dir_all(&mods).unwrap();
        std::fs::write(mods.join("sodium.jar"), b"x").unwrap();
        std::fs::write(mods.join("mine.jar"), b"y").unwrap();
        ModIndex::default()
            .with(tracked("sodium.jar"))
            .save(&index_path(dir.path()))
            .unwrap();
        assert_eq!(installed(dir.path()), vec!["Sodium".to_owned()]);

        sync(dir.path(), "26.3", false, false, &[], None, &|_| {}).unwrap();
        assert!(!mods.join("sodium.jar").exists());
        assert!(mods.join("mine.jar").exists());
        assert!(installed(dir.path()).is_empty());
    }

    #[test]
    fn recent_check_for_the_same_version_skips_the_network() {
        let dir = tempfile::tempdir().unwrap();
        let mods = dir.path().join("mods");
        std::fs::create_dir_all(&mods).unwrap();
        std::fs::write(mods.join("sodium.jar"), b"x").unwrap();
        ModIndex::default()
            .with(tracked("sodium.jar"))
            .save(&index_path(dir.path()))
            .unwrap();
        let state = State {
            game_version: "26.3".into(),
            shaders: false,
            extras: String::new(),
            checked: crate::auth::now_secs(),
            update_waiting: false,
            none_for: String::new(),
        };
        save_json(&state_path(dir.path()), &state).unwrap();
        // Would fail (and log) if it tried Modrinth with a fake version.
        sync(dir.path(), "26.3", true, false, &[], None, &|_| {}).unwrap();
        assert!(mods.join("sodium.jar").exists());
    }

    fn versioned_jar(id: &str, version: &str, breaks: serde_json::Value) -> Vec<u8> {
        jar_with(id, version, breaks, serde_json::json!({}))
    }

    fn jar_with(
        id: &str,
        version: &str,
        breaks: serde_json::Value,
        depends: serde_json::Value,
    ) -> Vec<u8> {
        use std::io::{Cursor, Write};
        let mut zip = zip::ZipWriter::new(Cursor::new(Vec::new()));
        zip.start_file("fabric.mod.json", zip::write::SimpleFileOptions::default())
            .unwrap();
        let meta = serde_json::json!({
            "schemaVersion": 1, "id": id, "version": version, "breaks": breaks,
            "depends": depends,
        });
        zip.write_all(meta.to_string().as_bytes()).unwrap();
        zip.finish().unwrap().into_inner()
    }

    #[test]
    fn a_fresh_set_that_declares_a_break_is_swapped_on_the_next_sync() {
        use serde_json::json;
        let dir = tempfile::tempdir().unwrap();
        let game = dir.path();
        let mods = game.join("mods");
        fs::create_dir_all(&mods).unwrap();
        fs::write(
            mods.join("sodium-0.9.3.jar"),
            versioned_jar("sodium", "0.9.3", json!({"iris": "<=1.12.0"})),
        )
        .unwrap();
        fs::write(
            mods.join("iris-1.11.7.jar"),
            versioned_jar("iris", "1.11.7", json!({})),
        )
        .unwrap();
        let mut sodium = tracked("sodium-0.9.3.jar");
        sodium.project_id = "AANobbMI".into();
        let mut iris = tracked("iris-1.11.7.jar");
        iris.project_id = "YL57xq9U".into();
        ModIndex::default()
            .with(sodium)
            .with(iris)
            .save(&index_path(game))
            .unwrap();
        let state = State {
            game_version: "26.3".into(),
            shaders: true,
            extras: String::new(),
            checked: crate::auth::now_secs(),
            update_waiting: false,
            none_for: String::new(),
        };
        save_json(&state_path(game), &state).unwrap();

        // Neither the settled record nor the fast path may hold a conflicting set.
        let instance = crate::instances::Instance::arctic_default();
        let settled = settled::Settled::new(game, "26.3", &instance, true);
        settled.remember(settled.inputs(), None);
        assert!(!settled.holds(settled.inputs().as_ref()));

        let mut installed = false;
        sync_with_install(vanilla_target(game, "26.3"), true, true, &[], |_, ids| {
            installed = true;
            assert!(ids.contains(&"AANobbMI"));
            fs::remove_file(mods.join("sodium-0.9.3.jar")).unwrap();
            fs::write(
                mods.join("sodium-0.9.2.jar"),
                versioned_jar("sodium", "0.9.2", json!({})),
            )
            .unwrap();
            Ok((Vec::new(), Vec::new()))
        })
        .unwrap();
        assert!(installed, "the conflicting set must not take the fast path");
        assert!(mods.join("sodium-0.9.2.jar").exists());
        assert!(crate::mods::breaks::declaring_conflicts(&mods).is_empty());
    }

    #[test]
    fn mods_of_the_player_that_conflict_do_not_keep_the_set_from_settling() {
        use serde_json::json;
        let dir = tempfile::tempdir().unwrap();
        let game = dir.path();
        let mods = game.join("mods");
        installed_set(game, "26.3", "sodium.jar");
        let write = |file: &str, bytes| fs::write(mods.join(file), bytes).unwrap();
        write("sodium.jar", versioned_jar("sodium", "0.9.3", json!({})));
        write("a.jar", versioned_jar("a", "1.0", json!({"b": "*"})));
        write("b.jar", versioned_jar("b", "1.0", json!({})));
        assert!(managed_conflicts(game).is_empty());
        // One of the pair is the launcher's: that it can do something about, either way round.
        write("a.jar", versioned_jar("a", "1.0", json!({"sodium": "*"})));
        assert_eq!(managed_conflicts(game).len(), 1);
        write("a.jar", versioned_jar("a", "1.0", json!({})));
        write(
            "sodium.jar",
            versioned_jar("sodium", "0.9.3", json!({"a": "*"})),
        );
        assert_eq!(managed_conflicts(game).len(), 1);
    }

    #[test]
    fn iris_needing_a_newer_sodium_is_not_settled_and_is_swapped_on_the_next_sync() {
        use serde_json::json;
        let dir = tempfile::tempdir().unwrap();
        let game = dir.path();
        let mods = game.join("mods");
        fs::create_dir_all(&mods).unwrap();
        fs::write(
            mods.join("sodium-0.9.2.jar"),
            versioned_jar("sodium", "0.9.2", json!({})),
        )
        .unwrap();
        fs::write(
            mods.join("iris-1.12.3.jar"),
            jar_with("iris", "1.12.3", json!({}), json!({"sodium": ">=0.9.3"})),
        )
        .unwrap();
        let mut sodium = tracked("sodium-0.9.2.jar");
        sodium.project_id = "AANobbMI".into();
        let mut iris = tracked("iris-1.12.3.jar");
        iris.project_id = "YL57xq9U".into();
        ModIndex::default()
            .with(sodium)
            .with(iris)
            .save(&index_path(game))
            .unwrap();
        let state = State {
            game_version: "26.3".into(),
            shaders: true,
            extras: String::new(),
            checked: crate::auth::now_secs(),
            update_waiting: false,
            none_for: String::new(),
        };
        save_json(&state_path(game), &state).unwrap();
        assert_eq!(managed_conflicts(game).len(), 1);
        let instance = crate::instances::Instance::arctic_default();
        let settled = settled::Settled::new(game, "26.3", &instance, true);
        settled.remember(settled.inputs(), None);
        assert!(!settled.holds(settled.inputs().as_ref()));

        let mut installed = false;
        sync_with_install(vanilla_target(game, "26.3"), true, true, &[], |_, ids| {
            installed = true;
            assert!(ids.contains(&"AANobbMI") && ids.contains(&"YL57xq9U"));
            fs::remove_file(mods.join("sodium-0.9.2.jar")).unwrap();
            fs::write(
                mods.join("sodium-0.9.3.jar"),
                versioned_jar("sodium", "0.9.3", json!({})),
            )
            .unwrap();
            Ok((Vec::new(), Vec::new()))
        })
        .unwrap();
        assert!(
            installed,
            "the unmet dependency must not take the fast path"
        );
        assert!(managed_conflicts(game).is_empty());

        // The same player jars are not judged: with the pair not in the index nothing is a conflict.
        ModIndex::default().save(&index_path(game)).unwrap();
        fs::remove_file(mods.join("sodium-0.9.3.jar")).unwrap();
        fs::write(
            mods.join("sodium-0.9.2.jar"),
            versioned_jar("sodium", "0.9.2", json!({})),
        )
        .unwrap();
        assert!(managed_conflicts(game).is_empty());
    }

    type Build = (
        &'static str,
        &'static str,
        &'static str,
        &'static str,
        &'static str,
        Option<&'static str>,
    );

    /// Sodium and Iris builds as Modrinth and their jars would tell them:
    /// (version id, project, mod id, version, published, iris needs sodium).
    const WORLD: &[Build] = &[
        ("s092", "AANobbMI", "sodium", "0.9.2", "2026-11-10", None),
        ("s093", "AANobbMI", "sodium", "0.9.3", "2026-12-01", None),
        (
            "i1117",
            "YL57xq9U",
            "iris",
            "1.11.7",
            "2026-11-12",
            Some(">=0.9.2"),
        ),
        (
            "i1123",
            "YL57xq9U",
            "iris",
            "1.12.3",
            "2026-12-02",
            Some(">=0.9.3"),
        ),
    ];

    struct World {
        /// Version ids Modrinth knows of.
        known: Vec<&'static str>,
        /// Answer every question with an error (Modrinth out of reach).
        down: bool,
    }

    fn entry_of(
        id: &str,
    ) -> &'static (
        &'static str,
        &'static str,
        &'static str,
        &'static str,
        &'static str,
        Option<&'static str>,
    ) {
        WORLD.iter().find(|w| w.0 == id).unwrap()
    }

    impl World {
        fn new(known: &[&'static str]) -> Self {
            Self {
                known: known.to_vec(),
                down: false,
            }
        }

        fn version(&self, id: &str) -> crate::mods::modrinth::Version {
            let w = entry_of(id);
            serde_json::from_value(serde_json::json!({
                "id": w.0, "project_id": w.1, "version_number": w.3,
                "version_type": "release", "date_published": format!("{}T00:00:00Z", w.4),
                "game_versions": ["26.3"], "loaders": ["fabric"],
                "files": [{"url": "https://cdn/x.jar", "filename": format!("{}-{}.jar", w.2, w.3),
                           "primary": true, "size": 1, "hashes": {"sha1": "00"}}],
                "dependencies": [],
            }))
            .unwrap()
        }
    }

    fn jar_bytes(id: &str) -> Vec<u8> {
        use serde_json::json;
        let w = entry_of(id);
        let depends = w.5.map_or(json!({}), |r| json!({"sodium": r}));
        jar_with(w.2, w.3, json!({}), depends)
    }

    impl crate::mods::resolve::VersionSource for World {
        fn project_versions(&self, project: &str) -> Result<Vec<crate::mods::modrinth::Version>> {
            if self.down {
                return Err(crate::Error::Other("Modrinth is down".into()));
            }
            Ok(self
                .known
                .iter()
                .filter(|id| entry_of(id).1 == project)
                .map(|id| self.version(id))
                .collect())
        }

        fn version(&self, id: &str) -> Result<crate::mods::modrinth::Version> {
            Ok(World::version(self, id))
        }
    }

    impl crate::mods::breaks::Inspect for World {
        fn facts(&self, v: &crate::mods::modrinth::Version) -> Option<InstalledMod2> {
            let bytes = jar_bytes(&v.id);
            let dir = tempfile::tempdir().ok()?;
            let path = dir.path().join("x.jar");
            fs::write(&path, bytes).ok()?;
            crate::crash_conflicts::read_jar(&path)
        }
    }

    type InstalledMod2 = crate::crash_conflicts::InstalledMod;

    /// Put the given versions in the mods folder and the index.
    fn lay(game: &Path, versions: &[&str]) {
        let mods = game.join("mods");
        fs::create_dir_all(&mods).unwrap();
        let mut index = ModIndex::default();
        for id in versions {
            let w = entry_of(id);
            let file = format!("{}-{}.jar", w.2, w.3);
            fs::write(mods.join(&file), jar_bytes(id)).unwrap();
            let mut m = tracked(&file);
            m.project_id = w.1.into();
            m.version_id = w.0.into();
            m.version_number = w.3.into();
            index = index.with(m);
        }
        index.save(&index_path(game)).unwrap();
        save_json(
            &state_path(game),
            &State {
                game_version: "26.3".into(),
                shaders: true,
                extras: String::new(),
                checked: crate::auth::now_secs(),
                update_waiting: false,
                none_for: String::new(),
            },
        )
        .unwrap();
    }

    /// The install step with the downloads faked: the planned jars are written and recorded.
    fn fake_install(
        game: &Path,
    ) -> impl FnOnce(&[crate::mods::resolve::Planned], &ModIndex) -> Result<Vec<InstalledMod>> + '_
    {
        move |plan, current| {
            let mods = game.join("mods");
            let (entries, _) = crate::mods::prepare(plan, &mods)?;
            for (p, e) in plan.iter().zip(&entries) {
                fs::write(mods.join(&e.file_name), jar_bytes(&p.version.id)).unwrap();
            }
            crate::mods::record(current, &entries, &mods)?.save(&index_path(game))?;
            Ok(entries)
        }
    }

    fn on_disk(game: &Path) -> Vec<String> {
        let mut files: Vec<String> = fs::read_dir(game.join("mods"))
            .unwrap()
            .map(|e| e.unwrap().file_name().to_string_lossy().into_owned())
            .filter(|n| n.ends_with(".jar"))
            .collect();
        files.sort();
        files
    }

    const IDS: [&str; 2] = ["AANobbMI", "YL57xq9U"];

    /// Run the start's sync with the real planning over `world`.
    fn sync_over(game: &Path, world: &World) -> bool {
        let mut asked = false;
        sync_with_install(vanilla_target(game, "26.3"), true, true, &[], |t, ids| {
            asked = true;
            install_wanted_with(t, ids, world, world, fake_install(game))
        })
        .unwrap();
        asked
    }

    #[test]
    fn a_broken_pair_is_replanned_together_and_then_settled() {
        let dir = tempfile::tempdir().unwrap();
        let game = dir.path();
        // Sodium 0.9.3 exists: both move, Iris stays on 1.12.3.
        lay(game, &["s092", "i1123"]);
        let world = World::new(&["s092", "s093", "i1117", "i1123"]);
        assert!(sync_over(game, &world));
        assert_eq!(on_disk(game), ["iris-1.12.3.jar", "sodium-0.9.3.jar"]);
        assert!(managed_conflicts(game).is_empty());
        // Settled: the next start asks for nothing.
        let mut again = false;
        sync_with_install(vanilla_target(game, "26.3"), true, true, &[], |_, _| {
            again = true;
            Ok((Vec::new(), Vec::new()))
        })
        .unwrap();
        assert!(!again);

        // No Sodium 0.9.3: the older compatible pair.
        let dir = tempfile::tempdir().unwrap();
        let game = dir.path();
        lay(game, &["s092", "i1123"]);
        let world = World::new(&["s092", "i1117", "i1123"]);
        assert!(sync_over(game, &world));
        assert_eq!(on_disk(game), ["iris-1.11.7.jar", "sodium-0.9.2.jar"]);
        assert!(managed_conflicts(game).is_empty());
    }

    /// What the built-in Arctic instance does at a start, in order: its folder is cleared of the
    /// player's mods, then the Performance sync runs.
    fn arctic_start(game: &Path, world: &World) -> bool {
        crate::mods::builtin::disable_user_mods(game).unwrap();
        sync_over(game, world)
    }

    #[test]
    fn shaders_on_the_arctic_instance_load_iris_and_it_is_not_put_aside() {
        let dir = tempfile::tempdir().unwrap();
        let game = dir.path();
        let world = World::new(&["s092", "s093", "i1117", "i1123"]);
        fs::create_dir_all(game.join("mods")).unwrap();
        // Fresh folder: the first start installs Sodium and a matching Iris.
        assert!(arctic_start(game, &world));
        assert_eq!(on_disk(game), ["iris-1.12.3.jar", "sodium-0.9.3.jar"]);
        // The next starts keep them (tracked, so not "the player's"), and nothing is put aside.
        for _ in 0..3 {
            arctic_start(game, &world);
            assert_eq!(on_disk(game), ["iris-1.12.3.jar", "sodium-0.9.3.jar"]);
        }
        let disabled = fs::read_dir(game.join("mods"))
            .unwrap()
            .flatten()
            .filter(|e| e.file_name().to_string_lossy().ends_with(".disabled"))
            .count();
        assert_eq!(disabled, 0);
    }

    #[test]
    fn an_iris_that_was_not_there_is_looked_for_again_after_hours() {
        let dir = tempfile::tempdir().unwrap();
        let game = dir.path();
        // Sodium is in, shaders are on, Iris is not (Modrinth had no build at the last look).
        lay(game, &["s093"]);
        let world = World::new(&["s093", "i1123"]);
        let mut asked = false;
        sync_with_install(vanilla_target(game, "26.3"), true, true, &[], |_, _| {
            asked = true;
            Ok((Vec::new(), Vec::new()))
        })
        .unwrap();
        assert!(!asked, "a fresh look is not repeated at once");
        // Hours later the same start asks again, and Iris comes.
        let mut state: State = load_json(&state_path(game)).unwrap().unwrap();
        state.checked = crate::auth::now_secs() - IRIS_RETRY_SECS - 60;
        save_json(&state_path(game), &state).unwrap();
        assert!(sync_over(game, &world));
        assert_eq!(on_disk(game), ["iris-1.12.3.jar", "sodium-0.9.3.jar"]);
    }

    #[test]
    fn a_broken_pair_stays_as_it_is_while_modrinth_is_out_of_reach() {
        let dir = tempfile::tempdir().unwrap();
        let game = dir.path();
        lay(game, &["s092", "i1123"]);
        let mut world = World::new(&["s092", "s093", "i1117", "i1123"]);
        world.down = true;
        assert!(sync_over(game, &world));
        assert_eq!(on_disk(game), ["iris-1.12.3.jar", "sodium-0.9.2.jar"]);
        // Not settled either: it is tried again at the next start.
        assert!(!managed_conflicts(game).is_empty());
    }

    #[test]
    fn a_newer_iris_comes_with_the_sodium_it_needs_or_not_at_all() {
        let target_for = |loaders: &'static [&'static str]| crate::mods::resolve::Target {
            loaders,
            game_version: "26.3",
            loader_name: "Fabric",
            loader_version: None,
        };
        let waiting = |game: &Path, world: &World, projects: &[&str]| {
            crate::mods::updates_waiting_with(
                projects,
                target_for(&["fabric"]),
                &game.join("mods"),
                &index_path(game),
                &present_in(&game.join("mods")),
                world,
                world,
            )
            .unwrap()
        };
        // (a) a newer compatible Sodium: both are an update, and both are installed.
        let dir = tempfile::tempdir().unwrap();
        let game = dir.path();
        lay(game, &["s092", "i1117"]);
        let world = World::new(&["s092", "s093", "i1117", "i1123"]);
        assert_eq!(waiting(game, &world, &IDS), Some(true));
        // Only Iris asked for: Sodium isn't planned, so Iris stays on what fits it.
        assert_eq!(waiting(game, &world, &IDS[1..]), Some(false));
        let mut state: State = load_json(&state_path(game)).unwrap().unwrap();
        state.update_waiting = true;
        save_json(&state_path(game), &state).unwrap();
        assert!(sync_over(game, &world));
        assert_eq!(on_disk(game), ["iris-1.12.3.jar", "sodium-0.9.3.jar"]);
        assert!(managed_conflicts(game).is_empty());

        // (b) no newer Sodium: Iris stays, and nothing is waiting that would never install.
        let dir = tempfile::tempdir().unwrap();
        let game = dir.path();
        lay(game, &["s092", "i1117"]);
        let world = World::new(&["s092", "i1117", "i1123"]);
        assert_eq!(waiting(game, &world, &IDS), Some(false));
        assert_eq!(waiting(game, &world, &IDS[1..]), Some(false));
        // Nor with no other Iris to move to.
        let world = World::new(&["s092", "i1123"]);
        assert_eq!(waiting(game, &world, &IDS), Some(false));
        assert_eq!(waiting(game, &world, &IDS[1..]), Some(false));
        assert_eq!(on_disk(game), ["iris-1.11.7.jar", "sodium-0.9.2.jar"]);
    }

    #[test]
    fn a_due_check_does_not_hold_up_the_start() {
        let dir = tempfile::tempdir().unwrap();
        let mods = dir.path().join("mods");
        std::fs::create_dir_all(&mods).unwrap();
        std::fs::write(mods.join("sodium.jar"), b"x").unwrap();
        ModIndex::default()
            .with(tracked("sodium.jar"))
            .save(&index_path(dir.path()))
            .unwrap();
        let state = State {
            game_version: "0.0-test".into(),
            shaders: false,
            extras: String::new(),
            checked: 0,
            update_waiting: false,
            none_for: String::new(),
        };
        save_json(&state_path(dir.path()), &state).unwrap();
        let start = std::time::Instant::now();
        sync(dir.path(), "0.0-test", true, false, &[], None, &|_| {}).unwrap();
        // The set is used as it is; Modrinth is asked on another thread.
        assert!(start.elapsed() < std::time::Duration::from_millis(500));
        assert!(mods.join("sodium.jar").exists());
    }

    /// Put a checked set for `version` in place, as a finished install would.
    fn installed_set(game_dir: &Path, version: &str, file: &str) {
        let mods = game_dir.join("mods");
        std::fs::create_dir_all(&mods).unwrap();
        std::fs::write(mods.join(file), version.as_bytes()).unwrap();
        ModIndex::default()
            .with(tracked(file))
            .save(&index_path(game_dir))
            .unwrap();
        let state = State {
            game_version: version.into(),
            shaders: false,
            extras: String::new(),
            checked: crate::auth::now_secs(),
            update_waiting: false,
            none_for: String::new(),
        };
        save_json(&state_path(game_dir), &state).unwrap();
    }

    #[test]
    fn crash_378_skips_entityculling_only_for_minecraft_1_16() {
        let selected = |game| {
            supported_mods(game)
                .iter()
                .any(|(id, _)| *id == ENTITY_CULLING)
        };
        assert!(!selected("1.16"));
        assert!(selected("1.16.1"));
        assert!(selected("1.16.5"));
    }

    #[test]
    fn crash_378_repairs_checked_and_stashed_performance_sets_offline() {
        for stashed in [false, true] {
            let dir = tempfile::tempdir().unwrap();
            let game = dir.path();
            let mods = game.join("mods");
            installed_set(game, "1.16", "entityculling.jar");
            std::fs::write(mods.join("fabric-api-0.13.1.jar"), b"api").unwrap();
            let mut culling = tracked("entityculling.jar");
            culling.project_id = ENTITY_CULLING.into();
            let mut api = tracked("fabric-api-0.13.1.jar");
            api.project_id = "P7dR8mSH".into();
            api.dependency = true;
            let index = ModIndex::default().with(culling).with(api.clone());
            index.save(&index_path(game)).unwrap();
            if stashed {
                stash(game, &load_json(&state_path(game)).unwrap().unwrap()).unwrap();
                installed_set(game, "1.16.1", "sodium-1.16.1.jar");
            }
            std::fs::write(mods.join("player-entityculling.jar"), b"player").unwrap();

            sync(game, "1.16", true, false, &[], None, &|_| {
                panic!("the existing set is repaired offline")
            })
            .unwrap();
            assert!(!mods.join("entityculling.jar").exists());
            assert!(mods.join("player-entityculling.jar").is_file());
            assert!(mods.join("fabric-api-0.13.1.jar").is_file());
            assert_eq!(ModIndex::load(&index_path(game)).unwrap().mods, [api]);
            let state: State = load_json(&state_path(game)).unwrap().unwrap();
            assert_eq!(state.game_version, "1.16");
        }
    }

    #[test]
    fn switching_versions_back_reuses_the_earlier_set() {
        let dir = tempfile::tempdir().unwrap();
        let mods = dir.path().join("mods");
        installed_set(dir.path(), "26.2", "sodium-26.2.jar");
        // To 26.3: the 26.2 set is stashed (26.3's has to be downloaded; fake it).
        stash(
            dir.path(),
            &load_json(&state_path(dir.path())).unwrap().unwrap(),
        )
        .unwrap();
        assert!(!mods.join("sodium-26.2.jar").exists());
        installed_set(dir.path(), "26.3", "sodium-26.3.jar");
        // Back to 26.2 through sync: no network, the stashed set returns.
        sync(dir.path(), "26.2", true, false, &[], None, &|_| {}).unwrap();
        assert_eq!(
            std::fs::read(mods.join("sodium-26.2.jar")).unwrap(),
            b"26.2"
        );
        assert!(!mods.join("sodium-26.3.jar").exists());
        assert!(
            stash_dir(dir.path(), "26.3", false, "")
                .join("sodium-26.3.jar")
                .exists()
        );
        let state: State = load_json(&state_path(dir.path())).unwrap().unwrap();
        assert_eq!(state.game_version, "26.2");
    }

    fn fabric_jar(id: &str, depends: serde_json::Value, nested: &[(&str, Vec<u8>)]) -> Vec<u8> {
        use std::io::{Cursor, Write};
        let opts = zip::write::SimpleFileOptions::default();
        let mut zip = zip::ZipWriter::new(Cursor::new(Vec::new()));
        zip.start_file("fabric.mod.json", opts).unwrap();
        let jars: Vec<_> = nested
            .iter()
            .map(|(file, _)| serde_json::json!({"file": file}))
            .collect();
        let meta = serde_json::json!({
            "schemaVersion": 1, "id": id, "version": "1", "depends": depends, "jars": jars,
        });
        zip.write_all(meta.to_string().as_bytes()).unwrap();
        for (name, bytes) in nested {
            zip.start_file(*name, opts).unwrap();
            zip.write_all(bytes).unwrap();
        }
        zip.finish().unwrap().into_inner()
    }

    const API: &str = "fabric-api-1.jar";
    const RENDERER: &str = "fabric-renderer-api-v1-1.jar";

    fn vanilla_target<'a>(game_dir: &'a Path, game_version: &'a str) -> SyncTarget<'a> {
        SyncTarget {
            game_dir,
            game_version,
            loader: None,
            loader_version: None,
            launcher_owned_vanilla: true,
            progress: &|_| {},
        }
    }

    fn write_fabric_api(mods: &Path) {
        use serde_json::json;
        let mut names = vec!["META-INF/jars/fabric-renderer-api-v1-1.jar".into()];
        names.extend((0..8).map(|i| format!("META-INF/jars/fabric-unused-{i}-1.jar")));
        let modules: Vec<_> = names
            .iter()
            .enumerate()
            .map(|(i, name)| {
                let id = if i == 0 {
                    "fabric-renderer-api-v1".into()
                } else {
                    format!("fabric-unused-{i}")
                };
                (name.as_str(), fabric_jar(&id, json!({}), &[]))
            })
            .collect();
        fs::write(
            mods.join(API),
            fabric_jar("fabric-api", json!({"minecraft": "~1.21"}), &modules),
        )
        .unwrap();
    }

    #[test]
    fn switch_to_unsupported_legacy_fabric_and_back_after_a_late_recheck() {
        use serde_json::json;
        let dir = tempfile::tempdir().unwrap();
        let game = dir.path();
        let mods = game.join("mods");
        fs::create_dir_all(&mods).unwrap();
        let old = State {
            game_version: "1.8.9".into(),
            ..State::default()
        };
        save_json(&state_path(game), &old).unwrap();

        let expected = ["sodium.jar", "fzzy-config.jar", API];
        sync_with_install(
            vanilla_target(game, "1.21.1"),
            true,
            false,
            &[],
            |_, ids| {
                assert!(ids.contains(&"AANobbMI"));
                fs::write(
                    mods.join("sodium.jar"),
                    fabric_jar(
                        "sodium",
                        json!({"minecraft": "1.21.x", "fabric-renderer-api-v1": "*"}),
                        &[],
                    ),
                )
                .unwrap();
                // A dependency may have no Minecraft requirement of its own.
                fs::write(
                    mods.join("fzzy-config.jar"),
                    fabric_jar("fzzy_config", json!({}), &[]),
                )
                .unwrap();
                write_fabric_api(&mods);
                let installed: Vec<_> = expected
                    .iter()
                    .enumerate()
                    .map(|(i, name)| {
                        let mut entry = tracked(name);
                        entry.project_id = format!("project-{i}");
                        entry.dependency = i != 0;
                        entry
                    })
                    .collect();
                ModIndex {
                    mods: installed.clone(),
                }
                .save(&index_path(game))
                .unwrap();
                Ok((installed, Vec::new()))
            },
        )
        .unwrap();
        assert!(super::super::slim_api::apply(&mods).unwrap());
        assert!(mods.join(RENDERER).is_file());
        assert!(mods.join("fabric-api-stub.jar").is_file());
        assert!(!mods.join(API).exists());

        // Model the network result arriving after the 1.21.1 install finished.
        note_recheck(game, old, false).unwrap();
        let state: State = load_json(&state_path(game)).unwrap().unwrap();
        assert_eq!(state.game_version, "1.21.1");
        sync_with_install(vanilla_target(game, "1.8.9"), true, false, &[], |_, ids| {
            assert_eq!(ids.len(), supported_mods("1.8.9").len());
            assert!(
                super::super::files::list(&mods, &ModIndex::default())
                    .unwrap()
                    .is_empty()
            );
            Ok((
                Vec::new(),
                ids.iter()
                    .map(|id| {
                        (
                            id.to_string(),
                            crate::Error::Other("no version for this Minecraft".into()),
                        )
                    })
                    .collect(),
            ))
        })
        .unwrap();
        assert!(
            super::super::files::list(&mods, &ModIndex::default())
                .unwrap()
                .is_empty()
        );
        let stash = stash_dir(game, "1.21.1", false, "");
        assert!(expected.iter().all(|name| stash.join(name).is_file()));
        assert_eq!(installed_files(game), Vec::<String>::new());
        sync_with_install(vanilla_target(game, "1.8.9"), true, false, &[], |_, _| {
            panic!("empty set is checked")
        })
        .unwrap();
        sync_with_install(vanilla_target(game, "1.21.1"), true, false, &[], |_, _| {
            panic!("use the cached set")
        })
        .unwrap();
        assert!(expected.iter().all(|name| mods.join(name).is_file()));
        assert!(!mods.join(RENDERER).exists());
        assert_eq!(installed_files(game), expected);
    }

    #[test]
    fn vanilla_guard_recovers_untracked_old_jars_and_slim_api() {
        use serde_json::json;
        let dir = tempfile::tempdir().unwrap();
        let game = dir.path();
        let mods = game.join("mods");
        fs::create_dir_all(&mods).unwrap();
        for (name, id, depends) in [
            (
                "old.jar",
                "sodium",
                json!({"minecraft": ["1.21.1", "~1.21.4"], "fabric-renderer-api-v1": "*"}),
            ),
            ("my-mod.jar", "user", json!({"minecraft": "1.21.1"})),
            (
                "new.jar",
                "sodium",
                json!({"minecraft": ["1.21.1", "1.8.x"]}),
            ),
            (
                "indexed.jar",
                "indexed",
                json!({"minecraft": "1.21.1", "missing_lib": "*"}),
            ),
            ("dependency.jar", "library", json!({})),
        ] {
            fs::write(mods.join(name), fabric_jar(id, depends, &[])).unwrap();
        }
        write_fabric_api(&mods);
        assert!(super::super::slim_api::apply(&mods).unwrap());
        fs::write(mods.join(".arctic-slim-api.json"), b"{").unwrap();
        fs::remove_file(mods.join("fabric-api-stub.jar")).unwrap();
        let mut dependency = tracked("dependency.jar");
        dependency.project_id = "dependency".into();
        dependency.dependency = true;
        ModIndex::default()
            .with(tracked("indexed.jar"))
            .with(dependency)
            .save(&index_path(game))
            .unwrap();
        save_json(
            &state_path(game),
            &State {
                game_version: "1.8.9".into(),
                checked: crate::auth::now_secs(),
                ..State::default()
            },
        )
        .unwrap();
        recover_vanilla_api(game).unwrap();
        sync_with_install(vanilla_target(game, "1.8.9"), true, false, &[], |_, _| {
            panic!("state says the version is checked")
        })
        .unwrap();
        park_incompatible_vanilla(game, "1.8.9").unwrap();
        assert!(!mods.join(RENDERER).exists());
        assert!(!mods.join(API).exists());
        assert!(!mods.join("old.jar").exists());
        assert!(!mods.join("indexed.jar").exists());
        assert!(!mods.join("dependency.jar").exists());
        assert!(
            fs::read_dir(game.join(".arctic/performance-incompatible"))
                .unwrap()
                .any(|entry| entry.unwrap().path().join("indexed.jar").is_file())
        );
        assert!(mods.join("new.jar").is_file());
        assert!(mods.join("my-mod.jar").is_file());
    }

    #[test]
    fn interrupted_downloads_leave_no_untracked_dependencies() {
        let dir = tempfile::tempdir().unwrap();
        let game = dir.path();
        let mods = game.join("mods");
        fs::create_dir_all(&mods).unwrap();
        fs::write(mods.join("user.jar"), b"player").unwrap();
        let mut dependency = tracked("dep.jar");
        dependency.dependency = true;
        record_pending(
            game,
            &[tracked("user.jar"), dependency],
            &ModIndex::default(),
        )
        .unwrap();
        fs::write(mods.join("dep.jar"), b"downloaded before the error").unwrap();
        sync(game, "1.8.9", false, false, &[], None, &|_| {}).unwrap();
        assert!(!mods.join("dep.jar").exists());
        assert!(mods.join("user.jar").is_file());
        assert!(!pending_path(game).exists());
    }

    fn no_build(
        _: &SyncTarget<'_>,
        ids: &[&str],
    ) -> Result<(Vec<super::super::InstalledMod>, Vec<super::super::Failed>)> {
        let failed = ids
            .iter()
            .map(|id| {
                let none = crate::Error::Other(format!("{id} has no version for Fabric 0"));
                ((*id).to_owned(), none)
            })
            .collect();
        Ok((Vec::new(), failed))
    }

    fn must_not_ask(
        _: &SyncTarget<'_>,
        _: &[&str],
    ) -> Result<(Vec<super::super::InstalledMod>, Vec<super::super::Failed>)> {
        panic!("Modrinth was asked again")
    }

    #[test]
    fn a_version_without_builds_is_not_asked_about_again_after_switching_back() {
        let dir = tempfile::tempdir().unwrap();
        let game = dir.path();
        type Install = fn(
            &SyncTarget<'_>,
            &[&str],
        )
            -> Result<(Vec<super::super::InstalledMod>, Vec<super::super::Failed>)>;
        let run = |version, shaders, install: Install| {
            sync_with_install(vanilla_target(game, version), true, shaders, &[], install)
                .map(|found| found == Synced::InOrder)
        };
        // Asking Modrinth is never "everything was in order already".
        assert!(!run("1.8.9", false, no_build).unwrap());
        assert!(run("1.8.9", false, must_not_ask).unwrap());
        assert!(
            !load_json::<State>(&state_path(game))
                .unwrap()
                .unwrap()
                .none_for
                .is_empty()
        );

        assert!(!run("0.0-other", false, no_build).unwrap());
        assert!(stash_dir(game, "1.8.9", false, "").is_dir());
        // Back: the answer of a moment ago is used, once (the stash is taken out).
        assert!(!run("1.8.9", false, must_not_ask).unwrap());
        assert!(!stash_dir(game, "1.8.9", false, "").exists());
        assert!(run("1.8.9", false, must_not_ask).unwrap());

        // A set left in the stash from long ago is not taken for the "no build" answer's.
        run("0.0-other", false, no_build).unwrap();
        let stale = stash_dir(game, "1.8.9", false, "");
        fs::write(stale.join("old-sodium.jar"), b"old").unwrap();
        ModIndex::default()
            .with(tracked("old-sodium.jar"))
            .save(&stale.join("arctic-performance.json"))
            .unwrap();
        // (As when it was found too old on the way to 1.8.9: left there, and Modrinth asked.)
        fs::remove_file(stale.join("arctic-performance-state.json")).unwrap();
        assert!(!run("1.8.9", false, no_build).unwrap());
        assert!(stale.join("old-sodium.jar").is_file());
        run("0.0-other", false, no_build).unwrap();
        assert!(!stale.join("old-sodium.jar").exists());
        assert!(!run("1.8.9", false, must_not_ask).unwrap());
        assert!(!game.join("mods/old-sodium.jar").exists());

        // A state file naming a folder outside the stash never gets anything removed.
        let precious = game.join("saves");
        fs::create_dir_all(&precious).unwrap();
        fs::write(precious.join("world"), b"keep").unwrap();
        for version in ["../../saves", "..", "a/../../../saves", ".hidden"] {
            let odd = State {
                game_version: version.into(),
                none_for: "x".into(),
                ..State::default()
            };
            stash(game, &odd).unwrap();
        }
        assert!(precious.join("world").is_file());
        assert!(plain_name("1.8.9-shaders-kYuIpRLv") && !plain_name("a\\b") && !plain_name(""));

        // Another set of mods (Iris too) was never asked about.
        let asked = std::cell::Cell::new(false);
        sync_with_install(
            vanilla_target(game, "0.0-other"),
            true,
            true,
            &[],
            |_, ids| {
                asked.set(ids.contains(&crate::mods::packs::IRIS));
                no_build(&vanilla_target(game, "0.0-other"), ids)
            },
        )
        .unwrap();
        assert!(asked.get());

        // An answer older than the weekly look is not used.
        run("0.0-other", false, no_build).unwrap();
        let stashed = stash_dir(game, "1.8.9", false, "").join("arctic-performance-state.json");
        let mut old: State = load_json(&stashed).unwrap().unwrap();
        old.checked -= RECHECK_SECS;
        save_json(&stashed, &old).unwrap();
        let asked = std::cell::Cell::new(false);
        sync_with_install(
            vanilla_target(game, "1.8.9"),
            true,
            false,
            &[],
            |target, ids| {
                asked.set(true);
                no_build(target, ids)
            },
        )
        .unwrap();
        assert!(asked.get());
    }

    #[test]
    fn modrinth_out_of_reach_is_not_kept_as_no_build() {
        let dir = tempfile::tempdir().unwrap();
        let game = dir.path();
        sync_with_install(vanilla_target(game, "1.8.9"), true, false, &[], |_, ids| {
            let mut failed: Vec<super::super::Failed> = ids
                .iter()
                .skip(1)
                .map(|id| {
                    let none = crate::Error::Other(format!("{id} has no version for Fabric 0"));
                    ((*id).to_owned(), none)
                })
                .collect();
            failed.push((ids[0].to_owned(), crate::Error::Http("offline".into())));
            Ok((Vec::new(), failed))
        })
        .unwrap();
        let state: State = load_json(&state_path(game)).unwrap().unwrap();
        assert!(state.none_for.is_empty());

        // Nor is an answer that could not be read.
        let dir = tempfile::tempdir().unwrap();
        let game = dir.path();
        sync_with_install(vanilla_target(game, "1.8.9"), true, false, &[], |_, ids| {
            let failed = ids
                .iter()
                .map(|id| ((*id).to_owned(), crate::Error::Other("bad JSON".into())))
                .collect();
            Ok((Vec::new(), failed))
        })
        .unwrap();
        let state: State = load_json(&state_path(game)).unwrap().unwrap();
        assert!(state.none_for.is_empty());
    }

    #[test]
    fn a_start_that_changed_nothing_is_skipped_until_something_changes() {
        let dir = tempfile::tempdir().unwrap();
        let game = dir.path();
        installed_set(game, "0.0-test", "sodium.jar");
        let mut instance = crate::instances::Instance::arctic_default();
        let holds = |instance: &crate::instances::Instance, version: &str| {
            let settled = settled::Settled::new(game, version, instance, true);
            settled.holds(settled.inputs().as_ref())
        };
        let start = |instance: &crate::instances::Instance| {
            prepare_for_launch(game, "0.0-test", instance, true, &|_| {}).unwrap();
        };
        assert!(!holds(&instance, "0.0-test"));
        start(&instance);
        assert!(holds(&instance, "0.0-test"));

        // Another game version, another switch: not the start that was remembered.
        assert!(!holds(&instance, "0.0-other"));
        instance.shaders = true;
        assert!(!holds(&instance, "0.0-test"));
        instance.shaders = false;
        assert!(holds(&instance, "0.0-test"));

        // A jar that is not the file it was (here: its size), or a new one.
        let mods = game.join("mods");
        fs::write(mods.join("sodium.jar"), b"another build").unwrap();
        assert!(!holds(&instance, "0.0-test"));
        start(&instance);
        assert!(holds(&instance, "0.0-test"));
        fs::write(mods.join("players-own.jar"), b"added").unwrap();
        assert!(!holds(&instance, "0.0-test"));
        start(&instance);
        assert!(holds(&instance, "0.0-test"));

        // Downloads an interrupted install left behind are cleared by the real work.
        save_json(&pending_path(game), &vec!["left-behind.jar"]).unwrap();
        assert!(!holds(&instance, "0.0-test"));
        start(&instance);
        assert!(!pending_path(game).exists());
        // That start changed the folder, so it is the next one that is remembered.
        assert!(!holds(&instance, "0.0-test"));
        start(&instance);
        assert!(holds(&instance, "0.0-test"));

        // An update found in the background is installed by the next start.
        let mut state: State = load_json(&state_path(game)).unwrap().unwrap();
        state.update_waiting = true;
        save_json(&state_path(game), &state).unwrap();
        assert!(!holds(&instance, "0.0-test"));

        // The weekly look at Modrinth falls due without anything in the folder changing.
        state.update_waiting = false;
        state.checked = crate::auth::now_secs() - RECHECK_SECS + 3600;
        save_json(&state_path(game), &state).unwrap();
        let settled = settled::Settled::new(game, "0.0-test", &instance, true);
        settled.remember(settled.inputs(), None);
        assert!(settled.holds(settled.inputs().as_ref()));
        state.checked -= 7200;
        save_json(&state_path(game), &state).unwrap();
        settled.remember(settled.inputs(), None);
        assert!(!settled.holds(settled.inputs().as_ref()));
    }

    #[test]
    fn modrinth_having_nothing_to_add_counts_until_the_weekly_look_or_a_change() {
        let dir = tempfile::tempdir().unwrap();
        let game = dir.path();
        fs::create_dir_all(game.join("mods")).unwrap();
        fs::write(game.join("mods/own.jar"), b"the player's").unwrap();
        let none = |_: &SyncTarget<'_>, _: &[&str]| Ok((Vec::new(), Vec::new()));
        let found = sync_with_install(
            SyncTarget {
                loader: Some(LoaderKind::Fabric),
                launcher_owned_vanilla: false,
                ..vanilla_target(game, "26.3")
            },
            true,
            false,
            &[],
            none,
        );
        assert_eq!(found.unwrap(), Synced::NothingToAdd);
        // With the whole set among the player's own mods it isn't asked at all.
        let own = tempfile::tempdir().unwrap();
        fs::create_dir_all(own.path().join("mods")).unwrap();
        for (project, _) in supported_mods("26.3") {
            let id = provided_by(project).0[0];
            fs::write(
                own.path().join(format!("mods/{id}.jar")),
                versioned_jar(id, "1.0", serde_json::json!({})),
            )
            .unwrap();
        }
        let found = sync_with_install(
            SyncTarget {
                loader: Some(LoaderKind::Fabric),
                launcher_owned_vanilla: false,
                ..vanilla_target(own.path(), "26.3")
            },
            true,
            false,
            &[],
            |_, _| panic!("asked for mods the player has"),
        );
        assert_eq!(found.unwrap(), Synced::InOrder);
        // Out of reach, or an answer that can't be read, is no answer.
        for e in [
            crate::Error::Http("offline".into()),
            crate::Error::Other("bad JSON".into()),
        ] {
            let failed =
                |_: &SyncTarget<'_>, ids: &[&str]| Ok((Vec::new(), vec![(ids[0].to_owned(), e)]));
            let target = vanilla_target(game, "26.3");
            let found = sync_with_install(target, true, false, &[], failed).unwrap();
            assert_eq!(found, Synced::Open);
        }

        let mut instance = crate::instances::Instance::arctic_default();
        instance.loader = crate::instances::Loader::Fabric {
            version: "0.20.1".into(),
        };
        let settled = settled::Settled::new(game, "26.3", &instance, false);
        let holds = || settled.holds(settled.inputs().as_ref());
        settled.remember(settled.inputs(), Some(RECHECK_SECS));
        assert!(holds());
        fs::write(game.join("mods/another.jar"), b"added").unwrap();
        assert!(!holds());
        settled.remember(settled.inputs(), Some(0));
        assert!(!holds(), "the answer is too old");
        // Something changed during the run: the next start runs again.
        let before = settled.inputs();
        fs::write(game.join("mods/third.jar"), b"added").unwrap();
        settled.remember(before, Some(RECHECK_SECS));
        assert!(!holds());
    }

    #[test]
    fn what_was_left_out_is_not_planned_or_told_again() {
        use super::super::breaks::Dropped;
        let dir = tempfile::tempdir().unwrap();
        let game = dir.path();
        let mods = game.join("mods");
        fs::create_dir_all(&mods).unwrap();
        let sodium = |v: &str| {
            fs::write(
                mods.join("sodium.jar"),
                versioned_jar("sodium", v, serde_json::json!({"iris": "<=1.12.0"})),
            )
            .unwrap();
        };
        sodium("0.9.3");
        let dropped = || {
            vec![Dropped {
                id: "iris".into(),
                by: "sodium".into(),
                project: Some("iris".into()),
                by_mod: crate::crash_conflicts::InstalledMod {
                    id: "sodium".into(),
                    version: "0.9.3".into(),
                    ..Default::default()
                },
                needed_by: Vec::new(),
            }]
        };
        // First start: told once, and remembered.
        let known = left_out_applicable(game, "26.3");
        assert!(!left_out_skips(&known, super::super::packs::IRIS));
        let (fresh, repeated) = note_left_out(game, "26.3", &known, dropped());
        assert_eq!((fresh.len(), repeated.len()), (1, 0));
        // Second start: Iris isn't planned, and if it is dropped anyway there is no notice.
        let known = left_out_applicable(game, "26.3");
        assert!(left_out_skips(&known, super::super::packs::IRIS));
        let (fresh, repeated) = note_left_out(game, "26.3", &known, dropped());
        assert_eq!((fresh.len(), repeated.len()), (0, 1));
        // Another game version, another Sodium, or an Iris that is there: the cause is gone.
        assert!(left_out_applicable(game, "26.4").is_empty());
        sodium("0.9.4");
        assert!(left_out_applicable(game, "26.3").is_empty());
        sodium("0.9.3");
        fs::write(
            mods.join("iris.jar"),
            versioned_jar("iris", "1.13.0", serde_json::json!({})),
        )
        .unwrap();
        assert!(left_out_applicable(game, "26.3").is_empty());
    }

    mod crash_1074 {
        use super::*;
        use crate::mods::performance::dependencies::shelf::{Shelf, jar};
        use serde_json::json;

        const FZZY: &str = "fzzy_config-0.7.7+fix3+26.3.jar";
        const KOTLIN: &str = "fabric-language-kotlin-1.13.11.jar";

        fn shelf_263() -> Shelf {
            Shelf::default()
                .add(
                    "root",
                    "root-263",
                    "26.3",
                    "rootmod-2.0+26.3.jar",
                    &["fzzy"],
                    jar("rootmod", "2.0", json!({"fzzy_config": "*"})),
                )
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

        fn track(game: &Path, entries: &[(&str, &str, bool, Vec<u8>)], state: State) {
            let mods = game.join("mods");
            fs::create_dir_all(&mods).unwrap();
            let mut index = ModIndex::default();
            for (project, file, dependency, bytes) in entries {
                fs::write(mods.join(file), bytes).unwrap();
                index = index.with(InstalledMod {
                    project_id: (*project).into(),
                    file_name: (*file).into(),
                    dependency: *dependency,
                    ..tracked(file)
                });
            }
            index.save(&index_path(game)).unwrap();
            save_json(&state_path(game), &state).unwrap();
        }

        fn state(game_version: &str, update_waiting: bool) -> State {
            State {
                game_version: game_version.into(),
                checked: crate::auth::now_secs(),
                update_waiting,
                ..State::default()
            }
        }

        fn sync(game: &Path, shelf: &Shelf) {
            sync_with_install(vanilla_target(game, "26.3"), true, false, &[], |t, _| {
                install_wanted_with(t, &["root"], shelf, shelf, |plan, current| {
                    shelf.install(plan, current, game)
                })
            })
            .unwrap();
        }

        /// The reported case, and what the next start does for an instance it already broke:
        /// the 26.2 set moves to 26.3 while Fzzy Config's 26.3 jar is already in the folder,
        /// untracked. It is left as it is and Fabric Language Kotlin, which it now needs, is
        /// installed with the rest of the set.
        #[test]
        fn moving_to_26_3_over_a_left_fzzy_config_jar_installs_kotlin() {
            let dir = tempfile::tempdir().unwrap();
            let game = dir.path();
            track(
                game,
                &[
                    (
                        "root",
                        "rootmod-2.0+26.2.jar",
                        false,
                        jar("rootmod", "2.0", json!({"fzzy_config": "*"})),
                    ),
                    (
                        "fzzy",
                        "fzzy_config-0.7.6+26.2.jar",
                        true,
                        jar("fzzy_config", "0.7.6+26.2", json!({})),
                    ),
                ],
                state("26.2", false),
            );
            let shelf = shelf_263();
            fs::write(game.join("mods").join(FZZY), &shelf.releases[1].bytes).unwrap();

            sync(game, &shelf);
            assert_eq!(on_disk(game), [KOTLIN, FZZY, "rootmod-2.0+26.3.jar"]);
            assert_eq!(shelf.fetched(), ["rootmod-2.0+26.3.jar", KOTLIN]);
            let index = ModIndex::load(&index_path(game)).unwrap();
            assert_eq!(index.mods.len(), 2);
            assert!(index.by_file(FZZY).is_none(), "not ours, not taken over");
            assert!(index.by_project("flk").unwrap().dependency);
            // The loader would find everything it needs.
            assert!(
                dependencies::check(game, "26.3", LoaderKind::Fabric, &|_| {}).unwrap(),
                "nothing missing"
            );
        }

        /// The weekly update check found a new build whose new required dependency the set
        /// doesn't have yet: the update brings it.
        #[test]
        fn an_update_brings_the_dependency_its_new_build_requires() {
            let dir = tempfile::tempdir().unwrap();
            let game = dir.path();
            track(
                game,
                &[
                    (
                        "root",
                        "rootmod-1.0+26.3.jar",
                        false,
                        jar("rootmod", "1.0", json!({})),
                    ),
                    (
                        "fzzy",
                        "fzzy_config-0.7.6+26.3.jar",
                        true,
                        jar("fzzy_config", "0.7.6+26.3", json!({})),
                    ),
                ],
                state("26.3", true),
            );
            // The new root build needs Kotlin itself.
            let shelf = Shelf::default()
                .add(
                    "root",
                    "root-2",
                    "26.3",
                    "rootmod-2.0+26.3.jar",
                    &["fzzy", "flk"],
                    jar(
                        "rootmod",
                        "2.0",
                        json!({"fzzy_config": "*", "fabric-language-kotlin": "*"}),
                    ),
                )
                .add(
                    "flk",
                    "flk-263",
                    "26.3",
                    KOTLIN,
                    &[],
                    jar("fabric-language-kotlin", "1.13.11", json!({})),
                );
            sync(game, &shelf);
            assert_eq!(
                on_disk(game),
                [KOTLIN, "fzzy_config-0.7.6+26.3.jar", "rootmod-2.0+26.3.jar"]
            );
            let index = ModIndex::load(&index_path(game)).unwrap();
            assert!(index.by_project("flk").unwrap().dependency);
            assert!(index.by_file("rootmod-1.0+26.3.jar").is_none());
        }

        /// The instance's mod updater and the version switch (`install_many`) plan a mod's new
        /// required dependencies with it.
        #[test]
        fn updating_a_mod_plans_its_new_required_dependency() {
            let dir = tempfile::tempdir().unwrap();
            let shelf = shelf_263();
            let installed: std::collections::HashSet<String> =
                ["fzzy".to_owned(), "root".to_owned()].into();
            let target = crate::mods::resolve::Target {
                loaders: &["fabric"],
                game_version: "26.3",
                loader_name: "Fabric",
                loader_version: None,
            };
            let (plan, failed, dropped) = crate::mods::plan_many_with(
                &["fzzy"],
                target,
                &installed,
                &[],
                dir.path(),
                &shelf,
                &shelf,
            );
            assert!(failed.is_empty() && dropped.is_empty());
            let planned: Vec<(&str, bool)> = plan
                .iter()
                .map(|p| (p.version.project_id.as_str(), p.dependency))
                .collect();
            assert_eq!(planned, [("fzzy", false), ("flk", true)]);
        }
    }

    /// Crash #1239: what the start does for instances that already crashed, for dependents that
    /// arrive during the same start, and for managed jars that need a newer Fabric Loader.
    mod crash_1239 {
        use super::*;
        use crate::mods::performance::dependencies::shelf::{Shelf, jar};
        use serde_json::json;

        const KOTLIN_NEW: &str = "fabric-language-kotlin-1.14.4+kotlin.2.5.0.jar";
        const KOTLIN_OLD: &str = "fabric-language-kotlin-1.13.9+kotlin.2.3.0.jar";

        fn fabric_target<'a>(game: &'a Path, loader: Option<&'a str>) -> SyncTarget<'a> {
            SyncTarget {
                game_dir: game,
                game_version: "26.3",
                loader: Some(LoaderKind::Fabric),
                loader_version: loader,
                launcher_owned_vanilla: false,
                progress: &|_| {},
            }
        }

        fn state() -> State {
            State {
                game_version: "26.3".into(),
                checked: crate::auth::now_secs(),
                ..State::default()
            }
        }

        fn write(game: &Path, file: &str, bytes: Vec<u8>) {
            let mods = game.join("mods");
            fs::create_dir_all(&mods).unwrap();
            fs::write(mods.join(file), bytes).unwrap();
        }

        fn names(game: &Path) -> Vec<String> {
            let mut all: Vec<String> = fs::read_dir(game.join("mods"))
                .unwrap()
                .map(|e| e.unwrap().file_name().to_string_lossy().into_owned())
                .collect();
            all.sort();
            all
        }

        /// Sodium 0.9.3 is there and VulkanMod was left out for it earlier (recorded), Beryl
        /// needs VulkanMod and is still enabled: an instance that already crashed.
        fn crashed_instance(game: &Path, record: bool) {
            write(
                game,
                "sodium.jar",
                versioned_jar("sodium", "0.9.3", json!({})),
            );
            write(
                game,
                "beryl.jar",
                jar_with("beryl", "1.0", json!({}), json!({"vulkanmod": "*"})),
            );
            ModIndex::default()
                .with(InstalledMod {
                    project_id: "AANobbMI".into(),
                    ..tracked("sodium.jar")
                })
                .save(&index_path(game))
                .unwrap();
            save_json(&state_path(game), &state()).unwrap();
            if record {
                save_json(
                    &left_out_path(game),
                    &[LeftOut {
                        id: "vulkanmod".into(),
                        by: "sodium".into(),
                        by_version: "0.9.3".into(),
                        game_version: "26.3".into(),
                        at: crate::auth::now_secs(),
                    }],
                )
                .unwrap();
            }
        }

        fn no_install(
            _: &SyncTarget<'_>,
            _: &[&str],
        ) -> Result<(Vec<InstalledMod>, Vec<crate::mods::Failed>)> {
            panic!("the set is in order: nothing is installed")
        }

        #[test]
        fn an_instance_that_already_crashed_is_repaired_on_the_early_return_path() {
            let dir = tempfile::tempdir().unwrap();
            let game = dir.path();
            crashed_instance(game, true);
            let target = || fabric_target(game, None);
            // Everything indexed is present and nothing changed: no install runs, but Beryl
            // is switched off anyway.
            let first = sync_with_steps(target(), true, false, &[], no_install, |_| false).unwrap();
            assert_eq!(
                first,
                Synced::Open,
                "something was switched, so not 'in order' yet"
            );
            assert_eq!(names(game), ["beryl.jar.disabled", "sodium.jar"]);
            // Idempotent: the second start changes nothing more.
            let second =
                sync_with_steps(target(), true, false, &[], no_install, |_| false).unwrap();
            assert_ne!(second, Synced::Open);
            assert_eq!(names(game), ["beryl.jar.disabled", "sodium.jar"]);
            // The player installs VulkanMod themselves (the record no longer holds): back on.
            write(
                game,
                "vulkanmod.jar",
                versioned_jar("vulkanmod", "0.5", json!({})),
            );
            sync_with_steps(target(), true, false, &[], no_install, |_| false).unwrap();
            assert_eq!(names(game), ["beryl.jar", "sodium.jar", "vulkanmod.jar"]);
        }

        #[test]
        fn nothing_is_disabled_when_no_left_out_record_applies() {
            let dir = tempfile::tempdir().unwrap();
            let game = dir.path();
            crashed_instance(game, false);
            sync_with_steps(
                fabric_target(game, None),
                true,
                false,
                &[],
                no_install,
                |_| false,
            )
            .unwrap();
            assert_eq!(names(game), ["beryl.jar", "sodium.jar"]);
            // A record for another cause (another Sodium build) doesn't count either.
            save_json(
                &left_out_path(game),
                &[LeftOut {
                    id: "vulkanmod".into(),
                    by: "sodium".into(),
                    by_version: "0.9.2".into(),
                    game_version: "26.3".into(),
                    at: crate::auth::now_secs(),
                }],
            )
            .unwrap();
            sync_with_steps(
                fabric_target(game, None),
                true,
                false,
                &[],
                no_install,
                |_| false,
            )
            .unwrap();
            assert_eq!(names(game), ["beryl.jar", "sodium.jar"]);
        }

        #[test]
        fn a_dependent_installed_later_in_the_same_start_is_switched_off_too() {
            let dir = tempfile::tempdir().unwrap();
            let game = dir.path();
            crashed_instance(game, true);
            fs::remove_file(game.join("mods/beryl.jar")).unwrap();
            // Not the same set: the install step runs, and it brings Beryl (a plan item or a
            // dependency installed after the left-out mods were handled).
            save_json(
                &state_path(game),
                &State {
                    game_version: "26.2".into(),
                    ..state()
                },
            )
            .unwrap();
            let installed = sync_with_steps(
                fabric_target(game, None),
                true,
                false,
                &[],
                |_, _| {
                    // The new set brings Sodium (what VulkanMod was left out for) and Beryl.
                    write(
                        game,
                        "sodium.jar",
                        versioned_jar("sodium", "0.9.3", json!({})),
                    );
                    write(
                        game,
                        "beryl.jar",
                        jar_with("beryl", "1.0", json!({}), json!({"vulkanmod": "*"})),
                    );
                    Ok((Vec::new(), Vec::new()))
                },
                |_| false,
            )
            .unwrap();
            assert_eq!(installed, Synced::Open);
            assert!(
                names(game).contains(&"beryl.jar.disabled".to_owned())
                    && !names(game).contains(&"beryl.jar".to_owned()),
                "{:?}",
                names(game)
            );
        }

        /// Kotlin 1.14.4 (needs Fabric Loader 0.19.5) is installed as a dependency; 1.13.9 fits.
        fn kotlin_shelf(both: bool) -> Shelf {
            let newest = |loader: &str| {
                jar(
                    "fabric-language-kotlin",
                    "1.14.4+kotlin.2.5.0",
                    json!({ "fabricloader": loader }),
                )
            };
            let mut shelf =
                Shelf::default().add("flk", "flk-14", "26.3", KOTLIN_NEW, &[], newest(">=0.19.5"));
            if both {
                shelf = shelf.add(
                    "flk",
                    "flk-13",
                    "26.3",
                    KOTLIN_OLD,
                    &[],
                    jar(
                        "fabric-language-kotlin",
                        "1.13.9+kotlin.2.3.0",
                        json!({"fabricloader": ">=0.18.0"}),
                    ),
                );
            }
            shelf
        }

        /// The jar facts of the shelf's releases, read the way the real ones are.
        struct ShelfFacts<'a>(&'a Shelf, tempfile::TempDir);

        impl crate::mods::breaks::Inspect for ShelfFacts<'_> {
            fn facts(
                &self,
                version: &crate::mods::modrinth::Version,
            ) -> Option<crate::crash_conflicts::InstalledMod> {
                let release = self.0.releases.iter().find(|r| r.id == version.id)?;
                let path = self.1.path().join(release.file);
                fs::write(&path, &release.bytes).ok()?;
                crate::crash_conflicts::read_jar(&path)
            }
        }

        fn installed_kotlin(game: &Path) {
            write(
                game,
                KOTLIN_NEW,
                jar(
                    "fabric-language-kotlin",
                    "1.14.4+kotlin.2.5.0",
                    json!({"fabricloader": ">=0.19.5"}),
                ),
            );
            ModIndex::default()
                .with(InstalledMod {
                    project_id: "flk".into(),
                    version_id: "flk-14".into(),
                    dependency: true,
                    ..tracked(KOTLIN_NEW)
                })
                .save(&index_path(game))
                .unwrap();
            save_json(&state_path(game), &state()).unwrap();
        }

        fn replace(game: &Path, loader: Option<&str>, shelf: &Shelf) -> bool {
            let facts = ShelfFacts(shelf, tempfile::tempdir().unwrap());
            replace_for_loader_with(
                &fabric_target(game, loader),
                shelf,
                &facts,
                |plan, current| shelf.install(plan, current, game),
            )
        }

        #[test]
        fn an_installed_kotlin_that_needs_a_newer_loader_is_replaced_on_the_early_path() {
            let dir = tempfile::tempdir().unwrap();
            let game = dir.path();
            installed_kotlin(game);
            let shelf = kotlin_shelf(true);
            // Through the start: everything indexed is present, so no install step runs.
            let in_order = sync_with_steps(
                fabric_target(game, Some("0.19.2")),
                true,
                false,
                &[],
                no_install,
                |t| {
                    let facts = ShelfFacts(&shelf, tempfile::tempdir().unwrap());
                    replace_for_loader_with(t, &shelf, &facts, |plan, current| {
                        shelf.install(plan, current, game)
                    })
                },
            )
            .unwrap();
            assert_eq!(in_order, Synced::Open);
            assert_eq!(
                names(game).iter().filter(|n| n.ends_with(".jar")).count(),
                1
            );
            assert!(game.join("mods").join(KOTLIN_OLD).is_file());
            assert!(!game.join("mods").join(KOTLIN_NEW).exists());
            // The index follows, and it is still a dependency.
            let index = ModIndex::load(&index_path(game)).unwrap();
            let entry = index.by_project("flk").unwrap();
            assert_eq!(entry.file_name, KOTLIN_OLD);
            assert!(entry.dependency);
            assert!(index.by_file(KOTLIN_NEW).is_none());
            // The old jar is recoverable.
            let backups: Vec<_> = fs::read_dir(crate::mods::duplicates::backup_root(game))
                .unwrap()
                .flatten()
                .collect();
            assert_eq!(backups.len(), 1);
            assert!(backups[0].path().join(KOTLIN_NEW).is_file());
            // Settled: a second pass asks and changes nothing.
            let before = names(game);
            assert!(!replace(game, Some("0.19.2"), &shelf));
            assert_eq!(names(game), before);
        }

        #[test]
        fn nothing_is_replaced_when_nothing_fits_or_the_loader_is_unknown_or_the_jar_is_not_ours() {
            // No version that fits: the jar stays, and the index too.
            let dir = tempfile::tempdir().unwrap();
            installed_kotlin(dir.path());
            assert!(!replace(dir.path(), Some("0.19.2"), &kotlin_shelf(false)));
            assert_eq!(names(dir.path()), [KOTLIN_NEW]);
            assert_eq!(
                ModIndex::load(&index_path(dir.path())).unwrap().mods[0].file_name,
                KOTLIN_NEW
            );
            // Loader unknown, or new enough.
            for loader in [None, Some("0.19.5")] {
                assert!(!replace(dir.path(), loader, &kotlin_shelf(true)));
                assert_eq!(names(dir.path()), [KOTLIN_NEW]);
            }
            // The player's own jar (not in the index) is never touched.
            let dir = tempfile::tempdir().unwrap();
            installed_kotlin(dir.path());
            ModIndex::default().save(&index_path(dir.path())).unwrap();
            assert!(!replace(dir.path(), Some("0.19.2"), &kotlin_shelf(true)));
            assert_eq!(names(dir.path()), [KOTLIN_NEW]);
        }

        #[test]
        fn modrinth_is_not_asked_unless_a_jar_needs_another_loader() {
            struct Never;
            impl crate::mods::resolve::VersionSource for Never {
                fn project_versions(&self, _: &str) -> Result<Vec<crate::mods::modrinth::Version>> {
                    panic!("no network call expected")
                }
                fn version(&self, _: &str) -> Result<crate::mods::modrinth::Version> {
                    panic!("no network call expected")
                }
            }
            let dir = tempfile::tempdir().unwrap();
            installed_kotlin(dir.path());
            let facts = ShelfFacts(&kotlin_shelf(false), tempfile::tempdir().unwrap());
            let target = fabric_target(dir.path(), Some("0.20.0"));
            assert!(!replace_for_loader_with(&target, &Never, &facts, |_, _| {
                panic!("nothing to install")
            }));
        }
    }
}
